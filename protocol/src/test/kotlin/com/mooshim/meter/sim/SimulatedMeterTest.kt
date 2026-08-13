package com.mooshim.meter.sim

import com.mooshim.meter.protocol.InMemoryTreeCache
import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.NodeType
import com.mooshim.meter.protocol.NodeValue
import com.mooshim.meter.protocol.TreeAttachResult
import com.mooshim.meter.protocol.TreeSource
import com.mooshim.meter.protocol.asFloat
import com.mooshim.meter.protocol.asInt
import com.mooshim.meter.protocol.asString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end exercise of the whole protocol stack against the simulated meter.
 *
 * Because the simulator is a Transport rather than a fake device, this drives the real
 * framing, reassembly, value codec and ConfigTree — the same code paths a physical meter uses.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatedMeterTest {

    /**
     * Both the link's collector and the simulator's stream loop run forever by design, so they
     * belong in backgroundScope — runTest waits for coroutines in the test scope itself and
     * would simply hang.
     */
    private fun TestScope.harness(
        cache: InMemoryTreeCache = InMemoryTreeCache(),
    ): Pair<MeterLink, FakeMeterTransport> {
        val transport = FakeMeterTransport(backgroundScope, replyDelayMillis = 0)
        val link = MeterLink(transport, backgroundScope, cache = cache)
        link.start()
        return link to transport
    }

    @Test
    fun `the tree handshake downloads decodes and caches`() = runTest(UnconfinedTestDispatcher()) {
        val (link, transport) = harness()

        val result = link.attachTree()
        assertTrue("attach failed: $result", result is TreeAttachResult.Success)
        result as TreeAttachResult.Success

        assertEquals("CRC must match what the meter reported", transport.crc, result.crc)
        assertEquals(TreeSource.DOWNLOAD, result.source)
        assertTrue("a real tree has many nodes", result.codedNodes > 20)
        assertTrue("and fits the 128-code budget", result.codedNodes <= 128)

        // The phone's tree now matches the meter's.
        assertNotNull(link.tree.node("CH1:VALUE"))
        assertNotNull(link.tree.node("SAMPLING:RATE"))
        // Resistance is not under the channel: real firmware keeps one shared copy at the top
        // of the tree and points each channel at it with a LINK, whose own name is the target.
        val shared = link.tree.node("CH1:MAPPING:SHARED")
        assertNotNull(shared)
        assertEquals(NodeType.LINK, shared!!.type)
        assertEquals(link.tree.node("SHARED"), link.tree.resolve(shared))
        assertNotNull(link.tree.node("SHARED:RESISTANCE"))

    }

    /**
     * The blob is several kB delivered 19 bytes at a time, so this is genuine multi-packet
     * reassembly, not a single-packet shortcut.
     */
    @Test
    fun `the tree arrives across many packets`() = runTest(UnconfinedTestDispatcher()) {
        val (link, transport) = harness()
        assertTrue(
            "blob of ${transport.blobSize} bytes should need many packets",
            transport.blobSize > 19 * 5,
        )
        assertTrue(link.attachTree() is TreeAttachResult.Success)
    }

    @Test
    fun `a second attach is served from cache without re-downloading`() =
        runTest(UnconfinedTestDispatcher()) {
            val cache = InMemoryTreeCache()

            // First connection populates the cache.
            val (firstLink, _) = harness(cache)
            firstLink.attachTree()

            // A second meter with the same firmware, so the same tree CRC.
            val (link, second) = harness(cache)
            val result = link.attachTree()

            assertTrue(result is TreeAttachResult.Success)
            assertEquals(TreeSource.CACHE, (result as TreeAttachResult.Success).source)
            // ADMIN:TREE must not have been requested the second time.
            assertTrue(
                "cached attach should not download the tree, asked: ${second.requestLog}",
                second.requestLog.none { it == "READ ADMIN:TREE" },
            )
        }

    @Test
    fun `reads return the meter's values`() = runTest(UnconfinedTestDispatcher()) {
        val (link, transport) = harness()
        link.attachTree()

        assertEquals(8, link.read("PCB_VERSION")?.asInt)
        assertEquals("Simulated", link.read("NAME")?.asString)
        assertTrue((link.read("BAT_V")?.asFloat ?: 0f) > 2.0f)

    }

    @Test
    fun `writes are applied and echoed back`() = runTest(UnconfinedTestDispatcher()) {
        val (link, transport) = harness()
        link.attachTree()

        assertEquals(3, link.write("SAMPLING:DEPTH", NodeValue.IntVal(3))?.asInt)
        assertEquals(NodeValue.IntVal(3), transport.snapshot("SAMPLING:DEPTH"))
        assertEquals("256", link.tree.chosenName("SAMPLING:DEPTH"))

    }

    @Test
    fun `the string command interface reads and writes`() = runTest(UnconfinedTestDispatcher()) {
        val (link, transport) = harness()
        link.attachTree()

        assertEquals(5, link.command("SAMPLING:RATE 5")?.asInt)
        assertEquals("4000", link.tree.chosenName("SAMPLING:RATE"))
        assertEquals(5, link.command("sampling:rate")?.asInt)
        assertNull("unknown paths must not throw", link.command("NO:SUCH:NODE"))

    }

    @Test
    fun `a name round-trips through the trailing-NUL write path`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()

            // Names are the only VAL_STR the app writes, and the write path appends a NUL the
            // length prefix does not count.
            assertEquals("Bench", link.write("NAME", NodeValue.StringVal("Bench"))?.asString)
            assertEquals("Bench", link.read("NAME")?.asString)

        }

    @Test
    fun `setting the trigger to continuous streams samples`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()

            link.write("SAMPLING:TRIGGER", NodeValue.IntVal(2), awaitEcho = false)

            val samples = link.valuesOf("CH2:VALUE").take(5).toList()
            assertEquals(5, samples.size)
            // A AA cell on the voltage input: around 1.5 V with a little movement.
            samples.forEach {
                val v = it.asFloat!!
                assertTrue("implausible sample $v", v in 1.3f..1.7f)
            }
            assertTrue("samples should not all be identical", samples.distinct().size > 1)

        }

    @Test
    fun `switching input changes what the channel reports`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()

            // Two writes, as real firmware needs: aim CH1 at the shared subtree (index 2,
            // the LINK), then aim the shared chooser at resistance (index 1).
            link.write("SHARED", NodeValue.IntVal(1))
            link.write("CH1:MAPPING", NodeValue.IntVal(2))
            assertEquals("SHARED", link.tree.chosenName("CH1:MAPPING"))
            assertEquals("RESISTANCE", link.tree.selectedName("CH1:MAPPING"))

            link.write("SAMPLING:TRIGGER", NodeValue.IntVal(2), awaitEcho = false)

            // The simulated probes short periodically so the continuity buzzer is reachable
            // without hardware, so resistance spans a dead short to about 1k across a cycle.
            val readings = link.valuesOf("CH1:VALUE").take(90).toList().map { it.asFloat!! }
            assertTrue(
                "expected an open-circuit reading near 1k, got ${readings.max()}",
                readings.max() in 900f..1100f,
            )
            assertTrue(
                "expected a shorted reading near zero, got ${readings.min()}",
                readings.min() < 5f,
            )
        }

    /**
     * The reason `refreshAll()` was not ported. It read every short code from 3 upward
     * (ConfigTree.java:697-707), which on this firmware would sweep across LOG:POLLDIR and
     * LOG:STREAM:*, where a read is not a passive operation. The fixed list must stay away from
     * them, and now that the simulator actually has those nodes this asserts something.
     */
    @Test
    fun `initial state reads never touch the log stream nodes`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()

            val state = link.readInitialState()
            assertTrue("should have read the basics", state.containsKey("PCB_VERSION"))
            assertTrue(state.containsKey("CH1:VALUE"))

            assertNotNull("the subtree is present to be avoided", link.tree.node("LOG:STREAM:INDEX"))
            assertTrue(
                "must not have touched a node whose read has side effects",
                transport.requestLog.none {
                    it.contains("LOG:STREAM") || it.contains("LOG:POLLDIR")
                },
            )
        }

    @Test
    fun `absent nodes are skipped rather than throwing`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()

            val state = link.readInitialState(listOf("PCB_VERSION", "NOT:A:REAL:NODE", "BAT_V"))
            assertEquals(setOf("PCB_VERSION", "BAT_V"), state.keys)
            assertTrue(transport.requestLog.none { it.contains("NOT:A:REAL") })
        }

    @Test
    fun `reading an unknown path fails without touching the transport`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport) = harness()
            link.attachTree()
            val before = transport.requestLog.size

            assertNull(link.read("NO:SUCH:NODE"))
            assertEquals(before, transport.requestLog.size)

        }
}
