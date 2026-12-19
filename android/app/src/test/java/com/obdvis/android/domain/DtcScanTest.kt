package com.obdvis.android.domain

import com.obdvis.android.domain.health.DtcReadResult
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DtcScanTest {
    @Test
    fun `partial scan preserves only failed mode and separates confirmed codes`() = runBlocking {
        val initial = DtcReadResult.UNREAD.refreshedBy(DtcReadResult(listOf("P0300")), 100)
        val scan = readDtcModes { command ->
            when (command) {
                "03\r" -> throw IOException("timeout")
                "07\r" -> "470143"
                else -> error(command)
            }
        }
        val partial = initial.refreshedBy(scan, 200)
        assertFalse(partial.complete)
        assertEquals(listOf("P0300"), partial.stored)
        assertEquals(100L, partial.storedAtMs)
        assertEquals(200L, partial.pendingAtMs)
        assertEquals(1, partial.confirmedCount)
        assertEquals(DtcReadResult(pending = listOf("P0143")), partial.confirmedCodes())
    }

    @Test
    fun `failed verification cannot become a clean scan or confirm cached codes`() = runBlocking {
        val last = DtcReadResult.UNREAD.refreshedBy(DtcReadResult(listOf("P0430")), 100)
        val failed = last.refreshedBy(readDtcModes { "NO DATA" }, 200)
        assertFalse(failed.complete)
        assertEquals(0, failed.confirmedCount)
        assertEquals(last.stored, failed.stored)
        assertEquals(last.storedAtMs, failed.storedAtMs)
        val clean = failed.refreshedBy(readDtcModes { if (it == "03\r") "4300" else "470000" }, 300)
        assertTrue(clean.complete && clean.isEmpty)
        assertEquals(300L, clean.storedAtMs)
    }

    @Test
    fun `pending mode failure retains a valid stored response`() = runBlocking {
        val result = readDtcModes { if (it == "03\r") "430A80" else "CAN ERROR" }
        assertTrue(result.storedValid)
        assertFalse(result.pendingValid)
        assertEquals(listOf("P0A80"), result.stored)
    }

    @Test(expected = CancellationException::class)
    fun `scan propagates cancellation`() {
        runBlocking { readDtcModes { throw CancellationException() } }
    }
}
