package com.obdvis.android.ui

import com.obdvis.android.domain.health.DiagnosticFinding
import com.obdvis.android.domain.health.DiagnosticSummary
import com.obdvis.android.domain.health.DiagnosticsInterpreter
import com.obdvis.android.domain.health.FindingEvent
import com.obdvis.android.domain.health.FindingRecord
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStateManager
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.health.HealthState
import com.obdvis.android.domain.health.OperatingState
import com.obdvis.android.domain.health.VehicleState
import com.obdvis.android.domain.health.WarmUpTracker
import com.obdvis.android.domain.health.recordMotionCheck
import com.obdvis.android.domain.store.SampleStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_VEHICLE_STATE_HISTORY = 300
private const val CONTINUOUS_HEALTH_CHECK_INTERVAL_MS = 1_000L
private const val PAUSED_HEALTH_CHECK_INTERVAL_MS = 30_000L

internal data class HealthSchedule(val background: Boolean, val intervalMs: Long) {
    suspend fun awaitNextCheck(schedule: StateFlow<HealthSchedule>) {
        withTimeoutOrNull(intervalMs) { schedule.first { it != this@HealthSchedule } }
    }
}

internal fun healthSchedule(foreground: Boolean, tab: ActiveTab, auto: Boolean, backgroundMs: Long) =
    HealthSchedule(!foreground, when {
        !foreground -> backgroundMs
        tab == ActiveTab.HEALTH && !auto -> PAUSED_HEALTH_CHECK_INTERVAL_MS
        else -> CONTINUOUS_HEALTH_CHECK_INTERVAL_MS
    })

internal data class DriveHealth(
    val records: List<FindingRecord>,
    val checks: Int,
    val motionCounts: Map<OperatingState, Int>,
)

internal class HealthMonitor(
    private val scope: CoroutineScope,
    private val sampleStore: SampleStore,
    private val dtcs: DtcController,
    private val autoDtcRead: StateFlow<Boolean>,
    private val notificationsEnabled: StateFlow<Boolean>,
    private val notificationMinSeverity: StateFlow<FindingSeverity>,
    private val onNotify: (List<DiagnosticFinding>) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private val notifiedFindingIds = mutableSetOf<String>()
    private val schedule = MutableStateFlow(HealthSchedule(false, CONTINUOUS_HEALTH_CHECK_INTERVAL_MS))
    private var bgHealthJob: Job? = null
    private val _pastFindings = MutableStateFlow<List<FindingRecord>>(emptyList())
    val pastFindings = _pastFindings.asStateFlow()
    private val findingStateManager = FindingStateManager()

    /** Live per-finding state — Active, fading and unconfirmed records. */
    private val _activeFindings = MutableStateFlow<Map<String, FindingRecord>>(emptyMap())
    val activeFindings: StateFlow<Map<String, FindingRecord>> = _activeFindings.asStateFlow()

    /** Most-recent-first log of finding lifecycle events. */
    private val _findingEventLog = MutableStateFlow<List<FindingEvent>>(emptyList())
    val findingEventLog: StateFlow<List<FindingEvent>> = _findingEventLog.asStateFlow()

    // Per-session operating state distribution and vehicle state history for interpreter
    private val operatingStateCounts = mutableMapOf<OperatingState, Int>()
    private val vehicleStateHistory = mutableListOf<VehicleState>()
    private var totalHealthChecks = 0
    private val _healthState = MutableStateFlow<HealthState>(HealthState.Idle)
    val healthState: StateFlow<HealthState> = _healthState.asStateFlow()
    private val _healthAutoUpdateEnabled = MutableStateFlow(false)
    val healthAutoUpdateEnabled: StateFlow<Boolean> = _healthAutoUpdateEnabled.asStateFlow()

    fun configure(foreground: Boolean, tab: ActiveTab, auto: Boolean, backgroundMs: Long) {
        _healthAutoUpdateEnabled.value = auto
        schedule.value = healthSchedule(foreground, tab, auto, backgroundMs)
    }

    @Synchronized
    fun snapshot() = DriveHealth(
        findingStateManager.snapshotAllRecords(), totalHealthChecks, operatingStateCounts.toMap()
    )

    @Synchronized
    fun reset() {
        stop()
        _pastFindings.value = emptyList()
        findingStateManager.reset()
        _activeFindings.value = emptyMap()
        _findingEventLog.value = emptyList()
        operatingStateCounts.clear()
        vehicleStateHistory.clear()
        totalHealthChecks = 0
        _healthState.value = HealthState.Idle
        notifiedFindingIds.clear()
    }

    fun stop() {
        bgHealthJob?.cancel()
        bgHealthJob = null
    }

    fun start(warmUpTracker: WarmUpTracker) {
        stop()
        bgHealthJob = scope.launch {
            // Opening Health explicitly can request the first analysis during warm-up.
            withTimeoutOrNull(10_000L) { _healthAutoUpdateEnabled.first { it } }
            while (isActive) {
                val current = schedule.value
                val previous = _activeFindings.value
                dtcs.readIfDue(autoDtcRead.value)
                performHealthCheck(warmUpTracker)
                currentCoroutineContext().ensureActive()
                val active = _activeFindings.value.values.filter { it.status == FindingStatus.ACTIVE }
                if (current.background && schedule.value.background) {
                    maybeNotify(active.filter { previous[it.finding.id]?.status != FindingStatus.ACTIVE }
                        .map { it.finding })
                }
                val worst = active.maxByOrNull { it.finding.severity.ordinal }?.finding
                val unconfirmed = _activeFindings.value.values.count {
                    it.status == FindingStatus.UNCONFIRMED && it.finding.severity != FindingSeverity.INFO
                }
                val message = when {
                    unconfirmed > 0 && (worst == null || worst.severity == FindingSeverity.INFO) ->
                        "$unconfirmed unconfirmed · waiting for data"
                    worst == null -> "No active findings"
                    active.size == 1 -> worst.title
                    else -> "${active.size} findings · ${worst.title}"
                }
                onMessage(message)

                // Interrupt only the wait. Keep in-flight ECU reads and the DTC clock intact.
                current.awaitNextCheck(schedule)
            }
        }
    }

    private suspend fun performHealthCheck(warmUpTracker: WarmUpTracker) {
        val recentStates = synchronized(this) { vehicleStateHistory.toList() }
        val summary = withContext(Dispatchers.Default) {
            val codes = dtcs.result
            val state = VehicleState.fromSampleStore(sampleStore).copy(
                activeDtcs = if (codes.storedValid) codes.stored else emptyList(),
                storedDtcsValid = codes.storedValid,
                driveStarted = warmUpTracker.driveStarted,
            )
            DiagnosticsInterpreter.interpret(state, sampleStore, recentStates)
        }
        applyHealthCheckResult(summary)
    }

    @Synchronized
    private fun applyHealthCheckResult(summary: DiagnosticSummary) {
        val now = System.currentTimeMillis()
        val updatedRecords = findingStateManager.merge(summary.findings, summary.eligibleFindingIds, now)
        _activeFindings.value = updatedRecords
        _pastFindings.value = findingStateManager.clearedFindings().sortedByDescending { it.lastSeenMs }
        _findingEventLog.value = findingStateManager.eventLog()
        operatingStateCounts.recordMotionCheck(summary)
        vehicleStateHistory.add(0, summary.vehicleState)
        if (vehicleStateHistory.size > MAX_VEHICLE_STATE_HISTORY) {
            vehicleStateHistory.removeAt(vehicleStateHistory.lastIndex)
        }
        totalHealthChecks++
        _healthState.value = HealthState.Ready(summary)
    }

    private fun maybeNotify(newlyActiveFindings: List<DiagnosticFinding>) {
        if (!notificationsEnabled.value) return
        val minSeverity = notificationMinSeverity.value
        val toNotify = newlyActiveFindings
            .filter { it.severity.ordinal >= minSeverity.ordinal }
            .filter { it.id !in notifiedFindingIds }
        if (toNotify.isEmpty()) return
        notifiedFindingIds += toNotify.map { it.id }
        onNotify(toNotify)
    }
}
