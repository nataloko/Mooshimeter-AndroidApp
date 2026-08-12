package com.mooshim.mooshimeter.device

import android.content.Context
import com.mooshim.meter.device.LogEntry
import com.mooshim.meter.device.LogSink
import java.io.File
import java.io.FileOutputStream

/**
 * Where downloaded logs live.
 *
 * `getExternalFilesDir` needs no storage permission at all on minSdk 31 — the app owns the
 * directory — and the files stay visible to a desktop over MTP, which is what people actually
 * want to do with a log. Removing the app removes them, which is the honest trade.
 */
class LogStorage(private val context: Context, private val meterAddress: String) {

    private val directory: File
        get() = File(context.getExternalFilesDir(null), "logs/${meterAddress.replace(':', '-')}")
            .apply { mkdirs() }

    fun fileFor(entry: LogEntry): File = File(directory, "log-${entry.index}.csv")

    /** Bytes already downloaded, which is exactly the resume offset. */
    fun bytesOnDisk(entry: LogEntry): Long = fileFor(entry).let { if (it.exists()) it.length() else 0L }

    fun isComplete(entry: LogEntry): Boolean = bytesOnDisk(entry) >= entry.bytes && entry.bytes > 0

    fun delete(entry: LogEntry) {
        fileFor(entry).delete()
    }

    /**
     * A sink that appends to the entry's file.
     *
     * One stream held open for the whole download, deliberately: v1.0.55 opened and closed the
     * file per chunk (`LogFile.appendToFile`), which at 19 payload bytes a packet is thousands
     * of open/close cycles per megabyte.
     */
    fun sinkFor(entry: LogEntry): LogSink = FileLogSink(fileFor(entry))

    private class FileLogSink(private val file: File) : LogSink {
        private var written = file.length()

        // Opened on the first append, so an already-complete download never creates a stream
        // it would only have to close again.
        private var stream: FileOutputStream? = null

        override val bytesWritten: Long get() = written

        override fun append(bytes: ByteArray) {
            val out = stream ?: FileOutputStream(file, /* append = */ true).also { stream = it }
            out.write(bytes)
            written += bytes.size
        }

        override fun close() {
            stream?.let {
                runCatching { it.flush() }
                runCatching { it.close() }
            }
            stream = null
        }
    }
}
