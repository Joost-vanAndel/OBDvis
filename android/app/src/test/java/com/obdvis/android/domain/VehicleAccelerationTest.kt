package com.obdvis.android.domain

import com.obdvis.android.domain.health.PeakGForce
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class VehicleAccelerationTest {
    @Test
    fun `acceleration along the heading and braking are stored as separate vehicle peaks`() {
        for ((east, north, heading) in listOf(
            Triple(0f, 1f, 0f),
            Triple(1f, 0f, (PI / 2).toFloat()),
            Triple(0f, -1f, PI.toFloat()),
        )) {
            val (side, forward) = vehicleGForce(east * 4.905f, north * 4.905f, heading)
            val (brakeSide, braking) = vehicleGForce(-east * 9.81f, -north * 9.81f, heading)
            assertEquals(0f, side, 0.0001f)
            assertEquals(0.5f, forward, 0.0001f)
            assertEquals(-1f, braking, 0.0001f)
            val peaks = PeakGForce().withReading(side, forward).withReading(brakeSide, braking)
            assertEquals(0.5f, peaks.forward, 0.0001f)
            assertEquals(1f, peaks.backward, 0.0001f)
        }
    }
}
