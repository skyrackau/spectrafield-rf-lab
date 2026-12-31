package io.spectrafield.research.science

import io.spectrafield.research.data.ResearchDatabase
import io.spectrafield.research.hardware.LiveInertialState
import io.spectrafield.research.model.MobilityState
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.RoamingBreadcrumb
import io.spectrafield.research.model.SessionKind
import io.spectrafield.research.model.TrajectoryPose
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class RoamingStatusSnapshot(
    val isRoamingActive: Boolean = false,
    val activeZoneId: String? = null,
    val activeZoneTitle: String? = null,
    val activeZonePoseCount: Int = 0,
    val discoveredZonesCount: Int = 0,
    val totalBreadcrumbs: Int = 0,
    val statusDetail: String = "Idle"
)

/**
 * Online Spatial + RF-Graph Place Clusterer for Everywhere Roaming:
 * 1. Continuously logs city/suburb-scale RoamingBreadcrumbs across streets and transit.
 * 2. Ignores personal co-moving BLE wearables for place identity, using fixed Wi-Fi BSSID
 *    Szymkiewicz-Simpson overlap + spatial radius bounds (<= 65m) so indoor tomography grids
 *    always stay at crisp ~0.35m room resolution.
 * 3. Recognizes when the user returns to a previously visited place hours or days later,
 *    re-anchoring local coordinates via k-NN RF fingerprint matching and merging visits.
 */
class RoamingZoneManager(
    private val database: ResearchDatabase,
    private val onResetLocalZoneFrame: (Double, Double) -> Unit
) {

    private var activeZone: ResearchSession? = null
    private var activeNextPoseId: Int = 0
    private var activeZonePoseCount: Int = 0
    private var consecutiveLowOverlapTicks: Int = 0

    // Candidate staging buffer to verify a user actually entered/lingered in a place (not just sprinting past on a sidewalk)
    private var candidateSignature: Set<String> = emptySet()
    private var candidateLabelHint: String? = null
    private var candidateConfirmTicks: Int = 0

    private var lastCrumbEast: Double = Double.NaN
    private var lastCrumbNorth: Double = Double.NaN
    private var lastCrumbTimeMs: Long = 0L
    private var totalBreadcrumbsLogged: Int = 0

    fun currentZoneId(): String? = activeZone?.sessionId

    fun resetRuntimeState() {
        activeZone = null
        activeNextPoseId = 0
        activeZonePoseCount = 0
        consecutiveLowOverlapTicks = 0
        candidateSignature = emptySet()
        candidateConfirmTicks = 0
    }

    /**
     * Processes one synchronized GNSS+IMU + Dual-RF roaming heartbeat or footstep.
     */
    @Synchronized
    fun processRoamingSample(
        imu: LiveInertialState,
        liveObservations: List<RfObservation>,
        nowMs: Long = System.currentTimeMillis()
    ): RoamingStatusSnapshot {
        val dominantWifiBssids = extractPlaceSignatureBssids(liveObservations)
        val wifiCount = liveObservations.count { it.protocol != RadioProtocol.BLE_5 }
        val bleCount = liveObservations.count { it.protocol == RadioProtocol.BLE_5 }
        val peakRssi = liveObservations.maxOfOrNull { it.rssiDbm } ?: -95

        // 1. Vehicle Transit Gate: close any indoor micro-zone immediately so drive-by APs never smear room maps
        if (imu.mobilityState == MobilityState.TRANSIT_VEHICLE) {
            activeZone = null
            candidateConfirmTicks = 0
            maybeLogBreadcrumb(imu, wifiCount, bleCount, peakRssi, nowMs, force = false)
            return buildStatus("Vehicle transit (${"%.1f".format(imu.speedMps * 3.6f)} km/h) — logging macro corridor")
        }

        // 2. If currently inside an active Micro-Zone, check whether we are still inside or walked out
        val current = activeZone
        if (current != null) {
            val localRadius = hypot(imu.x, imu.y)
            val worldDist = if (current.worldEastMeters != null && current.worldNorthMeters != null) {
                hypot(imu.worldEastMeters - current.worldEastMeters, imu.worldNorthMeters - current.worldNorthMeters)
            } else localRadius

            val overlap = if (dominantWifiBssids.isNotEmpty() && current.signatureBssids.isNotEmpty()) {
                overlapCoefficient(dominantWifiBssids, current.signatureBssids)
            } else 1.0 // Do not evict during brief scan interval gaps if within physical radius

            if (overlap < 0.22 && dominantWifiBssids.isNotEmpty()) {
                consecutiveLowOverlapTicks++
            } else {
                consecutiveLowOverlapTicks = 0
            }

            val departed = localRadius > 65.0 ||
                worldDist > 85.0 ||
                (consecutiveLowOverlapTicks >= 2 && worldDist > 25.0)

            if (departed) {
                activeZone = null
                consecutiveLowOverlapTicks = 0
            } else {
                // Still inside active Micro-Zone -> append pose & RF observations and enrich zone signature
                appendPoseToActiveZone(current, imu, liveObservations, dominantWifiBssids, nowMs)
                maybeLogBreadcrumb(imu, wifiCount, bleCount, peakRssi, nowMs, force = false)
                return buildStatus("Mapping ${current.title} (${activeZonePoseCount} poses)")
            }
        }

        // 3. Not currently attached to a Micro-Zone: check if current RF environment matches a KNOWN place!
        if (dominantWifiBssids.isNotEmpty()) {
            val knownMatch = findMatchingExistingZone(dominantWifiBssids, imu)
            if (knownMatch != null) {
                resumeExistingZone(knownMatch, imu, liveObservations, dominantWifiBssids, nowMs)
                maybeLogBreadcrumb(imu, wifiCount, bleCount, peakRssi, nowMs, force = true)
                return buildStatus("Re-entered ${knownMatch.title} (Visit #${activeZone?.visitCount ?: 2})")
            }

            // 4. Otherwise check stability before spawning a brand-new Micro-Zone
            val candOverlap = if (candidateSignature.isNotEmpty()) {
                overlapCoefficient(dominantWifiBssids, candidateSignature)
            } else 0.0

            val indoorOrLingering = imu.mobilityState == MobilityState.INDOOR_WALK ||
                imu.mobilityState == MobilityState.STATIONARY

            if (candOverlap >= 0.35 || (candidateSignature.isEmpty() && indoorOrLingering)) {
                candidateConfirmTicks++
                candidateSignature = (candidateSignature + dominantWifiBssids).take(18).toSet()
                if (candidateLabelHint == null) {
                    candidateLabelHint = deriveHumanPlaceName(liveObservations)
                }
            } else {
                candidateSignature = dominantWifiBssids
                candidateLabelHint = deriveHumanPlaceName(liveObservations)
                candidateConfirmTicks = 1
            }

            // Spawn new auto Micro-Zone once RF signature is stable across >= 2 checks (or immediate indoor dwell with >=2 APs)
            if (candidateConfirmTicks >= 2 || (indoorOrLingering && dominantWifiBssids.size >= 2)) {
                val spawned = createNewMicroZone(imu, dominantWifiBssids, candidateLabelHint, nowMs)
                candidateConfirmTicks = 0
                candidateSignature = emptySet()
                candidateLabelHint = null
                appendPoseToActiveZone(spawned, imu, liveObservations, dominantWifiBssids, nowMs, isOriginAnchor = true)
                maybeLogBreadcrumb(imu, wifiCount, bleCount, peakRssi, nowMs, force = true)
                return buildStatus("Discovered ${spawned.title}")
            }
        }

        // Outdoor street / park transit between zones -> log macro trail breadcrumb
        maybeLogBreadcrumb(imu, wifiCount, bleCount, peakRssi, nowMs, force = false)
        return buildStatus("Outdoor roaming trail (${imu.mobilityState.label})")
    }

    private fun findMatchingExistingZone(
        currentBssids: Set<String>,
        imu: LiveInertialState
    ): ResearchSession? {
        val candidates = database.listSessions().filter {
            !it.isSyntheticBenchmark && it.signatureBssids.isNotEmpty()
        }
        var best: ResearchSession? = null
        var bestScore = 0.0

        for (s in candidates) {
            val overlap = overlapCoefficient(currentBssids, s.signatureBssids)
            if (overlap < 0.34) continue

            // Verify macro world distance isn't kilometers apart (protects against duplicate enterprise MAC patterns)
            if (s.worldEastMeters != null && s.worldNorthMeters != null && imu.latitude != null) {
                val dist = hypot(imu.worldEastMeters - s.worldEastMeters, imu.worldNorthMeters - s.worldNorthMeters)
                if (dist > 130.0) continue
            }

            if (overlap > bestScore) {
                bestScore = overlap
                best = s
            }
        }
        return best
    }

    private fun resumeExistingZone(
        existing: ResearchSession,
        imu: LiveInertialState,
        liveObservations: List<RfObservation>,
        dominantBssids: Set<String>,
        nowMs: Long
    ) {
        // Estimate re-entry local (x, y) coordinate inside existing zone via k-NN RF fingerprint matching!
        val (reentryX, reentryY) = estimateReentryCoordinateKnn(existing.sessionId, liveObservations)
        onResetLocalZoneFrame(reentryX, reentryY)

        val mergedSig = (existing.signatureBssids + dominantBssids).take(28).toSet()
        val newVisits = existing.visitCount + 1
        database.updateZoneSignatureAndVisit(
            sessionId = existing.sessionId,
            signatureBssids = mergedSig,
            visitCount = newVisits,
            markUnsolvedForRefresh = true
        )

        val updatedSession = existing.copy(
            visitCount = newVisits,
            signatureBssids = mergedSig,
            isSolved = false
        )
        activeZone = updatedSession
        activeNextPoseId = database.getMaxPoseId(existing.sessionId) + 1
        activeZonePoseCount = existing.poseCount

        val adjustedImu = imu.copy(x = reentryX, y = reentryY)
        appendPoseToActiveZone(updatedSession, adjustedImu, liveObservations, dominantBssids, nowMs, isOriginAnchor = false)
    }

    /**
     * Weighted k-NN RF Fingerprint Re-Localization: matches current live RSSI vector
     * against historical poses in a revisited Micro-Zone so multi-visit walks align in the same frame.
     */
    private fun estimateReentryCoordinateKnn(
        sessionId: String,
        liveObservations: List<RfObservation>
    ): Pair<Double, Double> {
        val bundle = database.loadSessionBundle(sessionId) ?: return 0.0 to 0.0
        if (bundle.poses.isEmpty() || bundle.observations.isEmpty() || liveObservations.isEmpty()) {
            return 0.0 to 0.0
        }

        val liveMap = liveObservations.associate { it.emitterId to it.rssiDbm }
        val obsByPose = bundle.observations.groupBy { it.poseId }
        val scoredPoses = ArrayList<Pair<TrajectoryPose, Double>>()

        for (pose in bundle.poses) {
            val histList = obsByPose[pose.poseId] ?: continue
            var shared = 0
            var sqDiff = 0.0
            for (ho in histList) {
                val lv = liveMap[ho.emitterId] ?: continue
                shared++
                val d = (lv - ho.rssiDbm).toDouble()
                sqDiff += d * d
            }
            if (shared >= 2) {
                val rmseDb = sqrt(sqDiff / shared)
                val weight = shared.toDouble() / (2.0 + rmseDb)
                scoredPoses.add(pose to weight)
            }
        }

        if (scoredPoses.isEmpty()) {
            val last = bundle.poses.last()
            return last.slamX to last.slamY
        }

        val topK = scoredPoses.sortedByDescending { it.second }.take(4)
        var wSum = 0.0
        var wx = 0.0
        var wy = 0.0
        for ((p, w) in topK) {
            wx += w * p.slamX
            wy += w * p.slamY
            wSum += w
        }
        return if (wSum > 0.0) (wx / wSum) to (wy / wSum) else 0.0 to 0.0
    }

    private fun createNewMicroZone(
        imu: LiveInertialState,
        dominantBssids: Set<String>,
        labelHint: String?,
        nowMs: Long
    ): ResearchSession {
        onResetLocalZoneFrame(0.0, 0.0)
        val sid = "zone_$nowMs"
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date(nowMs))
        val zoneCount = database.listSessions().count { it.sessionKind == SessionKind.AUTO_MICRO_ZONE } + 1
        val cleanName = labelHint?.let { "Zone #$zoneCount: $it" } ?: "Zone #$zoneCount ($timeStr)"

        val session = ResearchSession(
            sessionId = sid,
            title = cleanName,
            createdAtMs = nowMs,
            isSyntheticBenchmark = false,
            notes = "Auto-discovered Micro-Zone during Everywhere Roaming. Queued for 0.35m overnight idle tomography.",
            sessionKind = SessionKind.AUTO_MICRO_ZONE,
            anchorLatitude = imu.latitude,
            anchorLongitude = imu.longitude,
            worldEastMeters = imu.worldEastMeters,
            worldNorthMeters = imu.worldNorthMeters,
            visitCount = 1,
            signatureBssids = dominantBssids
        )
        database.createOrReplaceSession(session)
        activeZone = session
        activeNextPoseId = 0
        activeZonePoseCount = 0
        return session
    }

    private fun appendPoseToActiveZone(
        zone: ResearchSession,
        imu: LiveInertialState,
        liveObservations: List<RfObservation>,
        dominantBssids: Set<String>,
        nowMs: Long,
        isOriginAnchor: Boolean = false
    ) {
        val pid = activeNextPoseId++
        activeZonePoseCount++

        val pose = TrajectoryPose(
            poseId = pid,
            sessionId = zone.sessionId,
            timestampMs = nowMs,
            rawX = if (isOriginAnchor) 0.0 else imu.x,
            rawY = if (isOriginAnchor) 0.0 else imu.y,
            rawZ = imu.z,
            slamX = if (isOriginAnchor) 0.0 else imu.x,
            slamY = if (isOriginAnchor) 0.0 else imu.y,
            headingRad = imu.headingRad,
            stepCount = imu.stepCount,
            pressureHpa = imu.pressureHpa,
            isGroundTruthAnchor = isOriginAnchor,
            anchorLabel = if (isOriginAnchor) "Zone Entry" else null,
            latitude = imu.latitude,
            longitude = imu.longitude,
            gpsAccuracyMeters = imu.gpsAccuracyMeters,
            speedMps = imu.speedMps,
            mobilityState = imu.mobilityState
        )
        database.insertPose(pose)

        val taggedObs = liveObservations.map {
            it.copy(sessionId = zone.sessionId, poseId = pid, timestampMs = nowMs)
        }
        database.insertObservationsBatch(taggedObs)

        if (dominantBssids.isNotEmpty() && !zone.signatureBssids.containsAll(dominantBssids)) {
            val enriched = (zone.signatureBssids + dominantBssids).take(28).toSet()
            activeZone = zone.copy(signatureBssids = enriched)
            database.updateZoneSignatureAndVisit(
                sessionId = zone.sessionId,
                signatureBssids = enriched,
                visitCount = zone.visitCount,
                markUnsolvedForRefresh = true
            )
        }
    }

    private fun maybeLogBreadcrumb(
        imu: LiveInertialState,
        wifiCount: Int,
        bleCount: Int,
        peakRssi: Int,
        nowMs: Long,
        force: Boolean
    ) {
        val moved = if (lastCrumbEast.isNaN()) Double.POSITIVE_INFINITY
        else hypot(imu.worldEastMeters - lastCrumbEast, imu.worldNorthMeters - lastCrumbNorth)
        val dt = nowMs - lastCrumbTimeMs

        if (force || moved >= 3.0 || dt >= 10_000L) {
            lastCrumbEast = imu.worldEastMeters
            lastCrumbNorth = imu.worldNorthMeters
            lastCrumbTimeMs = nowMs
            totalBreadcrumbsLogged++

            database.insertRoamingBreadcrumb(
                RoamingBreadcrumb(
                    timestampMs = nowMs,
                    eastMeters = imu.worldEastMeters,
                    northMeters = imu.worldNorthMeters,
                    latitude = imu.latitude,
                    longitude = imu.longitude,
                    gpsAccuracyMeters = imu.gpsAccuracyMeters,
                    speedMps = imu.speedMps,
                    mobilityState = imu.mobilityState,
                    wifiCount = wifiCount,
                    bleCount = bleCount,
                    peakRssiDbm = peakRssi,
                    activeZoneId = activeZone?.sessionId,
                    activeZoneTitle = activeZone?.title
                )
            )
        }
    }

    private fun buildStatus(detail: String): RoamingStatusSnapshot {
        val zoneCount = database.listSessions().count { it.sessionKind == SessionKind.AUTO_MICRO_ZONE }
        return RoamingStatusSnapshot(
            isRoamingActive = true,
            activeZoneId = activeZone?.sessionId,
            activeZoneTitle = activeZone?.title,
            activeZonePoseCount = activeZonePoseCount,
            discoveredZonesCount = zoneCount,
            totalBreadcrumbs = totalBreadcrumbsLogged,
            statusDetail = detail
        )
    }

    companion object {
        /**
         * Extracts fixed infrastructure BSSIDs (ignoring personal co-moving BLE wearables
         * unless zero Wi-Fi infrastructure exists).
         */
        fun extractPlaceSignatureBssids(observations: List<RfObservation>): Set<String> {
            val strongWifi = observations
                .filter { it.protocol != RadioProtocol.BLE_5 && it.rssiDbm >= -83 }
                .sortedByDescending { it.rssiDbm }
                .take(16)
                .map { it.emitterId }
                .toSet()

            if (strongWifi.isNotEmpty()) return strongWifi

            return observations
                .filter { it.protocol == RadioProtocol.BLE_5 && it.rssiDbm >= -73 }
                .sortedByDescending { it.rssiDbm }
                .take(6)
                .map { it.emitterId }
                .toSet()
        }

        /**
         * Szymkiewicz-Simpson Overlap Coefficient: |A ∩ B| / min(|A|, |B|).
         * Robust to partial Wi-Fi scan results across adjacent rooms of the same building.
         */
        fun overlapCoefficient(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            var inter = 0
            val smaller = if (a.size <= b.size) a else b
            val larger = if (a.size <= b.size) b else a
            for (item in smaller) {
                if (larger.contains(item)) inter++
            }
            return inter.toDouble() / max(1, min(a.size, b.size)).toDouble()
        }

        private fun deriveHumanPlaceName(observations: List<RfObservation>): String? {
            return observations
                .filter {
                    it.protocol != RadioProtocol.BLE_5 &&
                        !it.label.startsWith("<Hidden") &&
                        it.label != "Connected AP" &&
                        it.label.length >= 3
                }
                .maxByOrNull { it.rssiDbm }
                ?.label
                ?.take(20)
        }
    }
}
