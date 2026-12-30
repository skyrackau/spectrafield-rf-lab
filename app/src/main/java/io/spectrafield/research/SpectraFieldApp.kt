package io.spectrafield.research

import android.app.Application
import io.spectrafield.research.data.ResearchDatabase
import io.spectrafield.research.hardware.HardwareDiagnosticsProbe
import io.spectrafield.research.hardware.InertialPdrTracker
import io.spectrafield.research.hardware.RfSpectrumCollector
import io.spectrafield.research.science.SyntheticFloorplanBenchmark
import io.spectrafield.research.worker.ThermalIdleComputeCoordinator

class SpectraFieldApp : Application() {

    lateinit var database: ResearchDatabase
        private set
    lateinit var hardwareProbe: HardwareDiagnosticsProbe
        private set
    lateinit var pdrTracker: InertialPdrTracker
        private set
    lateinit var rfCollector: RfSpectrumCollector
        private set
    lateinit var computeCoordinator: ThermalIdleComputeCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        database = ResearchDatabase(this)
        hardwareProbe = HardwareDiagnosticsProbe(this)
        pdrTracker = InertialPdrTracker(this)
        rfCollector = RfSpectrumCollector(this)
        computeCoordinator = ThermalIdleComputeCoordinator(this, database, hardwareProbe)

        // Seed the physics-grounded Digital Twin Facility benchmark on first launch
        // so researchers can immediately run & validate multi-core tomography on S25
        val prefs = getSharedPreferences("spectrafield_init", MODE_PRIVATE)
        if (!prefs.getBoolean("seeded_digital_twin_v1", false)) {
            val synth = SyntheticFloorplanBenchmark.generate(sessionId = "digital_twin_facility_v1")
            database.insertFullDataset(
                session = synth.session,
                poses = synth.poses,
                observations = synth.observations,
                syntheticWalls = synth.groundTruthWalls,
                groundTruthEmitters = synth.groundTruthEmitters
            )
            prefs.edit().putBoolean("seeded_digital_twin_v1", true).apply()
        }
    }
}
