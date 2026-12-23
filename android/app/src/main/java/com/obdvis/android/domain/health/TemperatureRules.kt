package com.obdvis.android.domain.health

import com.obdvis.android.domain.health.WarmUpPhase.Companion.WARM_COOLANT_C

internal const val COLD_COOLANT_C        = 40f   // below → engine cold
private const val HOT_COOLANT_C         = 105f  // above → overheating warning
private const val OIL_TEMP_COLD_C       = 60f   // below this + high RPM → oil not yet at operating temp
private const val OIL_TEMP_HOT_C        = 140f  // above this → oil overheating
private const val OIL_HIGH_RPM          = 3000f // threshold for "high RPM" in cold-oil check
private const val THERMOSTAT_WARMUP_SEC        = 600f  // engine must have run this long before flagging
private const val THERMOSTAT_STUCK_OPEN_C      = 70f   // coolant below this after warm-up → possible stuck-open thermostat
private const val THERMOSTAT_AMBIENT_COLD_C    = -10f  // below this ambient, reduce confidence on thermostat finding

internal fun temperatureFinding(state: VehicleState): RuleResult {
    val coolant = state.coolantTempC ?: return RuleResult.NONE
    val eligible = setOf("engine_overheating", "engine_cold", "engine_warming", "engine_warm")
    val finding = when {
        coolant >= HOT_COOLANT_C -> DiagnosticFinding(
            id          = "engine_overheating",
            title       = "Engine overheating",
            description = "Above the safe operating limit. Stop as soon as it is safe — continuing to drive risks severe engine damage.",
            severity    = FindingSeverity.HIGH,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Coolant temp" to "${coolant.toInt()}°C"),
        )
        coolant < COLD_COOLANT_C -> DiagnosticFinding(
            id          = "engine_cold",
            title       = "Engine warming up",
            description = "Normal shortly after a cold start. Avoid high loads until the engine reaches operating temperature.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Coolant temp" to "${coolant.toInt()}°C"),
        )
        coolant < WARM_COOLANT_C -> DiagnosticFinding(
            id          = "engine_warming",
            title       = "Engine still warming",
            description = "Engine is approaching normal operating temperature.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Coolant temp" to "${coolant.toInt()}°C"),
        )
        else -> DiagnosticFinding(
            id          = "engine_warm",
            title       = "Engine at operating temperature",
            description = "Temperature within normal operating range.",
            severity    = FindingSeverity.INFO,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Coolant temp" to "${coolant.toInt()}°C"),
        )
    }
    return RuleResult(listOf(finding), eligible)
}

internal fun stuckThermostatFinding(
    state: VehicleState,
    recentStates: List<VehicleState>,
): RuleResult {
    val runTimeSec = state.engineRunTimeSec ?: return RuleResult.NONE
    val coolant    = state.coolantTempC     ?: return RuleResult.NONE
    if (runTimeSec < THERMOSTAT_WARMUP_SEC) return RuleResult.NONE
    val eligible = setOf("thermostat_stuck_open")
    if (coolant >= THERMOSTAT_STUCK_OPEN_C) return RuleResult(emptyList(), eligible)
    // Intermittent engine operation can explain slow warm-up regardless of drivetrain.
    if (recentStates.any { it.rpm == 0f && (it.speedKph ?: 0f) >= IDLE_SPEED_KPH_MAX }) return RuleResult.NONE
    val ambient    = state.ambientTempC
    val coldAmbient = ambient != null && ambient < THERMOSTAT_AMBIENT_COLD_C
    val description = buildString {
        append("Engine has been running for ${(runTimeSec / 60).toInt()} minutes but coolant temperature has not reached normal operating range. ")
        append("A stuck-open thermostat prevents the engine from warming up, causing poor fuel economy, higher emissions, and accelerated wear. ")
        append("A failed coolant temperature sensor reporting falsely low values is an alternative cause.")
        if (coldAmbient) append(" Cold ambient conditions (${ambient!!.toInt()}°C) slow warmup — a true stuck-thermostat fault remains possible, but confidence is reduced.")
    }
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "thermostat_stuck_open",
            title       = "Thermostat may be stuck open",
            description = description,
            severity    = FindingSeverity.MEDIUM,
            confidence  = if (coldAmbient) FindingConfidence.LOW else FindingConfidence.MEDIUM,
            evidence    = buildMap {
                put("Coolant temp", "${coolant.toInt()}°C")
                put("Run time",     "${(runTimeSec / 60).toInt()} min")
                ambient?.let { put("Ambient temp", "${it.toInt()}°C") }
            },
        )),
        eligible,
    )
}

internal fun oilTempFinding(state: VehicleState): RuleResult {
    val oil = state.oilTempC ?: return RuleResult.NONE
    val rpm = state.rpm
    val eligible = buildSet {
        add("oil_overheating")
        if (rpm != null || oil >= OIL_TEMP_COLD_C) add("oil_cold_high_rpm")
    }
    val finding = when {
        oil >= OIL_TEMP_HOT_C -> DiagnosticFinding(
            id          = "oil_overheating",
            title       = "Oil temperature high",
            description = "Exceeds safe operating limits. High oil temperature degrades lubrication and risks engine damage — reduce load and check the cooling system.",
            severity    = FindingSeverity.HIGH,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Oil temp" to "${oil.toInt()}°C"),
        )
        oil < OIL_TEMP_COLD_C && rpm != null && rpm > OIL_HIGH_RPM -> DiagnosticFinding(
            id          = "oil_cold_high_rpm",
            title       = "High RPM with cold oil",
            description = "Cold oil is thicker and provides less lubrication at high RPM. Allow the engine to warm up before driving hard.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.HIGH,
            evidence    = mapOf("Oil temp" to "${oil.toInt()}°C", "RPM" to "${rpm.toInt()}"),
        )
        else -> return RuleResult(emptyList(), eligible)
    }
    return RuleResult(listOf(finding), eligible)
}
