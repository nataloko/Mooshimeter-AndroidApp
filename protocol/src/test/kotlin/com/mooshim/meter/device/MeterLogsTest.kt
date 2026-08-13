package com.mooshim.meter.device

import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.asInt
import com.mooshim.meter.sim.FakeMeterTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A [LogSink] that keeps everything in memory, so the download path needs no filesystem. */
private class MemorySink(initial: ByteArray = ByteArray(0)) : LogSink {
    private val buffer = java.io.ByteArrayOutputStream().apply { write(initial) }
    var closed = false
        private set

    override val bytesWritten: Long get() = buffer.size().toLong()
    override fun append(bytes: ByteArray) { buffer.write(bytes) }
    override fun close() { closed = true }
    fun bytes(): ByteArray = buffer.toByteArray()
    fun text(): String = String(bytes(), Charsets.UTF_8)
}

/**
 * The log subtree end to end, over the real wire protocol.
 *
 * Worth stating plainly: the simulator on the other end implements a protocol reconstructed
 * from the shipping v1.0.55 dex, not from documentation. These tests prove this app is
 * self-consistent with that reconstruction — they cannot prove the reconstruction matches any
 * particular firmware. That check needs a meter, and the protocol console is what makes it a
 * one-glance job.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeterLogsTest {

    /** Both the link pump and the simulator's timers run forever, so they go in backgroundScope. */
    private suspend fun TestScope.harness(): Triple<MeterLink, FakeMeterTransport, MeterLogs> {
        val transport = FakeMeterTransport(backgroundScope, replyDelayMillis = 0)
        val link = MeterLink(transport, backgroundScope)
        link.start()
        link.attachTree()
        val logs = MeterLogs(link, backgroundScope)
        logs.start()
        return Triple(link, transport, logs)
    }

    @Test
    fun `polling lists the meter's files`() = runTest(UnconfinedTestDispatcher()) {
        val (_, _, logs) = harness()
        logs.poll()

        val directory = logs.directory.value
        assertEquals(2, directory.size)
        assertEquals(listOf(1, 2), directory.map { it.index })
        assertEquals(1_700_000_000, directory[0].endTimeUtc)
        assertTrue("a listed file should have a size", directory.all { it.bytes > 0 })
    }

    @Test
    fun `a second poll does not duplicate entries`() = runTest(UnconfinedTestDispatcher()) {
        val (_, _, logs) = harness()
        logs.poll()
        logs.poll()

        assertEquals(2, logs.directory.value.size)
    }

    @Test
    fun `a download reassembles the whole file`() = runTest(UnconfinedTestDispatcher()) {
        val (_, _, logs) = harness()
        logs.poll()

        val entry = logs.directory.value.first()
        val sink = MemorySink()
        logs.download(entry, sink)
        delay(SETTLE_MILLIS)

        val state = logs.download.value
        assertNotNull(state)
        assertTrue("download should report finished", state!!.finished)
        assertEquals(entry.bytes.toLong(), sink.bytesWritten)
        assertEquals(1f, state.fraction, 0f)
        assertTrue("the sink is closed once complete", sink.closed)
        assertTrue("the payload is the meter's CSV", sink.text().startsWith("Time [UTC]"))
    }

    /**
     * The reason `LOG:STREAM:OFFSET` exists: at 19 payload bytes a megabyte takes minutes, so a
     * download interrupted by a dropped link has to pick up where it stopped rather than start
     * over. Resuming is expressed entirely as the sink's existing length — no separate
     * bookkeeping to get out of step with the file on disk.
     */
    @Test
    fun `a download resumes from what is already on disk`() = runTest(UnconfinedTestDispatcher()) {
        val (_, _, logs) = harness()
        logs.poll()
        val entry = logs.directory.value.first()

        // Fetch it whole once, to have something to compare against.
        val whole = MemorySink()
        logs.download(entry, whole)
        delay(SETTLE_MILLIS)
        val complete = whole.bytes()

        // Now pretend we were interrupted a third of the way through.
        val resumed = MemorySink(complete.copyOfRange(0, entry.bytes / 3))
        logs.download(entry, resumed)
        delay(SETTLE_MILLIS)

        assertTrue(logs.download.value!!.finished)
        assertEquals(entry.bytes.toLong(), resumed.bytesWritten)
        assertArrayEquals("resuming must not corrupt the file", complete, resumed.bytes())
    }

    @Test
    fun `an already complete file finishes without asking the meter`() =
        runTest(UnconfinedTestDispatcher()) {
            val (_, transport, logs) = harness()
            logs.poll()
            val entry = logs.directory.value.first()

            transport.requestLog.clear()
            logs.download(entry, MemorySink(ByteArray(entry.bytes)))
            delay(SETTLE_MILLIS)

            assertTrue(logs.download.value!!.finished)
            assertTrue(
                "nothing should have been asked of the meter",
                transport.requestLog.none { it.contains("STREAM") },
            )
        }

    @Test
    fun `cancelling stops the stream and keeps what arrived`() =
        runTest(UnconfinedTestDispatcher()) {
            val (_, transport, logs) = harness()
            logs.poll()

            val big = logs.directory.value.maxBy { it.bytes }
            val sink = MemorySink()
            logs.download(big, sink)
            // Long enough for a few chunks, far short of the whole file.
            delay(20)
            logs.cancel()
            val atCancel = sink.bytesWritten
            delay(SETTLE_MILLIS)

            val state = logs.download.value!!
            assertTrue("cancelled", state.cancelled)
            assertFalse("and not finished", state.finished)
            assertTrue("some bytes arrived", atCancel > 0)
            assertTrue("but not all of them", atCancel < big.bytes)
            assertEquals("and none arrive after the cancel", atCancel, sink.bytesWritten)
            assertTrue(
                "cancel is a write of -1 to STREAM:INDEX",
                transport.requestLog.any {
                    it.contains("LOG:STREAM:INDEX") && it.contains("-1")
                },
            )
        }

    /**
     * The one thing about downloading that the wire format cannot survive on its own: a value
     * over 19 bytes continues in packets that carry no node code, so a sample notification
     * landing mid-blob is indistinguishable from more log data. A real meter interleaves them
     * and splices ADC samples into the CSV. Sampling therefore has to stop for the duration.
     */
    @Test
    fun `a download pauses sampling and restores it afterwards`() =
        runTest(UnconfinedTestDispatcher()) {
            val (link, transport, logs) = harness()
            link.write("SAMPLING:TRIGGER", com.mooshim.meter.protocol.NodeValue.IntVal(2))
            logs.poll()
            val entry = logs.directory.value.first()
            transport.requestLog.clear()

            logs.download(entry, MemorySink())
            val pausedBeforeStreaming = transport.requestLog
                .indexOfFirst { it == "WRITE SAMPLING:TRIGGER = IntVal(value=0)" }
            val streamStarted = transport.requestLog
                .indexOfFirst { it.startsWith("WRITE LOG:STREAM:INDEX") }
            assertTrue("sampling must stop first, got ${'$'}{transport.requestLog}",
                pausedBeforeStreaming in 0 until streamStarted)

            delay(SETTLE_MILLIS)
            assertTrue(logs.download.value!!.finished)
            assertEquals("streaming must be put back", 2, link.tree.value("SAMPLING:TRIGGER")?.asInt)
        }

    @Test
    fun `cancelling also restores sampling`() = runTest(UnconfinedTestDispatcher()) {
        val (link, _, logs) = harness()
        link.write("SAMPLING:TRIGGER", com.mooshim.meter.protocol.NodeValue.IntVal(2))
        logs.poll()

        logs.download(logs.directory.value.maxBy { it.bytes }, MemorySink())
        delay(20)
        logs.cancel()

        assertEquals(2, link.tree.value("SAMPLING:TRIGGER")?.asInt)
    }

    @Test
    fun `deleting removes the file from the meter`() = runTest(UnconfinedTestDispatcher()) {
        val (_, _, logs) = harness()
        logs.poll()

        logs.delete(logs.directory.value.first())
        assertEquals(listOf(2), logs.directory.value.map { it.index })

        // And the meter agrees: a fresh poll does not bring it back.
        logs.poll()
        assertEquals(listOf(2), logs.directory.value.map { it.index })
    }

    @Test
    fun `download is unsupported when the firmware lacks the subtree`() =
        runTest(UnconfinedTestDispatcher()) {
            val transport = FakeMeterTransport(backgroundScope, replyDelayMillis = 0)
            val link = MeterLink(transport, backgroundScope)
            // No attachTree(), so only the bootstrap ADMIN nodes exist — the same shape as
            // firmware with no LOG: subtree at all.
            assertFalse(MeterLogs(link, backgroundScope).downloadSupported)
        }

    private fun assertArrayEquals(message: String, expected: ByteArray, actual: ByteArray) =
        org.junit.Assert.assertArrayEquals(message, expected, actual)

    private companion object {
        /** Comfortably longer than the simulator needs to stream its largest file. */
        const val SETTLE_MILLIS = 30_000L
    }
}
