package io.spectrafield.research.hardware

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.rtt.RangingRequest
import android.net.wifi.rtt.RangingResult
import android.net.wifi.rtt.RangingResultCallback
import android.net.wifi.rtt.WifiRttManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.StationarySample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class LiveRfSnapshot(
    val latestEmitters: List<RfObservation> = emptyList(),
    val connectedRssiDbm: Int? = null,
    val connectedSsid: String? = null,
    val connectedFreqMhz: Int? = null,
    val connectedLinkSpeedMbps: Int? = null,
    val wifi24Count: Int = 0,
    val wifi5Count: Int = 0,
    val wifi6Count: Int = 0,
    val bleCount: Int = 0,
    val rttRangedCount: Int = 0,
    val measuredScanIntervalSec: Double = 0.0,
    val blePacketsPerSec: Double = 0.0,
    val stationaryHistory: List<StationarySample> = emptyList()
)

/**
 * Dual-Spectrum RF Telemetry Collector for Samsung Galaxy S25:
 * - Tri-Band Wi-Fi (2.4 / 5 / 6 GHz Wi-Fi 7 802.11be) scan sweeps
 * - High-rate (4 Hz) unthrottled connected Wi-Fi link sampling
 * - IEEE 802.11mc/az Fine Timing Measurement (Wi-Fi RTT) time-of-flight ranging
 * - Unthrottled Bluetooth 5.4 LE Low-Latency ambient radio scanning
 * - Stationary multipath Allan deviation & Fresnel perturbation analyzer
 */
class RfSpectrumCollector(private val context: Context) {

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val rttManager = appContext.getSystemService(Context.WIFI_RTT_RANGING_SERVICE) as? WifiRttManager
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pollJob: Job? = null
    private var receiverRegistered = false
    private var bleScanning = false
    private var bleScanner: BluetoothLeScanner? = null

    private val latestWifiByBssid = ConcurrentHashMap<String, RfObservation>()
    private val latestBleByMac = ConcurrentHashMap<String, RfObservation>()
    private val latestRttMeters = ConcurrentHashMap<String, Pair<Double, Double>>()
    private val blePacketCounter = AtomicInteger(0)

    private var lastWifiScanDeliveryMs: Long = 0L
    private var measuredScanIntervalSec: Double = 0.0

    // Rolling buffers for stationary multipath interferometry
    private val connectedRssiWindow = ArrayDeque<Double>(40)
    private val stationarySeries = ArrayDeque<StationarySample>(180)

    private val _snapshot = MutableStateFlow(LiveRfSnapshot())
    val snapshot: StateFlow<LiveRfSnapshot> = _snapshot.asStateFlow()

    var currentSessionId: String = "live"
    var currentPoseIdProvider: () -> Int = { 0 }
    var stillnessScoreProvider: () -> Double = { 1.0 }
    var onBatchCaptured: ((List<RfObservation>) -> Unit)? = null

    private val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                val now = System.currentTimeMillis()
                if (lastWifiScanDeliveryMs > 0L) {
                    val dt = (now - lastWifiScanDeliveryMs) / 1000.0
                    if (dt in 0.3..120.0) {
                        measuredScanIntervalSec = if (measuredScanIntervalSec <= 0.0) dt
                        else 0.65 * measuredScanIntervalSec + 0.35 * dt
                    }
                }
                lastWifiScanDeliveryMs = now
                harvestWifiScanResults()
            }
        }
    }

    private val bleScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
            blePacketCounter.incrementAndGet()
            val device = result.device ?: return
            val mac = device.address ?: return
            val now = System.currentTimeMillis()

            val devName = if (hasBleConnectPermission()) {
                runCatching { device.name }.getOrNull()
            } else null
            val recordName = result.scanRecord?.deviceName
            val cleanLabel = (devName ?: recordName)?.takeIf { it.isNotBlank() }
                ?: "BLE-${mac.takeLast(5)}"

            val txPower = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                result.txPower != android.bluetooth.le.ScanResult.TX_POWER_NOT_PRESENT
            ) {
                result.txPower
            } else {
                result.scanRecord?.txPowerLevel?.takeIf { it in -100..20 }
            }

            val phyLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                when (result.primaryPhy) {
                    1 -> "BLE 5.4 1M"
                    2 -> "BLE 5.4 2M"
                    3 -> "BLE 5.4 Coded"
                    else -> "BLE 5.4"
                }
            } else "BLE"

            val obs = RfObservation(
                sessionId = currentSessionId,
                poseId = currentPoseIdProvider(),
                timestampMs = now,
                emitterId = "ble:$mac",
                label = cleanLabel,
                protocol = RadioProtocol.BLE_5,
                frequencyMhz = 2440,
                channelWidthMhz = 2,
                standardLabel = phyLabel,
                rssiDbm = result.rssi,
                advertisedTxPowerDbm = txPower,
                isConnectedLink = false
            )
            latestBleByMac[obs.emitterId] = obs
        }
    }

    fun start(sessionId: String) {
        currentSessionId = sessionId
        registerWifiReceiverSafe()
        startBleScanSafe()

        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            var tick = 0
            // Trigger immediate scan read
            harvestWifiScanResults()
            requestActiveWifiScanSafe()

            while (isActive) {
                delay(250L) // 4 Hz connected-link & telemetry heartbeat
                tick++

                // 1. Sample unthrottled connected Wi-Fi link at 4 Hz
                val connObs = sampleConnectedWifiLink()

                // 2. Every 1.0s: update BLE packet rate, stationary multipath metrics & UI snapshot
                if (tick % 4 == 0) {
                    val blePps = blePacketCounter.getAndSet(0).toDouble()
                    pruneStaleEmitters()
                    updateStationaryMetrics(connObs?.rssiDbm)
                    publishSnapshot(blePps, connObs)
                }

                // 3. Every 2.0s: request active Wi-Fi scan (runs at 2s if Developer Option throttling is OFF, or 30s if ON)
                if (tick % 8 == 0) {
                    requestActiveWifiScanSafe()
                }
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        stopBleScanSafe()
        unregisterWifiReceiverSafe()
    }

    /**
     * Captures a synchronized multi-protocol RF fingerprint snapshot for a specific trajectory pose.
     */
    fun capturePoseFingerprint(poseId: Int): List<RfObservation> {
        val now = System.currentTimeMillis()
        val freshnessCutoff = now - 25_000L
        val combined = ArrayList<RfObservation>(latestWifiByBssid.size + latestBleByMac.size)

        for (obs in latestWifiByBssid.values) {
            if (obs.timestampMs >= freshnessCutoff) {
                combined.add(obs.copy(sessionId = currentSessionId, poseId = poseId, timestampMs = now))
            }
        }
        // Keep top 24 strongest recent BLE transmitters per pose so transient random-MAC noise stays bounded
        val freshBle = latestBleByMac.values
            .filter { it.timestampMs >= now - 8_000L && it.rssiDbm >= -93 }
            .sortedByDescending { it.rssiDbm }
            .take(24)
        for (obs in freshBle) {
            combined.add(obs.copy(sessionId = currentSessionId, poseId = poseId, timestampMs = now))
        }

        if (combined.isNotEmpty()) {
            onBatchCaptured?.invoke(combined)
        }
        return combined
    }

    private fun registerWifiReceiverSafe() {
        if (receiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                wifiScanReceiver,
                IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
        }
    }

    private fun unregisterWifiReceiverSafe() {
        if (!receiverRegistered) return
        runCatching {
            appContext.unregisterReceiver(wifiScanReceiver)
        }
        receiverRegistered = false
    }

    @SuppressLint("MissingPermission")
    private fun requestActiveWifiScanSafe() {
        if (!hasLocationPermission()) return
        runCatching {
            @Suppress("DEPRECATION")
            wifiManager?.startScan()
        }
    }

    @SuppressLint("MissingPermission")
    private fun harvestWifiScanResults() {
        if (!hasLocationPermission()) return
        val results = runCatching { wifiManager?.scanResults }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        val poseId = currentPoseIdProvider()

        val rttCandidates = ArrayList<ScanResult>()

        for (sr in results) {
            val bssid = sr.BSSID?.lowercase() ?: continue
            if (bssid == "02:00:00:00:00:00") continue

            val freq = sr.frequency
            val protocol = classifyWifiBand(freq)
            val widthMhz = decodeChannelWidthMhz(sr.channelWidth)
            val stdLabel = decodeWifiStandard(sr)
            val ssid = extractSsid(sr)
            val rttPair = latestRttMeters["wifi:$bssid"]

            val obs = RfObservation(
                sessionId = currentSessionId,
                poseId = poseId,
                timestampMs = now,
                emitterId = "wifi:$bssid",
                label = ssid,
                protocol = protocol,
                frequencyMhz = freq,
                channelWidthMhz = widthMhz,
                standardLabel = stdLabel,
                rssiDbm = sr.level,
                rttDistanceMeters = rttPair?.first,
                rttStdDevMeters = rttPair?.second,
                isConnectedLink = false
            )
            latestWifiByBssid[obs.emitterId] = obs

            if (sr.is80211mcResponder) {
                rttCandidates.add(sr)
            }
        }

        if (rttCandidates.isNotEmpty()) {
            triggerWifiRttRanging(rttCandidates)
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerWifiRttRanging(responders: List<ScanResult>) {
        val mgr = rttManager ?: return
        if (!hasLocationPermission() || !hasNearbyWifiPermission()) return
        if (runCatching { mgr.isAvailable }.getOrDefault(false).not()) return

        runCatching {
            val maxPeers = RangingRequest.getMaxPeers().coerceAtLeast(1)
            val request = RangingRequest.Builder()
                .addAccessPoints(responders.sortedByDescending { it.level }.take(maxPeers))
                .build()

            mgr.startRanging(request, ContextCompat.getMainExecutor(appContext), object : RangingResultCallback() {
                override fun onRangingFailure(code: Int) = Unit

                override fun onRangingResults(results: MutableList<RangingResult>) {
                    for (rr in results) {
                        if (rr.status == RangingResult.STATUS_SUCCESS) {
                            val mac = rr.macAddress?.toString()?.lowercase() ?: continue
                            val distM = rr.distanceMm / 1000.0
                            val stdM = rr.distanceStdDevMm / 1000.0
                            if (distM in 0.05..250.0) {
                                val key = "wifi:$mac"
                                latestRttMeters[key] = distM to stdM
                                latestWifiByBssid[key]?.let { prev ->
                                    latestWifiByBssid[key] = prev.copy(
                                        rttDistanceMeters = distM,
                                        rttStdDevMeters = stdM
                                    )
                                }
                            }
                        }
                    }
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    private fun sampleConnectedWifiLink(): RfObservation? {
        val info: WifiInfo? = runCatching {
            val net = connectivityManager?.activeNetwork
            val caps = net?.let { connectivityManager.getNetworkCapabilities(it) }
            val transportWifi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                caps?.transportInfo as? WifiInfo
            } else null
            @Suppress("DEPRECATION")
            transportWifi ?: wifiManager?.connectionInfo
        }.getOrNull()

        if (info == null || info.networkId == -1) return null
        val rssi = info.rssi
        if (rssi !in -120..-15) return null

        val rawBssid = runCatching { info.bssid?.lowercase() }.getOrNull()
        val bssid = if (rawBssid.isNullOrBlank() || rawBssid == "02:00:00:00:00:00") {
            "connected-ap"
        } else rawBssid

        val freq = if (info.frequency > 0) info.frequency else 5200
        val rawSsid = runCatching { info.ssid?.trim('"') }.getOrNull()
        val label = if (rawSsid.isNullOrBlank() || rawSsid == "<unknown ssid>") {
            latestWifiByBssid["wifi:$bssid"]?.label ?: "Connected AP"
        } else rawSsid

        if (connectedRssiWindow.size >= 32) connectedRssiWindow.removeFirst()
        connectedRssiWindow.addLast(rssi.toDouble())

        val key = "wifi:$bssid"
        val prev = latestWifiByBssid[key]
        val obs = RfObservation(
            sessionId = currentSessionId,
            poseId = currentPoseIdProvider(),
            timestampMs = System.currentTimeMillis(),
            emitterId = key,
            label = label,
            protocol = classifyWifiBand(freq),
            frequencyMhz = freq,
            channelWidthMhz = prev?.channelWidthMhz ?: 80,
            standardLabel = prev?.standardLabel ?: "Connected Link (${info.linkSpeed} Mbps)",
            rssiDbm = rssi,
            rttDistanceMeters = latestRttMeters[key]?.first,
            rttStdDevMeters = latestRttMeters[key]?.second,
            isConnectedLink = true
        )
        latestWifiByBssid[key] = obs
        return obs
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanSafe() {
        if (bleScanning || !hasBleScanPermission()) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return

        runCatching {
            val scanner = adapter.bluetoothLeScanner ?: return
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                settingsBuilder.setLegacy(false)
            }
            scanner.startScan(null, settingsBuilder.build(), bleScanCallback)
            bleScanner = scanner
            bleScanning = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScanSafe() {
        if (!bleScanning) return
        runCatching {
            bleScanner?.stopScan(bleScanCallback)
        }
        bleScanner = null
        bleScanning = false
    }

    private fun pruneStaleEmitters() {
        val now = System.currentTimeMillis()
        latestBleByMac.entries.removeIf { now - it.value.timestampMs > 18_000L }
        latestWifiByBssid.entries.removeIf { now - it.value.timestampMs > 60_000L }
    }

    private fun updateStationaryMetrics(connectedRssi: Int?) {
        val now = System.currentTimeMillis()
        val wifiVals = latestWifiByBssid.values.map { it.rssiDbm.toDouble() }
        val bleVals = latestBleByMac.values.map { it.rssiDbm.toDouble() }

        val meanWifi = if (wifiVals.isNotEmpty()) wifiVals.average() else (connectedRssi?.toDouble() ?: -75.0)
        val meanBle = if (bleVals.isNotEmpty()) bleVals.average() else -85.0
        val connVal = connectedRssi?.toDouble() ?: meanWifi

        // Multipath variance & overlapping Allan deviation sigma_y(tau) on 4 Hz connected link
        val window = connectedRssiWindow.toList()
        var variance = 0.0
        var allanSum = 0.0
        if (window.size >= 4) {
            val m = window.average()
            for (v in window) {
                val d = v - m
                variance += d * d
            }
            variance /= window.size

            for (i in 1 until window.size) {
                val diff = window[i] - window[i - 1]
                allanSum += diff * diff
            }
            allanSum /= (2.0 * (window.size - 1))
        }
        val allanDev = sqrt(max(0.0, allanSum))
        val stillness = stillnessScoreProvider()

        // Fresnel Perturbation Index: elevated RSSI multipath variance WHILE phone IMU is completely stationary
        val perturbation = (stillness * sqrt(variance) * 1.8).coerceIn(0.0, 10.0)

        val sample = StationarySample(
            timestampMs = now,
            connectedRssiDbm = connVal,
            meanWifiRssiDbm = meanWifi,
            meanBleRssiDbm = meanBle,
            multipathVarianceDb2 = variance,
            allanDeviationDb = allanDev,
            perturbationIndex = perturbation,
            imuStillnessScore = stillness
        )
        if (stationarySeries.size >= 150) stationarySeries.removeFirst()
        stationarySeries.addLast(sample)
    }

    private fun publishSnapshot(blePps: Double, connObs: RfObservation?) {
        val all = (latestWifiByBssid.values + latestBleByMac.values)
            .sortedByDescending { it.rssiDbm }

        var c24 = 0
        var c5 = 0
        var c6 = 0
        var cBle = 0
        var cRtt = 0
        for (o in all) {
            when (o.protocol) {
                RadioProtocol.WIFI_2_4 -> c24++
                RadioProtocol.WIFI_5 -> c5++
                RadioProtocol.WIFI_6 -> c6++
                RadioProtocol.BLE_5 -> cBle++
            }
            if (o.rttDistanceMeters != null) cRtt++
        }

        val linkSpeed = runCatching {
            @Suppress("DEPRECATION")
            wifiManager?.connectionInfo?.linkSpeed?.takeIf { it > 0 }
        }.getOrNull()

        _snapshot.value = LiveRfSnapshot(
            latestEmitters = all.take(80),
            connectedRssiDbm = connObs?.rssiDbm,
            connectedSsid = connObs?.label,
            connectedFreqMhz = connObs?.frequencyMhz,
            connectedLinkSpeedMbps = linkSpeed,
            wifi24Count = c24,
            wifi5Count = c5,
            wifi6Count = c6,
            bleCount = cBle,
            rttRangedCount = cRtt,
            measuredScanIntervalSec = measuredScanIntervalSec,
            blePacketsPerSec = blePps,
            stationaryHistory = stationarySeries.toList()
        )
    }

    private fun classifyWifiBand(freqMhz: Int): RadioProtocol = when {
        freqMhz >= 5925 -> RadioProtocol.WIFI_6
        freqMhz >= 4900 -> RadioProtocol.WIFI_5
        else -> RadioProtocol.WIFI_2_4
    }

    private fun decodeChannelWidthMhz(cw: Int): Int = when (cw) {
        ScanResult.CHANNEL_WIDTH_20MHZ -> 20
        ScanResult.CHANNEL_WIDTH_40MHZ -> 40
        ScanResult.CHANNEL_WIDTH_80MHZ -> 80
        ScanResult.CHANNEL_WIDTH_160MHZ, ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> 160
        5 -> 320 // ScanResult.CHANNEL_WIDTH_320MHZ (Wi-Fi 7 / API 33+)
        else -> 20
    }

    private fun decodeWifiStandard(sr: ScanResult): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return when (sr.wifiStandard) {
                8 -> "802.11be (Wi-Fi 7)" // WIFI_STANDARD_11BE
                ScanResult.WIFI_STANDARD_11AX -> "802.11ax (Wi-Fi 6/6E)"
                ScanResult.WIFI_STANDARD_11AC -> "802.11ac (Wi-Fi 5)"
                ScanResult.WIFI_STANDARD_11N -> "802.11n (Wi-Fi 4)"
                ScanResult.WIFI_STANDARD_LEGACY -> "802.11a/b/g"
                else -> "802.11"
            }
        }
        return "802.11"
    }

    private fun extractSsid(sr: ScanResult): String {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sr.wifiSsid?.toString()?.trim('"')
        } else {
            @Suppress("DEPRECATION")
            sr.SSID?.trim('"')
        }
        return if (raw.isNullOrBlank()) "<Hidden-${abs(sr.BSSID.hashCode() % 999)}>" else raw
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasNearbyWifiPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else true

    private fun hasBleScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else hasLocationPermission()

    private fun hasBleConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true
}
