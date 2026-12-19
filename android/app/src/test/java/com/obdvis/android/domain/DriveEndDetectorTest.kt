package com.obdvis.android.domain

import org.junit.Assert.*
import org.junit.Test

class DriveEndDetectorTest {
    private val detector = DriveEndDetector()

    private fun stopped(now: Long): Boolean {
        detector.observe("rpm", 0f, now)
        return detector.observe("speed", 0f, now)
    }

    @Test fun requiresRunningEngineAndFiveSecondsOfContinuousEvidence() {
        for (i in 0L..6L) assertFalse(stopped(i * 1000))
        detector.observe("rpm", 800f, 7000)
        for (i in 8L..12L) assertFalse(stopped(i * 1000))
        assertTrue(stopped(13000))
        assertFalse(detector.observe("speed", 5f, 13100))
    }

    @Test fun movementAndIntermediateRpmRestartTheTimer() {
        detector.observe("rpm", 800f, 0)
        for (i in 1L..5L) stopped(i * 1000)
        detector.observe("speed", 10f, 5500)
        for (i in 6L..10L) assertFalse(stopped(i * 1000))
        detector.observe("rpm", 50f, 10500)
        for (i in 11L..15L) assertFalse(stopped(i * 1000))
        assertTrue(stopped(16000))
        assertFalse(detector.observe("rpm", 850f, 16100))
    }

    @Test fun staleSpeedCannotCompleteTimerEvenIfReadingsResume() {
        detector.observe("rpm", 900f, 0)
        stopped(1)
        for (i in 1L..5L) assertFalse(detector.observe("rpm", 0f, i * 1000))
        assertFalse(stopped(5100))
        for (i in 6L..11L) stopped(i * 1000)
        assertTrue(detector.detected(11000))
        assertFalse(detector.detected(13100))
        detector.invalidate()
        assertFalse(stopped(13200))
    }
}
