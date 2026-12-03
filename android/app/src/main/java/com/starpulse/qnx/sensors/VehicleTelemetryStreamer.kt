package com.starpulse.qnx.sensors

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
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One real reading of the Pixel's motion state. Every field is nullable: `null` means
 * the hardware has not produced that value yet, and the UI shows a dash instead of a number.
 */
data class VehicleSnapshot(
    val streaming: Boolean = false,
    // ---- GNSS / location ----
    val hasFix: Boolean = false,
    val locationProvider: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val speedMps: Float? = null,
    val bearingDeg: Float? = null,
    val altitudeM: Double? = null,
    val accuracyM: Float? = null,
    val fixUtcMs: Long? = null,
    val fixElapsedNs: Long? = null,
    // ---- IMU ----
    val gForce: Float? = null,
    val longitudinalG: Float? = null,
    val lateralG: Float? = null,
    val pitchDeg: Float? = null,
    val rollDeg: Float? = null,
    val yawDeg: Float? = null,
    val yawRateDps: Float? = null,
    val imuAvailable: Boolean = false,
    // ---- UDP link to QNX vehicle_rm ----
    val udpTarget: String? = null,
    val packetsSent: Long = 0,
    val lastSendError: String? = null,
) {
    val speedMph: Float? get() = speedMps?.let { it * MPS_TO_MPH }

    /** Age of the location fix in ms, measured on the monotonic clock. */
    fun fixAgeMs(nowElapsedNs: Long = SystemClock.elapsedRealtimeNanos()): Long? =
        fixElapsedNs?.let { (nowElapsedNs - it) / 1_000_000L }

    companion object {
        const val MPS_TO_MPH = 2.2369363f
    }
}

/**
 * Reads the Pixel 10's real GNSS + IMU hardware and streams compact JSON frames at 10 Hz
 * over UDP to the QNX `vehicle_rm` (/dev/vehicle) ingest port, default 9201.
 *
 * Nothing here is simulated: if a sensor is missing or a fix hasn't arrived, the
 * corresponding JSON field is `null`.
 */
class VehicleTelemetryStreamer(
    context: Context,
    private val scope: CoroutineScope,
) : SensorEventListener {

    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sensorManager =
        appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val _snapshot = MutableStateFlow(VehicleSnapshot())
    val snapshot: StateFlow<VehicleSnapshot> = _snapshot.asStateFlow()

    private var sendJob: Job? = null
    @Volatile private var targetHost: String? = null
    private var seq = 0L

    // IMU working state (touched only on the main looper thread that delivers sensor events).
    private val gravity = FloatArray(3)
    private var gravityInitialized = false
    private val linearDevice = FloatArray(3)
    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var hasRotation = false
    private var lastGpsFixElapsedNs = 0L

    // ------------------------------------------------------------------ lifecycle

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** Starts hardware listeners and the 10 Hz UDP sender. `qnxHost` may be null (UI-only mode). */
    @SuppressLint("MissingPermission") // guarded by hasLocationPermission()
    fun start(qnxHost: String?) {
        if (_snapshot.value.streaming) {
            updateTarget(qnxHost)
            return
        }
        targetHost = qnxHost
        gravityInitialized = false
        hasRotation = false

        if (hasLocationPermission()) {
            val looper = Looper.getMainLooper()
            if (locationManager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, locationListener, looper
                )
            }
            if (locationManager.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, NETWORK_INTERVAL_MS, 0f, locationListener, looper
                )
            }
        }

        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val rotation = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        listOfNotNull(accel, gyro, rotation).forEach {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        _snapshot.update {
            it.copy(
                streaming = true,
                imuAvailable = accel != null,
                udpTarget = qnxHost?.let { h -> "$h:$VEHICLE_UDP_PORT" },
                lastSendError = null,
            )
        }
        sendJob = scope.launch(Dispatchers.IO) { sendLoop() }
    }

    fun updateTarget(qnxHost: String?) {
        targetHost = qnxHost
        _snapshot.update { it.copy(udpTarget = qnxHost?.let { h -> "$h:$VEHICLE_UDP_PORT" }) }
    }

    fun stop() {
        sendJob?.cancel()
        sendJob = null
        runCatching { locationManager.removeUpdates(locationListener) }
        sensorManager.unregisterListener(this)
        _snapshot.update { it.copy(streaming = false) }
    }

    // ------------------------------------------------------------------ location

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onLocation(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private fun onLocation(location: Location) {
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val now = SystemClock.elapsedRealtimeNanos()
        if (isGps) {
            lastGpsFixElapsedNs = location.elapsedRealtimeNanos
        } else if (lastGpsFixElapsedNs != 0L && now - lastGpsFixElapsedNs < GPS_PREFERENCE_WINDOW_NS) {
            // A real GPS fix is fresh: ignore the coarser network fix.
            return
        }
        _snapshot.update {
            it.copy(
                hasFix = true,
                locationProvider = location.provider,
                latitude = location.latitude,
                longitude = location.longitude,
                speedMps = if (location.hasSpeed()) location.speed else null,
                bearingDeg = if (location.hasBearing()) location.bearing else null,
                altitudeM = if (location.hasAltitude()) location.altitude else null,
                accuracyM = if (location.hasAccuracy()) location.accuracy else null,
                fixUtcMs = location.time,
                fixElapsedNs = location.elapsedRealtimeNanos,
            )
        }
    }

    // ------------------------------------------------------------------ IMU

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientation)
                hasRotation = true
                val yaw = ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).toFloat()
                val pitch = Math.toDegrees(orientation[1].toDouble()).toFloat()
                val roll = Math.toDegrees(orientation[2].toDouble()).toFloat()
                _snapshot.update { it.copy(yawDeg = yaw, pitchDeg = pitch, rollDeg = roll) }
            }

            Sensor.TYPE_GYROSCOPE -> {
                // Rotation rate about the device z axis (rad/s) -> deg/s.
                val yawRate = Math.toDegrees(event.values[2].toDouble()).toFloat()
                _snapshot.update { it.copy(yawRateDps = yawRate) }
            }

            Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event.values)
        }
    }

    private fun onAccelerometer(values: FloatArray) {
        // Low-pass isolates gravity; the high-pass remainder is the real linear acceleration.
        if (!gravityInitialized) {
            values.copyInto(gravity, 0, 0, 3)
            gravityInitialized = true
        } else {
            for (i in 0..2) gravity[i] = GRAVITY_ALPHA * gravity[i] + (1 - GRAVITY_ALPHA) * values[i]
        }
        for (i in 0..2) linearDevice[i] = values[i] - gravity[i]

        val mag = sqrt(
            linearDevice[0] * linearDevice[0] +
                linearDevice[1] * linearDevice[1] +
                linearDevice[2] * linearDevice[2]
        )
        var lonG: Float? = null
        var latG: Float? = null
        if (hasRotation) {
            // Rotate device-frame acceleration into the world frame (x = East, y = North, z = Up).
            val r = rotationMatrix
            val east = r[0] * linearDevice[0] + r[1] * linearDevice[1] + r[2] * linearDevice[2]
            val north = r[3] * linearDevice[0] + r[4] * linearDevice[1] + r[5] * linearDevice[2]
            // Vehicle heading: GPS course when moving, otherwise the phone's magnetic yaw.
            val snap = _snapshot.value
            val moving = (snap.speedMps ?: 0f) >= MIN_SPEED_FOR_COURSE_MPS && snap.bearingDeg != null
            val headingDeg = if (moving) snap.bearingDeg else snap.yawDeg
            if (headingDeg != null) {
                val h = Math.toRadians(headingDeg.toDouble())
                val fwdE = sin(h).toFloat()
                val fwdN = cos(h).toFloat()
                lonG = (east * fwdE + north * fwdN) / STANDARD_GRAVITY
                // Right-hand side of the vehicle = heading + 90 deg.
                latG = (east * fwdN - north * fwdE) / STANDARD_GRAVITY
            }
        }
        _snapshot.update {
            it.copy(gForce = mag / STANDARD_GRAVITY, longitudinalG = lonG, lateralG = latG)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ------------------------------------------------------------------ UDP sender

    private suspend fun sendLoop() {
        var socket: DatagramSocket? = null
        var resolvedHost: String? = null
        var address: InetAddress? = null
        try {
            socket = DatagramSocket()
            var nextTick = SystemClock.elapsedRealtime()
            while (currentCoroutineContext().isActive) {
                val host = targetHost
                if (host != null) {
                    try {
                        if (host != resolvedHost) {
                            address = InetAddress.getByName(host)
                            resolvedHost = host
                        }
                        val bytes = buildPacket(_snapshot.value).toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(bytes, bytes.size, address, VEHICLE_UDP_PORT))
                        _snapshot.update { it.copy(packetsSent = it.packetsSent + 1, lastSendError = null) }
                    } catch (e: Exception) {
                        resolvedHost = null
                        _snapshot.update { it.copy(lastSendError = e.javaClass.simpleName + ": " + (e.message ?: "")) }
                    }
                }
                nextTick += SEND_PERIOD_MS
                val sleep = nextTick - SystemClock.elapsedRealtime()
                if (sleep > 0) delay(sleep) else nextTick = SystemClock.elapsedRealtime()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _snapshot.update { it.copy(lastSendError = e.javaClass.simpleName + ": " + (e.message ?: "")) }
        } finally {
            socket?.close()
        }
    }

    /**
     * Compact flat JSON contract for QNX vehicle_rm (/dev/vehicle). Units are in the key names'
     * documentation in README.md. Unknown values are JSON null, never invented.
     */
    private fun buildPacket(s: VehicleSnapshot): String {
        val o = JSONObject()
        o.put("v", 1)
        o.put("src", "pixel")
        o.put("seq", seq++)
        o.put("t_ms", System.currentTimeMillis())
        o.put("mono_ns", SystemClock.elapsedRealtimeNanos())
        o.put("fix", s.hasFix)
        o.put("prov", s.locationProvider ?: JSONObject.NULL)
        o.put("lat", s.latitude ?: JSONObject.NULL)
        o.put("lon", s.longitude ?: JSONObject.NULL)
        o.put("spd_mps", s.speedMps?.toDouble() ?: JSONObject.NULL)
        o.put("spd_mph", s.speedMph?.toDouble() ?: JSONObject.NULL)
        o.put("brg_deg", s.bearingDeg?.toDouble() ?: JSONObject.NULL)
        o.put("alt_m", s.altitudeM ?: JSONObject.NULL)
        o.put("acc_m", s.accuracyM?.toDouble() ?: JSONObject.NULL)
        o.put("fix_utc_ms", s.fixUtcMs ?: JSONObject.NULL)
        o.put("fix_age_ms", s.fixAgeMs() ?: JSONObject.NULL)
        o.put("g", s.gForce?.toDouble() ?: JSONObject.NULL)
        o.put("g_lon", s.longitudinalG?.toDouble() ?: JSONObject.NULL)
        o.put("g_lat", s.lateralG?.toDouble() ?: JSONObject.NULL)
        o.put("pitch_deg", s.pitchDeg?.toDouble() ?: JSONObject.NULL)
        o.put("roll_deg", s.rollDeg?.toDouble() ?: JSONObject.NULL)
        o.put("yaw_deg", s.yawDeg?.toDouble() ?: JSONObject.NULL)
        o.put("yaw_rate_dps", s.yawRateDps?.toDouble() ?: JSONObject.NULL)
        return o.toString()
    }

    companion object {
        const val VEHICLE_UDP_PORT = 9201
        private const val SEND_PERIOD_MS = 100L // 10 Hz
        private const val GPS_INTERVAL_MS = 100L
        private const val NETWORK_INTERVAL_MS = 1_000L
        private const val GPS_PREFERENCE_WINDOW_NS = 5_000_000_000L
        private const val GRAVITY_ALPHA = 0.8f
        private const val STANDARD_GRAVITY = 9.80665f
        private const val MIN_SPEED_FOR_COURSE_MPS = 2.0f
    }
}
