package com.obdvis.android.ui

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obdvis.android.AppSettings
import com.obdvis.android.NotificationHelper
import com.obdvis.android.OBDVisApp
import com.obdvis.android.data.history.ClearedCodeHistory
import com.obdvis.android.data.history.DriveHistoryStore
import com.obdvis.android.domain.DriveEndDetector
import com.obdvis.android.domain.LivePriority
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.Session
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.health.PeakGForce
import com.obdvis.android.domain.model.BluetoothDeviceInfo
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.store.SampleStore
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

enum class ActiveTab { OVERVIEW, LIVE, HEALTH, DTC }

class MainViewModel(
    private val appSettings: AppSettings? = null,
    private val notificationHelper: NotificationHelper? = null,
    application: Application? = null,
    driveHistoryStore: DriveHistoryStore? = application?.let {
        DriveHistoryStore(File(it.filesDir, "drive_history"))
    },
) : ViewModel() {

    private val app = application as? OBDVisApp
    private val sharedAutoState = app?.sharedAutoState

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

    private val sampleStore = SampleStore()
    private val charts = ChartBuffer()
    private val dtcs = DtcController(viewModelScope, application?.let(::ClearedCodeHistory), ::currentSession)
    private val health = HealthMonitor(
        viewModelScope, sampleStore, dtcs, autoDtcRead, notificationsEnabled, notificationMinSeverity,
        onNotify = { notificationHelper?.notifyFindings(it) },
        onMessage = { message -> app?.driveStatus?.update { it?.copy(message = message) } },
    )
    private val drives = DriveRecordingController(
        viewModelScope, app?.driveSaveScope ?: viewModelScope, app?.driveHistoryMutex ?: Mutex(),
        driveHistoryStore, sampleStore, health, dtcs,
        onWarning = { warning -> app?.driveStatus?.update { it?.copy(storageWarning = warning) } },
    )
    private val sessions = SessionController(
        viewModelScope, this, app, ::selectedPids, ::liveWeightFn, drives::awaitRecovery,
        ::startDrive, ::startMonitoring, ::onSample, ::finishDrive,
    )
    private fun currentSession(): Session? = sessions.activeSession
    val isDemoSession get() = sessions.isDemoSession
    val connectionState = sessions.connectionState
    val chartData = charts.chartData
    val clearHistory = dtcs.clearHistory
    val dtcScreenState = dtcs.dtcScreenState
    val healthAutoUpdateEnabled = health.healthAutoUpdateEnabled
    val healthState = health.healthState
    val activeFindings = health.activeFindings
    val pastFindings = health.pastFindings
    val findingEventLog = health.findingEventLog
    val postDrive = drives.postDrive
    val driveHistory = drives.driveHistory
    val historyError = drives.historyError
    val saveState = drives.saveState
    val recording = drives.recording
    val recordingState = drives.recordingState
    val checkpointFailed = drives.checkpointFailed
    val markers = drives.markers

    fun readDtcs() = dtcs.readDtcs()
    fun clearDtcs() = dtcs.clearDtcs()
    fun dismissPostDrive() = drives.dismissPostDrive()
    fun retryDriveSave() = drives.retryDriveSave()
    fun deleteSavedDrive(id: Long) = drives.deleteSavedDrive(id)
    fun deleteSavedDrives(ids: Set<Long>) = drives.deleteSavedDrives(ids)
    fun renameSavedDrive(id: Long, name: String) = drives.renameSavedDrive(id, name)

    @Synchronized
    fun markEvent() {
        if (currentSession() != null) drives.markEvent()
    }

    @Synchronized
    fun retryRecording() {
        if (currentSession() != null) drives.retryRecording()
    }

    @Synchronized
    fun retryCheckpoint() {
        if (currentSession() != null) drives.retryCheckpoint()
    }

    @Synchronized
    fun setForegrounded(foreground: Boolean) {
        _appForegrounded.value = foreground
        app?.driveStatus?.update { it?.copy(background = !foreground) }
        if (foreground) {
            notificationHelper?.cancelDemoNotification()
        } else if (isDemoSession && connectionState.value is ConnectionState.Connected) {
            notificationHelper?.showDemoNotification(drives.sessionStartMs)
        }
        updateHealthSchedule()
    }

    fun updateBgCheckInterval(ms: Long) {
        require(ms >= 1_000L)
        appSettings?.backgroundCheckIntervalMs = ms
        _bgCheckIntervalMs.value = ms
        updateHealthSchedule()
    }

    private fun updateHealthSchedule(auto: Boolean = healthAutoUpdateEnabled.value) {
        health.configure(_appForegrounded.value, _activeTab.value, auto, _bgCheckIntervalMs.value)
    }

    fun toggleHealthAutoUpdate() = updateHealthSchedule(!healthAutoUpdateEnabled.value)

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
        if (tab != ActiveTab.HEALTH) _fuelTrimFocused.value = false
        updateHealthSchedule(auto = tab == ActiveTab.HEALTH)
    }

    internal fun selectedPids() = _liveSensorSets.value.enabledPids.toList()

    internal fun liveWeightFn(): ((String) -> Float)? =
        if (_livePrioritiesEnabled.value) _liveSensorSets.value::weightOf else null

    private val _latestValues = MutableStateFlow<Map<String, Float>>(emptyMap())
    val latestValues: StateFlow<Map<String, Float>> = _latestValues.asStateFlow()

    private val _ecuResponseMs = MutableStateFlow<Long?>(null)
    val ecuResponseMs = _ecuResponseMs.asStateFlow()

    val linkSnapshots = kotlinx.coroutines.flow.flow {
        while (true) {
            val selected = selectedPids()
            val rates = sampleStore.readRates()
            val rate = selected.sumOf { (rates[it.id] ?: 0f).toDouble() }.toFloat()
            emit(currentSession()?.diagnostics?.snapshot(selected, rate))
            delay(1_000)
        }
    }

    val readRates = kotlinx.coroutines.flow.flow {
        while (true) {
            emit(sampleStore.readRates())
            delay(1_000)
        }
    }.combine(liveSensorSets) { rates, sets ->
        rates.filterKeys { it in sets.enabledIds }
    }

    private var driveEnd = DriveEndDetector()
    private var freshnessJob: Job? = null
    private var pendingAdapterAddress: String? = null
    private val _peakGForce = MutableStateFlow(PeakGForce())
    val peakGForce: StateFlow<PeakGForce> = _peakGForce.asStateFlow()

    private val _driveEndDetected = MutableStateFlow(false)
    val driveEndDetected: StateFlow<Boolean> = _driveEndDetected.asStateFlow()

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

    @Synchronized
    fun connect(info: BluetoothDeviceInfo) {
        if (connectionState.value is ConnectionState.Connecting) return
        prepareDrive()
        pendingAdapterAddress = info.address
        dtcs.attach(info.address)
        sessions.connect(info, _appForegrounded.value)
    }

    @Synchronized
    fun startDemo() {
        if (connectionState.value is ConnectionState.Connecting) return
        prepareDrive()
        sessions.startDemo()
    }

    private fun prepareDrive() {
        disconnect()
        charts.clear()
        _ecuResponseMs.value = null
    }

    private fun startDrive(adapter: String) {
        driveEnd = DriveEndDetector()
        drives.start(adapter)
        app?.driveStatus?.update { it?.copy(startedMs = drives.sessionStartMs, message = "Monitoring…") }
        _peakGForce.value = PeakGForce()
        _gForce.value = 0f to 0f
    }

    private fun startMonitoring() {
        drives.startDriveCheckpointing()
        freshnessJob = viewModelScope.launch {
            while (isActive) {
                delay(500)
                synchronized(this@MainViewModel) {
                    if (currentSession() == null) return@launch
                    _latestValues.update { sampleStore.retainFresh(it, System.currentTimeMillis()) }
                    _driveEndDetected.value = driveEnd.detected(SystemClock.elapsedRealtime())
                }
            }
        }
        health.start(drives.warmUpTracker)
    }

    private fun onSample(sample: SensorSample) {
        // A request already in flight can finish after the selection changes.
        if (sample.pidId !in _liveSensorSets.value.enabledIds) return
        pendingAdapterAddress?.let {
            appSettings?.lastAdapterAddress = it
            pendingAdapterAddress = null
        }
        drives.append(sample)
        if (sample.pidId == "rpm" || sample.pidId == "speed") {
            _driveEndDetected.value = driveEnd.observe(sample.pidId, sample.value, SystemClock.elapsedRealtime())
        }
        if (sample.pidId != "obd_voltage") _ecuResponseMs.value = sample.latencyMs
        sampleStore.add(sample)
        _latestValues.update { it + (sample.pidId to sample.value) }
        charts.append(sample)
    }

    private fun finishDrive() {
        if (isDemoSession) notificationHelper?.cancelDemoNotification()
        freshnessJob?.cancel()
        freshnessJob = null
        health.stop()
        _driveEndDetected.value = false
        _latestValues.value = emptyMap()
        drives.finish()
    }

    @Synchronized
    fun disconnect() {
        // Capture the final drive before clearing the data used by its summary.
        sessions.disconnect()
        drives.clearRecording()
        pendingAdapterAddress = null
        sampleStore.clear()
        dtcs.reset()
        health.reset()
        setActiveTab(ActiveTab.OVERVIEW)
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
        if (connectionState.value is ConnectionState.Connected) {
            drives.observeGForce(smoothedLat, smoothedLon)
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
        if (sharedAutoState != null) {
            viewModelScope.launch {
                launch { connectionState.collect { sharedAutoState.updateConnection(it) } }
                launch { _latestValues.collect { sharedAutoState.updateLatestValues(it) } }
                launch {
                    activeFindings.collect { records ->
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

    override fun onCleared() {
        disconnect()
        super.onCleared()
    }
}
