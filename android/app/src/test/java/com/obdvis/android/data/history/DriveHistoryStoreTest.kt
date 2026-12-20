package com.obdvis.android.data.history

import com.obdvis.android.domain.health.CodeClear
import com.obdvis.android.domain.health.DiagnosticFinding
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcStatus
import com.obdvis.android.domain.health.FindingConfidence
import com.obdvis.android.domain.health.FindingRecord
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.health.OperatingState
import com.obdvis.android.domain.health.PeakGForce
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.health.WarmUpDurations
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DriveHistoryStoreTest {
    private val directory = Files.createTempDirectory("obdvis-drive-history").toFile()

    @Test
    fun `partial scan and last known codes survive checkpoint recovery`() {
        val store = DriveHistoryStore(directory)
        val drive = savedDrive(1000, 2000)
        val partial = DtcReadResult.UNREAD.refreshedBy(DtcReadResult(listOf("P0430")), 1100)
            .refreshedBy(DtcReadResult(storedStatus = DtcStatus.FAILED), 1500)
        store.saveCheckpoint(drive.copy(summary = drive.summary.copy(dtcResult = partial)))
        assertEquals(partial, store.recoverCheckpoint()?.summary?.dtcResult)
        assertEquals(partial, store.load().single().summary.dtcResult)
    }

    @Test fun failedFinalSaveKeepsCheckpointAndCanBeRetried() {
        val store = DriveHistoryStore(directory)
        val drive = savedDrive(1000, 2000).copy(recordingIncomplete = true)
        store.saveCheckpoint(drive)
        val obstacle = directory.resolve("1000.obd-drive.tmp")
        assertTrue(obstacle.mkdir())
        obstacle.resolve("blocked").writeText("occupied")
        try {
            store.finishDrive(drive)
            org.junit.Assert.fail("expected storage failure")
        } catch (_: java.io.IOException) { }
        assertTrue(directory.resolve("active-drive.checkpoint").isFile)
        assertTrue(obstacle.deleteRecursively())
        assertTrue(store.finishDrive(drive).single().recordingIncomplete)
        assertFalse(directory.resolve("active-drive.checkpoint").exists())
    }

    @Test fun malformedOrphanDoesNotBlockValidCheckpoint() {
        val store = DriveHistoryStore(directory)
        store.sampleLog(500).file.writeText("bad magic")
        store.saveCheckpoint(savedDrive(1000, 2000))
        assertEquals(1000L, store.recoverCheckpoint()?.id)
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `save and load round trips the complete drive record`() {
        val store = DriveHistoryStore(directory)
        val drive = savedDrive(startMs = 1_000L, endMs = 61_000L)

        store.save(drive)

        val loaded = store.load().single()
        assertEquals(drive, loaded.copy(fileSizeBytes = drive.fileSizeBytes))
        assertTrue(loaded.fileSizeBytes > 0L)
        assertEquals(directory.listFiles()!!.single().length(), loaded.fileSizeBytes)
    }

    @Test
    fun `name edits survive reload and preserve recording and summary`() {
        val store = DriveHistoryStore(directory)
        val drive = savedDrive(1000, 2000)
        val samples = store.sampleLog(drive.id).file
        samples.writeText("recording")
        store.save(drive)
        store.rename(drive.id, "  Café / commute  ")
        val named = DriveHistoryStore(directory).load().single()
        assertEquals("Café / commute", named.name)
        assertEquals(drive.summary, named.summary)
        assertEquals(drive.csvContent, named.csvContent)
        assertEquals("recording", named.samples!!.file.readText())
        assertEquals("Return", store.rename(drive.id, "Return").single().name)
        assertEquals(null, store.rename(drive.id, "   ").single().name)
    }

    @Test
    fun `bulk removal only deletes confirmed completed drives and their recordings`() {
        val store = DriveHistoryStore(directory)
        store.save(savedDrive(1000, 2000))
        store.save(savedDrive(3000, 4000))
        val confirmed = store.load().map { it.id }.toSet()
        confirmed.forEach { store.sampleLog(it).file.writeText("recording") }
        store.save(savedDrive(5000, 6000))
        store.saveCheckpoint(savedDrive(7000, 8000))
        store.sampleLog(7000).file.writeText("active")

        assertEquals(5000L, store.deleteAll(confirmed).single().id)
        confirmed.forEach { assertFalse(store.sampleLog(it).file.exists()) }
        assertTrue(store.deleteAll(setOf(5000L, 7000L)).isEmpty())
        assertEquals("active", store.sampleLog(7000).file.readText())
        assertEquals(7000L, store.recoverCheckpoint()?.id)
    }

    @Test
    fun `version one drive opens without oil or clear history`() {
        val file = directory.resolve("1000.obd-drive")
        java.io.DataOutputStream(java.util.zip.GZIPOutputStream(file.outputStream())).use {
            it.writeInt(0x4F424448)
            it.writeInt(1)
            it.writeLong(1_000L)
            it.writeLong(7_000L)
            it.writeInt(3)
            repeat(4) { _ -> it.writeInt(0) } // findings, states, stored and pending codes
            it.writeBoolean(true)
            it.writeFloat(800f)
            repeat(3) { _ -> it.writeBoolean(false) } // speed, coolant, G-force
            val csv = "elapsed_s,pid,value".toByteArray()
            it.writeInt(csv.size)
            it.write(csv)
        }
        val saved = DriveHistoryStore(directory).load().single()
        assertEquals(800f, saved.summary.peakRpm)
        assertEquals(DtcReadResult.UNREAD, saved.summary.dtcResult)
        assertEquals(null, saved.summary.peakOilTempC)
        assertEquals(null, saved.summary.averageReadRateHz)
        assertTrue(saved.summary.clearHistory.isEmpty())
        assertEquals("elapsed_s,pid,value", saved.csvContent)
        assertEquals(null, saved.name)
        val renamed = DriveHistoryStore(directory).rename(saved.id, "First drive").single()
        assertEquals(saved.csvContent, renamed.csvContent)
        assertEquals("First drive", renamed.name)
    }

    @Test
    fun `legacy longitudinal peaks are corrected once when recovered and saved again`() {
        for (version in 1..2) {
            val checkpoint = directory.resolve("active-drive.checkpoint")
            java.io.DataOutputStream(java.util.zip.GZIPOutputStream(checkpoint.outputStream())).use { out ->
                out.writeInt(0x4F424448)
                out.writeInt(version)
                out.writeLong(version.toLong())
                out.writeLong(7_000L)
                out.writeInt(3)
                repeat(4) { out.writeInt(0) } // findings, states, stored and pending codes
                repeat(3) { out.writeBoolean(false) } // rpm, speed, coolant
                out.writeBoolean(true)
                listOf(0.1f, 0.2f, 0.8f, 0.3f).forEach(out::writeFloat)
                out.writeInt(0) // empty CSV
                if (version == 2) {
                    out.writeBoolean(false) // oil
                    out.writeInt(0) // clear history
                }
            }
            val store = DriveHistoryStore(directory)
            val expected = PeakGForce(left = 0.1f, right = 0.2f, forward = 0.3f, backward = 0.8f)
            assertEquals(expected, store.recoverCheckpoint()?.summary?.peakGForce)
            assertEquals(expected, store.load().single { it.id == version.toLong() }.summary.peakGForce)
        }
    }

    @Test
    fun `version one motion counts survive without inventing warm-up durations`() {
        val file = directory.resolve("1000.obd-drive")
        requireNotNull(javaClass.getResourceAsStream("/history-v1.obd-drive")).use { stream ->
            file.outputStream().use { stream.copyTo(it) }
        }
        val summary = DriveHistoryStore(directory).load().single().summary
        assertEquals(mapOf(OperatingState.IDLE to 1, OperatingState.CRUISE to 1,
            OperatingState.UNKNOWN to 3), summary.operatingStateCounts)
        assertEquals(null, summary.warmUpDurations)
    }

    @Test
    fun `older warm-up records retain their original timing basis through recovery`() {
        val checkpoint = directory.resolve("active-drive.checkpoint")
        val versionOne = requireNotNull(javaClass.getResourceAsStream("/history-v1.obd-drive")).use {
            java.util.zip.GZIPInputStream(it).readBytes()
        }
        val store = DriveHistoryStore(directory)
        for (version in listOf(2, 5, 6)) {
            java.io.DataOutputStream(java.util.zip.GZIPOutputStream(checkpoint.outputStream())).use {
                it.writeInt(0x4F424448)
                it.writeInt(version)
                it.write(versionOne, 8, versionOne.size - 8)
                if (version >= 5) {
                    it.writeBoolean(false) // peak oil temperature
                    it.writeInt(0) // clear history
                    it.writeBoolean(false) // average read rate
                }
                it.writeBoolean(true)
                it.writeLong(10_000)
                it.writeLong(50_000)
                if (version == 6) {
                    it.writeBoolean(true)
                    it.writeLong(11_000)
                }
            }
            val expected = if (version == 6) WarmUpDurations(10_000, 50_000, 11_000, timedFromSessionStart = true)
                else WarmUpDurations(10_000, 50_000)
            val recovered = requireNotNull(store.recoverCheckpoint())
            assertEquals(expected, recovered.summary.warmUpDurations)
            assertEquals(expected, store.load().single().summary.warmUpDurations)
            store.delete(recovered.id)
        }
    }

    @Test
    fun `history is newest first without a retention cap`() {
        val store = DriveHistoryStore(directory)

        repeat(25) { index ->
            val startMs = index * 2_000L + 1_000L
            store.save(savedDrive(startMs = startMs, endMs = startMs + 1_000L))
        }
        val retained = store.load()

        assertEquals(25, retained.size)
        assertEquals(49_000L, retained.first().id)
        assertEquals(1_000L, retained.last().id)
        assertEquals(25, directory.listFiles()?.size)
    }

    @Test
    fun `delete removes only the selected drive`() {
        val store = DriveHistoryStore(directory)
        store.save(savedDrive(startMs = 1_000L, endMs = 2_000L))
        store.save(savedDrive(startMs = 3_000L, endMs = 4_000L))

        val remaining = store.delete(1_000L)

        assertEquals(listOf(3_000L), remaining.map { it.id })
        assertFalse(remaining.any { it.id == 1_000L })
    }

    @Test
    fun `checkpoint stays hidden until it is recovered`() {
        val store = DriveHistoryStore(directory)
        val checkpoint = savedDrive(startMs = 1_000L, endMs = 31_000L)

        store.saveCheckpoint(checkpoint)

        assertTrue(store.load().isEmpty())
        val recovered = store.recoverCheckpoint()
        assertEquals(checkpoint, recovered?.copy(fileSizeBytes = checkpoint.fileSizeBytes))
        assertEquals(listOf(checkpoint.id), store.load().map { it.id })
        assertEquals(1, directory.listFiles()?.size)
    }

    @Test
    fun `new checkpoint replaces the previous snapshot`() {
        val store = DriveHistoryStore(directory)
        val first = savedDrive(startMs = 1_000L, endMs = 31_000L)
        val latest = savedDrive(startMs = 1_000L, endMs = 46_000L)

        store.saveCheckpoint(first)
        store.saveCheckpoint(latest)

        val recovered = store.recoverCheckpoint()
        assertEquals(latest, recovered?.copy(fileSizeBytes = latest.fileSizeBytes))
    }

    @Test
    fun `completed drive wins over a stale checkpoint`() {
        val store = DriveHistoryStore(directory)
        val completed = savedDrive(startMs = 1_000L, endMs = 61_000L)
        val staleCheckpoint = savedDrive(startMs = 1_000L, endMs = 46_000L)
        store.save(completed)
        store.saveCheckpoint(staleCheckpoint)

        val recovered = store.recoverCheckpoint()

        assertEquals(null, recovered)
        val loaded = store.load().single()
        assertEquals(completed, loaded.copy(fileSizeBytes = completed.fileSizeBytes))
        assertEquals(1, directory.listFiles()?.size)
    }

    private fun savedDrive(startMs: Long, endMs: Long): SavedDrive {
        val finding = DiagnosticFinding(
            id = "fuel_trim_lean",
            title = "Lean fuel trim",
            description = "Fuel trim stayed positive.",
            severity = FindingSeverity.MEDIUM,
            confidence = FindingConfidence.HIGH,
            evidence = linkedMapOf("Bank 1" to "+14.2%", "Window" to "30 s"),
        )
        val record = FindingRecord(
            finding = finding,
            firstSeenMs = startMs + 5_000L,
            lastSeenMs = endMs - 2_000L,
            occurrenceCount = 3,
            peakSeverity = FindingSeverity.HIGH,
            status = FindingStatus.FADING,
            fadingSinceMs = endMs - 1_000L,
            eligibleCount = 7,
        )
        return SavedDrive(
            summary = PostDriveData(
                sessionStartMs = startMs,
                sessionEndMs = endMs,
                findingRecords = listOf(record),
                totalHealthChecks = 8,
                warmUpDurations = WarmUpDurations(300, 500, timeToWarmMs = 400, beforeStartMs = 100),
                operatingStateCounts = mapOf(
                    OperatingState.IDLE to 3,
                    OperatingState.CRUISE to 5,
                ),
                dtcResult = DtcReadResult(
                    stored = listOf("P0300"),
                    pending = listOf("P0420"),
                ),
                peakRpm = 4_250f,
                peakSpeedKph = 118f,
                peakCoolantTempC = 96f,
                peakOilTempC = 104f,
                averageReadRateHz = 13.75f,
                clearHistory = listOf(CodeClear(startMs + 500L, DtcReadResult(listOf("P0171"), listOf("P0301")))),
                peakGForce = PeakGForce(0.3f, 0.4f, 0.5f, 0.2f),
            ),
            csvContent = "elapsed_s,pid,value\n0.100,rpm,850.0000\n",
        )
    }
}
