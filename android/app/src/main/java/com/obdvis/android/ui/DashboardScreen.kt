package com.obdvis.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Flag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.view.WindowManager
import androidx.compose.ui.unit.dp
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.health.DtcScreenState
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.ui.components.SessionHeader
import com.obdvis.android.ui.components.DashboardTabs
import com.obdvis.android.ui.components.LiveLineChart
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.ui.components.LivePriorityPicker
import com.obdvis.android.ui.components.LiveSensorSetPicker
import com.obdvis.android.ui.components.SensorSidebar
import com.obdvis.android.ui.dtc.DtcScreen
import com.obdvis.android.ui.health.FocusModesScreen
import com.obdvis.android.ui.health.FuelTrimDivePanel
import com.obdvis.android.ui.health.VehicleHealthScreen
import com.obdvis.android.ui.overview.OverviewScreen
import com.obdvis.android.ui.theme.*

@Composable
fun DashboardScreen(viewModel: MainViewModel) {
    val connectionState by viewModel.connectionState.collectAsState()
    val sets by viewModel.liveSensorSets.collectAsState()
    val latestValues by viewModel.latestValues.collectAsState()
    val markers by viewModel.markers.collectAsState()
    val recording by viewModel.recording.collectAsState()
    val chartData by viewModel.chartData.collectAsState()
    val normalizeChart by viewModel.normalizeChart.collectAsState()
    val healthState by viewModel.healthState.collectAsState()
    val activeFindings by viewModel.activeFindings.collectAsState()
    val findingEventLog by viewModel.findingEventLog.collectAsState()
    val healthAutoUpdateEnabled by viewModel.healthAutoUpdateEnabled.collectAsState()
    val dtcScreenState by viewModel.dtcScreenState.collectAsState()
    val gForce by viewModel.gForce.collectAsState()
    val peakGForce by viewModel.peakGForce.collectAsState()
    val fuelTrimFocused by viewModel.fuelTrimFocused.collectAsState()
    val driveEndDetected by viewModel.driveEndDetected.collectAsState()
    val activeFindingCount = activeFindings.count {
        it.value.status == FindingStatus.ACTIVE && it.value.finding.severity != FindingSeverity.INFO
    }
    val dtcCount = (dtcScreenState as? DtcScreenState.Loaded)?.result?.confirmedCount ?: 0
    val activeTab by viewModel.activeTab.collectAsState()
    var showFocusModes by rememberSaveable { mutableStateOf(false) }
    var showDiagnostics by rememberSaveable { mutableStateOf(false) }
    val recordingState by viewModel.recordingState.collectAsState()
    val checkpointFailed by viewModel.checkpointFailed.collectAsState()
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showAbout by rememberSaveable { mutableStateOf(false) }

    fun selectTab(tab: ActiveTab) {
        showDiagnostics = false
        showFocusModes = false
        if (tab == ActiveTab.HEALTH && fuelTrimFocused) viewModel.setFuelTrimFocused(false)
        viewModel.setActiveTab(tab)
    }

    BackHandler(enabled = showDiagnostics) { showDiagnostics = false }
    BackHandler(enabled = showSettings) { showSettings = false }
    BackHandler(enabled = showAbout) { showAbout = false }
    BackHandler(enabled = activeTab != ActiveTab.OVERVIEW && !showSettings && !showAbout) {
        selectTab(ActiveTab.OVERVIEW)
    }
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as android.app.Activity).window
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val exportCsv = rememberCsvExportAction { output -> requireNotNull(recording).writeCsv(output) }

    if (showSettings) {
        SettingsScreen(viewModel = viewModel, onBack = { showSettings = false })
        return
    }

    if (showAbout) {
        AboutScreen(onBack = { showAbout = false })
        return
    }

    OBDvisTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Background),
        ) {
            Column {
                SessionHeader(
                    deviceName = (connectionState as? ConnectionState.Connected)?.deviceName ?: "",
                    driveEndDetected = driveEndDetected,
                    onAbout = { showAbout = true }, onSettings = { showSettings = true },
                    onEndDrive = viewModel::disconnect,
                    onExportCsv = { exportCsv("obd_session.csv") },
                    canExportCsv = recording != null,
                ) {
                    if (activeTab == ActiveTab.LIVE) {
                        FilledTonalIconButton(onClick = viewModel::markEvent, enabled = recording != null) {
                            BadgedBox(badge = {
                                if (markers.isNotEmpty()) Badge { Text(markers.size.toString()) }
                            }) {
                                Icon(Icons.Default.Flag, "Mark event")
                            }
                        }
                    }
                }
                HorizontalDivider(color = Border)
            }

            if (recordingState == RecordingState.PAUSED) {
                StorageWarning("Recording paused. Check free space. Live readings continue.", viewModel::retryRecording)
            }
            if (checkpointFailed) {
                StorageWarning("Recovery checkpoint failed. Retrying every 15 seconds.", viewModel::retryCheckpoint)
            }
            if (showDiagnostics) {
                ConnectionPanelScreen(viewModel, Modifier.weight(1f)) { showDiagnostics = false }
            } else if (activeTab == ActiveTab.OVERVIEW) {
                OverviewScreen(
                    latestValues       = latestValues,
                    onDiagnostics = { showDiagnostics = true },
                    recordingLabel = when (recordingState) {
                        RecordingState.WAITING -> "Waiting for samples"
                        RecordingState.RECORDING -> "Recording"
                        RecordingState.PAUSED -> "Recording paused"
                        RecordingState.RETRYING -> "Retrying recording"
                        RecordingState.RESUMED -> "Recording · gaps"
                    },
                    adapterName        = (connectionState as? ConnectionState.Connected)?.deviceName,
                    demo               = viewModel.isDemoSession,
                    rates              = viewModel.readRates.collectAsState(initial = emptyMap()).value,
                    ecuResponseMs      = viewModel.ecuResponseMs.collectAsState().value,
                    chartData          = chartData,
                    healthState        = healthState,
                    gForce             = gForce,
                    peakGForce         = peakGForce,
                    onResetPeaks       = viewModel::resetPeakGForce,
                    modifier           = Modifier.fillMaxWidth().weight(1f),
                )
            } else if (activeTab == ActiveTab.DTC) {
                DtcScreen(
                    state    = dtcScreenState,
                    clearHistory = viewModel.clearHistory.collectAsState().value,
                    onRead   = viewModel::readDtcs,
                    onClear  = viewModel::clearDtcs,
                    onSearchDtc = context::searchForDtc,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            } else if (activeTab == ActiveTab.HEALTH) {
                if (fuelTrimFocused) {
                    FuelTrimDivePanel(
                        chartData = chartData,
                        latestValues = latestValues,
                        healthState = healthState,
                        onClose = { viewModel.setFuelTrimFocused(false) },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                } else if (showFocusModes) {
                    FocusModesScreen(
                        onBack = { showFocusModes = false },
                        onFuelTrim = { viewModel.setFuelTrimFocused(true) },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                } else {
                    VehicleHealthScreen(
                        healthState = healthState,
                        activeFindings = activeFindings,
                        findingEventLog = findingEventLog,
                        pastFindings = viewModel.pastFindings.collectAsState().value,
                        autoUpdateEnabled = healthAutoUpdateEnabled,
                        onToggleAutoUpdate = viewModel::toggleHealthAutoUpdate,
                        sensorSets = sets,
                        onUseHealthPreset = { viewModel.selectSensorSet(LiveSensorSets.HEALTH_ID) },
                        onOpenFocusModes = { showFocusModes = true },
                        onOpenDtcs = { selectTab(ActiveTab.DTC) },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            } else {
                val prioritiesEnabled by viewModel.livePrioritiesEnabled.collectAsState()
                SensorSidebar(
                    pids = PidRegistry.all,
                    enabledPids = sets.enabledPids,
                    latestValues = latestValues,
                    rates = viewModel.readRates.collectAsState(initial = emptyMap()).value,
                    onToggle = viewModel::togglePid,
                    onSetEnabled = viewModel::setPidsEnabled,
                    normalizeChart = normalizeChart,
                    onToggleNormalize = viewModel::toggleNormalizeChart,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    priorityPicker = if (prioritiesEnabled) { pid ->
                        LivePriorityPicker(pid, sets.priorityOf(pid.id)) { viewModel.setLivePriority(pid.id, it) }
                    } else null,
                    setPicker = { modifier ->
                        LiveSensorSetPicker(sets, viewModel::selectSensorSet, viewModel::saveSensorSetAs,
                            viewModel::renameSensorSet, viewModel::deleteSelectedSensorSet, viewModel::saveSensorSetChanges, modifier)
                    },
                ) { chartModifier ->
                    val seconds by viewModel.liveSeconds.collectAsState()
                    LiveLineChart(chartData, sets.enabledPids, normalizeChart, chartModifier.padding(8.dp),
                        recording, markers, seconds.toFloat())
                }
            }
            HorizontalDivider(color = Border)
            DashboardTabs(
                selected = activeTab,
                findingCount = activeFindingCount,
                dtcCount = dtcCount,
                onSelect = ::selectTab,
            )
        }
    }
}

@Composable
private fun StorageWarning(message: String, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(DangerContainer).padding(horizontal = AppSpace.md),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), color = Danger, style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}
