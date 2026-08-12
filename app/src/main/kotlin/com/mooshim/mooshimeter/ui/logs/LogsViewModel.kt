package com.mooshim.mooshimeter.ui.logs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mooshim.meter.device.LogEntry
import com.mooshim.mooshimeter.device.MeterRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/** One row in the log list, with what this phone already holds of it. */
data class LogRow(
    val entry: LogEntry,
    val bytesOnDisk: Long,
    val complete: Boolean,
    val file: File,
) {
    val partial: Boolean get() = bytesOnDisk > 0 && !complete
}

data class LogsUiState(
    val connected: Boolean = false,
    val supported: Boolean = true,
    val polling: Boolean = false,
    val rows: List<LogRow> = emptyList(),
    val downloadingIndex: Int? = null,
    val progress: Float = 0f,
    val message: String? = null,
    val loggingOn: Boolean = false,
    val loggingStatus: Int = 0,
    val loggingStatusText: String = "",
    val intervalSeconds: Int = 1,
)

/**
 * Lists the meter's logs and downloads them.
 *
 * The download itself lives on the session, not here, so navigating away does not abandon it —
 * at 19 payload bytes per packet a large file takes minutes, which is also why the foreground
 * service matters.
 */
class LogsViewModel(
    address: String,
    repository: MeterRepository,
) : ViewModel() {

    private val session = repository.session(address)

    private val _state = MutableStateFlow(
        LogsUiState(
            connected = session != null,
            supported = session?.logs?.downloadSupported ?: false,
            message = when {
                session == null -> null
                !session.logs.downloadSupported ->
                    "This meter's firmware does not offer log download. Recording still works; " +
                        "the files can only be read by taking the card out."
                else -> null
            },
        ),
    )
    val state: StateFlow<LogsUiState> = _state.asStateFlow()

    init {
        session?.let { live ->
            viewModelScope.launch {
                live.logs.directory.collect { rebuild() }
            }
            viewModelScope.launch {
                live.logs.download.collect { download ->
                    _state.value = _state.value.copy(
                        downloadingIndex = download?.entry?.index?.takeIf {
                            !download.finished && !download.cancelled
                        },
                        progress = download?.fraction ?: 0f,
                    )
                    if (download?.finished == true) rebuild()
                }
            }
            viewModelScope.launch {
                live.meter.state.collect { meter ->
                    _state.value = _state.value.copy(
                        loggingOn = meter.loggingOn,
                        loggingStatus = meter.loggingStatus,
                        loggingStatusText = live.meter.loggingStatusMessage(meter.loggingStatus),
                        intervalSeconds = meter.loggingIntervalSeconds,
                    )
                }
            }
            if (live.logs.downloadSupported) poll()
        }
    }

    fun setLogging(on: Boolean) {
        val live = session ?: return
        viewModelScope.launch { live.meter.setLogging(on) }
    }

    fun setInterval(seconds: Int) {
        val live = session ?: return
        viewModelScope.launch { live.meter.setLoggingIntervalSeconds(seconds) }
    }

    /**
     * Asks the meter to re-announce its directory.
     *
     * The listing has no terminator — the meter simply stops notifying — so "done" is a quiet
     * period rather than an acknowledgement. Two seconds is generous for a card holding a
     * handful of files at three notifications each.
     */
    fun poll() {
        val logs = session?.logs ?: return
        viewModelScope.launch {
            _state.value = _state.value.copy(polling = true)
            logs.poll()
            delay(POLL_WINDOW_MILLIS)
            logs.finishPolling()
            _state.value = _state.value.copy(
                polling = false,
                message = if (logs.directory.value.isEmpty()) "No logs on this meter" else null,
            )
        }
    }

    fun download(row: LogRow) {
        val live = session ?: return
        viewModelScope.launch {
            live.logs.download(row.entry, live.storage.sinkFor(row.entry))
        }
    }

    fun cancel() {
        val live = session ?: return
        viewModelScope.launch {
            live.logs.cancel()
            rebuild()
        }
    }

    /** Removes the file from the meter's card and this phone's copy with it. */
    fun delete(row: LogRow) {
        val live = session ?: return
        viewModelScope.launch {
            live.logs.delete(row.entry)
            live.storage.delete(row.entry)
            rebuild()
        }
    }

    /** Throws away a partial download so the next attempt starts from the beginning. */
    fun discardLocal(row: LogRow) {
        val live = session ?: return
        live.storage.delete(row.entry)
        rebuild()
    }

    private fun rebuild() {
        val live = session ?: return
        _state.value = _state.value.copy(
            rows = live.logs.directory.value.map { entry ->
                LogRow(
                    entry = entry,
                    bytesOnDisk = live.storage.bytesOnDisk(entry),
                    complete = live.storage.isComplete(entry),
                    file = live.storage.fileFor(entry),
                )
            },
        )
    }

    private companion object {
        const val POLL_WINDOW_MILLIS = 2_000L
    }
}
