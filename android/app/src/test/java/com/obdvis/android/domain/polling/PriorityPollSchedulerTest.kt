package com.obdvis.android.domain.polling

import com.obdvis.android.domain.PidRegistry
import com.obdvis.android.domain.model.PidDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityPollSchedulerTest {

    private var nowMs = 0L
    private val scheduler = PriorityPollScheduler { nowMs }
    private val rpm = PidRegistry.all.single { it.id == "rpm" }
    private val speed = PidRegistry.all.single { it.id == "speed" }
    private val baro = PidRegistry.all.single { it.id == "baro" }
    private val equalWeight = { _: String -> 1f }

    private fun next(vararg pids: PidDefinition) = scheduler.nextPid(pids.toList(), equalWeight)

    @Test
    fun `empty selection yields no command`() {
        assertNull(next())
    }

    @Test
    fun `untried PIDs get a turn in priority order even if the previous send threw`() {
        val pids = listOf(baro, rpm)
        assertEquals(rpm, scheduler.nextPid(pids, PidPriorityGroups::overviewWeightOf))
        nowMs += 600 // no response to the first command
        assertEquals(baro, scheduler.nextPid(pids, PidPriorityGroups::overviewWeightOf))
    }

    @Test
    fun `each selection uses current candidates and weights with age since attempt`() {
        assertEquals(baro, next(baro))
        nowMs = 1_000
        assertEquals(rpm, next(rpm))
        nowMs = 1_500 // RPM score 500 * 4 beats baro score 1500 * 1
        val pids = listOf(baro, rpm)
        assertEquals(rpm, scheduler.nextPid(pids, PidPriorityGroups::overviewWeightOf))
        nowMs = 1_600 // RPM score 100 * 4 loses to baro score 1600 * 1
        assertEquals(baro, scheduler.nextPid(pids, PidPriorityGroups::overviewWeightOf))
        assertEquals(speed, next(speed))
    }

    @Test
    fun `RPM and speed keep updating while another PID returns no data`() {
        val pids = listOf(baro, rpm, speed)
        val attempted = mutableListOf<PidDefinition>()
        repeat(40) {
            val pid = requireNotNull(scheduler.nextPid(pids, equalWeight))
            attempted += pid
            nowMs += 250 // Four commands per second for ten seconds.
            scheduler.recordResponse(pid.id, hasValue = pid != baro)
        }
        assertEquals(3, attempted.count { it == baro })
        for (window in attempted.chunked(4)) {
            assertTrue(rpm in window && speed in window)
        }
    }

    @Test
    fun `unusable replies back off from response time and a good reading resets retries`() {
        assertEquals(rpm, next(rpm))
        for (delay in listOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L, 300_000L)) {
            nowMs += 250
            scheduler.recordResponse(rpm.id, hasValue = false)
            nowMs += delay - 1
            assertNull(next(rpm))
            nowMs++
            assertEquals(rpm, next(rpm))
        }
        scheduler.recordResponse(rpm.id, hasValue = true)
        assertEquals(rpm, next(rpm))
        scheduler.recordResponse(rpm.id, hasValue = false)
        nowMs += 2_000
        assertEquals(rpm, next(rpm))
    }
}
