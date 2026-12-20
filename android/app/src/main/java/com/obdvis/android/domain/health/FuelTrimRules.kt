package com.obdvis.android.domain.health

import com.obdvis.android.domain.store.SampleStore
import kotlin.math.abs

private const val FUEL_TRIM_WARN_PCT          = 10f  // |avg combined| above → warning
private const val FUEL_TRIM_LIKELY_FAULT_PCT  = 15f  // |avg combined| above → likely fault
private const val FUEL_TRIM_STRONG_FAULT_PCT  = 20f  // |avg combined| above → strong fault
private const val FUEL_TRIM_WINDOW_MS         = 30_000L // rolling window for per-bank lean/rich checks
private const val FUEL_TRIM_MIN_SAMPLES       = 5    // minimum readings before flagging (store-based)
private const val FUEL_TRIM_PATTERN_WINDOW_MS  = 300_000L // 5 min time-based window for cross-condition pattern detection
private const val FUEL_TRIM_MIN_COND_SAMPLES  = 3    // min samples per operating condition for patterns
private const val FUEL_TRIM_VACUUM_LEAK_DELTA = 8f   // idle trim − cruise trim → vacuum leak pattern
private const val FUEL_TRIM_IDLE_NORMAL_PCT   = 8f   // idle trim below this = "normal" for fuel delivery check
private const val FUEL_TRIM_ACCEL_LEAN_PCT    = 10f  // accel trim above this for fuel delivery pattern
private const val FUEL_TRIM_CROSS_COND_PCT    = 5f   // both idle+cruise positive/negative → MAF/rich running
private const val FUEL_TRIM_BANK_DIFF_PCT     = 8f   // inter-bank difference → bank-specific issue

internal fun fuelTrimFinding(state: VehicleState, store: SampleStore, recentStates: List<VehicleState>, opStateOf: (VehicleState) -> OperatingState): RuleResult {
    // Severity and bank-diff rules consume 30s store stats that may include open-loop STFT
    // readings where the ECU ignores O2 feedback. Skip them when confirmed open loop.
    val closedLoopResult: RuleResult
    val severityResult: RuleResult
    if (state.isClosedLoop != false) {
        severityResult = fuelTrimSeverityFindings(state, store)
        closedLoopResult = severityResult + fuelTrimBankDiffFinding(state, store)
    } else {
        severityResult = RuleResult.NONE
        closedLoopResult = RuleResult.NONE
    }
    // Track which banks already carry a MEDIUM+ severity finding so pattern findings
    // (which add root-cause specificity) can be capped rather than piling on severity.
    val peakSeverityByBank: Map<Int, FindingSeverity> = buildMap {
        for (f in severityResult.findings) {
            if (f.severity.ordinal < FindingSeverity.MEDIUM.ordinal) continue
            val bank = when {
                f.id.endsWith("_b1") -> 1
                f.id.endsWith("_b2") -> 2
                else -> continue
            }
            val current = get(bank)
            if (current == null || f.severity.ordinal > current.ordinal) put(bank, f.severity)
        }
    }
    return closedLoopResult + fuelTrimPatternFindings(state, recentStates, opStateOf, peakSeverityByBank)
}

private fun fuelTrimSeverityFindings(state: VehicleState, store: SampleStore): RuleResult {
    val findings    = mutableListOf<DiagnosticFinding>()
    val eligibleIds = mutableSetOf<String>()
    for (bank in 1..2) {
        val stft = if (bank == 1) state.stftBank1Pct else state.stftBank2Pct
        stft ?: continue
        val ltft   = if (bank == 1) state.ltftBank1Pct else state.ltftBank2Pct
        val stftId = if (bank == 1) "stft" else "stft2"
        val ltftId = if (bank == 1) "ltft" else "ltft2"

        val stftStats = store.stats(stftId, FUEL_TRIM_WINDOW_MS)
        val ltftStats = store.stats(ltftId, FUEL_TRIM_WINDOW_MS)

        val sampleCount = stftStats?.count ?: 1
        if (sampleCount < FUEL_TRIM_MIN_SAMPLES) continue

        eligibleIds += setOf(
            "lean_strong_b$bank", "lean_likely_b$bank", "lean_warning_b$bank",
            "rich_strong_b$bank", "rich_likely_b$bank", "rich_warning_b$bank",
            "fuel_trim_normal_b$bank",
        )

        val avgStft = stftStats?.avg ?: stft
        val avgLtft = ltftStats?.avg ?: (ltft ?: 0f)
        val avg = avgStft + avgLtft

        val bankLabel = "Bank $bank"
        val windowSec = (FUEL_TRIM_WINDOW_MS / 1000).toInt()
        val evidence = buildMap {
            put("STFT $bankLabel", "${stft.toInt()}%")
            ltft?.let { put("LTFT $bankLabel", "${it.toInt()}%") }
            put("Avg combined ($bankLabel)", "${avg.toInt()}% over $sampleCount samples / ${windowSec}s")
        }
        findings += when {
            avg >= FUEL_TRIM_STRONG_FAULT_PCT -> DiagnosticFinding(
                id          = "lean_strong_b$bank",
                title       = "Strong lean condition ($bankLabel)",
                description = "Strongly lean. Possible causes: major vacuum or air leak, severely restricted injector(s), failed MAF sensor, or significant fuel pressure loss.",
                severity    = FindingSeverity.HIGH,
                confidence  = FindingConfidence.HIGH,
                evidence    = evidence,
            )
            avg >= FUEL_TRIM_LIKELY_FAULT_PCT -> DiagnosticFinding(
                id          = "lean_likely_b$bank",
                title       = "Likely lean condition ($bankLabel)",
                description = "Likely lean. Typically indicates a vacuum leak, MAF sensor under-reading, or low fuel pressure.",
                severity    = FindingSeverity.MEDIUM,
                confidence  = FindingConfidence.HIGH,
                evidence    = evidence,
            )
            avg >= FUEL_TRIM_WARN_PCT -> DiagnosticFinding(
                id          = "lean_warning_b$bank",
                title       = "Lean bias detected ($bankLabel)",
                description = "Above the normal ±10% range. Sustained lean bias can indicate a developing issue worth monitoring.",
                severity    = FindingSeverity.LOW,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            avg <= -FUEL_TRIM_STRONG_FAULT_PCT -> DiagnosticFinding(
                id          = "rich_strong_b$bank",
                title       = "Strong rich condition ($bankLabel)",
                description = "Strongly rich. Possible causes: leaking injector(s), high fuel pressure, MAF over-reporting, or excessive EVAP purge.",
                severity    = FindingSeverity.HIGH,
                confidence  = FindingConfidence.HIGH,
                evidence    = evidence,
            )
            avg <= -FUEL_TRIM_LIKELY_FAULT_PCT -> DiagnosticFinding(
                id          = "rich_likely_b$bank",
                title       = "Likely rich condition ($bankLabel)",
                description = "Likely rich. Possible causes include a leaking injector, elevated fuel pressure, or EVAP purge issue.",
                severity    = FindingSeverity.MEDIUM,
                confidence  = FindingConfidence.HIGH,
                evidence    = evidence,
            )
            avg <= -FUEL_TRIM_WARN_PCT -> DiagnosticFinding(
                id          = "rich_warning_b$bank",
                title       = "Rich bias detected ($bankLabel)",
                description = "Below the normal ±10% range. Sustained rich bias may indicate a developing fuelling issue.",
                severity    = FindingSeverity.LOW,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            else -> DiagnosticFinding(
                id          = "fuel_trim_normal_b$bank",
                title       = "Fuel trims normal ($bankLabel)",
                description = "Within the normal ±10% range.",
                severity    = FindingSeverity.INFO,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
        }
    }
    return RuleResult(findings, eligibleIds)
}

private fun fuelTrimBankDiffFinding(state: VehicleState, store: SampleStore): RuleResult {
    state.stftBank2Pct ?: return RuleResult.NONE  // single-bank vehicle
    val stft1Stats = store.stats("stft",  FUEL_TRIM_WINDOW_MS) ?: return RuleResult.NONE
    val stft2Stats = store.stats("stft2", FUEL_TRIM_WINDOW_MS) ?: return RuleResult.NONE
    if (stft1Stats.count < FUEL_TRIM_MIN_SAMPLES || stft2Stats.count < FUEL_TRIM_MIN_SAMPLES) return RuleResult.NONE
    val eligible = setOf("fuel_trim_bank_diff")
    val avgB1 = stft1Stats.avg + (store.stats("ltft",  FUEL_TRIM_WINDOW_MS)?.avg ?: 0f)
    val avgB2 = stft2Stats.avg + (store.stats("ltft2", FUEL_TRIM_WINDOW_MS)?.avg ?: 0f)
    val diff = kotlin.math.abs(avgB1 - avgB2)
    if (diff < FUEL_TRIM_BANK_DIFF_PCT) return RuleResult(emptyList(), eligible)
    val leanerBank = if (avgB1 > avgB2) "Bank 1" else "Bank 2"
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "fuel_trim_bank_diff",
            title       = "Bank-specific fuel trim imbalance",
            description = "$leanerBank is running notably leaner. Possible causes: bank-specific air leak, injector problem, or exhaust leak affecting one bank's O2 sensor.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf(
                "Avg combined Bank 1" to "${avgB1.toInt()}%",
                "Avg combined Bank 2" to "${avgB2.toInt()}%",
                "Difference"         to "${diff.toInt()} pp",
            ),
        )),
        eligible,
    )
}

private enum class TrimCondition { IDLE, CRUISE, ACCEL, OTHER }

private fun classifyTrimCondition(s: VehicleState, opStateOf: (VehicleState) -> OperatingState): TrimCondition {
    if (s.warmUpPhase != WarmUpPhase.WARMED_UP || s.isClosedLoop == false) return TrimCondition.OTHER
    return when (opStateOf(s)) {
        OperatingState.IDLE -> TrimCondition.IDLE
        OperatingState.CRUISE -> TrimCondition.CRUISE
        OperatingState.ACCELERATION -> TrimCondition.ACCEL
        else -> TrimCondition.OTHER
    }
}

private fun fuelTrimPatternFindings(
    state: VehicleState,
    recentStates: List<VehicleState>,
    opStateOf: (VehicleState) -> OperatingState,
    peakSeverityByBank: Map<Int, FindingSeverity> = emptyMap(),
): RuleResult {
    val cutoff = state.timestamp - FUEL_TRIM_PATTERN_WINDOW_MS
    val allStates = (recentStates + state).filter { it.timestamp >= cutoff }
    val banks = if (allStates.any { it.stftBank2Pct != null }) listOf(1, 2) else listOf(1)
    return banks.fold(RuleResult.NONE) { acc, bank ->
        acc + fuelTrimPatternFindingsForBank(bank, allStates, opStateOf, peakSeverityByBank[bank])
    }
}

private fun fuelTrimPatternFindingsForBank(
    bank: Int,
    allStates: List<VehicleState>,
    opStateOf: (VehicleState) -> OperatingState,
    bankPeakSeverity: FindingSeverity? = null,
): RuleResult {
    val points = allStates.mapNotNull { s ->
        val stft = if (bank == 1) s.stftBank1Pct else s.stftBank2Pct
        stft ?: return@mapNotNull null
        val ltft = if (bank == 1) s.ltftBank1Pct else s.ltftBank2Pct
        Pair(stft + (ltft ?: 0f), classifyTrimCondition(s, opStateOf))
    }

    val idleTrims   = points.filter { it.second == TrimCondition.IDLE   }.map { it.first }
    val cruiseTrims = points.filter { it.second == TrimCondition.CRUISE }.map { it.first }
    val accelTrims  = points.filter { it.second == TrimCondition.ACCEL  }.map { it.first }

    val avgIdle   = if (idleTrims.size   >= FUEL_TRIM_MIN_COND_SAMPLES) idleTrims.average().toFloat()   else null
    val avgCruise = if (cruiseTrims.size >= FUEL_TRIM_MIN_COND_SAMPLES) cruiseTrims.average().toFloat() else null
    val avgAccel  = if (accelTrims.size  >= FUEL_TRIM_MIN_COND_SAMPLES) accelTrims.average().toFloat()  else null

    val bankLabel = "Bank $bank"
    val findings    = mutableListOf<DiagnosticFinding>()
    val eligibleIds = mutableSetOf<String>()

    // When a severity finding at MEDIUM+ already covers this bank, cap pattern findings at LOW.
    // They still appear (root-cause specificity is valuable) but don't pile on severity.
    fun patternSev(default: FindingSeverity) =
        if (bankPeakSeverity != null && default.ordinal > FindingSeverity.LOW.ordinal) FindingSeverity.LOW
        else default

    // Vacuum leak: trims strongly positive at idle, improve significantly at cruise
    if (avgIdle != null && avgCruise != null) {
        eligibleIds += "vacuum_leak_pattern_b$bank"
        eligibleIds += "maf_underreporting_pattern_b$bank"
        eligibleIds += "rich_running_pattern_b$bank"
        val delta = avgIdle - avgCruise
        if (avgIdle >= FUEL_TRIM_WARN_PCT && delta >= FUEL_TRIM_VACUUM_LEAK_DELTA) {
            findings += DiagnosticFinding(
                id          = "vacuum_leak_pattern_b$bank",
                title       = "Vacuum leak pattern — $bankLabel",
                description = "Trim is high at idle but improves significantly at cruise — a classic manifold vacuum leak signature.",
                severity    = patternSev(FindingSeverity.MEDIUM),
                confidence  = FindingConfidence.MEDIUM,
                evidence    = mapOf(
                    "Avg trim at idle ($bankLabel)"   to "${avgIdle.toInt()}%",
                    "Avg trim at cruise ($bankLabel)" to "${avgCruise.toInt()}%",
                    "Delta"                          to "${delta.toInt()} pp",
                ),
            )
        }
    }

    // Fuel delivery issue: idle trim normal, but trims worsen under acceleration
    if (avgIdle != null && avgAccel != null) {
        eligibleIds += "fuel_delivery_pattern_b$bank"
        if (avgIdle < FUEL_TRIM_IDLE_NORMAL_PCT && avgAccel >= FUEL_TRIM_ACCEL_LEAN_PCT) {
            findings += DiagnosticFinding(
                id          = "fuel_delivery_pattern_b$bank",
                title       = "Possible fuel delivery issue — $bankLabel",
                description = "Trim is normal at idle but rises sharply under acceleration, suggesting insufficient fuel delivery on demand. Possible causes: weak fuel pump, clogged injector(s), or restricted fuel filter.",
                severity    = patternSev(FindingSeverity.MEDIUM),
                confidence  = FindingConfidence.MEDIUM,
                evidence    = mapOf(
                    "Avg trim at idle ($bankLabel)"         to "${avgIdle.toInt()}%",
                    "Avg trim at acceleration ($bankLabel)" to "${avgAccel.toInt()}%",
                ),
            )
        }
    }

    // MAF underreporting: positive across both idle and cruise (but not explained by vacuum leak)
    if (avgIdle != null && avgCruise != null) {
        val vacuumLeakFlagged = findings.any { it.id == "vacuum_leak_pattern_b$bank" }
        if (!vacuumLeakFlagged && avgIdle >= FUEL_TRIM_CROSS_COND_PCT && avgCruise >= FUEL_TRIM_CROSS_COND_PCT) {
            findings += DiagnosticFinding(
                id          = "maf_underreporting_pattern_b$bank",
                title       = "MAF / intake measurement issue — $bankLabel",
                description = "ECU is adding fuel across all conditions. Points to the air-measurement side: dirty or failing MAF sensor, small persistent air leak, or partially clogged injectors.",
                severity    = FindingSeverity.LOW,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = mapOf(
                    "Avg trim at idle ($bankLabel)"   to "${avgIdle.toInt()}%",
                    "Avg trim at cruise ($bankLabel)" to "${avgCruise.toInt()}%",
                ),
            )
        }

        // Rich running: negative across both conditions
        if (avgIdle <= -FUEL_TRIM_CROSS_COND_PCT && avgCruise <= -FUEL_TRIM_CROSS_COND_PCT) {
            findings += DiagnosticFinding(
                id          = "rich_running_pattern_b$bank",
                title       = "Rich running across conditions — $bankLabel",
                description = "ECU is removing fuel across all conditions. Possible causes: leaking injector(s), elevated fuel pressure, MAF over-reading, or excessive EVAP purge.",
                severity    = FindingSeverity.LOW,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = mapOf(
                    "Avg trim at idle ($bankLabel)"   to "${avgIdle.toInt()}%",
                    "Avg trim at cruise ($bankLabel)" to "${avgCruise.toInt()}%",
                ),
            )
        }
    }

    return RuleResult(findings, eligibleIds)
}

internal fun fuelTrimLimitations(
    state: VehicleState,
    store: SampleStore,
    recentStates: List<VehicleState>,
    opStateOf: (VehicleState) -> OperatingState,
): List<String> {
    val out = mutableListOf<String>()
    val stftCount = store.stats("stft", FUEL_TRIM_WINDOW_MS)?.count ?: 0
    if (stftCount < FUEL_TRIM_MIN_SAMPLES) out += "Insufficient fuel trim history (${stftCount} samples, need $FUEL_TRIM_MIN_SAMPLES)"
    val patternCutoff = state.timestamp - FUEL_TRIM_PATTERN_WINDOW_MS
    val recentInWindow = recentStates.filter { it.timestamp >= patternCutoff }
    val cruiseCount = recentInWindow.count { classifyTrimCondition(it, opStateOf) == TrimCondition.CRUISE }
    if (cruiseCount < FUEL_TRIM_MIN_COND_SAMPLES) out += "No steady-cruise window available yet for pattern analysis"
    val idleCount = recentInWindow.count { classifyTrimCondition(it, opStateOf) == TrimCondition.IDLE }
    if (idleCount < FUEL_TRIM_MIN_COND_SAMPLES) out += "Insufficient warm-idle data for idle pattern analysis"
    return out
}
