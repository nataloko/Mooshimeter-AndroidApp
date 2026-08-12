package com.mooshim.meter.protocol

/**
 * Logging seam for :protocol, which cannot use android.util.Log.
 *
 * The Android module installs an implementation at startup; tests leave the default, which
 * records nothing but can be swapped for [RecordingLog] to assert on protocol warnings.
 */
interface MeterLog {
    fun d(tag: String, message: String)
    fun w(tag: String, message: String)
    fun e(tag: String, message: String, error: Throwable? = null)

    companion object {
        @Volatile
        var current: MeterLog = NoopLog
    }
}

object NoopLog : MeterLog {
    override fun d(tag: String, message: String) = Unit
    override fun w(tag: String, message: String) = Unit
    override fun e(tag: String, message: String, error: Throwable?) = Unit
}

/** Test helper: keeps every line so protocol-level warnings can be asserted on. */
class RecordingLog : MeterLog {
    data class Line(val level: Char, val tag: String, val message: String)

    private val _lines = mutableListOf<Line>()
    val lines: List<Line> get() = _lines.toList()

    override fun d(tag: String, message: String) { _lines += Line('d', tag, message) }
    override fun w(tag: String, message: String) { _lines += Line('w', tag, message) }
    override fun e(tag: String, message: String, error: Throwable?) { _lines += Line('e', tag, message) }

    fun messages(level: Char): List<String> = _lines.filter { it.level == level }.map { it.message }
}
