package com.obdvis.android.domain.health

import com.obdvis.android.domain.store.SampleStore
import kotlin.math.abs

internal const val IDLE_SPEED_KPH_MAX = 5f

/**
 * Stateless, rule-based interpreter that derives diagnostic findings from a [VehicleState].
 *
 * Rules are kept explicit and isolated so thresholds are easy to tune and
 * new rules can be added without touching existing ones.
 *
 * Time-based rules consume [SampleStore] rolling windows so they reflect true
 * elapsed time rather than snapshot counts. State-conditioned rules (idle RPM
 * stability, fuel-trim pattern detection) still use [recentStates] because they
 * need operating-state context that is only available in captured snapshots.
 *
 * Each rule function returns a [RuleResult] carrying both the findings it
 * produced and the set of finding IDs whose rule was eligible to evaluate this cycle
 * (i.e., all preconditions were met). The eligible set is used by [FindingStateManager]
 * to compute per-finding hit rates for the post-drive summary.
 */
object DiagnosticsInterpreter {
    private const val IDLE_RPM_MAX          = 1600f
    private const val IDLE_THROTTLE_MAX     = 12f
    private const val ACCEL_THROTTLE_MIN    = 40f
    private const val CRUISE_SPEED_MIN      = 10f
    private const val CRUISE_THROTTLE_MAX   = 50f
    private const val DECEL_THROTTLE_MAX    = 5f
    private const val DECEL_SPEED_MIN       = 10f
    private const val SPEED_TREND_WINDOW_MS       = 5_000L
    private const val SPEED_TREND_MIN_SAMPLES     = 3
    private const val SPEED_TREND_MIN_COVERAGE_MS = 2_000L
    private const val MIN_TREND_RATE_KPH_PER_SEC  = 0.5f
    private const val MIN_TREND_CHANGE_KPH    = 2f

    fun interpret(
        state: VehicleState,
        store: SampleStore,
        recentStates: List<VehicleState> = emptyList(),
    ): DiagnosticSummary {
        val speedTrend = sustainedSpeedTrend(store)
        val currentOperatingState = detectOperatingState(
            state = state,
            speedIsDecreasing = speedTrend == OperatingState.DECELERATION,
        )
        val opStateCache: Map<VehicleState, OperatingState> =
            recentStates.associateWith { detectOperatingState(it, speedIsDecreasing = false) }
        val opStateOf: (VehicleState) -> OperatingState = { s ->
            if (s === state) currentOperatingState
            else opStateCache.getOrElse(s) { detectOperatingState(s, speedIsDecreasing = false) }
        }

        if (!hasMinimumData(state)) {
            val dtcs = dtcFinding(state)
            return DiagnosticSummary(
                timestamp        = state.timestamp,
                operatingState   = OperatingState.UNKNOWN,
                vehicleState     = state,
                findings         = listOf(insufficientDataFinding()) + dtcs.findings,
                eligibleFindingIds = dtcs.eligibleIds + "insufficient_data",
                dataLimitations  = buildDataLimitations(state, store, recentStates, opStateOf),
                windowContext    = buildWindowContext(store, recentStates, opStateOf),
            )
        }

        val operatingState = currentOperatingState
        val results = buildList {
            add(temperatureFinding(state))
            add(stuckThermostatFinding(state, recentStates))
            add(oilTempFinding(state))
            add(operatingStateFinding(operatingState, state))
            add(idleRpmFinding(operatingState, state, recentStates, opStateOf))
            add(fuelTrimFinding(state, store, recentStates, opStateOf))
            add(o2Finding(state, store))
            add(timingFinding(operatingState, state, recentStates, opStateOf))
            add(fuelRateFinding(operatingState, state, store))
            add(chargingFinding(state, store))
            add(voltageDropFinding(state, store))
            add(milRuntimeFinding(state))
            add(fuelLoopFinding(state))
            add(egrErrorFinding(state))
            add(evapFinding(state, store))
            add(monitorReadinessFinding(state))
            add(dtcFinding(state))
        }

        return DiagnosticSummary(
            timestamp           = state.timestamp,
            operatingState      = if (state.electricDrive) {
                speedTrend ?: OperatingState.CRUISE
            } else operatingState,
            vehicleState        = state,
            findings            = results.flatMap { it.findings },
            eligibleFindingIds  = results.flatMapTo(mutableSetOf("insufficient_data")) { it.eligibleIds },
            dataLimitations     = buildDataLimitations(state, store, recentStates, opStateOf),
            windowContext       = buildWindowContext(store, recentStates, opStateOf),
        )
    }

    // ── Operating state detection ──────────────────────────────────────────

    private fun detectOperatingState(
        state: VehicleState,
        speedIsDecreasing: Boolean,
    ): OperatingState {
        val rpm = state.rpm ?: return OperatingState.UNKNOWN
        if (!state.engineOn) return OperatingState.UNKNOWN

        val speed = state.speedKph ?: return OperatingState.UNKNOWN
        val throttle = state.throttlePct ?: return OperatingState.UNKNOWN

        if (speed <= IDLE_SPEED_KPH_MAX && rpm <= IDLE_RPM_MAX && throttle <= IDLE_THROTTLE_MAX) {
            return OperatingState.IDLE
        }

        if (throttle >= ACCEL_THROTTLE_MIN) return OperatingState.ACCELERATION

        if (speedIsDecreasing && throttle <= DECEL_THROTTLE_MAX && speed >= DECEL_SPEED_MIN) {
            return OperatingState.DECELERATION
        }

        if (speed >= CRUISE_SPEED_MIN && throttle <= CRUISE_THROTTLE_MAX) return OperatingState.CRUISE

        return OperatingState.UNKNOWN
    }

    /**
     * Uses a least-squares speed slope so one quantized or noisy PID 0x0D reading does not
     * turn low-throttle cruising into deceleration. Both a minimum rate and a minimum total
     * drop are required over a sufficiently covered window.
     */
    private fun sustainedSpeedTrend(store: SampleStore): OperatingState? {
        val samples = store.window("speed", SPEED_TREND_WINDOW_MS)
            .sortedBy { it.timestampMs }
        if (samples.size < SPEED_TREND_MIN_SAMPLES) return null

        val firstTimestamp = samples.first().timestampMs
        val coverageMs = samples.last().timestampMs - firstTimestamp
        if (coverageMs < SPEED_TREND_MIN_COVERAGE_MS) return null

        // Verify that the net trend continues at the end of the window.
        val latest = samples.last()
        val recent = samples.filter { latest.timestampMs - it.timestampMs <= SPEED_TREND_MIN_COVERAGE_MS }
        val netChange = latest.value - samples.first().value
        if (abs(netChange) < MIN_TREND_CHANGE_KPH) return null
        val direction = if (netChange > 0f) 1f else -1f
        if ((latest.value - recent.first().value) * direction <= 0f ||
            recent.any { (latest.value - it.value) * direction < 0f }) return null
        if (samples.zipWithNext().count { (a, b) -> (b.value - a.value) * direction > 0f } < 2) return null

        val timesSec = samples.map { (it.timestampMs - firstTimestamp) / 1_000f }
        val meanTime = timesSec.average().toFloat()
        val meanSpeed = samples.map { it.value }.average().toFloat()
        var covariance = 0f
        var timeVariance = 0f
        samples.indices.forEach { index ->
            val timeDelta = timesSec[index] - meanTime
            covariance += timeDelta * (samples[index].value - meanSpeed)
            timeVariance += timeDelta * timeDelta
        }
        if (timeVariance == 0f) return null

        val rateKphPerSec = covariance / timeVariance
        val directedRate = rateKphPerSec * direction
        if (directedRate < MIN_TREND_RATE_KPH_PER_SEC ||
            directedRate * (coverageMs / 1_000f) < MIN_TREND_CHANGE_KPH) return null
        return if (direction > 0f) OperatingState.ACCELERATION else OperatingState.DECELERATION
    }

    private fun operatingStateFinding(
        opState: OperatingState,
        state: VehicleState,
    ): RuleResult {
        val eligible = setOf(
            "idle_state", "cruise_state",
            "acceleration_state", "deceleration_state",
        )
        val evidence = buildEvidenceMap(state)
        val finding = when (opState) {
            OperatingState.IDLE -> DiagnosticFinding(
                id          = "idle_state",
                title       = "At idle",
                description = "Vehicle is at idle. Sensor readings look consistent with normal idle conditions.",
                severity    = FindingSeverity.INFO,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            OperatingState.CRUISE -> DiagnosticFinding(
                id          = "cruise_state",
                title       = "Steady cruise",
                description = "Vehicle appears to be in steady-state cruise. Good conditions for evaluating baseline sensor values.",
                severity    = FindingSeverity.INFO,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            OperatingState.ACCELERATION -> DiagnosticFinding(
                id          = "acceleration_state",
                title       = "Under acceleration",
                description = "Vehicle is under active acceleration. Load and fuel demand are elevated — this is expected.",
                severity    = FindingSeverity.INFO,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            OperatingState.DECELERATION -> DiagnosticFinding(
                id          = "deceleration_state",
                title       = "Decelerating",
                description = "Vehicle is decelerating with low throttle. Fuel cut may be active.",
                severity    = FindingSeverity.INFO,
                confidence  = FindingConfidence.MEDIUM,
                evidence    = evidence,
            )
            OperatingState.UNKNOWN -> return RuleResult.NONE
        }
        return RuleResult(listOf(finding), eligible)
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private fun hasMinimumData(state: VehicleState): Boolean =
        state.rpm != null || state.coolantTempC != null

    private fun buildDataLimitations(
        state: VehicleState,
        store: SampleStore,
        recentStates: List<VehicleState>,
        opStateOf: (VehicleState) -> OperatingState,
    ): List<String> {
        val out = mutableListOf<String>()
        if (state.rpm == null)           out += "RPM signal not fresh"
        if (state.coolantTempC == null)  out += "Coolant temperature not fresh"
        if (state.stftBank1Pct == null)  out += "Fuel trim data not available"
        else if (state.stftBank2Pct == null) out += "Bank 2 fuel trims not supported by this vehicle"
        if (state.o2Bank1Sensor1V == null && state.commandedLambda == null &&
            state.afrBank1Sensor1Lambda == null && state.afrCurBank1Sensor1Lambda == null) out += "Upstream O2 / lambda signal not available"
        out += fuelTrimLimitations(state, store, recentStates, opStateOf)
        return out
    }

    private fun buildWindowContext(
        store: SampleStore,
        recentStates: List<VehicleState>,
        opStateOf: (VehicleState) -> OperatingState,
    ): DiagnosticWindowContext {
        val windowMs = SampleStore.WINDOW_30S
        val windowSec = (windowMs / 1000).toInt()
        val observedStates = recentStates
            .map { opStateOf(it).label }
            .toSet()
        return DiagnosticWindowContext(
            windowSeconds            = windowSec,
            rpm                      = store.stats("rpm",      windowMs),
            speed                    = store.stats("speed",    windowMs),
            coolant                  = store.stats("coolant",  windowMs),
            stftBank1                = store.stats("stft",     windowMs),
            ltftBank1                = store.stats("ltft",     windowMs),
            stftBank2                = store.stats("stft2",    windowMs),
            ltftBank2                = store.stats("ltft2",    windowMs),
            mafGps                   = store.stats("maf",      windowMs),
            o2Upstream               = store.stats("o2_b1s1",  windowMs),
            afrUpstream              = store.stats("afr_b1s1", windowMs) ?: store.stats("afr_i_b1s1", windowMs),
            o2Downstream             = store.stats("o2_b1s2",  windowMs),
            throttle                 = store.stats("throttle", windowMs),
            engineLoad               = store.stats("load",     windowMs),
            operatingStatesObserved  = observedStates,
        )
    }

    private fun buildEvidenceMap(state: VehicleState): Map<String, String> = buildMap {
        state.rpm?.let         { put("RPM",      "${it.toInt()} rpm") }
        state.speedKph?.let    { put("Speed",    "${it.toInt()} km/h") }
        state.throttlePct?.let { put("Throttle", "${it.toInt()}%") }
        state.engineLoadPct?.let { put("Load",   "${it.toInt()}%") }
    }

    private fun insufficientDataFinding() = DiagnosticFinding(
        id          = "insufficient_data",
        title       = "No sensor data available",
        description = "Not enough sensor data is available to derive a meaningful diagnosis. " +
                      "Connect to a vehicle and allow a few seconds for readings to populate.",
        severity    = FindingSeverity.INFO,
        confidence  = FindingConfidence.LOW,
    )
}
