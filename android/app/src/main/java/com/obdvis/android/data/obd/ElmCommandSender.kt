package com.obdvis.android.data.obd

import com.obdvis.android.data.bluetooth.BluetoothSocketStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Closing the socket from the cancellation handler unblocks native reads and connects. */
internal suspend fun <T : Any> socketOperation(
    timeoutMs: Long,
    close: () -> Unit,
    operation: () -> T,
): T? = withContext(Dispatchers.IO) {
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { close() }
            if (continuation.isActive) continuation.resumeWith(runCatching(operation))
        }
    }
}

class ElmCommandSender(private val stream: BluetoothSocketStream) {
    @Volatile private var terminalFailure: IOException? = null

    internal fun checkConnection() {
        terminalFailure?.let { throw it }
    }

    /** Give late prompts time to drain before irreversibly closing the connection. */
    suspend fun send(command: String, timeoutMs: Long = 1500): String {
        checkConnection()
        val started = System.nanoTime()
        val response = socketOperation(timeoutMs + 2_000, stream::close) {
            stream.sendAndReceive(command)
        } ?: throw IOException("ELM327 stopped responding. Reconnect the adapter.").also { terminalFailure = it }
        if ((System.nanoTime() - started) / 1_000_000 > timeoutMs) {
            throw IOException("ELM327 response exceeded ${timeoutMs}ms")
        }
        return response
    }
}
