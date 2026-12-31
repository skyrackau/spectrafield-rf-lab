package io.spectrafield.research.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.spectrafield.research.data.LoadedSessionBundle
import io.spectrafield.research.hardware.LiveInertialState
import io.spectrafield.research.hardware.LiveRfSnapshot
import io.spectrafield.research.model.ComputeProgressState
import io.spectrafield.research.model.HardwareDiagnostics
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RoamingBreadcrumb
import io.spectrafield.research.model.SessionKind
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.science.RoamingStatusSnapshot
import kotlin.math.hypot

// =============================================================================
// TAB 1: EVERYWHERE ROAMING ATLAS & FIELD SURVEY
// =============================================================================
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FieldSurveyTab(
    hardware: HardwareDiagnostics,
    rfSnapshot: LiveRfSnapshot,
    inertial: LiveInertialState,
    hasPermissions: Boolean,
    isEverywhereRoaming: Boolean,
    roamingStatus: RoamingStatusSnapshot,
    roamingTrail: List<RoamingBreadcrumb>,
    isRecordingManual: Boolean,
    activeSurveyPoses: List<TrajectoryPose>,
    activeObsCount: Int,
    sessions: List<ResearchSession>,
    selectedBundle: LoadedSessionBundle?,
    onRequestPermissions: () -> Unit,
    onOpenDevOptions: () -> Unit,
    onStartEverywhereRoaming: () -> Unit,
    onStopEverywhereRoaming: () -> Unit,
    onSimulateMultiPlaceRoam: () -> Unit,
    onStartManualSurvey: () -> Unit,
    onStopManualSurvey: () -> Unit,
    onManualStep: () -> Unit,
    onPinAnchor: (Double, Double) -> Unit,
    onSelectSession: (String) -> Unit,
    onGenerateBenchmark: () -> Unit,
    onDeleteSelected: () -> Unit,
    onJumpToTomography: () -> Unit
) {
    var showWorldAtlasView by remember { mutableStateOf(true) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!hasPermissions) {
            InstrumentCard(borderColor = AmberAccent) {
                Text("RF, GNSS & Inertial Permissions Required", fontWeight = FontWeight.Bold, color = AmberAccent)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Grant Fine Location (GPS + Wi-Fi BSSIDs), Nearby Wi-Fi, Bluetooth Scan, and Physical Activity so Everywhere Roaming can fuse outdoor GPS with indoor footsteps.",
                    fontSize = 12.sp,
                    color = TextMuted
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = onRequestPermissions,
                    colors = ButtonDefaults.buttonColors(containerColor = AmberAccent, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Grant Samsung S25 Research Permissions", fontWeight = FontWeight.Bold)
                }
            }
        }

        // PRIMARY CARD: Everywhere Roaming Mode (All-Day Auto-Segmenting GNSS + RF Atlas)
        InstrumentCard(
            borderColor = when {
                isEverywhereRoaming -> EmeraldAccent
                isRecordingManual -> CyanAccent
                else -> CyanAccent.copy(alpha = 0.55f)
            }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Public,
                            contentDescription = null,
                            tint = if (isEverywhereRoaming) EmeraldAccent else CyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (isEverywhereRoaming) "EVERYWHERE ROAMING ACTIVE" else "Everywhere Roaming Atlas",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (isEverywhereRoaming) EmeraldAccent else TextPrimary
                        )
                    }
                    Text(
                        if (isEverywhereRoaming) {
                            roamingStatus.statusDetail
                        } else {
                            "Carry your S25 anywhere: fuses outdoor GPS + indoor footsteps, skips driving, and auto-splits each place into a 0.35m room map."
                        },
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (!isEverywhereRoaming) {
                    Button(
                        onClick = {
                            showWorldAtlasView = true
                            onStartEverywhereRoaming()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent, contentColor = Color.Black)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Roam", fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onStopEverywhereRoaming,
                        colors = ButtonDefaults.buttonColors(containerColor = CoralAlert, contentColor = Color.White)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Stop", fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // View Mode Chips: Macro World Trail vs Local Room Radar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = showWorldAtlasView,
                        onClick = { showWorldAtlasView = true },
                        label = { Text("World Trail (${roamingTrail.size})", fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CyanAccent.copy(alpha = 0.22f),
                            selectedLabelColor = CyanAccent
                        )
                    )
                    FilterChip(
                        selected = !showWorldAtlasView,
                        onClick = { showWorldAtlasView = false },
                        label = { Text("Local Room Radar", fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CyanAccent.copy(alpha = 0.22f),
                            selectedLabelColor = CyanAccent
                        )
                    )
                }

                StatusPill(
                    text = inertial.mobilityState.label +
                        (inertial.gpsAccuracyMeters?.let { " ±${"%.0f".format(it)}m" } ?: ""),
                    color = when (inertial.mobilityState.name) {
                        "TRANSIT_VEHICLE" -> VioletAccent
                        "OUTDOOR_WALK" -> EmeraldAccent
                        else -> CyanAccent
                    }
                )
            }

            Spacer(Modifier.height(8.dp))

            if (showWorldAtlasView) {
                val discoveredZones = sessions.filter { !it.isSyntheticBenchmark }
                RoamingWorldAtlasCanvas(
                    breadcrumbs = roamingTrail,
                    discoveredZones = discoveredZones,
                    liveInertial = inertial,
                    selectedZoneId = selectedBundle?.session?.sessionId,
                    onSelectZonePin = { zid -> onSelectSession(zid) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(245.dp)
                )
            } else {
                val radarPoses = if (isRecordingManual) activeSurveyPoses else (selectedBundle?.poses ?: emptyList())
                LiveSurveyRadarCanvas(
                    poses = radarPoses,
                    liveInertial = inertial,
                    onTapAnchorCoordinate = { wx, wy -> onPinAnchor(wx, wy) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(245.dp)
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isRecordingManual) {
                    OutlinedButton(
                        onClick = {
                            showWorldAtlasView = false
                            onStartManualSurvey()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Single-Room Walk", fontSize = 11.sp)
                    }
                } else {
                    Button(
                        onClick = onStopManualSurvey,
                        colors = ButtonDefaults.buttonColors(containerColor = CoralAlert, contentColor = Color.White),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Finish Room ($activeObsCount)", fontSize = 11.sp)
                    }
                }

                OutlinedButton(
                    onClick = onManualStep,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("+ Step (0.75m)", fontSize = 11.sp)
                }
            }
        }

        // Discovered Places / Micro-Zones & Synthetic Simulators
        InstrumentCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Discovered Zones & Datasets (${sessions.size})", style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        showWorldAtlasView = true
                        onSimulateMultiPlaceRoam()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Public, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Sim 1.3km City Roam", fontSize = 10.sp)
                }
                OutlinedButton(
                    onClick = onGenerateBenchmark,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Sim Lab Floorplan", fontSize = 10.sp)
                }
            }

            Spacer(Modifier.height(8.dp))
            for (s in sessions) {
                val isSelected = s.sessionId == selectedBundle?.session?.sessionId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) Color(0xFF182A44) else Color(0xFF0A111D))
                        .border(
                            1.dp,
                            if (isSelected) CyanAccent else Color(0xFF182436),
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { onSelectSession(s.sessionId) }
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = s.title,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        val visitTag = if (s.sessionKind == SessionKind.AUTO_MICRO_ZONE) {
                            " • ${s.visitCount} visit(s)"
                        } else ""
                        Text(
                            text = "${s.sessionKind.badge}$visitTag • ${s.poseCount} poses • ${s.uniqueEmitterCount} emitters",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextMuted
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    StatusPill(
                        text = if (s.isSolved) "SOLVED" else "QUEUED",
                        color = if (s.isSolved) EmeraldAccent else AmberAccent
                    )
                    if (isSelected && sessions.size > 1) {
                        IconButton(onClick = onDeleteSelected, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "Delete session",
                                tint = TextMuted,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }
                }
            }

            if (selectedBundle != null) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = onJumpToTomography,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = Color.Black)
                ) {
                    Icon(Icons.Default.Radar, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (selectedBundle.tomographyResult != null) "View 0.35m Tomography Map for Selected Zone"
                        else "Open Selected Zone & Run Multi-Core Solver",
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // Samsung Galaxy S25 Hardware Telemetry Matrix
        InstrumentCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${hardware.deviceModel} • API ${hardware.sdkInt}", style = MaterialTheme.typography.titleMedium)
                StatusPill(
                    text = "${hardware.cpuCores} Cores • ${"%.1f".format(hardware.batteryTempCelsius)}°C",
                    color = EmeraldAccent
                )
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CapabilityBadge(
                    hardware.gpsAccuracyMeters?.let { "GNSS ±${"%.0f".format(it)}m" } ?: "GNSS Fused",
                    hardware.gpsFixActive
                )
                CapabilityBadge("Wi-Fi 7 (11be)", hardware.hasWifi7_11beSupport)
                CapabilityBadge("6 GHz Band", hardware.hasWifi6GhzSupport)
                CapabilityBadge("802.11mc RTT", hardware.hasWifiRttHardware)
                CapabilityBadge("BLE 5.4 (${"%.0f".format(rfSnapshot.blePacketsPerSec)} pkt/s)", hardware.bleEnabled)
                CapabilityBadge(
                    inertial.pressureHpa?.let { "Baro ${"%.1f".format(it)} hPa" } ?: "Barometer",
                    hardware.hasBarometer
                )
            }

            if (hardware.isWifiScanThrottledEstimate) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF162235))
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Optional: Unthrottle Multi-AP Sweeps",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = CyanAccent
                        )
                        Text(
                            "Toggle 'Wi-Fi scan throttling' OFF in Developer Options for 2s full sweeps while walking.",
                            fontSize = 10.sp,
                            color = TextMuted
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onOpenDevOptions) {
                        Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Dev Opts", fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

// =============================================================================
// TAB 2: INTERACTIVE 2D RF TOMOGRAPHY & GAUSSIAN PROCESS WORKSTATION
// =============================================================================
@Composable
fun TomographyMapTab(
    bundle: LoadedSessionBundle?,
    computeProgress: ComputeProgressState,
    onRunStandardSolve: () -> Unit,
    onRunDeepSolve: () -> Unit
) {
    var activeLayer by remember { mutableStateOf(HeatmapLayer.WALL_ATTENUATION) }
    var showSlamDiff by remember { mutableStateOf(true) }
    var showConfidence by remember { mutableStateOf(true) }
    var showGroundTruth by remember { mutableStateOf(true) }
    var inspectedVoxel by remember { mutableStateOf<VoxelInspection?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (bundle == null) {
            InstrumentCard {
                Text("No Zone selected. Start Everywhere Roaming or pick a Zone on the Atlas tab.")
            }
            return@Column
        }

        val tomo = bundle.tomographyResult

        InstrumentCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(bundle.session.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (tomo != null) {
                            "${tomo.gridCols}×${tomo.gridRows} voxels (${"%.2f".format(tomo.cellSizeMeters)}m) • ${"%.1f".format(tomo.estimatedMflops)} MFLOPS" +
                                (tomo.apLocalizationRmseMeters?.let { " • AP RMSE ${"%.2f".format(it)}m" } ?: "")
                        } else {
                            "${bundle.poses.size} poses (${bundle.session.visitCount} visit(s)) — queued for idle compute"
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (tomo != null) EmeraldAccent else AmberAccent
                    )
                }
                if (!computeProgress.isRunning) {
                    Button(
                        onClick = onRunStandardSolve,
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = Color.Black)
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (tomo == null) "Solve Zone" else "Re-Solve", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }

            if (computeProgress.isRunning) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${computeProgress.stageName} (${computeProgress.activeThreads} threads • ${"%.1f".format(computeProgress.batteryTempCelsius)}°C)",
                    fontSize = 11.sp,
                    color = CyanAccent,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { computeProgress.progressFraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = CyanAccent
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (layer in HeatmapLayer.entries) {
                FilterChip(
                    selected = activeLayer == layer,
                    onClick = { activeLayer = layer },
                    label = { Text(layer.label, fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = CyanAccent.copy(alpha = 0.22f),
                        selectedLabelColor = CyanAccent
                    )
                )
            }
        }

        TomographyMapCanvas(
            poses = bundle.poses,
            result = tomo,
            layer = activeLayer,
            showSlamComparison = showSlamDiff,
            showConfidenceCircles = showConfidence,
            showGroundTruthOverlay = showGroundTruth,
            onVoxelInspected = { inspectedVoxel = it },
            modifier = Modifier
                .fillMaxWidth()
                .height(330.dp)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = showSlamDiff,
                onClick = { showSlamDiff = !showSlamDiff },
                label = { Text("Raw vs SLAM Drift", fontSize = 11.sp) }
            )
            FilterChip(
                selected = showConfidence,
                onClick = { showConfidence = !showConfidence },
                label = { Text("95% Cramér-Rao Circles", fontSize = 11.sp) }
            )
            if (bundle.syntheticWalls.isNotEmpty()) {
                FilterChip(
                    selected = showGroundTruth,
                    onClick = { showGroundTruth = !showGroundTruth },
                    label = { Text("Ground-Truth Walls/APs", fontSize = 11.sp) }
                )
            }
        }

        inspectedVoxel?.let { v ->
            InstrumentCard(borderColor = CyanAccent) {
                Text(
                    "Voxel Probe @ (${"%.2f".format(v.xMeters)}m, ${"%.2f".format(v.yMeters)}m)",
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = CyanAccent,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Excess Wall Loss: ${"%.2f".format(v.attenuationDbPerM)} dB/m  |  GP Mean μ: ${"%.1f".format(v.gpMeanDbm)} dBm\n" +
                        "Epistemic σ: ±${"%.2f".format(v.gpStdDb)} dB  |  Shannon Cap: ${"%.0f".format(v.capacityMbps)} Mbps",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextPrimary
                )
            }
        }

        if (tomo != null) {
            InstrumentCard {
                Text("Zone Spatial Synthesis & Active Learning", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                MetricRow("SLAM Loop Closures", "${tomo.loopClosures.size} edges (mean drift fixed: ${"%.2f".format(tomo.meanSlamCorrectionMeters)} m)")
                MetricRow("Optimal Relay Coord", "(${"%.1f".format(tomo.optimalNodeX)} m, ${"%.1f".format(tomo.optimalNodeY)} m) → ${"%.0f".format(tomo.optimalMeanCapacityMbps)} Mbps avg")
                MetricRow("Active-Learning Next Walk", "(${"%.1f".format(tomo.activeLearningTargetX)} m, ${"%.1f".format(tomo.activeLearningTargetY)} m) [Max GP σ]")
                tomo.apLocalizationRmseMeters?.let { rmse ->
                    MetricRow("Ground-Truth Emitter RMSE", "${"%.2f".format(rmse)} m across ${tomo.estimatedEmitters.size} transmitters")
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onRunDeepSolve,
                    enabled = !computeProgress.isRunning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Run Deep Super-Resolution FISTA Pass (1,100 Iterations)", fontSize = 11.sp)
                }
            }

            InstrumentCard {
                Text("Localized Transmitters — Path-Loss MLE (P₀, γ, σ_ψ)", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                for (em in tomo.estimatedEmitters.take(15)) {
                    val gtErr = if (em.groundTruthX != null && em.groundTruthY != null) {
                        hypot(em.x - em.groundTruthX, em.y - em.groundTruthY)
                    } else null

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF09101C))
                            .padding(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "${em.label} (${em.protocol.shortLabel})",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = colorForProtocol(em.protocol)
                            )
                            Text(
                                "n=${em.observationCount}" + if (em.rttObservationCount > 0) " • RTT=${em.rttObservationCount}" else "",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted
                            )
                        }
                        Text(
                            "Est (${"%.2f".format(em.x)}m, ${"%.2f".format(em.y)}m) ±${"%.2f".format(em.confidenceRadius95m)}m" +
                                (gtErr?.let { " [GT err ${"%.2f".format(it)}m]" } ?: ""),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextPrimary
                        )
                        Text(
                            "γ = ${"%.2f".format(em.pathLossExponentGamma)}  •  P₀ = ${"%.1f".format(em.p0Dbm)} dBm  •  σ_ψ = ${"%.1f".format(em.shadowSigmaDb)} dB",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextMuted
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// TAB 3: IDLE PROCESSOR SUPERCOMPUTING & MULTI-ZONE BATCH SOLVER
// =============================================================================
@Composable
fun IdleComputeLabTab(
    hardware: HardwareDiagnostics,
    progress: ComputeProgressState,
    autoIdleEnabled: Boolean,
    strictDozeRequired: Boolean,
    sessions: List<ResearchSession>,
    selectedBundle: LoadedSessionBundle?,
    onToggleIdleConfig: (Boolean, Boolean) -> Unit,
    onRunStandardSolve: () -> Unit,
    onRunDeepOvernightSolve: () -> Unit,
    onBatchSolveAllUnsolved: () -> Unit
) {
    val unsolvedCount = sessions.count { !it.isSolved && it.poseCount >= 3 }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        InstrumentCard(borderColor = CyanAccent) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Memory, contentDescription = null, tint = CyanAccent)
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("Idle Processor & Thermal Governor", style = MaterialTheme.typography.titleMedium)
                        Text("${hardware.deviceModel} • ${hardware.cpuCores} Hardware Threads", fontSize = 11.sp, color = TextMuted)
                    }
                }
                StatusPill(
                    text = hardware.thermalStatusLabel,
                    color = if (hardware.thermalStatusCode <= 1) EmeraldAccent else AmberAccent
                )
            }

            Spacer(Modifier.height(10.dp))
            MetricRow("Battery & Charger", "${hardware.batteryPercent}% • ${if (hardware.isCharging) "CHARGING (READY)" else "ON BATTERY"}")
            MetricRow("Battery Temperature", "${"%.1f".format(hardware.batteryTempCelsius)} °C (Auto-throttles > 38.2°C, pauses > 40.5°C)")
            hardware.thermalHeadroom?.let {
                MetricRow("OS Thermal Headroom (10s)", "${"%.2f".format(it)} (1.0 = throttling threshold)")
            }
            MetricRow("Queued Discovered Zones", "$unsolvedCount unsolved of ${sessions.size} total zone(s)")

            if (unsolvedCount > 0 && !progress.isRunning) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onBatchSolveAllUnsolved,
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Batch-Solve All $unsolvedCount Queued Zones Now", fontWeight = FontWeight.Bold)
                }
            }
        }

        InstrumentCard {
            Text("Autonomous Overnight Charging Scheduler", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "Roam freely all day on minimal battery. At night on the charger, WorkManager automatically reconstructs every new or revisited Micro-Zone at 0.35m super-resolution.",
                fontSize = 12.sp,
                color = TextMuted
            )
            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Auto-Compute Discovered Zones on Charger", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text("Solves all queued roaming zones automatically when plugged in", fontSize = 11.sp, color = TextMuted)
                }
                Switch(
                    checked = autoIdleEnabled,
                    onCheckedChange = { onToggleIdleConfig(it, strictDozeRequired) }
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Require Strict Android Device-Idle (Doze)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text("Wait until screen is untouched overnight (turn OFF to start as soon as plugged in)", fontSize = 11.sp, color = TextMuted)
                }
                Switch(
                    checked = strictDozeRequired,
                    enabled = autoIdleEnabled,
                    onCheckedChange = { onToggleIdleConfig(autoIdleEnabled, it) }
                )
            }
        }

        InstrumentCard {
            Text("Single-Zone Multi-Core Benchmark", style = MaterialTheme.typography.titleMedium)
            Text(
                "Selected Zone: ${selectedBundle?.session?.title ?: "None"}",
                fontSize = 11.sp,
                color = CyanAccent,
                fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.height(8.dp))

            if (progress.isRunning) {
                Text(progress.stageName, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = EmeraldAccent)
                Text(
                    "Active Workers: ${progress.activeThreads} threads  •  ${progress.throughputLabel}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextMuted
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { progress.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = EmeraldAccent
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onRunStandardSolve,
                        enabled = selectedBundle != null,
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = Color.Black),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Standard (380 iters)", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                    Button(
                        onClick = onRunDeepOvernightSolve,
                        enabled = selectedBundle != null,
                        colors = ButtonDefaults.buttonColors(containerColor = VioletAccent, contentColor = Color.Black),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Deep Stress (1100)", fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    }
                }
            }

            if (progress.logLines.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF050910))
                        .border(1.dp, Color(0xFF17263B), RoundedCornerShape(8.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    for (line in progress.logLines) {
                        Text(
                            text = "> $line",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TextPrimary
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// TAB 4: DUAL-SPECTRUM ANALYZER, MULTIPATH INTERFEROMETRY & DATA EXPORT
// =============================================================================
@Composable
fun SpectrumAndExportTab(
    rfSnapshot: LiveRfSnapshot,
    selectedBundle: LoadedSessionBundle?,
    onExportJson: () -> Unit,
    onExportCsv: () -> Unit
) {
    val latestStationary = rfSnapshot.stationaryHistory.lastOrNull()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        InstrumentCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Stationary Multipath Interferometry", style = MaterialTheme.typography.titleMedium)
                    Text("Place S25 still on any desk/table to sense ambient Fresnel perturbations", fontSize = 11.sp, color = TextMuted)
                }
                StatusPill(
                    text = "Stillness ${"%.0f".format((latestStationary?.imuStillnessScore ?: 1.0) * 100)}%",
                    color = if ((latestStationary?.imuStillnessScore ?: 1.0) > 0.85) EmeraldAccent else AmberAccent
                )
            }
            Spacer(Modifier.height(8.dp))
            MultipathOscilloscopeCanvas(
                samples = rfSnapshot.stationaryHistory,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(145.dp)
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "4Hz Link: ${rfSnapshot.connectedRssiDbm?.let { "$it dBm" } ?: "N/A"}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = CyanAccent
                )
                Text(
                    "Allan σ_y(τ): ${"%.2f".format(latestStationary?.allanDeviationDb ?: 0.0)} dB",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = TextPrimary
                )
                Text(
                    "Perturb: ${"%.2f".format(latestStationary?.perturbationIndex ?: 0.0)}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = AmberAccent
                )
            }
        }

        InstrumentCard(borderColor = VioletAccent) {
            Text("Open Science Dataset Export", style = MaterialTheme.typography.titleMedium)
            Text(
                "Selected Zone: ${selectedBundle?.session?.title ?: "None"} (${selectedBundle?.observations?.size ?: 0} packets + World Trail)",
                fontSize = 11.sp,
                color = TextMuted
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onExportCsv,
                    enabled = selectedBundle != null,
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent, contentColor = Color.Black),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export CSV", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                Button(
                    onClick = onExportJson,
                    enabled = selectedBundle != null,
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent, contentColor = Color.Black),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export Full JSON", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        InstrumentCard {
            Text(
                "Live Ambient Spectrum (6G: ${rfSnapshot.wifi6Count} • 5G: ${rfSnapshot.wifi5Count} • 2.4G: ${rfSnapshot.wifi24Count} • BLE: ${rfSnapshot.bleCount})",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(6.dp))
            if (rfSnapshot.latestEmitters.isEmpty()) {
                Text(
                    "Grant Location + Bluetooth permissions & enable Wi-Fi/BLE to stream live ambient transmitters.",
                    fontSize = 12.sp,
                    color = TextMuted
                )
            } else {
                for (obs in rfSnapshot.latestEmitters.take(30)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color(0xFF09101C))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(colorForProtocol(obs.protocol))
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = obs.label,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "${obs.protocol.shortLabel} • ${obs.frequencyMhz} MHz (${obs.channelWidthMhz}MHz) • ${obs.standardLabel}" +
                                    (obs.rttDistanceMeters?.let { " • RTT ${"%.2f".format(it)}m" } ?: ""),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = TextMuted
                            )
                        }
                        Text(
                            text = "${obs.rssiDbm} dBm",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colorForProtocol(obs.protocol)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun InstrumentCard(
    borderColor: Color = CardBorder,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CardSurface)
            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
            .padding(12.dp)
    ) {
        content()
    }
}

@Composable
fun StatusPill(text: String, color: Color) {
    Text(
        text = text,
        color = color,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
fun CapabilityBadge(label: String, supported: Boolean) {
    val c = if (supported) CyanAccent else TextMuted
    Text(
        text = (if (supported) "● " else "○ ") + label,
        color = c,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF0A1220))
            .border(1.dp, c.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp)
    )
}

@Composable
fun MetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = 11.sp, color = TextMuted)
        Text(value, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = TextPrimary)
    }
}
