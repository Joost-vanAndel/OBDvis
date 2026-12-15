package com.obdvis.android.domain.health

import com.obdvis.android.domain.polling.PidPriorityGroups

enum class WarmUpPhase(val label: String) {
    NOT_STARTED("Engine not started"),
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

data class WarmUpDurations(
    val coldMs: Long,
    val warmedUpMs: Long,
    /** Elapsed to the first warm reading. Zero means the first usable reading was already warm. */
    val timeToWarmMs: Long? = null,
    val timedFromSessionStart: Boolean = false,
    val beforeStartMs: Long = 0L,
)

/** A coolant observation covers the following interval until replaced or stale. */
class WarmUpTracker {
    @Volatile var driveStarted = false
        private set
    private var waitingSince: Long? = null
    private var resumeMs = Long.MIN_VALUE
    private var beforeStartMs = 0L
    private var coldMs = 0L
    private var warmedUpMs = 0L
    private var lastMs: Long? = null
    private var phase = WarmUpPhase.UNKNOWN
    private var engineStartMs: Long? = null
    private var observedColdAtOrAfterStart = false
    private var timeToWarmMs: Long? = null
    private val maxAgeMs = PidPriorityGroups.maxAgeMs("coolant")

    @Synchronized
    fun observeZeroRpm(timestampMs: Long) {
        if (driveStarted || waitingSince != null) return
        val totals = snapshot(timestampMs)
        coldMs = totals.coldMs
        warmedUpMs = totals.warmedUpMs
        waitingSince = timestampMs
    }

    @Synchronized
    fun observeMotion(timestampMs: Long) {
        if (driveStarted) return
        driveStarted = true
        waitingSince?.let {
            beforeStartMs = (timestampMs - it).coerceAtLeast(0L)
            resumeMs = timestampMs
            waitingSince = null
        }
    }

    @Synchronized
    fun observeRunningEngine(timestampMs: Long) {
        if (engineStartMs != null) return
        observeMotion(timestampMs)
        engineStartMs = timestampMs

        // A fresh coolant reading also describes the engine at the moment RPM confirms the start.
        val coolantMs = lastMs ?: return
        if (coolantMs >= timestampMs - maxAgeMs) {
            observedColdAtOrAfterStart = phase == WarmUpPhase.COLD_START
            if (phase == WarmUpPhase.WARMED_UP) timeToWarmMs = 0L
        }
    }

    @Synchronized
    fun observe(celsius: Float, timestampMs: Long) {
        if (lastMs?.let { timestampMs < it } == true) return
        val totals = snapshot(timestampMs)
        coldMs = totals.coldMs
        warmedUpMs = totals.warmedUpMs
        phase = WarmUpPhase.fromCoolant(celsius)
        val startMs = engineStartMs
        if (startMs != null && timestampMs >= startMs && timeToWarmMs == null) {
            if (phase == WarmUpPhase.COLD_START) observedColdAtOrAfterStart = true
            if (phase == WarmUpPhase.WARMED_UP) {
                timeToWarmMs = if (observedColdAtOrAfterStart) timestampMs - startMs else 0L
            }
        }
        lastMs = timestampMs
    }

    @Synchronized
    fun snapshot(endMs: Long): WarmUpDurations {
        val waiting = waitingSince
        if (waiting != null) return WarmUpDurations(coldMs, warmedUpMs,
            beforeStartMs = (endMs - waiting).coerceAtLeast(0L))
        val elapsed = lastMs?.let {
            (minOf(endMs, it + maxAgeMs) - maxOf(it, resumeMs)).coerceAtLeast(0L)
        } ?: 0L
        return WarmUpDurations(
            coldMs + if (phase == WarmUpPhase.COLD_START) elapsed else 0L,
            warmedUpMs + if (phase == WarmUpPhase.WARMED_UP) elapsed else 0L,
            timeToWarmMs,
            beforeStartMs = beforeStartMs,
        )
    }
}
