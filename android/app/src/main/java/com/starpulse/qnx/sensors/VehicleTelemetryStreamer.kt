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
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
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
 * Speed is a GPS + IMU fusion of real hardware only: `speedMps` stays `null` until a real
 * GPS speed has arrived (and whenever `hasFix` is false). Between GPS ticks, longitudinal
 * linear acceleration is integrated so the speedometer needle reacts immediately to
 * acceleration and braking. Nothing here is simulated.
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

    // GPS + IMU speed fusion (main looper only). All of this is real hardware; no mocks.
    private var useLinearAcceleration = false
    private var lastGpsSpeedMps: Float? = null
    private var lastGpsSpeedElapsedNs = 0L
    private var fusedSpeedMps: Float? = null
    private var lastFusionImuNs = 0L
    private var lastSpeedPublishNs = 0L
    private var lastForwardAccelMps2 = 0f
    private var lastLinearMagMps2 = 0f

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
        resetSpeedFusion()

        if (hasLocationPermission()) {
            val looper = Looper.getMainLooper()
            if (locationManager.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    GPS_MIN_TIME_MS,
                    GPS_MIN_DISTANCE_M,
                    locationListener,
                    looper,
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
        val linear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        useLinearAcceleration = linear != null
        listOfNotNull(accel, gyro, rotation, linear).forEach {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        _snapshot.update {
            it.copy(
                streaming = true,
                imuAvailable = accel != null || linear != null,
                udpTarget = qnxHost?.let { h -> "$h:$VEHICLE_UDP_PORT" },
                lastSendError = null,
                speedMps = null,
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
        // Drop the live flag first so a GPS/IMU callback already queued on the main
        // looper cannot write the last drive's numbers back after unregistering.
        _snapshot.update { it.copy(streaming = false, speedMps = null) }
        runCatching { locationManager.removeUpdates(locationListener) }
        sensorManager.unregisterListener(this)
        resetHardwareWorkState()
    }

    /** Clears speed, G-force and GPS readouts after a drive is stopped. No-op while streaming. */
    fun clearLiveReadings() {
        if (_snapshot.value.streaming) return
        resetHardwareWorkState()
        _snapshot.value = VehicleSnapshot()
    }

    private fun resetHardwareWorkState() {
        resetSpeedFusion()
        lastGpsFixElapsedNs = 0L
        gravityInitialized = false
        hasRotation = false
    }

    private fun resetSpeedFusion() {
        lastGpsSpeedMps = null
        lastGpsSpeedElapsedNs = 0L
        fusedSpeedMps = null
        lastFusionImuNs = 0L
        lastSpeedPublishNs = 0L
        lastForwardAccelMps2 = 0f
        lastLinearMagMps2 = 0f
    }

    /** Test hook: seed GPS/IMU numbers without starting hardware listeners. */
    internal fun replaceSnapshotForTest(value: VehicleSnapshot) {
        _snapshot.value = value
    }

    /** Test hook: run the real location path (no-ops when not streaming). */
    internal fun applyLocationForTest(location: Location) = onLocation(location)

    // ------------------------------------------------------------------ location

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onLocation(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private fun onLocation(location: Location) {
        if (!_snapshot.value.streaming) return
        val isGps = location.provider == LocationManager.GPS_PROVIDER
        val now = SystemClock.elapsedRealtimeNanos()
        if (isGps) {
            lastGpsFixElapsedNs = location.elapsedRealtimeNanos
        } else if (lastGpsFixElapsedNs != 0L && now - lastGpsFixElapsedNs < GPS_PREFERENCE_WINDOW_NS) {
            // A real GPS fix is fresh: ignore the coarser network fix.
            return
        }

        // Only a real GPS speed anchors the fusion. Network speed is never used, and
        // speedMps stays null until a GPS speed has arrived at least once.
        if (isGps && location.hasSpeed()) {
            reanchorFromGps(location.speed, location.elapsedRealtimeNanos)
        }

        _snapshot.update {
            it.copy(
                hasFix = true,
                locationProvider = location.provider,
                latitude = location.latitude,
                longitude = location.longitude,
                speedMps = fusedSpeedMps,
                bearingDeg = if (location.hasBearing()) location.bearing else it.bearingDeg,
                altitudeM = if (location.hasAltitude()) location.altitude else it.altitudeM,
                accuracyM = if (location.hasAccuracy()) location.accuracy else it.accuracyM,
                fixUtcMs = location.time,
                fixElapsedNs = location.elapsedRealtimeNanos,
            )
        }
    }

    // ------------------------------------------------------------------ IMU

    override fun onSensorChanged(event: SensorEvent) {
        if (!_snapshot.value.streaming) return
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

            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val lin = event.values
                val mag = sqrt(lin[0] * lin[0] + lin[1] * lin[1] + lin[2] * lin[2])
                integrateForwardSpeed(projectForwardAccel(lin), mag, SystemClock.elapsedRealtimeNanos())
            }

            Sensor.TYPE_ACCELEROMETER -> {
                onAccelerometer(event.values)
                if (!useLinearAcceleration) {
                    val mag = sqrt(
                        linearDevice[0] * linearDevice[0] +
                            linearDevice[1] * linearDevice[1] +
                            linearDevice[2] * linearDevice[2]
                    )
                    integrateForwardSpeed(
                        projectForwardAccel(linearDevice),
                        mag,
                        SystemClock.elapsedRealtimeNanos(),
                    )
                }
            }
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

    /**
     * Project device-frame linear acceleration onto the vehicle's forward axis (m/s²).
     * Returns null when heading is not yet known.
     */
    private fun projectForwardAccel(linear: FloatArray): Float? {
        if (!hasRotation) return null
        val r = rotationMatrix
        val east = r[0] * linear[0] + r[1] * linear[1] + r[2] * linear[2]
        val north = r[3] * linear[0] + r[4] * linear[1] + r[5] * linear[2]
        val snap = _snapshot.value
        val moving = (lastGpsSpeedMps ?: 0f) >= MIN_SPEED_FOR_COURSE_MPS && snap.bearingDeg != null
        val headingDeg = if (moving) snap.bearingDeg else snap.yawDeg
        if (headingDeg == null) return null
        val h = Math.toRadians(headingDeg.toDouble())
        val fwdE = sin(h).toFloat()
        val fwdN = cos(h).toFloat()
        return east * fwdE + north * fwdN
    }

    /** Hard-reanchor the fused speed on a fresh GPS speed sample. */
    private fun reanchorFromGps(gpsSpeed: Float, elapsedNs: Long) {
        lastGpsSpeedMps = gpsSpeed
        lastGpsSpeedElapsedNs = elapsedNs
        val stationary = gpsSpeed < STATIONARY_GPS_MPS &&
            abs(lastForwardAccelMps2) < ACCEL_DEADBAND_MPS2 &&
            lastLinearMagMps2 < STATIONARY_LINEAR_MAG_MPS2
        fusedSpeedMps = if (stationary) 0f else gpsSpeed.coerceAtLeast(0f)
        lastSpeedPublishNs = elapsedNs
    }

    /**
     * Integrate longitudinal acceleration between GPS ticks so instantaneous speed
     * stays responsive at IMU rate, then publish `speedMps` at ~20 Hz for the UI.
     * No value is published until a real GPS speed has arrived and `hasFix` is true.
     */
    private fun integrateForwardSpeed(aForward: Float?, linearMag: Float, nowNs: Long) {
        if (aForward != null) lastForwardAccelMps2 = aForward
        lastLinearMagMps2 = linearMag

        val gpsSpeed = lastGpsSpeedMps
        if (!_snapshot.value.hasFix || gpsSpeed == null) {
            lastFusionImuNs = nowNs
            return
        }

        val dt = if (lastFusionImuNs != 0L) (nowNs - lastFusionImuNs) / 1_000_000_000f else 0f
        lastFusionImuNs = nowNs

        val stationary = gpsSpeed < STATIONARY_GPS_MPS &&
            abs(lastForwardAccelMps2) < ACCEL_DEADBAND_MPS2 &&
            linearMag < STATIONARY_LINEAR_MAG_MPS2
        if (stationary) {
            fusedSpeedMps = 0f
            publishFusedSpeed(nowNs, force = true)
            return
        }

        if (dt > 0f && dt <= 0.25f) {
            var a = lastForwardAccelMps2
            if (abs(a) < ACCEL_DEADBAND_MPS2) a = 0f
            var fused = ((fusedSpeedMps ?: gpsSpeed) + dt * a).coerceAtLeast(0f)
            val ageS = if (lastGpsSpeedElapsedNs != 0L) {
                (nowNs - lastGpsSpeedElapsedNs) / 1_000_000_000f
            } else {
                0f
            }
            if (ageS > GPS_STALE_S) {
                val decay = exp(-(dt / FUSION_DECAY_TAU_S).toDouble()).toFloat()
                fused = gpsSpeed + (fused - gpsSpeed) * decay
                val lo = (gpsSpeed - FUSION_MAX_DRIFT_MPS).coerceAtLeast(0f)
                val hi = gpsSpeed + FUSION_MAX_DRIFT_MPS
                fused = fused.coerceIn(lo, hi)
            }
            fusedSpeedMps = fused
        }
        publishFusedSpeed(nowNs, force = false)
    }

    private fun publishFusedSpeed(nowNs: Long, force: Boolean) {
        if (!_snapshot.value.streaming) return
        if (lastGpsSpeedMps == null || !_snapshot.value.hasFix) return
        if (!force && lastSpeedPublishNs != 0L && nowNs - lastSpeedPublishNs < SPEED_PUBLISH_INTERVAL_NS) {
            return
        }
        lastSpeedPublishNs = nowNs
        val speed = fusedSpeedMps
        _snapshot.update { it.copy(speedMps = speed) }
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
                        if (_snapshot.value.streaming) {
                            _snapshot.update { it.copy(packetsSent = it.packetsSent + 1, lastSendError = null) }
                        }
                    } catch (e: Exception) {
                        resolvedHost = null
                        if (_snapshot.value.streaming) {
                            _snapshot.update { it.copy(lastSendError = e.javaClass.simpleName + ": " + (e.message ?: "")) }
                        }
                    }
                }
                nextTick += SEND_PERIOD_MS
                val sleep = nextTick - SystemClock.elapsedRealtime()
                if (sleep > 0) delay(sleep) else nextTick = SystemClock.elapsedRealtime()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_snapshot.value.streaming) {
                _snapshot.update { it.copy(lastSendError = e.javaClass.simpleName + ": " + (e.message ?: "")) }
            }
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
        private const val GPS_MIN_TIME_MS = 100L
        private const val GPS_MIN_DISTANCE_M = 0f
        private const val NETWORK_INTERVAL_MS = 1_000L
        private const val GPS_PREFERENCE_WINDOW_NS = 5_000_000_000L
        private const val GRAVITY_ALPHA = 0.8f
        private const val STANDARD_GRAVITY = 9.80665f
        private const val MIN_SPEED_FOR_COURSE_MPS = 2.0f
        private const val ACCEL_DEADBAND_MPS2 = 0.15f
        private const val STATIONARY_GPS_MPS = 0.4f
        private const val STATIONARY_LINEAR_MAG_MPS2 = 0.40f
        private const val GPS_STALE_S = 1.5f
        private const val FUSION_DECAY_TAU_S = 0.45f
        private const val FUSION_MAX_DRIFT_MPS = 4f
        private const val SPEED_PUBLISH_INTERVAL_NS = 50_000_000L // 20 Hz UI updates
    }
}
