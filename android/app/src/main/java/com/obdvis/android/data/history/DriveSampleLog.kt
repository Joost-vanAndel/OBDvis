package com.obdvis.android.data.history

import com.obdvis.android.domain.model.SensorSample
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Formatter
import java.util.Locale

data class RecordedPoint(val seconds: Float, val value: Float, val startsSegment: Boolean = false)

// OBS1 and embedded CSV predate explicit polling boundaries.
internal fun legacyGap(previous: Float, current: Float) = current - previous > 10f

/** Append-only per-drive file. The PID dictionary travels with the data across app upgrades. */
data class DriveSampleLog(val file: File) {
    class Writer internal constructor(
        private val output: FileOutputStream,
        ids: List<String>,
        private var validBytes: Long,
    ) : Closeable {
        private val indices = ids.withIndex().associate { it.value to it.index }
        private val record = ByteBuffer.allocate(Format.OBS2.bytes)

        private var interrupted = false

        fun append(sample: SensorSample) {
            if (interrupted) {
                // A failed write may have left part of a record. Resume at the last complete one.
                output.channel.truncate(validBytes).position(validBytes)
            }
            record.clear()
            record.putFloat(sample.elapsedSeconds)
            record.putShort(indices.getValue(sample.pidId).toShort())
            record.putFloat(sample.value)
            record.put(if (sample.startsSegment) 1.toByte() else 0.toByte())
            interrupted = true
            output.write(record.array())
            validBytes += record.capacity()
            interrupted = false
        }

        override fun close() = output.close()
    }

    fun createWriter(ids: List<String>): Writer {
        require(ids.size in 1..65535)
        val header = ByteArrayOutputStream()
        DataOutputStream(header).use { out ->
            out.writeInt(Format.OBS2.magic)
            out.writeShort(ids.size)
            ids.forEach(out::writeUTF)
        }
        if (!file.createNewFile()) throw IOException("Drive recording already exists")
        try {
            val output = file.outputStream()
            try {
                header.writeTo(output)
                return Writer(output, ids, header.size().toLong())
            } catch (e: IOException) {
                output.close()
                throw e
            }
        } catch (e: IOException) {
            file.delete() // Only the file just created by this call, never an existing recording.
            throw e
        }
    }

    fun writeCsv(output: OutputStream) {
        val writer = output.bufferedWriter(Charsets.UTF_8)
        val row = StringBuilder()
        val formatter = Formatter(row, Locale.US)
        writer.write("elapsed_s,pid,value\n")
        scan(0f, Float.POSITIVE_INFINITY) { seconds, pid, value, _ ->
            row.setLength(0)
            formatter.format("%.3f,%s,%.4f\n", seconds, pid, value)
            writer.append(row)
        }
        writer.flush()
    }

    /** Process death can leave just the header or a partial first record. */
    internal fun hasCompleteRecord(): Boolean = try {
        file.inputStream().use { stream ->
            val (format, _) = readHeader(DataInputStream(stream))
            stream.channel.size() - stream.channel.position() >= format.bytes
        }
    } catch (_: EOFException) {
        false
    }

    private enum class Format(val magic: Int, val bytes: Int) {
        OBS1(0x4F425331, 10),
        OBS2(0x4F425332, 11),
    }

    private fun readHeader(input: DataInputStream): Pair<Format, List<String>> {
        val magic = input.readInt()
        val format = Format.entries.firstOrNull { it.magic == magic } ?: throw IOException("Invalid drive recording")
        return format to List(input.readUnsignedShort()) { input.readUTF() }
    }

    /** Keep raw samples at detail zoom, and preserve peaks and endpoints in dense pixel columns. */
    fun window(start: Float, end: Float, pids: Set<String>, columns: Int): Map<String, List<RecordedPoint>> {
        require(end > start && columns > 0)
        if (pids.isEmpty()) return emptyMap()
        val series = mutableMapOf<String, PlotSeries>()
        scan(start, end) { seconds, pid, value, boundary ->
            if (pid in pids) {
                val column = ((seconds - start) / (end - start) * columns).toInt().coerceAtMost(columns - 1)
                series.getOrPut(pid) { PlotSeries(columns) }.add(column, seconds, value, boundary)
            }
        }
        return series.mapValues { it.value.finish() }
    }

    internal fun forEachReading(visit: (Float, String, Float) -> Unit) {
        scan(0f, Float.POSITIVE_INFINITY) { seconds, pid, value, _ -> visit(seconds, pid, value) }
    }

    /** Binary search the first record, then stream a snapshot of the complete records in range. */
    private fun scan(start: Float, end: Float, visit: (Float, String, Float, Boolean?) -> Unit) {
        file.inputStream().use { stream ->
            val input = DataInputStream(stream)
            val (format, ids) = readHeader(input)
            val channel = stream.channel
            val offset = channel.position()
            val count = (channel.size() - offset) / format.bytes
            var first = 0L
            var upper = count
            while (first < upper && start > 0f) {
                val middle = first + (upper - first) / 2
                channel.position(offset + middle * format.bytes)
                if (input.readFloat() < start) first = middle + 1 else upper = middle
            }
            channel.position(offset + first * format.bytes)
            DataInputStream(stream.buffered()).use { records ->
                var index = first
                while (index++ < count) {
                    val seconds = records.readFloat()
                    if (seconds > end) break
                    val pid = ids.getOrNull(records.readUnsignedShort()) ?: throw IOException("Invalid PID index")
                    val value = records.readFloat()
                    visit(seconds, pid, value, if (format == Format.OBS2) records.readBoolean() else null)
                }
            }
        }
    }
}

private class PlotSeries(private val columns: Int) {
    private var raw: MutableList<RecordedPoint>? = mutableListOf()
    private val points = mutableListOf<RecordedPoint>()
    private var column = -1
    private var count = 0
    private lateinit var first: RecordedPoint
    private lateinit var low: RecordedPoint
    private lateinit var high: RecordedPoint
    private lateinit var last: RecordedPoint
    private var lowIndex = 0
    private var highIndex = 0

    fun add(nextColumn: Int, seconds: Float, value: Float, boundary: Boolean?) {
        val interrupted = boundary ?: (count > 0 && legacyGap(last.seconds, seconds))
        val point = RecordedPoint(seconds, value, interrupted)
        raw?.let { if (it.size < 2 * columns) it.add(point) else raw = null }
        if (nextColumn != column || interrupted) {
            flush()
            first = point
            low = point
            high = point
            lowIndex = 0
            highIndex = 0
            count = 0
            column = nextColumn
        }
        if (point.value < low.value) {
            low = point
            lowIndex = count
        }
        if (point.value > high.value) {
            high = point
            highIndex = count
        }
        last = point
        count++
    }

    private fun flush() {
        if (count == 0) return
        points.add(first)
        if (highIndex < lowIndex && highIndex in 1 until count - 1) points.add(high)
        if (lowIndex in 1 until count - 1) points.add(low)
        if (highIndex > lowIndex && highIndex in 1 until count - 1) points.add(high)
        if (count > 1) points.add(last)
    }

    fun finish(): List<RecordedPoint> {
        raw?.let { return it }
        flush()
        return points
    }
}
