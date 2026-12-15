package com.obdvis.android.ui.components

import com.github.mikephil.charting.data.Entry
import com.obdvis.android.data.history.DriveRecording
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.SavedDrive
import org.junit.Assert.*
import org.junit.Test

class LiveTimeWindowTest {
    @Test fun completedWindowKeepsItsOwnTailUntilTheNextReadCompletes() {
        val history = mapOf("rpm" to listOf(Entry(1f, 800f)))
        val recent = mapOf("rpm" to listOf(Entry(1f, 800f), Entry(2f, 900f)))
        val selected = setOf("rpm")
        val rolling = LoadedChartWindow(history, tailFrom = 2f)
        assertEquals(listOf(1f, 2f), rolling.withLiveTail(recent, selected).getValue("rpm").map { it.x })
        assertSame(history, LoadedChartWindow(history).withLiveTail(recent, selected))
        assertTrue(LoadedChartWindow(emptyMap()).withLiveTail(recent, selected).isEmpty())
    }

    @Test fun panAndZoomOutFromEmptyIntervalWithoutReset() {
        val recording = DriveRecording(SavedDrive(PostDriveData(0, 10000, emptyList(), 0),
            "elapsed_s,pid,value\n0,rpm,800\n5,rpm,900\n10,rpm,1000"))
        val window = LiveTimeWindow(startFull = true)
        fun gesture(left: Float, right: Float): List<Float> {
            val initial = window.bounds(0f, recording.duration)
            window.release(left, right, recording.duration, initial.left, initial.left + initial.width)
            val bounds = window.bounds(0f, recording.duration)
            return recording.window(bounds.left, bounds.left + bounds.width, setOf("rpm"), 100)
                .get("rpm").orEmpty().map { it.seconds }
        }
        assertTrue(gesture(4.5f, 4.75f).isEmpty())
        assertEquals(listOf(5f), gesture(4.875f, 5.125f))
        assertTrue(gesture(5.25f, 5.5f).isEmpty())
        assertEquals(listOf(5f), gesture(4f, 7f))
        assertEquals(listOf(0f, 5f, 10f), gesture(0f, 10f))
    }

    @Test fun customResetAndMarkerFocusStayInsideDrive() {
        val window = LiveTimeWindow(defaultWidth = 300f)
        window.focus(1f, 400f)
        assertEquals(ChartBounds(0f, 400f, 0f, 20f), window.bounds(0f, 400f))
        window.focus(399f, 400f)
        assertEquals(ChartBounds(0f, 400f, 380f, 20f), window.bounds(0f, 400f))
        window.reset()
        assertEquals(ChartBounds(0f, 400f, 100f, 300f), window.bounds(0f, 400f))
    }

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
