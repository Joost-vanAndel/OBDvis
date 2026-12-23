package com.obdvis.android.domain.health

import com.obdvis.android.domain.health.WarmUpPhase.Companion.WARM_COOLANT_C
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.store.SampleStore
import kotlin.math.abs

private const val O2_STUCK_LOW_V        = 0.35f // upstream O2 stuck in this range → possible lazy sensor
private const val O2_STUCK_HIGH_V       = 0.55f
private const val O2_SENSOR_DEAD_V      = 0.05f // upstream below this → possible dead sensor
private const val O2_WINDOW_MS          = 30_000L // rolling window for pattern-based O2 checks
private const val O2_MIN_SAMPLES        = 5     // minimum readings before pattern checks fire
private const val O2_LAZY_RANGE_V       = 0.15f // upstream voltage range below this over window → not switching
private const val O2_UPSTREAM_SWING_V   = 0.30f // upstream must swing at least this to be "cycling"
private const val O2_DOWNSTREAM_SWING_V = 0.25f // minimum rear activity before comparing it with the front sensor
private const val CATALYST_MIN_SAMPLES             = 8
private const val CATALYST_MIN_COVERAGE_MS         = 15_000L
private const val CATALYST_SAMPLE_MAX_AGE_MS       = 10_000L
private const val CATALYST_MIN_ENGINE_RUNTIME_SEC  = 300f
private const val CATALYST_MIN_SPEED_KPH           = 20f
private const val CATALYST_MAX_SPEED_KPH           = 130f
private const val CATALYST_MIN_THROTTLE_PCT        = 3f
private const val CATALYST_MAX_THROTTLE_PCT        = 45f
private const val CATALYST_MIN_LOAD_PCT            = 10f
private const val CATALYST_MAX_LOAD_PCT            = 70f
private const val CATALYST_MAX_SPEED_RANGE_KPH     = 15f
private const val CATALYST_MAX_THROTTLE_RANGE_PCT  = 10f
private const val CATALYST_MAX_LOAD_RANGE_PCT      = 20f
private const val CATALYST_MIN_ACTIVITY_RATIO      = 0.50f
private const val AFR_SENSOR_DEAD_LAMBDA   = 0.05f // wideband lambda near zero → dead/shorted sensor
private const val AFR_MIN_VARIATION_LAMBDA = 0.02f // max-min range below this in closed loop → sensor not varying

internal fun o2Finding(state: VehicleState, store: SampleStore): RuleResult {
    if (!state.engineOn) return RuleResult.NONE
    val coolant = state.coolantTempC
    if (coolant == null || coolant < WARM_COOLANT_C) return RuleResult.NONE
    val catalystWindowEligible = isCatalystWindowEligible(state, store)
    return o2FindingsForBank(
        bankNum                    = 1,
        hasUpstreamNarrow          = state.hasUpstreamO2B1,
        hasDownstream              = state.hasDownstreamO2B1,
        narrowUpstreamPid          = "o2_b1s1",
        widebandUpstreamPid        = "afr_b1s1",
        widebandCurrentUpstreamPid = "afr_i_b1s1",
        narrowDownstreamPid        = "o2_b1s2",
        narrowUpstreamLatest       = state.o2Bank1Sensor1V,
        widebandUpstreamLatest     = state.afrBank1Sensor1Lambda,
        widebandCurrentUpstreamLatest = state.afrCurBank1Sensor1Lambda,
        isClosedLoop               = state.isClosedLoop,
        catalystWindowEligible     = catalystWindowEligible,
        nowMs                      = state.timestamp,
        store                      = store,
        findingIdSuffix            = "",
    ) + o2FindingsForBank(
        bankNum                    = 2,
        hasUpstreamNarrow          = state.hasUpstreamO2B2,
        hasDownstream              = state.hasDownstreamO2B2,
        narrowUpstreamPid          = "o2_b2s1",
        widebandUpstreamPid        = "afr_b2s1",
        widebandCurrentUpstreamPid = "afr_i_b2s1",
        narrowDownstreamPid        = "o2_b2s2",
        narrowUpstreamLatest       = state.o2Bank2Sensor1V,
        widebandUpstreamLatest     = state.afrBank2Sensor1Lambda,
        widebandCurrentUpstreamLatest = state.afrCurBank2Sensor1Lambda,
        isClosedLoop               = state.isClosedLoop,
        catalystWindowEligible     = catalystWindowEligible,
        nowMs                      = state.timestamp,
        store                      = store,
        findingIdSuffix            = "_b2",
    )
}

/**
 * Per-bank O2 diagnostics: upstream dead/lazy plus a conservative narrowband-only
 * catalyst screening check. Upstream sensor checks prefer narrowband data and fall
 * back to wideband lambda when available.
 * Returns an empty result for any bank where no sensor data exists (e.g. single-bank vehicles).
 */
@Suppress("LongParameterList")
private fun o2FindingsForBank(
    bankNum: Int,
    hasUpstreamNarrow: Boolean,
    hasDownstream: Boolean,
    narrowUpstreamPid: String,
    widebandUpstreamPid: String,
    widebandCurrentUpstreamPid: String,
    narrowDownstreamPid: String,
    narrowUpstreamLatest: Float?,
    widebandUpstreamLatest: Float?,
    widebandCurrentUpstreamLatest: Float?,
    isClosedLoop: Boolean?,
    catalystWindowEligible: Boolean,
    nowMs: Long,
    store: SampleStore,
    findingIdSuffix: String,
): RuleResult {
    val findings    = mutableListOf<DiagnosticFinding>()
    val eligibleIds = mutableSetOf<String>()
    val bankLabel   = if (bankNum == 1) "" else " — Bank $bankNum"
    val upLabel     = "B${bankNum}S1"
    val windowSec   = (O2_WINDOW_MS / 1000).toInt()

    // A vehicle implements either the voltage-type (afr_*) or current-type (afr_i_*) wideband
    // PID group, never both. Merge to whichever actually has data so the branching below only
    // ever has to reason about one narrowband source and one wideband source.
    val widebandUpstreamPid = if (store.window(widebandUpstreamPid, O2_WINDOW_MS).isNotEmpty() || widebandUpstreamLatest != null)
        widebandUpstreamPid else widebandCurrentUpstreamPid
    val widebandUpstreamLatest = widebandUpstreamLatest ?: widebandCurrentUpstreamLatest
    // Narrowband upstream guarded by PID 0x13 bitmask; wideband loaded unconditionally —
    // if the wideband PID isn't polled/stored the list is simply empty.
    val narrowbandUpstreamSamples = if (hasUpstreamNarrow) store.window(narrowUpstreamPid, O2_WINDOW_MS) else emptyList()
    val narrowbandUpstreamStats   = if (narrowbandUpstreamSamples.isNotEmpty()) store.stats(narrowUpstreamPid, O2_WINDOW_MS) else null
    val widebandUpstreamSamples   = store.window(widebandUpstreamPid, O2_WINDOW_MS)
    val widebandUpstreamStats     = if (widebandUpstreamSamples.isNotEmpty()) store.stats(widebandUpstreamPid, O2_WINDOW_MS) else null

    val narrowDownstreamSamples   = if (hasDownstream) store.window(narrowDownstreamPid, O2_WINDOW_MS) else emptyList()
    val narrowDownstreamStats     = if (narrowDownstreamSamples.isNotEmpty()) store.stats(narrowDownstreamPid, O2_WINDOW_MS) else null

    // ── Upstream: prefer narrowband; fall back to wideband ────────────────
    when {
        narrowbandUpstreamSamples.size >= O2_MIN_SAMPLES && narrowbandUpstreamStats != null -> {
            eligibleIds += "o2_upstream_dead$findingIdSuffix"
            eligibleIds += "o2_upstream_lazy$findingIdSuffix"
            val range    = narrowbandUpstreamStats.max - narrowbandUpstreamStats.min
            val mean     = narrowbandUpstreamStats.avg
            val evidence = mapOf(
                "O2 upstream ($upLabel)" to "${"%.2f".format(mean)}V avg",
                "Voltage swing"          to "${"%.2f".format(range)}V over ${narrowbandUpstreamSamples.size} samples / ${windowSec}s",
            )
            when {
                narrowbandUpstreamSamples.all { it.value < O2_SENSOR_DEAD_V } -> findings += DiagnosticFinding(
                    id          = "o2_upstream_dead$findingIdSuffix",
                    title       = "Upstream O2 sensor may be dead$bankLabel",
                    description = "Stuck near zero across multiple readings on a warm engine. A healthy sensor cycles between ~0.1V and ~0.9V. Possible causes: failed sensor, open circuit, or heater failure.",
                    severity    = FindingSeverity.MEDIUM,
                    confidence  = FindingConfidence.MEDIUM,
                    evidence    = evidence,
                )
                // Only flag lazy sensor in closed loop: in open loop the ECU ignores O2 feedback,
                // so a steady ~0.45V reading is normal (sensor sits at its reference mid-point).
                isClosedLoop != false &&
                mean in O2_STUCK_LOW_V..O2_STUCK_HIGH_V &&
                range < O2_LAZY_RANGE_V -> findings += DiagnosticFinding(
                    id          = "o2_upstream_lazy$findingIdSuffix",
                    title       = "Upstream O2 sensor not switching$bankLabel",
                    description = "Not cycling normally in closed loop — a healthy sensor swings between ~0.1V and ~0.9V. A sluggish sensor forces the ECU to rely on fuel trims. Possible causes: contaminated or ageing sensor, heater circuit fault.",
                    severity    = FindingSeverity.LOW,
                    confidence  = FindingConfidence.MEDIUM,
                    evidence    = evidence,
                )
            }
        }
        widebandUpstreamSamples.size >= O2_MIN_SAMPLES && widebandUpstreamStats != null -> {
            eligibleIds += "o2_upstream_dead$findingIdSuffix"
            eligibleIds += "o2_upstream_lazy$findingIdSuffix"
            val range    = widebandUpstreamStats.max - widebandUpstreamStats.min
            val mean     = widebandUpstreamStats.avg
            val evidence = mapOf(
                "AFR upstream ($upLabel)" to "${"%.3f".format(mean)} λ avg",
                "Lambda swing"            to "${"%.3f".format(range)} λ over ${widebandUpstreamSamples.size} samples / ${windowSec}s",
            )
            when {
                widebandUpstreamSamples.all { it.value < AFR_SENSOR_DEAD_LAMBDA } -> findings += DiagnosticFinding(
                    id          = "o2_upstream_dead$findingIdSuffix",
                    title       = "Upstream AFR sensor may be dead$bankLabel",
                    description = "Lambda stuck near zero across multiple readings on a warm engine. Possible causes: failed sensor, open circuit, or heater failure.",
                    severity    = FindingSeverity.MEDIUM,
                    confidence  = FindingConfidence.MEDIUM,
                    evidence    = evidence,
                )
                // Only flag stuck wideband sensor in closed loop — low confidence because
                // a very stable-running engine can genuinely show small lambda variation.
                isClosedLoop != false && range < AFR_MIN_VARIATION_LAMBDA -> findings += DiagnosticFinding(
                    id          = "o2_upstream_lazy$findingIdSuffix",
                    title       = "Upstream AFR sensor not varying$bankLabel",
                    description = "Lambda is not changing in closed loop across ${widebandUpstreamSamples.size} readings. " +
                                  "A working wideband sensor should vary with fuel control corrections. " +
                                  "May indicate a stuck sensor or heater circuit fault — verify with scan data.",
                    severity    = FindingSeverity.LOW,
                    confidence  = FindingConfidence.LOW,
                    evidence    = evidence,
                )
            }
        }
        else -> {
            // Single-reading fallback: only flag the unambiguous dead case
            val narrowLatest = if (hasUpstreamNarrow) narrowUpstreamLatest else null
            if (narrowLatest != null || widebandUpstreamLatest != null) {
                eligibleIds += "o2_upstream_dead$findingIdSuffix"
            }
            when {
                narrowLatest != null && narrowLatest < O2_SENSOR_DEAD_V -> {
                    findings += DiagnosticFinding(
                        id          = "o2_upstream_dead$findingIdSuffix",
                        title       = "Upstream O2 sensor may be dead$bankLabel",
                        description = "Near zero on a warm engine. A healthy sensor cycles between ~0.1V and ~0.9V — may indicate a failed sensor or wiring issue.",
                        severity    = FindingSeverity.MEDIUM,
                        confidence  = FindingConfidence.LOW,
                        evidence    = mapOf("O2 upstream ($upLabel)" to "${"%.2f".format(narrowLatest)}V"),
                    )
                }
                widebandUpstreamLatest != null && widebandUpstreamLatest < AFR_SENSOR_DEAD_LAMBDA -> {
                    findings += DiagnosticFinding(
                        id          = "o2_upstream_dead$findingIdSuffix",
                        title       = "Upstream AFR sensor may be dead$bankLabel",
                        description = "Lambda near zero on a warm engine — may indicate a failed sensor or wiring issue.",
                        severity    = FindingSeverity.MEDIUM,
                        confidence  = FindingConfidence.LOW,
                        evidence    = mapOf("AFR upstream ($upLabel)" to "${"%.3f".format(widebandUpstreamLatest)} λ"),
                    )
                }
            }
        }
    }

    // ── Downstream / catalyst screening ────────────────────────────────
    // Generic scan data cannot reproduce an ECU's calibrated catalyst monitor. Restrict the
    // passive heuristic to two switching-type sensors under stable, warm, closed-loop cruise.
    // Wideband layouts intentionally defer to P0420/P0430, readiness and future Mode $06 data.
    if (catalystWindowEligible && hasUpstreamNarrow && hasDownstream) {
        val upstreamActivity = signalActivity(narrowbandUpstreamSamples, nowMs)
        val downstreamActivity = signalActivity(narrowDownstreamSamples, nowMs)
        val upstreamRange = narrowbandUpstreamStats?.let { it.max - it.min }
        val downstreamRange = narrowDownstreamStats?.let { it.max - it.min }

        if (upstreamActivity != null && downstreamActivity != null &&
            upstreamRange != null && downstreamRange != null &&
            upstreamRange > O2_UPSTREAM_SWING_V
        ) {
            eligibleIds += "o2_downstream_cycling$findingIdSuffix"
            val activityRatio = downstreamActivity.voltsPerSecond / upstreamActivity.voltsPerSecond
            if (downstreamRange > O2_DOWNSTREAM_SWING_V &&
                activityRatio >= CATALYST_MIN_ACTIVITY_RATIO
            ) {
                findings += DiagnosticFinding(
                    id          = "o2_downstream_cycling$findingIdSuffix",
                    title       = "Possible low catalyst oxygen storage$bankLabel",
                    description = "During a stable closed-loop cruise, downstream O2 activity remained high relative to the upstream sensor. " +
                                  "This is a passive screening pattern, not a converter diagnosis; confirm it with P0420/P0430 or ECU Mode \$06 results.",
                    severity    = FindingSeverity.LOW,
                    confidence  = FindingConfidence.LOW,
                    evidence    = mapOf(
                        "Rear/front activity ratio" to "${"%.2f".format(activityRatio)}",
                        "Upstream activity ($upLabel)" to "${"%.3f".format(upstreamActivity.voltsPerSecond)} V/s over ${upstreamActivity.sampleCount} samples",
                        "Downstream activity (B${bankNum}S2)" to "${"%.3f".format(downstreamActivity.voltsPerSecond)} V/s over ${downstreamActivity.sampleCount} samples",
                        "Observation time" to "${minOf(upstreamActivity.coverageMs, downstreamActivity.coverageMs) / 1000}s stable cruise",
                    ),
                )
            }
        }
    }

    return RuleResult(findings, eligibleIds)
}

private data class SignalActivity(
    val voltsPerSecond: Float,
    val sampleCount: Int,
    val coverageMs: Long,
)

private fun signalActivity(samples: List<SensorSample>, nowMs: Long): SignalActivity? {
    if (samples.size < CATALYST_MIN_SAMPLES) return null
    val ordered = samples.sortedBy { it.timestampMs }
    val coverageMs = ordered.last().timestampMs - ordered.first().timestampMs
    if (coverageMs < CATALYST_MIN_COVERAGE_MS) return null
    if (nowMs - ordered.last().timestampMs > CATALYST_SAMPLE_MAX_AGE_MS) return null
    val totalVariation = ordered.zipWithNext()
        .sumOf { (a, b) -> abs(b.value - a.value).toDouble() }
        .toFloat()
    val rate = totalVariation / (coverageMs / 1000f)
    return rate.takeIf { it > 0f }?.let { SignalActivity(it, ordered.size, coverageMs) }
}

private fun isCatalystWindowEligible(state: VehicleState, store: SampleStore): Boolean {
    if (state.isClosedLoop != true) return false
    val speed = state.speedKph ?: return false
    val throttle = state.throttlePct ?: return false
    val load = state.engineLoadPct ?: return false
    if (speed !in CATALYST_MIN_SPEED_KPH..CATALYST_MAX_SPEED_KPH) return false
    if (throttle !in CATALYST_MIN_THROTTLE_PCT..CATALYST_MAX_THROTTLE_PCT) return false
    if (load !in CATALYST_MIN_LOAD_PCT..CATALYST_MAX_LOAD_PCT) return false
    if (state.engineRunTimeSec?.let { it < CATALYST_MIN_ENGINE_RUNTIME_SEC } == true) return false

    val speedSamples = store.window("speed", O2_WINDOW_MS)
    val throttleSamples = store.window("throttle", O2_WINDOW_MS)
    val loadSamples = store.window("load", O2_WINDOW_MS)
    val fuelStatusSamples = store.window("fuel_sys_status", O2_WINDOW_MS)
    return hasStableCoverage(speedSamples, state.timestamp, CATALYST_MIN_SPEED_KPH, CATALYST_MAX_SPEED_KPH, CATALYST_MAX_SPEED_RANGE_KPH) &&
           hasStableCoverage(throttleSamples, state.timestamp, CATALYST_MIN_THROTTLE_PCT, CATALYST_MAX_THROTTLE_PCT, CATALYST_MAX_THROTTLE_RANGE_PCT) &&
           hasStableCoverage(loadSamples, state.timestamp, CATALYST_MIN_LOAD_PCT, CATALYST_MAX_LOAD_PCT, CATALYST_MAX_LOAD_RANGE_PCT) &&
           hasClosedLoopCoverage(fuelStatusSamples, state.timestamp)
}

private fun hasStableCoverage(
    samples: List<SensorSample>,
    nowMs: Long,
    minValue: Float,
    maxValue: Float,
    maxRange: Float,
): Boolean {
    if (samples.size < O2_MIN_SAMPLES) return false
    val ordered = samples.sortedBy { it.timestampMs }
    if (ordered.last().timestampMs - ordered.first().timestampMs < CATALYST_MIN_COVERAGE_MS) return false
    if (nowMs - ordered.last().timestampMs > CATALYST_SAMPLE_MAX_AGE_MS) return false
    if (ordered.any { it.value !in minValue..maxValue }) return false
    return ordered.maxOf { it.value } - ordered.minOf { it.value } <= maxRange
}

private fun hasClosedLoopCoverage(samples: List<SensorSample>, nowMs: Long): Boolean {
    if (samples.size < O2_MIN_SAMPLES) return false
    val ordered = samples.sortedBy { it.timestampMs }
    if (ordered.last().timestampMs - ordered.first().timestampMs < CATALYST_MIN_COVERAGE_MS) return false
    if (nowMs - ordered.last().timestampMs > CATALYST_SAMPLE_MAX_AGE_MS) return false
    return ordered.all { (it.value.toInt() and 0x02) != 0 }
}
