package com.obdvis.android.ui.components

import org.junit.Assert.*
import org.junit.Test

class LiveTimeWindowTest {
    @Test fun savedDriveStartsAndResetsToEntireRecording() {
        val window = LiveTimeWindow(startFull = true)
        val whole = ChartBounds(0f, 600f, 0f, 600f)
        assertEquals(whole, window.bounds(0f, 600f))
        window.release(12f, 20f, 600f, 0f, 600f)
        assertEquals(ChartBounds(0f, 600f, 12f, 8f), window.bounds(0f, 600f))
        window.reset()
        assertEquals(whole, window.bounds(0f, 600f))
        assertEquals(ChartBounds(0f, 1f, 0f, 1f), window.bounds(0f, 0f))
    }

    @Test fun followsLatestNinetySecondsAndHandlesShortDrives() {
        val window = LiveTimeWindow()
        assertEquals(ChartBounds(0f, 90f, 0f, 90f), window.bounds(5f, 20f))
        assertEquals(ChartBounds(5f, 100f, 10f, 90f), window.bounds(5f, 100f))
    }

    @Test fun holdsHistoricalZoomThroughEvictionThenResumesAtTheLiveEdge() {
        val window = LiveTimeWindow()
        window.release(30f, 45f, 120f, 30f, 120f)
        assertFalse(window.following)
        assertEquals(ChartBounds(30f, 500f, 30f, 15f), window.bounds(320f, 500f))
        window.release(484f, 499f, 500f, 30f, 45f)
        assertFalse(window.following)
        window.release(485f, 500f, 500f, 484f, 499f)
        assertTrue(window.following)
        assertEquals(486f, window.bounds(320f, 501f).left, 0f)
    }

    @Test fun fullDriveStartsAtZeroAndCanReturnToFollowing() {
        val window = LiveTimeWindow()
        window.release(0f, 86400f, 86400f, 86310f, 86400f)
        assertEquals(ChartBounds(0f, 86401f, 0f, 86401f), window.bounds(0f, 86401f))
        window.reset()
        assertEquals(86311f, window.bounds(0f, 86401f).left, 0f)
    }

    @Test fun zoomAtCurrentTimeHoldsUntilAPanReturnsToTheEdge() {
        val window = LiveTimeWindow()
        window.release(100f, 120f, 120f, 30f, 120f)
        assertEquals(100f, window.bounds(0f, 140f).left, 0f)
        window.reset()
        assertEquals(50f, window.bounds(0f, 140f).left, 0f)
    }
}
