package com.obdvis.android.data.history

import com.obdvis.android.domain.health.DiagnosticFinding
import com.obdvis.android.domain.health.CodeClear
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.FindingConfidence
import com.obdvis.android.domain.health.FindingRecord
import com.obdvis.android.domain.health.FindingSeverity
import com.obdvis.android.domain.health.FindingStatus
import com.obdvis.android.domain.health.OperatingState
import com.obdvis.android.domain.health.PeakGForce
import com.obdvis.android.domain.health.PostDriveData
import com.obdvis.android.domain.health.WarmUpDurations
import com.obdvis.android.domain.health.SavedDrive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Small file-backed repository for completed drives.
 *
 * Each drive has a compressed summary and an optional append-only measurement file.
 */
class DriveHistoryStore(
    private val directory: File,
) {
    fun sampleLog(id: Long) = DriveSampleLog(File(directory, "$id.samples"))

    fun startRecording(id: Long, pidIds: List<String>): DriveSampleLog.Writer {
        ensureDirectory()
        return sampleLog(id).createWriter(pidIds)
    }

    @Synchronized
    fun load(): List<SavedDrive> =
        historyFiles()
            .mapNotNull { file -> runCatching { read(file) }.getOrNull() }
            .sortedByDescending { it.summary.sessionEndMs }

    @Synchronized
    fun save(drive: SavedDrive): List<SavedDrive> {
        writeCompleted(drive)
        return load()
    }

    /** Retain the recovery point until the completed summary can be read back. */
    @Synchronized
    internal fun finishDrive(drive: SavedDrive): List<SavedDrive> {
        val history = save(drive)
        if (history.none { it.id == drive.id }) throw IOException("Drive summary could not be verified")
        clearCheckpoint(drive.id)
        return history
    }

    private fun writeCompleted(drive: SavedDrive) {
        ensureDirectory()
        val target = fileFor(drive.id)
        val temporary = File(directory, "${target.name}.tmp")
        try {
            write(temporary, drive)

            // Android supports atomic replacement. Some filesystems require moving the old file first.
            if (!temporary.renameTo(target)) {
                replaceWithBackup(temporary, target, File(directory, "${target.name}.backup"))
            }
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    /**
     * Replaces the in-progress drive checkpoint while retaining the previous valid copy until the
     * new one is fully written. Checkpoints are deliberately excluded from [load].
     */
    @Synchronized
    fun saveCheckpoint(drive: SavedDrive) {
        ensureDirectory()
        val target = checkpointFile()
        val temporary = checkpointTemporaryFile()
        val backup = checkpointBackupFile()

        try {
            write(temporary, drive)
            replaceWithBackup(temporary, target, backup)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private fun replaceWithBackup(temporary: File, target: File, backup: File) {
        if (target.exists()) {
            if (backup.exists() && !backup.delete()) throw IOException("Unable to replace ${backup.name}")
            if (!target.renameTo(backup)) throw IOException("Unable to preserve ${target.name}")
        }
        if (!temporary.renameTo(target)) {
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            throw IOException("Unable to finish saving ${target.name}")
        }
        backup.delete()
    }

    /**
     * Promotes a checkpoint left by process death into completed history. A completed record with
     * the same session id always wins over an older checkpoint.
     */
    @Synchronized
    fun recoverCheckpoint(): SavedDrive? {
        // A process can end between the first reading and the first summary checkpoint.
        val checkpoint = checkpointCandidates()
            .mapNotNull { file -> runCatching { read(file) }.getOrNull() }
            .maxByOrNull { it.summary.sessionEndMs }
        var recovered: SavedDrive? = null
        directory.listFiles { file -> file.extension == "samples" }?.sortedBy { it.lastModified() }?.forEach { file ->
            val id = file.nameWithoutExtension.toLongOrNull() ?: return@forEach
            if (id != checkpoint?.id && !fileFor(id).exists()) {
                val readable = try {
                    sampleLog(id).hasCompleteRecord()
                } catch (_: IOException) {
                    // A corrupt orphan must not block recovery of an unrelated checkpoint.
                    false
                }
                if (!readable) return@forEach
                val summary = PostDriveData(id, maxOf(id, file.lastModified()), emptyList(), 0)
                writeCompleted(SavedDrive(summary, "", recordingIncomplete = true))
                recovered = read(fileFor(id))
            }
        }
        val drive = checkpoint ?: return recovered
        val completedFile = fileFor(drive.id)

        if (completedFile.exists()) {
            clearCheckpointFiles()
            return recovered
        }

        val end = maxOf(drive.summary.sessionEndMs, drive.samples?.file?.lastModified() ?: 0L)
        writeCompleted(drive.copy(summary = drive.summary.copy(sessionEndMs = end)))
        clearCheckpointFiles()
        return read(completedFile)
    }

    @Synchronized
    fun clearCheckpoint(sessionId: Long) {
        val checkpoint = checkpointCandidates()
            .mapNotNull { file -> runCatching { read(file) }.getOrNull() }
            .maxByOrNull { it.summary.sessionEndMs }
        if (checkpoint == null || checkpoint.id == sessionId) clearCheckpointFiles()
    }

    @Synchronized
    fun rename(id: Long, name: String): List<SavedDrive> {
        val drive = read(fileFor(id))
        return save(drive.copy(name = name.trim().ifEmpty { null }))
    }

    fun delete(id: Long): List<SavedDrive> = deleteAll(setOf(id))

    @Synchronized
    fun deleteAll(ids: Set<Long>): List<SavedDrive> {
        for (id in ids) {
            val target = fileFor(id)
            if (!target.isFile) continue
            val samples = sampleLog(id).file
            if (samples.exists() && !samples.delete()) throw IOException("Unable to delete drive recording $id")
            if (!target.delete()) throw IOException("Unable to delete saved drive $id")
        }
        return load()
    }

    private fun read(file: File): SavedDrive {
        val drive = DataInputStream(
            GZIPInputStream(
                BufferedInputStream(FileInputStream(file))
            )
        ).use(DriveRecordCodec::read)
        val samples = sampleLog(drive.id).takeIf { it.file.isFile }
        return drive.copy(samples = samples, fileSizeBytes = file.length() + (samples?.file?.length() ?: 0L))
    }

    private fun write(file: File, drive: SavedDrive) {
        DataOutputStream(
            GZIPOutputStream(
                BufferedOutputStream(FileOutputStream(file))
            )
        ).use { output -> DriveRecordCodec.write(output, drive) }
    }

    private fun historyFiles(): List<File> =
        directory.listFiles { file -> file.isFile && file.extension == FILE_EXTENSION }
            ?.toList()
            ?: emptyList()

    private fun fileFor(id: Long): File = File(directory, "$id.$FILE_EXTENSION")

    private fun checkpointFile(): File = File(directory, CHECKPOINT_FILE_NAME)

    private fun checkpointTemporaryFile(): File = File(directory, "$CHECKPOINT_FILE_NAME.tmp")

    private fun checkpointBackupFile(): File = File(directory, "$CHECKPOINT_FILE_NAME.backup")

    private fun checkpointCandidates(): List<File> =
        listOf(checkpointFile(), checkpointTemporaryFile(), checkpointBackupFile())
            .filter(File::isFile)

    private fun clearCheckpointFiles() {
        listOf(checkpointFile(), checkpointTemporaryFile(), checkpointBackupFile()).forEach { file ->
            if (file.exists() && !file.delete()) {
                throw IOException("Unable to remove drive checkpoint ${file.name}")
            }
        }
    }

    private fun ensureDirectory() {
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Unable to create drive history directory")
        }
    }

    companion object {
        private const val FILE_EXTENSION = "obd-drive"
        private const val CHECKPOINT_FILE_NAME = "active-drive.checkpoint"
    }
}

private object DriveRecordCodec {
    private const val MAGIC = 0x4F424448 // "OBDH"
    private const val VERSION = 11
    private const val MAX_STRING_BYTES = 10 * 1024 * 1024
    private const val MAX_COLLECTION_SIZE = 10_000

    fun write(output: DataOutputStream, drive: SavedDrive) {
        output.writeInt(MAGIC)
        output.writeInt(VERSION)

        with(drive.summary) {
            output.writeLong(sessionStartMs)
            output.writeLong(sessionEndMs)
            output.writeInt(totalHealthChecks)

            output.writeList(findingRecords) { record ->
                writeFinding(record.finding)
                writeLong(record.firstSeenMs)
                writeLong(record.lastSeenMs)
                writeInt(record.occurrenceCount)
                writeString(record.peakSeverity.name)
                writeString(record.status.name)
                writeNullableLong(record.fadingSinceMs)
                writeInt(record.eligibleCount)
            }

            output.writeInt(operatingStateCounts.size)
            operatingStateCounts.forEach { (state, count) ->
                output.writeString(state.name)
                output.writeInt(count)
            }

            output.writeStringList(dtcResult.stored)
            output.writeStringList(dtcResult.pending)
            output.writeString(dtcResult.storedStatus.name)
            output.writeString(dtcResult.pendingStatus.name)
            output.writeNullableLong(dtcResult.storedAtMs)
            output.writeNullableLong(dtcResult.pendingAtMs)
            output.writeNullableFloat(peakRpm)
            output.writeNullableFloat(peakSpeedKph)
            output.writeNullableFloat(peakCoolantTempC)
            output.writeBoolean(peakGForce != null)
            peakGForce?.let { peak ->
                output.writeFloat(peak.left)
                output.writeFloat(peak.right)
                output.writeFloat(peak.forward)
                output.writeFloat(peak.backward)
            }
        }

        output.writeString(drive.csvContent)
        output.writeNullableFloat(drive.summary.peakOilTempC)
        output.writeList(drive.summary.clearHistory) { entry ->
            writeLong(entry.timeMs)
            writeStringList(entry.codes.stored)
            writeStringList(entry.codes.pending)
        }
        output.writeNullableFloat(drive.summary.averageReadRateHz)
        val durations = drive.summary.warmUpDurations
        output.writeBoolean(durations != null)
        durations?.let {
            output.writeLong(it.coldMs)
            output.writeLong(it.warmedUpMs)
            output.writeNullableLong(it.timeToWarmMs)
            output.writeBoolean(it.timedFromSessionStart)
            output.writeLong(it.beforeStartMs)
        }
        output.writeString(drive.name.orEmpty())
        output.writeString(drive.adapterName.orEmpty())
        output.writeList(drive.markers) { writeFloat(it) }
        output.writeBoolean(drive.recordingIncomplete)
    }

    fun read(input: DataInputStream): SavedDrive {
        require(input.readInt() == MAGIC) { "Invalid drive history record" }
        val version = input.readInt()
        require(version in 1..VERSION) { "Unsupported drive history version" }

        val sessionStartMs = input.readLong()
        val sessionEndMs = input.readLong()
        val totalHealthChecks = input.readInt()
        val findingRecords = input.readList {
            FindingRecord(
                finding = readFinding(),
                firstSeenMs = readLong(),
                lastSeenMs = readLong(),
                occurrenceCount = readInt(),
                peakSeverity = enumValueOf(readString()),
                status = enumValueOf(readString()),
                fadingSinceMs = readNullableLong(),
                eligibleCount = readInt(),
            )
        }

        val operatingStateCounts = buildMap<OperatingState, Int> {
            repeat(input.readCollectionSize()) {
                val state = when (val name = input.readString()) {
                    "WARM_IDLE" -> OperatingState.IDLE
                    "COLD_START", "EV_DRIVE" -> OperatingState.UNKNOWN
                    else -> enumValueOf<OperatingState>(name)
                }
                put(state, (get(state) ?: 0) + input.readInt())
            }
        }
        val stored = input.readStringList()
        val pending = input.readStringList()
        val dtcResult = if (version >= 10) DtcReadResult(
            stored, pending, enumValueOf(input.readString()), enumValueOf(input.readString()),
            input.readNullableLong(), input.readNullableLong(),
        ) else {
            // Older records cannot distinguish an empty read from a failed or skipped scan.
            if (stored.isEmpty() && pending.isEmpty()) DtcReadResult.UNREAD else DtcReadResult(stored, pending)
        }
        val peakRpm = input.readNullableFloat()
        val peakSpeedKph = input.readNullableFloat()
        val peakCoolantTempC = input.readNullableFloat()
        val peakGForce = if (input.readBoolean()) {
            val peak = PeakGForce(
                left = input.readFloat(),
                right = input.readFloat(),
                forward = input.readFloat(),
                backward = input.readFloat(),
            )
            // Older sessions recorded the negative heading projection as forward.
            if (version < 3) peak.copy(forward = peak.backward, backward = peak.forward) else peak
        } else {
            null
        }
        val csvContent = input.readString()
        // A pre-release v2 build stored only the optional pair of warm-up durations after the CSV.
        // Official v2 instead stored oil and clear history (5 or 9 bytes plus at least 16 per clear).
        val extras = if (version == 2) DataInputStream(input.readBytes().inputStream()) else input
        val warmUpOnly = version == 2 && (extras.available() == 1 || extras.available() == 17)
        val peakOilTempC = if (version >= 2 && !warmUpOnly) extras.readNullableFloat() else null
        val clearHistory = if (version >= 2 && !warmUpOnly) extras.readList {
            CodeClear(readLong(), DtcReadResult(readStringList(), readStringList()))
        } else emptyList()
        val averageReadRateHz = if (version >= 4) extras.readNullableFloat() else null
        val warmUpDurations = if ((version >= 5 || warmUpOnly) && extras.readBoolean()) {
            WarmUpDurations(
                coldMs = extras.readLong(),
                warmedUpMs = extras.readLong(),
                timeToWarmMs = if (version >= 6) extras.readNullableLong() else null,
                timedFromSessionStart = if (version >= 7) extras.readBoolean() else version == 6,
                beforeStartMs = if (version >= 9) extras.readLong() else 0L,
            )
        } else null

        return SavedDrive(
            summary = PostDriveData(
                sessionStartMs = sessionStartMs,
                sessionEndMs = sessionEndMs,
                findingRecords = findingRecords,
                totalHealthChecks = totalHealthChecks,
                operatingStateCounts = operatingStateCounts,
                dtcResult = dtcResult,
                peakRpm = peakRpm,
                peakSpeedKph = peakSpeedKph,
                peakCoolantTempC = peakCoolantTempC,
                peakGForce = peakGForce,
                peakOilTempC = peakOilTempC,
                clearHistory = clearHistory,
                averageReadRateHz = averageReadRateHz,
                warmUpDurations = warmUpDurations,
            ),
            csvContent = csvContent,
            name = if (version >= 8) extras.readString().ifEmpty { null } else null,
            adapterName = if (version >= 9) extras.readString().ifEmpty { null } else null,
            markers = if (version >= 9) extras.readList { readFloat() } else emptyList(),
            recordingIncomplete = version >= 11 && extras.readBoolean(),
        )
    }

    private fun DataOutputStream.writeFinding(finding: DiagnosticFinding) {
        writeString(finding.id)
        writeString(finding.title)
        writeString(finding.description)
        writeString(finding.severity.name)
        writeString(finding.confidence.name)
        writeInt(finding.evidence.size)
        finding.evidence.forEach { (label, value) ->
            writeString(label)
            writeString(value)
        }
    }

    private fun DataInputStream.readFinding(): DiagnosticFinding {
        val id = readString()
        val title = readString()
        val description = readString()
        val severity = enumValueOf<FindingSeverity>(readString())
        val confidence = enumValueOf<FindingConfidence>(readString())
        val evidence = buildMap {
            repeat(readCollectionSize()) {
                put(readString(), readString())
            }
        }
        return DiagnosticFinding(id, title, description, severity, confidence, evidence)
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_STRING_BYTES) { "Drive record string too long" }
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        require(size in 0..MAX_STRING_BYTES) { "Invalid string size" }
        val bytes = ByteArray(size)
        readFully(bytes)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun <T> DataOutputStream.writeList(values: List<T>, writeItem: DataOutputStream.(T) -> Unit) {
        writeInt(values.size)
        values.forEach { writeItem(it) }
    }

    private fun <T> DataInputStream.readList(readItem: DataInputStream.() -> T): List<T> =
        List(readCollectionSize()) { readItem() }

    private fun DataOutputStream.writeStringList(values: List<String>) =
        writeList(values) { writeString(it) }

    private fun DataInputStream.readStringList(): List<String> = readList { readString() }

    private fun DataInputStream.readCollectionSize(): Int =
        readInt().also { require(it in 0..MAX_COLLECTION_SIZE) { "Invalid collection size" } }

    private fun DataOutputStream.writeNullableFloat(value: Float?) {
        writeBoolean(value != null)
        if (value != null) writeFloat(value)
    }

    private fun DataInputStream.readNullableFloat(): Float? =
        if (readBoolean()) readFloat() else null

    private fun DataOutputStream.writeNullableLong(value: Long?) {
        writeBoolean(value != null)
        if (value != null) writeLong(value)
    }

    private fun DataInputStream.readNullableLong(): Long? =
        if (readBoolean()) readLong() else null
}
