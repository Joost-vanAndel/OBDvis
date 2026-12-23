package com.obdvis.android

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import com.obdvis.android.domain.vehicleGForce
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.obdvis.android.AppSettings
import com.obdvis.android.NotificationHelper
import android.widget.Toast
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.ui.DevicePickerScreen
import com.obdvis.android.ui.DashboardScreen
import com.obdvis.android.ui.DriveHistoryScreen
import com.obdvis.android.ui.MainViewModel
import com.obdvis.android.ui.PermissionScreen
import com.obdvis.android.ui.PostDriveScreen
import com.obdvis.android.ui.requiredPermissions
import com.obdvis.android.ui.searchForDtc

class MainActivity : ComponentActivity() {

    private val appSettings: AppSettings by lazy { AppSettings(this) }
    private val notificationHelper: NotificationHelper by lazy { NotificationHelper(this) }

    private val viewModel: MainViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                MainViewModel(
                    appSettings,
                    notificationHelper,
                    application,
                ) as T
        }
    }

    private lateinit var sensorManager: SensorManager
    private var linearAccelSensor: Sensor? = null
    private var rotationVectorSensor: Sensor? = null

    // Rotation matrix R: transforms phone-frame vectors to world frame (X=East, Y=North, Z=Up).
    // Both sensor callbacks run on the same handler thread so no lock needed.
    private val rotationMatrix = FloatArray(9) { if (it % 4 == 0) 1f else 0f } // identity

    private val orientation = FloatArray(3)

    private val rotationVectorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    private val gForceSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val ax = event.values[0]
            val ay = event.values[1]
            val az = event.values[2]
            val R = rotationMatrix
            // Project phone-frame acceleration into world horizontal plane (East, North).
            val worldEast  = R[0] * ax + R[1] * ay + R[2] * az
            val worldNorth = R[3] * ax + R[4] * ay + R[5] * az

            // Extract car heading (azimuth) from rotation matrix so we can rotate
            // world-frame (East/North) into car-frame (lateral/longitudinal).
            // Azimuth = 0 → facing North, π/2 → facing East.
            SensorManager.getOrientation(R, orientation)
            val (lateral, longitudinal) = vehicleGForce(worldEast, worldNorth, orientation[0])
            viewModel.updateGForce(lateral, longitudinal)
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    override fun onResume() {
        super.onResume()
        viewModel.setForegrounded(true)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        rotationVectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        linearAccelSensor?.let {
            sensorManager.registerListener(gForceSensorListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        rotationVectorSensor?.let {
            sensorManager.registerListener(rotationVectorListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        viewModel.setForegrounded(false)
        sensorManager.unregisterListener(gForceSensorListener)
        sensorManager.unregisterListener(rotationVectorListener)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            var permissionsGranted by remember {
                mutableStateOf(hasPermissions())
            }

            val connectionState by viewModel.connectionState.collectAsState()
            val requestNotification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
            LaunchedEffect(connectionState) {
                if (Build.VERSION.SDK_INT >= 33 && connectionState is ConnectionState.Connected &&
                    !appSettings.requestedDriveNotification &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    appSettings.requestedDriveNotification = true
                    requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            val postDrive by viewModel.postDrive.collectAsState()
            val driveHistory by viewModel.driveHistory.collectAsState()
            var showDriveHistory by remember { mutableStateOf(false) }
            var selectedId by remember { mutableStateOf<Long?>(null) }
            val selectedSavedDrive = driveHistory.find { it.id == selectedId }
            LaunchedEffect(viewModel) {
                viewModel.historyError.collect { error ->
                    Toast.makeText(this@MainActivity, error, Toast.LENGTH_LONG).show()
                }
            }

            when {
                !permissionsGranted -> {
                    PermissionScreen(onPermissionsGranted = { permissionsGranted = true })
                }

                postDrive != null -> {
                    val drive = driveHistory.find { it.id == postDrive!!.id }
                    PostDriveScreen(
                        sensorSets = viewModel.liveSensorSets.collectAsState().value,
                        drive = drive ?: postDrive!!,
                        sessionError = (connectionState as? ConnectionState.Error)?.message,
                        saveState = viewModel.saveState.collectAsState().value,
                        onRetrySave = viewModel::retryDriveSave,
                        onRename = drive?.let { viewModel::renameSavedDrive },
                        onDismiss = viewModel::dismissPostDrive,
                        onSearchDtc = this::searchForDtc,
                    )
                }

                selectedSavedDrive != null -> {
                    val savedDrive = selectedSavedDrive
                    PostDriveScreen(
                        sensorSets = viewModel.liveSensorSets.collectAsState().value,
                        drive = savedDrive,
                        title = "Saved Drive",
                        onDismiss = { selectedId = null },
                        onRename = viewModel::renameSavedDrive,
                        onSearchDtc = this::searchForDtc,
                        onDelete = {
                            viewModel.deleteSavedDrive(savedDrive.id)
                            selectedId = null
                        },
                    )
                }

                showDriveHistory -> {
                    DriveHistoryScreen(
                        drives = driveHistory,
                        onBack = { showDriveHistory = false },
                        onOpen = { selectedId = it.id },
                        onRename = viewModel::renameSavedDrive,
                        onDeleteAll = viewModel::deleteSavedDrives,
                        onDelete = { viewModel.deleteSavedDrive(it.id) },
                    )
                }

                connectionState is ConnectionState.Connected -> {
                    DashboardScreen(viewModel = viewModel)
                }

                else -> {
                    DevicePickerScreen(
                        viewModel = viewModel,
                        historyCount = driveHistory.size,
                        onOpenHistory = { showDriveHistory = true },
                    )
                }
            }

        }
    }

    private fun hasPermissions(): Boolean =
        requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
}
