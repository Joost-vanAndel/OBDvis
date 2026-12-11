package com.obdvis.android.domain.health

import com.obdvis.android.domain.polling.PidPriorityGroups

enum class WarmUpPhase(val label: String) {
    COLD_START("Cold start"),
    WARMED_UP("Warmed up"),
    UNKNOWN("Warm-up unknown");

    companion object {
        const val WARM_COOLANT_C = 80f

        fun fromCoolant(celsius: Float?): WarmUpPhase = when {
            celsius == null -> UNKNOWN
            celsius < WARM_COOLANT_C -> COLD_START
            else -> WARMED_UP
        }
    }
}

data class WarmUpDurations(val coldMs: Long, val warmedUpMs: Long)

/** A coolant observation covers the following interval until replaced or stale. */
class WarmUpTracker {
    private var coldMs = 0L
    private var warmedUpMs = 0L
    private var lastMs: Long? = null
    private var phase = WarmUpPhase.UNKNOWN
    private val maxAgeMs = PidPriorityGroups.maxAgeMs("coolant")

    @Synchronized
    fun observe(celsius: Float, timestampMs: Long) {
        if (lastMs?.let { timestampMs < it } == true) return
        val totals = snapshot(timestampMs)
        coldMs = totals.coldMs
        warmedUpMs = totals.warmedUpMs
        lastMs = timestampMs
        phase = WarmUpPhase.fromCoolant(celsius)
    }

    @Synchronized
    fun snapshot(endMs: Long): WarmUpDurations {
        val elapsed = lastMs?.let { (endMs - it).coerceIn(0L, maxAgeMs) } ?: 0L
        return WarmUpDurations(
            coldMs + if (phase == WarmUpPhase.COLD_START) elapsed else 0L,
            warmedUpMs + if (phase == WarmUpPhase.WARMED_UP) elapsed else 0L,
        )
    }
}
