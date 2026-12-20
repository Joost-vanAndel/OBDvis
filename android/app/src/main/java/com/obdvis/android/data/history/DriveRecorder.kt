package com.obdvis.android.data.history

import com.obdvis.android.domain.model.SensorSample
import java.io.IOException

/** Owned by one drive. Calls are serialized with the session's sample and disconnect handlers. */
internal class DriveRecorder(
    private val store: DriveHistoryStore,
    private val id: Long,
    private val ids: List<String>,
) {
    private var writer: DriveSampleLog.Writer? = null
    private val interrupted = mutableSetOf<String>()
    var paused = false
        private set
    var incomplete = false
        private set
    var log: DriveSampleLog? = null
        private set

    fun append(sample: SensorSample) {
        if (paused) return
        try {
            val sink = writer ?: store.startRecording(id, ids).also { writer = it }
            sink.append(if (interrupted.remove(sample.pidId)) sample.copy(startsSegment = true) else sample)
            if (log == null) log = store.sampleLog(id)
        } catch (_: IOException) {
            incomplete = true
            paused = true
            interrupted.addAll(ids)
        }
    }

    /** The next sample retries on the IO dispatcher. Measurements during a gap are never invented. */
    fun retry() { paused = false }

    fun close() {
        try {
            writer?.close()
        } catch (_: IOException) {
            incomplete = true
        } finally {
            writer = null
        }
    }
}
