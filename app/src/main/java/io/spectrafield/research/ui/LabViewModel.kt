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
import io.spectrafield.research.model.TrajectoryPose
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

    private val _isRecordingSurvey = MutableStateFlow(false)
    val isRecordingSurvey: StateFlow<Boolean> = _isRecordingSurvey.asStateFlow()

    private val _activeSurveyPoses = MutableStateFlow<List<TrajectoryPose>>(emptyList())
    val activeSurveyPoses: StateFlow<List<TrajectoryPose>> = _activeSurveyPoses.asStateFlow()

    private val _activeSurveyObsCount = MutableStateFlow(0)
    val activeSurveyObsCount: StateFlow<Int> = _activeSurveyObsCount.asStateFlow()

    private var activeSurveySessionId: String? = null
    private var nextPoseId: Int = 0
    private var autoTimedSampleJob: Job? = null

    init {
        rf.stillnessScoreProvider = { pdr.state.value.stillnessScore }
        rf.currentPoseIdProvider = { (nextPoseId - 1).coerceAtLeast(0) }

        refreshSessionsAndSelectInitial()

        // Periodic 1.5s hardware & thermal telemetry refresh
        viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                val snap = rf.snapshot.value
                _hardware.value = hwProbe.snapshot(
                    measuredScanIntervalSec = snap.measuredScanIntervalSec,
                    blePacketsPerSec = snap.blePacketsPerSec
                )
                delay(1500L)
            }
        }
    }

    fun startPassiveLiveTelemetry() {
        pdr.start(resetOrigin = false)
        rf.start(activeSurveySessionId ?: "ambient_monitor")
    }

    private fun refreshSessionsAndSelectInitial() {
        viewModelScope.launch(Dispatchers.IO) {
            val all = db.listSessions()
            _sessions.value = all
            val currentId = _selectedBundle.value?.session?.sessionId
            val targetId = if (currentId != null && all.any { it.sessionId == currentId }) {
                currentId
            } else {
                all.firstOrNull()?.sessionId
            }
            if (targetId != null) {
                _selectedBundle.value = db.loadSessionBundle(targetId)
            } else {
                _selectedBundle.value = null
            }
        }
    }

    fun selectSession(sessionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _selectedBundle.value = db.loadSessionBundle(sessionId)
        }
    }

    fun generateNewDigitalTwinBenchmark() {
        viewModelScope.launch(Dispatchers.IO) {
            val ts = System.currentTimeMillis()
            val seed = ts xor 0x525FL
            val synth = SyntheticFloorplanBenchmark.generate(
                sessionId = "digital_twin_$ts",
                seed = seed
            )
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ts))
            val titled = synth.session.copy(title = "Digital Twin Benchmark ($fmt)")
            db.insertFullDataset(
                session = titled,
                poses = synth.poses,
                observations = synth.observations,
                syntheticWalls = synth.groundTruthWalls,
                groundTruthEmitters = synth.groundTruthEmitters
            )
            val all = db.listSessions()
            _sessions.value = all
            _selectedBundle.value = db.loadSessionBundle(titled.sessionId)
        }
    }

    fun startFieldSurvey(customTitle: String? = null) {
        if (_isRecordingSurvey.value) return
        val now = System.currentTimeMillis()
        val sid = "survey_$now"
        val fmt = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date(now))
        val title = customTitle?.takeIf { it.isNotBlank() } ?: "S25 Field Survey ($fmt)"

        val newSession = ResearchSession(
            sessionId = sid,
            title = title,
            createdAtMs = now,
            isSyntheticBenchmark = false,
            notes = "Live dual-spectrum Wi-Fi (2.4/5/6 GHz + RTT) + BLE 5.4 + 6-DOF IMU field walk."
        )

        activeSurveySessionId = sid
        nextPoseId = 0
        _activeSurveyPoses.value = emptyList()
        _activeSurveyObsCount.value = 0
        _isRecordingSurvey.value = true

        pdr.reset()
        pdr.start(resetOrigin = true)
        rf.start(sid)
        FieldCaptureService.start(app, title)

        viewModelScope.launch(Dispatchers.IO) {
            db.createOrReplaceSession(newSession)
            recordSurveyWaypointInternal(isAnchor = true, anchorLabel = "Start Origin")
            _sessions.value = db.listSessions()
            _selectedBundle.value = db.loadSessionBundle(sid)
        }

        // Capture a synchronized pose + RF fingerprint on every physical step
        pdr.onStepDetected = {
            if (_isRecordingSurvey.value) {
                viewModelScope.launch(Dispatchers.IO) {
                    recordSurveyWaypointInternal(isAnchor = false, anchorLabel = null)
                }
            }
        }

        // Also capture periodic stationary/slow-walk RF bursts every 3.5s so standing measurements accumulate
        autoTimedSampleJob?.cancel()
        autoTimedSampleJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive && _isRecordingSurvey.value) {
                delay(3500L)
                if (_isRecordingSurvey.value) {
                    recordSurveyWaypointInternal(isAnchor = false, anchorLabel = null)
                }
            }
        }
    }

    fun stopFieldSurvey() {
        if (!_isRecordingSurvey.value) return
        _isRecordingSurvey.value = false
        pdr.onStepDetected = null
        autoTimedSampleJob?.cancel()
        autoTimedSampleJob = null
        FieldCaptureService.stop(app)

        val finishedId = activeSurveySessionId
        activeSurveySessionId = null

        viewModelScope.launch(Dispatchers.IO) {
            _sessions.value = db.listSessions()
            if (finishedId != null) {
                _selectedBundle.value = db.loadSessionBundle(finishedId)
            }
            // Queue overnight idle WorkManager reconstruction automatically
            coordinator.enqueueOneTimeIdleRun()
        }
    }

    fun manualStepAndSample() {
        pdr.manualStep(0.75)
        if (!_isRecordingSurvey.value) return
        // If pdr.onStepDetected already recorded it, great; no duplicate needed
    }

    fun pinGroundTruthAnchor(xMeters: Double, yMeters: Double, label: String = "Pinned Anchor") {
        pdr.anchorPosition(xMeters, yMeters)
        if (_isRecordingSurvey.value) {
            viewModelScope.launch(Dispatchers.IO) {
                recordSurveyWaypointInternal(isAnchor = true, anchorLabel = label)
            }
        }
    }

    private fun recordSurveyWaypointInternal(isAnchor: Boolean, anchorLabel: String?) {
        val sid = activeSurveySessionId ?: return
        val imu = pdr.state.value
        val pid = nextPoseId++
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
            anchorLabel = anchorLabel
        )
        db.insertPose(pose)
        val batch = rf.capturePoseFingerprint(pid)
        db.insertObservationsBatch(batch)

        _activeSurveyPoses.value = _activeSurveyPoses.value + pose
        _activeSurveyObsCount.value = _activeSurveyObsCount.value + batch.size
    }

    fun runSolveNow(deepOvernightMode: Boolean) {
        val sid = _selectedBundle.value?.session?.sessionId ?: return
        if (computeProgress.value.isRunning) return
        viewModelScope.launch {
            val res = coordinator.solveSession(sid, deepOvernightMode = deepOvernightMode)
            if (res != null) {
                withContext(Dispatchers.IO) {
                    _sessions.value = db.listSessions()
                    _selectedBundle.value = db.loadSessionBundle(sid)
                }
            }
        }
    }

    fun deleteSelectedSession() {
        val sid = _selectedBundle.value?.session?.sessionId ?: return
        if (_isRecordingSurvey.value && sid == activeSurveySessionId) return
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteSession(sid)
            val all = db.listSessions()
            _sessions.value = all
            _selectedBundle.value = all.firstOrNull()?.let { db.loadSessionBundle(it.sessionId) }
        }
    }

    fun updateIdleSchedule(enabled: Boolean, strictDoze: Boolean) {
        coordinator.configureIdleSchedule(enabled, strictDoze)
    }

    fun exportSelectedJson(context: Context) {
        val bundle = _selectedBundle.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                ResearchDataExporter.exportAndShareJson(context, bundle, _hardware.value)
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
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            runCatching {
                val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(fallback)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        if (!_isRecordingSurvey.value) {
            pdr.stop()
            rf.stop()
        }
    }
}
