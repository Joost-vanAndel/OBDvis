package com.obdvis.android.ui.components

import android.content.Context
import android.graphics.Canvas
import com.obdvis.android.ui.CHART_HISTORY_SECONDS
import android.graphics.Matrix
import com.github.mikephil.charting.components.LimitLine
import com.obdvis.android.ui.theme.EngineSignal
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import com.github.mikephil.charting.highlight.Highlight
import com.github.mikephil.charting.listener.OnChartValueSelectedListener
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter
import com.github.mikephil.charting.interfaces.datasets.ILineDataSet
import com.obdvis.android.data.history.DriveSampleLog
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.ui.theme.Background
import com.obdvis.android.ui.theme.Border
import com.obdvis.android.ui.theme.SubText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class SensorEntry(
    seconds: Float,
    value: Float,
    val startsSegment: Boolean,
    pid: PidDefinition? = null,
) : Entry(seconds, value, pid)

/** Keep the common uninterrupted case allocation-free. Split before normalization. */
internal inline fun List<Entry>.forEachSegment(draw: (List<Entry>) -> Unit) {
    var start = 0
    for (i in 1 until size) {
        if ((this[i] as? SensorEntry)?.startsSegment == true) {
            draw(subList(start, i))
            start = i
        }
    }
    if (isNotEmpty()) draw(if (start == 0) this else subList(start, size))
}

/** A completed disk read. Only rolling views need a live tail after the cutoff. */
internal class LoadedChartWindow(
    val points: Map<String, List<Entry>>,
    val tailFrom: Float? = null,
) {
    fun withLiveTail(recent: Map<String, List<Entry>>, ids: Set<String>): Map<String, List<Entry>> {
        val cutoff = tailFrom ?: return points
        return ids.associateWith { id ->
            points[id].orEmpty() + recent[id].orEmpty().filter { it.x >= cutoff }
        }
    }
}

@Composable
fun LiveLineChart(
    chartData: Map<String, List<Entry>>,
    enabledPids: Set<PidDefinition>,
    normalize: Boolean = false,
    modifier: Modifier = Modifier,
    recording: DriveSampleLog? = null,
    markers: List<Float> = emptyList(),
    defaultWidth: Float = com.obdvis.android.AppSettings.DEFAULT_LIVE_SECONDS.toFloat(),
) {
    val window = remember(recording, defaultWidth) { LiveTimeWindow(defaultWidth = defaultWidth) }
    var revision by remember(recording) { mutableIntStateOf(0) }
    var columns by remember { mutableIntStateOf(1) }
    val latest = maxOf(markers.lastOrNull() ?: 0f, chartData.values.maxOfOrNull { it.lastOrNull()?.x ?: 0f } ?: 0f)
    val currentData by rememberUpdatedState(chartData)
    val bounds = window.bounds(0f, latest)
    // Keep a disk-backed overview up to a two-minute boundary and draw the live tail
    // from the three-minute display cache. New samples do not trigger a full-drive scan.
    val rollingHistory = window.entireDrive || (window.following && bounds.width > CHART_HISTORY_SECONDS)
    val overviewCutoff = if (rollingHistory) (latest / 120f).toLong() * 120f else 0f
    val fromDisk = recording != null && when {
        rollingHistory -> overviewCutoff > 0f
        else -> !window.following
    }
    // Restart the read on release without discarding the last completed window.
    val ids = remember(enabledPids) { enabledPids.mapTo(mutableSetOf()) { it.id } }
    var loaded by remember(recording, ids, fromDisk) { mutableStateOf<LoadedChartWindow?>(null) }
    LaunchedEffect(recording, defaultWidth, fromDisk, enabledPids, revision, columns, overviewCutoff) {
        if (recording == null || !fromDisk) return@LaunchedEffect
        suspend fun load(left: Float, right: Float) = withContext(Dispatchers.IO) {
            recording.window(left, right, ids, columns).mapValues { (_, points) ->
                points.map { SensorEntry(it.seconds, it.value, it.startsSegment) }
            }
        }
        if (rollingHistory) {
            val history = load(bounds.left, overviewCutoff).mapValues { (_, points) ->
                points.dropLastWhile { it.x >= overviewCutoff }
            }
            loaded = LoadedChartWindow(history, overviewCutoff)
            return@LaunchedEffect
        }
        var loadedThrough = -1f
        snapshotFlow { currentData }.collect { recent ->
            val end = recent.values.maxOfOrNull { it.lastOrNull()?.x ?: 0f } ?: 0f
            val visible = window.bounds(0f, end)
            val right = visible.left + visible.width
            // A pinned interval that is entirely in the past only needs one disk read.
            if (loadedThrough <= right) {
                loaded = LoadedChartWindow(load(visible.left, right))
                loadedThrough = end
            }
        }
    }

    val displayed = remember(loaded, chartData, ids) {
        loaded?.withLiveTail(chartData, ids) ?: chartData
    }

    SensorChart(
        displayed, enabledPids, normalize, bounds, modifier,
        onResize = { columns = it },
        onGestureEnd = { left, right, end, initialLeft, initialRight ->
            window.release(left, right, end, initialLeft, initialRight)
            revision++
        },
        markers = markers,
        showReset = !window.following || bounds.width != defaultWidth,
        onReset = {
            window.reset()
            revision++
        },
    )
}

@Composable
internal fun SensorChart(
    displayed: Map<String, List<Entry>>,
    enabledPids: Set<PidDefinition>,
    normalize: Boolean,
    bounds: ChartBounds,
    modifier: Modifier,
    onResize: (Int) -> Unit,
    onGestureEnd: (Float, Float, Float, Float, Float) -> Unit,
    showReset: Boolean,
    onReset: () -> Unit,
    saved: Boolean = false,
    markers: List<Float> = emptyList(),
) {
    var inspected by remember(if (saved) displayed else null, if (saved) bounds else null, normalize, enabledPids) { mutableStateOf<String?>(null) }
    Box(modifier) {
        AndroidView(
            factory = { context ->
                LiveChartView(context, saved).apply {
                    isDragDecelerationEnabled = false
                    setBackgroundColor(Background.toArgb())
                    setDrawGridBackground(false)
                    setNoDataText("Waiting for selected sensor data…")
                    setNoDataTextColor(SubText.toArgb())
                    setExtraOffsets(8f, 12f, 12f, 8f)
                    description.isEnabled = false
                    legend.isEnabled = false
                    setTouchEnabled(true)
                    isDragEnabled = true
                    setScaleEnabled(false)
                    setScaleXEnabled(true)
                    setScaleYEnabled(false)
                    setPinchZoom(false)
                    isDoubleTapToZoomEnabled = false

                    xAxis.apply {
                        position = XAxis.XAxisPosition.BOTTOM
                        textSize = 12f
                        textColor = SubText.toArgb()
                        gridColor = Border.toArgb()
                        axisLineColor = Border.toArgb()
                        granularity = 1f
                        setDrawAxisLine(true)
                        setDrawGridLines(true)
                        valueFormatter = object : ValueFormatter() {
                            override fun getFormattedValue(value: Float): String {
                                val totalSec = value.toInt()
                                return "%d:%02d".format(totalSec / 60, totalSec % 60)
                            }
                        }
                    }

                    axisLeft.apply {
                        textSize = 12f
                        textColor = SubText.toArgb()
                        gridColor = Border.toArgb()
                        axisLineColor = Border.toArgb()
                        setDrawAxisLine(true)
                        setDrawGridLines(true)
                    }

                    axisRight.isEnabled = false
                }
            },
            update = { chart ->
                chart.onGestureEnd = onGestureEnd
                if (saved) {
                    chart.setOnChartValueSelectedListener(object : OnChartValueSelectedListener {
                        override fun onNothingSelected() { inspected = null }

                        override fun onValueSelected(e: Entry, h: Highlight) {
                            val raw = e.data as? Entry ?: e
                            val pid = raw.data as? PidDefinition ?: return
                            val minutes = raw.x.toInt() / 60
                            inspected = "%d:%06.3f  ·  %s  %s %s".format(
                                minutes, raw.x % 60f, pid.name, raw.y, pid.unit,
                            )
                        }
                    })
                }
                chart.setEvents(markers)
                chart.bind(displayed, enabledPids, normalize, bounds)
            },
            modifier = Modifier.fillMaxSize().onSizeChanged { if (it.width > 0) onResize(it.width) },
        )
        inspected?.let {
            Text(it, Modifier.padding(end = 48.dp).background(Background.copy(alpha = 0.9f)).padding(6.dp))
        }
        if (showReset) {
            IconButton(
                onClick = onReset,
                modifier = Modifier.align(Alignment.TopEnd),
                colors = IconButtonDefaults.iconButtonColors(containerColor = Background.copy(alpha = 0.85f)),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = if (saved) "Show entire drive" else "Reset chart to default window")
            }
        }
    }
}

private class LiveChartView(context: Context, private val saved: Boolean) : LineChart(context) {
    var onGestureEnd: (Float, Float, Float, Float, Float) -> Unit = { _, _, _, _, _ -> }
    private var touching = false
    private var pendingRender = false
    private var gestureLeft = 0f
    private var gestureRight = 0f
    private var samples = emptyMap<String, List<Entry>>()
    private var selected = emptySet<PidDefinition>()
    private var normalized = false
    private var bounds = ChartBounds(0f, 90f, 0f, 90f)

    private var events = emptyList<Float>()

    fun setEvents(markers: List<Float>) {
        if (events == markers) return
        events = markers
        xAxis.removeAllLimitLines()
        markers.forEachIndexed { index, seconds ->
            xAxis.addLimitLine(LimitLine(seconds, "#${index + 1}").apply {
                lineColor = EngineSignal.toArgb()
                textColor = lineColor
                lineWidth = 1.5f
            })
        }
        invalidate()
    }

    fun bind(values: Map<String, List<Entry>>, pids: Set<PidDefinition>, normalize: Boolean, viewport: ChartBounds) {
        if (samples === values && selected == pids && normalized == normalize && bounds == viewport) return
        val dataChanged = samples !== values || selected != pids || normalized != normalize
        if (saved) highlightValues(null)
        samples = values
        selected = pids
        normalized = normalize
        bounds = viewport
        if (touching) {
            pendingRender = pendingRender || dataChanged
        } else if (dataChanged || data == null) {
            render()
        } else {
            applyViewport()
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (data == null) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            gestureLeft = lowestVisibleX
            gestureRight = highestVisibleX
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            val left = lowestVisibleX
            val right = highestVisibleX
            if (right > left && (left != gestureLeft || right != gestureRight)) {
                // MPAndroidChart already shows the final transform. Never redraw the
                // pre-gesture bounds while Compose processes the new time window.
                bounds = bounds.copy(left = left, width = right - left)
                onGestureEnd(left, right, xAxis.axisMaximum, gestureLeft, gestureRight)
            }
            if (pendingRender) {
                pendingRender = false
                render()
            }
        }
        return handled
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (data?.entryCount == 0) {
            val message = if (saved) "No readings in this interval" else "Waiting for selected sensor data…"
            canvas.drawText(message, width / 2f, height / 2f, mInfoPaint)
        }
    }

    private fun render() {
        if (selected.isEmpty()) {
            setNoDataText("Choose sensors to start plotting")
            clear()
            return
        }
        val sets = mutableListOf<ILineDataSet>()
        for (pid in PidRegistry.all) {
            if (pid !in selected) continue
            samples[pid.id].orEmpty().forEachSegment { segment ->
                val points = if (normalized) segment.map { raw ->
                    val percent = (raw.y - pid.min) / (pid.max - pid.min) * 100f
                    if (saved) Entry(raw.x, percent, raw) else Entry(raw.x, percent)
                } else segment
                sets += LineDataSet(points, pid.name).apply {
                    color = pid.color.toArgb()
                    setDrawCircles(points.size == 1)
                    setCircleColor(pid.color.toArgb())
                    setDrawValues(false)
                    lineWidth = 2f
                    highLightColor = pid.color.copy(alpha = 0.5f).toArgb()
                }
            }
        }
        // MPAndroidChart ignores touch events when data is null. Keep an empty LineData
        // in gaps, with finite Y bounds because there are no values to auto-scale.
        val gap = sets.isEmpty()
        axisLeft.isEnabled = !gap
        if (gap || normalized) {
            axisLeft.axisMinimum = 0f
            axisLeft.axisMaximum = if (normalized) 100f else 1f
        } else {
            axisLeft.resetAxisMinimum()
            axisLeft.resetAxisMaximum()
        }
        if (gap) {
            axisRight.axisMinimum = 0f
            axisRight.axisMaximum = 1f
        } else {
            axisRight.resetAxisMinimum()
            axisRight.resetAxisMaximum()
        }
        xAxis.axisMinimum = bounds.minimum
        xAxis.axisMaximum = bounds.maximum
        data = LineData(sets)
        applyViewport()
    }

    private fun applyViewport() {
        if (data == null) return
        if (xAxis.axisMaximum != bounds.maximum || xAxis.axisMinimum != bounds.minimum) {
            xAxis.axisMinimum = bounds.minimum
            xAxis.axisMaximum = bounds.maximum
            notifyDataSetChanged()
        }
        if (viewPortHandler.contentWidth() > 0f) {
            val scale = (bounds.maximum - bounds.minimum) / bounds.width
            val offset = (bounds.left - bounds.minimum) / bounds.width * viewPortHandler.contentWidth()
            val matrix = Matrix().apply {
                setScale(scale, 1f)
                postTranslate(-offset, 0f)
            }
            viewPortHandler.refresh(matrix, this, false)
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && selected.isNotEmpty()) render()
    }
}
