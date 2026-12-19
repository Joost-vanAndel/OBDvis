package com.obdvis.android

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex

class OBDVisApp : Application() {
    // Final writes can outlive an Activity. Serialize them with recovery in a replacement ViewModel.
    internal val driveSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val driveHistoryMutex = Mutex()
    internal val driveStatus = MutableStateFlow<DriveStatus?>(null)
    val sharedAutoState = SharedAutoState()
}
