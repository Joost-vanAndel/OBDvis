package com.obdvis.android.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import com.obdvis.android.DriveService
import com.obdvis.android.DriveStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import com.obdvis.android.domain.model.BluetoothDeviceInfo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.mikephil.charting.data.Entry
import com.obdvis.android.data.bluetooth.BluetoothSocketStream
import com.obdvis.android.domain.DemoSession
import com.obdvis.android.ui.components.SensorEntry
import com.obdvis.android.domain.LivePriority
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.domain.OBDSession
import com.obdvis.android.domain.DriveEndDetector
import com.obdvis.android.data.obd.socketOperation
import com.obdvis.android.data.history.DriveRecorder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.Session
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.AppSettings
import com.obdvis.android.NotificationHelper
import com.obdvis.android.OBDVisApp
import com.obdvis.android.domain.health.CodeClear
import com.obdvis.android.data.history.ClearedCodeHistory
import com.obdvis.android.data.history.DriveSampleLog
import com.obdvis.android.data.history.DriveHistoryStore
import com.obdvis.android.domain.health.DiagnosticSummary
import com.obdvis.android.domain.health.DiagnosticsInterpreter
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcScreenState
import com.obdvis.android.domain.health.FindingEvent
import com.obdvis.android.domain.health.FindingRecord
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStateManager
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.health.HealthState
import com.obdvis.android.domain.health.WarmUpTracker
import com.obdvis.android.domain.health.OperatingState
import com.obdvis.android.domain.health.PeakGForce
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.recordMotionCheck
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.health.VehicleState
import com.obdvis.android.domain.polling.PidPriorityGroups
import com.obdvis.android.domain.store.SampleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.UUID

enum class DriveSaveState { SAVING, SAVED, FAILED }
enum class RecordingState { WAITING, RECORDING, PAUSED, RETRYING, RESUMED }

enum class ActiveTab { OVERVIEW, LIVE, HEALTH, DTC }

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

internal fun autoDtcReadDue(enabled: Boolean, lastReadMs: Long?, nowMs: Long) =
    enabled && (lastReadMs == null || nowMs - lastReadMs >= 5 * 60_000L)

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
private const val MIN_CHART_ENTRIES = 600
internal const val CHART_HISTORY_SECONDS = 180f
private const val MAX_VEHICLE_STATE_HISTORY = 300
private const val CONTINUOUS_HEALTH_CHECK_INTERVAL_MS = 1_000L
private const val PAUSED_HEALTH_CHECK_INTERVAL_MS = 30_000L
private const val DRIVE_CHECKPOINT_INTERVAL_MS = 15_000L

class MainViewModel(
    private val appSettings: AppSettings? = null,
    private val notificationHelper: NotificationHelper? = null,
    application: Application? = null,
    private val driveHistoryStore: DriveHistoryStore? = application?.let {
        DriveHistoryStore(File(it.filesDir, "drive_history"))
    },
) : ViewModel() {

    private val codeHistoryStore = application?.let(::ClearedCodeHistory)
    private var adapterAddress: String? = null
    var isDemoSession = false
        private set
    private val _clearHistory = MutableStateFlow<List<CodeClear>>(emptyList())
    val clearHistory = _clearHistory.asStateFlow()
    private val _pastFindings = MutableStateFlow<List<FindingRecord>>(emptyList())
    val pastFindings = _pastFindings.asStateFlow()

    private val app = application as? OBDVisApp
    private val sharedAutoState = app?.sharedAutoState

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _pairedDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val pairedDevices: StateFlow<List<BluetoothDeviceInfo>> = _pairedDevices.asStateFlow()

    private val _liveSeconds = MutableStateFlow(appSettings?.liveSeconds ?: AppSettings.DEFAULT_LIVE_SECONDS)
    val liveSeconds = _liveSeconds.asStateFlow()

    fun updateLiveSeconds(seconds: Int) {
        require(seconds > 0)
        _liveSeconds.value = seconds
        appSettings?.liveSeconds = seconds
    }

    private val _livePrioritiesEnabled = MutableStateFlow(appSettings?.livePrioritiesEnabled ?: false)
    val livePrioritiesEnabled = _livePrioritiesEnabled.asStateFlow()

    fun updateLivePrioritiesEnabled(enabled: Boolean) {
        appSettings?.livePrioritiesEnabled = enabled
        _livePrioritiesEnabled.value = enabled
    }

    private val _liveSensorSets = MutableStateFlow(appSettings?.liveSensorSets ?: LiveSensorSets())
    val liveSensorSets = _liveSensorSets.asStateFlow()

    private val _activeTab = MutableStateFlow(ActiveTab.OVERVIEW)
    val activeTab: StateFlow<ActiveTab> = _activeTab.asStateFlow()

    private val _appForegrounded = MutableStateFlow(true)

    private val _bgCheckIntervalMs = MutableStateFlow(
        appSettings?.backgroundCheckIntervalMs ?: AppSettings.DEFAULT_BG_INTERVAL_MS
    )
    val bgCheckIntervalMs: StateFlow<Long> = _bgCheckIntervalMs.asStateFlow()

    private val _autoDtcRead = MutableStateFlow(appSettings?.autoDtcRead ?: false)
    val autoDtcRead = _autoDtcRead.asStateFlow()

    fun updateAutoDtcRead(enabled: Boolean) {
        appSettings?.autoDtcRead = enabled
        _autoDtcRead.value = enabled
    }

    private val _notificationsEnabled = MutableStateFlow(appSettings?.notificationsEnabled ?: false)
    val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled.asStateFlow()

    private val _notificationMinSeverity = MutableStateFlow(
        appSettings?.notificationMinSeverity ?: FindingSeverity.MEDIUM
    )
    val notificationMinSeverity: StateFlow<FindingSeverity> = _notificationMinSeverity.asStateFlow()

    private val notifiedFindingIds = mutableSetOf<String>()

    @Synchronized
    fun setForegrounded(foreground: Boolean) {
        _appForegrounded.value = foreground
        app?.driveStatus?.update { it?.copy(background = !foreground) }
        if (foreground) {
            notificationHelper?.cancelDemoNotification()
        } else if (isDemoSession && _connectionState.value is ConnectionState.Connected) {
            notificationHelper?.showDemoNotification(sessionStartMs)
        }
        updateHealthSchedule()
    }

    fun updateBgCheckInterval(ms: Long) {
        require(ms >= 1_000L)
        appSettings?.backgroundCheckIntervalMs = ms
        _bgCheckIntervalMs.value = ms
        updateHealthSchedule()
    }

    private val schedule = MutableStateFlow(HealthSchedule(false, CONTINUOUS_HEALTH_CHECK_INTERVAL_MS))

    private fun updateHealthSchedule() {
        schedule.value = healthSchedule(
            _appForegrounded.value, _activeTab.value, _healthAutoUpdateEnabled.value, _bgCheckIntervalMs.value
        )
    }

    fun updateNotificationsEnabled(enabled: Boolean) {
        appSettings?.notificationsEnabled = enabled
        _notificationsEnabled.value = enabled
    }

    fun updateNotificationMinSeverity(severity: FindingSeverity) {
        appSettings?.notificationMinSeverity = severity
        _notificationMinSeverity.value = severity
    }

    private val _fuelTrimFocused = MutableStateFlow(false)
    val fuelTrimFocused: StateFlow<Boolean> = _fuelTrimFocused.asStateFlow()

    fun setFuelTrimFocused(focused: Boolean) { _fuelTrimFocused.value = focused }

    fun setActiveTab(tab: ActiveTab) {
        _activeTab.value = tab
        if (tab != ActiveTab.HEALTH) {
            _fuelTrimFocused.value = false
            _healthAutoUpdateEnabled.value = false
        } else {
            _healthAutoUpdateEnabled.value = true
        }
        updateHealthSchedule()
    }

    internal fun selectedPids() = _liveSensorSets.value.enabledPids.toList()

    internal fun liveWeightFn(): ((String) -> Float)? =
        if (_livePrioritiesEnabled.value) _liveSensorSets.value::weightOf else null

    private val _latestValues = MutableStateFlow<Map<String, Float>>(emptyMap())
    val latestValues: StateFlow<Map<String, Float>> = _latestValues.asStateFlow()

    private val _ecuResponseMs = MutableStateFlow<Long?>(null)
    val ecuResponseMs = _ecuResponseMs.asStateFlow()

    private val _chartData = MutableStateFlow<Map<String, List<Entry>>>(emptyMap())
    val chartData: StateFlow<Map<String, List<Entry>>> = _chartData.asStateFlow()

    private val _recording = MutableStateFlow<DriveSampleLog?>(null)
    val recording = _recording.asStateFlow()
    private var recorder: DriveRecorder? = null
    private val _recordingState = MutableStateFlow(RecordingState.WAITING)
    val recordingState = _recordingState.asStateFlow()
    private val _checkpointFailed = MutableStateFlow(false)
    val checkpointFailed = _checkpointFailed.asStateFlow()
    private val _saveState = MutableStateFlow(DriveSaveState.SAVED)
    val saveState = _saveState.asStateFlow()

    val linkSnapshots = kotlinx.coroutines.flow.flow {
        while (true) {
            val selected = selectedPids()
            val rates = sampleStore.readRates()
            val rate = selected.sumOf { (rates[it.id] ?: 0f).toDouble() }.toFloat()
            emit(activeSession?.diagnostics?.snapshot(selected, rate))
            delay(1_000)
        }
    }
    private var historyLoadJob: Job? = null

    private val sampleStore = SampleStore()
    val readRates = kotlinx.coroutines.flow.flow {
        while (true) {
            emit(sampleStore.readRates())
            delay(1_000)
        }
    }.combine(liveSensorSets) { rates, sets ->
        rates.filterKeys { it in sets.enabledIds }
    }

    private var sessionJob: Job? = null
    private var bgHealthJob: Job? = null
    private var driveEnd = DriveEndDetector()
    private var driveCheckpointJob: Job? = null
    private var stream: BluetoothSocketStream? = null
    @Volatile private var activeSession: Session? = null
    private var sessionAdapter: String? = null
    private var recordingOriginNs: Long? = null
    private val _markers = MutableStateFlow<List<Float>>(emptyList())
    val markers = _markers.asStateFlow()

    @Synchronized
    fun markEvent() {
        val origin = recordingOriginNs ?: return
        if (activeSession != null && _markers.value.size < 10_000) {
            _markers.value += (System.nanoTime() - origin) / 1_000_000_000f
        }
    }

    private var sessionStartMs = 0L
    private var sessionStartElapsedMs = 0L
    private var lastCapturedSessionStartMs: Long? = null

    @SuppressLint("MissingPermission")
    fun loadPairedDevices(context: Context) {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter
        val lastAddress = appSettings?.lastAdapterAddress
        _pairedDevices.value = adapter?.bondedDevices.orEmpty().map { device ->
            BluetoothDeviceInfo(
                name = device.name ?: device.address,
                address = device.address,
                device = device,
                isLastAdapter = device.address == lastAddress,
            )
        }.sortedByDescending { it.isLastAdapter }
    }

    private fun updateStorageWarning() {
        val warning = when {
            _recordingState.value == RecordingState.PAUSED -> "Recording paused"
            _checkpointFailed.value -> "Checkpoint failed"
            else -> null
        }
        app?.driveStatus?.update { it?.copy(storageWarning = warning) }
    }

    private fun startBackgroundChecks() {
        bgHealthJob?.cancel()
        bgHealthJob = viewModelScope.launch {
            // Expire gauges even when polling stalls or health checks are paused.
            launch {
                while (isActive) {
                    delay(500)
                    synchronized(this@MainViewModel) {
                        _latestValues.update { sampleStore.retainFresh(it, System.currentTimeMillis()) }
                        if (activeSession != null) _driveEndDetected.value = driveEnd.detected(SystemClock.elapsedRealtime())
                    }
                }
            }
            // Opening Health explicitly can request the first analysis during warm-up.
            withTimeoutOrNull(10_000L) { _healthAutoUpdateEnabled.first { it } }
            while (isActive) {
                val session = activeSession ?: break
                val current = schedule.value
                val previous = _activeFindings.value
                if (autoDtcReadDue(_autoDtcRead.value, lastDtcReadMs, SystemClock.elapsedRealtime())) {
                    readDtcs()
                }
                performHealthCheck()
                if (activeSession !== session) break
                val active = _activeFindings.value.values.filter { it.status == FindingStatus.ACTIVE }
                if (current.background && !_appForegrounded.value) {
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
                app?.driveStatus?.update { it?.copy(message = message) }

                // Interrupt only the wait. Keep in-flight ECU reads and the DTC clock intact.
                current.awaitNextCheck(schedule)
            }
        }
    }

    private suspend fun performHealthCheck() {
        val recentStates = vehicleStateHistory.toList()
        val summary = withContext(Dispatchers.Default) {
            val codes = _dtcResult.value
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

    private fun maybeNotify(newlyActiveFindings: List<com.obdvis.android.domain.health.DiagnosticFinding>) {
        if (!_notificationsEnabled.value) return
        val minSeverity = _notificationMinSeverity.value
        val toNotify = newlyActiveFindings
            .filter { it.severity.ordinal >= minSeverity.ordinal }
            .filter { it.id !in notifiedFindingIds }
        if (toNotify.isEmpty()) return
        notifiedFindingIds += toNotify.map { it.id }
        notificationHelper?.notifyFindings(toNotify)
    }

    @SuppressLint("MissingPermission")
    fun connect(info: BluetoothDeviceInfo) {
        val device = info.device
        if (_connectionState.value is ConnectionState.Connecting) return
        disconnect()

        val generation = sessionGeneration
        // Start from the user's Connect action while the Activity is visible.
        app?.let {
            it.driveStatus.value = DriveStatus(info.name, !_appForegrounded.value, message = "Connecting…")
            try {
                ContextCompat.startForegroundService(it, Intent(it, DriveService::class.java))
            } catch (_: IllegalStateException) {
                it.driveStatus.value = null
                _connectionState.value = ConnectionState.Error("Keep OBDvis open and try connecting again.")
                return
            }
        }
        adapterAddress = info.address
        _clearHistory.value = codeHistoryStore?.load(info.address).orEmpty()
        _connectionState.value = ConnectionState.Connecting
        _latestValues.value = emptyMap()
        _chartData.value = emptyMap()
        _ecuResponseMs.value = null
        sampleStore.clear()
        peakRpm = null; peakSpeedKph = null; peakCoolantTempC = null
        peakOilTempC = null

        sessionJob = viewModelScope.launch(Dispatchers.IO) {
            var btSocket: android.bluetooth.BluetoothSocket? = null
            try {
                historyLoadJob?.join()
                suspend fun open(socket: android.bluetooth.BluetoothSocket): android.bluetooth.BluetoothSocket {
                    try {
                        socketOperation(15_000, { runCatching { socket.close() } }) { socket.connect() }
                            ?: throw IOException("Bluetooth connection timed out. Check the adapter and try again.")
                        return socket
                    } catch (e: Exception) {
                        runCatching { socket.close() }
                        throw e
                    }
                }
                btSocket = try {
                    open(device.createRfcommSocketToServiceRecord(SPP_UUID))
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    open(device.createInsecureRfcommSocketToServiceRecord(SPP_UUID))
                }

                val socketStream = BluetoothSocketStream(btSocket)
                val session = OBDSession(socketStream, ::selectedPids, { PidPriorityGroups::diagnosticWeightOf }, ::liveWeightFn)
                synchronized(this@MainViewModel) {
                    if (generation != sessionGeneration) return@launch
                    stream = socketStream
                    activeSession = session
                    markSessionStart(info.name)
                    app?.driveStatus?.update { it?.copy(startedMs = sessionStartMs, message = "Monitoring…") }
                    _peakGForce.value = PeakGForce()
                    drivePeakGForce = null
                    _gForce.value = 0f to 0f
                    _connectionState.value = ConnectionState.Connected(info.name)
                    startDriveCheckpointing()
                    startBackgroundChecks()
                }
                session.readings().collect { sample -> onSample(session, sample) }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(this@MainViewModel) {
                    if (generation == sessionGeneration) _connectionState.value = ConnectionState.Error(friendlyBtError(e.message))
                }
            } finally {
                runCatching { btSocket?.close() }
                finishSession(generation)
            }
        }
    }

    @Synchronized
    private fun finishSession(generation: Long) {
        if (generation != sessionGeneration) return
        stream = null
        activeSession = null
        clearDriveStatus()
        bgHealthJob?.cancel()
        _driveEndDetected.value = false
        _latestValues.value = emptyMap()
        driveCheckpointJob?.cancel()
        closeRecording()
        capturePostDriveIfEligible()
        if (_connectionState.value !is ConnectionState.Error) _connectionState.value = ConnectionState.Disconnected
    }

    private fun clearDriveStatus() {
        app?.driveStatus?.value = null
        if (isDemoSession) notificationHelper?.cancelDemoNotification()
    }

    private fun closeRecording() {
        recorder?.close()
    }

    @Synchronized
    fun retryRecording() {
        if (activeSession == null || recorder?.paused != true) return
        recorder?.retry()
        _recordingState.value = RecordingState.RETRYING
    }

    @Synchronized
    private fun onSample(session: Session, sample: SensorSample) {
        if (activeSession !== session) return
        // A request already in flight can finish after the selection changes.
        if (sample.pidId !in _liveSensorSets.value.enabledIds) return
        if (recordingOriginNs == null) {
            recordingOriginNs = System.nanoTime() - (sample.elapsedSeconds * 1_000_000_000.0).toLong()
            adapterAddress?.let { appSettings?.lastAdapterAddress = it }
        }
        recorder?.let {
            it.append(sample)
            _recording.value = it.log
            val state = when {
                it.paused -> RecordingState.PAUSED
                it.incomplete -> RecordingState.RESUMED
                else -> RecordingState.RECORDING
            }
            if (_recordingState.value != state) {
                _recordingState.value = state
                updateStorageWarning()
            }
        }
        if (sample.pidId == "rpm" || sample.pidId == "speed") {
            _driveEndDetected.value = driveEnd.observe(sample.pidId, sample.value, SystemClock.elapsedRealtime())
            if (sample.pidId == "rpm") {
                if (sample.value == 0f) warmUpTracker.observeZeroRpm(sample.timestampMs)
                if (sample.value >= DriveEndDetector.RUNNING_RPM) warmUpTracker.observeRunningEngine(sample.timestampMs)
            } else if (sample.value >= DriveEndDetector.STOPPED_KPH) {
                warmUpTracker.observeMotion(sample.timestampMs)
            }
        }

        when (sample.pidId) {
            "rpm"     -> peakRpm = maxOf(peakRpm ?: sample.value, sample.value)
            "speed"   -> peakSpeedKph = maxOf(peakSpeedKph ?: sample.value, sample.value)
            "oil_temp" -> peakOilTempC = maxOf(peakOilTempC ?: sample.value, sample.value)
            "coolant" -> {
                warmUpTracker.observe(sample.value, sample.timestampMs)
                peakCoolantTempC = maxOf(peakCoolantTempC ?: sample.value, sample.value)
            }
        }

        if (sample.pidId != "obd_voltage") _ecuResponseMs.value = sample.latencyMs
        sampleStore.add(sample)
        _latestValues.update { it + (sample.pidId to sample.value) }
        _chartData.update { current ->
            val entries = (current[sample.pidId] ?: emptyList()).toMutableList()
            entries.add(SensorEntry(sample.elapsedSeconds, sample.value, sample.startsSegment))
            val cutoff = sample.elapsedSeconds - CHART_HISTORY_SECONDS
            val expired = entries.indexOfFirst { it.x >= cutoff }.coerceAtLeast(0)
            val trim = expired.coerceAtMost((entries.size - MIN_CHART_ENTRIES).coerceAtLeast(0))
            current + (sample.pidId to if (trim > 0) entries.drop(trim) else entries)
        }
    }

    fun startDemo() {
        if (_connectionState.value is ConnectionState.Connecting) return
        disconnect()

        val generation = sessionGeneration
        isDemoSession = true
        _connectionState.value = ConnectionState.Connected("Demo Mode")
        _latestValues.value = emptyMap()
        _chartData.value = emptyMap()
        _ecuResponseMs.value = null
        sampleStore.clear()
        peakRpm = null; peakSpeedKph = null; peakCoolantTempC = null
        peakOilTempC = null

        markSessionStart("Demo Mode")
        _peakGForce.value = PeakGForce()
        drivePeakGForce = null
        _gForce.value = 0f to 0f

        sessionJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                historyLoadJob?.join()
                val session = DemoSession(
                    simulatedDtcs = listOf("P0300", "P0420"),
                    liveWeightFn = ::liveWeightFn,
                    enabledPids = ::selectedPids,
                )
                synchronized(this@MainViewModel) {
                    if (generation != sessionGeneration) return@launch
                    activeSession = session
                    startDriveCheckpointing()
                    startBackgroundChecks()
                }
                session.readings().collect { sample -> onSample(session, sample) }
            } catch (e: IOException) {
                synchronized(this@MainViewModel) {
                    if (generation == sessionGeneration) _connectionState.value = ConnectionState.Error(e.message ?: "Recording failed")
                }
            } finally {
                finishSession(generation)
            }
        }
    }

    private var sessionGeneration = 0L

    @Synchronized
    fun disconnect() {
        sessionGeneration++
        _driveEndDetected.value = false
        bgHealthJob?.cancel()
        bgHealthJob = null
        driveCheckpointJob?.cancel()
        driveCheckpointJob = null
        sessionJob?.cancel()
        sessionJob = null
        activeSession = null
        clearDriveStatus()
        stream?.close()
        stream = null
        closeRecording()
        capturePostDriveIfEligible()
        recorder = null
        _recording.value = null
        sampleStore.clear()
        _latestValues.value = emptyMap()
        lastDtcReadMs = null
        _dtcResult.value = DtcReadResult.UNREAD
        _dtcScreenState.value = DtcScreenState.Idle
        // Reset all per-session health state after capture
        adapterAddress = null
        isDemoSession = false
        _clearHistory.value = emptyList()
        _pastFindings.value = emptyList()
        findingStateManager.reset()
        _activeFindings.value = emptyMap()
        _findingEventLog.value = emptyList()
        operatingStateCounts.clear()
        vehicleStateHistory.clear()
        totalHealthChecks = 0
        _healthState.value = HealthState.Idle
        setActiveTab(ActiveTab.OVERVIEW)
        notifiedFindingIds.clear()

        if (_connectionState.value !is ConnectionState.Disconnected) {
            _connectionState.value = ConnectionState.Disconnected
        }
    }

    // ── Vehicle Health ─────────────────────────────────────────────────────────

    private val findingStateManager = FindingStateManager()

    /** Live per-finding state — ACTIVE and FADING records only (not PENDING). */
    private val _activeFindings = MutableStateFlow<Map<String, FindingRecord>>(emptyMap())
    val activeFindings: StateFlow<Map<String, FindingRecord>> = _activeFindings.asStateFlow()

    /** Most-recent-first log of finding lifecycle events. */
    private val _findingEventLog = MutableStateFlow<List<FindingEvent>>(emptyList())
    val findingEventLog: StateFlow<List<FindingEvent>> = _findingEventLog.asStateFlow()

    // Per-session operating state distribution and vehicle state history for interpreter
    private lateinit var warmUpTracker: WarmUpTracker
    private val operatingStateCounts = mutableMapOf<OperatingState, Int>()
    private val vehicleStateHistory = mutableListOf<VehicleState>()
    private var totalHealthChecks = 0

    private var peakRpm: Float? = null
    private var peakSpeedKph: Float? = null
    private var peakCoolantTempC: Float? = null
    private var peakOilTempC: Float? = null
    @Volatile private var drivePeakGForce: PeakGForce? = null
    private val _peakGForce = MutableStateFlow(PeakGForce())
    val peakGForce: StateFlow<PeakGForce> = _peakGForce.asStateFlow()

    private val _healthState = MutableStateFlow<HealthState>(HealthState.Idle)
    val healthState: StateFlow<HealthState> = _healthState.asStateFlow()

    private val _driveEndDetected = MutableStateFlow(false)
    val driveEndDetected: StateFlow<Boolean> = _driveEndDetected.asStateFlow()

    private val _postDrive = MutableStateFlow<SavedDrive?>(null)
    val postDrive = _postDrive.asStateFlow()

    private val _driveHistory = MutableStateFlow<List<SavedDrive>>(emptyList())
    val driveHistory: StateFlow<List<SavedDrive>> = _driveHistory.asStateFlow()
    private val driveHistoryMutex = app?.driveHistoryMutex ?: Mutex()

    fun dismissPostDrive() {
        _postDrive.value = null
    }

    private val _historyError = MutableSharedFlow<String>()
    val historyError = _historyError.asSharedFlow()

    fun deleteSavedDrive(id: Long) = deleteSavedDrives(setOf(id))

    fun deleteSavedDrives(ids: Set<Long>) = updateHistory("Could not remove all selected drives.") {
        deleteAll(ids)
    }

    fun renameSavedDrive(id: Long, name: String) = updateHistory("Could not save the drive name.") {
        rename(id, name)
    }

    private fun updateHistory(error: String, change: DriveHistoryStore.() -> List<SavedDrive>) {
        val store = driveHistoryStore ?: return
        viewModelScope.launch(Dispatchers.IO) {
            driveHistoryMutex.withLock {
                _driveHistory.value = runCatching { store.change() }.getOrElse {
                    _historyError.emit(error)
                    store.load()
                }
            }
        }
    }

    @Synchronized
    private fun capturePostDriveIfEligible() {
        if (_recording.value == null && recorder?.incomplete != true) return
        if (lastCapturedSessionStartMs == sessionStartMs) return

        val savedDrive = buildSavedDrive(System.currentTimeMillis())
        lastCapturedSessionStartMs = sessionStartMs
        _saveState.value = DriveSaveState.SAVING
        _postDrive.value = savedDrive
        saveDrive(savedDrive)
    }

    fun retryDriveSave() {
        val drive = _postDrive.value ?: return
        if (_saveState.compareAndSet(DriveSaveState.FAILED, DriveSaveState.SAVING)) saveDrive(drive)
    }

    private fun saveDrive(drive: SavedDrive) {
        val store = driveHistoryStore ?: return
        val scope = app?.driveSaveScope ?: viewModelScope
        scope.launch(Dispatchers.IO) {
            driveHistoryMutex.withLock {
                try {
                    _driveHistory.value = store.finishDrive(drive)
                    if (_postDrive.value?.id == drive.id) _saveState.value = DriveSaveState.SAVED
                } catch (_: IOException) {
                    if (_postDrive.value?.id == drive.id) _saveState.value = DriveSaveState.FAILED
                }
            }
        }
    }

    private fun markSessionStart(adapter: String) {
        sessionAdapter = adapter
        recordingOriginNs = null
        _markers.value = emptyList()
        sessionStartMs = System.currentTimeMillis()
        driveEnd = DriveEndDetector()
        recorder = driveHistoryStore?.let { DriveRecorder(it, sessionStartMs, PidRegistry.all.map { pid -> pid.id }) }
        _recordingState.value = RecordingState.WAITING
        _checkpointFailed.value = false
        warmUpTracker = WarmUpTracker()
        sessionStartElapsedMs = SystemClock.elapsedRealtime()
    }

    @Synchronized
    private fun buildSavedDrive(endMs: Long): SavedDrive {
        val summary = PostDriveData(
            sessionStartMs = sessionStartMs,
            sessionEndMs = endMs,
            findingRecords = findingStateManager.snapshotAllRecords(),
            totalHealthChecks = totalHealthChecks,
            operatingStateCounts = operatingStateCounts.toMap(),
            warmUpDurations = warmUpTracker.snapshot(endMs),
            dtcResult = _dtcResult.value,
            peakRpm = peakRpm,
            peakSpeedKph = peakSpeedKph,
            peakCoolantTempC = peakCoolantTempC,
            peakGForce = drivePeakGForce,
            peakOilTempC = peakOilTempC,
            averageReadRateHz = sampleStore.averageReadRateHz(SystemClock.elapsedRealtime() - sessionStartElapsedMs),
            clearHistory = _clearHistory.value.filter { it.timeMs in sessionStartMs..endMs },
        )
        return SavedDrive(summary, csvContent = "", samples = _recording.value,
            adapterName = sessionAdapter, markers = _markers.value, recordingIncomplete = recorder?.incomplete == true)
    }

    fun retryCheckpoint() {
        if (activeSession != null && _checkpointFailed.value) startDriveCheckpointing(immediate = true)
    }

    private fun startDriveCheckpointing(immediate: Boolean = false) {
        driveCheckpointJob?.cancel()
        val store = driveHistoryStore ?: return
        driveCheckpointJob = viewModelScope.launch {
            if (!immediate) delay(DRIVE_CHECKPOINT_INTERVAL_MS)
            while (isActive) {
                if (_recording.value != null || recorder?.incomplete == true) {
                    val checkpoint = buildSavedDrive(System.currentTimeMillis())
                    _checkpointFailed.value = withContext(Dispatchers.IO) {
                        driveHistoryMutex.withLock {
                            try {
                                store.saveCheckpoint(checkpoint)
                                false
                            } catch (_: IOException) {
                                true
                            }
                        }
                    }
                    updateStorageWarning()
                }
                delay(DRIVE_CHECKPOINT_INTERVAL_MS)
            }
        }
    }

    // Cached stored DTCs — shared between health analysis and DTC screen
    private var lastDtcReadMs: Long? = null
    private val _dtcResult = MutableStateFlow(DtcReadResult.UNREAD)

    private val _dtcScreenState = MutableStateFlow<DtcScreenState>(DtcScreenState.Idle)
    val dtcScreenState: StateFlow<DtcScreenState> = _dtcScreenState.asStateFlow()

    /** Reads DTCs from the ECU and updates the DTC screen state. */
    fun readDtcs() {
        val session = activeSession
        if (session == null) {
            _dtcScreenState.value = DtcScreenState.Error("No active session — connect to a vehicle first.")
            return
        }
        if (_dtcScreenState.value is DtcScreenState.Clearing || _dtcScreenState.value is DtcScreenState.Reading) return
        lastDtcReadMs = SystemClock.elapsedRealtime()
        _dtcScreenState.value = DtcScreenState.Reading
        viewModelScope.launch { refreshDtcs(session, afterClear = false) }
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
        if (activeSession !== session) return
        val result = _dtcResult.value.refreshedBy(scan, System.currentTimeMillis())
        _dtcResult.value = result
        _dtcScreenState.value = DtcScreenState.Loaded(result, justCleared = afterClear)
    }

    fun clearDtcs() {
        val session = activeSession ?: return
        val current = _dtcScreenState.value
        if (current !is DtcScreenState.Loaded || current.result.confirmedCount == 0) return
        val address = adapterAddress

        _dtcScreenState.value = DtcScreenState.Clearing
        viewModelScope.launch {
            val cleared = withContext(Dispatchers.IO) {
                try { session.clearDtcs() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            }
            if (cleared) {
                val entry = CodeClear(System.currentTimeMillis(), current.result.confirmedCodes())
                val history = address?.let { codeHistoryStore?.prepend(it, entry) }
                if (activeSession === session) _clearHistory.value = history ?: (listOf(entry) + _clearHistory.value)
            }
            if (activeSession !== session) return@launch
            if (!cleared) {
                _dtcScreenState.value = DtcScreenState.Error("ECU did not acknowledge the clear command.")
                return@launch
            }
            lastDtcReadMs = SystemClock.elapsedRealtime()
            // The acknowledgement invalidates both pre-clear readings until verified.
            _dtcResult.value = _dtcResult.value.refreshedBy(DtcReadResult.FAILED, System.currentTimeMillis())
            refreshDtcs(session, afterClear = true)
        }
    }

    private val _healthAutoUpdateEnabled = MutableStateFlow(false)
    val healthAutoUpdateEnabled: StateFlow<Boolean> = _healthAutoUpdateEnabled.asStateFlow()

    fun toggleHealthAutoUpdate() {
        val nowEnabled = !_healthAutoUpdateEnabled.value
        _healthAutoUpdateEnabled.value = nowEnabled
        updateHealthSchedule()
    }

    private val _normalizeChart = MutableStateFlow(false)
    val normalizeChart: StateFlow<Boolean> = _normalizeChart.asStateFlow()

    fun toggleNormalizeChart() { _normalizeChart.update { !it } }

    fun togglePid(pid: PidDefinition) {
        setPidsEnabled(listOf(pid), pid !in _liveSensorSets.value.enabledPids)
    }

    fun setLivePriority(id: String, priority: LivePriority) =
        applySensorSets(_liveSensorSets.value.withPriority(id, priority))

    fun selectSensorSet(id: String) = applySensorSets(_liveSensorSets.value.select(id))
    fun saveSensorSetAs(name: String) = applySensorSets(_liveSensorSets.value.saveAs(name))
    fun renameSensorSet(name: String) = applySensorSets(_liveSensorSets.value.rename(name))
    fun deleteSelectedSensorSet() = applySensorSets(_liveSensorSets.value.deleteSelected())
    fun saveSensorSetChanges() = applySensorSets(_liveSensorSets.value.saveChanges())

    @Synchronized
    private fun applySensorSets(sets: LiveSensorSets) {
        if (sets == _liveSensorSets.value) return
        val removed = _liveSensorSets.value.enabledIds - sets.enabledIds
        _liveSensorSets.value = sets
        if (removed.isNotEmpty()) {
            _latestValues.update { it - removed }
            if ("rpm" in removed || "speed" in removed) {
                driveEnd.invalidate()
                _driveEndDetected.value = false
            }
        }
        appSettings?.liveSensorSets = sets
    }

    private val _gForce = MutableStateFlow(0f to 0f)
    val gForce: StateFlow<Pair<Float, Float>> = _gForce.asStateFlow()

    fun updateGForce(lateralG: Float, longitudinalG: Float) {
        val (prevLat, prevLon) = _gForce.value
        val alpha = 0.15f
        val smoothedLat = alpha * lateralG + (1f - alpha) * prevLat
        val smoothedLon = alpha * longitudinalG + (1f - alpha) * prevLon
        _gForce.value = smoothedLat to smoothedLon
        _peakGForce.value = _peakGForce.value.withReading(smoothedLat, smoothedLon)
        if (_connectionState.value is ConnectionState.Connected) {
            drivePeakGForce = (drivePeakGForce ?: PeakGForce()).withReading(smoothedLat, smoothedLon)
        }
    }

    fun resetPeakGForce() { _peakGForce.value = PeakGForce() }

    fun setPidsEnabled(pids: List<PidDefinition>, enabled: Boolean) {
        val sets = _liveSensorSets.value
        val changed = pids.mapTo(mutableSetOf()) { it.id }
        applySensorSets(sets.edit(if (enabled) sets.enabledIds + changed else sets.enabledIds - changed))
    }

    fun enableAllPids() = setPidsEnabled(PidRegistry.all, true)
    fun disableAllPids() = setPidsEnabled(PidRegistry.all, false)

    init {
        driveHistoryStore?.let { store ->
            historyLoadJob = viewModelScope.launch(Dispatchers.IO) {
                driveHistoryMutex.withLock {
                    val recovered = runCatching { store.recoverCheckpoint() }.getOrNull()
                    _driveHistory.value = store.load()
                    if (recovered != null) {
                        lastCapturedSessionStartMs = recovered.id
                        _postDrive.value = recovered
                    }
                }
            }
        }
        if (sharedAutoState != null) {
            viewModelScope.launch {
                launch { _connectionState.collect { sharedAutoState.updateConnection(it) } }
                launch { _latestValues.collect { sharedAutoState.updateLatestValues(it) } }
                launch {
                    _activeFindings.collect { records ->
                        val findings = records.values.mapNotNull { record ->
                            when (record.status) {
                                FindingStatus.ACTIVE -> record.finding
                                FindingStatus.UNCONFIRMED -> record.finding.takeIf { it.severity != FindingSeverity.INFO }
                                    ?.copy(title = "Unconfirmed · ${record.finding.title}",
                                        description = "Waiting for data. Evidence is from the last confirmed reading.")
                                FindingStatus.FADING -> null
                            }
                        }
                        sharedAutoState.updateHealthFindings(findings)
                    }
                }
            }
        }
    }

    private fun friendlyBtError(msg: String?): String = when {
        msg == null -> "Connection failed"
        msg.contains("socket might closed", ignoreCase = true) -> "Bluetooth connection lost"
        msg.contains("socket closed", ignoreCase = true) -> "Bluetooth connection lost"
        msg.contains("Broken pipe", ignoreCase = true) -> "Bluetooth connection lost"
        else -> msg
    }

    override fun onCleared() {
        disconnect()
        super.onCleared()
    }
}
