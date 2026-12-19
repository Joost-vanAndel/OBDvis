package com.obdvis.android.domain.polling

import com.obdvis.android.domain.model.PidDefinition
import kotlin.math.max

data class SensorLink(
    val pid: PidDefinition,
    val supported: Boolean?,
    val ageMs: Long?,
    val failures: Long,
    val retryMs: Long,
)

data class LinkSnapshot(
    val uptimeMs: Long,
    val discovery: String,
    val sensors: List<SensorLink>,
    val medianMs: Double?,
    val worstMs: Long?,
    val failures: Long,
    val transportErrors: Long,
    val rateHz: Float,
)

/** One instance per session. Polling only updates counters. Sorting happens when the panel is open. */
class ConnectionDiagnostics(private val nowMs: () -> Long) {
    private val start = nowMs()
    private var discovery = "Discovering sensors"
    private var advertised: Set<String>? = null
    private val lastSuccess = mutableMapOf<String, Long>()
    private val failures = mutableMapOf<String, Long>()
    private val retries = mutableMapOf<String, Long>()
    private var transportErrors = 0L
    private val latencies = ArrayDeque<Long>()

    @Synchronized
    internal fun discovered(ids: Set<String>?, demo: Boolean = false) {
        advertised = ids
        discovery = when {
            demo -> "Simulated adapter"
            ids == null -> "No support bitmap · probing selected sensors"
            else -> "${ids.size} registered sensors advertised by ECU"
        }
    }

    @Synchronized
    internal fun success(id: String, latencyMs: Long) {
        lastSuccess[id] = nowMs()
        retries.remove(id)
        if (id == "obd_voltage") return
        if (latencies.size >= 100) latencies.removeFirst()
        latencies.addLast(latencyMs)
    }

    @Synchronized
    internal fun failure(id: String, retryAtMs: Long = 0, transport: Boolean = false) {
        failures[id] = (failures[id] ?: 0) + 1
        retries[id] = retryAtMs
        if (transport) transportErrors++
    }

    @Synchronized
    internal fun snapshot(selected: List<PidDefinition>, rateHz: Float): LinkSnapshot {
        val now = nowMs()
        val sorted = latencies.sorted()
        val n = sorted.size
        val rows = selected.map { pid ->
            SensorLink(pid, if (pid.hex == null) null else advertised?.contains(pid.id),
                lastSuccess[pid.id]?.let { now - it }, failures[pid.id] ?: 0,
                max(0L, (retries[pid.id] ?: 0) - now))
        }
        return LinkSnapshot(now - start, discovery, rows,
            if (n == 0) null else (sorted[(n - 1) / 2] + sorted[n / 2]) / 2.0,
            sorted.lastOrNull(), failures.values.sum(), transportErrors, rateHz)
    }
}
