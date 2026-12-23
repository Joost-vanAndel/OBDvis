package com.obdvis.android.ui

import com.obdvis.android.ui.components.AppHeader
import com.obdvis.android.ui.components.ErrorBanner
import com.obdvis.android.ui.dtc.ClearHistory
import com.obdvis.android.ui.dtc.DtcAvailability
import androidx.compose.ui.geometry.Offset
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.obdvis.android.domain.LiveSensorSets
import com.obdvis.android.domain.health.AggregatedFinding
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcInfo
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.OperatingState
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.WarmUpPhase.Companion.WARM_COOLANT_C
import com.obdvis.android.ui.theme.*
import com.obdvis.android.data.history.DriveRecording
import com.obdvis.android.domain.PidRegistry
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@Composable
fun PostDriveScreen(
    drive: SavedDrive,
    onDismiss: () -> Unit,
    onSearchDtc: (String) -> Unit,
    title: String = "Drive Summary",
    onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    sensorSets: LiveSensorSets = LiveSensorSets(),
    onRename: ((Long, String) -> Unit)? = null,
    saveState: DriveSaveState? = null,
    onRetrySave: () -> Unit = {},
    sessionError: String? = null,
) {
    var viewing by rememberSaveable(drive.id) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var confirmLeave by rememberSaveable(drive.id) { mutableStateOf(false) }
    fun leave() {
        when (saveState) {
            DriveSaveState.SAVING -> Unit
            DriveSaveState.FAILED -> confirmLeave = true
            else -> onDismiss()
        }
    }
    BackHandler { if (viewing) viewing = false else leave() }
    if (viewing) {
        OBDvisTheme { DriveRecordingScreen(drive, sensorSets, modifier) { viewing = false } }
        return
    }
    val data = drive.summary
    val exportCsv = rememberCsvExportAction(drive::writeCsv)
    var showDeleteConfirmation by remember { mutableStateOf(false) }

    OBDvisTheme {
        Column(
            modifier = modifier
                .fillMaxSize()
                .background(Background),
        ) {
            AppHeader(title, onBack = ::leave) {
                TextButton(
                    onClick = { exportCsv("obd_drive_${data.sessionStartMs}.csv") },
                    enabled = drive.hasSamples,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Icon(
                        Icons.Default.Download,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text("CSV")
                }
                if (onDelete != null) {
                    IconButton(onClick = { showDeleteConfirmation = true }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete drive", tint = SubText)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(AppSpace.lg),
            ) {
                if (sessionError != null) {
                    ErrorBanner("Drive ended unexpectedly", sessionError)
                }
                when (saveState) {
                    DriveSaveState.SAVING -> Text("Saving drive…", color = SubText)
                    DriveSaveState.SAVED -> Text("Saved to drive history", color = Success)
                    DriveSaveState.FAILED -> {
                        Text("Drive summary could not be saved. Check free space and retry.", color = Danger)
                        Button(onClick = onRetrySave) { Text("Retry save") }
                    }
                    null -> Unit
                }
                if (drive.recordingIncomplete) {
                    Text("Recording interrupted. Some sensor readings may be missing.", color = Danger)
                }
                if (onRename != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(drive.name ?: "Name drive", modifier = Modifier.weight(1f), color = OnSurface)
                        DriveNameEditor(drive, onRename)
                    }
                }
                SessionOverviewCard(data, drive.adapterName)
                if (drive.hasSamples) {
                    OutlinedButton(onClick = { viewing = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (drive.markers.isEmpty()) "View recorded sensors" else "View recorded sensors · ${drive.markers.size} marked")
                    }
                }
                PeakValuesCard(drive)
                OperatingStatesCard(data)
                WarmUpCard(data)
                GForceCard(data)
                DtcSummaryCard(data, onSearchDtc)
                ClearHistory(data.clearHistory, onSearchDtc, "No DTC clears saved with this drive.")
                NotableFindingsCard(data)
            }
        }

        if (confirmLeave) {
            AlertDialog(
                onDismissRequest = { confirmLeave = false },
                title = { Text("Leave without saving?") },
                text = { Text("The full summary may be lost. You can retry saving or export available samples first.") },
                confirmButton = { TextButton(onClick = onDismiss) { Text("Leave") } },
                dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Stay") } },
            )
        }
        if (showDeleteConfirmation && onDelete != null) {
            AlertDialog(
                onDismissRequest = { showDeleteConfirmation = false },
                title = { Text("Delete saved drive?") },
                text = { Text("This drive summary and its CSV data will be removed from this device.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showDeleteConfirmation = false
                            onDelete()
                        }
                    ) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteConfirmation = false }) { Text("Cancel") }
                },
            )
        }
    }
}

// ── Cards ──────────────────────────────────────────────────────────────────────

@Composable
private fun SummaryCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AppSpace.xs),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title.uppercase(), style = AppType.instrumentLabel, color = SubText)
        content()
    }
}

@Composable
private fun SessionOverviewCard(data: PostDriveData, adapter: String?) {
    val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(data.durationMs)
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    val durationText = when {
        hours > 0 -> "${hours}h ${minutes}m"
        else      -> "${minutes}m"
    }

    SummaryCard("Session") {
        adapter?.let { Text("Adapter · $it", color = SubText) }
        MetricGrid(listOf(
            "Duration" to if (totalMinutes == 0L) "${data.durationMs / 1000}s" else durationText,
            "Average read rate" to (data.averageReadRateHz?.let { "%.1f Hz".format(it) } ?: "—"),
            "Health checks" to data.totalHealthChecks.toString(),
            "DTCs" to if (data.dtcResult.complete) data.dtcResult.totalCount.toString() else "—",
        ), highlight = if (data.dtcResult.isEmpty || !data.dtcResult.complete) null else "DTCs", labelsFirst = false, columns = 2)
    }
}

@Composable
private fun MetricGrid(
    metrics: List<Pair<String, String>>,
    highlight: String? = null,
    labelsFirst: Boolean = true,
    columns: Int = 3,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val count = minOf(columns, (maxWidth.value / (88f * LocalDensity.current.fontScale)).toInt().coerceAtLeast(1))
        Column(verticalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
            metrics.chunked(count).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
                    row.forEach { (label, value) ->
                        val accent = if (label == highlight) SpeedSignal else OnSurface
                        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}
                            .background(Surface, MaterialTheme.shapes.small)
                            .border(1.dp, if (label == highlight) SpeedSignal else Border, MaterialTheme.shapes.small)
                            .padding(AppSpace.xs), verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
                            if (labelsFirst) Text(label, style = MaterialTheme.typography.labelSmall, color = SubText)
                            Text(value, style = MaterialTheme.typography.titleMedium.merge(AppType.numeric), color = accent)
                            if (!labelsFirst) Text(label, style = MaterialTheme.typography.labelSmall, color = SubText)
                        }
                    }
                    repeat(count - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun OperatingStatesCard(data: PostDriveData) {
    val counts = data.operatingStateBreakdown.filterValues { it > 0 }.toSortedMap()
    val total = counts.values.sum()
    SummaryCard("Operating states") {
        if (total == 0) {
            Text("No operating states recorded.", color = SubText)
            return@SummaryCard
        }
        Column(Modifier.fillMaxWidth().background(Surface, MaterialTheme.shapes.medium)
            .border(1.dp, Border, MaterialTheme.shapes.medium).padding(AppSpace.md),
            verticalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(148.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize().padding(12.dp)) {
                    var angle = -90f
                    counts.forEach { (state, count) ->
                        val sweep = count * 360f / total
                        drawArc(state.displayColor, angle, sweep, false, style = Stroke(17.dp.toPx()))
                        angle += sweep
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("$total", style = AppType.reading)
                    Text("checks", style = MaterialTheme.typography.labelSmall, color = SubText)
                }
            }
            HorizontalDivider(color = Border)
            val columns = if (LocalDensity.current.fontScale > 1.15f) 1 else 2
            counts.entries.chunked(columns).forEach { entries ->
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpace.md)) {
                    entries.forEach { (state, count) ->
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
                            Spacer(Modifier.size(8.dp).background(state.displayColor, CircleShape))
                            Text(state.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("${(100f * count / total).roundToInt()}%", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    repeat(columns - entries.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun WarmUpCard(data: PostDriveData) {
    val durations = data.warmUpDurations
    SummaryCard("Engine warm-up") {
        if (durations == null || data.durationMs <= 0L) {
            Text("Warm-up timing unavailable for this drive", color = SubText)
            return@SummaryCard
        }
        val timeToWarm = when (val ms = durations.timeToWarmMs) {
            null -> if (data.peakCoolantTempC?.let { it < WARM_COOLANT_C } == true) "Not observed" else "Unavailable"
            0L -> "Warm at first reading"
            else -> {
                val seconds = TimeUnit.MILLISECONDS.toSeconds(ms)
                "${seconds / 60}m ${seconds % 60}s"
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
            val origin = if (durations.timedFromSessionStart) "recording start" else "engine start"
            Text("Time to ${WARM_COOLANT_C.toInt()} °C from $origin", Modifier.weight(1f), color = OnSurface)
            Text(timeToWarm, color = OnSurface)
        }
        val unknownMs = (data.durationMs - durations.coldMs - durations.warmedUpMs - durations.beforeStartMs).coerceAtLeast(0L)
        val phases = listOfNotNull(
            if (durations.beforeStartMs > 0) Triple("Engine not started", durations.beforeStartMs, SubText) else null,
            Triple("Cold start", durations.coldMs, EngineSignal),
            Triple("Warmed up", durations.warmedUpMs, Success),
            Triple("Unknown", unknownMs, Border),
        )
        Row(Modifier.fillMaxWidth().height(8.dp)) {
            phases.forEach { (_, ms, color) ->
                if (ms > 0) Spacer(Modifier.weight(ms.toFloat()).fillMaxHeight().background(color))
            }
        }
        phases.forEach { (label, ms, color) ->
            val percentage = (ms * 100.0 / data.durationMs).roundToInt()
            if (label != "Unknown" || percentage > 0) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.size(8.dp).background(color))
                    Text(label, color = OnSurface, modifier = Modifier.weight(1f))
                    Text("%d%%".format(percentage), color = SubText)
                }
            }
        }
    }
}

@Composable
private fun PeakValuesCard(drive: SavedDrive) {
    val data = drive.summary
    var expanded by rememberSaveable(drive.id) { mutableStateOf(false) }
    SummaryCard("Peak readings") {
        MetricGrid(buildList {
            add("RPM" to (data.peakRpm?.let { "%,.0f".format(it) } ?: "—"))
            add("Speed" to (data.peakSpeedKph?.let { "%.0f km/h".format(it) } ?: "—"))
            add("Coolant" to (data.peakCoolantTempC?.let { "%.0f °C".format(it) } ?: "—"))
            data.peakOilTempC?.let { add("Oil" to "%.0f °C".format(it)) }
        }, columns = if (data.peakOilTempC == null) 3 else 2)
        if (drive.hasSamples) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Show less" else "Show all sensors")
            }
            if (expanded) SensorStatisticsTable(drive)
        }
    }
}

@Composable
private fun SensorStatisticsTable(drive: SavedDrive) {
    var result by remember(drive.id) { mutableStateOf<Result<DriveRecording>?>(null) }
    LaunchedEffect(drive.id) {
        result = withContext(Dispatchers.IO) {
            try { Result.success(DriveRecording(drive)) }
            catch (e: IOException) { Result.failure(e) }
        }
    }
    val stats = result?.getOrNull()?.statistics
    if (stats.isNullOrEmpty()) {
        Text(when {
            result == null -> "Reading sensors…"
            result?.isFailure == true -> "Couldn’t read this recording."
            else -> "No recorded sensors available."
        }, color = SubText)
        return
    }
    val sensors = PidRegistry.byId
    for ((id, values) in stats) {
        val pid = sensors[id]
        HorizontalDivider(color = Border)
        Text(listOfNotNull(pid?.name ?: id, pid?.unit?.takeIf { it.isNotBlank() }).joinToString(" · "),
            style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth()) {
            for ((label, value) in listOf("Min" to values.minimum, "Avg" to values.average, "Max" to values.maximum)) {
                Column(Modifier.weight(1f)) {
                    Text(label, color = SubText, style = MaterialTheme.typography.labelSmall)
                    Text("%.3f".format(value).trimEnd('0').trimEnd('.', ','), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun GForceCard(data: PostDriveData) {
    SummaryCard("G-force peaks") {
        val peaks = data.peakGForce
        if (peaks == null) {
            Text("No G-force readings recorded.", style = MaterialTheme.typography.bodySmall, color = SubText)
        } else {
            val scale = kotlin.math.ceil(maxOf(peaks.left, peaks.right, peaks.forward, peaks.backward)).coerceAtLeast(1f)
            Column(Modifier.fillMaxWidth().background(Surface, MaterialTheme.shapes.medium).padding(AppSpace.sm),
                horizontalAlignment = Alignment.CenterHorizontally) {
                DirectionalPeak("Braking", peaks.backward, PrimaryVar)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { DirectionalPeak("Left", peaks.left, EngineSignal) }
                    Canvas(Modifier.size(100.dp).padding(AppSpace.xs)) {
                        val dotRadius = 4.dp.toPx()
                        val radius = size.minDimension / 2f - dotRadius
                        drawCircle(Border, radius, style = Stroke(1.dp.toPx()))
                        drawCircle(Border, radius / 2f, style = Stroke(1.dp.toPx()))
                        val horizontal = Offset(radius, 0f)
                        val vertical = Offset(0f, radius)
                        drawLine(Border, center - horizontal, center + horizontal, 1.dp.toPx())
                        drawLine(Border, center - vertical, center + vertical, 1.dp.toPx())
                        drawCircle(OnSurface, 2.dp.toPx())
                        fun peakDot(direction: Offset, value: Float, color: Color) {
                            if (value > 0f) drawCircle(color, dotRadius, center + direction * (value / scale))
                        }
                        peakDot(-horizontal, peaks.left, EngineSignal)
                        peakDot(horizontal, peaks.right, EngineSignal)
                        peakDot(-vertical, peaks.backward, PrimaryVar)
                        peakDot(vertical, peaks.forward, PrimaryVar)
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { DirectionalPeak("Right", peaks.right, EngineSignal) }
                }
                DirectionalPeak("Acceleration", peaks.forward, PrimaryVar)
                Text("Outer ring %.0f g".format(scale), Modifier.padding(top = AppSpace.xs),
                    style = MaterialTheme.typography.labelSmall, color = SubText)
            }
        }
    }
}

@Composable
private fun DirectionalPeak(label: String, value: Float, color: Color) {
    Column(Modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = SubText)
        Text("%.2f g".format(value), style = MaterialTheme.typography.titleSmall.merge(AppType.numeric), color = color)
    }
}

@Composable
private fun DtcSummaryCard(data: PostDriveData, onSearchDtc: (String) -> Unit) {
    if (data.dtcResult.isEmpty && (data.dtcResult.complete || data.dtcResult == DtcReadResult.UNREAD)) return

    SummaryCard("Fault codes") {
        if (!data.dtcResult.complete) DtcAvailability(data.dtcResult)
        if (data.dtcResult.stored.isNotEmpty()) {
            DtcCodeSection(
                label = "Stored",
                codes = data.dtcResult.stored,
                isStored = true,
                onSearchDtc = onSearchDtc,
            )
        }
        if (data.dtcResult.pending.isNotEmpty()) {
            DtcCodeSection(
                label = "Pending",
                codes = data.dtcResult.pending,
                isStored = false,
                onSearchDtc = onSearchDtc,
            )
        }
    }
}

@Composable
private fun DtcCodeSection(
    label: String,
    codes: List<String>,
    isStored: Boolean,
    onSearchDtc: (String) -> Unit,
) {
    val accentColor = if (isStored) Danger else Caution
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "$label (${codes.size})",
            color = SubText,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        codes.forEach { code ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(0.5.dp, accentColor.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                    .background(SurfaceVar, RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = "Search for $code") { onSearchDtc(code) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(accentColor, RoundedCornerShape(4.dp))
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(code, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OnSurface)
                    Text(
                        DtcInfo.genericExplanation(code),
                        fontSize = 12.sp,
                        color = OnSurface,
                        lineHeight = 16.sp,
                    )
                    Text(DtcInfo.systemLabel(code), fontSize = 12.sp, color = SubText)
                }
                Icon(
                    Icons.Default.Search,
                    contentDescription = "Search for $code",
                    tint = SubText,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun NotableFindingsCard(data: PostDriveData) {
    val findings = data.aggregatedFindings.filter { it.finding.severity != FindingSeverity.INFO }
    if (findings.isEmpty()) {
        SummaryCard("Findings") {
            Text("No notable findings this drive.", color = SubText, fontSize = 13.sp)
        }
        return
    }

    SummaryCard("Findings") {
        findings.forEach { agg -> FindingRow(agg, sessionStartMs = data.sessionStartMs) }
    }
}

// ── Finding row ────────────────────────────────────────────────────────────────

private val FindingSeverity.severityColor: Color get() = when (this) {
    FindingSeverity.HIGH   -> Danger
    FindingSeverity.MEDIUM -> Warning
    FindingSeverity.LOW    -> Caution
    FindingSeverity.INFO   -> SubText
}

private val FindingSeverity.severityLabel: String get() = when (this) {
    FindingSeverity.HIGH   -> "HIGH"
    FindingSeverity.MEDIUM -> "MED"
    FindingSeverity.LOW    -> "LOW"
    FindingSeverity.INFO   -> "INFO"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FindingRow(agg: AggregatedFinding, sessionStartMs: Long) {
    var expanded by remember { mutableStateOf(agg.finding.severity == FindingSeverity.HIGH) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, agg.finding.severity.severityColor.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
            .background(Surface, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                agg.finding.severity.severityLabel,
                color = agg.finding.severity.severityColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(agg.finding.severity.severityColor.copy(alpha = 0.15f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
            Text(
                agg.finding.title,
                color = OnSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Text(if (expanded) "Less" else "More", color = SubText, fontSize = 12.sp)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(AppSpace.xs), verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
            Text(
                "Found in ${agg.occurrences * 100 / agg.totalSnapshots.coerceAtLeast(1)}% of checks",
                color = SubText,
                fontSize = 12.sp,
            )
            Text(
                "Confidence: ${agg.finding.confidence.name.lowercase().replaceFirstChar { it.uppercase() }}",
                color = SubText,
                fontSize = 12.sp,
            )
        }
        if (expanded) {
            Text(
                agg.finding.description,
                color = OnSurface.copy(alpha = 0.8f),
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            if (agg.finding.evidence.isNotEmpty()) {
                HorizontalDivider(color = Border, thickness = 0.5.dp)
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    agg.finding.evidence.forEach { (label, value) ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, color = SubText, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            Text(value, color = OnSurface, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
            val firstOffset = driveOffsetLabel(agg.firstSeenMs - sessionStartMs)
            val lastOffset  = driveOffsetLabel(agg.lastSeenMs  - sessionStartMs)
            val timingText = if (firstOffset == lastOffset) "At $firstOffset" else "$firstOffset – $lastOffset"
            Text(timingText, color = SubText, fontSize = 12.sp)
        }
    }
}

private fun driveOffsetLabel(offsetMs: Long): String {
    val totalSec = (offsetMs / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return if (min > 0) "${min}m ${sec}s" else "${sec}s"
}
