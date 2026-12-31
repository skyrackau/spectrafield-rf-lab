package io.spectrafield.research.science

import io.spectrafield.research.model.EstimatedEmitter
import io.spectrafield.research.model.LoopClosureEdge
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.model.WallSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

interface ComputeGovernor {
    suspend fun allowedWorkerThreads(): Int
    fun onProgress(
        stageIndex: Int,
        stageName: String,
        iteration: Int,
        maxIterations: Int,
        activeThreads: Int,
        throughputLabel: String,
        logLine: String? = null
    )
}

object DefaultComputeGovernor : ComputeGovernor {
    override suspend fun allowedWorkerThreads(): Int =
        Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

    override fun onProgress(
        stageIndex: Int,
        stageName: String,
        iteration: Int,
        maxIterations: Int,
        activeThreads: Int,
        throughputLabel: String,
        logLine: String?
    ) = Unit
}

data class SolvedPipelineOutput(
    val correctedPoses: List<TrajectoryPose>,
    val result: TomographyResult
)

/**
 * Multi-Core Scientific RF Reconstruction Engine:
 * 1. Pose-Graph RF-Inertial Loop-Closure SLAM
 * 2. Differential-Evolution + Analytical-OLS Log-Distance Path-Loss MLE & RTT Fusion
 * 3. Multi-Band Dielectric-Normalized FISTA + Total-Variation Radio Tomographic Imaging
 * 4. Exact Cholesky Matérn-3/2 Gaussian Process Kriging & Monte Carlo Shannon Capacity Sweep
 */
object RfTomographyEngine {

    suspend fun runFullReconstruction(
        sessionId: String,
        rawPoses: List<TrajectoryPose>,
        observations: List<RfObservation>,
        fistaIterations: Int = 380,
        deGenerations: Int = 85,
        syntheticWalls: List<WallSegment> = emptyList(),
        groundTruthEmitters: Map<String, Pair<Double, Double>> = emptyMap(),
        governor: ComputeGovernor = DefaultComputeGovernor
    ): SolvedPipelineOutput = coroutineScope {
        val startMs = System.currentTimeMillis()
        val flopCounter = AtomicLong(0L)

        val nonTransitPoses = rawPoses.filter {
            it.mobilityState != io.spectrafield.research.model.MobilityState.TRANSIT_VEHICLE
        }
        val effectivePoses = nonTransitPoses.ifEmpty { rawPoses }
        // Ensure at least one pose exists
        val seedPoses = if (effectivePoses.isNotEmpty()) {
            effectivePoses.sortedBy { it.poseId }
        } else {
            listOf(
                TrajectoryPose(
                    poseId = 0,
                    sessionId = sessionId,
                    timestampMs = startMs,
                    rawX = 0.0,
                    rawY = 0.0,
                    rawZ = 0.0,
                    slamX = 0.0,
                    slamY = 0.0,
                    headingRad = 0.0,
                    stepCount = 0,
                    isGroundTruthAnchor = true
                )
            )
        }

        // =========================================================================
        // STAGE 1: RF-Inertial Factor-Graph SLAM (Loop Closure & Pose Relaxation)
        // =========================================================================
        val threads1 = governor.allowedWorkerThreads()
        governor.onProgress(
            1, "Stage 1/4: RF-Inertial Pose-Graph SLAM", 0, 500, threads1,
            "Detecting spectral loop closures...",
            "Scanning ${seedPoses.size} trajectory poses & ${observations.size} RF packets for spectral loop closures"
        )

        val (slamPoses, loopClosures, meanSlamShift) = solvePoseGraphSlam(
            poses = seedPoses,
            observations = observations,
            flopCounter = flopCounter,
            governor = governor
        )
        val poseById = slamPoses.associateBy { it.poseId }

        // =========================================================================
        // STAGE 2: Parallel Emitter Localization & Log-Distance Path-Loss MLE
        // =========================================================================
        val threads2 = governor.allowedWorkerThreads()
        val obsByEmitter = observations.groupBy { it.emitterId }
        governor.onProgress(
            2, "Stage 2/4: Emitter Path-Loss MLE & RTT Fusion", 0, max(1, obsByEmitter.size), threads2,
            "$threads2 Oryon worker threads",
            "SLAM closed ${loopClosures.size} RF loops (mean drift correction ${"%.2f".format(meanSlamShift)} m). Localizing ${obsByEmitter.size} emitters..."
        )

        val estimatedEmitters = localizeEmittersParallel(
            obsByEmitter = obsByEmitter,
            poseById = poseById,
            slamPoses = slamPoses,
            deGenerations = deGenerations,
            groundTruthEmitters = groundTruthEmitters,
            flopCounter = flopCounter,
            governor = governor
        )

        val apRmse: Double? = run {
            val withGt = estimatedEmitters.filter { it.groundTruthX != null && it.groundTruthY != null }
            if (withGt.isNotEmpty()) {
                sqrt(withGt.map {
                    val dx = it.x - (it.groundTruthX ?: it.x)
                    val dy = it.y - (it.groundTruthY ?: it.y)
                    dx * dx + dy * dy
                }.average())
            } else null
        }

        // =========================================================================
        // STAGE 3: Multi-Band FISTA + Total-Variation Radio Tomographic Imaging
        // =========================================================================
        // Determine spatial domain bounding box
        val allX = slamPoses.map { it.slamX } + estimatedEmitters.map { it.x } +
            syntheticWalls.flatMap { listOf(it.x1, it.x2) }
        val allY = slamPoses.map { it.slamY } + estimatedEmitters.map { it.y } +
            syntheticWalls.flatMap { listOf(it.y1, it.y2) }

        val minX = (allX.minOrNull() ?: 0.0) - 1.6
        val maxX = (allX.maxOrNull() ?: 10.0) + 1.6
        val minY = (allY.minOrNull() ?: 0.0) - 1.6
        val maxY = (allY.maxOrNull() ?: 10.0) + 1.6

        val spanX = (maxX - minX).coerceAtLeast(6.0)
        val spanY = (maxY - minY).coerceAtLeast(6.0)
        // Adaptive voxel resolution targeting ~2,200 - 3,400 cells (~0.32m - 0.50m)
        val cellSize = max(0.32, sqrt((spanX * spanY) / 2600.0)).coerceAtMost(1.25)
        val cols = ceil(spanX / cellSize).toInt().coerceIn(20, 76)
        val rows = ceil(spanY / cellSize).toInt().coerceIn(20, 76)

        val attenuationGrid = solveRadioTomographyFista(
            cols = cols,
            rows = rows,
            originX = minX,
            originY = minY,
            cellSize = cellSize,
            observations = observations,
            poseById = poseById,
            emitters = estimatedEmitters,
            iterations = fistaIterations,
            flopCounter = flopCounter,
            governor = governor
        )

        // =========================================================================
        // STAGE 4: Matérn-3/2 Gaussian Process Kriging & Monte Carlo Shannon Sweep
        // =========================================================================
        val gpAndCap = solveGaussianProcessAndCapacity(
            cols = cols,
            rows = rows,
            originX = minX,
            originY = minY,
            cellSize = cellSize,
            slamPoses = slamPoses,
            observations = observations,
            emitters = estimatedEmitters,
            attenuationGrid = attenuationGrid,
            flopCounter = flopCounter,
            governor = governor
        )

        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val totalFlops = flopCounter.get()
        val mflops = (totalFlops.toDouble() / 1_000_000.0) / (durationMs.toDouble() / 1000.0)
        val finalThreads = governor.allowedWorkerThreads()

        val totalIters = 500 + (obsByEmitter.size * deGenerations) + fistaIterations + (rows * cols)
        governor.onProgress(
            4, "Reconstruction Complete", totalIters, totalIters, finalThreads,
            "${"%.1f".format(mflops)} MFLOPS",
            "Completed in ${"%.2f".format(durationMs / 1000.0)}s (${"%.1f".format(mflops)} MFLOPS)" +
                (apRmse?.let { " | Emitter RMSE = ${"%.2f".format(it)} m" } ?: "")
        )

        val tomographyResult = TomographyResult(
            sessionId = sessionId,
            computedAtMs = System.currentTimeMillis(),
            computeDurationMs = durationMs,
            totalIterations = totalIters,
            estimatedMflops = mflops,
            workerThreadsUsed = finalThreads,
            gridCols = cols,
            gridRows = rows,
            originX = minX,
            originY = minY,
            cellSizeMeters = cellSize,
            attenuationGridDbPerM = attenuationGrid.map { it },
            gpMeanDbmGrid = gpAndCap.gpMean.map { it },
            gpStdDbGrid = gpAndCap.gpStd.map { it },
            shannonCapacityMbpsGrid = gpAndCap.capacityMbps.map { it },
            optimalNodeX = gpAndCap.optimalX,
            optimalNodeY = gpAndCap.optimalY,
            optimalMeanCapacityMbps = gpAndCap.optimalMeanMbps,
            activeLearningTargetX = gpAndCap.activeLearningX,
            activeLearningTargetY = gpAndCap.activeLearningY,
            estimatedEmitters = estimatedEmitters,
            loopClosures = loopClosures,
            meanSlamCorrectionMeters = meanSlamShift,
            syntheticWalls = syntheticWalls,
            apLocalizationRmseMeters = apRmse
        )

        SolvedPipelineOutput(
            correctedPoses = slamPoses,
            result = tomographyResult
        )
    }

    // -------------------------------------------------------------------------
    // Stage 1 Implementation: RF-Inertial Pose-Graph Loop-Closure SLAM
    // -------------------------------------------------------------------------
    private suspend fun solvePoseGraphSlam(
        poses: List<TrajectoryPose>,
        observations: List<RfObservation>,
        flopCounter: AtomicLong,
        governor: ComputeGovernor
    ): Triple<List<TrajectoryPose>, List<LoopClosureEdge>, Double> = coroutineScope {
        val n = poses.size
        if (n < 6 || observations.isEmpty()) {
            return@coroutineScope Triple(poses, emptyList(), 0.0)
        }

        // Map emitter IDs to dense vector indices
        val emitterIndex = HashMap<String, Int>()
        for (o in observations) {
            if (!emitterIndex.containsKey(o.emitterId)) {
                emitterIndex[o.emitterId] = emitterIndex.size
            }
        }
        val m = emitterIndex.size
        if (m == 0) return@coroutineScope Triple(poses, emptyList(), 0.0)

        val poseIdToIdx = HashMap<Int, Int>(n)
        poses.forEachIndexed { idx, p -> poseIdToIdx[p.poseId] = idx }

        // Dense RSSI matrix (NaN if unobserved)
        val rssiMat = Array(n) { DoubleArray(m) { Double.NaN } }
        for (o in observations) {
            val pIdx = poseIdToIdx[o.poseId] ?: continue
            val eIdx = emitterIndex[o.emitterId] ?: continue
            val prev = rssiMat[pIdx][eIdx]
            rssiMat[pIdx][eIdx] = if (prev.isNaN()) o.rssiDbm.toDouble() else 0.5 * (prev + o.rssiDbm)
        }

        // Detect high-confidence RF spectral loop closures across non-adjacent trajectory poses
        val candidateLoops = ArrayList<Triple<Int, Int, Double>>()
        val minIndexGap = max(8, n / 7)
        var i = 0
        while (i < n) {
            var bestJ = -1
            var bestScore = 0.0
            for (j in (i + minIndexGap) until n) {
                var shared = 0
                var dot = 0.0
                var normA = 0.0
                var normB = 0.0
                var absDiffSum = 0.0
                for (e in 0 until m) {
                    val va = rssiMat[i][e]
                    val vb = rssiMat[j][e]
                    if (!va.isNaN() && !vb.isNaN()) {
                        shared++
                        val wa = ((va + 100.0) / 70.0).coerceIn(0.02, 1.2)
                        val wb = ((vb + 100.0) / 70.0).coerceIn(0.02, 1.2)
                        dot += wa * wb
                        normA += wa * wa
                        normB += wb * wb
                        absDiffSum += abs(va - vb)
                    }
                }
                flopCounter.addAndGet((m * 8).toLong())
                if (shared >= min(3, m)) {
                    val cosSim = dot / (sqrt(normA * normB) + 1e-9)
                    val madDb = absDiffSum / shared
                    // Require both vector cosine alignment AND close absolute dBm levels
                    if (cosSim >= 0.985 && madDb <= 3.1) {
                        val combinedScore = cosSim * exp(-madDb / 6.0)
                        if (combinedScore > bestScore) {
                            bestScore = combinedScore
                            bestJ = j
                        }
                    }
                }
            }
            if (bestJ != -1) {
                candidateLoops.add(Triple(i, bestJ, bestScore))
                i += 3 // Stride slightly so redundant consecutive loop edges stay sparse
            } else {
                i++
            }
        }

        if (candidateLoops.isEmpty()) {
            return@coroutineScope Triple(poses, emptyList(), 0.0)
        }

        // Iterative Gauss-Seidel Pose-Graph Relaxation preserving relative step vectors
        val sx = DoubleArray(n) { poses[it].rawX }
        val sy = DoubleArray(n) { poses[it].rawY }
        val fixed = BooleanArray(n) { idx -> idx == 0 || poses[idx].isGroundTruthAnchor }

        val dxOdom = DoubleArray(n - 1) { poses[it + 1].rawX - poses[it].rawX }
        val dyOdom = DoubleArray(n - 1) { poses[it + 1].rawY - poses[it].rawY }

        val loopAdj = Array(n) { ArrayList<Pair<Int, Double>>() }
        for ((a, b, sim) in candidateLoops) {
            val weight = 0.35 * sim
            loopAdj[a].add(b to weight)
            loopAdj[b].add(a to weight)
        }

        val slamIters = 500
        for (iter in 0 until slamIters) {
            if (iter % 125 == 0) {
                ensureActive()
                val th = governor.allowedWorkerThreads()
                governor.onProgress(
                    1, "Stage 1/4: RF-Inertial Pose-Graph SLAM", iter, slamIters, th,
                    "${candidateLoops.size} loop constraints", null
                )
            }
            for (idx in 0 until n) {
                if (fixed[idx]) continue
                var sumX = 0.0
                var sumY = 0.0
                var wTotal = 0.0

                if (idx > 0) {
                    sumX += sx[idx - 1] + dxOdom[idx - 1]
                    sumY += sy[idx - 1] + dyOdom[idx - 1]
                    wTotal += 1.0
                }
                if (idx < n - 1) {
                    sumX += sx[idx + 1] - dxOdom[idx]
                    sumY += sy[idx + 1] - dyOdom[idx]
                    wTotal += 1.0
                }
                for ((peer, lw) in loopAdj[idx]) {
                    sumX += lw * sx[peer]
                    sumY += lw * sy[peer]
                    wTotal += lw
                }
                if (wTotal > 0.0) {
                    sx[idx] = 0.25 * sx[idx] + 0.75 * (sumX / wTotal)
                    sy[idx] = 0.25 * sy[idx] + 0.75 * (sumY / wTotal)
                }
            }
            flopCounter.addAndGet((n * 14).toLong())
        }

        var shiftSum = 0.0
        val updatedPoses = poses.mapIndexed { idx, p ->
            val shift = hypot(sx[idx] - p.rawX, sy[idx] - p.rawY)
            shiftSum += shift
            p.copy(slamX = sx[idx], slamY = sy[idx])
        }

        val loopEdges = candidateLoops.map { (a, b, score) ->
            val rawDist = hypot(poses[a].rawX - poses[b].rawX, poses[a].rawY - poses[b].rawY)
            val slamDist = hypot(sx[a] - sx[b], sy[a] - sy[b])
            LoopClosureEdge(
                poseIdA = poses[a].poseId,
                poseIdB = poses[b].poseId,
                rfCosineSimilarity = score.coerceAtMost(1.0),
                driftCorrectedMeters = (rawDist - slamDist).coerceAtLeast(0.0)
            )
        }

        Triple(updatedPoses, loopEdges, shiftSum / n)
    }

    // -------------------------------------------------------------------------
    // Stage 2 Implementation: Parallel Differential-Evolution + OLS Emitter MLE
    // -------------------------------------------------------------------------
    private suspend fun localizeEmittersParallel(
        obsByEmitter: Map<String, List<RfObservation>>,
        poseById: Map<Int, TrajectoryPose>,
        slamPoses: List<TrajectoryPose>,
        deGenerations: Int,
        groundTruthEmitters: Map<String, Pair<Double, Double>>,
        flopCounter: AtomicLong,
        governor: ComputeGovernor
    ): List<EstimatedEmitter> = coroutineScope {
        if (obsByEmitter.isEmpty()) return@coroutineScope emptyList()

        val minX = (slamPoses.minOfOrNull { it.slamX } ?: 0.0) - 4.0
        val maxX = (slamPoses.maxOfOrNull { it.slamX } ?: 10.0) + 4.0
        val minY = (slamPoses.minOfOrNull { it.slamY } ?: 0.0) - 4.0
        val maxY = (slamPoses.maxOfOrNull { it.slamY } ?: 10.0) + 4.0

        val allowedThreads = governor.allowedWorkerThreads()
        val semaphore = Semaphore(allowedThreads)
        val entries = obsByEmitter.entries.toList()
        var completedCount = 0

        entries.mapIndexed { idx, (emitterId, rawObs) ->
            async(Dispatchers.Default) {
                semaphore.withPermit {
                    ensureActive()
                    val first = rawObs.first()
                    // Aggregate observations by poseId to average burst duplicates
                    val samples = rawObs.groupBy { it.poseId }.mapNotNull { (pid, list) ->
                        val pose = poseById[pid] ?: return@mapNotNull null
                        val meanRssi = list.map { it.rssiDbm }.average()
                        val rtts = list.mapNotNull { it.rttDistanceMeters }
                        val meanRtt = if (rtts.isNotEmpty()) rtts.average() else null
                        SamplePoint(pose.slamX, pose.slamY, meanRssi, meanRtt)
                    }

                    val gt = groundTruthEmitters[emitterId]
                    val est = if (samples.size < 3) {
                        val wx = samples.firstOrNull()?.x ?: 0.0
                        val wy = samples.firstOrNull()?.y ?: 0.0
                        EstimatedEmitter(
                            emitterId = emitterId,
                            label = first.label,
                            protocol = first.protocol,
                            frequencyMhz = first.frequencyMhz,
                            x = wx,
                            y = wy,
                            confidenceRadius95m = 6.5,
                            p0Dbm = first.advertisedTxPowerDbm?.toDouble() ?: -36.0,
                            pathLossExponentGamma = 2.4,
                            shadowSigmaDb = 4.5,
                            observationCount = rawObs.size,
                            rttObservationCount = rawObs.count { it.rttDistanceMeters != null },
                            groundTruthX = gt?.first,
                            groundTruthY = gt?.second
                        )
                    } else {
                        solveSingleEmitterMle(
                            emitterId = emitterId,
                            first = first,
                            samples = samples,
                            totalRawCount = rawObs.size,
                            minX = minX,
                            maxX = maxX,
                            minY = minY,
                            maxY = maxY,
                            generations = deGenerations,
                            seed = emitterId.hashCode().toLong() + idx,
                            gt = gt,
                            flopCounter = flopCounter
                        )
                    }

                    synchronized(entries) {
                        completedCount++
                        if (completedCount % max(1, entries.size / 6) == 0 || completedCount == entries.size) {
                            governor.onProgress(
                                2, "Stage 2/4: Emitter Path-Loss MLE & RTT Fusion",
                                completedCount, entries.size, allowedThreads,
                                "$completedCount/${entries.size} transmitters solved", null
                            )
                        }
                    }
                    est
                }
            }
        }.awaitAll().sortedByDescending { it.observationCount }
    }

    private data class SamplePoint(
        val x: Double,
        val y: Double,
        val rssiDbm: Double,
        val rttMeters: Double?
    )

    private data class FitEval(
        val loss: Double,
        val p0: Double,
        val gamma: Double,
        val sigmaDb: Double
    )

    private fun solveSingleEmitterMle(
        emitterId: String,
        first: RfObservation,
        samples: List<SamplePoint>,
        totalRawCount: Int,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
        generations: Int,
        seed: Long,
        gt: Pair<Double, Double>?,
        flopCounter: AtomicLong
    ): EstimatedEmitter {
        val rng = Random(seed)
        val n = samples.size
        val defaultP0 = first.advertisedTxPowerDbm?.toDouble() ?: when (first.protocol) {
            RadioProtocol.WIFI_6 -> -36.5
            RadioProtocol.WIFI_5 -> -34.5
            RadioProtocol.WIFI_2_4 -> -31.5
            RadioProtocol.BLE_5 -> -41.0
        }

        fun evaluateCandidate(cx: Double, cy: Double): FitEval {
            // Closed-form regularized OLS for P0 and gamma: r_i = P0 - 10 * gamma * log10(d_i)
            val u = DoubleArray(n)
            val dists = DoubleArray(n)
            var sumU = 0.0
            var sumR = 0.0
            for (i in 0 until n) {
                val s = samples[i]
                val d = hypot(cx - s.x, cy - s.y).coerceAtLeast(0.30)
                dists[i] = d
                val ui = -10.0 * log10(d)
                u[i] = ui
                sumU += ui
                sumR += s.rssiDbm
            }
            val meanU = sumU / n
            val meanR = sumR / n
            var num = 0.0
            var den = 1e-4 // Ridge stabilization when distances have low spread
            for (i in 0 until n) {
                val du = u[i] - meanU
                num += du * (samples[i].rssiDbm - meanR)
                den += du * du
            }
            // Prior pull toward realistic indoor path loss exponent ~2.35
            val priorWeight = 1.8
            var gamma = (num + priorWeight * 2.35) / (den + priorWeight)
            gamma = gamma.coerceIn(1.65, 4.65)
            var p0 = meanR - gamma * meanU
            p0 = (0.78 * p0 + 0.22 * defaultP0).coerceIn(-54.0, -22.0)

            // Huber-robust RSSI residual + high-weight 802.11mc ToF RTT residual
            var loss = 0.04 * (p0 - defaultP0) * (p0 - defaultP0)
            var sqErrSum = 0.0
            val huberDelta = 5.5
            for (i in 0 until n) {
                val s = samples[i]
                val pred = p0 + gamma * u[i]
                val err = s.rssiDbm - pred
                sqErrSum += err * err
                val absErr = abs(err)
                loss += if (absErr <= huberDelta) {
                    0.5 * err * err
                } else {
                    huberDelta * (absErr - 0.5 * huberDelta)
                }

                // Fuse IEEE 802.11mc RTT time-of-flight constraint when available!
                if (s.rttMeters != null) {
                    val rttErr = dists[i] - s.rttMeters
                    loss += 14.0 * rttErr * rttErr
                }
            }
            flopCounter.addAndGet((n * 18).toLong())
            val sigma = sqrt(sqErrSum / max(1, n)).coerceIn(1.1, 12.0)
            return FitEval(loss, p0, gamma, sigma)
        }

        // Differential Evolution (DE/best/1/bin) over 2D spatial bounds
        val popSize = 28
        val popX = DoubleArray(popSize)
        val popY = DoubleArray(popSize)
        val popLoss = DoubleArray(popSize)

        // Seed candidate 0 at RSSI-weighted centroid for instant warm start
        var wSum = 0.0
        var wx = 0.0
        var wy = 0.0
        for (s in samples) {
            val w = 10.0.pow((s.rssiDbm + 95.0) / 14.0)
            wx += w * s.x
            wy += w * s.y
            wSum += w
        }
        popX[0] = if (wSum > 0) wx / wSum else (minX + maxX) * 0.5
        popY[0] = if (wSum > 0) wy / wSum else (minY + maxY) * 0.5
        popLoss[0] = evaluateCandidate(popX[0], popY[0]).loss

        for (p in 1 until popSize) {
            popX[p] = minX + rng.nextDouble() * (maxX - minX)
            popY[p] = minY + rng.nextDouble() * (maxY - minY)
            popLoss[p] = evaluateCandidate(popX[p], popY[p]).loss
        }

        var bestIdx = 0
        for (p in 1 until popSize) {
            if (popLoss[p] < popLoss[bestIdx]) bestIdx = p
        }

        val fMut = 0.65
        val cr = 0.85
        for (gen in 0 until generations) {
            for (p in 0 until popSize) {
                val r1 = rng.nextInt(popSize)
                val r2 = rng.nextInt(popSize)
                val trialX = if (rng.nextDouble() < cr) {
                    (popX[bestIdx] + fMut * (popX[r1] - popX[r2])).coerceIn(minX, maxX)
                } else popX[p]
                val trialY = if (rng.nextDouble() < cr || trialX == popX[p]) {
                    (popY[bestIdx] + fMut * (popY[r1] - popY[r2])).coerceIn(minY, maxY)
                } else popY[p]

                val trialLoss = evaluateCandidate(trialX, trialY).loss
                if (trialLoss <= popLoss[p]) {
                    popX[p] = trialX
                    popY[p] = trialY
                    popLoss[p] = trialLoss
                    if (trialLoss < popLoss[bestIdx]) {
                        bestIdx = p
                    }
                }
            }
        }

        // Sub-decimeter coordinate pattern polish around DE global minimum
        var bx = popX[bestIdx]
        var by = popY[bestIdx]
        var bestEval = evaluateCandidate(bx, by)
        var step = 0.40
        while (step >= 0.025) {
            var improved = false
            val dirs = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1, 1 to -1, -1 to -1)
            for ((dx, dy) in dirs) {
                val nx = (bx + dx * step).coerceIn(minX, maxX)
                val ny = (by + dy * step).coerceIn(minY, maxY)
                val ev = evaluateCandidate(nx, ny)
                if (ev.loss < bestEval.loss) {
                    bx = nx
                    by = ny
                    bestEval = ev
                    improved = true
                }
            }
            if (!improved) step *= 0.5
        }

        // Numerical Hessian trace (observed Fisher information) for 95% confidence radius
        val h = 0.25
        val fCenter = bestEval.loss
        val fxx = (evaluateCandidate(bx + h, by).loss - 2.0 * fCenter + evaluateCandidate(bx - h, by).loss) / (h * h)
        val fyy = (evaluateCandidate(bx, by + h).loss - 2.0 * fCenter + evaluateCandidate(bx, by - h).loss) / (h * h)
        val curvature = ((max(0.15, fxx) + max(0.15, fyy)) * 0.5) / max(1.0, bestEval.sigmaDb * bestEval.sigmaDb)
        // Chi-square 2-DOF 95% quantile = 5.991 -> sqrt(5.991) ~ 2.4477
        val conf95 = (2.4477 / sqrt(curvature)).coerceIn(0.35, 7.5)

        return EstimatedEmitter(
            emitterId = emitterId,
            label = first.label,
            protocol = first.protocol,
            frequencyMhz = first.frequencyMhz,
            x = bx,
            y = by,
            confidenceRadius95m = conf95,
            p0Dbm = bestEval.p0,
            pathLossExponentGamma = bestEval.gamma,
            shadowSigmaDb = bestEval.sigmaDb,
            observationCount = totalRawCount,
            rttObservationCount = samples.count { it.rttMeters != null },
            groundTruthX = gt?.first,
            groundTruthY = gt?.second
        )
    }

    // -------------------------------------------------------------------------
    // Stage 3 Implementation: Parallel FISTA + Total-Variation Radio Tomography
    // -------------------------------------------------------------------------
    private class SparseRay(
        val voxelIndices: IntArray,
        val chordWeights: FloatArray,
        val excessLossDb: Float
    )

    private suspend fun solveRadioTomographyFista(
        cols: Int,
        rows: Int,
        originX: Double,
        originY: Double,
        cellSize: Double,
        observations: List<RfObservation>,
        poseById: Map<Int, TrajectoryPose>,
        emitters: List<EstimatedEmitter>,
        iterations: Int,
        flopCounter: AtomicLong,
        governor: ComputeGovernor
    ): FloatArray = coroutineScope {
        val numCells = rows * cols
        val emitterMap = emitters.filter { it.observationCount >= 4 }.associateBy { it.emitterId }
        if (emitterMap.isEmpty() || observations.isEmpty()) {
            return@coroutineScope FloatArray(numCells)
        }

        // Build sparse Amanatides-Woo voxel ray chords from localized emitters to SLAM poses
        val rays = ArrayList<SparseRay>(observations.size)
        for (obs in observations) {
            val em = emitterMap[obs.emitterId] ?: continue
            val pose = poseById[obs.poseId] ?: continue
            val dist = hypot(pose.slamX - em.x, pose.slamY - em.y)
            if (dist < 0.65 || dist > 32.0) continue

            // Unobstructed free-space indoor reference (~gamma = 2.02) vs observed RSSI
            val unobstructedRssi = em.p0Dbm - 10.0 * 2.02 * log10(dist)
            val rawExcessDb = (unobstructedRssi - obs.rssiDbm).coerceIn(0.0, 26.0)
            // Normalize dielectric loss to 5 GHz structural reference scale
            val normScale = obs.protocol.dielectricMultiplier / RadioProtocol.WIFI_5.dielectricMultiplier
            val excess5GhzEquiv = (rawExcessDb / normScale).toFloat()

            val chords = traceVoxelRay(
                x0 = em.x, y0 = em.y,
                x1 = pose.slamX, y1 = pose.slamY,
                originX = originX, originY = originY,
                cellSize = cellSize, cols = cols, rows = rows
            )
            if (chords.first.isNotEmpty()) {
                rays.add(SparseRay(chords.first, chords.second, excess5GhzEquiv))
            }
        }

        if (rays.isEmpty()) return@coroutineScope FloatArray(numCells)

        // Estimate Lipschitz step size L for A^T A via power-iteration / row-column norm bound
        val colWeightSum = FloatArray(numCells)
        var maxRayNormSq = 1e-3f
        for (ray in rays) {
            var rNorm = 0f
            for (k in ray.voxelIndices.indices) {
                val w = ray.chordWeights[k]
                rNorm += w * w
                colWeightSum[ray.voxelIndices[k]] += w
            }
            if (rNorm > maxRayNormSq) maxRayNormSq = rNorm
        }
        val maxColSum = colWeightSum.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        val stepAlpha = (0.45f / (maxRayNormSq * sqrt(maxColSum))).coerceIn(1e-5f, 0.08f)
        val lambdaL1 = 0.035f
        val lambdaTv = 0.055f

        var w = FloatArray(numCells)
        var yMom = FloatArray(numCells)
        var tFista = 1.0f

        for (iter in 0 until iterations) {
            val allowedThreads = if (iter % 25 == 0) {
                ensureActive()
                val th = governor.allowedWorkerThreads()
                governor.onProgress(
                    3, "Stage 3/4: FISTA Multi-Band Wall Tomography",
                    iter, iterations, th,
                    "${rays.size} Fresnel rays × ${cols}×${rows} grid", null
                )
                th
            } else 4

            // Parallel gradient computation: grad = A^T (A * yMom - b)
            val chunkCount = min(allowedThreads, max(1, rays.size / 64))
            val grad = if (chunkCount <= 1) {
                val g = FloatArray(numCells)
                accumulateRayGradient(rays, 0, rays.size, yMom, g, flopCounter)
                g
            } else {
                val chunkSize = (rays.size + chunkCount - 1) / chunkCount
                val partials = (0 until chunkCount).map { c ->
                    val s = c * chunkSize
                    val e = min(rays.size, s + chunkSize)
                    async(Dispatchers.Default) {
                        val localG = FloatArray(numCells)
                        if (s < e) {
                            accumulateRayGradient(rays, s, e, yMom, localG, flopCounter)
                        }
                        localG
                    }
                }.awaitAll()

                val merged = FloatArray(numCells)
                for (p in partials) {
                    for (j in 0 until numCells) merged[j] += p[j]
                }
                merged
            }

            // Proximal L1 Soft-Thresholding + Non-Negativity Projection (w >= 0, <= 18 dB/m)
            val wTemp = FloatArray(numCells)
            val thresh = stepAlpha * lambdaL1
            for (j in 0 until numCells) {
                val cand = yMom[j] - stepAlpha * grad[j] - thresh
                wTemp[j] = cand.coerceIn(0f, 18.0f)
            }

            // Single-step Anisotropic Total-Variation (TV) spatial smoothing to sharpen structural walls
            val wNext = FloatArray(numCells)
            for (r in 0 until rows) {
                val rowOff = r * cols
                for (c in 0 until cols) {
                    val idx = rowOff + c
                    val center = wTemp[idx]
                    var nbrSum = 0f
                    var nbrCnt = 0
                    if (c > 0) { nbrSum += wTemp[idx - 1]; nbrCnt++ }
                    if (c < cols - 1) { nbrSum += wTemp[idx + 1]; nbrCnt++ }
                    if (r > 0) { nbrSum += wTemp[idx - cols]; nbrCnt++ }
                    if (r < rows - 1) { nbrSum += wTemp[idx + cols]; nbrCnt++ }
                    val nbrMean = if (nbrCnt > 0) nbrSum / nbrCnt else center
                    wNext[idx] = ((1f - lambdaTv) * center + lambdaTv * nbrMean).coerceIn(0f, 18.0f)
                }
            }
            flopCounter.addAndGet((numCells * 10).toLong())

            // Nesterov FISTA momentum update
            val tNext = 0.5f * (1f + sqrt(1f + 4f * tFista * tFista))
            val beta = (tFista - 1f) / tNext
            for (j in 0 until numCells) {
                yMom[j] = (wNext[j] + beta * (wNext[j] - w[j])).coerceIn(0f, 18.0f)
            }
            w = wNext
            tFista = tNext
        }

        w
    }

    private fun accumulateRayGradient(
        rays: List<SparseRay>,
        startIdx: Int,
        endIdx: Int,
        yMom: FloatArray,
        outGrad: FloatArray,
        flopCounter: AtomicLong
    ) {
        var ops = 0L
        for (i in startIdx until endIdx) {
            val ray = rays[i]
            val idxs = ray.voxelIndices
            val wts = ray.chordWeights
            var pred = 0f
            for (k in idxs.indices) {
                pred += wts[k] * yMom[idxs[k]]
            }
            val res = pred - ray.excessLossDb
            for (k in idxs.indices) {
                outGrad[idxs[k]] += wts[k] * res
            }
            ops += idxs.size * 4L
        }
        flopCounter.addAndGet(ops)
    }

    /**
     * Exact Amanatides-Woo 2D Grid Voxel Traversal returning intersected voxel indices
     * and geometric chord lengths (in meters) inside each voxel.
     */
    fun traceVoxelRay(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        originX: Double,
        originY: Double,
        cellSize: Double,
        cols: Int,
        rows: Int
    ): Pair<IntArray, FloatArray> {
        val dx = x1 - x0
        val dy = y1 - y0
        val totalLen = hypot(dx, dy)
        if (totalLen < 1e-6) return IntArray(0) to FloatArray(0)

        var c = floor((x0 - originX) / cellSize).toInt()
        var r = floor((y0 - originY) / cellSize).toInt()
        val endC = floor((x1 - originX) / cellSize).toInt()
        val endR = floor((y1 - originY) / cellSize).toInt()

        val stepC = if (dx > 0) 1 else if (dx < 0) -1 else 0
        val stepR = if (dy > 0) 1 else if (dy < 0) -1 else 0

        val tDeltaX = if (stepC != 0) abs(cellSize / dx) else Double.POSITIVE_INFINITY
        val tDeltaY = if (stepR != 0) abs(cellSize / dy) else Double.POSITIVE_INFINITY

        val nextBoundX = originX + (if (stepC > 0) c + 1 else c) * cellSize
        val nextBoundY = originY + (if (stepR > 0) r + 1 else r) * cellSize

        var tMaxX = if (stepC != 0) abs((nextBoundX - x0) / dx) else Double.POSITIVE_INFINITY
        var tMaxY = if (stepR != 0) abs((nextBoundY - y0) / dy) else Double.POSITIVE_INFINITY

        val idxList = ArrayList<Int>(32)
        val lenList = ArrayList<Float>(32)
        var tCurr = 0.0
        var guard = 0
        val maxSteps = cols + rows + 8

        while (tCurr < 1.0 && guard < maxSteps) {
            guard++
            val tNext = min(1.0, min(tMaxX, tMaxY))
            val segMeters = ((tNext - tCurr) * totalLen).toFloat()
            if (c in 0 until cols && r in 0 until rows && segMeters > 1e-4f) {
                idxList.add(r * cols + c)
                lenList.add(segMeters)
            }
            tCurr = tNext
            if (c == endC && r == endR) break
            if (tMaxX < tMaxY) {
                tMaxX += tDeltaX
                c += stepC
            } else {
                tMaxY += tDeltaY
                r += stepR
            }
        }

        val outIdx = IntArray(idxList.size) { idxList[it] }
        val outLen = FloatArray(lenList.size) { lenList[it] }
        return outIdx to outLen
    }

    // -------------------------------------------------------------------------
    // Stage 4 Implementation: Matérn-3/2 Gaussian Process & Shannon Capacity
    // -------------------------------------------------------------------------
    private class GpAndCapacityResult(
        val gpMean: FloatArray,
        val gpStd: FloatArray,
        val capacityMbps: FloatArray,
        val optimalX: Double,
        val optimalY: Double,
        val optimalMeanMbps: Double,
        val activeLearningX: Double,
        val activeLearningY: Double
    )

    private suspend fun solveGaussianProcessAndCapacity(
        cols: Int,
        rows: Int,
        originX: Double,
        originY: Double,
        cellSize: Double,
        slamPoses: List<TrajectoryPose>,
        observations: List<RfObservation>,
        emitters: List<EstimatedEmitter>,
        attenuationGrid: FloatArray,
        flopCounter: AtomicLong,
        governor: ComputeGovernor
    ): GpAndCapacityResult = coroutineScope {
        val numCells = rows * cols
        val threads = governor.allowedWorkerThreads()
        governor.onProgress(
            4, "Stage 4/4: Matérn-3/2 Gaussian Process & Shannon Sweep",
            0, rows, threads, "Cholesky Kriging + Capacity Monte Carlo", null
        )

        // Build per-pose peak signal training set (subsampled up to 160 support poses for exact O(N^3) Cholesky)
        val peakByPose = observations.groupBy { it.poseId }.mapValues { (_, list) ->
            val wifiMax = list.filter { it.protocol != RadioProtocol.BLE_5 }.maxOfOrNull { it.rssiDbm }
            (wifiMax ?: list.maxOf { it.rssiDbm }).toDouble()
        }
        val rawTrain = slamPoses.mapNotNull { p ->
            val y = peakByPose[p.poseId] ?: return@mapNotNull null
            Triple(p.slamX, p.slamY, y)
        }
        val stride = max(1, rawTrain.size / 150)
        val train = rawTrain.filterIndexed { idx, _ -> idx % stride == 0 }

        val gpMean = FloatArray(numCells) { -75f }
        val gpStd = FloatArray(numCells) { 8.5f }

        val sigmaF2 = 85.0 // Signal prior variance (dB^2)
        val lengthScale = 2.6 // Spatial correlation scale (meters)
        val sigmaNoise2 = 5.5 // Measurement shadow noise variance (dB^2)
        val sqrt3 = 1.7320508075688772

        fun matern32(dist: Double): Double {
            val z = sqrt3 * dist / lengthScale
            return sigmaF2 * (1.0 + z) * exp(-z)
        }

        if (train.isNotEmpty()) {
            val n = train.size
            val priorMean = train.map { it.third }.average()
            // Build K + sigma_n^2 I and factorize via Cholesky K = L * L^T
            val cholL = Array(n) { DoubleArray(n) }
            for (i in 0 until n) {
                val (xi, yi, _) = train[i]
                for (j in 0..i) {
                    val (xj, yj, _) = train[j]
                    var sum = matern32(hypot(xi - xj, yi - yj))
                    if (i == j) sum += sigmaNoise2
                    for (k in 0 until j) {
                        sum -= cholL[i][k] * cholL[j][k]
                    }
                    cholL[i][j] = if (i == j) sqrt(max(1e-6, sum)) else sum / cholL[j][j]
                }
            }
            flopCounter.addAndGet((n.toLong() * n * n) / 3L)

            // Solve L * v = (y - priorMean) then L^T * alpha = v
            val v = DoubleArray(n)
            for (i in 0 until n) {
                var sum = train[i].third - priorMean
                for (k in 0 until i) sum -= cholL[i][k] * v[k]
                v[i] = sum / cholL[i][i]
            }
            val alpha = DoubleArray(n)
            for (i in (n - 1) downTo 0) {
                var sum = v[i]
                for (k in (i + 1) until n) sum -= cholL[k][i] * alpha[k]
                alpha[i] = sum / cholL[i][i]
            }

            // Evaluate Posterior Mean & Epistemic StdDev across all grid cells in parallel
            val sem = Semaphore(threads)
            (0 until rows).map { r ->
                async(Dispatchers.Default) {
                    sem.withPermit {
                        val cy = originY + (r + 0.5) * cellSize
                        val kStar = DoubleArray(n)
                        val wVec = DoubleArray(n)
                        for (c in 0 until cols) {
                            val cx = originX + (c + 0.5) * cellSize
                            var meanPred = priorMean
                            for (i in 0 until n) {
                                val kv = matern32(hypot(cx - train[i].first, cy - train[i].second))
                                kStar[i] = kv
                                meanPred += kv * alpha[i]
                            }
                            // Forward solve L * wVec = kStar for posterior variance = k(0) - ||wVec||^2
                            var normSq = 0.0
                            for (i in 0 until n) {
                                var s = kStar[i]
                                for (k in 0 until i) s -= cholL[i][k] * wVec[k]
                                val wi = s / cholL[i][i]
                                wVec[i] = wi
                                normSq += wi * wi
                            }
                            val postVar = (sigmaF2 - normSq).coerceAtLeast(0.35)
                            val cellIdx = r * cols + c
                            gpMean[cellIdx] = meanPred.toFloat()
                            gpStd[cellIdx] = sqrt(postVar).toFloat()
                        }
                        flopCounter.addAndGet((cols.toLong() * n * n))
                    }
                }
            }.awaitAll()
        }

        // Active Learning recommendation: interior coordinate with maximum GP epistemic uncertainty
        var maxStd = -1f
        var alX = originX + cols * 0.5 * cellSize
        var alY = originY + rows * 0.5 * cellSize
        for (r in 2 until (rows - 2)) {
            for (c in 2 until (cols - 2)) {
                val idx = r * cols + c
                if (gpStd[idx] > maxStd) {
                    maxStd = gpStd[idx]
                    alX = originX + (c + 0.5) * cellSize
                    alY = originY + (r + 0.5) * cellSize
                }
            }
        }

        // Tomographic Shannon Channel Capacity Field & Monte Carlo Optimal Relay Placement
        // C = B_eff * log2(1 + SNR), B = 160 MHz (Wi-Fi 6/7 practical efficiency factor 0.62, noise floor -92 dBm)
        val capacityMbps = FloatArray(numCells)
        val ln2 = ln(2.0)
        for (idx in 0 until numCells) {
            val snrDb = (gpMean[idx].toDouble() - (-92.0)).coerceIn(-15.0, 52.0)
            val snrLin = 10.0.pow(snrDb / 10.0)
            val cap = (160.0 * 0.62 * (ln(1.0 + snrLin) / ln2)).coerceIn(1.0, 1800.0)
            capacityMbps[idx] = cap.toFloat()
        }

        // Candidate relay placement sweep over subsampled 2x2 grid evaluating mean room capacity
        // when adding a new 5 GHz node propagating through the reconstructed tomographic attenuation field
        val evalTargets = ArrayList<Int>()
        for (r in 2 until (rows - 2) step 3) {
            for (c in 2 until (cols - 2) step 3) {
                evalTargets.add(r * cols + c)
            }
        }

        var bestRelayX = originX + cols * 0.5 * cellSize
        var bestRelayY = originY + rows * 0.5 * cellSize
        var bestMeanCap = capacityMbps.map { it.toDouble() }.average()

        val sem = Semaphore(threads)
        val candidates = evalTargets.map { candIdx ->
            async(Dispatchers.Default) {
                sem.withPermit {
                    // Penalize placing a router directly inside an inferred dense concrete wall!
                    if (attenuationGrid[candIdx] > 3.5f) return@withPermit Triple(0.0, 0.0, -1.0)
                    val cr = candIdx / cols
                    val cc = candIdx % cols
                    val rx = originX + (cc + 0.5) * cellSize
                    val ry = originY + (cr + 0.5) * cellSize

                    var capSum = 0.0
                    for (tIdx in evalTargets) {
                        val tr = tIdx / cols
                        val tc = tIdx % cols
                        val tx = originX + (tc + 0.5) * cellSize
                        val ty = originY + (tr + 0.5) * cellSize
                        val d = hypot(tx - rx, ty - ry).coerceAtLeast(0.45)

                        // Integrate tomographic obstacle attenuation along ray
                        val ray = traceVoxelRay(rx, ry, tx, ty, originX, originY, cellSize, cols, rows)
                        var wallLoss = 0.0
                        for (k in ray.first.indices) {
                            wallLoss += attenuationGrid[ray.first[k]] * ray.second[k]
                        }
                        val relayRssi = -34.5 - 20.5 * log10(d) - wallLoss
                        val combinedBestRssi = max(gpMean[tIdx].toDouble(), relayRssi)
                        val snrLin = 10.0.pow(((combinedBestRssi + 92.0).coerceIn(-15.0, 52.0)) / 10.0)
                        capSum += (160.0 * 0.62 * (ln(1.0 + snrLin) / ln2)).coerceAtMost(1800.0)
                        flopCounter.addAndGet((ray.first.size * 3 + 12).toLong())
                    }
                    Triple(rx, ry, capSum / max(1, evalTargets.size))
                }
            }
        }.awaitAll()

        for ((rx, ry, score) in candidates) {
            if (score > bestMeanCap) {
                bestMeanCap = score
                bestRelayX = rx
                bestRelayY = ry
            }
        }

        governor.onProgress(
            4, "Stage 4/4: Matérn-3/2 Gaussian Process & Shannon Sweep",
            rows, rows, threads, "Optimal placement (${"%.1f".format(bestRelayX)}m, ${"%.1f".format(bestRelayY)}m)", null
        )

        GpAndCapacityResult(
            gpMean = gpMean,
            gpStd = gpStd,
            capacityMbps = capacityMbps,
            optimalX = bestRelayX,
            optimalY = bestRelayY,
            optimalMeanMbps = bestMeanCap,
            activeLearningX = alX,
            activeLearningY = alY
        )
    }
}
