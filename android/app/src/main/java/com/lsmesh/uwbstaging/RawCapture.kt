package com.lsmesh.uwbstaging

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.io.File

internal class RawCapture(context: Context, private val showStatus: (String) -> Unit,
    private val showCount: (Int) -> Unit,
    private val onSample: (FusionInputReplay.Sample) -> Unit) :
    SensorEventListener, LocationListener {
    private data class Stream(val name: String, val units: String, val dimensions: Int)

    private val streams = mapOf(
        Sensor.TYPE_ACCELEROMETER to Stream("accelerometer", "m/s^2", 3),
        Sensor.TYPE_GYROSCOPE to Stream("gyroscope", "rad/s", 3),
        Sensor.TYPE_MAGNETIC_FIELD to Stream("magnetometer", "uT", 3),
        Sensor.TYPE_ACCELEROMETER_UNCALIBRATED to Stream("accelerometer_uncalibrated", "m/s^2", 6),
        Sensor.TYPE_GYROSCOPE_UNCALIBRATED to Stream("gyroscope_uncalibrated", "rad/s", 6),
        Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED to Stream("magnetometer_uncalibrated", "uT", 6),
        Sensor.TYPE_PRESSURE to Stream("pressure", "hPa", 1)
    )
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val locations = context.getSystemService(LocationManager::class.java)
    private val app = context.applicationContext
    private val sequence = mutableMapOf<String, Int>()
    private val gpsGate = GpsQualityGate()
    private val main = Handler(Looper.getMainLooper())
    private val captureRoot = File(app.filesDir, "raw-captures")
    private var writer: CaptureFiles? = null
    private var stopped: CaptureFiles.Snapshot? = null
    private var stopReason = "Capture stopped"
    var busy = true
        private set
    val hasGpsDecisions get() = (stopped?.gpsCount ?: 0) > 0
    private var sampleCount = 0
    private var lastCountUpdateNs = 0L
    private var lastProgressLogNs = 0L
    var running = false
        private set
    val hasSamples get() = sampleCount > 0

    init {
        CaptureFiles.findLatest(captureRoot, File(app.filesDir, "last-raw-capture")) { snapshot, failed ->
            main.post {
                stopped = snapshot
                sampleCount = snapshot?.rawCount ?: 0
                busy = false
                if (snapshot != null) showCount(sampleCount)
                showStatus(when {
                    failed -> "Could not recover the previous raw capture"
                    snapshot != null -> "Previous raw capture restored · ready to export"
                    else -> "Raw capture idle"
                })
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(includeLocation: Boolean, highRateImu: Boolean) {
        if (running || busy) return
        gpsGate.clear()
        stopReason = "Capture stopped"
        val sink = CaptureFiles.create(captureRoot) { snapshot, failed ->
            main.post {
                if (running) unregister()
                writer = null
                busy = false
                stopped = snapshot ?: stopped
                sampleCount = stopped?.rawCount ?: 0
                val result = if (failed) "Capture storage error" else stopReason
                showStatus("$result · ${snapshot?.rawCount ?: 0} new samples saved")
                showCount(sampleCount)
                Log.i("LSMESHRaw", "Capture stopped: $result · $sampleCount saved samples")
            }
        }
        writer = sink
        sink.start()
        sequence.clear()
        sampleCount = 0
        lastCountUpdateNs = SystemClock.elapsedRealtimeNanos()
        lastProgressLogNs = lastCountUpdateNs
        running = true
        val results = streams.map { (type, stream) ->
            val sensor = sensors?.getDefaultSensor(type)
            val periodUs = if (stream.dimensions >= 3 && highRateImu) 10_000 else 100_000
            val active = sensor != null && try {
                sensors.registerListener(this, sensor, periodUs)
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
            "${stream.name} ${if (active) "on" else "unavailable"}"
        }
        val permission = app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val locationStatus = when {
            !includeLocation -> "GPS off"
            !permission -> "GPS needs precise location permission"
            locations?.isProviderEnabled(LocationManager.GPS_PROVIDER) != true -> "GPS provider off or unavailable"
            else -> try {
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
                "GPS requested · waiting for fix"
            } catch (error: IllegalArgumentException) {
                "GPS provider unavailable"
            } catch (error: SecurityException) {
                "GPS permission unavailable"
            }
        }
        showStatus("Recording · IMU request ${if (highRateImu) 100 else 10} Hz · " + (results + locationStatus).joinToString(" · "))
        showCount(0)
        Log.i("LSMESHRaw", "Capture started")
    }

    fun stop(reason: String = "Capture stopped") {
        if (!running) return
        stopReason = reason
        busy = true
        unregister()
        writer?.finish()
        showStatus("Saving raw capture…")
    }

    private fun unregister() {
        running = false
        sensors?.unregisterListener(this)
        try {
            locations?.removeUpdates(this)
        } catch (_: SecurityException) {
            // Location permission may have been revoked during recording.
        }
    }

    fun snapshot(): CaptureFiles.Snapshot? = stopped.takeUnless { running || busy }

    override fun onSensorChanged(event: SensorEvent) {
        val stream = streams[event.sensor.type] ?: return
        if (!running || event.values.size < stream.dimensions) return
        val values = event.values
        val callback = SystemClock.elapsedRealtimeNanos()
        record(stream.name, "sensor", event.timestamp, stream.units, values[0],
            values.getOrNull(1).takeIf { stream.dimensions >= 3 },
            values.getOrNull(2).takeIf { stream.dimensions >= 3 }, event.accuracy, callback = callback)
        if (running && stream.dimensions == 6) {
            record("${stream.name}_bias", "sensor", event.timestamp, stream.units,
                values[3], values[4], values[5], event.accuracy, callback = callback)
        }
    }

    override fun onLocationChanged(location: Location) {
        if (!running) return
        record("location", location.provider ?: "unknown", location.elapsedRealtimeNanos,
            "deg/deg/m", location.latitude, location.longitude,
            location.altitude.takeIf { location.hasAltitude() }, null,
            location.accuracy.takeIf { location.hasAccuracy() },
            location.verticalAccuracyMeters.takeIf { location.hasVerticalAccuracy() },
            location.speed.takeIf { location.hasSpeed() },
            location.bearing.takeIf { location.hasBearing() }, location.time)
    }

    override fun onProviderDisabled(provider: String) {
        if (running) showStatus("GPS provider disabled · other streams continue")
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private fun record(stream: String, provider: String, time: Long, units: String,
                       x: Number, y: Number?, z: Number?, accuracy: Int?,
                       hAccuracy: Float? = null, vAccuracy: Float? = null,
                       speed: Float? = null, bearing: Float? = null, utcMillis: Long? = null,
                       callback: Long = SystemClock.elapsedRealtimeNanos()) {
        val index = (sequence[stream] ?: 0) + 1
        sequence[stream] = index
        val rawRow = listOf(stream, provider, index, time, callback, units, x, y, z, accuracy,
            hAccuracy, vAccuracy, speed, bearing, utcMillis).joinToString(",") { it?.toString().orEmpty() }
        var gpsRow: String? = null
        val kind = FusionInputReplay.Stream.entries.firstOrNull { it.name.equals(stream, ignoreCase = true) }
        val accepted = kind != FusionInputReplay.Stream.LOCATION || gpsGate.offer(
            GpsQualityGate.Fix(time, x.toDouble(), checkNotNull(y).toDouble(), hAccuracy?.toDouble()), callback
        ) { decision ->
            val prior = decision.previous
            gpsRow = listOf(index, decision.status, decision.ageNs, decision.reacquired,
                if (prior != null) "LAST_ACCEPTED_GPS_FIX" else null, prior?.elapsedNs, prior?.latitude,
                prior?.longitude, prior?.accuracyM, decision.residualM, decision.limitM)
                .joinToString(",") { it?.toString().orEmpty() }
        } == GpsQualityGate.Status.ACCEPTED
        if (writer?.offer(CaptureFiles.Row(rawRow, gpsRow)) != true) {
            stop("Capture storage could not keep up")
            return
        }
        if (accepted && kind != null) onSample(FusionInputReplay.Sample(kind, index, time, callback,
            x.toDouble(), y?.toDouble(), z?.toDouble(), provider, units, hAccuracy?.toDouble()))
        sampleCount++
        if (callback - lastCountUpdateNs >= 1_000_000_000L) {
            lastCountUpdateNs = callback
            showCount(sampleCount)
        }
        if (callback - lastProgressLogNs >= 5_000_000_000L) {
            lastProgressLogNs = callback
            Log.i("LSMESHRaw", "Capture progress: $sampleCount samples")
        }
    }
}
