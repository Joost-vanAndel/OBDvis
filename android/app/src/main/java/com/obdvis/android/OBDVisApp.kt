package com.obdvis.android

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow

class OBDVisApp : Application() {
    internal val driveStatus = MutableStateFlow<DriveStatus?>(null)
    val sharedAutoState = SharedAutoState()
}
