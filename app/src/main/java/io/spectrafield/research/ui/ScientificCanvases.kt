package io.spectrafield.research.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.spectrafield.research.hardware.LiveInertialState
import io.spectrafield.research.model.MobilityState
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RoamingBreadcrumb
import io.spectrafield.research.model.StationarySample
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.model.TrajectoryPose
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class HeatmapLayer(val label: String, val unit: String) {
    WALL_ATTENUATION("Walls (FISTA)", "dB/m"),
    GP_MEAN_SIGNAL("GP Signal μ", "dBm"),
    GP_UNCERTAINTY("Uncertainty σ", "dB"),
    SHANNON_CAPACITY("Capacity", "Mbps")
}

data class VoxelInspection(
    val xMeters: Double,
    val yMeters: Double,
    val attenuationDbPerM: Float,
    val gpMeanDbm: Float,
    val gpStdDb: Float,
    val capacityMbps: Float
)

/**
 * Multi-Kilometer Macro World Roaming Atlas Canvas:
 * Plots outdoor GNSS+IMU trails, dashed vehicle transit corridors, and tappable
 * auto-discovered Micro-Zone venue pins across suburbs and cities.
 */
@Composable
fun RoamingWorldAtlasCanvas(
    breadcrumbs: List<RoamingBreadcrumb>,
    discoveredZones: List<ResearchSession>,
    liveInertial: LiveInertialState,
    selectedZoneId: String?,
    onSelectZonePin: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    val zonePts = discoveredZones.mapNotNull { z ->
        val e = z.worldEastMeters ?: return@mapNotNull null
        val n = z.worldNorthMeters ?: return@mapNotNull null
        Triple(z, e, n)
    }

    val allE = breadcrumbs.map { it.eastMeters } + zonePts.map { it.second } + liveInertial.worldEastMeters
    val allN = breadcrumbs.map { it.northMeters } + zonePts.map { it.third } + liveInertial.worldNorthMeters

    val rawMinE = allE.minOrNull() ?: 0.0
    val rawMaxE = allE.maxOrNull() ?: 0.0
    val rawMinN = allN.minOrNull() ?: 0.0
    val rawMaxN = allN.maxOrNull() ?: 0.0

    val margin = max(25.0, max(rawMaxE - rawMinE, rawMaxN - rawMinN) * 0.14)
    val minE = rawMinE - margin
    val maxE = rawMaxE + margin
    val minN = rawMinN - margin
    val maxN = rawMaxN + margin
    val spanE = (maxE - minE).coerceAtLeast(50.0)
    val spanN = (maxN - minN).coerceAtLeast(50.0)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF050B14))
            .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        zoom = (zoom * gestureZoom).coerceIn(0.75f, 12.0f)
                        panOffset += pan
                    }
                }
                .pointerInput(zonePts, minE, minN, spanE, spanN, zoom, panOffset) {
                    detectTapGestures(
                        onDoubleTap = {
                            zoom = 1f
                            panOffset = Offset.Zero
                        },
                        onTap = { tap ->
                            val pad = 22f
                            val scale = min(
                                (size.width - 2 * pad) / spanE.toFloat(),
                                (size.height - 2 * pad) / spanN.toFloat()
                            ).coerceAtLeast(0.001f) * zoom
                            val left = (size.width - spanE.toFloat() * scale) * 0.5f + panOffset.x
                            val bottom = (size.height + spanN.toFloat() * scale) * 0.5f + panOffset.y

                            // Hit-test discovered Micro-Zone pins (26px touch radius)
                            var hitId: String? = null
                            var bestDist = 36f
                            for ((z, ze, zn) in zonePts) {
                                val sx = left + (ze - minE).toFloat() * scale
                                val sy = bottom - (zn - minN).toFloat() * scale
                                val d = hypot((tap.x - sx).toDouble(), (tap.y - sy).toDouble()).toFloat()
                                if (d < bestDist) {
                                    bestDist = d
                                    hitId = z.sessionId
                                }
                            }
                            if (hitId != null) {
                                onSelectZonePin(hitId)
                            }
                        }
                    )
                }
        ) {
            val pad = 22f
            val scale = min(
                (size.width - 2 * pad) / spanE.toFloat(),
                (size.height - 2 * pad) / spanN.toFloat()
            ).coerceAtLeast(0.001f) * zoom
            val left = (size.width - spanE.toFloat() * scale) * 0.5f + panOffset.x
            val bottom = (size.height + spanN.toFloat() * scale) * 0.5f + panOffset.y

            fun toScreen(e: Double, n: Double): Offset =
                Offset(left + (e - minE).toFloat() * scale, bottom - (n - minN).toFloat() * scale)

            // Adaptive Geodesic / ENU Metric Grid (10m / 50m / 200m / 1000m)
            val maxSpan = max(spanE, spanN)
            val gridStep = when {
                maxSpan > 4000.0 -> 1000.0
                maxSpan > 1200.0 -> 250.0
                maxSpan > 300.0 -> 50.0
                else -> 15.0
            }

            var ge = ceil(minE / gridStep) * gridStep
            while (ge <= maxE) {
                drawLine(Color(0x1F4F7CAC), toScreen(ge, minN), toScreen(ge, maxN), 1f)
                ge += gridStep
            }
            var gn = ceil(minN / gridStep) * gridStep
            while (gn <= maxN) {
                drawLine(Color(0x1F4F7CAC), toScreen(minE, gn), toScreen(maxE, gn), 1f)
                gn += gridStep
            }

            // Draw Roaming Breadcrumb Segments (Transit = dashed violet, Walk = RF-colored solid)
            if (breadcrumbs.size >= 2) {
                val transitDash = PathEffect.dashPathEffect(floatArrayOf(9f, 7f), 0f)
                for (i in 1 until breadcrumbs.size) {
                    val a = breadcrumbs[i - 1]
                    val b = breadcrumbs[i]
                    val p0 = toScreen(a.eastMeters, a.northMeters)
                    val p1 = toScreen(b.eastMeters, b.northMeters)
                    val isTransit = b.mobilityState == MobilityState.TRANSIT_VEHICLE ||
                        a.mobilityState == MobilityState.TRANSIT_VEHICLE

                    if (isTransit) {
                        drawLine(
                            color = VioletAccent.copy(alpha = 0.72f),
                            start = p0,
                            end = p1,
                            strokeWidth = 2.6f,
                            pathEffect = transitDash
                        )
                    } else {
                        val densityColor = when {
                            b.wifiCount + b.bleCount >= 6 -> EmeraldAccent
                            b.wifiCount + b.bleCount >= 2 -> CyanAccent
                            else -> AmberAccent.copy(alpha = 0.85f)
                        }
                        drawLine(
                            color = densityColor,
                            start = p0,
                            end = p1,
                            strokeWidth = 3.6f,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }

            // Draw Discovered Micro-Zone Pins
            for ((z, ze, zn) in zonePts) {
                val pt = toScreen(ze, zn)
                val isSel = z.sessionId == selectedZoneId
                val pinColor = if (z.isSolved) EmeraldAccent else AmberAccent
                if (isSel) {
                    drawCircle(CyanAccent.copy(alpha = 0.25f), radius = 22f, center = pt)
                    drawCircle(CyanAccent, radius = 16f, center = pt, style = Stroke(width = 2.4f))
                }
                drawCircle(Color(0xFF050B14), radius = 11f, center = pt)
                drawCircle(pinColor, radius = 8.5f, center = pt)
                if (z.visitCount > 1) {
                    drawCircle(Color.White, radius = 3.2f, center = pt)
                }
            }

            // Current Live User GNSS+IMU Marker
            val cur = toScreen(liveInertial.worldEastMeters, liveInertial.worldNorthMeters)
            drawCircle(CyanAccent.copy(alpha = 0.25f), radius = 14f, center = cur)
            drawCircle(CyanAccent, radius = 5.5f, center = cur)
        }

        val spanLabel = if (max(spanE, spanN) >= 1000.0) {
            "${"%.2f".format(spanE / 1000.0)}km × ${"%.2f".format(spanN / 1000.0)}km"
        } else {
            "${"%.0f".format(spanE)}m × ${"%.0f".format(spanN)}m"
        }

        Text(
            text = "World Atlas ($spanLabel) • ${zonePts.size} Zones • Tap Zone pin to inspect • Pinch zoom",
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .background(Color(0xCC050A12), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/**
 * Interactive 2D Pan/Zoom Spatial Tomography, SLAM Trajectory & Gaussian Process Canvas.
 */
@Composable
fun TomographyMapCanvas(
    poses: List<TrajectoryPose>,
    result: TomographyResult?,
    layer: HeatmapLayer,
    showSlamComparison: Boolean,
    showConfidenceCircles: Boolean,
    showGroundTruthOverlay: Boolean,
    onVoxelInspected: (VoxelInspection?) -> Unit,
    modifier: Modifier = Modifier
) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    val minX = result?.originX ?: ((poses.minOfOrNull { min(it.rawX, it.slamX) } ?: -2.0) - 2.0)
    val minY = result?.originY ?: ((poses.minOfOrNull { min(it.rawY, it.slamY) } ?: -2.0) - 2.0)
    val maxX = if (result != null) {
        result.originX + result.gridCols * result.cellSizeMeters
    } else {
        (poses.maxOfOrNull { max(it.rawX, it.slamX) } ?: 10.0) + 2.0
    }
    val maxY = if (result != null) {
        result.originY + result.gridRows * result.cellSizeMeters
    } else {
        (poses.maxOfOrNull { max(it.rawY, it.slamY) } ?: 10.0) + 2.0
    }

    val worldW = (maxX - minX).coerceAtLeast(4.0)
    val worldH = (maxY - minY).coerceAtLeast(4.0)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF050A12))
            .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(result, minX, minY, worldW, worldH) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        zoom = (zoom * gestureZoom).coerceIn(0.8f, 6.0f)
                        panOffset += pan
                    }
                }
                .pointerInput(result, zoom, panOffset) {
                    detectTapGestures(
                        onDoubleTap = {
                            zoom = 1f
                            panOffset = Offset.Zero
                            onVoxelInspected(null)
                        },
                        onTap = { tapPos ->
                            val r = result ?: return@detectTapGestures
                            val pad = 24f
                            val baseScale = min(
                                (size.width - 2 * pad) / worldW.toFloat(),
                                (size.height - 2 * pad) / worldH.toFloat()
                            ) * zoom
                            val drawW = worldW.toFloat() * baseScale
                            val drawH = worldH.toFloat() * baseScale
                            val left = (size.width - drawW) * 0.5f + panOffset.x
                            val bottom = (size.height + drawH) * 0.5f + panOffset.y

                            val wx = minX + ((tapPos.x - left) / baseScale).toDouble()
                            val wy = minY + ((bottom - tapPos.y) / baseScale).toDouble()
                            val col = floor((wx - r.originX) / r.cellSizeMeters).toInt()
                            val row = floor((wy - r.originY) / r.cellSizeMeters).toInt()
                            if (col in 0 until r.gridCols && row in 0 until r.gridRows) {
                                val idx = row * r.gridCols + col
                                onVoxelInspected(
                                    VoxelInspection(
                                        xMeters = wx,
                                        yMeters = wy,
                                        attenuationDbPerM = r.attenuationGridDbPerM.getOrElse(idx) { 0f },
                                        gpMeanDbm = r.gpMeanDbmGrid.getOrElse(idx) { -75f },
                                        gpStdDb = r.gpStdDbGrid.getOrElse(idx) { 6f },
                                        capacityMbps = r.shannonCapacityMbpsGrid.getOrElse(idx) { 0f }
                                    )
                                )
                            }
                        }
                    )
                }
        ) {
            val pad = 24f
            val baseScale = min(
                (size.width - 2 * pad) / worldW.toFloat(),
                (size.height - 2 * pad) / worldH.toFloat()
            ).coerceAtLeast(1f) * zoom

            val drawW = worldW.toFloat() * baseScale
            val drawH = worldH.toFloat() * baseScale
            val left = (size.width - drawW) * 0.5f + panOffset.x
            val bottom = (size.height + drawH) * 0.5f + panOffset.y

            fun toScreen(wx: Double, wy: Double): Offset =
                Offset(left + ((wx - minX).toFloat() * baseScale), bottom - ((wy - minY).toFloat() * baseScale))

            if (result != null) {
                val cols = result.gridCols
                val rows = result.gridRows
                val csPx = (result.cellSizeMeters.toFloat() * baseScale) + 0.6f

                val values = when (layer) {
                    HeatmapLayer.WALL_ATTENUATION -> result.attenuationGridDbPerM
                    HeatmapLayer.GP_MEAN_SIGNAL -> result.gpMeanDbmGrid
                    HeatmapLayer.GP_UNCERTAINTY -> result.gpStdDbGrid
                    HeatmapLayer.SHANNON_CAPACITY -> result.shannonCapacityMbpsGrid
                }
                val vMin = when (layer) {
                    HeatmapLayer.WALL_ATTENUATION -> 0f
                    HeatmapLayer.GP_MEAN_SIGNAL -> -90f
                    HeatmapLayer.GP_UNCERTAINTY -> 0.8f
                    HeatmapLayer.SHANNON_CAPACITY -> 20f
                }
                val vMax = when (layer) {
                    HeatmapLayer.WALL_ATTENUATION -> max(2.5f, values.maxOrNull() ?: 6f)
                    HeatmapLayer.GP_MEAN_SIGNAL -> -38f
                    HeatmapLayer.GP_UNCERTAINTY -> max(4.5f, values.maxOrNull() ?: 9f)
                    HeatmapLayer.SHANNON_CAPACITY -> max(400f, values.maxOrNull() ?: 1100f)
                }

                for (r in 0 until rows) {
                    val wyTop = result.originY + (r + 1) * result.cellSizeMeters
                    for (c in 0 until cols) {
                        val idx = r * cols + c
                        val rawV = values.getOrElse(idx) { vMin }
                        val norm = ((rawV - vMin) / max(1e-3f, vMax - vMin)).coerceIn(0f, 1f)
                        drawRect(
                            color = colormapFor(layer, norm),
                            topLeft = toScreen(result.originX + c * result.cellSizeMeters, wyTop),
                            size = Size(csPx, csPx)
                        )
                    }
                }
            }

            val gridStep = if (worldW > 24.0) 4.0 else 2.0
            var gx = ceil(minX / gridStep) * gridStep
            while (gx <= maxX) {
                drawLine(Color(0x286C8BB5), toScreen(gx, minY), toScreen(gx, maxY), 1f)
                gx += gridStep
            }
            var gy = ceil(minY / gridStep) * gridStep
            while (gy <= maxY) {
                drawLine(Color(0x286C8BB5), toScreen(minX, gy), toScreen(maxX, gy), 1f)
                gy += gridStep
            }

            if (showGroundTruthOverlay && result != null && result.syntheticWalls.isNotEmpty()) {
                val dash = PathEffect.dashPathEffect(floatArrayOf(10f, 7f), 0f)
                for (w in result.syntheticWalls) {
                    drawLine(
                        color = Color(0xAAFFFFFF),
                        start = toScreen(w.x1, w.y1),
                        end = toScreen(w.x2, w.y2),
                        strokeWidth = 3.2f,
                        pathEffect = dash,
                        cap = StrokeCap.Round
                    )
                }
            }

            if (poses.size >= 2) {
                if (showSlamComparison) {
                    val rawPath = Path()
                    poses.forEachIndexed { idx, p ->
                        val pt = toScreen(p.rawX, p.rawY)
                        if (idx == 0) rawPath.moveTo(pt.x, pt.y) else rawPath.lineTo(pt.x, pt.y)
                    }
                    drawPath(
                        path = rawPath,
                        color = AmberAccent.copy(alpha = 0.62f),
                        style = Stroke(
                            width = 2.6f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
                        )
                    )
                }

                val slamPath = Path()
                poses.forEachIndexed { idx, p ->
                    val pt = toScreen(p.slamX, p.slamY)
                    if (idx == 0) slamPath.moveTo(pt.x, pt.y) else slamPath.lineTo(pt.x, pt.y)
                }
                drawPath(slamPath, CyanAccent, style = Stroke(width = 3.4f, cap = StrokeCap.Round))

                if (showSlamComparison && result != null) {
                    val poseMap = poses.associateBy { it.poseId }
                    for (lc in result.loopClosures) {
                        val pa = poseMap[lc.poseIdA] ?: continue
                        val pb = poseMap[lc.poseIdB] ?: continue
                        drawLine(
                            color = VioletAccent.copy(alpha = 0.85f),
                            start = toScreen(pa.slamX, pa.slamY),
                            end = toScreen(pb.slamX, pb.slamY),
                            strokeWidth = 2.2f
                        )
                    }
                }
            }

            if (result != null) {
                for (em in result.estimatedEmitters.take(18)) {
                    val center = toScreen(em.x, em.y)
                    val protoColor = colorForProtocol(em.protocol)

                    if (showConfidenceCircles) {
                        val radPx = (em.confidenceRadius95m.toFloat() * baseScale).coerceAtLeast(6f)
                        drawCircle(protoColor.copy(alpha = 0.12f), radius = radPx, center = center)
                        drawCircle(protoColor.copy(alpha = 0.45f), radius = radPx, center = center, style = Stroke(width = 1.4f))
                    }

                    if (showGroundTruthOverlay && em.groundTruthX != null && em.groundTruthY != null) {
                        val gtPt = toScreen(em.groundTruthX, em.groundTruthY)
                        drawLine(
                            color = Color.White.copy(alpha = 0.7f),
                            start = center,
                            end = gtPt,
                            strokeWidth = 1.6f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))
                        )
                        drawCircle(Color.White, radius = 5.5f, center = gtPt, style = Stroke(width = 2f))
                    }

                    drawCircle(color = Color(0xFF050A12), radius = 8.5f, center = center)
                    drawCircle(color = protoColor, radius = 6.2f, center = center)
                }

                if (layer == HeatmapLayer.GP_UNCERTAINTY) {
                    val al = toScreen(result.activeLearningTargetX, result.activeLearningTargetY)
                    drawCircle(CoralAlert, radius = 12f, center = al, style = Stroke(width = 2.4f))
                    drawLine(CoralAlert, Offset(al.x - 17f, al.y), Offset(al.x + 17f, al.y), strokeWidth = 2.2f)
                    drawLine(CoralAlert, Offset(al.x, al.y - 17f), Offset(al.x, al.y + 17f), strokeWidth = 2.2f)
                }

                if (layer == HeatmapLayer.SHANNON_CAPACITY) {
                    val opt = toScreen(result.optimalNodeX, result.optimalNodeY)
                    drawCircle(EmeraldAccent, radius = 13f, center = opt, style = Stroke(width = 2.8f))
                    drawCircle(Color.White, radius = 4.5f, center = opt)
                }
            }
        }

        Text(
            text = "Pinch zoom • Tap voxel to inspect • Double-tap reset (${"%.1f".format(worldW)}m × ${"%.1f".format(worldH)}m)",
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 10.dp, vertical = 6.dp)
                .background(Color(0xBB050A12), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun LiveSurveyRadarCanvas(
    poses: List<TrajectoryPose>,
    liveInertial: LiveInertialState,
    onTapAnchorCoordinate: (Double, Double) -> Unit,
    modifier: Modifier = Modifier
) {
    val allX = poses.map { it.rawX } + liveInertial.x
    val allY = poses.map { it.rawY } + liveInertial.y
    val minX = min(-4.0, (allX.minOrNull() ?: 0.0) - 3.0)
    val maxX = max(4.0, (allX.maxOrNull() ?: 0.0) + 3.0)
    val minY = min(-4.0, (allY.minOrNull() ?: 0.0) - 3.0)
    val maxY = max(4.0, (allY.maxOrNull() ?: 0.0) + 3.0)
    val spanX = (maxX - minX).coerceAtLeast(8.0)
    val spanY = (maxY - minY).coerceAtLeast(8.0)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF060E1A))
            .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(minX, minY, spanX, spanY) {
                    detectTapGestures { tap ->
                        val pad = 20f
                        val scale = min(
                            (size.width - 2 * pad) / spanX.toFloat(),
                            (size.height - 2 * pad) / spanY.toFloat()
                        )
                        val left = (size.width - spanX.toFloat() * scale) * 0.5f
                        val bottom = (size.height + spanY.toFloat() * scale) * 0.5f
                        val wx = minX + ((tap.x - left) / scale).toDouble()
                        val wy = minY + ((bottom - tap.y) / scale).toDouble()
                        onTapAnchorCoordinate(wx, wy)
                    }
                }
        ) {
            val pad = 20f
            val scale = min(
                (size.width - 2 * pad) / spanX.toFloat(),
                (size.height - 2 * pad) / spanY.toFloat()
            ).coerceAtLeast(1f)
            val left = (size.width - spanX.toFloat() * scale) * 0.5f
            val bottom = (size.height + spanY.toFloat() * scale) * 0.5f

            fun toScreen(wx: Double, wy: Double): Offset =
                Offset(left + (wx - minX).toFloat() * scale, bottom - (wy - minY).toFloat() * scale)

            val step = if (max(spanX, spanY) > 18.0) 2.0 else 1.0
            var gx = ceil(minX / step) * step
            while (gx <= maxX) {
                drawLine(Color(0x2200E5FF), toScreen(gx, minY), toScreen(gx, maxY), 1f)
                gx += step
            }
            var gy = ceil(minY / step) * step
            while (gy <= maxY) {
                drawLine(Color(0x2200E5FF), toScreen(minX, gy), toScreen(maxX, gy), 1f)
                gy += step
            }

            val orig = toScreen(0.0, 0.0)
            drawLine(Color(0x55FFFFFF), Offset(orig.x - 10f, orig.y), Offset(orig.x + 10f, orig.y), 1.5f)
            drawLine(Color(0x55FFFFFF), Offset(orig.x, orig.y - 10f), Offset(orig.x, orig.y + 10f), 1.5f)

            if (poses.isNotEmpty()) {
                val path = Path()
                poses.forEachIndexed { idx, p ->
                    val pt = toScreen(p.rawX, p.rawY)
                    if (idx == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
                }
                path.lineTo(toScreen(liveInertial.x, liveInertial.y).x, toScreen(liveInertial.x, liveInertial.y).y)
                drawPath(path, CyanAccent, style = Stroke(width = 3.2f, cap = StrokeCap.Round))

                for (p in poses) {
                    val pt = toScreen(p.rawX, p.rawY)
                    if (p.isGroundTruthAnchor) {
                        drawCircle(AmberAccent, radius = 6.5f, center = pt)
                    } else {
                        drawCircle(CyanAccent.copy(alpha = 0.65f), radius = 3.2f, center = pt)
                    }
                }
            }

            val cur = toScreen(liveInertial.x, liveInertial.y)
            val hdg = liveInertial.headingRad
            val tip = Offset(cur.x + (cos(hdg) * 24.0).toFloat(), cur.y - (sin(hdg) * 24.0).toFloat())
            drawLine(EmeraldAccent, cur, tip, strokeWidth = 3.5f, cap = StrokeCap.Round)
            drawCircle(EmeraldAccent.copy(alpha = 0.25f), radius = 14f, center = cur)
            drawCircle(EmeraldAccent, radius = 6f, center = cur)
        }

        Text(
            text = "Zone Pos (${"%.1f".format(liveInertial.x)}m, ${"%.1f".format(liveInertial.y)}m, Δz=${"%.1f".format(liveInertial.z)}m) • ${liveInertial.mobilityState.label}",
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .background(Color(0xBB050A12), RoundedCornerShape(6.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun MultipathOscilloscopeCanvas(
    samples: List<StationarySample>,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF050A12))
            .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val midY = h * 0.54f

            for (i in 1..3) {
                val y = h * (i / 4f)
                drawLine(Color(0x1E00E5FF), Offset(0f, y), Offset(w, y), 1f)
            }
            for (i in 1..5) {
                val x = w * (i / 6f)
                drawLine(Color(0x1E00E5FF), Offset(x, 0f), Offset(x, h), 1f)
            }

            if (samples.size < 2) return@Canvas
            val n = samples.size
            val rssiPath = Path()
            val pertPath = Path()

            samples.forEachIndexed { idx, s ->
                val x = (idx.toFloat() / max(1, n - 1)) * w
                val rssiNorm = ((s.connectedRssiDbm.toFloat() + 95f) / 65f).coerceIn(0f, 1f)
                val yRssi = midY - 8f - rssiNorm * (midY - 16f)

                val pertNorm = (s.perturbationIndex.toFloat() / 5.5f).coerceIn(0f, 1f)
                val yPert = h - 8f - pertNorm * (h - midY - 14f)

                if (idx == 0) {
                    rssiPath.moveTo(x, yRssi)
                    pertPath.moveTo(x, yPert)
                } else {
                    rssiPath.lineTo(x, yRssi)
                    pertPath.lineTo(x, yPert)
                }
            }

            drawPath(rssiPath, CyanAccent, style = Stroke(width = 2.6f, cap = StrokeCap.Round))
            drawPath(pertPath, AmberAccent, style = Stroke(width = 2.4f, cap = StrokeCap.Round))
        }
    }
}

fun colorForProtocol(protocol: RadioProtocol): Color = when (protocol) {
    RadioProtocol.WIFI_6 -> EmeraldAccent
    RadioProtocol.WIFI_5 -> CyanAccent
    RadioProtocol.WIFI_2_4 -> AmberAccent
    RadioProtocol.BLE_5 -> VioletAccent
}

private fun colormapFor(layer: HeatmapLayer, t: Float): Color {
    return when (layer) {
        HeatmapLayer.WALL_ATTENUATION -> {
            when {
                t < 0.08f -> Color(0xFF070D18)
                t < 0.35f -> lerpColor(Color(0xFF141E38), Color(0xFF6A1B9A), (t - 0.08f) / 0.27f)
                t < 0.70f -> lerpColor(Color(0xFF6A1B9A), Color(0xFFFF5252), (t - 0.35f) / 0.35f)
                else -> lerpColor(Color(0xFFFF5252), Color(0xFFFFF59D), (t - 0.70f) / 0.30f)
            }
        }
        HeatmapLayer.GP_MEAN_SIGNAL, HeatmapLayer.SHANNON_CAPACITY -> {
            when {
                t < 0.33f -> lerpColor(Color(0xFF121830), Color(0xFF006978), t / 0.33f)
                t < 0.66f -> lerpColor(Color(0xFF006978), Color(0xFF00C853), (t - 0.33f) / 0.33f)
                else -> lerpColor(Color(0xFF00C853), Color(0xFFEAFF70), (t - 0.66f) / 0.34f)
            }
        }
        HeatmapLayer.GP_UNCERTAINTY -> {
            when {
                t < 0.5f -> lerpColor(Color(0xFF0A1D2A), Color(0xFF5E35B1), t / 0.5f)
                else -> lerpColor(Color(0xFF5E35B1), Color(0xFFFF5252), (t - 0.5f) / 0.5f)
            }
        }
    }
}

private fun lerpColor(a: Color, b: Color, frac: Float): Color {
    val f = frac.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * f,
        green = a.green + (b.green - a.green) * f,
        blue = a.blue + (b.blue - a.blue) * f,
        alpha = 1f
    )
}
