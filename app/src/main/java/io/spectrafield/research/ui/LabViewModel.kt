package io.spectrafield.research.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.spectrafield.research.SpectraFieldApp
import io.spectrafield.research.data.LoadedSessionBundle
import io.spectrafield.research.data.ResearchDataExporter
import io.spectrafield.research.hardware.LiveInertialState
import io.spectrafield.research.hardware.LiveRfSnapshot
import io.spectrafield.research.model.ComputeProgressState
import io.spectrafield.research.model.HardwareDiagnostics
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RoamingBreadcrumb
import io.spectrafield.research.model.SessionKind
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.science.RoamingStatusSnapshot
import io.spectrafield.research.science.RoamingZoneManager
import io.spectrafield.research.science.SyntheticFloorplanBenchmark
import io.spectrafield.research.service.FieldCaptureService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LabViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as SpectraFieldApp
    private val db = app.database
    private val hwProbe = app.hardwareProbe
    private val pdr = app.pdrTracker
    private val rf = app.rfCollector
    private val coordinator = app.computeCoordinator

    private val roamingManager = RoamingZoneManager(
        database = db,
        onResetLocalZoneFrame = { rx, ry -> pdr.resetLocalZoneFrame(rx, ry) }
    )

    val inertialState: StateFlow<LiveInertialState> = pdr.state
    val rfSnapshot: StateFlow<LiveRfSnapshot> = rf.snapshot
    val computeProgress: StateFlow<ComputeProgressState> = coordinator.progress
    val idleAutoEnabled: StateFlow<Boolean> = coordinator.idleAutoScheduleEnabled
    val strictDozeRequired: StateFlow<Boolean> = coordinator.strictDozeIdleRequired

    private val _hardware = MutableStateFlow(hwProbe.snapshot())
    val hardware: StateFlow<HardwareDiagnostics> = _hardware.asStateFlow()

    private val _sessions = MutableStateFlow<List<ResearchSession>>(emptyList())
    val sessions: StateFlow<List<ResearchSession>> = _sessions.asStateFlow()

    private val _selectedBundle = MutableStateFlow<LoadedSessionBundle?>(null)
    val selectedBundle: StateFlow<LoadedSessionBundle?> = _selectedBundle.asStateFlow()

    private val _roamingTrail = MutableStateFlow<List<RoamingBreadcrumb>>(emptyList())
    val roamingTrail: StateFlow<List<RoamingBreadcrumb>> = _roamingTrail.asStateFlow()

    private val _roamingStatus = MutableStateFlow(RoamingStatusSnapshot())
    val roamingStatus: StateFlow<RoamingStatusSnapshot> = _roamingStatus.asStateFlow()

    private val _isEverywhereRoaming = MutableStateFlow(false)
    val isEverywhereRoaming: StateFlow<Boolean> = _isEverywhereRoaming.asStateFlow()

    private val _isRecordingManualSurvey = MutableStateFlow(false)
    val isRecordingManualSurvey: StateFlow<Boolean> = _isRecordingManualSurvey.asStateFlow()

    private val _activeSurveyPoses = MutableStateFlow<List<TrajectoryPose>>(emptyList())
    val activeSurveyPoses: StateFlow<List<TrajectoryPose>> = _activeSurveyPoses.asStateFlow()

    private val _activeSurveyObsCount = MutableStateFlow(0)
    val activeSurveyObsCount: StateFlow<Int> = _activeSurveyObsCount.asStateFlow()

    private var activeManualSessionId: String? = null
    private var nextManualPoseId: Int = 0
    private var backgroundLoopJob: Job? = null

    init {
        rf.stillnessScoreProvider = { pdr.state.value.stillnessScore }
        rf.currentPoseIdProvider = { (nextManualPoseId - 1).coerceAtLeast(0) }

        refreshSessionsAndTrail()

        viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                val snap = rf.snapshot.value
                val imu = pdr.state.value
                _hardware.value = hwProbe.snapshot(
                    measuredScanIntervalSec = snap.measuredScanIntervalSec,
                    blePacketsPerSec = snap.blePacketsPerSec,
                    gpsFixActive = imu.latitude != null,
                    gpsAccuracyMeters = imu.gpsAccuracyMeters
                )
                delay(1500L)
            }
        }
    }

    fun startPassiveLiveTelemetry() {
        pdr.start(resetOrigin = false)
        rf.start(activeManualSessionId ?: "ambient_monitor")
    }

    private fun refreshSessionsAndTrail(preferSelectId: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val all = db.listSessions()
            _sessions.value = all
            _roamingTrail.value = db.loadRecentRoamingTrail()

            val currentId = preferSelectId ?: _selectedBundle.value?.session?.sessionId
            val targetId = if (currentId != null && all.any { it.sessionId == currentId }) {
                currentId
            } else {
                all.firstOrNull()?.sessionId
            }
            _selectedBundle.value = targetId?.let { db.loadSessionBundle(it) }
        }
    }

    fun selectSession(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _selectedBundle.value = db.loadSessionBundle(sessionId)
        }
    }

    // =========================================================================
    // EVERYWHERE ROAMING MODE (All-Day Auto-Segmenting GNSS + IMU + RF Atlas)
    // =========================================================================
    fun startEverywhereRoaming() {
        if (_isEverywhereRoaming.value) return
        if (_isRecordingManualSurvey.value) stopFieldSurvey()

        roamingManager.resetRuntimeState()
        _isEverywhereRoaming.value = true
        pdr.start(resetOrigin = true)
        rf.start("everywhere_roaming")
        FieldCaptureService.start(app, "Everywhere Roaming: Auto-Zone RF + GNSS Atlas")

        val processTick = {
            if (_isEverywhereRoaming.value) {
                viewModelScope.launch(Dispatchers.IO) {
                    val liveObs = rf.capturePoseFingerprint(0)
                    val status = roamingManager.processRoamingSample(
                        imu = pdr.state.value,
                        liveObservations = liveObs
                    )
                    _roamingStatus.value = status
                    _roamingTrail.value = db.loadRecentRoamingTrail()
                    val all = db.listSessions()
                    _sessions.value = all
                    status.activeZoneId?.let { zid ->
                        _selectedBundle.value = db.loadSessionBundle(zid)
                    }
                }
            }
        }

        pdr.onStepDetected = { processTick() }
        pdr.onGnssDisplacement = { processTick() }

        backgroundLoopJob?.cancel()
        backgroundLoopJob = viewModelScope.launch(Dispatchers.IO) {
            // Immediate initial sample
            delay(600L)
            processTick()
            while (isActive && _isEverywhereRoaming.value) {
                delay(4000L)
                processTick()
            }
        }
    }

    fun stopEverywhereRoaming() {
        if (!_isEverywhereRoaming.value) return
        _isEverywhereRoaming.value = false
        pdr.onStepDetected = null
        pdr.onGnssDisplacement = null
        backgroundLoopJob?.cancel()
        backgroundLoopJob = null
        FieldCaptureService.stop(app)

        _roamingStatus.value = _roamingStatus.value.copy(
            isRoamingActive = false,
            statusDetail = "Roaming paused — discovered zones queued for idle charging compute"
        )

        viewModelScope.launch(Dispatchers.IO) {
            refreshSessionsAndTrail(roamingManager.currentZoneId())
            coordinator.enqueueOneTimeIdleRun()
        }
    }

    fun simulateMultiPlaceRoamingDay() {
        viewModelScope.launch(Dispatchers.IO) {
            val simManager = RoamingZoneManager(
                database = db,
                onResetLocalZoneFrame = { _, _ -> }
            )
            val steps = SyntheticFloorplanBenchmark.generateMultiPlaceRoamingSteps(
                seed = System.currentTimeMillis()
            )
            var lastStat = RoamingStatusSnapshot()
            for (st in steps) {
                lastStat = simManager.processRoamingSample(
                    imu = st.imu,
                    liveObservations = st.observations,
                    nowMs = st.timestampMs
                )
            }
            _roamingStatus.value = lastStat.copy(
                isRoamingActive = false,
                statusDetail = "Simulated 1.3km Roam: 2 Auto-Zones discovered + Home revisit merged!"
            )
            val all = db.listSessions()
            _sessions.value = all
            _roamingTrail.value = db.loadRecentRoamingTrail()
            val newestAuto = all.firstOrNull { it.sessionKind == SessionKind.AUTO_MICRO_ZONE }
            if (newestAuto != null) {
                _selectedBundle.value = db.loadSessionBundle(newestAuto.sessionId)
            }
            coordinator.enqueueOneTimeIdleRun()
        }
    }

    fun clearRoamingTrailHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            db.clearRoamingTrail()
            _roamingTrail.value = emptyList()
        }
    }

    // =========================================================================
    // SINGLE-VENUE MANUAL SURVEY MODE
    // =========================================================================
    fun startFieldSurvey(customTitle: String? = null) {
        if (_isRecordingManualSurvey.value) return
        if (_isEverywhereRoaming.value) stopEverywhereRoaming()

        val now = System.currentTimeMillis()
        val sid = "survey_$now"
        val fmt = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date(now))
        val title = customTitle?.takeIf { it.isNotBlank() } ?: "Single Venue Survey ($fmt)"

        val imuNow = pdr.state.value
        val newSession = ResearchSession(
            sessionId = sid,
            title = title,
            createdAtMs = now,
            isSyntheticBenchmark = false,
            notes = "Focused single-venue dual-spectrum Wi-Fi + BLE 5.4 + 6-DOF IMU survey.",
            sessionKind = SessionKind.MANUAL_SURVEY,
            anchorLatitude = imuNow.latitude,
            anchorLongitude = imuNow.longitude,
            worldEastMeters = imuNow.worldEastMeters,
            worldNorthMeters = imuNow.worldNorthMeters
        )

        activeManualSessionId = sid
        nextManualPoseId = 0
        _activeSurveyPoses.value = emptyList()
        _activeSurveyObsCount.value = 0
        _isRecordingManualSurvey.value = true

        pdr.resetLocalZoneFrame(0.0, 0.0)
        pdr.start(resetOrigin = false)
        rf.start(sid)
        FieldCaptureService.start(app, title)

        viewModelScope.launch(Dispatchers.IO) {
            db.createOrReplaceSession(newSession)
            recordManualSurveyWaypoint(isAnchor = true, anchorLabel = "Start Origin")
            _sessions.value = db.listSessions()
            _selectedBundle.value = db.loadSessionBundle(sid)
        }

        pdr.onStepDetected = {
            if (_isRecordingManualSurvey.value) {
                viewModelScope.launch(Dispatchers.IO) {
                    recordManualSurveyWaypoint(isAnchor = false, anchorLabel = null)
                }
            }
        }

        backgroundLoopJob?.cancel()
        backgroundLoopJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _isRecordingManualSurvey.value) {
                delay(3500L)
                if (_isRecordingManualSurvey.value) {
                    recordManualSurveyWaypoint(isAnchor = false, anchorLabel = null)
                }
            }
        }
    }

    fun stopFieldSurvey() {
        if (!_isRecordingManualSurvey.value) return
        _isRecordingManualSurvey.value = false
        pdr.onStepDetected = null
        backgroundLoopJob?.cancel()
        backgroundLoopJob = null
        FieldCaptureService.stop(app)

        val finishedId = activeManualSessionId
        activeManualSessionId = null

        viewModelScope.launch(Dispatchers.IO) {
            refreshSessionsAndTrail(finishedId)
            coordinator.enqueueOneTimeIdleRun()
        }
    }

    private fun recordManualSurveyWaypoint(isAnchor: Boolean, anchorLabel: String?) {
        val sid = activeManualSessionId ?: return
        val imu = pdr.state.value
        val pid = nextManualPoseId++
        val pose = TrajectoryPose(
            poseId = pid,
            sessionId = sid,
            timestampMs = System.currentTimeMillis(),
            rawX = imu.x,
            rawY = imu.y,
            rawZ = imu.z,
            slamX = imu.x,
            slamY = imu.y,
            headingRad = imu.headingRad,
            stepCount = imu.stepCount,
            pressureHpa = imu.pressureHpa,
            isGroundTruthAnchor = isAnchor,
            anchorLabel = anchorLabel,
            latitude = imu.latitude,
            longitude = imu.longitude,
            gpsAccuracyMeters = imu.gpsAccuracyMeters,
            speedMps = imu.speedMps,
            mobilityState = imu.mobilityState
        )
        db.insertPose(pose)
        val batch = rf.capturePoseFingerprint(pid)
        db.insertObservationsBatch(batch)

        _activeSurveyPoses.value = _activeSurveyPoses.value + pose
        _activeSurveyObsCount.value = _activeSurveyObsCount.value + batch.size
    }

    fun generateNewDigitalTwinBenchmark() {
        viewModelScope.launch(Dispatchers.IO) {
            val ts = System.currentTimeMillis()
            val synth = SyntheticFloorplanBenchmark.generate(
                sessionId = "digital_twin_$ts",
                seed = ts xor 0x525FL
            )
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ts))
            val titled = synth.session.copy(title = "Digital Twin Facility ($fmt)")
            db.insertFullDataset(
                session = titled,
                poses = synth.poses,
                observations = synth.observations,
                syntheticWalls = synth.groundTruthWalls,
                groundTruthEmitters = synth.groundTruthEmitters
            )
            refreshSessionsAndTrail(titled.sessionId)
        }
    }

    fun manualStepAndSample() {
        pdr.manualStep(0.75)
    }

    fun pinGroundTruthAnchor(xMeters: Double, yMeters: Double, label: String = "Pinned Anchor") {
        pdr.anchorPosition(xMeters, yMeters)
        if (_isRecordingManualSurvey.value) {
            viewModelScope.launch(Dispatchers.IO) {
                recordManualSurveyWaypoint(isAnchor = true, anchorLabel = label)
            }
        }
    }

    fun runSolveNow(deepOvernightMode: Boolean) {
        val sid = _selectedBundle.value?.session?.sessionId ?: return
        if (computeProgress.value.isRunning) return
        viewModelScope.launch {
            val res = coordinator.solveSession(sid, deepOvernightMode = deepOvernightMode)
            if (res != null) {
                refreshSessionsAndTrail(sid)
            }
        }
    }

    fun runBatchSolveAllUnsolved(deepOvernightMode: Boolean = false) {
        if (computeProgress.value.isRunning) return
        viewModelScope.launch {
            val unsolved = withContext(Dispatchers.IO) { db.getUnsolvedSessionIds() }
            var lastSolvedId: String? = null
            for (sid in unsolved) {
                val res = coordinator.solveSession(sid, deepOvernightMode = deepOvernightMode)
                if (res != null) lastSolvedId = sid
            }
            refreshSessionsAndTrail(lastSolvedId)
        }
    }

    fun deleteSelectedSession() {
        val sid = _selectedBundle.value?.session?.sessionId ?: return
        if (_isRecordingManualSurvey.value && sid == activeManualSessionId) return
        if (_isEverywhereRoaming.value && sid == roamingManager.currentZoneId()) return
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteSession(sid)
            refreshSessionsAndTrail()
        }
    }

    fun updateIdleSchedule(enabled: Boolean, strictDoze: Boolean) {
        coordinator.configureIdleSchedule(enabled, strictDoze)
    }

    fun exportSelectedJson(context: Context) {
        val bundle = _selectedBundle.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                ResearchDataExporter.exportAndShareJson(
                    context = context,
                    bundle = bundle,
                    hardware = _hardware.value,
                    roamingTrail = _roamingTrail.value
                )
            }
        }
    }

    fun exportSelectedCsv(context: Context) {
        val bundle = _selectedBundle.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                ResearchDataExporter.exportAndShareCsv(context, bundle)
            }
        }
    }

    fun openDeveloperOptions(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (!_isRecordingManualSurvey.value && !_isEverywhereRoaming.value) {
            pdr.stop()
            rf.stop()
        }
    }
}
