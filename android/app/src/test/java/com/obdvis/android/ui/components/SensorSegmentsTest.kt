package com.obdvis.android.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class SensorSegmentsTest {
    @Test fun preservesIsolatedReadingsAndNeverConnectsAcrossBreaks() {
        val readings = (0..5).map { SensorEntry(it.toFloat(), 1f, it in listOf(0, 2, 3, 5)) }
        val segments = mutableListOf<List<Float>>()
        readings.forEachSegment { points -> segments.add(points.map { it.x }) }
        assertEquals(listOf(listOf(0f, 1f), listOf(2f), listOf(3f, 4f), listOf(5f)), segments)
    }
}
