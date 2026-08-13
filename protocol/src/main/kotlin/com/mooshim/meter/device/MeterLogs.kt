package com.mooshim.meter.device

import com.mooshim.meter.protocol.MeterLink
import com.mooshim.meter.protocol.MeterLog
import com.mooshim.meter.protocol.NodeValue
import com.mooshim.meter.protocol.asBytes
import com.mooshim.meter.protocol.asInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One log file on the meter's SD card. */
data class LogEntry(
    val index: Int,
    /** UTC seconds of the last sample in the file. */
    val endTimeUtc: Int,
    val bytes: Int,
)

/** Where downloaded bytes go. Keeps this file free of `java.io`, and unit-testable. */
interface LogSink {
    /** Bytes already stored, which is where a resumed download picks up. */
    val bytesWritten: Long
    fun append(bytes: ByteArray)
    fun close()
}

data class LogDownloadState(
    val entry: LogEntry,
    val bytesWritten: Long,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
) {
    val fraction: Float
        get() = if (entry.bytes <= 0) 0f else (bytesWritten.toFloat() / entry.bytes).coerceIn(0f, 1f)
}

/**
 * Directory listing and download for the meter's on-board logs.
 *
 * The whole subtree is reverse-engineered: node names come from the shipping v1.0.55 dex string
 * pool, the sequencing from its `MooshimeterDevice.downloadLog` and the notification handlers
 * it installs. Two details in particular were read out of that code rather than guessed, and
 * both are load-bearing:
 *
 *  - **Directory entries arrive as ordered triples.** `LOG:INFO:INDEX` starts a new entry;
 *    `END_TIME` and `N_BYTES` then fill in the one it started (`MooshimeterDevice$25-$27`).
 *    A triple that arrives out of order would silently attach to the wrong file.
 *  - **There is no end-of-file marker.** v1.0.55 decides a download is done by comparing bytes
 *    on disk against `LOG:INFO:N_BYTES` (`MooshimeterDevice$28.onReceived`). So does this.
 *
 * Resume falls out of the same rule: the meter is told `LOG:STREAM:OFFSET <bytes already on
 * disk>` before `LOG:STREAM:INDEX <n>`, which is why a part-downloaded file needs no separate
 * bookkeeping. At 19 payload bytes a megabyte takes 7-25 minutes, so resume is not a luxury.
 */
class MeterLogs(
    private val link: MeterLink,
    private val scope: CoroutineScope,
) {
    /** False when the firmware has only the recording half of the subtree, or none of it. */
    val downloadSupported: Boolean
        get() = DOWNLOAD_NODES.all { link.tree.node(it) != null }

    private val _directory = MutableStateFlow<List<LogEntry>>(emptyList())
    val directory: StateFlow<List<LogEntry>> = _directory.asStateFlow()

    private val _polling = MutableStateFlow(false)
    val polling: StateFlow<Boolean> = _polling.asStateFlow()

    private val _download = MutableStateFlow<LogDownloadState?>(null)
    val download: StateFlow<LogDownloadState?> = _download.asStateFlow()

    private var pending: PartialEntry? = null
    private var sink: LogSink? = null
    private var listener: Job? = null

    /** The sampling trigger to put back once a download finishes. Null when not downloading. */
    private var samplingToRestore: Int? = null

    private class PartialEntry(val index: Int, var endTimeUtc: Int? = null, var bytes: Int? = null)

    /** Begins following the log notifications. Idempotent. */
    fun start() {
        if (listener != null || !downloadSupported) return
        val codes = DIRECTORY_NODES.plus(STREAM_DATA)
            .mapNotNull { path -> link.tree.node(path)?.code?.let { it to path } }
            .toMap()

        listener = scope.launch {
            link.updates.collect { update ->
                when (codes[update.code]) {
                    INFO_INDEX -> onIndex(update.value)
                    INFO_END_TIME -> pending?.endTimeUtc = update.value.asInt
                    INFO_N_BYTES -> onBytes(update.value)
                    STREAM_DATA -> onData(update.value)
                    else -> Unit
                }
            }
        }
    }

    fun stop() {
        listener?.cancel()
        listener = null
        // Deliberately not resuming sampling here: stop() runs as the session is torn down, so
        // there is no link left to write to. A download abandoned by disconnecting leaves the
        // meter paused, which the next connect corrects.
        samplingToRestore = null
        closeSink()
    }

    /**
     * Asks the meter to re-announce its directory.
     *
     * The listing is not acknowledged and has no terminator, so the caller decides when it has
     * heard enough — [polling] stays true until [finishPolling] is called.
     */
    suspend fun poll() {
        if (!downloadSupported) return
        _directory.value = emptyList()
        pending = null
        _polling.value = true
        link.write(POLLDIR, NodeValue.IntVal(1), awaitEcho = false)
    }

    fun finishPolling() {
        _polling.value = false
    }

    /**
     * Starts or resumes a download into [sink].
     *
     * The offset is [LogSink.bytesWritten], so handing back a sink over a part-written file
     * resumes it. Writing OFFSET before INDEX is the order v1.0.55 uses, and the only order
     * that can work: INDEX is what starts the stream.
     */
    suspend fun download(entry: LogEntry, into: LogSink) {
        if (!downloadSupported) return
        closeSink()
        sink = into

        val already = into.bytesWritten
        if (already >= entry.bytes) {
            _download.value = LogDownloadState(entry, already, finished = true)
            closeSink()
            return
        }

        _download.value = LogDownloadState(entry, already)
        pauseSampling()
        link.write(STREAM_OFFSET, NodeValue.IntVal(already.toInt()), awaitEcho = false)
        link.write(STREAM_INDEX, NodeValue.IntVal(entry.index), awaitEcho = false)
    }

    /** Stops the meter mid-file. The bytes already stored stay, so it can be resumed. */
    suspend fun cancel() {
        val current = _download.value ?: return
        link.write(STREAM_INDEX, NodeValue.IntVal(CANCEL_INDEX), awaitEcho = false)
        resumeSampling()
        _download.value = current.copy(cancelled = true)
        closeSink()
    }

    /**
     * Stops the sample stream for the duration of a download, and puts it back afterwards.
     *
     * Not an optimisation — a correctness requirement. A value larger than 19 bytes is sent as
     * a first packet carrying the node's short code followed by continuation packets that carry
     * no code at all, so there is no way to tell a continuation of the log blob from a sample
     * notification that arrived in the middle of it. A real meter does interleave them: a log
     * downloaded while streaming came back with 24-bit ADC samples spliced into the CSV text
     * (`be fb ff` where "4.8" should have been), at exactly the right length to keep the file
     * size correct and hide the damage. Paused, the same file arrives byte-clean.
     */
    private suspend fun pauseSampling() {
        if (samplingToRestore != null) return
        samplingToRestore = link.tree.value(SAMPLING_TRIGGER)?.asInt ?: return
        link.write(SAMPLING_TRIGGER, NodeValue.IntVal(TRIGGER_OFF), awaitEcho = false)
    }

    private suspend fun resumeSampling() {
        val previous = samplingToRestore ?: return
        samplingToRestore = null
        link.write(SAMPLING_TRIGGER, NodeValue.IntVal(previous), awaitEcho = false)
    }

    suspend fun delete(entry: LogEntry) {
        if (!downloadSupported) return
        link.write(LOG_DELETE, NodeValue.IntVal(entry.index), awaitEcho = false)
        _directory.value = _directory.value.filterNot { it.index == entry.index }
    }

    private fun onIndex(value: NodeValue) {
        val index = value.asInt ?: return
        pending = PartialEntry(index)
    }

    private fun onBytes(value: NodeValue) {
        val partial = pending ?: return
        partial.bytes = value.asInt
        val entry = LogEntry(
            index = partial.index,
            endTimeUtc = partial.endTimeUtc ?: 0,
            bytes = partial.bytes ?: 0,
        )
        // Replace rather than append: the meter re-announces everything on each poll, and a
        // reconnect must not double the list.
        _directory.value = (_directory.value.filterNot { it.index == entry.index } + entry)
            .sortedBy { it.index }
        pending = null
    }

    private suspend fun onData(value: NodeValue) {
        val bytes = value.asBytes ?: return
        val current = _download.value ?: return
        val target = sink ?: return
        if (current.finished || current.cancelled) return

        target.append(bytes)
        val written = target.bytesWritten
        val done = written >= current.entry.bytes
        _download.value = current.copy(bytesWritten = written, finished = done)
        if (done) {
            MeterLog.current.d(TAG, "Log ${current.entry.index} complete at $written bytes")
            resumeSampling()
            closeSink()
        }
    }

    private fun closeSink() {
        sink?.let { runCatching { it.close() } }
        sink = null
    }

    companion object {
        private const val TAG = "MeterLogs"

        const val POLLDIR = "LOG:POLLDIR"
        const val INFO_INDEX = "LOG:INFO:INDEX"
        const val INFO_END_TIME = "LOG:INFO:END_TIME"
        const val INFO_N_BYTES = "LOG:INFO:N_BYTES"
        const val STREAM_INDEX = "LOG:STREAM:INDEX"
        const val STREAM_OFFSET = "LOG:STREAM:OFFSET"
        const val STREAM_DATA = "LOG:STREAM:DATA"
        const val LOG_DELETE = "LOG:DELETE"

        /** v1.0.55 cancels by writing -1, which is why STREAM:INDEX must be a signed type. */
        const val CANCEL_INDEX = -1

        const val SAMPLING_TRIGGER = "SAMPLING:TRIGGER"
        const val TRIGGER_OFF = 0

        val DIRECTORY_NODES = listOf(INFO_INDEX, INFO_END_TIME, INFO_N_BYTES)

        val DOWNLOAD_NODES = listOf(
            POLLDIR, INFO_INDEX, INFO_END_TIME, INFO_N_BYTES,
            STREAM_INDEX, STREAM_OFFSET, STREAM_DATA,
        )
    }
}
