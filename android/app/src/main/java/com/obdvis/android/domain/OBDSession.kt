package com.obdvis.android.domain

import android.util.Log
import android.os.SystemClock
import com.obdvis.android.domain.polling.ConnectionDiagnostics
import com.obdvis.android.data.bluetooth.BluetoothSocketStream
import com.obdvis.android.data.obd.DtcParser
import com.obdvis.android.data.obd.ElmCommandSender
import com.obdvis.android.domain.health.DtcReadResult
import com.obdvis.android.domain.health.DtcStatus
import com.obdvis.android.data.obd.ElmInitializer
import com.obdvis.android.data.obd.ObdResponseParser
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.polling.PriorityPollScheduler
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Manages an ELM327 OBD session on [stream].
 *
 * [enabledPids] and [weightFn] are called each polling cycle so sensor set changes
 * take effect immediately without restarting the session.
 */
class OBDSession(
    private val stream: BluetoothSocketStream,
    private val enabledPids: () -> List<PidDefinition>,
    private val weightFn: () -> (String) -> Float,
    private val liveWeightFn: () -> ((String) -> Float)?,
) : Session {
    constructor(
        stream: BluetoothSocketStream,
        enabledPids: () -> List<PidDefinition>,
        weightFn: () -> (String) -> Float,
    ) : this(stream, enabledPids, weightFn, { null })

    override val diagnostics = ConnectionDiagnostics(SystemClock::elapsedRealtime)
    private val sender = ElmCommandSender(stream)
    private val parser = ObdResponseParser()
    // Serializes all ELM327 send/receive calls so the polling loop and one-shot
    // commands (readDtcs, clearDtcs, pollSnapshot) never interleave on the same socket.
    private val mutex = Mutex()
    // Set once during readings() initialisation; used by pollSnapshot().
    @Volatile private var supportedPids: List<PidDefinition> = emptyList()

    /**
     * Initializes the ELM327 then continuously polls enabled PIDs,
     * emitting a [SensorSample] for each successful reading.
     *
     * Must be collected on Dispatchers.IO (the ELM327 reads are blocking).
     * Cancel the collecting coroutine to stop polling.
     */
    override fun readings(): Flow<SensorSample> = flow {
        val supportedHexes = mutex.withLock { ElmInitializer(sender).initialize() }
        val obdPids = PidRegistry.all.filter { it.hex != null }
        val allSupported = if (supportedHexes == null) {
            Log.w("OBDSession", "No usable 0100 bitmap. Probing selected PIDs.")
            obdPids
        } else {
            obdPids.filter { it.hex!!.uppercase() in supportedHexes }.also {
                Log.i("OBDSession", "PID discovery matched ${it.size} of ${obdPids.size} registered sensors.")
            }
        }
        supportedPids = allSupported   // expose for pollSnapshot()
        val supportedIds = allSupported.map { it.id }.toSet()

        diagnostics.discovered(supportedIds.takeIf { supportedHexes != null })
        val sessionStartNs = System.nanoTime()
        val scheduler = PriorityPollScheduler()
        val continuity = PollingContinuity()
        var nextVoltageMs = 0L
        var consecutiveFailures = 0

        while (currentCoroutineContext().isActive) {
            sender.checkConnection()
            val selected = enabledPids()
            continuity.update(selected)
            val now = SystemClock.elapsedRealtime()
            val voltage = if (now >= nextVoltageMs) selected.firstOrNull { it.id == "obd_voltage" } else null
            val pid = voltage ?: run {
                val pids = selected.filter { it.id in supportedIds }
                val weights = liveWeightFn()
                if (weights == null) scheduler.nextPid(pids, weightFn()) else scheduler.nextLivePid(pids, weights)
            }
            if (pid == null) { delay(200); continue }
            if (voltage != null) nextVoltageMs = now + VOLTAGE_POLL_INTERVAL_MS
            val command = if (voltage != null) "ATRV\r" else "01${pid.hex}\r"
            val reading = try {
                mutex.withLock {
                    // Exclude time queued behind a manual DTC command.
                    val startNs = System.nanoTime()
                    val response = sender.send(command, timeoutMs = 600)
                    val endNs = System.nanoTime()
                    Triple(response, (endNs - startNs) / 1_000_000L, (endNs - sessionStartNs) / 1_000_000_000f)
                }
            } catch (e: IOException) {
                diagnostics.failure(pid.id, if (voltage != null) nextVoltageMs else 0L, transport = true)
                sender.checkConnection()
                if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    stream.close()
                    throw IOException("ELM327 unresponsive: $MAX_CONSECUTIVE_FAILURES consecutive command failures", e)
                }
                continue
            }
            consecutiveFailures = 0
            val (response, latency, elapsed) = reading
            val value = if (voltage != null) parseAtrvVoltage(response) else parser.parse(pid, response)
            if (voltage == null) scheduler.recordResponse(pid.id, value != null)
            if (value == null) {
                diagnostics.failure(pid.id, if (voltage != null) nextVoltageMs else scheduler.retryAtMs(pid.id))
                continue
            }
            diagnostics.success(pid.id, latency)
            emit(SensorSample(pid.id, elapsed, value, System.currentTimeMillis(), latency, continuity.onReading(pid.id)))
        }
    }

    companion object {
        internal const val VOLTAGE_POLL_INTERVAL_MS = 5_000L
        // Short failures can recover. A watchdog closure terminates immediately.
        private const val MAX_CONSECUTIVE_FAILURES = 5
    }

    private fun parseAtrvVoltage(response: String): Float? =
        response.replace(Regex("[^0-9.]"), "").toFloatOrNull()?.takeIf { it > 0f }

    /**
     * Polls every ECU-supported PID once, acquiring the mutex per command so it
     * interleaves with the continuous polling loop rather than blocking it.
     * Returns an empty map if [readings] has not yet initialised.
     */
    override suspend fun pollSnapshot(): Map<String, Float> {
        val pids = supportedPids
        if (pids.isEmpty()) return emptyMap()
        val values = mutableMapOf<String, Float>()
        for (pid in pids) {
            try {
                val response = mutex.withLock { sender.send("01${pid.hex}\r", timeoutMs = 600) }
                parser.parse(pid, response)?.let { values[pid.id] = it }
            } catch (_: Exception) {}
        }
        return values
    }

    override suspend fun readDtcs(): DtcReadResult = mutex.withLock {
        readDtcModes { command -> sender.send(command, timeoutMs = 3000) }
    }

    /**
     * Sends OBD mode 04 to clear all stored DTCs and reset readiness monitors.
     * Returns true if the ECU acknowledged with a mode 44 response.
     */
    override suspend fun clearDtcs(): Boolean = mutex.withLock {
        try {
            sender.send("04\r", timeoutMs = 3000).lineSequence().any { it.trim() == "44" }
        } catch (_: IOException) {
            false
        }
    }
}

/** Isolate mode failures while keeping both requests inside the session's command lock. */
internal suspend fun readDtcModes(send: suspend (String) -> String): DtcReadResult {
    suspend fun readCodes(command: String, mode: String): List<String>? = try {
        DtcParser.parseOrNull(send(command), mode)
    } catch (_: IOException) {
        null
    }

    val stored = readCodes("03\r", "43")
    val pending = readCodes("07\r", "47")
    return DtcReadResult(
        stored = stored.orEmpty(),
        pending = pending.orEmpty(),
        storedStatus = if (stored == null) DtcStatus.FAILED else DtcStatus.VALID,
        pendingStatus = if (pending == null) DtcStatus.FAILED else DtcStatus.VALID,
    )
}
