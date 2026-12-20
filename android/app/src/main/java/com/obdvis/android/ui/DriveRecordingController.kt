package com.obdvis.android.ui

import android.os.SystemClock
import com.obdvis.android.data.history.DriveHistoryStore
import com.obdvis.android.data.history.DriveRecorder
import com.obdvis.android.data.history.DriveSampleLog
import com.obdvis.android.domain.DriveEndDetector
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.health.PeakGForce
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.health.WarmUpTracker
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.store.SampleStore
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class DriveSaveState { SAVING, SAVED, FAILED }
enum class RecordingState { WAITING, RECORDING, PAUSED, RETRYING, RESUMED }

private const val DRIVE_CHECKPOINT_INTERVAL_MS = 15_000L

/** Owns the current drive, checkpoints, and completed history. Final saves use the application scope. */
internal class DriveRecordingController(
    private val scope: CoroutineScope,
    private val saveScope: CoroutineScope,
    private val driveHistoryMutex: Mutex,
    private val driveHistoryStore: DriveHistoryStore?,
    private val sampleStore: SampleStore,
    private val health: HealthMonitor,
    private val dtcs: DtcController,
    private val onWarning: (String?) -> Unit,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val _recording = MutableStateFlow<DriveSampleLog?>(null)
    val recording = _recording.asStateFlow()
    private var recorder: DriveRecorder? = null
    private val _recordingState = MutableStateFlow(RecordingState.WAITING)
    val recordingState = _recordingState.asStateFlow()
    private val _checkpointFailed = MutableStateFlow(false)
    val checkpointFailed = _checkpointFailed.asStateFlow()
    private val _saveState = MutableStateFlow(DriveSaveState.SAVED)
    val saveState = _saveState.asStateFlow()
    private var historyLoadJob: Job? = null
    private var driveCheckpointJob: Job? = null
    private var sessionAdapter: String? = null
    private var recordingOriginNs: Long? = null
    private val _markers = MutableStateFlow<List<Float>>(emptyList())
    val markers = _markers.asStateFlow()

    var sessionStartMs = 0L
        private set
    private var sessionStartElapsedMs = 0L
    private var lastCapturedSessionStartMs: Long? = null
    lateinit var warmUpTracker: WarmUpTracker
        private set
    private var peakRpm: Float? = null
    private var peakSpeedKph: Float? = null
    private var peakCoolantTempC: Float? = null
    private var peakOilTempC: Float? = null
    @Volatile private var drivePeakGForce: PeakGForce? = null
    private val _postDrive = MutableStateFlow<SavedDrive?>(null)
    val postDrive = _postDrive.asStateFlow()

    private val _driveHistory = MutableStateFlow<List<SavedDrive>>(emptyList())
    val driveHistory: StateFlow<List<SavedDrive>> = _driveHistory.asStateFlow()
    private val _historyError = MutableSharedFlow<String>()
    val historyError = _historyError.asSharedFlow()

    init {
        driveHistoryStore?.let { store ->
            historyLoadJob = scope.launch(Dispatchers.IO) {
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
    }

    suspend fun awaitRecovery() { historyLoadJob?.join() }

    fun dismissPostDrive() {
        _postDrive.value = null
    }

    fun deleteSavedDrive(id: Long) = deleteSavedDrives(setOf(id))

    fun deleteSavedDrives(ids: Set<Long>) = updateHistory("Could not remove all selected drives.") {
        deleteAll(ids)
    }

    fun renameSavedDrive(id: Long, name: String) = updateHistory("Could not save the drive name.") {
        rename(id, name)
    }

    private fun updateHistory(error: String, change: DriveHistoryStore.() -> List<SavedDrive>) {
        val store = driveHistoryStore ?: return
        scope.launch(Dispatchers.IO) {
            driveHistoryMutex.withLock {
                _driveHistory.value = runCatching { store.change() }.getOrElse {
                    _historyError.emit(error)
                    store.load()
                }
            }
        }
    }

    private fun updateStorageWarning() {
        val warning = when {
            _recordingState.value == RecordingState.PAUSED -> "Recording paused"
            _checkpointFailed.value -> "Checkpoint failed"
            else -> null
        }
        onWarning(warning)
    }

    @Synchronized
    fun markEvent() {
        val origin = recordingOriginNs ?: return
        if (_markers.value.size < 10_000) {
            _markers.value += (System.nanoTime() - origin) / 1_000_000_000f
        }
    }

    fun observeGForce(lateral: Float, longitudinal: Float) {
        drivePeakGForce = (drivePeakGForce ?: PeakGForce()).withReading(lateral, longitudinal)
    }

    @Synchronized
    fun retryRecording() {
        if (recorder?.paused != true) return
        recorder?.retry()
        _recordingState.value = RecordingState.RETRYING
    }

    @Synchronized
    fun append(sample: SensorSample) {
        if (recordingOriginNs == null) {
            recordingOriginNs = System.nanoTime() - (sample.elapsedSeconds * 1_000_000_000.0).toLong()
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
        when (sample.pidId) {
            "rpm" -> {
                if (sample.value == 0f) warmUpTracker.observeZeroRpm(sample.timestampMs)
                if (sample.value >= DriveEndDetector.RUNNING_RPM) warmUpTracker.observeRunningEngine(sample.timestampMs)
                peakRpm = maxOf(peakRpm ?: sample.value, sample.value)
            }
            "speed" -> {
                if (sample.value >= DriveEndDetector.STOPPED_KPH) warmUpTracker.observeMotion(sample.timestampMs)
                peakSpeedKph = maxOf(peakSpeedKph ?: sample.value, sample.value)
            }
            "oil_temp" -> peakOilTempC = maxOf(peakOilTempC ?: sample.value, sample.value)
            "coolant" -> {
                warmUpTracker.observe(sample.value, sample.timestampMs)
                peakCoolantTempC = maxOf(peakCoolantTempC ?: sample.value, sample.value)
            }
        }
    }

    @Synchronized
    fun finish() {
        driveCheckpointJob?.cancel()
        driveCheckpointJob = null
        recorder?.close()
        capturePostDriveIfEligible()
        recorder = null
    }

    fun clearRecording() { _recording.value = null }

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
        saveScope.launch(Dispatchers.IO) {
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

    @Synchronized
    fun start(adapter: String) {
        peakRpm = null
        peakSpeedKph = null
        peakCoolantTempC = null
        peakOilTempC = null
        drivePeakGForce = null
        sessionAdapter = adapter
        recordingOriginNs = null
        _markers.value = emptyList()
        sessionStartMs = System.currentTimeMillis()
        recorder = driveHistoryStore?.let { DriveRecorder(it, sessionStartMs, PidRegistry.all.map { pid -> pid.id }) }
        _recordingState.value = RecordingState.WAITING
        _checkpointFailed.value = false
        warmUpTracker = WarmUpTracker()
        sessionStartElapsedMs = elapsedMs()
    }

    @Synchronized
    private fun buildSavedDrive(endMs: Long): SavedDrive {
        val snapshot = health.snapshot()
        val summary = PostDriveData(
            sessionStartMs = sessionStartMs,
            sessionEndMs = endMs,
            findingRecords = snapshot.records,
            totalHealthChecks = snapshot.checks,
            operatingStateCounts = snapshot.motionCounts,
            warmUpDurations = warmUpTracker.snapshot(endMs),
            dtcResult = dtcs.result,
            peakRpm = peakRpm,
            peakSpeedKph = peakSpeedKph,
            peakCoolantTempC = peakCoolantTempC,
            peakGForce = drivePeakGForce,
            peakOilTempC = peakOilTempC,
            averageReadRateHz = sampleStore.averageReadRateHz(elapsedMs() - sessionStartElapsedMs),
            clearHistory = dtcs.clearHistory.value.filter { it.timeMs in sessionStartMs..endMs },
        )
        return SavedDrive(summary, csvContent = "", samples = _recording.value,
            adapterName = sessionAdapter, markers = _markers.value, recordingIncomplete = recorder?.incomplete == true)
    }

    fun retryCheckpoint() {
        if (_checkpointFailed.value) startDriveCheckpointing(immediate = true)
    }

    fun startDriveCheckpointing(immediate: Boolean = false) {
        driveCheckpointJob?.cancel()
        val store = driveHistoryStore ?: return
        driveCheckpointJob = scope.launch {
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

}
