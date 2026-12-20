package com.obdvis.android.domain.polling

import com.obdvis.android.domain.PidRegistry
import org.junit.Assert.*
import org.junit.Test

class ConnectionDiagnosticsTest {
    private var now = 100L
    private val metrics = ConnectionDiagnostics { now }
    private val selected = listOf("rpm", "speed", "obd_voltage").map { PidRegistry.byId.getValue(it) }

    @Test fun supportIsUnknownWhileProbingAndSeparateFromAdapterVoltage() {
        metrics.discovered(null)
        assertTrue(metrics.snapshot(selected, 0f).sensors.all { it.supported == null })
        metrics.discovered(setOf("rpm"))
        assertEquals(listOf(true, false, null), metrics.snapshot(selected, 0f).sensors.map { it.supported })
    }

    @Test fun retryCountdownAndAgeUseTheSessionClock() {
        metrics.success("rpm", 50)
        now += 100
        metrics.failure("rpm", now + 2_000)
        metrics.failure("speed", transport = true)
        now += 500
        val link = metrics.snapshot(selected, 2.5f)
        assertEquals(600L, link.uptimeMs)
        assertEquals(2L, link.failures)
        assertEquals(1L, link.transportErrors)
        assertEquals(600L, link.sensors.first().ageMs)
        assertEquals(1500L, link.sensors.first().retryMs)
        metrics.success("rpm", 75)
        val recovered = metrics.snapshot(selected, 2f)
        assertEquals(0L, recovered.sensors.first().retryMs)
        assertEquals(1L, recovered.sensors.first().failures)
        assertEquals(62.5, recovered.medianMs)
    }

    @Test fun boundedLatencyWindowExcludesVoltage() {
        metrics.success("rpm", 999)
        repeat(100) { metrics.success("speed", it.toLong()) }
        metrics.success("obd_voltage", 1000)
        val link = metrics.snapshot(emptyList(), 0f)
        assertEquals(49.5, link.medianMs)
        assertEquals(99L, link.worstMs)
        assertTrue(link.sensors.isEmpty())
    }
}
