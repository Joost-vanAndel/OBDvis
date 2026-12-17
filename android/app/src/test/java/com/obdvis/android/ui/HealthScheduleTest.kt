package com.obdvis.android.ui

import com.obdvis.android.AppSettings
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HealthScheduleTest {
    @Test fun backgroundUsesConfiguredIntervalRegardlessOfTabOrPause() {
        for (tab in ActiveTab.entries) {
            assertEquals(HealthSchedule(true, 1_000L),
                healthSchedule(false, tab, false, AppSettings.DEFAULT_BG_INTERVAL_MS))
            assertEquals(HealthSchedule(true, 120_000L), healthSchedule(false, tab, true, 120_000L))
        }
    }

    @Test fun foregroundRestoresTabPolicy() {
        for (tab in ActiveTab.entries) {
            assertEquals(HealthSchedule(false, 1_000L), healthSchedule(true, tab, true, 120_000L))
            if (tab != ActiveTab.HEALTH) {
                assertEquals(1_000L, healthSchedule(true, tab, false, 120_000L).intervalMs)
            }
        }
        assertEquals(30_000L, healthSchedule(true, ActiveTab.HEALTH, false, 1_000L).intervalMs)
    }

    @Test fun disabledDtcReadsNeverRunAutomatically() {
        assertFalse(autoDtcReadDue(false, null, 0L))
        assertFalse(autoDtcReadDue(false, 1L, 600_000L))
    }

    @Test fun automaticDtcReadsRespectTheLastReadIncludingManualReads() {
        assertTrue(autoDtcReadDue(true, null, 0L))
        assertFalse(autoDtcReadDue(true, 10_000L, 309_999L))
        assertTrue(autoDtcReadDue(true, 10_000L, 310_000L))
    }

    @Test fun returningDuringLongWaitWakesCheckImmediately() = runBlocking {
        val schedule = MutableStateFlow(HealthSchedule(true, 120_000L))
        val wait = launch(start = CoroutineStart.UNDISPATCHED) { schedule.value.awaitNextCheck(schedule) }
        assertTrue(wait.isActive)
        schedule.value = HealthSchedule(false, 1_000L)
        withTimeout(1_000L) { wait.join() }
    }

    @Test fun unchangedScheduleStillRunsNextCheck() = runBlocking {
        val schedule = MutableStateFlow(HealthSchedule(true, 10L))
        withTimeout(1_000L) { schedule.value.awaitNextCheck(schedule) }
    }
}
