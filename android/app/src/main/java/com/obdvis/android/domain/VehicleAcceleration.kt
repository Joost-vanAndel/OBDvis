package com.obdvis.android.domain

import kotlin.math.cos
import kotlin.math.sin

/** Horizontal acceleration in m/s², projected onto the phone-derived heading (radians clockwise from north). */
internal fun vehicleGForce(east: Float, north: Float, heading: Float): Pair<Float, Float> {
    val sinH = sin(heading)
    val cosH = cos(heading)
    val lateral = -(east * cosH - north * sinH) / 9.81f
    val forward = (east * sinH + north * cosH) / 9.81f
    return lateral to forward
}
