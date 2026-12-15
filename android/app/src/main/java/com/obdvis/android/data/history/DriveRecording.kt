package com.obdvis.android.data.history

import com.obdvis.android.domain.health.SavedDrive

internal class SensorStatistics {
    var minimum = Float.POSITIVE_INFINITY
        private set
    var maximum = Float.NEGATIVE_INFINITY
        private set
    private var sum = 0.0
    private var count = 0L
    val average get() = sum / count

    fun add(value: Float) {
        minimum = minOf(minimum, value)
        maximum = maxOf(maximum, value)
        sum += value
        count++
    }
}

/** Open on an IO dispatcher. Only legacy drives keep their samples in memory. */
internal class DriveRecording(drive: SavedDrive) {
    private val log = drive.samples
    private val legacy = if (log == null) parseCsv(drive.csvContent) else emptyMap()
    val markers = drive.markers
    val statistics: Map<String, SensorStatistics>
    val ids get() = statistics.keys
    val duration: Float

    init {
        val stats = mutableMapOf<String, SensorStatistics>()
        var end = markers.maxOrNull() ?: 0f
        fun record(seconds: Float, id: String, value: Float) {
            end = maxOf(end, seconds)
            stats.getOrPut(id) { SensorStatistics() }.add(value)
        }
        if (log != null) log.forEachReading(::record)
        else legacy.forEach { (id, points) -> points.forEach { record(it.seconds, id, it.value) } }
        statistics = stats
        duration = end.coerceAtLeast(1f)
    }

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
