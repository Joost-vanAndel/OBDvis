package com.obdvis.android.data.obd

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SocketOperationTest {
    @Test fun timeoutClosesAnOtherwiseBlockedRead() = runBlocking {
        val closed = CountDownLatch(1)
        val result = socketOperation<String>(100, { closed.countDown() }) {
            check(closed.await(3, TimeUnit.SECONDS)) { "Watchdog failed to close socket" }
            throw IOException("closed")
        }
        assertNull(result)
        assertEquals(0L, closed.count)
    }

    @Test fun completedOperationDisarmsWatchdog() = runBlocking {
        val closes = AtomicInteger()
        assertEquals("OK", socketOperation(100, { closes.incrementAndGet() }) { "OK" })
        delay(150)
        assertEquals(0, closes.get())
    }

    @Test fun cancellationReleasesPendingConnect() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val job = launch {
            socketOperation(10_000, { closed.countDown() }) {
                started.complete(Unit)
                closed.await(3, TimeUnit.SECONDS)
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(0L, closed.count)
    }
}
