package io.spectrafield.research.science

import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.model.WallSegment
import java.util.Random
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class SyntheticDataset(
    val session: ResearchSession,
    val poses: List<TrajectoryPose>,
    val observations: List<RfObservation>,
    val groundTruthWalls: List<WallSegment>,
    val groundTruthEmitters: Map<String, Pair<Double, Double>>
)

/**
 * Physics-grounded Digital Twin RF propagation generator.
 * Simulates an 18m x 14m multi-room research facility with dielectric walls,
 * tri-band Wi-Fi (2.4 / 5 / 6 GHz + 802.11mc RTT) and BLE 5.4 emitters, and
 * a drifted inertial walk containing corridor loop closures.
 */
object SyntheticFloorplanBenchmark {

    fun generate(
        sessionId: String = "bench_${System.currentTimeMillis()}",
        seed: Long = 20261230L
    ): SyntheticDataset {
        val rng = Random(seed)
        val now = System.currentTimeMillis()

        // 18m x 14m research floorplan with interior concrete core, drywall partitions, and equipment wall
        val walls = listOf(
            // Exterior shell
            WallSegment(0.0, 0.0, 18.0, 0.0, 10.0, "Exterior Concrete"),
            WallSegment(18.0, 0.0, 18.0, 14.0, 10.0, "Exterior Concrete"),
            WallSegment(18.0, 14.0, 0.0, 14.0, 10.0, "Exterior Concrete"),
            WallSegment(0.0, 14.0, 0.0, 0.0, 10.0, "Exterior Concrete"),
            // Central horizontal corridor partitions (y = 5.5 and y = 8.5 with doorway gaps)
            WallSegment(0.0, 5.5, 6.2, 5.5, 6.5, "Reinforced Lab Wall"),
            WallSegment(8.0, 5.5, 14.2, 5.5, 6.5, "Reinforced Lab Wall"),
            WallSegment(15.8, 5.5, 18.0, 5.5, 5.0, "Drywall Partition"),
            WallSegment(0.0, 8.5, 4.5, 8.5, 5.5, "Drywall Partition"),
            WallSegment(6.5, 8.5, 12.5, 8.5, 9.5, "Concrete Utility Core"),
            WallSegment(14.3, 8.5, 18.0, 8.5, 5.5, "Drywall Partition"),
            // Vertical room dividers
            WallSegment(7.2, 0.0, 7.2, 5.5, 6.0, "Drywall Partition"),
            WallSegment(13.0, 0.0, 13.0, 5.5, 8.0, "Shielded Rack Wall"),
            WallSegment(9.5, 8.5, 9.5, 14.0, 9.0, "Concrete Utility Core")
        )

        data class TrueEmitter(
            val id: String,
            val label: String,
            val protocol: RadioProtocol,
            val freqMhz: Int,
            val widthMhz: Int,
            val std: String,
            val x: Double,
            val y: Double,
            val p0Dbm: Double,
            val gamma: Double,
            val hasRtt: Boolean,
            val txPowerAdv: Int? = null
        )

        val emitters = listOf(
            TrueEmitter("wifi:a0:25:01:00:00:01", "Lab-WiFi7-Core", RadioProtocol.WIFI_6, 6175, 320, "802.11be (Wi-Fi 7)", 3.2, 2.8, -36.0, 2.15, true),
            TrueEmitter("wifi:a0:25:01:00:00:02", "Lab-WiFi7-East", RadioProtocol.WIFI_6, 6415, 320, "802.11be (Wi-Fi 7)", 15.2, 11.4, -36.5, 2.18, false),
            TrueEmitter("wifi:a0:25:02:00:00:03", "Telemetry-5G-West", RadioProtocol.WIFI_5, 5220, 160, "802.11ax (Wi-Fi 6/6E)", 3.8, 11.6, -34.5, 2.08, true),
            TrueEmitter("wifi:a0:25:02:00:00:04", "Corridor-Mesh-5G", RadioProtocol.WIFI_5, 5540, 80, "802.11ax (Wi-Fi 6/6E)", 9.2, 7.0, -34.0, 2.02, false),
            TrueEmitter("wifi:a0:25:02:00:00:05", "Cleanroom-5G-SE", RadioProtocol.WIFI_5, 5745, 80, "802.11ac (Wi-Fi 5)", 15.6, 2.6, -35.0, 2.12, false),
            TrueEmitter("wifi:a0:25:03:00:00:06", "Facility-IoT-2.4G", RadioProtocol.WIFI_2_4, 2437, 20, "802.11ax (Wi-Fi 6/6E)", 10.4, 2.5, -31.0, 1.98, false),
            TrueEmitter("ble:b5:40:00:00:10:01", "BLE54-RefBeacon-A", RadioProtocol.BLE_5, 2440, 2, "BLE 5.4 2M", 5.6, 7.1, -41.0, 2.05, false, -41),
            TrueEmitter("ble:b5:40:00:00:10:02", "BLE54-RefBeacon-B", RadioProtocol.BLE_5, 2440, 2, "BLE 5.4 2M", 12.8, 7.0, -41.0, 2.05, false, -41)
        )

        // True researcher walking waypoints forming multi-room loops through doorways
        val waypoints = listOf(
            2.0 to 7.0,   // Start West corridor (Anchor)
            7.0 to 7.0,   // Mid corridor
            7.0 to 2.5,   // Enter SW Lab
            3.0 to 2.5,   // SW Lab West
            7.0 to 2.5,   // Exit SW Lab
            7.0 to 7.0,   // Loop closure #1 at Mid corridor
            15.0 to 7.0,  // East corridor
            15.0 to 2.5,  // Enter SE Rack room
            15.0 to 7.0,  // Back to East corridor
            15.0 to 11.5, // Enter NE Lab
            12.0 to 11.5, // NE Lab interior
            15.0 to 11.5, // Exit NE Lab
            15.0 to 7.0,  // Loop closure #2 at East corridor
            5.5 to 7.0,   // Westward corridor
            5.5 to 11.5,  // Enter NW Lab
            2.5 to 11.5,  // NW Lab corner
            5.5 to 11.5,  // Exit NW Lab
            5.5 to 7.0,   // Corridor
            2.0 to 7.0    // Final loop closure #3 back to origin!
        )

        // Discretize true trajectory into ~0.85m steps
        val trueCoords = ArrayList<Pair<Double, Double>>()
        val trueHeadings = ArrayList<Double>()
        for (seg in 0 until waypoints.size - 1) {
            val (x0, y0) = waypoints[seg]
            val (x1, y1) = waypoints[seg + 1]
            val dist = hypot(x1 - x0, y1 - y0)
            val steps = max(1, (dist / 0.85).roundToInt())
            val hdg = atan2(y1 - y0, x1 - x0)
            for (s in 0 until steps) {
                val t = s.toDouble() / steps.toDouble()
                trueCoords.add((x0 + (x1 - x0) * t) to (y0 + (y1 - y0) * t))
                trueHeadings.add(hdg)
            }
        }
        trueCoords.add(waypoints.last())
        trueHeadings.add(trueHeadings.lastOrNull() ?: 0.0)

        // Simulate realistic IMU gyro heading bias drift + step length noise for raw PDR trajectory
        val poses = ArrayList<TrajectoryPose>(trueCoords.size)
        val observations = ArrayList<RfObservation>(trueCoords.size * emitters.size)

        var rawX = trueCoords[0].first
        var rawY = trueCoords[0].second
        var cumulativeHeadingDrift = 0.0

        for (i in trueCoords.indices) {
            val (tx, ty) = trueCoords[i]
            val hdg = trueHeadings[i]

            if (i > 0) {
                val (ptx, pty) = trueCoords[i - 1]
                val trueStep = hypot(tx - ptx, ty - pty)
                val trueDir = atan2(ty - pty, tx - ptx)
                // Gradual gyro bias + zero-mean walk noise (~2.1m accumulated drift before loop closure!)
                cumulativeHeadingDrift += 0.0034 + rng.nextGaussian() * 0.004
                val noisyStep = trueStep * (1.015 + rng.nextGaussian() * 0.025)
                val noisyDir = trueDir + cumulativeHeadingDrift
                rawX += noisyStep * cos(noisyDir)
                rawY += noisyStep * sin(noisyDir)
            }

            val ts = now - (trueCoords.size - i) * 1200L
            poses.add(
                TrajectoryPose(
                    poseId = i,
                    sessionId = sessionId,
                    timestampMs = ts,
                    rawX = rawX,
                    rawY = rawY,
                    rawZ = 0.0,
                    slamX = rawX,
                    slamY = rawY,
                    headingRad = hdg + cumulativeHeadingDrift,
                    stepCount = i,
                    pressureHpa = 1013.25 + rng.nextGaussian() * 0.02,
                    isGroundTruthAnchor = (i == 0),
                    anchorLabel = if (i == 0) "Origin (2.0, 7.0)" else null
                )
            )

            // Forward physical ray-casting against all walls for every emitter
            for (em in emitters) {
                val d = hypot(tx - em.x, ty - em.y).coerceAtLeast(0.35)
                var wallLossDb = 0.0
                for (w in walls) {
                    if (segmentsIntersect(tx, ty, em.x, em.y, w.x1, w.y1, w.x2, w.y2)) {
                        wallLossDb += w.attenuationDb5Ghz * (em.protocol.dielectricMultiplier / RadioProtocol.WIFI_5.dielectricMultiplier)
                    }
                }
                val shadowNoise = rng.nextGaussian() * 1.65
                val rssi = (em.p0Dbm - 10.0 * em.gamma * log10(d) - wallLossDb + shadowNoise)
                    .roundToInt()
                    .coerceIn(-98, -20)

                if (rssi >= -94) {
                    val rttDist = if (em.hasRtt && d <= 14.0) {
                        // NLOS introduces slight positive bias in ToF ranging
                        val nlosBias = if (wallLossDb > 0.0) 0.22 else 0.0
                        (d + nlosBias + rng.nextGaussian() * 0.35).coerceAtLeast(0.25)
                    } else null

                    observations.add(
                        RfObservation(
                            sessionId = sessionId,
                            poseId = i,
                            timestampMs = ts,
                            emitterId = em.id,
                            label = em.label,
                            protocol = em.protocol,
                            frequencyMhz = em.freqMhz,
                            channelWidthMhz = em.widthMhz,
                            standardLabel = em.std,
                            rssiDbm = rssi,
                            advertisedTxPowerDbm = em.txPowerAdv,
                            rttDistanceMeters = rttDist,
                            rttStdDevMeters = if (rttDist != null) 0.40 else null,
                            isConnectedLink = (em.id == "wifi:a0:25:02:00:00:04")
                        )
                    )
                }
            }
        }

        val session = ResearchSession(
            sessionId = sessionId,
            title = "Digital Twin Facility (Ground-Truth Benchmark)",
            createdAtMs = now,
            isSyntheticBenchmark = true,
            notes = "18m×14m multi-room physics benchmark: 8 emitters (Wi-Fi 7 6GHz, 5GHz, 2.4GHz, RTT, BLE 5.4), dielectric walls & drifted IMU trajectory.",
            poseCount = poses.size,
            rfSampleCount = observations.size,
            uniqueEmitterCount = emitters.size,
            isSolved = false
        )

        val gtMap = emitters.associate { it.id to (it.x to it.y) }
        return SyntheticDataset(session, poses, observations, walls, gtMap)
    }

    /**
     * Exact 2D line-segment intersection test (CCW orientation predicates).
     */
    fun segmentsIntersect(
        ax: Double, ay: Double, bx: Double, by: Double,
        cx: Double, cy: Double, dx: Double, dy: Double
    ): Boolean {
        if (max(ax, bx) < min(cx, dx) || max(cx, dx) < min(ax, bx) ||
            max(ay, by) < min(cy, dy) || max(cy, dy) < min(ay, by)
        ) {
            return false
        }
        val d1 = cross(cx, cy, dx, dy, ax, ay)
        val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy)
        val d4 = cross(ax, ay, bx, by, dx, dy)
        return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) &&
            ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))
    }

    private fun cross(ax: Double, ay: Double, bx: Double, by: Double, px: Double, py: Double): Double =
        (bx - ax) * (py - ay) - (by - ay) * (px - ax)
}
