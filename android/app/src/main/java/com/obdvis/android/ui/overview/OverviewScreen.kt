package com.obdvis.android.ui.overview

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.obdvis.android.ui.components.SectionHeading
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import com.github.mikephil.charting.data.Entry
import com.obdvis.android.domain.health.*
import com.obdvis.android.ui.theme.*
import kotlin.math.sqrt

@Composable
fun OverviewScreen(
    latestValues: Map<String, Float>,
    chartData: Map<String, List<Entry>>,
    healthState: HealthState,
    gForce: Pair<Float, Float>,
    peakGForce: PeakGForce,
    onResetPeaks: () -> Unit,
    modifier: Modifier = Modifier,
    adapterName: String? = null,
    demo: Boolean = false,
    ecuResponseMs: Long? = null,
    rates: Map<String, Float> = emptyMap(),
    onDiagnostics: (() -> Unit)? = null,
    recordingLabel: String? = null,
) {
    val speed = latestValues["speed"]
    val rpm = latestValues["rpm"]
    val coolant = latestValues["coolant"]
    val oil = latestValues["oil_temp"]
    val battery = latestValues["obd_voltage"] ?: latestValues["ecu_voltage"]
    val throttle = latestValues["throttle"]
    val speedEntries = if (speed == null) emptyList() else chartData["speed"].orEmpty()
    val summary = healthState.summaryOrNull()
    val largeText = LocalDensity.current.fontScale > 1.3f

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 920.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(AppSpace.md),
            verticalArrangement = Arrangement.spacedBy(AppSpace.sm),
        ) {
            ConnectionPanel(adapterName, demo, rates, ecuResponseMs, battery, summary, onDiagnostics, recordingLabel)

            InstrumentPair(largeText,
                first = { SpeedGauge("ENGINE SPEED", rpm, "rpm", 8000, EngineSignal, it) },
                second = { SpeedGauge("ROAD SPEED", speed, "km/h", 240, Primary, it) },
            )
            InstrumentPair(largeText,
                first = { InstrumentCard("COOLANT", coolant, "°C", -40f, 150f,
                    coolantColor(coolant), "Engine coolant", it) },
                second = { InstrumentCard("ENGINE OIL", oil, "°C", -40f, 150f,
                    PrimaryVar, "Oil temperature", it) },
            )

            GForceCard(gForce, peakGForce, onResetPeaks)

            InstrumentPanel {
                SectionHeading("Motion & response")
                ThrottleBar(throttle)
                Text("Recent speed", style = MaterialTheme.typography.labelSmall, color = SubText)
                Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
                    if (speedEntries.size >= 3) {
                        SpeedSparkline(speedEntries.takeLast(60), Modifier.fillMaxSize())
                    } else {
                        Text("Awaiting speed data", style = MaterialTheme.typography.bodySmall, color = SubText)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionPanel(adapterName: String?, demo: Boolean, rates: Map<String, Float>,
    ecuResponseMs: Long?, battery: Float?, summary: DiagnosticSummary?,
    onDiagnostics: (() -> Unit)?, recordingLabel: String?) {
    val receiving = rates.any { (id, rate) -> id != "obd_voltage" && rate > 0f }
    val status = when {
        demo -> "Demo"
        receiving -> "ECU ready"
        adapterName != null -> "Awaiting ECU"
        else -> "Offline"
    }
    InstrumentPanel {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("ECU LINK", Modifier.weight(1f), style = AppType.instrumentLabel, color = PrimaryVar)
            Surface(shape = RoundedCornerShape(50), color = SurfaceVar) {
                Row(Modifier.padding(horizontal = AppSpace.xs, vertical = AppSpace.xxs),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
                    Spacer(Modifier.size(6.dp).background(if (receiving && !demo) Success else SubText, RoundedCornerShape(50)))
                    Text(status, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 290.dp * LocalDensity.current.fontScale
            val adapter = @Composable {
                Column {
                    Text(if (demo) "Simulated adapter" else adapterName ?: "OBD adapter",
                        style = MaterialTheme.typography.titleMedium)
                    if (!demo && adapterName != null) Text("Bluetooth · ELM327", style = MaterialTheme.typography.bodySmall, color = SubText)
                    // Reserve the same line while the vehicle switches between drive modes.
                    Text(if (summary?.vehicleState?.electricDrive == true) "Electric drive" else "",
                        style = MaterialTheme.typography.labelMedium, color = ElectricSignal, maxLines = 1)
                }
            }
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
                    adapter()
                    DrivingStateChip(summary)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
                    Box(Modifier.weight(1.2f)) { adapter() }
                    DrivingStateChip(summary, Modifier.weight(1f), Alignment.End)
                }
            }
        }
        HorizontalDivider(color = Border)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val rate = "%.1f Hz".format(rates.values.sum())
            val latency = ecuResponseMs?.let { "$it ms" } ?: "—"
            val voltage = battery?.let { "%.1f V".format(it) } ?: "—"
            if (maxWidth < (if (demo) 190.dp else 310.dp) * LocalDensity.current.fontScale) {
                Column {
                    CompactReading("READ RATE", rate)
                    if (!demo) CompactReading("LAST RESPONSE", latency)
                    CompactReading("BATTERY", voltage)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
                    LinkReading("READ RATE", rate, Modifier.weight(1f), Alignment.Start)
                    if (!demo) LinkReading("LAST RESPONSE", latency, Modifier.weight(1f), Alignment.CenterHorizontally)
                    LinkReading("BATTERY", voltage, Modifier.weight(1f), Alignment.End)
                }
            }
        }
        if (onDiagnostics != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(recordingLabel.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = SubText)
                TextButton(onClick = onDiagnostics) { Text("Connection diagnostics") }
            }
        }
    }
}

@Composable
private fun LinkReading(label: String, value: String, modifier: Modifier, alignment: Alignment.Horizontal) {
    Column(modifier, horizontalAlignment = alignment) {
        Text(label, style = AppType.instrumentLabel, color = SubText)
        Text(value, style = MaterialTheme.typography.titleMedium.merge(AppType.numeric), maxLines = 1)
    }
}

@Composable
private fun GForceCard(gForce: Pair<Float, Float>, peaks: PeakGForce, onResetPeaks: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // A braking vehicle pitches the occupant forward. The stored signal measures vehicle acceleration.
    val feltLongitudinalG = -gForce.second
    InstrumentPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SectionHeading("G-force dynamics", "1 g outer ring")
            }
            IconButton(onClick = { expanded = !expanded }) {
                Icon(
                    if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Hide directional peaks" else "Show directional peaks",
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(AppSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GForceIndicator(gForce.first, feltLongitudinalG, onResetPeaks, Modifier.size(80.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
                CompactReading("LATERAL", "%+.2f g".format(gForce.first))
                CompactReading("LONGITUDINAL", "%+.2f g".format(feltLongitudinalG))
            }
        }
        if (expanded) {
            Text("Directional peaks", style = MaterialTheme.typography.labelSmall, color = SubText)
            Text("Left %.2f g · Right %.2f g\nBraking %.2f g · Acceleration %.2f g".format(
                peaks.left, peaks.right, peaks.backward, peaks.forward),
                style = MaterialTheme.typography.bodySmall, color = SubText)
            TextButton(onClick = onResetPeaks, modifier = Modifier.align(Alignment.End)) {
                Text("Reset G-force peaks")
            }
        }
    }
}

@Composable
private fun InstrumentPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Surface, shape = MaterialTheme.shapes.medium, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(AppSpace.sm), verticalArrangement = Arrangement.spacedBy(AppSpace.sm),
            content = content)
    }
}

@Composable
private fun InstrumentPair(
    stacked: Boolean,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    if (stacked) {
        Column(verticalArrangement = Arrangement.spacedBy(AppSpace.sm)) {
            first(Modifier.fillMaxWidth())
            second(Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AppSpace.xs)) {
            first(Modifier.weight(1f))
            second(Modifier.weight(1f))
        }
    }
}

@Composable
private fun SpeedGauge(
    label: String, value: Float?, unit: String, max: Int, accent: Color, modifier: Modifier,
) {
    InstrumentPanel(modifier.semantics(mergeDescendants = true) {}) {
        Text(label, style = AppType.instrumentLabel, color = SubText)
        Column(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 200.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Canvas(Modifier.fillMaxWidth().aspectRatio(2f)) {
                val inset = 4.dp.toPx()
                val pivot = Offset(center.x, size.height - inset)
                val radius = pivot.y - inset
                val track = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                val topLeft = Offset(pivot.x - radius, pivot.y - radius)
                val diameter = Size(radius * 2f, radius * 2f)
                drawArc(Border, 180f, 180f, false, topLeft, diameter, style = track)
                for (tick in 0..16) {
                    rotate(180f * tick / 16f, pivot) {
                        val inner = if (tick % 2 == 0) 0.75f else 0.84f
                        drawLine(SubText, pivot - Offset(radius * 0.90f, 0f),
                            pivot - Offset(radius * inner, 0f), 1.dp.toPx())
                    }
                }
                if (value != null) {
                    val sweep = 180f * (value / max).coerceIn(0f, 1f)
                    drawArc(accent, 180f, sweep, false, topLeft, diameter, style = track)
                    rotate(sweep, pivot) {
                        drawLine(accent, pivot, pivot - Offset(radius * 0.88f, 0f),
                            3.dp.toPx(), StrokeCap.Round)
                    }
                    drawCircle(accent, inset, pivot)
                }
            }
            Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("0", style = MaterialTheme.typography.labelSmall, color = SubText)
                Text(max.toString(), style = MaterialTheme.typography.labelSmall, color = SubText)
            }
            InstrumentValue(value)
            Text(unit, style = MaterialTheme.typography.labelSmall, color = accent)
        }
    }
}

@Composable
private fun InstrumentValue(value: Float?) {
    val reading = value?.let { "%.0f".format(it) }
    Text(reading ?: "—", style = AppType.instrumentReading, maxLines = 1,
        color = if (reading == null) SubText else OnSurface,
        modifier = if (reading == null) Modifier.clearAndSetSemantics { contentDescription = "Awaiting data" }
            else Modifier)
}

@Composable
private fun InstrumentCard(
    label: String, value: Float?, unit: String, min: Float, max: Float,
    accent: Color, detail: String, modifier: Modifier = Modifier,
) {
    InstrumentPanel(modifier.semantics(mergeDescendants = true) {}) {
        Text(label, style = AppType.instrumentLabel, color = SubText)
        InstrumentValue(value)
        Text(unit, style = MaterialTheme.typography.labelSmall, color = accent)
        // Scale is visual context, not a vehicle-specific safe range or redline.
        Canvas(Modifier.fillMaxWidth().height(5.dp)) {
            drawLine(Border, Offset(0f, size.height / 2), Offset(size.width, size.height / 2),
                size.height, StrokeCap.Round)
            if (value != null) {
                val fraction = ((value - min) / (max - min)).coerceIn(0f, 1f)
                if (fraction > 0f) drawLine(accent, Offset(0f, size.height / 2),
                    Offset(size.width * fraction, size.height / 2), size.height, StrokeCap.Round)
            }
        }
        Text(detail, style = MaterialTheme.typography.labelSmall, color = SubText)
    }
}

@Composable
private fun CompactReading(label: String, value: String) {
    // Choose the layout from available space, independent of the current number of digits.
    BoxWithConstraints(Modifier.fillMaxWidth().background(Background, MaterialTheme.shapes.small).padding(AppSpace.xs)) {
        if (maxWidth < 180.dp * LocalDensity.current.fontScale) {
            Column {
                Text(label, style = AppType.instrumentLabel, color = SubText)
                Text(value, style = AppType.numeric, color = Primary, maxLines = 1)
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = AppType.instrumentLabel, color = SubText)
                Text(value, style = AppType.numeric, color = Primary, maxLines = 1)
            }
        }
    }
}

// ── Throttle bar ───────────────────────────────────────────────────────────────

@Composable
private fun ThrottleBar(throttle: Float?, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 0.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Throttle", style = MaterialTheme.typography.labelSmall, color = DimText)
            Text(throttle?.let { "%.0f%%".format(it) } ?: "—", style = MaterialTheme.typography.labelSmall, color = SubText)
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .background(Border, RoundedCornerShape(2.dp)),
        ) {
            if (throttle != null) Box(
                modifier = Modifier
                    .fillMaxWidth((throttle / 100f).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(Caution, RoundedCornerShape(2.dp)),
            )
        }
    }
}

// ── Speed sparkline ────────────────────────────────────────────────────────────

@Composable
private fun SpeedSparkline(entries: List<Entry>, modifier: Modifier = Modifier) {
    val speedColor = SpeedSignal
    Canvas(modifier = modifier) {
        val w      = size.width
        val h      = size.height
        val maxY   = entries.maxOf { it.y }.coerceAtLeast(10f)
        val xStart = entries.first().x
        val xRange = (entries.last().x - xStart).coerceAtLeast(0.001f)

        fun xPx(e: Entry) = (e.x - xStart) / xRange * w
        fun yPx(e: Entry) = h - (e.y / maxY) * h * 0.85f - h * 0.075f

        for (i in 1 until entries.size) {
            drawLine(
                color       = speedColor.copy(alpha = 0.55f),
                start       = Offset(xPx(entries[i - 1]), yPx(entries[i - 1])),
                end         = Offset(xPx(entries[i]),     yPx(entries[i])),
                strokeWidth = 1.5.dp.toPx(),
                cap         = StrokeCap.Round,
            )
        }
        // Current-value dot
        drawCircle(
            color  = speedColor,
            radius = 3.dp.toPx(),
            center = Offset(w, yPx(entries.last())),
        )
    }
}

private fun coolantColor(temp: Float?): Color = when {
    temp == null -> SubText
    temp < 60f   -> EngineSignal  // cold: blue
    temp < 95f   -> Success  // normal: green
    temp < 110f  -> Caution  // warm: yellow
    else         -> Danger  // hot: red
}

private fun batteryColor(v: Float?): Color = when {
    v == null  -> SubText
    v < 11.5f  -> Danger   // low battery: red
    v < 12.0f  -> Caution   // below-normal: yellow
    v > 15.0f  -> Danger   // overcharge: red
    v > 14.8f  -> Caution   // high: yellow
    else       -> Success   // normal: green
}

// ── Driving state chip ─────────────────────────────────────────────────────────

@Composable
private fun DrivingStateChip(
    summary: DiagnosticSummary?,
    modifier: Modifier = Modifier,
    alignment: Alignment.Horizontal = Alignment.Start,
) {
    val state = summary?.operatingState ?: OperatingState.UNKNOWN
    Column(modifier, horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(AppSpace.xxs)) {
        val phase = summary?.vehicleState?.warmUpPhase ?: WarmUpPhase.UNKNOWN
        val phaseColor = when (phase) {
            WarmUpPhase.COLD_START -> EngineSignal
            WarmUpPhase.WARMED_UP -> Success
            WarmUpPhase.NOT_STARTED, WarmUpPhase.UNKNOWN -> SubText
        }
        StateChip(phase.label, phaseColor)
        StateChip(state.label, state.displayColor, Modifier.semantics { contentDescription = "Driving state: ${state.label}" })
    }
}

@Composable
private fun StateChip(label: String, textColor: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(textColor.copy(alpha = 0.15f), RoundedCornerShape(16.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = textColor, maxLines = 1)
    }
}

// ── G-Force indicator ──────────────────────────────────────────────────────────

private const val TRAIL_LENGTH = 30

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GForceIndicator(
    lateralG: Float,
    longitudinalG: Float,
    onResetPeaks: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val totalG = sqrt(lateralG * lateralG + longitudinalG * longitudinalG)
    val ballColor = when {
        totalG < 0.3f -> Success
        totalG < 0.7f -> Caution
        else          -> Danger
    }

    val trail = remember { ArrayDeque<Pair<Float, Float>>(TRAIL_LENGTH + 1) }
    LaunchedEffect(lateralG, longitudinalG) {
        if (trail.size >= TRAIL_LENGTH) trail.removeFirst()
        trail.addLast(lateralG to longitudinalG)
    }


    Box(
        modifier = modifier.semantics {
            contentDescription = "G-force: lateral %.2f g, longitudinal %.2f g".format(lateralG, longitudinalG)
        }.combinedClickable(onClick = {}, onLongClickLabel = "Reset G-force peaks", onLongClick = onResetPeaks),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val s  = minOf(size.width, size.height)
            val cx = size.width  / 2f
            val cy = size.height / 2f
            val r  = s * 0.42f

            // 0.5 g ring
            drawCircle(
                color  = Border.copy(alpha = 0.45f),
                radius = r * 0.5f,
                center = Offset(cx, cy),
                style  = Stroke(width = 1.dp.toPx()),
            )
            // 1 g ring
            drawCircle(
                color  = Border,
                radius = r,
                center = Offset(cx, cy),
                style  = Stroke(width = 1.5.dp.toPx()),
            )
            // crosshairs
            val hairColor = Border.copy(alpha = 0.4f)
            drawLine(hairColor, Offset(cx - r, cy), Offset(cx + r, cy), 1.dp.toPx())
            drawLine(hairColor, Offset(cx, cy - r), Offset(cx, cy + r), 1.dp.toPx())

            // centre point
            drawCircle(Border.copy(alpha = 0.6f), r * 0.055f, Offset(cx, cy))
            drawCircle(OnSurface, r * 0.028f, Offset(cx, cy))

            // ghost trail — oldest first, fading toward newest
            trail.forEachIndexed { i, (tLat, tLon) ->
                val t = (i + 1f) / trail.size
                val tmag = sqrt(tLat * tLat + tLon * tLon).coerceAtLeast(0.001f)
                val tclamp = tmag.coerceAtMost(1f)
                val tx = cx + (tLat / tmag) * tclamp * r
                val ty = cy - (tLon / tmag) * tclamp * r
                drawCircle(
                    color  = ballColor.copy(alpha = t * 0.35f),
                    radius = r * 0.10f * t,
                    center = Offset(tx, ty),
                )
            }

            // ball — clamped to 1 g radius
            val mag = sqrt(lateralG * lateralG + longitudinalG * longitudinalG).coerceAtLeast(0.001f)
            val clamp = mag.coerceAtMost(1f)
            val bx = cx + (lateralG / mag) * clamp * r
            val by = cy - (longitudinalG / mag) * clamp * r  // +y = forward (up on screen)

            drawLine(Primary, Offset(cx, cy), Offset(bx, by), 1.5.dp.toPx())
            drawCircle(ballColor.copy(alpha = 0.25f), r * 0.16f, Offset(bx, by))
            drawCircle(ballColor, r * 0.10f, Offset(bx, by))
        }

    }
}
