package com.obdvis.android.domain.health

import com.obdvis.android.data.history.DriveSampleLog
import java.io.OutputStream

/**
 * A completed drive as stored in local history.
 *
 * Older records embed their CSV. New drives keep the full recording in a sibling file.
 */
data class SavedDrive(
    val summary: PostDriveData,
    val csvContent: String,
    /** Total on-device size of summary and recording. */
    val fileSizeBytes: Long = 0L,
    val samples: DriveSampleLog? = null,
    val name: String? = null,
    val adapterName: String? = null,
    val markers: List<Float> = emptyList(), // seconds on the recording timeline
    val recordingIncomplete: Boolean = false,
) {
    val id: Long get() = summary.sessionStartMs

    val hasSamples: Boolean get() = samples != null || csvContent.lineSequence().drop(1).any { it.isNotBlank() }

    fun writeCsv(output: OutputStream) {
        if (samples != null) samples.writeCsv(output) else output.write(csvContent.toByteArray(Charsets.UTF_8))
    }
}
