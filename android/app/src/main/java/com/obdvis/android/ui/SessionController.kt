package com.obdvis.android.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Intent
import androidx.core.content.ContextCompat
import com.obdvis.android.DriveService
import com.obdvis.android.DriveStatus
import com.obdvis.android.OBDVisApp
import com.obdvis.android.data.bluetooth.BluetoothSocketStream
import com.obdvis.android.data.obd.socketOperation
import com.obdvis.android.domain.DemoSession
import com.obdvis.android.domain.OBDSession
import com.obdvis.android.domain.Session
import com.obdvis.android.domain.model.BluetoothDeviceInfo
import com.obdvis.android.domain.model.ConnectionState
import com.obdvis.android.domain.model.PidDefinition
import com.obdvis.android.domain.model.SensorSample
import com.obdvis.android.domain.polling.PidPriorityGroups
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

/** Serializes lifecycle callbacks with sample delivery and the owner's sensor selection changes. */
internal class SessionController(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val app: OBDVisApp?,
    private val selectedPids: () -> List<PidDefinition>,
    private val liveWeightFn: () -> ((String) -> Float)?,
    private val awaitRecovery: suspend () -> Unit,
    private val onStart: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onSample: (SensorSample) -> Unit,
    private val onFinish: () -> Unit,
) {
    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    var isDemoSession = false
        private set
    private var sessionJob: Job? = null
    private var stream: BluetoothSocketStream? = null
    @Volatile var activeSession: Session? = null
        private set
    private var sessionGeneration = 0L

    fun connect(info: BluetoothDeviceInfo, foreground: Boolean) {
        // Start from the user's Connect action while the Activity is visible.
        app?.let {
            it.driveStatus.value = DriveStatus(info.name, !foreground, message = "Connecting…")
            try {
                ContextCompat.startForegroundService(it, Intent(it, DriveService::class.java))
            } catch (_: IllegalStateException) {
                it.driveStatus.value = null
                _connectionState.value = ConnectionState.Error("Keep OBDvis open and try connecting again.")
                return
            }
        }
        _connectionState.value = ConnectionState.Connecting
        launchSession(info.name, info.device)
    }

    fun startDemo() {
        isDemoSession = true
        onStart("Demo Mode")
        _connectionState.value = ConnectionState.Connected("Demo Mode")
        launchSession("Demo Mode", null)
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectSocket(device: BluetoothDevice): BluetoothSocket {
        suspend fun open(socket: BluetoothSocket): BluetoothSocket {
            try {
                socketOperation(15_000, { runCatching { socket.close() } }) { socket.connect() }
                    ?: throw IOException("Bluetooth connection timed out. Check the adapter and try again.")
                return socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }
        return try {
            open(device.createRfcommSocketToServiceRecord(SPP_UUID))
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            open(device.createInsecureRfcommSocketToServiceRecord(SPP_UUID))
        }
    }

    private fun launchSession(name: String, device: BluetoothDevice?) {
        val generation = sessionGeneration
        sessionJob = scope.launch(Dispatchers.IO) {
            var socket: BluetoothSocket? = null
            try {
                awaitRecovery()
                val transport = device?.let {
                    val connected = connectSocket(it)
                    socket = connected
                    BluetoothSocketStream(connected)
                }
                val session = if (transport == null) {
                    DemoSession(
                        simulatedDtcs = listOf("P0300", "P0420"),
                        liveWeightFn = liveWeightFn,
                        enabledPids = selectedPids,
                    )
                } else {
                    OBDSession(transport, selectedPids, { PidPriorityGroups::diagnosticWeightOf }, liveWeightFn)
                }
                synchronized(lock) {
                    if (generation != sessionGeneration) return@launch
                    stream = transport
                    activeSession = session
                    if (transport != null) {
                        onStart(name)
                        _connectionState.value = ConnectionState.Connected(name)
                    }
                    onReady()
                }
                session.readings().collect { sample ->
                    synchronized(lock) {
                        if (activeSession === session) onSample(sample)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(lock) {
                    if (generation == sessionGeneration) {
                        val message = if (device == null) e.message ?: "Recording failed" else friendlyBtError(e.message)
                        _connectionState.value = ConnectionState.Error(message)
                    }
                }
            } finally {
                runCatching { socket?.close() }
                synchronized(lock) {
                    if (generation == sessionGeneration) {
                        finish()
                        if (_connectionState.value !is ConnectionState.Error) {
                            _connectionState.value = ConnectionState.Disconnected
                        }
                    }
                }
            }
        }
    }

    fun disconnect() = synchronized(lock) {
        sessionGeneration++
        sessionJob?.cancel()
        stream?.close()
        if (sessionJob != null) finish()
        isDemoSession = false
        _connectionState.value = ConnectionState.Disconnected
    }

    private fun finish() {
        sessionJob = null
        stream = null
        activeSession = null
        app?.driveStatus?.value = null
        onFinish()
    }

    private fun friendlyBtError(msg: String?): String = when {
        msg == null -> "Connection failed"
        msg.contains("socket might closed", ignoreCase = true) -> "Bluetooth connection lost"
        msg.contains("socket closed", ignoreCase = true) -> "Bluetooth connection lost"
        msg.contains("Broken pipe", ignoreCase = true) -> "Bluetooth connection lost"
        else -> msg
    }
}
