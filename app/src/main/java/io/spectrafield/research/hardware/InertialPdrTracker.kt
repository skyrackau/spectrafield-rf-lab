package io.spectrafield.research.hardware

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
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import io.spectrafield.research.model.MobilityState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class LiveInertialState(
    // Local Micro-Zone coordinates (meters, reset or anchored per indoor venue)
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    // Global/City-scale Roaming World ENU coordinates (meters from persistent world origin)
    val worldEastMeters: Double = 0.0,
    val worldNorthMeters: Double = 0.0,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val gpsAccuracyMeters: Float? = null,
    val speedMps: Float = 0f,
    val mobilityState: MobilityState = MobilityState.STATIONARY,
    val headingRad: Double = 0.0,
    val stepCount: Int = 0,
    val lastStrideMeters: Double = 0.72,
    val pressureHpa: Double? = null,
    val stillnessScore: Double = 1.0
)

/**
 * Hybrid GNSS + 6-DOF Inertial Dead-Reckoning & Mobility Classifier.
 * - Outdoors (GNSS accuracy <= 14m): fuses WGS84 ENU metric fixes with IMU footsteps to prevent drift over kilometers.
 * - Indoors (GNSS degraded/unavailable): smoothly dead-reckons footsteps from the building entrance.
 * - Vehicle Transit (speed >= 2.75 m/s ~ 10 km/h): flags TRANSIT_VEHICLE so drive-by APs don't corrupt indoor room grids.
 */
class InertialPdrTracker(context: Context) : SensorEventListener {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val prefs = appContext.getSharedPreferences("spectrafield_world_frame", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(LiveInertialState())
    val state: StateFlow<LiveInertialState> = _state.asStateFlow()

    private var isRunning = false
    private var locationRegistered = false

    // Persistent World Tangent-Plane Origin (so multi-day city roaming shares one ENU coordinate frame)
    private var worldOriginLat: Double? = prefs.getString("world_lat0", null)?.toDoubleOrNull()
    private var worldOriginLon: Double? = prefs.getString("world_lon0", null)?.toDoubleOrNull()

    // Active Micro-Zone GNSS anchor (when entering a specific venue outdoors -> indoors)
    private var zoneOriginLat: Double? = null
    private var zoneOriginLon: Double? = null

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val gravityReading = FloatArray(3)
    private val magnetReading = FloatArray(3)
    private var hasRotationVector = false

    private var baselinePressureHpa: Double? = null
    private var filteredPressureHpa: Double? = null

    private var lastHardwareStepMs: Long = 0L
    private var lastAccelStepMs: Long = 0L
    private var lastAnyStepMs: Long = 0L
    private var lastGnsFixMs: Long = 0L
    private var prevGnssEast: Double? = null
    private var prevGnssNorth: Double? = null
    private var prevGnssTimeMs: Long = 0L

    private val accelWindow = ArrayDeque<Double>(48)
    private var filteredDynMag = 0.0
    private var prevFilteredDynMag = 0.0
    private var rising = false
    private var cycleMaxAcc = 9.81
    private var cycleMinAcc = 9.81

    var onStepDetected: ((LiveInertialState) -> Unit)? = null
    var onGnssDisplacement: ((LiveInertialState) -> Unit)? = null

    private val locationListener = LocationListener { loc ->
        handleGnssLocation(loc)
    }

    fun start(resetOrigin: Boolean = false) {
        if (resetOrigin) {
            resetLocalZoneFrame()
        }
        startGnssUpdatesSafe()
        if (isRunning) return
        isRunning = true

        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        hasRotationVector = rotSensor != null
        if (rotSensor != null) {
            sensorManager.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME)
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }

        runCatching {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
            }
        }

        sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        stopGnssUpdatesSafe()
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
    }

    fun reset() {
        resetLocalZoneFrame()
    }

    /**
     * Resets or re-anchors ONLY the local Micro-Zone coordinate frame (x, y)
     * when entering a new building/venue, while preserving the continuous Macro World ENU trail!
     */
    fun resetLocalZoneFrame(initialX: Double = 0.0, initialY: Double = 0.0) {
        val cur = _state.value
        zoneOriginLat = cur.latitude
        zoneOriginLon = cur.longitude
        baselinePressureHpa = filteredPressureHpa
        _state.value = cur.copy(
            x = initialX,
            y = initialY,
            z = 0.0,
            stepCount = 0
        )
    }

    fun anchorPosition(xMeters: Double, yMeters: Double) {
        _state.value = _state.value.copy(x = xMeters, y = yMeters)
    }

    fun manualStep(strideMeters: Double = 0.72) {
        advanceStep(strideMeters)
    }

    @SuppressLint("MissingPermission")
    private fun startGnssUpdatesSafe() {
        if (locationRegistered || !hasLocationPermission()) return
        val lm = locationManager ?: return
        runCatching {
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                    add(LocationManager.GPS_PROVIDER)
                }
                if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                    add(LocationManager.NETWORK_PROVIDER)
                }
            }
            for (p in providers.distinct()) {
                runCatching {
                    lm.requestLocationUpdates(p, 2000L, 1.5f, locationListener, Looper.getMainLooper())
                    lm.getLastKnownLocation(p)?.let { last ->
                        if (System.currentTimeMillis() - last.time < 120_000L) {
                            handleGnssLocation(last)
                        }
                    }
                }
            }
            locationRegistered = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopGnssUpdatesSafe() {
        if (!locationRegistered) return
        runCatching { locationManager?.removeUpdates(locationListener) }
        locationRegistered = false
    }

    private fun handleGnssLocation(loc: Location) {
        val lat = loc.latitude
        val lon = loc.longitude
        val acc = if (loc.hasAccuracy()) loc.accuracy else 35f
        if (acc > 120f) return

        val now = System.currentTimeMillis()
        lastGnsFixMs = now

        if (worldOriginLat == null || worldOriginLon == null) {
            worldOriginLat = lat
            worldOriginLon = lon
            prefs.edit()
                .putString("world_lat0", lat.toString())
                .putString("world_lon0", lon.toString())
                .apply()
        }
        if (zoneOriginLat == null || zoneOriginLon == null) {
            zoneOriginLat = lat
            zoneOriginLon = lon
        }

        val (gnssEast, gnssNorth) = projectEnuMeters(
            lat, lon,
            worldOriginLat ?: lat,
            worldOriginLon ?: lon
        )

        // Compute effective ground speed (combining Doppler loc.speed and ENU displacement rate)
        var speed = if (loc.hasSpeed()) loc.speed else 0f
        val pE = prevGnssEast
        val pN = prevGnssNorth
        if (pE != null && pN != null && prevGnssTimeMs > 0L) {
            val dtSec = ((now - prevGnssTimeMs) / 1000.0).coerceAtLeast(0.5)
            val dist = hypot(gnssEast - pE, gnssNorth - pN)
            if (dtSec <= 20.0 && dist > max(8.0, acc * 1.4)) {
                val impliedV = (dist / dtSec).toFloat()
                if (!loc.hasSpeed() || impliedV > speed) {
                    speed = impliedV
                }
            }
        }
        prevGnssEast = gnssEast
        prevGnssNorth = gnssNorth
        prevGnssTimeMs = now

        val cur = _state.value
        // Complementary GNSS + IMU blend weight based on horizontal accuracy
        val alphaWorld = when {
            acc <= 6.5f -> 0.85
            acc <= 14.0f -> 0.55
            acc <= 28.0f -> 0.22
            else -> 0.06
        }
        val blendedEast = if (cur.latitude == null) gnssEast
        else (1.0 - alphaWorld) * cur.worldEastMeters + alphaWorld * gnssEast
        val blendedNorth = if (cur.latitude == null) gnssNorth
        else (1.0 - alphaWorld) * cur.worldNorthMeters + alphaWorld * gnssNorth

        // Gently nudge local zone (x, y) ONLY when outdoors with crisp GPS (< 11m), leaving indoor steps untouched
        var localX = cur.x
        var localY = cur.y
        val zLat = zoneOriginLat
        val zLon = zoneOriginLon
        if (acc <= 11.0f && zLat != null && zLon != null && speed < 2.75f) {
            val (zx, zy) = projectEnuMeters(lat, lon, zLat, zLon)
            if (hypot(zx - localX, zy - localY) < 45.0) {
                localX = 0.72 * localX + 0.28 * zx
                localY = 0.72 * localY + 0.28 * zy
            }
        }

        val mobility = classifyMobility(
            nowMs = now,
            gpsAcc = acc,
            speedMps = speed,
            stillness = cur.stillnessScore
        )

        val worldMove = hypot(blendedEast - cur.worldEastMeters, blendedNorth - cur.worldNorthMeters)
        val updated = cur.copy(
            x = localX,
            y = localY,
            worldEastMeters = blendedEast,
            worldNorthMeters = blendedNorth,
            latitude = lat,
            longitude = lon,
            gpsAccuracyMeters = acc,
            speedMps = speed,
            mobilityState = mobility
        )
        _state.value = updated

        if (worldMove >= 4.0 || mobility == MobilityState.TRANSIT_VEHICLE) {
            onGnssDisplacement?.invoke(updated)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                updateHeading(orientationAngles[0].toDouble())
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (!hasRotationVector) {
                    System.arraycopy(event.values, 0, magnetReading, 0, 3)
                    if (SensorManager.getRotationMatrix(rotationMatrix, null, gravityReading, magnetReading)) {
                        SensorManager.getOrientation(rotationMatrix, orientationAngles)
                        updateHeading(orientationAngles[0].toDouble())
                    }
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasRotationVector) {
                    System.arraycopy(event.values, 0, gravityReading, 0, 3)
                }
                processAccelerometer(event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble())
            }

            Sensor.TYPE_STEP_DETECTOR -> {
                val now = System.currentTimeMillis()
                lastHardwareStepMs = now
                val stride = estimateWeinbergStride()
                advanceStep(stride)
                resetStrideCycle()
            }

            Sensor.TYPE_PRESSURE -> {
                val p = event.values[0].toDouble()
                if (p in 800.0..1150.0) {
                    val smoothed = filteredPressureHpa?.let { 0.85 * it + 0.15 * p } ?: p
                    filteredPressureHpa = smoothed
                    if (baselinePressureHpa == null) baselinePressureHpa = smoothed
                    val p0 = baselinePressureHpa ?: smoothed
                    val relZ = 44330.0 * (1.0 - (smoothed / p0).pow(0.190295))
                    _state.value = _state.value.copy(pressureHpa = smoothed, z = relZ)
                }
            }
        }
    }

    private fun updateHeading(rawAzimuthRad: Double) {
        val mathHeading = (Math.PI / 2.0) - rawAzimuthRad
        _state.value = _state.value.copy(headingRad = mathHeading)
    }

    private fun processAccelerometer(ax: Double, ay: Double, az: Double) {
        val mag = sqrt(ax * ax + ay * ay + az * az)
        if (accelWindow.size >= 40) accelWindow.removeFirst()
        accelWindow.addLast(mag)

        val mean = accelWindow.average()
        var variance = 0.0
        for (v in accelWindow) {
            val d = v - mean
            variance += d * d
        }
        variance /= max(1, accelWindow.size)
        val stillness = exp(-variance * 3.5).coerceIn(0.0, 1.0)

        val now = System.currentTimeMillis()
        val cur = _state.value
        val mob = classifyMobility(now, cur.gpsAccuracyMeters, cur.speedMps, stillness)
        _state.value = cur.copy(stillnessScore = stillness, mobilityState = mob)

        cycleMaxAcc = max(cycleMaxAcc, mag)
        cycleMinAcc = min(cycleMinAcc, mag)

        val dyn = mag - 9.80665
        prevFilteredDynMag = filteredDynMag
        filteredDynMag = 0.72 * filteredDynMag + 0.28 * dyn

        val hwActive = (now - lastHardwareStepMs) < 2500L
        if (!hwActive) {
            if (filteredDynMag > prevFilteredDynMag) {
                rising = true
            } else if (rising && prevFilteredDynMag > 1.15 && (now - lastAccelStepMs) > 360L) {
                rising = false
                lastAccelStepMs = now
                val stride = estimateWeinbergStride()
                advanceStep(stride)
                resetStrideCycle()
            }
        }
    }

    private fun classifyMobility(
        nowMs: Long,
        gpsAcc: Float?,
        speedMps: Float,
        stillness: Double
    ): MobilityState {
        val freshGps = (nowMs - lastGnsFixMs) < 9_000L && gpsAcc != null
        if (freshGps && speedMps >= 2.75f) {
            return MobilityState.TRANSIT_VEHICLE
        }
        val recentStep = (nowMs - lastAnyStepMs) < 5_000L
        if (!recentStep && stillness >= 0.86 && speedMps < 0.45f) {
            return MobilityState.STATIONARY
        }
        if (freshGps && (gpsAcc ?: 99f) <= 13.5f) {
            return MobilityState.OUTDOOR_WALK
        }
        return MobilityState.INDOOR_WALK
    }

    private fun estimateWeinbergStride(): Double {
        val swing = (cycleMaxAcc - cycleMinAcc).coerceAtLeast(0.4)
        return (0.43 * swing.pow(0.25)).coerceIn(0.48, 1.02)
    }

    private fun resetStrideCycle() {
        cycleMaxAcc = 9.81
        cycleMinAcc = 9.81
    }

    private fun advanceStep(strideMeters: Double) {
        val now = System.currentTimeMillis()
        lastAnyStepMs = now
        val cur = _state.value
        // Do not advance indoor footstep grid if cruising in a vehicle!
        if (cur.mobilityState == MobilityState.TRANSIT_VEHICLE) return

        val dx = strideMeters * cos(cur.headingRad)
        val dy = strideMeters * sin(cur.headingRad)
        val mob = classifyMobility(now, cur.gpsAccuracyMeters, cur.speedMps, cur.stillnessScore)
        val updated = cur.copy(
            x = cur.x + dx,
            y = cur.y + dy,
            worldEastMeters = cur.worldEastMeters + dx,
            worldNorthMeters = cur.worldNorthMeters + dy,
            stepCount = cur.stepCount + 1,
            lastStrideMeters = strideMeters,
            mobilityState = mob
        )
        _state.value = updated
        onStepDetected?.invoke(updated)
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        fun projectEnuMeters(
            lat: Double,
            lon: Double,
            originLat: Double,
            originLon: Double
        ): Pair<Double, Double> {
            val degToRad = Math.PI / 180.0
            val dLat = (lat - originLat) * degToRad
            val dLon = (lon - originLon) * degToRad
            val east = dLon * 6_378_137.0 * cos(originLat * degToRad)
            val north = dLat * 6_371_000.0
            return east to north
        }
    }
}
