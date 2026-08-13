package com.mooshim.meter.device

import com.mooshim.meter.protocol.ConfigNode
import com.mooshim.meter.protocol.InMemoryTreeCache
import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.TreeAttachResult
import com.mooshim.meter.protocol.asFloat
import com.mooshim.meter.sim.FakeMeterTransport
import com.mooshim.meter.sim.SimulatedTree
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device layer driven against the simulated meter — so this exercises the real tree
 * reflection, unit handling and autorange decisions, not a mock of them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MooshimeterTest {

    private suspend fun TestScope.connected(
        prefs: MeterPreferences = MeterPreferences(),
    ): Pair<Mooshimeter, FakeMeterTransport> {
        val transport = FakeMeterTransport(backgroundScope, replyDelayMillis = 0)
        val link = MeterLink(transport, backgroundScope, cache = InMemoryTreeCache())
        link.start()
        val meter = Mooshimeter(link, backgroundScope) { prefs }
        assertTrue(meter.initialize() is TreeAttachResult.Success)
        return meter to transport
    }

    @Test
    fun `initialize reads identity and configuration off the meter`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            val state = meter.state.value

            assertEquals("Simulated", state.name)
            assertEquals(8, state.pcbVersion)
            assertTrue("battery should be plausible", state.batteryVolts in 2.0f..3.2f)
            assertEquals(listOf("125", "250", "500", "1000", "2000", "4000", "8000"), state.sampleRates)
            assertEquals(listOf("32", "64", "128", "256"), state.bufferDepths)
        }

    @Test
    fun `input lists are built from the tree, with AC variants only where RMS applies`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            val ch1 = meter.state.value.inputs[Channel.CH1]!!

            val names = ch1.map { it.name }
            assertTrue("$names", names.contains("CURRENT DC"))
            assertTrue("$names", names.contains("CURRENT AC"))
            assertTrue("$names", names.contains("RESISTANCE"))
            assertTrue("$names", names.contains("DIODE DROP"))
            // Resistance has no meaningful AC variant, so it must appear exactly once.
            assertEquals(1, names.count { it.startsWith("RESISTANCE") })

            assertEquals("A", ch1.first { it.name == "CURRENT DC" }.units)
            assertEquals("Ω", ch1.first { it.name == "RESISTANCE" }.units)
            assertEquals("K", ch1.first { it.name.contains("TEMPERATURE") }.units)
        }

    @Test
    fun `ranges carry the firmware's own maxima with SI labels`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            val resistance = meter.state.value.inputs[Channel.CH1]!!
                .first { it.name == "RESISTANCE" }

            assertEquals(listOf(1000f, 100000f, 10000000f), resistance.ranges.map { it.max })
            assertEquals(listOf("1kΩ", "100kΩ", "10MΩ"), resistance.ranges.map { it.label })
        }

    @Test
    fun `selecting an input writes mapping and analysis together`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, transport) = connected()
            val inputs = meter.state.value.inputs[Channel.CH1]!!
            val acIndex = inputs.indexOfFirst { it.name == "CURRENT AC" }

            meter.setInput(Channel.CH1, acIndex)

            assertTrue(transport.requestLog.any { it.startsWith("WRITE CH1:MAPPING") })
            assertTrue(transport.requestLog.any { it.startsWith("WRITE CH1:ANALYSIS") })
            assertEquals("RMS", meter.link.tree.chosenName("CH1:ANALYSIS"))
            assertEquals("CURRENT AC", meter.selectedInput(Channel.CH1)?.name)
        }

    @Test
    fun `a reading carries the units and range of its input`() =
        runTest(UnconfinedTestDispatcher()) {
            // Autorange off, so the range stays where initialize left it.
            val (meter, _) = connected(
                MeterPreferences(autoRange = mapOf(Channel.CH1 to false, Channel.CH2 to false)),
            )
            meter.setStreaming(true)

            val reading = meter.readingFor(Channel.CH2)
            assertEquals("V", reading.units)
            // The 1.2 V range times the 1.1 display factor.
            assertEquals(1.32f, reading.max, 1e-4f)
            assertTrue("got '$reading'", reading.toString().endsWith("V"))
        }

    /**
     * The meter reports Kelvin; the display must not. The range is converted *relatively* —
     * using the absolute conversion on a span would shift it by 273.15.
     */
    @Test
    fun `temperature is converted for display in both unit systems`() =
        runTest(UnconfinedTestDispatcher()) {
            val (celsius, _) = connected(MeterPreferences(useFahrenheit = false))
            val tempIndex = celsius.state.value.inputs[Channel.CH1]!!
                .indexOfFirst { it.name.contains("TEMPERATURE") }
            celsius.setInput(Channel.CH1, tempIndex)
            celsius.setStreaming(true)

            val c = celsius.readingFor(Channel.CH1)
            assertEquals("C", c.units)
            assertTrue("expected room temperature, got ${c.value}", c.value in 15f..30f)
            assertEquals("range must convert relatively", 385f, c.max, 1f)

            val (fahrenheit, _) = connected(MeterPreferences(useFahrenheit = true))
            fahrenheit.setInput(Channel.CH1, tempIndex)
            fahrenheit.setStreaming(true)

            val f = fahrenheit.readingFor(Channel.CH1)
            assertEquals("F", f.units)
            assertTrue("expected room temperature in F, got ${f.value}", f.value in 60f..90f)
        }

    @Test
    fun `zeroing stores the present value then clears it`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            meter.setStreaming(true)

            assertEquals(0f, meter.state.value.offsets[Channel.CH2])
            meter.toggleZero(Channel.CH2)

            val stored = meter.state.value.offsets[Channel.CH2]!!
            assertTrue("expected the live reading to be stored, got $stored", stored != 0f)
            // A zeroed channel reads near zero.
            assertTrue(kotlin.math.abs(meter.readingFor(Channel.CH2).value) < 0.2f)

            meter.toggleZero(Channel.CH2)
            assertEquals(0f, meter.state.value.offsets[Channel.CH2])
        }

    /**
     * End-to-end autoranging: the simulated cell reads about 1.48 V, which overruns the 1.2 V
     * range (1.1 x 1.2 = 1.32), so streaming must move CH2 up to the 60 V range on its own.
     */
    @Test
    fun `autorange steps up when the live reading overruns the range`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            assertEquals("starts on the small range", 0, meter.state.value.selectedRange[Channel.CH2])

            meter.setStreaming(true)

            assertEquals("should have stepped up", 1, meter.state.value.selectedRange[Channel.CH2])
            assertEquals(66f, meter.readingFor(Channel.CH2).max, 1e-3f)
            // And it settles there rather than oscillating.
            assertEquals(1, meter.state.value.selectedRange[Channel.CH2])
        }

    @Test
    fun `autorange leaves the range alone when disabled`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected(
                MeterPreferences(autoRange = mapOf(Channel.CH1 to false, Channel.CH2 to false)),
            )
            meter.setStreaming(true)
            assertEquals(0, meter.state.value.selectedRange[Channel.CH2])
        }

    @Test
    fun `the math channel reports invalid inputs until the units line up`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            meter.setMathMode(MathMode.REAL_POWER)
            meter.setStreaming(true)

            // Defaults are CH1 current and CH2 voltage, which is exactly what power needs.
            assertEquals("W", meter.readingFor(Channel.MATH).units)

            // Switch CH1 to resistance and the mode becomes meaningless.
            val resIndex = meter.state.value.inputs[Channel.CH1]!!
                .indexOfFirst { it.name == "RESISTANCE" }
            meter.setInput(Channel.CH1, resIndex)

            val invalid = meter.readingFor(Channel.MATH)
            assertEquals(Mooshimeter.INVALID_INPUTS, invalid.units)
            // Zero max means toString shows the units alone — the placeholder mechanism.
            assertEquals(Mooshimeter.INVALID_INPUTS, invalid.toString())
        }

    @Test
    fun `continuity tracks the diode reading across the 100 mV threshold`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            meter.setStreaming(true)

            // Default input is current, so no continuity regardless of value.
            assertEquals(false, meter.shouldSoundContinuity())

            val diodeIndex = meter.state.value.inputs[Channel.CH1]!!
                .indexOfFirst { it.name == "DIODE DROP" }
            meter.setInput(Channel.CH1, diodeIndex)
            meter.setStreaming(true)

            // A full short/open cycle of the simulated probes, sampled every 100 ms.
            val observed = mutableListOf<Pair<Float, Boolean>>()
            meter.link.valuesOf("CH1:VALUE").take(90).collect { value ->
                observed += value.asFloat!! to meter.shouldSoundContinuity()
            }

            assertTrue("the probes should short at some point", observed.any { it.second })
            assertTrue("and open again", observed.any { !it.second })
            // The buzzer must follow the threshold exactly rather than lagging behind it.
            observed.forEach { (value, sounding) ->
                assertEquals("at $value V", value < Mooshimeter.CONTINUITY_THRESHOLD_VOLTS, sounding)
            }
        }

    @Test
    fun `logging status maps to the firmware's table`() = runTest(UnconfinedTestDispatcher()) {
        val (meter, _) = connected()
        assertEquals("OK", meter.loggingStatusMessage(0))
        assertEquals("NO MEDIA", meter.loggingStatusMessage(1))
        assertEquals("END OF FILE", meter.loggingStatusMessage(5))
        assertEquals("UNKNOWN", meter.loggingStatusMessage(99))
        // The simulator models a card with files on it, so it reports OK. Any non-zero status
        // is what the logging controls surface in place of a switch that would do nothing.
        assertEquals(0, meter.state.value.loggingStatus)
    }

    /**
     * A real Mooshimeter hangs up after about 20 seconds of silence from the phone — it assumes
     * the link has gone phantom. The first connection to actual hardware dropped at 32 s with
     * status 19, "peer closed", because this was missing. Nothing in a simulator-only test suite
     * can notice that, so the heartbeat itself is what gets asserted here.
     */
    @Test
    fun `a heartbeat keeps reading the meter so it does not hang up`() =
        runTest(UnconfinedTestDispatcher()) {
            val (_, transport) = connected()
            transport.requestLog.clear()

            // Three heartbeat periods, with the meter's own patience as the yardstick: there
            // must never be a 20 s stretch with no traffic.
            advanceTimeBy(Mooshimeter.HEARTBEAT_PERIOD_MILLIS * 3)

            val beats = transport.requestLog.count { it == "READ ${Mooshimeter.PCB_VERSION}" }
            assertTrue("expected roughly three heartbeats, got $beats", beats >= 3)
        }

    @Test
    fun `the logging interval is stored in whole seconds`() = runTest(UnconfinedTestDispatcher()) {
        val (meter, _) = connected()
        meter.setLoggingIntervalSeconds(15)
        assertEquals(15, meter.state.value.loggingIntervalSeconds)

        // Below a second is not representable on the wire; the Java's millisecond API divided
        // by 1000 and silently recorded zero (MooshimeterDevice.java:792).
        meter.setLoggingIntervalSeconds(0)
        assertEquals(1, meter.state.value.loggingIntervalSeconds)
    }

    @Test
    fun `battery fraction tracks the documented volts-to-percent mapping`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()
            assertNotNull(meter.state.value.batteryVolts)
            // 2.95 V on a 2.0..3.0 span is most of the way full.
            assertTrue(meter.state.value.batteryFraction > 0.8f)
        }

    @Test
    fun `reboot and shipping mode are the two choices of one node`() =
        runTest(UnconfinedTestDispatcher()) {
            val (rebooting, rebootingTransport) = connected()
            assertTrue(rebooting.canReboot)
            assertTrue(rebooting.reboot())
            assertTrue(
                rebootingTransport.requestLog.toString(),
                rebootingTransport.requestLog.contains("WRITE REBOOT = IntVal(value=0)"),
            )

            val (hibernating, hibernatingTransport) = connected()
            assertTrue(hibernating.enterShippingMode())
            assertTrue(
                hibernatingTransport.requestLog.toString(),
                hibernatingTransport.requestLog.contains("WRITE REBOOT = IntVal(value=1)"),
            )
        }

    /**
     * The meter acts on the byte before it could acknowledge it, so waiting for the echo would
     * always burn the full 2 s timeout and log a "meter did not answer" for a command that
     * worked. Virtual time is what makes that observable: an awaited write would show up here
     * as the clock jumping two seconds.
     */
    @Test
    fun `a reboot does not wait for an acknowledgement that never comes`() =
        runTest(UnconfinedTestDispatcher()) {
            val (meter, _) = connected()

            val before = currentTime
            meter.reboot()
            val elapsed = currentTime - before

            assertTrue(
                "reboot waited ${elapsed}ms; it must not await an echo",
                elapsed < MeterLink.DEFAULT_TIMEOUT.inWholeMilliseconds,
            )
        }

    /** Once told to go, the meter stops answering — which is how the app learns it has gone. */
    @Test
    fun `the meter falls silent after a power command`() = runTest(UnconfinedTestDispatcher()) {
        val (meter, transport) = connected()
        meter.setStreaming(true)
        assertTrue(transport.snapshot("CH2:VALUE") != null)

        meter.enterShippingMode()
        assertTrue(transport.poweredOff)

        transport.requestLog.clear()
        assertNull("a hibernating meter answers nothing", meter.link.read("PCB_VERSION"))
    }

    /** Firmware without the node must not be offered the command at all. */
    @Test
    fun `an older firmware without a REBOOT node reports it cannot`() =
        runTest(UnconfinedTestDispatcher()) {
            val root = SimulatedTree.root()
            val pruned = ConfigNode(
                root.type,
                root.name,
                root.children.filterNot { it.name == Mooshimeter.REBOOT },
            )
            val transport = FakeMeterTransport(backgroundScope, root = pruned, replyDelayMillis = 0)
            val link = MeterLink(transport, backgroundScope, cache = InMemoryTreeCache())
            link.start()
            val meter = Mooshimeter(link, backgroundScope)
            assertTrue(meter.initialize() is TreeAttachResult.Success)

            assertEquals(false, meter.canReboot)
            assertEquals(false, meter.reboot())
            assertTrue(transport.requestLog.none { it.startsWith("WRITE REBOOT") })
        }

    /**
     * The value is an index into the chooser's children, so which number hibernates the meter is
     * firmware's to decide, not a constant. Against a tree that lists SHIPMODE first, the Java's
     * hardcoded 1 would reboot a meter the user asked to hibernate — so resolve by name.
     */
    @Test
    fun `shipping mode follows the child name, not the Java's index`() =
        runTest(UnconfinedTestDispatcher()) {
            val root = SimulatedTree.root()
            val reversed = ConfigNode(
                root.type,
                root.name,
                root.children.map {
                    if (it.name != Mooshimeter.REBOOT) it
                    else ConfigNode(it.type, it.name, it.children.reversed())
                },
            )
            val transport = FakeMeterTransport(backgroundScope, root = reversed, replyDelayMillis = 0)
            val link = MeterLink(transport, backgroundScope, cache = InMemoryTreeCache())
            link.start()
            val meter = Mooshimeter(link, backgroundScope)
            assertTrue(meter.initialize() is TreeAttachResult.Success)

            assertTrue(meter.enterShippingMode())
            assertTrue(
                transport.requestLog.toString(),
                transport.requestLog.contains("WRITE REBOOT = IntVal(value=0)"),
            )
        }
}
