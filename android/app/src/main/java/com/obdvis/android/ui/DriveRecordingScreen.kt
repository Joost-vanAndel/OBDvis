package com.obdvis.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.github.mikephil.charting.data.Entry
import com.obdvis.android.data.history.DriveRecording
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.ui.components.AppHeader
import com.obdvis.android.ui.components.LiveTimeWindow
import com.obdvis.android.ui.components.SensorChart
import com.obdvis.android.ui.components.SensorSidebar
import com.obdvis.android.ui.theme.Background
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.ui.components.SensorEntry
import com.obdvis.android.ui.components.RecordedSensorSetPicker
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DriveRecordingScreen(drive: SavedDrive, sensorSets: LiveSensorSets, modifier: Modifier, onBack: () -> Unit) {
    var recording by remember(drive.id) { mutableStateOf<DriveRecording?>(null) }
    var failed by remember(drive.id) { mutableStateOf(false) }
    LaunchedEffect(drive.id) {
        try {
            recording = withContext(Dispatchers.IO) { DriveRecording(drive) }
        } catch (_: IOException) {
            failed = true
        }
    }
    Column(modifier.fillMaxSize().background(Background)) {
        AppHeader("Recorded sensors", onBack)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val source = recording
            val pids = remember(source) { PidRegistry.all.filter { it.id in source?.ids.orEmpty() } }
            when {
                failed -> Text("Couldn’t read this recording.")
                source == null -> CircularProgressIndicator()
                pids.isEmpty() -> Text("No recorded sensors available.")
                else -> RecordingPlot(source, pids, sensorSets) { failed = true }
            }
        }
    }
}

@Composable
private fun RecordingPlot(source: DriveRecording, pids: List<PidDefinition>, sensorSets: LiveSensorSets, onError: () -> Unit) {
    val choices = remember(pids, sensorSets) { sensorSets.forRecording(pids.mapTo(linkedSetOf()) { it.id }) }
    var selectedId by rememberSaveable { mutableStateOf(choices.first().id) }
    var selected by rememberSaveable { mutableStateOf(ArrayList(choices.first().pidIds)) }
    val enabled = remember(selected, pids) { pids.filterTo(linkedSetOf()) { it.id in selected } }
    var normalize by rememberSaveable { mutableStateOf(true) }
    val window = remember(source) { LiveTimeWindow(startFull = true) }
    var bounds by remember(source) { mutableStateOf(window.bounds(0f, source.duration)) }
    var columns by remember { mutableIntStateOf(0) }
    // A gesture changes the query, but the last plot stays visible until its replacement arrives.
    var loaded by remember(source, enabled) { mutableStateOf<Map<String, List<Entry>>?>(null) }

    LaunchedEffect(source, bounds, enabled, columns) {
        if (columns == 0) return@LaunchedEffect
        val visible = bounds
        val sensors = enabled.associateBy { it.id }
        val width = columns
        try {
            loaded = withContext(Dispatchers.IO) {
                source.window(visible.left, visible.left + visible.width, sensors.keys, width)
                    .mapValues { (id, points) -> points.map { SensorEntry(it.seconds, it.value, it.startsSegment, sensors[id]) } }
            }
        } catch (_: IOException) {
            onError()
        }
    }

    val data = loaded.orEmpty()
    val lastValues = remember(data) {
        data.mapNotNull { (id, points) -> points.lastOrNull()?.let { id to it.y } }.toMap()
    }
    Column(Modifier.fillMaxSize()) {
        if (source.markers.isNotEmpty()) {
            LazyRow {
                itemsIndexed(source.markers) { index, seconds ->
                    TextButton(onClick = {
                        window.focus(seconds, source.duration)
                        bounds = window.bounds(0f, source.duration)
                    }) {
                        Text("#${index + 1} · %d:%02d".format(seconds.toInt() / 60, seconds.toInt() % 60))
                    }
                }
            }
        }
        SensorSidebar(
            pids = pids,
            enabledPids = enabled,
            latestValues = lastValues,
            rates = null,
            setPicker = { modifier ->
                RecordedSensorSetPicker(choices, selectedId, selected.toSet(), modifier) { set ->
                    selectedId = set.id
                    selected = ArrayList(set.pidIds)
                }
            },
            onToggle = { pid ->
                selected = ArrayList(if (pid in enabled) selected - pid.id else selected + pid.id)
            },
            onSetEnabled = { matches, add ->
                val ids = matches.map { it.id }
                selected = ArrayList(if (add) selected.union(ids) else selected.subtract(ids.toSet()))
            },
            normalizeChart = normalize,
            onToggleNormalize = { normalize = !normalize },
            modifier = Modifier.fillMaxSize(),
        ) { chartModifier ->
            Box(chartModifier.padding(8.dp), contentAlignment = Alignment.Center) {
                SensorChart(
                    data, enabled, normalize, bounds, Modifier.fillMaxSize(),
                    onResize = { columns = it },
                    onGestureEnd = { left, right, end, initialLeft, initialRight ->
                        window.release(left, right, end, initialLeft, initialRight)
                        bounds = window.bounds(0f, source.duration)
                    },
                    showReset = bounds.width < source.duration,
                    onReset = {
                        window.reset()
                        bounds = window.bounds(0f, source.duration)
                    },
                    saved = true,
                    markers = source.markers,
                )
                if (loaded == null) {
                    Box(Modifier.fillMaxSize().background(Background), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }
}
