package io.spectrafield.research

import io.spectrafield.research.hardware.InertialPdrTracker
import io.spectrafield.research.model.MobilityState
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.science.RfTomographyEngine
import io.spectrafield.research.science.RoamingZoneManager
import io.spectrafield.research.science.SyntheticFloorplanBenchmark
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor
import kotlin.math.hypot

class RfTomographyEngineTest {

    @Test
    fun `amanatides woo voxel ray chord sum matches euclidean distance`() {
        val (indices, lengths) = RfTomographyEngine.traceVoxelRay(
            x0 = 1.25, y0 = 2.10,
            x1 = 13.75, y1 = 10.40,
            originX = 0.0, originY = 0.0,
            cellSize = 0.5, cols = 36, rows = 28
        )
        assertTrue("Expected intersected voxels", indices.isNotEmpty())
        val chordSum = lengths.sum().toDouble()
        val exactDist = hypot(13.75 - 1.25, 10.40 - 2.10)
        assertEquals(exactDist, chordSum, 1e-2)
    }

    @Test
    fun `roaming signature ignores personal ble wearables when fixed wifi bssids exist`() {
        val obs = listOf(
            RfObservation(
                sessionId = "s", poseId = 0, timestampMs = 1L,
                emitterId = "wifi:aa:bb:cc:00:00:01", label = "CafeWiFi",
                protocol = RadioProtocol.WIFI_5, frequencyMhz = 5200,
                channelWidthMhz = 80, standardLabel = "802.11ax", rssiDbm = -58
            ),
            RfObservation(
                sessionId = "s", poseId = 0, timestampMs = 1L,
                emitterId = "ble:11:22:33:44:55:66", label = "Galaxy Watch",
                protocol = RadioProtocol.BLE_5, frequencyMhz = 2440,
                channelWidthMhz = 2, standardLabel = "BLE 5.4", rssiDbm = -45
            )
        )
        val sig = RoamingZoneManager.extractPlaceSignatureBssids(obs)
        assertTrue(sig.contains("wifi:aa:bb:cc:00:00:01"))
        assertFalse("Personal BLE wearable must not pollute place signature", sig.contains("ble:11:22:33:44:55:66"))

        val overlap = RoamingZoneManager.overlapCoefficient(
            setOf("wifi:1", "wifi:2", "wifi:3"),
            setOf("wifi:2", "wifi:3", "wifi:4", "wifi:5")
        )
        assertEquals(2.0 / 3.0, overlap, 1e-6)
    }

    @Test
    fun `enu geodesic projection and multi-kilometer city roaming simulator cover transit and buildings`() {
        val (e, n) = InertialPdrTracker.projectEnuMeters(-33.8588, 151.2193, -33.8688, 151.2093)
        assertTrue("Expected ~925m East in Sydney", e in 880.0..970.0)
        assertTrue("Expected ~1112m North in Sydney", n in 1080.0..1150.0)

        val steps = SyntheticFloorplanBenchmark.generateMultiPlaceRoamingSteps()
        assertTrue(steps.any { it.imu.mobilityState == MobilityState.INDOOR_WALK })
        assertTrue(steps.any { it.imu.mobilityState == MobilityState.OUTDOOR_WALK })
        assertTrue(steps.any { it.imu.mobilityState == MobilityState.TRANSIT_VEHICLE })
        val maxEast = steps.maxOf { it.imu.worldEastMeters }
        assertTrue("Expected > 1km city span, got $maxEast", maxEast > 1050.0)
    }

    @Test
    fun `full multi-core reconstruction solves slam, emitter mle, fista tomography and gp uncertainty`() = runBlocking {
        val dataset = SyntheticFloorplanBenchmark.generate(
            sessionId = "unit_test_bench",
            seed = 20261230L
        )

        val startPose = dataset.poses.first()
        val rawEndPose = dataset.poses.last()
        val rawReturnError = hypot(rawEndPose.rawX - startPose.rawX, rawEndPose.rawY - startPose.rawY)
        assertTrue("Expected raw drifted return error > 0.8m, got $rawReturnError", rawReturnError > 0.8)

        val solved = RfTomographyEngine.runFullReconstruction(
            sessionId = dataset.session.sessionId,
            rawPoses = dataset.poses,
            observations = dataset.observations,
            fistaIterations = 240,
            deGenerations = 75,
            syntheticWalls = dataset.groundTruthWalls,
            groundTruthEmitters = dataset.groundTruthEmitters
        )

        val res = solved.result

        assertTrue("Expected RF spectral loop closures > 0", res.loopClosures.isNotEmpty())
        val slamEndPose = solved.correctedPoses.last()
        val slamReturnError = hypot(slamEndPose.slamX - startPose.slamX, slamEndPose.slamY - startPose.slamY)
        assertTrue(
            "Expected SLAM loop closure to reduce drift ($slamReturnError < $rawReturnError)",
            slamReturnError < rawReturnError
        )

        assertEquals(8, res.estimatedEmitters.size)
        val rmse = res.apLocalizationRmseMeters
        assertNotNull(rmse)
        assertTrue("Expected multi-band + RTT emitter RMSE < 2.4m, got $rmse", rmse!! < 2.4)
        for (em in res.estimatedEmitters) {
            assertTrue("Valid path loss exponent gamma", em.pathLossExponentGamma in 1.65..4.65)
            assertTrue("Valid 95% confidence radius", em.confidenceRadius95m in 0.30..8.0)
        }

        val totalCells = res.gridCols * res.gridRows
        assertEquals(totalCells, res.attenuationGridDbPerM.size)
        assertTrue(res.attenuationGridDbPerM.all { !it.isNaN() && it >= 0f })
        val maxWallAtten = res.attenuationGridDbPerM.maxOrNull() ?: 0f
        assertTrue("Expected non-trivial reconstructed obstacle attenuation > 0.4 dB/m, got $maxWallAtten", maxWallAtten > 0.4f)

        val walkedPose = solved.correctedPoses[solved.correctedPoses.size / 2]
        val wc = floor((walkedPose.slamX - res.originX) / res.cellSizeMeters).toInt().coerceIn(0, res.gridCols - 1)
        val wr = floor((walkedPose.slamY - res.originY) / res.cellSizeMeters).toInt().coerceIn(0, res.gridRows - 1)
        val walkedStd = res.gpStdDbGrid[wr * res.gridCols + wc]
        val maxStd = res.gpStdDbGrid.maxOrNull() ?: 0f
        assertTrue("Expected lower GP uncertainty on walked pose ($walkedStd < $maxStd)", walkedStd < maxStd)

        assertTrue("Expected positive MFLOPS", res.estimatedMflops > 0.5)
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(TomographyResult.serializer(), res)
        val decoded = json.decodeFromString(TomographyResult.serializer(), encoded)
        assertEquals(res.gridCols, decoded.gridCols)
        assertEquals(res.estimatedEmitters.size, decoded.estimatedEmitters.size)
    }
}
