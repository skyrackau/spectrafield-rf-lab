package io.spectrafield.research.worker

import android.content.Context
import android.os.PowerManager
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import io.spectrafield.research.data.ResearchDatabase
import io.spectrafield.research.hardware.HardwareDiagnosticsProbe
import io.spectrafield.research.model.ComputeProgressState
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.science.ComputeGovernor
import io.spectrafield.research.science.RfTomographyEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Coordinates multi-core scientific RF tomography solves under a strict
 * hardware thermal & battery governor, supporting both interactive benchmarks
 * and autonomous overnight charging/idle WorkManager execution.
 */
class ThermalIdleComputeCoordinator(
    private val context: Context,
    private val database: ResearchDatabase,
    private val hardwareProbe: HardwareDiagnosticsProbe
) {

    private val appContext = context.applicationContext
    private val computeMutex = Mutex()

    private val _progress = MutableStateFlow(ComputeProgressState())
    val progress: StateFlow<ComputeProgressState> = _progress.asStateFlow()

    private val _idleAutoScheduleEnabled = MutableStateFlow(true)
    val idleAutoScheduleEnabled: StateFlow<Boolean> = _idleAutoScheduleEnabled.asStateFlow()

    private val _strictDozeIdleRequired = MutableStateFlow(true)
    val strictDozeIdleRequired: StateFlow<Boolean> = _strictDozeIdleRequired.asStateFlow()

    private val prefs = appContext.getSharedPreferences("spectrafield_compute_prefs", Context.MODE_PRIVATE)

    init {
        _idleAutoScheduleEnabled.value = prefs.getBoolean("auto_idle_enabled", true)
        _strictDozeIdleRequired.value = prefs.getBoolean("strict_doze_idle", true)
        if (_idleAutoScheduleEnabled.value) {
            scheduleIdleChargingWork(_strictDozeIdleRequired.value)
        }
    }

    fun configureIdleSchedule(enabled: Boolean, requireDeviceIdleDoze: Boolean) {
        _idleAutoScheduleEnabled.value = enabled
        _strictDozeIdleRequired.value = requireDeviceIdleDoze
        prefs.edit()
            .putBoolean("auto_idle_enabled", enabled)
            .putBoolean("strict_doze_idle", requireDeviceIdleDoze)
            .apply()

        val wm = WorkManager.getInstance(appContext)
        if (enabled) {
            scheduleIdleChargingWork(requireDeviceIdleDoze)
        } else {
            wm.cancelUniqueWork(UNIQUE_PERIODIC_WORK)
            wm.cancelUniqueWork(UNIQUE_ONETIME_IDLE_WORK)
        }
    }

    fun enqueueOneTimeIdleRun() {
        if (!_idleAutoScheduleEnabled.value) return
        val constraints = buildIdleConstraints(_strictDozeIdleRequired.value)
        val req = OneTimeWorkRequestBuilder<IdleTomographyWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_ONETIME_IDLE_WORK,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    private fun scheduleIdleChargingWork(requireDeviceIdleDoze: Boolean) {
        val constraints = buildIdleConstraints(requireDeviceIdleDoze)
        val periodic = PeriodicWorkRequestBuilder<IdleTomographyWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodic
        )
    }

    private fun buildIdleConstraints(requireDeviceIdleDoze: Boolean): Constraints {
        return Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .setRequiresDeviceIdle(requireDeviceIdleDoze)
            .build()
    }

    /**
     * Executes the 4-stage RF-SLAM + MLE + FISTA Tomography + Gaussian Process solver
     * on a target session under real-time Android PowerManager thermal supervision.
     */
    suspend fun solveSession(
        sessionId: String,
        deepOvernightMode: Boolean = false
    ): TomographyResult? = withContext(Dispatchers.Default) {
        computeMutex.withLock {
            val bundle = database.loadSessionBundle(sessionId) ?: return@withLock null
            val fistaIters = if (deepOvernightMode) 1100 else 380
            val deGens = if (deepOvernightMode) 180 else 85

            val recentLogs = ArrayDeque<String>(14)
            fun appendLog(msg: String) {
                if (recentLogs.size >= 12) recentLogs.removeFirst()
                recentLogs.addLast(msg)
            }

            val hwInit = hardwareProbe.snapshot()
            appendLog(
                "Initializing ${if (deepOvernightMode) "Deep Overnight (1100 FISTA iters)" else "Standard Research (380 FISTA iters)"} on ${hwInit.cpuCores}-core ${hwInit.deviceModel}"
            )

            _progress.value = ComputeProgressState(
                isRunning = true,
                sessionId = sessionId,
                stageName = "Preparing telemetry tensors...",
                stageIndex = 1,
                totalStages = 4,
                progressFraction = 0.02f,
                activeThreads = max(2, hwInit.cpuCores - 1),
                thermalStatusLabel = hwInit.thermalStatusLabel,
                batteryTempCelsius = hwInit.batteryTempCelsius,
                logLines = recentLogs.toList()
            )

            val governor = object : ComputeGovernor {
                override suspend fun allowedWorkerThreads(): Int {
                    val hw = hardwareProbe.snapshot()
                    val cores = hw.cpuCores.coerceAtLeast(2)
                    // Thermal safety guard: pause & cool if battery exceeds 40.5°C or OS reports SEVERE+
                    if (hw.thermalStatusCode >= PowerManager.THERMAL_STATUS_SEVERE || hw.batteryTempCelsius >= 40.5) {
                        appendLog("Thermal guard active (${hw.batteryTempCelsius}°C / ${hw.thermalStatusLabel}) — cooling 1.5s...")
                        _progress.value = _progress.value.copy(
                            activeThreads = 1,
                            thermalStatusLabel = hw.thermalStatusLabel,
                            batteryTempCelsius = hw.batteryTempCelsius,
                            logLines = recentLogs.toList()
                        )
                        delay(1500L)
                        return 1
                    }
                    if (hw.thermalStatusCode == PowerManager.THERMAL_STATUS_MODERATE || hw.batteryTempCelsius >= 38.2) {
                        return max(2, cores / 2)
                    }
                    // Nominal / Light: allocate N-1 Oryon cores so UI stays 120Hz smooth
                    return max(2, cores - 1)
                }

                override fun onProgress(
                    stageIndex: Int,
                    stageName: String,
                    iteration: Int,
                    maxIterations: Int,
                    activeThreads: Int,
                    throughputLabel: String,
                    logLine: String?
                ) {
                    if (logLine != null) appendLog(logLine)
                    val stageBase = (stageIndex - 1).coerceIn(0, 3) * 0.25f
                    val stageFrac = (iteration.toFloat() / max(1, maxIterations).toFloat()).coerceIn(0f, 1f) * 0.25f
                    val hw = hardwareProbe.snapshot()
                    _progress.value = ComputeProgressState(
                        isRunning = true,
                        sessionId = sessionId,
                        stageName = stageName,
                        stageIndex = stageIndex,
                        totalStages = 4,
                        iteration = iteration,
                        maxIterations = maxIterations,
                        progressFraction = (stageBase + stageFrac).coerceIn(0f, 1f),
                        activeThreads = activeThreads,
                        thermalStatusLabel = hw.thermalStatusLabel,
                        batteryTempCelsius = hw.batteryTempCelsius,
                        throughputLabel = throughputLabel,
                        logLines = recentLogs.toList()
                    )
                }
            }

            try {
                val solved = RfTomographyEngine.runFullReconstruction(
                    sessionId = sessionId,
                    rawPoses = bundle.poses,
                    observations = bundle.observations,
                    fistaIterations = fistaIters,
                    deGenerations = deGens,
                    syntheticWalls = bundle.syntheticWalls,
                    groundTruthEmitters = bundle.groundTruthEmitters,
                    governor = governor
                )
                database.saveSolvedReconstruction(sessionId, solved.correctedPoses, solved.result)

                _progress.value = _progress.value.copy(
                    isRunning = false,
                    stageName = "Solved (${"%.2f".format(solved.result.computeDurationMs / 1000.0)}s • ${"%.1f".format(solved.result.estimatedMflops)} MFLOPS)",
                    progressFraction = 1f
                )
                solved.result
            } catch (t: Throwable) {
                appendLog("Solver interrupted: ${t.message ?: t::class.simpleName}")
                _progress.value = _progress.value.copy(
                    isRunning = false,
                    stageName = "Paused / Interrupted",
                    logLines = recentLogs.toList()
                )
                null
            }
        }
    }

    companion object {
        const val UNIQUE_PERIODIC_WORK = "spectrafield_overnight_periodic_tomography"
        const val UNIQUE_ONETIME_IDLE_WORK = "spectrafield_onetime_idle_tomography"
    }
}
