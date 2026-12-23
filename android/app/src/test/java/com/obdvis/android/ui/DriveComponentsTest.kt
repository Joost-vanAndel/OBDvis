package com.obdvis.android.ui

import com.obdvis.android.data.history.DriveHistoryStore
import com.obdvis.android.domain.DemoSession
import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcScreenState
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.HealthState
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.store.SampleStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DriveComponentsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun demoDisconnectDuringRecoveryDoesNotFinishReplacementSession() = runBlocking {
        val recovering = CompletableDeferred<Unit>()
        val recovered = CompletableDeferred<Unit>()
        val sample = CompletableDeferred<SensorSample>()
        var finishes = 0
        val controller = SessionController(
            this, Any(), null, { listOf(PidRegistry.byId.getValue("rpm")) }, { null },
            awaitRecovery = { recovering.complete(Unit); recovered.await() },
            onStart = {}, onReady = {}, onSample = { sample.complete(it) }, onFinish = { finishes++ },
        )
        try {
            controller.startDemo()
            withTimeout(5000) { recovering.await() }
            controller.disconnect()
            controller.startDemo()
            recovered.complete(Unit)
            assertEquals("rpm", withTimeout(5000) { sample.await() }.pidId)
            assertTrue(controller.connectionState.value is ConnectionState.Connected)
            assertEquals(1, finishes)
        } finally {
            controller.disconnect()
        }
        assertNull(controller.activeSession)
        assertEquals(ConnectionState.Disconnected, controller.connectionState.value)
        assertEquals(2, finishes)
    }

    @Test fun clearHistorySurvivesVerificationButResetsBetweenDrives() = runBlocking {
        val session = DemoSession(listOf("P0300")) { emptyList() }
        val dtcs = DtcController(this, null, { session }, { 100L })
        dtcs.readDtcs()
        withTimeout(5000) { dtcs.dtcScreenState.first { it is DtcScreenState.Loaded } }
        dtcs.clearDtcs()
        withTimeout(5000) { dtcs.dtcScreenState.first { it is DtcScreenState.Loaded && it.justCleared } }
        assertTrue(dtcs.result.complete && dtcs.result.isEmpty)
        assertEquals(listOf("P0300"), dtcs.clearHistory.value.single().codes.stored)
        dtcs.reset()
        assertTrue(dtcs.clearHistory.value.isEmpty())
        assertEquals(DtcReadResult.UNREAD, dtcs.result)
        assertEquals(DtcScreenState.Idle, dtcs.dtcScreenState.value)
    }

    @Test fun finalSaveIncludesHealthAndCodesBeforeSessionReset() = runBlocking {
        val store = DriveHistoryStore(folder.newFolder())
        val samples = SampleStore()
        val session = DemoSession(listOf("P0300")) { emptyList() }
        val dtcs = DtcController(this, null, { session }, { 100L })
        val health = HealthMonitor(
            this, samples, dtcs, MutableStateFlow(false), MutableStateFlow(false),
            MutableStateFlow(FindingSeverity.MEDIUM), {}, {},
        )
        val drives = DriveRecordingController(this, this, Mutex(), store, samples, health, dtcs, {}, { 100L })
        drives.awaitRecovery()
        drives.start("Test adapter")
        val rpm = SensorSample("rpm", 1f, 950f)
        samples.add(rpm)
        drives.append(rpm)
        drives.markEvent()
        dtcs.readDtcs()
        withTimeout(5000) { dtcs.dtcScreenState.first { it is DtcScreenState.Loaded } }
        health.configure(true, ActiveTab.HEALTH, true, 60_000L)
        health.start(drives.warmUpTracker)
        try {
            withTimeout(5000) { health.healthState.first { it is HealthState.Ready } }
        } finally {
            health.stop()
        }
        drives.finish()
        health.reset()
        dtcs.reset()
        drives.clearRecording()
        withTimeout(5000) { drives.saveState.first { it == DriveSaveState.SAVED } }
        val saved = store.load().single()
        assertEquals(drives.postDrive.value?.id, saved.id)
        assertTrue(saved.hasSamples)
        assertEquals(1, saved.markers.size)
        assertEquals(950f, saved.summary.peakRpm)
        assertTrue(saved.summary.totalHealthChecks > 0)
        assertEquals(listOf("P0300"), saved.summary.dtcResult.stored)
        assertEquals(0, health.snapshot().checks)
    }

    @Test fun chartKeepsMinimumHistoryAndDoesNotMutatePublishedSnapshots() {
        val chart = ChartBuffer()
        chart.append(SensorSample("rpm", 0f, 800f))
        val first = chart.chartData.value.getValue("rpm")
        for (i in 1..600) chart.append(SensorSample("rpm", i.toFloat(), 900f))
        assertEquals(1, first.size)
        assertEquals(600, chart.chartData.value.getValue("rpm").size)
        assertEquals(1f, chart.chartData.value.getValue("rpm").first().x, 0f)
        chart.clear()
        assertTrue(chart.chartData.value.isEmpty())
    }
}
