package com.obdvis.android.domain.health

import com.obdvis.android.domain.store.SampleStore

private const val CHARGING_VOLTAGE_LOW         = 13.0f // system voltage below this while running → possible charging issue
private const val CHARGING_VOLTAGE_WINDOW_MS   = 30_000L
private const val CHARGING_VOLTAGE_MIN_SAMPLES = 3
private const val VOLTAGE_DROP_WARN_V          = 0.5f  // OBD port vs ECU supply drop above this → wiring concern
private const val VOLTAGE_DROP_HIGH_V          = 1.0f  // above this → likely fault
private const val VOLTAGE_DROP_WINDOW_MS       = 30_000L
private const val VOLTAGE_DROP_MIN_SAMPLES     = 3

internal fun chargingFinding(state: VehicleState, store: SampleStore): RuleResult {
    if (!state.engineOn) return RuleResult.NONE
    val stats = store.stats("obd_voltage", CHARGING_VOLTAGE_WINDOW_MS)
        ?: store.stats("ecu_voltage", CHARGING_VOLTAGE_WINDOW_MS)
        ?: return RuleResult.NONE
    if (stats.count < CHARGING_VOLTAGE_MIN_SAMPLES) return RuleResult.NONE
    val eligible = setOf("charging_voltage_low")
    if (stats.avg >= CHARGING_VOLTAGE_LOW) return RuleResult(emptyList(), eligible)
    val windowSec = (CHARGING_VOLTAGE_WINDOW_MS / 1000).toInt()
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "charging_voltage_low",
            title       = "Possible charging issue",
            description = "Low while the engine is running — may indicate a charging system issue (alternator or DC-DC converter on hybrids). A healthy system reads 13.5–14.8V under load.",
            severity    = FindingSeverity.MEDIUM,
            confidence  = FindingConfidence.MEDIUM,
            evidence    = mapOf(
                "Avg system voltage" to "${"%.1f".format(stats.avg)}V",
                "Samples"            to "${stats.count} over ${windowSec}s",
            ),
        )),
        eligible,
    )
}

internal fun voltageDropFinding(state: VehicleState, store: SampleStore): RuleResult {
    val obdStats = store.stats("obd_voltage", VOLTAGE_DROP_WINDOW_MS) ?: return RuleResult.NONE
    val ecuStats = store.stats("ecu_voltage", VOLTAGE_DROP_WINDOW_MS) ?: return RuleResult.NONE
    if (obdStats.count < VOLTAGE_DROP_MIN_SAMPLES || ecuStats.count < VOLTAGE_DROP_MIN_SAMPLES) return RuleResult.NONE
    val eligible = setOf("voltage_drop_ecu")
    val drop = obdStats.avg - ecuStats.avg
    if (drop < VOLTAGE_DROP_WARN_V) return RuleResult(emptyList(), eligible)
    val (severity, confidence) = if (drop >= VOLTAGE_DROP_HIGH_V)
        FindingSeverity.HIGH   to FindingConfidence.HIGH
    else
        FindingSeverity.MEDIUM to FindingConfidence.MEDIUM
    val windowSec = (VOLTAGE_DROP_WINDOW_MS / 1000).toInt()
    return RuleResult(
        listOf(DiagnosticFinding(
            id          = "voltage_drop_ecu",
            title       = "Voltage drop to ECU",
            description = "Resistance in the wiring between the battery and ECU — possibly a corroded connector, marginal fuse, or failing ground.",
            severity    = severity,
            confidence  = confidence,
            evidence    = mapOf(
                "Avg OBD port voltage"   to "${"%.2f".format(obdStats.avg)}V",
                "Avg ECU supply voltage" to "${"%.2f".format(ecuStats.avg)}V",
                "Avg drop"               to "${"%.2f".format(drop)}V",
                "Samples"                to "OBD: ${obdStats.count}, ECU: ${ecuStats.count} over ${windowSec}s",
            ),
        )),
        eligible,
    )
}
