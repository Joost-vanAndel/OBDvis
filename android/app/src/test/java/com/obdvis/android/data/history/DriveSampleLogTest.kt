package com.obdvis.android.data.history

import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.SavedDrive
import com.obdvis.android.domain.model.SensorSample
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DriveSampleLogTest {
    private val directory = Files.createTempDirectory("obdvis-recording").toFile()
    private val store = DriveHistoryStore(directory)
    private val log = store.sampleLog(1000)

    @Test fun recorderRetriesAfterStorageFailureAndMarksEachResumedSeries() {
        val recorder = DriveRecorder(store, 1000, listOf("rpm", "speed"))
        // A pre-existing path prevents creation and must never be overwritten.
        log.file.writeText("occupied")
        recorder.append(SensorSample("rpm", 0f, 900f))
        assertTrue(recorder.paused)
        assertEquals("occupied", log.file.readText())
        assertTrue(log.file.delete())
        recorder.append(SensorSample("rpm", 1f, 901f))
        assertFalse(log.file.exists())
        recorder.retry()
        recorder.append(SensorSample("rpm", 2f, 902f))
        recorder.append(SensorSample("speed", 3f, 50f))
        recorder.append(SensorSample("rpm", 4f, 904f))
        recorder.close()
        assertTrue(recorder.incomplete)
        assertFalse(recorder.paused)
        val points = log.window(0f, 5f, setOf("rpm", "speed"), 100)
        assertEquals(listOf(true, false), points.getValue("rpm").map { it.startsSegment })
        assertTrue(points.getValue("speed").single().startsSegment)
    }

    @Test fun partialWriteIsRemovedBeforeRetry() {
        log.createWriter(listOf("rpm")).close()
        val output = object : java.io.FileOutputStream(log.file, true) {
            var fail = true
            override fun write(bytes: ByteArray) {
                if (fail) {
                    fail = false
                    super.write(bytes, 0, 3)
                    throw java.io.IOException("storage full")
                }
                super.write(bytes)
            }
        }
        DriveSampleLog.Writer(output, listOf("rpm"), log.file.length()).use { writer ->
            try {
                writer.append(SensorSample("rpm", 0f, 1f))
                fail("expected write failure")
            } catch (_: java.io.IOException) { }
            writer.append(SensorSample("rpm", 1f, 900f))
        }
        assertEquals(900f, log.window(0f, 2f, setOf("rpm"), 100).getValue("rpm").single().value)
    }

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun savedMetadataAndStatisticsSurviveRename() {
        store.startRecording(1000, listOf("rpm", "speed")).use { writer ->
            listOf(100f, 300f, 200f).forEachIndexed { index, rpm ->
                writer.append(SensorSample("rpm", index.toFloat(), rpm))
            }
        }
        val summary = PostDriveData(1000, 5000, emptyList(), 0)
        store.save(SavedDrive(summary, "", samples = log, adapterName = "ELM", markers = listOf(1f, 3f)))
        val drive = store.rename(1000, "Test").single()
        assertEquals("ELM", drive.adapterName)
        val recording = DriveRecording(drive)
        assertEquals(listOf(1f, 3f), recording.markers)
        assertEquals(3f, recording.duration, 0f)
        assertEquals(setOf("rpm"), recording.ids)
        with(recording.statistics.getValue("rpm")) {
            assertEquals(100f, minimum, 0f)
            assertEquals(300f, maximum, 0f)
            assertEquals(200.0, average, 0.0)
        }
        val legacy = DriveRecording(SavedDrive(summary, "elapsed_s,pid,value\n0,rpm,100\n1,rpm,300"))
        assertEquals(200.0, legacy.statistics.getValue("rpm").average, 0.0)
    }

    @Test fun wholeDriveAndDetailIncludeEarlyReadingsWhileStillRecording() {
        store.startRecording(1000, listOf("rpm", "speed")).use { writer ->
            repeat(10_001) { index ->
                val time = index * 10f
                val rpm = when (index) {
                    21 -> 7000f
                    22 -> 100f
                    else -> 800f
                }
                writer.append(SensorSample("rpm", time, rpm))
                writer.append(SensorSample("speed", time, 30f))
            }
            val whole = log.window(0f, 100_000f, setOf("rpm"), 10)
            val rpm = whole.getValue("rpm")
            assertEquals(setOf("rpm"), whole.keys)
            assertEquals(0f, rpm.first().seconds, 0f)
            assertEquals(100_000f, rpm.last().seconds, 0f)
            assertTrue(rpm.size <= 40)
            assertTrue(rpm.indexOf(RecordedPoint(210f, 7000f)) in 0 until rpm.indexOf(RecordedPoint(220f, 100f)))
            val detail = log.window(200f, 230f, setOf("speed"), 100).getValue("speed")
            assertEquals(listOf(200f, 210f, 220f, 230f), detail.map { it.seconds })
        }
        val csv = ByteArrayOutputStream().also(log::writeCsv).toString("UTF-8").trimEnd().lines()
        assertEquals(20_003, csv.size)
        assertEquals("0.000,rpm,800.0000", csv[1])
        assertEquals("100000.000,speed,30.0000", csv.last())
    }

    @Test fun checkpointAndShortDriveRecoveryUseAllCompleteRecords() {
        store.startRecording(1000, listOf("a")).use { writer ->
            writer.append(SensorSample("a", 0f, 1f))
            store.saveCheckpoint(SavedDrive(PostDriveData(1000, 2000, emptyList(), 0), ""))
            writer.append(SensorSample("a", 2f, 2f))
        }
        log.file.appendBytes(byteArrayOf(0, 0, 0)) // interrupted final write
        store.startRecording(5000, listOf("b")).use { it.append(SensorSample("b", 0f, 3f)) }

        store.recoverCheckpoint()
        val drives = store.load().associateBy { it.id }
        val saved = drives.getValue(1000)
        assertEquals("elapsed_s,pid,value\n0.000,a,1.0000\n2.000,a,2.0000\n",
            ByteArrayOutputStream().also(saved::writeCsv).toString("UTF-8"))
        assertTrue(saved.fileSizeBytes > log.file.length())
        assertTrue(drives.getValue(5000).hasSamples)
        assertEquals(listOf(5000L), store.delete(1000).map { it.id })
        assertFalse(log.file.exists())
        assertNull(store.recoverCheckpoint())
    }

    @Test fun savedPlotUsesActualSensorsAndFullRecordingEvenAfterRecovery() {
        store.startRecording(1000, listOf("rpm", "speed", "unused")).use { writer ->
            writer.append(SensorSample("rpm", 0f, 800f))
            writer.append(SensorSample("speed", 600f, 40f))
        }
        log.file.appendBytes(byteArrayOf(0, 0))
        val summary = PostDriveData(1000, 2000, emptyList(), 0)
        val recording = DriveRecording(SavedDrive(summary, "", samples = log))
        assertEquals(setOf("rpm", "speed"), recording.ids)
        assertEquals(600f, recording.duration, 0f)
        assertEquals(listOf(RecordedPoint(0f, 800f)), recording.window(0f, 1f, recording.ids, 50)["rpm"])
        assertTrue(recording.window(1f, 599f, recording.ids, 50).isEmpty())
    }

    @Test fun embeddedCsvSupportsOutOfOrderRowsAndInclusiveZoom() {
        val csv = "elapsed_s,pid,value\n2,rpm,900\n0,rpm,800\n1,speed,40\ninvalid\n3,rpm,NaN\n"
        val recording = DriveRecording(SavedDrive(PostDriveData(1000, 2000, emptyList(), 0), csv))
        assertEquals(setOf("rpm", "speed"), recording.ids)
        assertEquals(2f, recording.duration, 0f)
        val points = recording.window(1f, 2f, setOf("rpm"), 100)
        assertEquals(mapOf("rpm" to listOf(RecordedPoint(2f, 900f))), points)
    }

    @Test fun boundariesSurviveDenseColumnsAndDoNotChangeCsv() {
        store.startRecording(1000, listOf("rpm")).use { writer ->
            for (i in 0..5) {
                writer.append(SensorSample("rpm", i.toFloat(), 800f, startsSegment = i == 3))
            }
            writer.append(SensorSample("rpm", 60f, 900f))
        }
        val points = log.window(0f, 100f, setOf("rpm"), 1).getValue("rpm")
        assertEquals(listOf(0f, 2f, 3f, 60f), points.map { it.seconds })
        assertEquals(listOf(3f), points.filter { it.startsSegment }.map { it.seconds })
        val detail = log.window(2f, 4f, setOf("rpm"), 50).getValue("rpm")
        assertEquals(listOf(false, true, false), detail.map { it.startsSegment })
        val csv = ByteArrayOutputStream().also(log::writeCsv).toString("UTF-8").trimEnd().lines()
        assertEquals(8, csv.size)
        assertEquals("3.000,rpm,800.0000", csv[4])
    }

    @Test fun legacyBinaryAndCsvInferGapsBeforeRendering() {
        log.file.parentFile?.mkdirs()
        java.io.DataOutputStream(log.file.outputStream()).use { out ->
            out.writeInt(0x4F425331)
            out.writeShort(1)
            out.writeUTF("rpm")
            for (time in listOf(0f, 10f, 21f)) {
                out.writeFloat(time)
                out.writeShort(0)
                out.writeFloat(800f)
            }
        }
        assertTrue(log.hasCompleteRecord())
        val binary = log.window(0f, 22f, setOf("rpm"), 1).getValue("rpm")
        assertEquals(listOf(false, false, true), binary.map { it.startsSegment })
        val csv = ByteArrayOutputStream().also(log::writeCsv).toString("UTF-8")
        val drive = DriveRecording(SavedDrive(PostDriveData(1000, 2000, emptyList(), 0), csv))
        assertEquals(binary, drive.window(0f, 22f, setOf("rpm"), 100).getValue("rpm"))
    }

    @Test fun concurrentExportStopsAtItsStartingRecordCount() {
        store.startRecording(1000, listOf("rpm")).use { writer ->
            repeat(1000) { writer.append(SensorSample("rpm", it.toFloat(), 800f)) }
            val output = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    writer.append(SensorSample("rpm", 1000f, 900f))
                    super.write(bytes, offset, length)
                }
            }
            log.writeCsv(output)
            assertEquals(1001, output.toString("UTF-8").trimEnd().lines().size)
            assertTrue(log.window(1000f, 1001f, setOf("rpm"), 100).getValue("rpm").isNotEmpty())
        }
    }

    @Test fun interruptedFirstSampleDoesNotCreateAnEmptyDrive() {
        store.startRecording(1000, listOf("rpm")).close()
        log.file.appendBytes(byteArrayOf(0, 0))
        assertNull(store.recoverCheckpoint())
        assertTrue(store.load().isEmpty())
    }
}
