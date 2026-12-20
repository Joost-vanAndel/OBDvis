package com.obdvis.android.domain.polling

import android.os.SystemClock
import com.obdvis.android.domain.model.PidDefinition

/**
 * Tracks attempts for one polling loop. A failed read consumes a turn just like a
 * successful read. Only responses without a usable value start a per-PID cooldown.
 */
class PriorityPollScheduler(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {

    private class Attempt(var startedMs: Long, var misses: Int = 0, var retryAtMs: Long = 0)

    private val attempts = mutableMapOf<String, Attempt>()

    private var liveWeights = emptyMap<String, Float>()
    private val credits = mutableMapOf<String, Float>()

    /** Smooth weighted round robin distributes requests by level, independent of response time. */
    fun nextLivePid(candidates: List<PidDefinition>, weightFn: (String) -> Float): PidDefinition? {
        val now = nowMs()
        val eligible = candidates.filter { now >= (attempts[it.id]?.retryAtMs ?: 0L) }
        val weights = candidates.associate { it.id to weightFn(it.id) }
        // Reset on user edits. A temporary cooldown must not erase other PIDs' progress.
        if (weights != liveWeights) {
            liveWeights = weights
            credits.clear()
        }
        var total = 0f
        for (pid in eligible) {
            val id = pid.id
            val weight = weights.getValue(id)
            credits[id] = (credits[id] ?: 0f) + weight
            total += weight
        }
        val next = eligible.maxByOrNull { credits.getValue(it.id) } ?: return null
        credits[next.id] = credits.getValue(next.id) - total
        attempts.getOrPut(next.id) { Attempt(now) }.startedMs = now
        return next
    }

    fun nextPid(candidates: List<PidDefinition>, weightFn: (String) -> Float): PidDefinition? {
        val now = nowMs()
        val untried = candidates.asSequence().filter { it.id !in attempts }
            .maxByOrNull { weightFn(it.id) }
        val next = untried ?: candidates.asSequence()
            .filter { now >= attempts.getValue(it.id).retryAtMs }
            .maxByOrNull { (now - attempts.getValue(it.id).startedMs) * weightFn(it.id) }
            ?: return null

        attempts.getOrPut(next.id) { Attempt(now) }.startedMs = now
        return next
    }

    fun recordResponse(pidId: String, hasValue: Boolean) {
        val attempt = attempts.getValue(pidId)
        if (hasValue) {
            attempt.misses = 0
            attempt.retryAtMs = 0
        } else {
            attempt.misses = (attempt.misses + 1).coerceAtMost(RETRY_DELAYS_MS.size)
            attempt.retryAtMs = nowMs() + RETRY_DELAYS_MS[attempt.misses - 1]
        }
    }

    internal fun retryAtMs(pidId: String): Long = attempts[pidId]?.retryAtMs ?: 0L

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 15_000, 60_000, 300_000)
    }
}
