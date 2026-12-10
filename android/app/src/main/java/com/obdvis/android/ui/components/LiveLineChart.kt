package com.obdvis.android.ui.components

import android.content.Context
import android.graphics.Matrix
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter
import com.github.mikephil.charting.interfaces.datasets.ILineDataSet
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.ui.theme.Background
import com.obdvis.android.ui.theme.Border
import com.obdvis.android.ui.theme.SubText

@Composable
fun LiveLineChart(
    chartData: Map<String, List<Entry>>,
    enabledPids: Set<PidDefinition>,
    normalize: Boolean = false,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        factory = { context ->
            LiveChartView(context).apply {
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
        update = { chart -> chart.bind(chartData, enabledPids, normalize) },
        modifier = modifier,
    )
}

private class LiveChartView(context: Context) : LineChart(context) {
    private val window = LiveTimeWindow()
    private var touching = false
    private var gestureLeft = 0f
    private var gestureRight = 0f
    private var retained = emptyMap<String, List<Entry>>()
    private var samples = emptyMap<String, List<Entry>>()
    private var selected = emptySet<PidDefinition>()
    private var normalized = false

    fun bind(values: Map<String, List<Entry>>, pids: Set<PidDefinition>, normalize: Boolean) {
        if (samples === values && selected == pids && normalized == normalize && data != null) return
        samples = values
        selected = pids
        normalized = normalize
        if (!touching) render()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (data == null) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touching = true
            gestureLeft = lowestVisibleX
            gestureRight = highestVisibleX
            if (retained.isEmpty()) retained = samples
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            window.release(lowestVisibleX, highestVisibleX, xAxis.axisMaximum, gestureLeft, gestureRight)
            if (window.following) {
                retained = emptyMap()
            } else if (selected.all { pid ->
                val first = samples[pid.id]?.firstOrNull()?.x
                first == null || first <= lowestVisibleX
            }) {
                retained = samples
            }
            render()
        }
        return handled
    }

    private fun render() {
        if (normalized) {
            axisLeft.axisMinimum = 0f
            axisLeft.axisMaximum = 100f
        } else {
            axisLeft.resetAxisMinimum()
            axisLeft.resetAxisMaximum()
        }
        val sets = mutableListOf<ILineDataSet>()
        for (pid in PidRegistry.all) {
            if (pid !in selected) continue
            val current = samples[pid.id].orEmpty()
            val pinned = retained[pid.id].orEmpty()
            // Keep the inspected samples after they age out. Separate disjoint segments
            // so the renderer never draws a line through an unobserved interval.
            val segments = when {
                current.isEmpty() -> listOf(pinned)
                pinned.isEmpty() || pinned.first().x >= current.first().x -> listOf(current)
                pinned.last().x < current.first().x -> listOf(pinned, current)
                else -> listOf(pinned.takeWhile { it.x < current.first().x } + current)
            }
            for (segment in segments) {
                if (segment.isEmpty()) continue
                val points = if (normalized) segment.map { Entry(it.x, (it.y - pid.min) / (pid.max - pid.min) * 100f) } else segment
                sets += LineDataSet(points, pid.name).apply {
                    color = pid.color.toArgb()
                    setDrawCircles(false)
                    setDrawValues(false)
                    lineWidth = 2f
                    highLightColor = pid.color.copy(alpha = 0.5f).toArgb()
                }
            }
        }
        if (sets.isEmpty()) {
            setNoDataText(if (selected.isEmpty()) "Choose sensors to start plotting" else "Waiting for selected sensor data…")
            clear()
            retained = emptyMap()
            window.reset()
            return
        }
        val lines = LineData(sets)
        val latest = samples.values.maxOfOrNull { it.lastOrNull()?.x ?: 0f } ?: lines.xMax
        val bounds = window.bounds(lines.xMin, latest)
        xAxis.axisMinimum = bounds.minimum
        xAxis.axisMaximum = bounds.maximum
        data = lines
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
        if (w > 0 && h > 0 && samples.isNotEmpty()) render()
    }
}
