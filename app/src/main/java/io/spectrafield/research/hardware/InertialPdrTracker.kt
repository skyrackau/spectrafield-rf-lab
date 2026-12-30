package io.spectrafield.research.hardware

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class LiveInertialState(
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0,
    val headingRad: Double = 0.0,
    val stepCount: Int = 0,
    val lastStrideMeters: Double = 0.72,
    val pressureHpa: Double? = null,
    val stillnessScore: Double = 1.0
)

/**
 * 6-DOF Pedestrian Dead Reckoning (PDR) & Barometric Altimeter.
 * Combines hardware TYPE_STEP_DETECTOR with a biomechanical Weinberg accelerometer
 * peak-to-peak stride fallback so step tracking functions reliably even without
 * hardware step interrupts.
 */
class InertialPdrTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val _state = MutableStateFlow(LiveInertialState())
    val state: StateFlow<LiveInertialState> = _state.asStateFlow()

    private var isRunning = false
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val gravityReading = FloatArray(3)
    private val magnetReading = FloatArray(3)
    private var hasRotationVector = false

    private var initialHeadingOffsetRad: Double? = null
    private var baselinePressureHpa: Double? = null
    private var filteredPressureHpa: Double? = null

    // Biomechanical Weinberg step & stillness estimator state
    private var lastHardwareStepMs: Long = 0L
    private var lastAccelStepMs: Long = 0L
    private val accelWindow = ArrayDeque<Double>(48)
    private var filteredDynMag = 0.0
    private var prevFilteredDynMag = 0.0
    private var rising = false
    private var cycleMaxAcc = 9.81
    private var cycleMinAcc = 9.81

    var onStepDetected: ((LiveInertialState) -> Unit)? = null

    fun start(resetOrigin: Boolean = false) {
        if (resetOrigin) {
            reset()
        }
        if (isRunning) return
        isRunning = true

        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        hasRotationVector = rotSensor != null
        if (rotSensor != null) {
            sensorManager.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
            sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }

        // Always register accelerometer for stillness variance & Weinberg stride estimation
        if (rotSensor != null) {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }

        // Hardware step detector (if ACTIVITY_RECOGNITION permission is granted)
        runCatching {
            sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
            }
        }

        // Barometer for 3D / multi-floor relative elevation
        sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
    }

    fun reset() {
        initialHeadingOffsetRad = null
        baselinePressureHpa = null
        filteredPressureHpa = null
        accelWindow.clear()
        _state.value = LiveInertialState()
    }

    /**
     * Allows a field researcher to tap a known floorplan landmark or coordinate
     * to pin ground-truth position during a survey walk.
     */
    fun anchorPosition(xMeters: Double, yMeters: Double) {
        _state.value = _state.value.copy(x = xMeters, y = yMeters)
    }

    /**
     * Allows advancing one simulated/manual calibration step along current heading.
     */
    fun manualStep(strideMeters: Double = 0.72) {
        advanceStep(strideMeters)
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
                    if (baselinePressureHpa == null) {
                        baselinePressureHpa = smoothed
                    }
                    val p0 = baselinePressureHpa ?: smoothed
                    // International barometric hypsometric equation (meters)
                    val relZ = 44330.0 * (1.0 - (smoothed / p0).pow(0.190295))
                    _state.value = _state.value.copy(pressureHpa = smoothed, z = relZ)
                }
            }
        }
    }

    private fun updateHeading(rawAzimuthRad: Double) {
        if (initialHeadingOffsetRad == null) {
            initialHeadingOffsetRad = rawAzimuthRad
        }
        // Convert azimuth (0 = North, +pi/2 = East) into standard Cartesian survey frame (+X = East, +Y = North)
        val mathHeading = (Math.PI / 2.0) - rawAzimuthRad
        _state.value = _state.value.copy(headingRad = mathHeading)
    }

    private fun processAccelerometer(ax: Double, ay: Double, az: Double) {
        val mag = sqrt(ax * ax + ay * ay + az * az)
        if (accelWindow.size >= 40) accelWindow.removeFirst()
        accelWindow.addLast(mag)

        // Compute rolling variance for stationary multipath RF experiment
        val mean = accelWindow.average()
        var variance = 0.0
        for (v in accelWindow) {
            val d = v - mean
            variance += d * d
        }
        variance /= max(1, accelWindow.size)
        // stillness = 1.0 when completely motionless on desk, -> 0.0 when moving
        val stillness = exp(-variance * 3.5).coerceIn(0.0, 1.0)
        _state.value = _state.value.copy(stillnessScore = stillness)

        cycleMaxAcc = max(cycleMaxAcc, mag)
        cycleMinAcc = min(cycleMinAcc, mag)

        // Low-pass dynamic magnitude around 1g for fallback step detection
        val dyn = mag - 9.80665
        prevFilteredDynMag = filteredDynMag
        filteredDynMag = 0.72 * filteredDynMag + 0.28 * dyn

        val now = System.currentTimeMillis()
        // Only trigger fallback step if hardware TYPE_STEP_DETECTOR hasn't fired recently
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

    private fun estimateWeinbergStride(): Double {
        val swing = (cycleMaxAcc - cycleMinAcc).coerceAtLeast(0.4)
        // Weinberg empirical stride formula: L = K * (A_max - A_min)^(1/4), K ~ 0.43
        return (0.43 * swing.pow(0.25)).coerceIn(0.48, 1.02)
    }

    private fun resetStrideCycle() {
        cycleMaxAcc = 9.81
        cycleMinAcc = 9.81
    }

    private fun advanceStep(strideMeters: Double) {
        val cur = _state.value
        val nx = cur.x + strideMeters * cos(cur.headingRad)
        val ny = cur.y + strideMeters * sin(cur.headingRad)
        val updated = cur.copy(
            x = nx,
            y = ny,
            stepCount = cur.stepCount + 1,
            lastStrideMeters = strideMeters
        )
        _state.value = updated
        onStepDetected?.invoke(updated)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
