package com.obdvis.android.domain

import com.obdvis.android.domain.polling.PidPriorityGroups

/** Require continuous, fresh evidence of both standstill and engine stop. */
internal class DriveEndDetector {
    private var runningSeen = false
    private var stoppedSince: Long? = null
    private var lastRpm: Long? = null
    private var lastSpeed: Long? = null

    fun invalidate() {
        stoppedSince = null
        lastRpm = null
        lastSpeed = null
    }

    fun observe(id: String, value: Float, now: Long): Boolean {
        expire(now)
        when (id) {
            "rpm" -> {
                if (value >= RUNNING_RPM) runningSeen = true
                lastRpm = now.takeIf { value < 50f }
            }
            "speed" -> lastSpeed = now.takeIf { value < STOPPED_KPH }
        }
        if (runningSeen && lastRpm != null && lastSpeed != null && stoppedSince == null) stoppedSince = now
        return detected(now)
    }

    fun detected(now: Long): Boolean {
        expire(now)
        return stoppedSince?.let { now - it >= 5_000 } == true
    }

    private fun expire(now: Long) {
        lastRpm = lastRpm?.takeIf { now - it in 0..PidPriorityGroups.maxAgeMs("rpm") }
        lastSpeed = lastSpeed?.takeIf { now - it in 0..PidPriorityGroups.maxAgeMs("speed") }
        if (lastRpm == null || lastSpeed == null) stoppedSince = null
    }

    companion object {
        const val RUNNING_RPM = 200f
        const val STOPPED_KPH = 5f
    }
}
