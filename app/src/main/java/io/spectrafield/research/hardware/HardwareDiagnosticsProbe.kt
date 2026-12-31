package io.spectrafield.research.hardware

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.rtt.WifiRttManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import io.spectrafield.research.model.HardwareDiagnostics

class HardwareDiagnosticsProbe(private val context: Context) {

    private var lastHeadroomCheckMs: Long = 0L
    private var cachedHeadroom: Float? = null

    fun snapshot(
        measuredScanIntervalSec: Double = 0.0,
        blePacketsPerSec: Double = 0.0,
        gpsFixActive: Boolean = false,
        gpsAccuracyMeters: Float? = null
    ): HardwareDiagnostics {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val rttManager = context.applicationContext.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as? WifiRttManager
        val btManager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val powerManager = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val pm = context.packageManager

        val wifiEnabled = runCatching { wifiManager?.isWifiEnabled == true }.getOrDefault(false)
        val has6Ghz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { wifiManager?.is6GHzBandSupported == true }.getOrDefault(false)
        } else false

        val hasWifi7 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                wifiManager?.isWifiStandardSupported(ScanResult.WIFI_STANDARD_11BE) == true
            }.getOrDefault(false)
        } else false

        val hasRttHw = pm.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)
        val rttAvailable = runCatching { hasRttHw && rttManager?.isAvailable == true }.getOrDefault(false)

        val btAdapter = btManager?.adapter
        val bleEnabled = runCatching { btAdapter?.isEnabled == true }.getOrDefault(false)
        val hasCodedPhy = runCatching { btAdapter?.isLeCodedPhySupported == true }.getOrDefault(false)

        val hasBarometer = sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
        val hasStepDetector = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt() else 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 280) ?: 280
        val tempC = tempTenths / 10.0

        val thermalCode = runCatching {
            powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

        val now = System.currentTimeMillis()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && now - lastHeadroomCheckMs > 12_000L) {
            lastHeadroomCheckMs = now
            val hr = runCatching { powerManager?.getThermalHeadroom(10) }.getOrNull()
            if (hr != null && !hr.isNaN() && hr > 0f) {
                cachedHeadroom = hr
            }
        }

        val isThrottled = measuredScanIntervalSec <= 0.0 || measuredScanIntervalSec > 12.0

        return HardwareDiagnostics(
            deviceModel = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
            androidRelease = Build.VERSION.RELEASE ?: "15",
            sdkInt = Build.VERSION.SDK_INT,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            wifiEnabled = wifiEnabled,
            hasWifi6GhzSupport = has6Ghz,
            hasWifi7_11beSupport = hasWifi7,
            hasWifiRttHardware = hasRttHw,
            wifiRttAvailableNow = rttAvailable,
            bleEnabled = bleEnabled,
            hasBleCodedPhy = hasCodedPhy,
            hasBarometer = hasBarometer,
            hasHardwareStepDetector = hasStepDetector,
            isWifiScanThrottledEstimate = isThrottled,
            measuredWifiScanIntervalSec = measuredScanIntervalSec,
            blePacketsPerSec = blePacketsPerSec,
            batteryPercent = batteryPct,
            isCharging = isCharging,
            batteryTempCelsius = tempC,
            thermalStatusCode = thermalCode,
            thermalStatusLabel = thermalLabelFor(thermalCode),
            thermalHeadroom = cachedHeadroom,
            gpsFixActive = gpsFixActive,
            gpsAccuracyMeters = gpsAccuracyMeters
        )
    }

    companion object {
        fun thermalLabelFor(status: Int): String = when (status) {
            PowerManager.THERMAL_STATUS_NONE -> "NOMINAL"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE (50% THROTTLE)"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE (PAUSED)"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL (PAUSED)"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }
}
