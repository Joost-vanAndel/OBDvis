package com.obdvis.android.domain

import com.obdvis.android.domain.model.PidDefinition

/** Owned by one readings flow. A failed poll does not count as deselection. */
internal class PollingContinuity {
    private var previous = emptyList<PidDefinition>()
    private val seen = mutableSetOf<String>()
    private val interrupted = mutableSetOf<String>()

    fun update(pids: List<PidDefinition>) {
        if (previous == pids) return
        val active = pids.mapTo(hashSetOf()) { it.id }
        for (pid in previous) {
            if (pid.id in seen && pid.id !in active) interrupted.add(pid.id)
        }
        previous = pids
    }

    fun onReading(id: String): Boolean {
        seen.add(id)
        return interrupted.remove(id)
    }
}
