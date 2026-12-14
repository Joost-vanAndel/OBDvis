package com.obdvis.android.data.history

import com.obdvis.android.domain.health.SavedDrive

/** Open on an IO dispatcher. Only legacy drives keep their samples in memory. */
internal class DriveRecording(drive: SavedDrive) {
    private val log = drive.samples
    private val legacy = if (log == null) parseCsv(drive.csvContent) else emptyMap()
    private val ends = log?.recordedSensors() ?: legacy.mapValues { it.value.last().seconds }

    val ids = ends.keys
    val duration = (ends.values.maxOrNull() ?: 0f).coerceAtLeast(1f)

    fun window(start: Float, end: Float, selected: Set<String>, columns: Int): Map<String, List<RecordedPoint>> {
        if (log != null) return log.window(start, end, selected, columns)
        return legacy.filterKeys { it in selected }.mapValues { (_, points) ->
            points.filter { it.seconds in start..end }
        }
    }

    private fun parseCsv(csv: String): Map<String, List<RecordedPoint>> {
        val series = mutableMapOf<String, MutableList<RecordedPoint>>()
        for (line in csv.lineSequence().drop(1)) {
            val fields = line.split(',')
            if (fields.size != 3 || fields[1].isBlank()) continue
            val seconds = fields[0].toFloatOrNull() ?: continue
            val value = fields[2].toFloatOrNull() ?: continue
            if (seconds < 0f || !seconds.isFinite() || !value.isFinite()) continue
            series.getOrPut(fields[1]) { mutableListOf() }.add(RecordedPoint(seconds, value))
        }
        for (points in series.values) {
            points.sortBy { it.seconds }
            for (i in 1 until points.size) {
                if (legacyGap(points[i - 1].seconds, points[i].seconds)) {
                    points[i] = points[i].copy(startsSegment = true)
                }
            }
        }
        return series
    }
}
