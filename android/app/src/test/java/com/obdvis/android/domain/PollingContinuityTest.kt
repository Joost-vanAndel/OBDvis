package com.obdvis.android.domain

import org.junit.Assert.*
import org.junit.Test

class PollingContinuityTest {
    @Test fun onlyFirstReadingAfterInterruptionStartsANewSegment() {
        val tracker = PollingContinuity()
        val rpm = PidRegistry.byId.getValue("rpm")
        val speed = PidRegistry.byId.getValue("speed")
        tracker.update(listOf(rpm, speed))
        assertFalse(tracker.onReading("rpm"))
        assertFalse(tracker.onReading("speed"))
        tracker.update(listOf(speed))
        tracker.update(listOf(speed, rpm))
        tracker.update(listOf(rpm, speed))
        assertFalse(tracker.onReading("speed"))
        assertTrue(tracker.onReading("rpm"))
        assertFalse(tracker.onReading("rpm"))
        tracker.update(emptyList())
        tracker.update(listOf(speed))
        assertTrue(tracker.onReading("speed"))
    }
}
