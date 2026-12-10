package com.obdvis.android.ui.theme

import androidx.compose.ui.graphics.Color
import com.obdvis.android.domain.health.OperatingState

internal val OperatingState.displayColor: Color
    get() = when (this) {
        OperatingState.COLD_START -> Primary
        OperatingState.WARM_IDLE -> Color(0xFFF3D65D)
        OperatingState.CRUISE -> Color(0xFF83CF79)
        OperatingState.ACCELERATION -> Color(0xFFFF995D)
        OperatingState.DECELERATION -> Color(0xFFCD99F1)
        OperatingState.EV_DRIVE -> Color(0xFF46D9CE)
        OperatingState.UNKNOWN -> DimText
    }
