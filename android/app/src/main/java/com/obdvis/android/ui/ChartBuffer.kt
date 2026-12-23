package com.obdvis.android.ui

import com.github.mikephil.charting.data.Entry
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.ui.components.SensorEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val MIN_CHART_ENTRIES = 600
internal const val CHART_HISTORY_SECONDS = 180f

/** Rolling chart snapshots. The drive log retains the full recording. */
internal class ChartBuffer {
    private val _chartData = MutableStateFlow<Map<String, List<Entry>>>(emptyMap())
    val chartData: StateFlow<Map<String, List<Entry>>> = _chartData.asStateFlow()

    fun clear() { _chartData.value = emptyMap() }

    fun append(sample: SensorSample) {
        _chartData.update { current ->
            val entries = (current[sample.pidId] ?: emptyList()).toMutableList()
            entries.add(SensorEntry(sample.elapsedSeconds, sample.value, sample.startsSegment))
            val cutoff = sample.elapsedSeconds - CHART_HISTORY_SECONDS
            val expired = entries.indexOfFirst { it.x >= cutoff }.coerceAtLeast(0)
            val trim = expired.coerceAtMost((entries.size - MIN_CHART_ENTRIES).coerceAtLeast(0))
            current + (sample.pidId to if (trim > 0) entries.drop(trim) else entries)
        }
    }
}
