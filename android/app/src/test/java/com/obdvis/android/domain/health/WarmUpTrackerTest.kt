package com.obdvis.android.domain.health

import org.junit.Assert.assertEquals
import org.junit.Test

class WarmUpTrackerTest {
    @Test
    fun `waiting for start is separate from cold running and later stops`() {
        val tracker = WarmUpTracker()
        tracker.observeZeroRpm(1000)
        tracker.observe(20f, 2000)
        tracker.observeZeroRpm(3000)
        assertEquals(WarmUpDurations(0, 0, beforeStartMs = 3000), tracker.snapshot(4000))
        tracker.observeRunningEngine(5000)
        tracker.observeZeroRpm(6000)
        tracker.observe(80f, 7000)
        assertEquals(WarmUpDurations(2000, 1000, 2000, beforeStartMs = 4000), tracker.snapshot(8000))
    }

    @Test
    fun `stationary zero rpm only means awaiting start before driving`() {
        val state = VehicleState.fromLatestValues(mapOf("rpm" to 0f, "speed" to 0f, "coolant" to 20f))
        assertEquals(WarmUpPhase.NOT_STARTED, state.warmUpPhase)
        assertEquals(WarmUpPhase.UNKNOWN, state.copy(rpm = null).warmUpPhase)
        assertEquals(WarmUpPhase.COLD_START, state.copy(driveStarted = true).warmUpPhase)
        assertEquals(WarmUpPhase.COLD_START, state.copy(speedKph = 10f).warmUpPhase)
    }

    @Test
    fun `elapsed time excludes stale gaps and checkpoints do not double count`() {
        val tracker = WarmUpTracker()
        assertEquals(WarmUpDurations(0, 0), tracker.snapshot(1_000))
        tracker.observe(79f, 1_000)
        assertEquals(WarmUpDurations(4_000, 0), tracker.snapshot(5_000))
        tracker.observe(80f, 11_000)
        tracker.observe(79f, 41_000)
        assertEquals(WarmUpDurations(12_000, 15_000), tracker.snapshot(43_000))
    }

    @Test
    fun `time to warm starts at first running RPM and spans later stops and coolant gaps`() {
        val tracker = WarmUpTracker()
        tracker.observe(50f, 1_000)
        tracker.observe(79f, 20_000)
        tracker.observe(90f, 19_000) // late arrival
        tracker.observeRunningEngine(22_000) // recent cold reading covers engine start
        tracker.observeRunningEngine(48_000) // restart after a stop
        assertEquals(null, tracker.snapshot(60_000).timeToWarmMs)
        tracker.observe(80f, 70_000)
        tracker.observe(78f, 80_000)
        tracker.observe(85f, 90_000)
        assertEquals(48_000L, tracker.snapshot(95_000).timeToWarmMs)
    }

    @Test
    fun `warm first reading has no measured warm-up time`() {
        val tracker = WarmUpTracker()
        tracker.observe(65f, 1_000)
        tracker.observeRunningEngine(19_000) // the earlier cold reading is stale
        tracker.observe(80f, 20_000)
        assertEquals(0L, tracker.snapshot(21_000).timeToWarmMs)
    }

    @Test
    fun `fresh warm coolant at engine start is reported as already warm`() {
        val tracker = WarmUpTracker()
        tracker.observe(85f, 18_000)
        assertEquals(null, tracker.snapshot(19_000).timeToWarmMs)
        tracker.observeRunningEngine(20_000)
        assertEquals(0L, tracker.snapshot(21_000).timeToWarmMs)
    }

    @Test
    fun `old warm coolant from before start does not complete the timer`() {
        val tracker = WarmUpTracker()
        tracker.observe(85f, 1_000)
        tracker.observeRunningEngine(100_000)
        assertEquals(null, tracker.snapshot(101_000).timeToWarmMs)
        tracker.observe(75f, 102_000)
        tracker.observe(80f, 150_000)
        assertEquals(50_000L, tracker.snapshot(150_000).timeToWarmMs)
    }
}
