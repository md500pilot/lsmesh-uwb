package com.lsmesh.uwbstaging

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The sensor callback only offers bounded, already formatted rows. */
internal class CaptureFiles(private val directory: File, private val finished: (Snapshot?, Boolean) -> Unit) {
    data class Row(val raw: String, val gps: String?)
    private val queue = ArrayBlockingQueue<Row>(4096)
    @Volatile private var closing = false

    fun offer(row: Row): Boolean = !closing && queue.offer(row)
    fun finish() { closing = true }
    fun start() { worker.execute(::write) }

    private fun write() {
        var failed = false
        try {
            if (!directory.mkdirs()) throw IOException("Could not create capture directory")
            FileOutputStream(File(directory, RAW_NAME)).use { rawFile ->
                FileOutputStream(File(directory, GPS_NAME)).use { gpsFile ->
                    rawFile.bufferedWriter().use { raw ->
                        gpsFile.bufferedWriter().use { gps ->
                            raw.appendLine(RAW_HEADER)
                            gps.appendLine(GPS_HEADER)
                            var lastFlush = System.nanoTime()
                            while (!closing || queue.isNotEmpty()) {
                                val first = queue.poll(200, TimeUnit.MILLISECONDS)
                                if (first != null) {
                                    raw.appendLine(first.raw)
                                    first.gps?.let { gps.appendLine(it) }
                                    repeat(minOf(queue.size, 255)) {
                                        val row = queue.remove()
                                        raw.appendLine(row.raw)
                                        row.gps?.let { gps.appendLine(it) }
                                    }
                                }
                                if (System.nanoTime() - lastFlush >= 1_000_000_000L) {
                                    raw.flush()
                                    gps.flush()
                                    rawFile.fd.sync()
                                    gpsFile.fd.sync()
                                    lastFlush = System.nanoTime()
                                }
                            }
                            raw.flush()
                            gps.flush()
                            rawFile.fd.sync()
                            gpsFile.fd.sync()
                        }
                    }
                }
            }
        } catch (_: IOException) {
            failed = true
        } finally {
            closing = true
            queue.clear()
            val snapshot = runCatching { recover(directory) }.getOrNull()
            finished(snapshot, failed || snapshot == null)
        }
    }

    data class Snapshot(val rawCount: Int, val gpsCount: Int, val path: File, val legacy: Boolean = false) {
        fun copyTo(output: OutputStream, gps: Boolean) {
            if (!legacy) {
                File(path, if (gps) GPS_NAME else RAW_NAME).inputStream().use { it.copyTo(output) }
                return
            }
            path.bufferedReader().use { input ->
                val rawRows = input.readLine().toInt()
                val gpsRows = input.readLine().toInt()
                if (gps) repeat(rawRows + 1) { checkNotNull(input.readLine()) }
                val sink = output.bufferedWriter()
                repeat((if (gps) gpsRows else rawRows) + 1) {
                    sink.appendLine(input.readLine() ?: throw IOException("Incomplete saved CSV"))
                }
                sink.flush()
            }
        }
    }

    companion object {
        const val RAW_HEADER = "stream,provider,sequence,acquisition_elapsed_ns,callback_elapsed_ns,units,x,y,z,sensor_accuracy_code,horizontal_accuracy_m,vertical_accuracy_m,speed_mps,bearing_deg,fix_utc_ms"
        const val GPS_HEADER = "raw_sequence,decision,age_ns,reacquired,prior_kind,prior_elapsed_ns,prior_lat_deg,prior_lon_deg,prior_accuracy_m,pre_correction_residual_m,consistency_limit_m"
        private const val RAW_NAME = "raw.csv"
        private const val GPS_NAME = "gps-quality.csv"
        private val worker = Executors.newSingleThreadExecutor()

        fun create(root: File, finished: (Snapshot?, Boolean) -> Unit): CaptureFiles =
            CaptureFiles(File(root, "${System.currentTimeMillis()}-${UUID.randomUUID()}"), finished)

        fun findLatest(root: File, legacy: File, done: (Snapshot?, Boolean) -> Unit) {
            worker.execute {
                val result = runCatching {
                    root.listFiles()?.sortedByDescending { it.name }?.firstNotNullOfOrNull { recover(it) }
                        ?: if (legacy.isFile) legacy.bufferedReader().use {
                            val raw = it.readLine()?.toIntOrNull() ?: throw IOException("Invalid saved raw count")
                            val gps = it.readLine()?.toIntOrNull() ?: throw IOException("Invalid saved GPS count")
                            if (raw <= 0 || gps !in 0..raw || it.readLine() != RAW_HEADER) {
                                throw IOException("Invalid saved capture")
                            }
                            Snapshot(raw, gps, legacy, legacy = true)
                        } else null
                }
                done(result.getOrNull(), result.isFailure)
            }
        }

        private fun recover(directory: File): Snapshot? {
            val raw = countCompleteRows(File(directory, RAW_NAME), RAW_HEADER)
            val gps = countCompleteRows(File(directory, GPS_NAME), GPS_HEADER)
            return Snapshot(raw, gps, directory).takeIf { raw > 0 }
        }

        private fun countCompleteRows(file: File, header: String): Int {
            if (!file.isFile || file.length() == 0L) return 0
            RandomAccessFile(file, "rw").use { stream ->
                var length = stream.length()
                while (length > 0) {
                    stream.seek(length - 1)
                    if (stream.read() == '\n'.code) break
                    length--
                }
                if (length != stream.length()) stream.setLength(length)
            }
            return file.bufferedReader().useLines { lines ->
                val iterator = lines.iterator()
                if (!iterator.hasNext() || iterator.next() != header) return@useLines 0
                iterator.asSequence().count()
            }
        }
    }
}
