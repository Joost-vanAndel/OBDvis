package com.obdvis.android.ui.components

import kotlin.math.abs

internal data class ChartBounds(val minimum: Float, val maximum: Float, val left: Float, val width: Float)

/** Horizontal bounds in elapsed seconds, independent of chart pixels and incoming samples. */
internal class LiveTimeWindow(
    private val startFull: Boolean = false,
    private val defaultWidth: Float = com.obdvis.android.AppSettings.DEFAULT_LIVE_SECONDS.toFloat(),
) {
    private var pinnedLeft: Float? = null
    private var width = defaultWidth
    var entireDrive = startFull
        private set
    val following get() = pinnedLeft == null && !entireDrive

    fun reset() {
        entireDrive = startFull
        pinnedLeft = null
        width = defaultWidth
    }

    fun focus(seconds: Float, duration: Float, span: Float = 20f) {
        entireDrive = false
        width = minOf(duration, span)
        pinnedLeft = (seconds - width / 2).coerceIn(0f, duration - width)
    }

    fun release(left: Float, right: Float, end: Float, initialLeft: Float, initialRight: Float) {
        val span = right - left
        if (span <= 0f) return
        val tolerance = maxOf(0.01f, span / 1000)
        val panned = abs(span - (initialRight - initialLeft)) <= tolerance && left > initialLeft + tolerance
        entireDrive = span > initialRight - initialLeft + tolerance && left <= tolerance && right >= end - tolerance
        width = span
        pinnedLeft = if (panned && right >= end - tolerance) null else left
    }

    fun bounds(first: Float, latest: Float): ChartBounds {
        if (entireDrive) {
            val duration = latest.coerceAtLeast(1f)
            return ChartBounds(0f, duration, 0f, duration)
        }
        val left = pinnedLeft ?: (latest - width).coerceAtLeast(0f)
        val minimum = minOf(first, left)
        val maximum = maxOf(latest, left + width)
        return ChartBounds(minimum, maximum, left, width)
    }
}
