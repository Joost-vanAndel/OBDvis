package com.obdvis.android.domain.health

data class PeakGForce(
    val left: Float = 0f,
    val right: Float = 0f,
    val forward: Float = 0f,
    val backward: Float = 0f,
) {
    fun withReading(lateral: Float, longitudinal: Float) = PeakGForce(
        left = maxOf(left, -lateral),
        right = maxOf(right, lateral),
        forward = maxOf(forward, longitudinal),
        backward = maxOf(backward, -longitudinal),
    )
}
