package com.obdvis.android.domain.health

import com.obdvis.android.domain.health.WarmUpPhase.Companion.WARM_COOLANT_C
import com.obdvis.android.domain.store.SampleStore
import java.util.Locale

private const val WARM_OL_WARN_SEC      = 60f   // engine warm but still OL for this long → flag it
private const val FUEL_RATE_IDLE_HIGH    = 2.5f  // L/h at idle above this → rich/injector concern
private const val FUEL_RATE_CRUISE_HIGH  = 12f   // L/h at cruise above this → unusually high
private const val FUEL_RATE_WINDOW_MS    = 30_000L
private const val FUEL_RATE_MIN_SAMPLES  = 3

internal fun fuelLoopFinding(state: VehicleState): RuleResult {
    if (!state.engineOn) return RuleResult.NONE
    val raw = state.fuelSystemStatusRaw ?: return RuleResult.NONE
    val status = raw.toInt()
    val eligible = mutableSetOf("fuel_loop_fault", "fuel_loop_cl_fault", "fuel_loop_open_load")
    if (state.coolantTempC != null || status and 0x01 == 0) eligible += "fuel_loop_warm_ol"

    if (state.isOpenLoopFault) return RuleResult(
        listOf(DiagnosticFinding(
            id          = "fuel_loop_fault",
            title       = "Fuel system open loop — fault detected",
            description = "The ECU reports open-loop operation due to a system failure. The engine is not using O2 sensor " +
                          "feedback to correct fuelling. This typically sets a fault code — check the DTCs tab.",
            severity    = FindingSeverity.HIGH,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Fuel system status" to "0x${status.toString(16).uppercase()} (open loop, fault)"),
        )),
        eligible,
    )

    if (state.isClosedLoopFault) return RuleResult(
        listOf(DiagnosticFinding(
            id          = "fuel_loop_cl_fault",
            title       = "Closed loop fuel control has a fault",
            description = "The ECU is running closed loop but reports a problem with the O2 feedback system. " +
                          "Fuelling corrections may be inaccurate. Check O2 sensor readings and DTCs.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Fuel system status" to "0x${status.toString(16).uppercase()} (closed loop, fault)"),
        )),
        eligible,
    )

    val engineWarm = (state.coolantTempC ?: 0f) >= WARM_COOLANT_C
    val openLoopCold = status and 0x01 != 0
    val openLoopLoad = status and 0x04 != 0

    if (engineWarm && openLoopCold) return RuleResult(
        listOf(DiagnosticFinding(
            id          = "fuel_loop_warm_ol",
            title       = "Open loop despite warm engine",
            description = "ECU reports open loop (insufficient temperature) despite a warm coolant reading. May indicate a faulty coolant temp sensor, stuck thermostat, or ECU calibration issue.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf(
                "Fuel system status" to "open loop (cold)",
                "Coolant temp"       to "${state.coolantTempC?.toInt()}°C",
            ),
        )),
        eligible,
    )

    if (openLoopLoad) return RuleResult(
        listOf(DiagnosticFinding(
            id          = "fuel_loop_open_load",
            title       = "Fuel system in open loop",
            description = "The ECU is running open loop due to high engine load or active fuel cut. " +
                          "This is normal during wide-open throttle or engine braking and will revert to closed loop automatically.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Fuel system status" to "open loop (load/decel)"),
        )),
        eligible,
    )

    return RuleResult(emptyList(), eligible)
}

internal fun fuelRateFinding(opState: OperatingState, state: VehicleState, store: SampleStore): RuleResult {
    if (!state.engineOn) return RuleResult.NONE
    val rateStats = store.stats("fuel_rate", FUEL_RATE_WINDOW_MS) ?: return RuleResult.NONE
    if (rateStats.count < FUEL_RATE_MIN_SAMPLES) return RuleResult.NONE
    val eligible = when {
        opState == OperatingState.IDLE && state.warmUpPhase == WarmUpPhase.WARMED_UP -> setOf("fuel_rate_idle_high")
        opState == OperatingState.CRUISE && (state.coolantTempC ?: 0f) >= COLD_COOLANT_C -> setOf("fuel_rate_cruise_high")
        else -> return RuleResult.NONE
    }
    val avg = rateStats.avg
    val windowSec = (FUEL_RATE_WINDOW_MS / 1000).toInt()
    val finding = when {
        opState == OperatingState.IDLE && avg > FUEL_RATE_IDLE_HIGH -> DiagnosticFinding(
            id          = "fuel_rate_idle_high",
            title       = "High fuel consumption at idle",
            description = "Above the typical 1–2 L/h at idle. May indicate a leaking injector, rich fuel trim, or elevated idle RPM.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf(
                "Avg fuel rate" to "${String.format(Locale.ROOT, "%.1f", avg)} L/h",
                "Samples"       to "${rateStats.count} over ${windowSec}s",
            ),
        )
        opState == OperatingState.CRUISE && avg > FUEL_RATE_CRUISE_HIGH -> DiagnosticFinding(
            id          = "fuel_rate_cruise_high",
            title       = "High fuel consumption at cruise",
            description = "Unusually high for steady-state driving — investigate alongside fuel trims.",
            severity    = FindingSeverity.LOW,
            confidence  = FindingConfidence.LOW,
            evidence    = mapOf(
                "Avg fuel rate" to "${String.format(Locale.ROOT, "%.1f", avg)} L/h",
                "Samples"       to "${rateStats.count} over ${windowSec}s",
            ),
        )
        else -> return RuleResult(emptyList(), eligible)
    }
    return RuleResult(listOf(finding), eligible)
}
