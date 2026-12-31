package io.spectrafield.research

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import io.spectrafield.research.ui.CardBorder
import io.spectrafield.research.ui.CardSurface
import io.spectrafield.research.ui.CyanAccent
import io.spectrafield.research.ui.EmeraldAccent
import io.spectrafield.research.ui.FieldSurveyTab
import io.spectrafield.research.ui.IdleComputeLabTab
import io.spectrafield.research.ui.LabViewModel
import io.spectrafield.research.ui.SpectraFieldTheme
import io.spectrafield.research.ui.SpectrumAndExportTab
import io.spectrafield.research.ui.StatusPill
import io.spectrafield.research.ui.TextMuted
import io.spectrafield.research.ui.TomographyMapTab
import io.spectrafield.research.ui.VoidBg

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color(0xFF070C14).toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color(0xFF0F1826).toArgb())
        )
        super.onCreate(savedInstanceState)

        setContent {
            SpectraFieldTheme {
                SpectraFieldWorkstation()
            }
        }
    }
}

@Composable
private fun SpectraFieldWorkstation(vm: LabViewModel = viewModel()) {
    val context = LocalContext.current
    var currentTab by remember { mutableIntStateOf(0) }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        }
    }

    fun checkCorePermissionsGranted(): Boolean {
        val locOk = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val bleOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else true
        return locOk && bleOk
    }

    var hasPermissions by remember { mutableStateOf(checkCorePermissionsGranted()) }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasPermissions = checkCorePermissionsGranted()
        if (hasPermissions) {
            vm.startPassiveLiveTelemetry()
        }
    }

    LaunchedEffect(hasPermissions) {
        if (hasPermissions) {
            vm.startPassiveLiveTelemetry()
        }
    }

    val hardware by vm.hardware.collectAsState()
    val rfSnap by vm.rfSnapshot.collectAsState()
    val inertial by vm.inertialState.collectAsState()
    val computeProgress by vm.computeProgress.collectAsState()
    val autoIdle by vm.idleAutoEnabled.collectAsState()
    val strictDoze by vm.strictDozeRequired.collectAsState()
    val sessions by vm.sessions.collectAsState()
    val selectedBundle by vm.selectedBundle.collectAsState()
    val isRoaming by vm.isEverywhereRoaming.collectAsState()
    val roamingStatus by vm.roamingStatus.collectAsState()
    val roamingTrail by vm.roamingTrail.collectAsState()
    val isRecordingManual by vm.isRecordingManualSurvey.collectAsState()
    val activePoses by vm.activeSurveyPoses.collectAsState()
    val activeObsCount by vm.activeSurveyObsCount.collectAsState()

    Scaffold(
        containerColor = VoidBg,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardSurface)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("SpectraField RF Atlas", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "Everywhere Roaming GNSS+RF Clustering & Idle Tomography",
                            fontSize = 11.sp,
                            color = TextMuted
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    StatusPill(
                        text = when {
                            isRoaming -> "ROAMING"
                            isRecordingManual -> "REC WALK"
                            computeProgress.isRunning -> "SOLVING (${computeProgress.activeThreads}T)"
                            else -> "v1.1 READY"
                        },
                        color = if (isRoaming || isRecordingManual || computeProgress.isRunning) EmeraldAccent else CyanAccent
                    )
                }
                HorizontalDivider(color = CardBorder, thickness = 1.dp)
            }
        },
        bottomBar = {
            NavigationBar(
                containerColor = CardSurface,
                tonalElevation = 0.dp
            ) {
                val navColors = NavigationBarItemDefaults.colors(
                    selectedIconColor = CyanAccent,
                    selectedTextColor = CyanAccent,
                    indicatorColor = CyanAccent.copy(alpha = 0.14f),
                    unselectedIconColor = TextMuted,
                    unselectedTextColor = TextMuted
                )
                NavigationBarItem(
                    selected = currentTab == 0,
                    onClick = { currentTab = 0 },
                    icon = { Icon(Icons.Default.Public, contentDescription = "Atlas") },
                    label = { Text("Atlas", fontSize = 11.sp) },
                    colors = navColors
                )
                NavigationBarItem(
                    selected = currentTab == 1,
                    onClick = { currentTab = 1 },
                    icon = { Icon(Icons.Default.GridOn, contentDescription = "Tomography") },
                    label = { Text("Zone Map", fontSize = 11.sp) },
                    colors = navColors
                )
                NavigationBarItem(
                    selected = currentTab == 2,
                    onClick = { currentTab = 2 },
                    icon = { Icon(Icons.Default.Memory, contentDescription = "Idle Lab") },
                    label = { Text("Idle Lab", fontSize = 11.sp) },
                    colors = navColors
                )
                NavigationBarItem(
                    selected = currentTab == 3,
                    onClick = { currentTab = 3 },
                    icon = { Icon(Icons.Default.Analytics, contentDescription = "Spectrum") },
                    label = { Text("Spectrum", fontSize = 11.sp) },
                    colors = navColors
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                0 -> FieldSurveyTab(
                    hardware = hardware,
                    rfSnapshot = rfSnap,
                    inertial = inertial,
                    hasPermissions = hasPermissions,
                    isEverywhereRoaming = isRoaming,
                    roamingStatus = roamingStatus,
                    roamingTrail = roamingTrail,
                    isRecordingManual = isRecordingManual,
                    activeSurveyPoses = activePoses,
                    activeObsCount = activeObsCount,
                    sessions = sessions,
                    selectedBundle = selectedBundle,
                    onRequestPermissions = {
                        permLauncher.launch(requiredPermissions.toTypedArray())
                    },
                    onOpenDevOptions = { vm.openDeveloperOptions(context) },
                    onStartEverywhereRoaming = { vm.startEverywhereRoaming() },
                    onStopEverywhereRoaming = { vm.stopEverywhereRoaming() },
                    onSimulateMultiPlaceRoam = { vm.simulateMultiPlaceRoamingDay() },
                    onStartManualSurvey = { vm.startFieldSurvey() },
                    onStopManualSurvey = { vm.stopFieldSurvey() },
                    onManualStep = { vm.manualStepAndSample() },
                    onPinAnchor = { x, y -> vm.pinGroundTruthAnchor(x, y) },
                    onSelectSession = { vm.selectSession(it) },
                    onGenerateBenchmark = { vm.generateNewDigitalTwinBenchmark() },
                    onDeleteSelected = { vm.deleteSelectedSession() },
                    onJumpToTomography = { currentTab = 1 }
                )

                1 -> TomographyMapTab(
                    bundle = selectedBundle,
                    computeProgress = computeProgress,
                    onRunStandardSolve = { vm.runSolveNow(deepOvernightMode = false) },
                    onRunDeepSolve = { vm.runSolveNow(deepOvernightMode = true) }
                )

                2 -> IdleComputeLabTab(
                    hardware = hardware,
                    progress = computeProgress,
                    autoIdleEnabled = autoIdle,
                    strictDozeRequired = strictDoze,
                    sessions = sessions,
                    selectedBundle = selectedBundle,
                    onToggleIdleConfig = { en, doze -> vm.updateIdleSchedule(en, doze) },
                    onRunStandardSolve = { vm.runSolveNow(deepOvernightMode = false) },
                    onRunDeepOvernightSolve = { vm.runSolveNow(deepOvernightMode = true) },
                    onBatchSolveAllUnsolved = { vm.runBatchSolveAllUnsolved(deepOvernightMode = false) }
                )

                3 -> SpectrumAndExportTab(
                    rfSnapshot = rfSnap,
                    selectedBundle = selectedBundle,
                    onExportJson = { vm.exportSelectedJson(context) },
                    onExportCsv = { vm.exportSelectedCsv(context) }
                )
            }
        }
    }
}
