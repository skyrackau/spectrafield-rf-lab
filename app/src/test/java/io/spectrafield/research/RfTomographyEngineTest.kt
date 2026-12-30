package io.spectrafield.research

import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.science.RfTomographyEngine
import io.spectrafield.research.science.SyntheticFloorplanBenchmark
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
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
    fun `full multi-core reconstruction solves slam, emitter mle, fista tomography and gp uncertainty`() = runBlocking {
        val dataset = SyntheticFloorplanBenchmark.generate(
            sessionId = "unit_test_bench",
            seed = 20261230L
        )

        // Check raw trajectory accumulated significant IMU drift before loop closure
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

        // 1. Verify RF-Inertial Loop-Closure SLAM detected loops and reduced end-pose drift
        assertTrue("Expected RF spectral loop closures > 0", res.loopClosures.isNotEmpty())
        val slamEndPose = solved.correctedPoses.last()
        val slamReturnError = hypot(slamEndPose.slamX - startPose.slamX, slamEndPose.slamY - startPose.slamY)
        assertTrue(
            "Expected SLAM loop closure to reduce drift ($slamReturnError < $rawReturnError)",
            slamReturnError < rawReturnError
        )

        // 2. Verify Differential-Evolution + Analytical-OLS Emitter Localization & Path-Loss MLE
        assertEquals(8, res.estimatedEmitters.size)
        val rmse = res.apLocalizationRmseMeters
        assertNotNull(rmse)
        assertTrue("Expected multi-band + RTT emitter RMSE < 2.4m, got $rmse", rmse!! < 2.4)
        for (em in res.estimatedEmitters) {
            assertTrue("Valid path loss exponent gamma", em.pathLossExponentGamma in 1.65..4.65)
            assertTrue("Valid 95% confidence radius", em.confidenceRadius95m in 0.30..8.0)
        }

        // 3. Verify FISTA Wall Tomography non-negativity & structural wall energy
        val totalCells = res.gridCols * res.gridRows
        assertEquals(totalCells, res.attenuationGridDbPerM.size)
        assertTrue(res.attenuationGridDbPerM.all { !it.isNaN() && it >= 0f })
        val maxWallAtten = res.attenuationGridDbPerM.maxOrNull() ?: 0f
        assertTrue("Expected non-trivial reconstructed obstacle attenuation > 0.4 dB/m, got $maxWallAtten", maxWallAtten > 0.4f)

        // 4. Verify Matérn-3/2 Gaussian Process Epistemic Uncertainty is lower on walked poses than overall max
        val walkedPose = solved.correctedPoses[solved.correctedPoses.size / 2]
        val wc = floor((walkedPose.slamX - res.originX) / res.cellSizeMeters).toInt().coerceIn(0, res.gridCols - 1)
        val wr = floor((walkedPose.slamY - res.originY) / res.cellSizeMeters).toInt().coerceIn(0, res.gridRows - 1)
        val walkedStd = res.gpStdDbGrid[wr * res.gridCols + wc]
        val maxStd = res.gpStdDbGrid.maxOrNull() ?: 0f
        assertTrue("Expected lower GP uncertainty on walked pose ($walkedStd < $maxStd)", walkedStd < maxStd)

        // 5. Verify throughput & kotlinx.serialization JSON round-trip
        assertTrue("Expected positive MFLOPS", res.estimatedMflops > 0.5)
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(TomographyResult.serializer(), res)
        val decoded = json.decodeFromString(TomographyResult.serializer(), encoded)
        assertEquals(res.gridCols, decoded.gridCols)
        assertEquals(res.estimatedEmitters.size, decoded.estimatedEmitters.size)
    }
}
