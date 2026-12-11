package com.obdvis.android.domain.health

import org.junit.Assert.assertEquals
import org.junit.Test

class WarmUpTrackerTest {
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
}
