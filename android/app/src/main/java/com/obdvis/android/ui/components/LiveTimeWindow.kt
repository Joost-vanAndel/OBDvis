package com.obdvis.android.ui.components

import kotlin.math.abs

internal data class ChartBounds(val minimum: Float, val maximum: Float, val left: Float, val width: Float)

/** Horizontal bounds in elapsed seconds, independent of chart pixels and incoming samples. */
internal class LiveTimeWindow {
    private var pinnedLeft: Float? = null
    private var width = DEFAULT_WIDTH
    val following get() = pinnedLeft == null

    fun reset() {
        pinnedLeft = null
        width = DEFAULT_WIDTH
    }

    fun release(left: Float, right: Float, end: Float, initialLeft: Float, initialRight: Float) {
        val span = right - left
        if (span <= 0f) return
        val tolerance = maxOf(0.01f, span / 1000)
        val panned = abs(span - (initialRight - initialLeft)) <= tolerance && left > initialLeft + tolerance
        width = span
        pinnedLeft = if (panned && right >= end - tolerance) null else left
    }

    fun bounds(first: Float, latest: Float): ChartBounds {
        val left = pinnedLeft ?: (latest - width).coerceAtLeast(0f)
        val minimum = minOf(first, left)
        val maximum = maxOf(latest, left + width)
        return ChartBounds(minimum, maximum, left, width)
    }

    private companion object {
        const val DEFAULT_WIDTH = 90f
    }
}
