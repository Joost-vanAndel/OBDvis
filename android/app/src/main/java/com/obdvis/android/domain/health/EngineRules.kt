package com.obdvis.android.domain.health

private const val IDLE_RPM_HIGH         = 1100f // warm idle RPM above this → possible issue
private const val IDLE_RPM_LOW          = 500f  // warm idle RPM below this → rough idle
private const val IDLE_RPM_WINDOW_MS    = 30_000L // time-based window of warm-idle readings
private const val IDLE_RPM_MIN_SAMPLES  = 5     // minimum before flagging any idle-RPM finding
private const val IDLE_RPM_ROUGH_STDDEV = 100f  // RPM std-dev above this → hunting/unstable idle
private const val TIMING_LOW_DEG            = 5f        // below this at cruise/load → retard concern
private const val TIMING_WINDOW_MS          = 180_000L  // 3 min time-based window for timing retard checks
private const val TIMING_MIN_SAMPLES        = 3         // min under-load readings before flagging
private const val TIMING_CONFIDENT_SAMPLES  = 6         // samples needed to raise confidence to MEDIUM

internal fun idleRpmFinding(opState: OperatingState, state: VehicleState, recentStates: List<VehicleState>, opStateOf: (VehicleState) -> OperatingState): RuleResult {
    if (opState != OperatingState.IDLE || state.warmUpPhase != WarmUpPhase.WARMED_UP) return RuleResult.NONE
    val currentRpm = state.rpm ?: return RuleResult.NONE

    val cutoff = state.timestamp - IDLE_RPM_WINDOW_MS
    val idleRpms = (recentStates + state)
        .filter { it.timestamp >= cutoff && it.warmUpPhase == WarmUpPhase.WARMED_UP && opStateOf(it) == OperatingState.IDLE }
        .mapNotNull { it.rpm }

    if (idleRpms.size < IDLE_RPM_MIN_SAMPLES) return RuleResult.NONE

    val eligible = setOf("idle_rpm_high", "idle_rpm_low", "idle_rpm_hunting")
    val avg = idleRpms.average().toFloat()
    val stdDev = kotlin.math.sqrt(idleRpms.map { (it - avg) * (it - avg) }.average()).toFloat()
    val windowSec = (IDLE_RPM_WINDOW_MS / 1000).toInt()
    val evidence = mapOf(
        "Avg RPM at idle" to "${avg.toInt()} rpm over ${idleRpms.size} samples / ${windowSec}s",
        "Current RPM"     to "${currentRpm.toInt()} rpm",
    )

    val finding = when {
        avg > IDLE_RPM_HIGH -> DiagnosticFinding(
            id          = "idle_rpm_high",
            title       = "Elevated idle RPM",
            description = "Above the normal 600–1000 RPM range. Possible causes: vacuum leak, stuck-open IAC valve, or throttle body deposits.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = evidence,
        )
        avg < IDLE_RPM_LOW -> DiagnosticFinding(
            id          = "idle_rpm_low",
            title       = "Rough idle — RPM very low",
            description = "Unusually low. May indicate a misfiring cylinder, clogged idle air passage, or failing IAC valve.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = evidence,
        )
        stdDev > IDLE_RPM_ROUGH_STDDEV -> DiagnosticFinding(
            id          = "idle_rpm_hunting",
            title       = "Unstable idle — RPM hunting",
            description = "RPM is swinging well beyond the normal ±30–50 RPM range. Suggests a vacuum leak, dirty throttle body, failing IAC valve, or intermittent ignition issue.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = evidence + mapOf("RPM std-dev" to "±${stdDev.toInt()} rpm"),
        )
        else -> return RuleResult(emptyList(), eligible)
    }
    return RuleResult(listOf(finding), eligible)
}

internal fun timingFinding(opState: OperatingState, state: VehicleState, recentStates: List<VehicleState>, opStateOf: (VehicleState) -> OperatingState): RuleResult {
    val cutoff = state.timestamp - TIMING_WINDOW_MS
    val allStates = (recentStates + state).filter { it.timestamp >= cutoff }
    val samples = allStates.mapNotNull { s ->
        if ((s.coolantTempC ?: 0f) < COLD_COOLANT_C) return@mapNotNull null
        val timing = s.timingAdvanceDeg ?: return@mapNotNull null
        val op = opStateOf(s)
        if (op != OperatingState.CRUISE && op != OperatingState.ACCELERATION) return@mapNotNull null
        timing
    }
    if (samples.size < TIMING_MIN_SAMPLES) return RuleResult.NONE
    val eligible = setOf("timing_retarded")
    val avg = samples.average().toFloat()
    if (avg >= TIMING_LOW_DEG) return RuleResult(emptyList(), eligible)
    val confidence = if (samples.size >= TIMING_CONFIDENT_SAMPLES) FindingConfidence.MEDIUM else FindingConfidence.LOW
    val windowSec = (TIMING_WINDOW_MS / 1000).toInt()
    val evidence = buildMap {
        put("Avg timing advance", "${avg.toInt()}° over ${samples.size} samples / ${windowSec}s")
        state.timingAdvanceDeg?.let { put("Current timing", "${it.toInt()}°") }
    }
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "timing_retarded",
            title       = "Timing persistently retarded under load",
            description = "Consistently retarded under load. The ECU may be pulling timing to prevent knock — typically from low-octane fuel, carbon deposits, or a faulty knock sensor.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = confidence,
            evidence    = evidence,
        )),
        eligible,
    )
}
