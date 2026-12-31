package io.spectrafield.research.model

import kotlinx.serialization.Serializable

@Serializable
enum class RadioProtocol(val shortLabel: String, val centerBandGhz: Double) {
    WIFI_2_4("Wi-Fi 2.4G", 2.44),
    WIFI_5("Wi-Fi 5G", 5.50),
    WIFI_6("Wi-Fi 6G (6E/7)", 6.40),
    BLE_5("BLE 5.4", 2.44);

    val dielectricMultiplier: Double
        get() = when (this) {
            WIFI_6 -> 1.65
            WIFI_5 -> 1.38
            WIFI_2_4 -> 1.00
            BLE_5 -> 0.95
        }
}

@Serializable
enum class MobilityState(val label: String) {
    STATIONARY("Stationary"),
    INDOOR_WALK("Indoor PDR"),
    OUTDOOR_WALK("Outdoor GNSS+IMU"),
    TRANSIT_VEHICLE("Vehicle Transit")
}

@Serializable
enum class SessionKind(val badge: String) {
    AUTO_MICRO_ZONE("AUTO ZONE"),
    MANUAL_SURVEY("SURVEY"),
    DIGITAL_TWIN("BENCHMARK")
}

@Serializable
data class RfObservation(
    val id: Long = 0L,
    val sessionId: String,
    val poseId: Int,
    val timestampMs: Long,
    val emitterId: String,
    val label: String,
    val protocol: RadioProtocol,
    val frequencyMhz: Int,
    val channelWidthMhz: Int,
    val standardLabel: String,
    val rssiDbm: Int,
    val advertisedTxPowerDbm: Int? = null,
    val rttDistanceMeters: Double? = null,
    val rttStdDevMeters: Double? = null,
    val isConnectedLink: Boolean = false
)

@Serializable
data class TrajectoryPose(
    val poseId: Int,
    val sessionId: String,
    val timestampMs: Long,
    val rawX: Double,
    val rawY: Double,
    val rawZ: Double,
    val slamX: Double,
    val slamY: Double,
    val headingRad: Double,
    val stepCount: Int,
    val pressureHpa: Double? = null,
    val isGroundTruthAnchor: Boolean = false,
    val anchorLabel: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val gpsAccuracyMeters: Float? = null,
    val speedMps: Float? = null,
    val mobilityState: MobilityState = MobilityState.INDOOR_WALK
)

/**
 * Macro-scale breadcrumb logged continuously during Everywhere Roaming
 * across streets, transit corridors, and visited buildings (spanning meters to tens of km).
 */
@Serializable
data class RoamingBreadcrumb(
    val id: Long = 0L,
    val timestampMs: Long,
    val eastMeters: Double,
    val northMeters: Double,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val gpsAccuracyMeters: Float? = null,
    val speedMps: Float = 0f,
    val mobilityState: MobilityState = MobilityState.OUTDOOR_WALK,
    val wifiCount: Int = 0,
    val bleCount: Int = 0,
    val peakRssiDbm: Int = -90,
    val activeZoneId: String? = null,
    val activeZoneTitle: String? = null
)

@Serializable
data class StationarySample(
    val timestampMs: Long,
    val connectedRssiDbm: Double,
    val meanWifiRssiDbm: Double,
    val meanBleRssiDbm: Double,
    val multipathVarianceDb2: Double,
    val allanDeviationDb: Double,
    val perturbationIndex: Double,
    val imuStillnessScore: Double
)

@Serializable
data class EstimatedEmitter(
    val emitterId: String,
    val label: String,
    val protocol: RadioProtocol,
    val frequencyMhz: Int,
    val x: Double,
    val y: Double,
    val confidenceRadius95m: Double,
    val p0Dbm: Double,
    val pathLossExponentGamma: Double,
    val shadowSigmaDb: Double,
    val observationCount: Int,
    val rttObservationCount: Int,
    val groundTruthX: Double? = null,
    val groundTruthY: Double? = null
)

@Serializable
data class LoopClosureEdge(
    val poseIdA: Int,
    val poseIdB: Int,
    val rfCosineSimilarity: Double,
    val driftCorrectedMeters: Double
)

@Serializable
data class WallSegment(
    val x1: Double,
    val y1: Double,
    val x2: Double,
    val y2: Double,
    val attenuationDb5Ghz: Double,
    val materialLabel: String
)

@Serializable
data class TomographyResult(
    val sessionId: String,
    val computedAtMs: Long,
    val computeDurationMs: Long,
    val totalIterations: Int,
    val estimatedMflops: Double,
    val workerThreadsUsed: Int,
    val gridCols: Int,
    val gridRows: Int,
    val originX: Double,
    val originY: Double,
    val cellSizeMeters: Double,
    val attenuationGridDbPerM: List<Float>,
    val gpMeanDbmGrid: List<Float>,
    val gpStdDbGrid: List<Float>,
    val shannonCapacityMbpsGrid: List<Float>,
    val optimalNodeX: Double,
    val optimalNodeY: Double,
    val optimalMeanCapacityMbps: Double,
    val activeLearningTargetX: Double,
    val activeLearningTargetY: Double,
    val estimatedEmitters: List<EstimatedEmitter>,
    val loopClosures: List<LoopClosureEdge>,
    val meanSlamCorrectionMeters: Double,
    val syntheticWalls: List<WallSegment> = emptyList(),
    val apLocalizationRmseMeters: Double? = null
)

@Serializable
data class ResearchSession(
    val sessionId: String,
    val title: String,
    val createdAtMs: Long,
    val isSyntheticBenchmark: Boolean,
    val notes: String,
    val poseCount: Int = 0,
    val rfSampleCount: Int = 0,
    val uniqueEmitterCount: Int = 0,
    val isSolved: Boolean = false,
    val sessionKind: SessionKind = if (isSyntheticBenchmark) SessionKind.DIGITAL_TWIN else SessionKind.MANUAL_SURVEY,
    val anchorLatitude: Double? = null,
    val anchorLongitude: Double? = null,
    val worldEastMeters: Double? = null,
    val worldNorthMeters: Double? = null,
    val visitCount: Int = 1,
    val signatureBssids: Set<String> = emptySet()
)

@Serializable
data class HardwareDiagnostics(
    val deviceModel: String = "Samsung Android",
    val androidRelease: String = "15",
    val sdkInt: Int = 35,
    val cpuCores: Int = 8,
    val wifiEnabled: Boolean = false,
    val hasWifi6GhzSupport: Boolean = false,
    val hasWifi7_11beSupport: Boolean = false,
    val hasWifiRttHardware: Boolean = false,
    val wifiRttAvailableNow: Boolean = false,
    val bleEnabled: Boolean = false,
    val hasBleCodedPhy: Boolean = false,
    val hasBarometer: Boolean = false,
    val hasHardwareStepDetector: Boolean = false,
    val isWifiScanThrottledEstimate: Boolean = true,
    val measuredWifiScanIntervalSec: Double = 0.0,
    val blePacketsPerSec: Double = 0.0,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val batteryTempCelsius: Double = 28.0,
    val thermalStatusCode: Int = 0,
    val thermalStatusLabel: String = "NOMINAL",
    val thermalHeadroom: Float? = null,
    val gpsFixActive: Boolean = false,
    val gpsAccuracyMeters: Float? = null
)

data class ComputeProgressState(
    val isRunning: Boolean = false,
    val sessionId: String? = null,
    val stageName: String = "Idle",
    val stageIndex: Int = 0,
    val totalStages: Int = 4,
    val iteration: Int = 0,
    val maxIterations: Int = 1,
    val progressFraction: Float = 0f,
    val activeThreads: Int = 1,
    val thermalStatusLabel: String = "NOMINAL",
    val batteryTempCelsius: Double = 28.0,
    val throughputLabel: String = "",
    val logLines: List<String> = emptyList()
)

@Serializable
data class FullSessionExportBundle(
    val exportedAtIso: String,
    val appVersion: String,
    val hardwareSnapshot: HardwareDiagnostics,
    val session: ResearchSession,
    val poses: List<TrajectoryPose>,
    val rfObservations: List<RfObservation>,
    val tomographyResult: TomographyResult?,
    val roamingTrailSample: List<RoamingBreadcrumb> = emptyList()
)
