package com.obdvis.android.ui

import android.os.SystemClock
import com.obdvis.android.data.history.ClearedCodeHistory
import com.obdvis.android.domain.Session
import com.obdvis.android.domain.health.CodeClear
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcScreenState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun autoDtcReadDue(enabled: Boolean, lastReadMs: Long?, nowMs: Long) =
    enabled && (lastReadMs == null || nowMs - lastReadMs >= 5 * 60_000L)

internal class DtcController(
    private val scope: CoroutineScope,
    private val codeHistoryStore: ClearedCodeHistory?,
    private val currentSession: () -> Session?,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private var adapterAddress: String? = null
    private val _clearHistory = MutableStateFlow<List<CodeClear>>(emptyList())
    val clearHistory = _clearHistory.asStateFlow()
    // Cached stored DTCs — shared between health analysis and DTC screen
    private var lastDtcReadMs: Long? = null
    private val _dtcResult = MutableStateFlow(DtcReadResult.UNREAD)

    private val _dtcScreenState = MutableStateFlow<DtcScreenState>(DtcScreenState.Idle)
    val dtcScreenState: StateFlow<DtcScreenState> = _dtcScreenState.asStateFlow()
    val result: DtcReadResult get() = _dtcResult.value

    fun attach(address: String) {
        adapterAddress = address
        _clearHistory.value = codeHistoryStore?.load(address).orEmpty()
    }

    fun reset() {
        adapterAddress = null
        _clearHistory.value = emptyList()
        lastDtcReadMs = null
        _dtcResult.value = DtcReadResult.UNREAD
        _dtcScreenState.value = DtcScreenState.Idle
    }

    fun readIfDue(enabled: Boolean) {
        if (autoDtcReadDue(enabled, lastDtcReadMs, elapsedMs())) readDtcs()
    }

    /** Reads DTCs from the ECU and updates the DTC screen state. */
    fun readDtcs() {
        val session = currentSession()
        if (session == null) {
            _dtcScreenState.value = DtcScreenState.Error("No active session — connect to a vehicle first.")
            return
        }
        if (_dtcScreenState.value is DtcScreenState.Clearing || _dtcScreenState.value is DtcScreenState.Reading) return
        lastDtcReadMs = elapsedMs()
        _dtcScreenState.value = DtcScreenState.Reading
        scope.launch { refreshDtcs(session, afterClear = false) }
    }

    private suspend fun refreshDtcs(session: Session, afterClear: Boolean) {
        val scan = withContext(Dispatchers.IO) {
            try {
                session.readDtcs()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                DtcReadResult.FAILED
            }
        }
        if (currentSession() !== session) return
        val result = _dtcResult.value.refreshedBy(scan, System.currentTimeMillis())
        _dtcResult.value = result
        _dtcScreenState.value = DtcScreenState.Loaded(result, justCleared = afterClear)
    }

    fun clearDtcs() {
        val session = currentSession() ?: return
        val current = _dtcScreenState.value
        if (current !is DtcScreenState.Loaded || current.result.confirmedCount == 0) return
        val address = adapterAddress

        _dtcScreenState.value = DtcScreenState.Clearing
        scope.launch {
            val cleared = withContext(Dispatchers.IO) {
                try { session.clearDtcs() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            }
            if (cleared) {
                val entry = CodeClear(System.currentTimeMillis(), current.result.confirmedCodes())
                val history = address?.let { codeHistoryStore?.prepend(it, entry) }
                if (currentSession() === session) _clearHistory.value = history ?: (listOf(entry) + _clearHistory.value)
            }
            if (currentSession() !== session) return@launch
            if (!cleared) {
                _dtcScreenState.value = DtcScreenState.Error("ECU did not acknowledge the clear command.")
                return@launch
            }
            lastDtcReadMs = elapsedMs()
            // The acknowledgement invalidates both pre-clear readings until verified.
            _dtcResult.value = _dtcResult.value.refreshedBy(DtcReadResult.FAILED, System.currentTimeMillis())
            refreshDtcs(session, afterClear = true)
        }
    }
}
