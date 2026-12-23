package com.obdvis.android.domain.health

import com.obdvis.android.domain.store.SampleStore
import kotlin.math.abs

private const val MIL_RUNTIME_WARN_MIN  = 30f   // MIL on for this long → surface it
private const val DIST_SINCE_CLEAR_KM   = 50f   // below this → monitors may be incomplete (fallback when 0x01 unavailable)
private const val EGR_COMMANDED_MIN_PCT = 5f    // ignore EGR error below this commanded value
private const val EGR_ERROR_WARN_PCT    = 25f   // EGR error above this → valve not following commands
private const val EVAP_PURGE_MIN_PCT    = 10f   // purge must be active before checking pressure
private const val EVAP_LEAK_PRESSURE_PA = -250f // less negative than this during active purge → possible leak
private const val EVAP_WINDOW_MS        = 30_000L
private const val EVAP_MIN_SAMPLES      = 3

internal fun dtcFinding(state: VehicleState): RuleResult {
    if (!state.storedDtcsValid) return RuleResult.NONE
    val eligible = setOf(DiagnosticFindingIds.DTC_PRESENT)
    if (state.activeDtcs.isEmpty()) return RuleResult(emptyList(), eligible)
    val evidence = state.activeDtcs.associateWith(DtcInfo::genericExplanation)
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = DiagnosticFindingIds.DTC_PRESENT,
            title       = "Fault codes present",
            description = "These may indicate current or intermittent faults. Use the DTCs tab to read and clear them.",
            severity    = FindingSeverity.HIGH,
            confidence  = FindingConfidence.HIGH,
            evidence    = evidence,
        )),
        eligible,
    )
}

internal fun milRuntimeFinding(state: VehicleState): RuleResult {
    val milMin = state.milRunTimeMin ?: return RuleResult.NONE
    val eligible = setOf("mil_runtime")
    if (milMin < MIL_RUNTIME_WARN_MIN) return RuleResult(emptyList(), eligible)
    val hours = (milMin / 60).toInt()
    val display = if (hours >= 1) "${hours}h ${(milMin.toInt() % 60)}m" else "${milMin.toInt()}m"
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "mil_runtime",
            title       = "Check engine light has been on for $display",
            description = "Check the DTCs tab for stored fault codes. Long MIL run-times increase the risk of secondary damage.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("MIL runtime" to display),
        )),
        eligible,
    )
}

internal fun egrErrorFinding(state: VehicleState): RuleResult {
    // EGR feedback is only meaningful while exhaust gas is flowing. Hybrid vehicles can
    // keep reporting the last commanded/error values while driving with the engine off.
    if (!state.engineOn) return RuleResult.NONE
    val commanded = state.egrPct ?: return RuleResult.NONE
    val error = state.egrErrorPct ?: return RuleResult.NONE
    if (commanded < EGR_COMMANDED_MIN_PCT) return RuleResult.NONE
    val eligible = setOf("egr_error_high")
    if (kotlin.math.abs(error) < EGR_ERROR_WARN_PCT) return RuleResult(emptyList(), eligible)
    val direction = if (error > 0) "flowing more than commanded" else "flowing less than commanded"
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "egr_error_high",
            title       = "EGR valve not following commands",
            description = "The valve is $direction. May indicate a stuck or clogged EGR valve, faulty position sensor, or carbon build-up in the EGR passage.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf(
                "Commanded EGR" to "${commanded.toInt()}%",
                "EGR error"     to "${error.toInt()}%",
            ),
        )),
        eligible,
    )
}

internal fun evapFinding(state: VehicleState, store: SampleStore): RuleResult {
    val purgeStats    = store.stats("evap_purge",    EVAP_WINDOW_MS) ?: return RuleResult.NONE
    val pressureStats = store.stats("evap_pressure", EVAP_WINDOW_MS) ?: return RuleResult.NONE
    if (purgeStats.count < EVAP_MIN_SAMPLES || pressureStats.count < EVAP_MIN_SAMPLES) return RuleResult.NONE
    if (purgeStats.avg < EVAP_PURGE_MIN_PCT) return RuleResult.NONE
    val eligible = setOf("evap_leak_possible")
    if (pressureStats.avg <= EVAP_LEAK_PRESSURE_PA) return RuleResult(emptyList(), eligible)
    val windowSec = (EVAP_WINDOW_MS / 1000).toInt()
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "evap_leak_possible",
            title       = "Possible evap system leak",
            description = "System not holding vacuum while purging. Possible causes: loose fuel cap, cracked evap hose, or faulty purge/vent valve.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.LOW,
            evidence    = mapOf(
                "Avg evap purge"    to "${purgeStats.avg.toInt()}%",
                "Avg evap pressure" to "${pressureStats.avg.toInt()} Pa",
                "Samples"           to "${purgeStats.count} over ${windowSec}s",
            ),
        )),
        eligible,
    )
}

internal fun monitorReadinessFinding(state: VehicleState): RuleResult {
    val statuses = state.monitorStatuses
        ?: return distSinceClearedFinding(state) // PID 0x01 not available
    val eligible = setOf("monitors_incomplete")
    val incomplete = statuses.filter { it.state == MonitorReadinessState.INCOMPLETE }
    if (incomplete.isEmpty()) return RuleResult(emptyList(), eligible)
    val names = incomplete.joinToString(", ") { it.name }
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "monitors_incomplete",
            title       = "${incomplete.size} readiness monitor(s) incomplete",
            description = "Monitors complete after sufficient mixed driving following a code clear. An emissions test will fail while any supported monitor is incomplete.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Incomplete" to names),
        )),
        eligible,
    )
}

private fun distSinceClearedFinding(state: VehicleState): RuleResult {
    val dist = state.distSinceCodesClearedKm ?: return RuleResult.NONE
    val eligible = setOf("monitors_incomplete")
    if (dist >= DIST_SINCE_CLEAR_KM) return RuleResult(emptyList(), eligible)
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "monitors_incomplete",
            title       = "Readiness monitors may be incomplete",
            description = "Readiness monitors typically need 50–100 km of mixed driving to complete. Diagnostics and emissions test results may be unreliable until then.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf("Distance since clear" to "${dist.toInt()} km"),
        )),
        eligible,
    )
}
