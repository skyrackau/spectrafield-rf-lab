package io.spectrafield.research.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.model.WallSegment
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.PairSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

data class LoadedSessionBundle(
    val session: ResearchSession,
    val poses: List<TrajectoryPose>,
    val observations: List<RfObservation>,
    val syntheticWalls: List<WallSegment>,
    val groundTruthEmitters: Map<String, Pair<Double, Double>>,
    val tomographyResult: TomographyResult?
)

/**
 * High-throughput WAL-mode SQLite scientific telemetry database.
 * Uses explicit transactions for zero-overhead batch ingestion of thousands
 * of Wi-Fi, RTT, BLE 5.4, and IMU trajectory packets.
 */
class ResearchDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "spectrafield_research.db", null, 1) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sessions (
                session_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                is_synthetic INTEGER NOT NULL,
                notes TEXT NOT NULL,
                is_solved INTEGER NOT NULL DEFAULT 0,
                walls_json TEXT,
                gt_emitters_json TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE poses (
                session_id TEXT NOT NULL,
                pose_id INTEGER NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                raw_x REAL NOT NULL,
                raw_y REAL NOT NULL,
                raw_z REAL NOT NULL,
                slam_x REAL NOT NULL,
                slam_y REAL NOT NULL,
                heading_rad REAL NOT NULL,
                step_count INTEGER NOT NULL,
                pressure_hpa REAL,
                is_anchor INTEGER NOT NULL DEFAULT 0,
                anchor_label TEXT,
                PRIMARY KEY (session_id, pose_id)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE rf_observations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                pose_id INTEGER NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                emitter_id TEXT NOT NULL,
                label TEXT NOT NULL,
                protocol TEXT NOT NULL,
                freq_mhz INTEGER NOT NULL,
                width_mhz INTEGER NOT NULL,
                std_label TEXT NOT NULL,
                rssi_dbm INTEGER NOT NULL,
                tx_power_dbm INTEGER,
                rtt_dist_m REAL,
                rtt_std_m REAL,
                is_connected INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_obs_session ON rf_observations(session_id)")
        db.execSQL(
            """
            CREATE TABLE tomography_results (
                session_id TEXT PRIMARY KEY,
                computed_at INTEGER NOT NULL,
                result_json TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun createOrReplaceSession(
        session: ResearchSession,
        syntheticWalls: List<WallSegment> = emptyList(),
        groundTruthEmitters: Map<String, Pair<Double, Double>> = emptyMap()
    ) {
        val db = writableDatabase
        val wallsStr = if (syntheticWalls.isNotEmpty()) {
            json.encodeToString(ListSerializer(WallSegment.serializer()), syntheticWalls)
        } else null
        val gtStr = if (groundTruthEmitters.isNotEmpty()) {
            json.encodeToString(
                MapSerializer(String.serializer(), PairSerializer(Double.serializer(), Double.serializer())),
                groundTruthEmitters
            )
        } else null

        val cv = ContentValues().apply {
            put("session_id", session.sessionId)
            put("title", session.title)
            put("created_at", session.createdAtMs)
            put("is_synthetic", if (session.isSyntheticBenchmark) 1 else 0)
            put("notes", session.notes)
            put("is_solved", if (session.isSolved) 1 else 0)
            put("walls_json", wallsStr)
            put("gt_emitters_json", gtStr)
        }
        db.insertWithOnConflict("sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun insertFullDataset(
        session: ResearchSession,
        poses: List<TrajectoryPose>,
        observations: List<RfObservation>,
        syntheticWalls: List<WallSegment> = emptyList(),
        groundTruthEmitters: Map<String, Pair<Double, Double>> = emptyMap()
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            createOrReplaceSession(session, syntheticWalls, groundTruthEmitters)
            for (p in poses) {
                db.insertWithOnConflict("poses", null, poseToCv(p), SQLiteDatabase.CONFLICT_REPLACE)
            }
            for (o in observations) {
                db.insert("rf_observations", null, obsToCv(o))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun insertPose(pose: TrajectoryPose) {
        writableDatabase.insertWithOnConflict("poses", null, poseToCv(pose), SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun insertObservationsBatch(observations: List<RfObservation>) {
        if (observations.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (o in observations) {
                db.insert("rf_observations", null, obsToCv(o))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun saveSolvedReconstruction(
        sessionId: String,
        correctedPoses: List<TrajectoryPose>,
        result: TomographyResult
    ) {
        val db = writableDatabase
        val resultStr = json.encodeToString(TomographyResult.serializer(), result)
        db.beginTransaction()
        try {
            for (p in correctedPoses) {
                db.insertWithOnConflict("poses", null, poseToCv(p), SQLiteDatabase.CONFLICT_REPLACE)
            }
            val rCv = ContentValues().apply {
                put("session_id", sessionId)
                put("computed_at", result.computedAtMs)
                put("result_json", resultStr)
            }
            db.insertWithOnConflict("tomography_results", null, rCv, SQLiteDatabase.CONFLICT_REPLACE)

            val sCv = ContentValues().apply { put("is_solved", 1) }
            db.update("sessions", sCv, "session_id = ?", arrayOf(sessionId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listSessions(): List<ResearchSession> {
        val db = readableDatabase
        val out = ArrayList<ResearchSession>()
        db.rawQuery(
            """
            SELECT s.session_id, s.title, s.created_at, s.is_synthetic, s.notes, s.is_solved,
                   (SELECT COUNT(*) FROM poses p WHERE p.session_id = s.session_id) AS pose_cnt,
                   (SELECT COUNT(*) FROM rf_observations o WHERE o.session_id = s.session_id) AS obs_cnt,
                   (SELECT COUNT(DISTINCT o2.emitter_id) FROM rf_observations o2 WHERE o2.session_id = s.session_id) AS em_cnt
            FROM sessions s
            ORDER BY s.created_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ResearchSession(
                        sessionId = c.getString(0),
                        title = c.getString(1),
                        createdAtMs = c.getLong(2),
                        isSyntheticBenchmark = c.getInt(3) != 0,
                        notes = c.getString(4),
                        isSolved = c.getInt(5) != 0,
                        poseCount = c.getInt(6),
                        rfSampleCount = c.getInt(7),
                        uniqueEmitterCount = c.getInt(8)
                    )
                )
            }
        }
        return out
    }

    fun getUnsolvedSessionIds(): List<String> {
        val db = readableDatabase
        val ids = ArrayList<String>()
        db.rawQuery(
            "SELECT session_id FROM sessions WHERE is_solved = 0 ORDER BY created_at ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                ids.add(c.getString(0))
            }
        }
        return ids
    }

    fun loadSessionBundle(sessionId: String): LoadedSessionBundle? {
        val db = readableDatabase
        var session: ResearchSession? = null
        var walls: List<WallSegment> = emptyList()
        var gtMap: Map<String, Pair<Double, Double>> = emptyMap()

        db.rawQuery(
            "SELECT session_id, title, created_at, is_synthetic, notes, is_solved, walls_json, gt_emitters_json FROM sessions WHERE session_id = ?",
            arrayOf(sessionId)
        ).use { c ->
            if (c.moveToFirst()) {
                val wallsJson = if (!c.isNull(6)) c.getString(6) else null
                val gtJson = if (!c.isNull(7)) c.getString(7) else null
                if (!wallsJson.isNullOrBlank()) {
                    walls = runCatching {
                        json.decodeFromString(ListSerializer(WallSegment.serializer()), wallsJson)
                    }.getOrDefault(emptyList())
                }
                if (!gtJson.isNullOrBlank()) {
                    gtMap = runCatching {
                        json.decodeFromString(
                            MapSerializer(String.serializer(), PairSerializer(Double.serializer(), Double.serializer())),
                            gtJson
                        )
                    }.getOrDefault(emptyMap())
                }
                session = ResearchSession(
                    sessionId = c.getString(0),
                    title = c.getString(1),
                    createdAtMs = c.getLong(2),
                    isSyntheticBenchmark = c.getInt(3) != 0,
                    notes = c.getString(4),
                    isSolved = c.getInt(5) != 0
                )
            }
        }
        val baseSession = session ?: return null

        val poses = ArrayList<TrajectoryPose>()
        db.rawQuery(
            "SELECT pose_id, timestamp_ms, raw_x, raw_y, raw_z, slam_x, slam_y, heading_rad, step_count, pressure_hpa, is_anchor, anchor_label FROM poses WHERE session_id = ? ORDER BY pose_id ASC",
            arrayOf(sessionId)
        ).use { c ->
            while (c.moveToNext()) {
                poses.add(
                    TrajectoryPose(
                        poseId = c.getInt(0),
                        sessionId = sessionId,
                        timestampMs = c.getLong(1),
                        rawX = c.getDouble(2),
                        rawY = c.getDouble(3),
                        rawZ = c.getDouble(4),
                        slamX = c.getDouble(5),
                        slamY = c.getDouble(6),
                        headingRad = c.getDouble(7),
                        stepCount = c.getInt(8),
                        pressureHpa = if (c.isNull(9)) null else c.getDouble(9),
                        isGroundTruthAnchor = c.getInt(10) != 0,
                        anchorLabel = if (c.isNull(11)) null else c.getString(11)
                    )
                )
            }
        }

        val observations = ArrayList<RfObservation>()
        db.rawQuery(
            "SELECT id, pose_id, timestamp_ms, emitter_id, label, protocol, freq_mhz, width_mhz, std_label, rssi_dbm, tx_power_dbm, rtt_dist_m, rtt_std_m, is_connected FROM rf_observations WHERE session_id = ? ORDER BY id ASC",
            arrayOf(sessionId)
        ).use { c ->
            while (c.moveToNext()) {
                val proto = runCatching { RadioProtocol.valueOf(c.getString(5)) }.getOrDefault(RadioProtocol.WIFI_5)
                observations.add(
                    RfObservation(
                        id = c.getLong(0),
                        sessionId = sessionId,
                        poseId = c.getInt(1),
                        timestampMs = c.getLong(2),
                        emitterId = c.getString(3),
                        label = c.getString(4),
                        protocol = proto,
                        frequencyMhz = c.getInt(6),
                        channelWidthMhz = c.getInt(7),
                        standardLabel = c.getString(8),
                        rssiDbm = c.getInt(9),
                        advertisedTxPowerDbm = if (c.isNull(10)) null else c.getInt(10),
                        rttDistanceMeters = if (c.isNull(11)) null else c.getDouble(11),
                        rttStdDevMeters = if (c.isNull(12)) null else c.getDouble(12),
                        isConnectedLink = c.getInt(13) != 0
                    )
                )
            }
        }

        var tomo: TomographyResult? = null
        db.rawQuery(
            "SELECT result_json FROM tomography_results WHERE session_id = ?",
            arrayOf(sessionId)
        ).use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                tomo = runCatching {
                    json.decodeFromString(TomographyResult.serializer(), raw)
                }.getOrNull()
            }
        }

        val uniqueEmitters = observations.map { it.emitterId }.toSet().size
        return LoadedSessionBundle(
            session = baseSession.copy(
                poseCount = poses.size,
                rfSampleCount = observations.size,
                uniqueEmitterCount = uniqueEmitters,
                isSolved = tomo != null
            ),
            poses = poses,
            observations = observations,
            syntheticWalls = walls,
            groundTruthEmitters = gtMap,
            tomographyResult = tomo
        )
    }

    @Synchronized
    fun deleteSession(sessionId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("tomography_results", "session_id = ?", arrayOf(sessionId))
            db.delete("rf_observations", "session_id = ?", arrayOf(sessionId))
            db.delete("poses", "session_id = ?", arrayOf(sessionId))
            db.delete("sessions", "session_id = ?", arrayOf(sessionId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun poseToCv(p: TrajectoryPose) = ContentValues().apply {
        put("session_id", p.sessionId)
        put("pose_id", p.poseId)
        put("timestamp_ms", p.timestampMs)
        put("raw_x", p.rawX)
        put("raw_y", p.rawY)
        put("raw_z", p.rawZ)
        put("slam_x", p.slamX)
        put("slam_y", p.slamY)
        put("heading_rad", p.headingRad)
        put("step_count", p.stepCount)
        if (p.pressureHpa != null) put("pressure_hpa", p.pressureHpa) else putNull("pressure_hpa")
        put("is_anchor", if (p.isGroundTruthAnchor) 1 else 0)
        if (p.anchorLabel != null) put("anchor_label", p.anchorLabel) else putNull("anchor_label")
    }

    private fun obsToCv(o: RfObservation) = ContentValues().apply {
        put("session_id", o.sessionId)
        put("pose_id", o.poseId)
        put("timestamp_ms", o.timestampMs)
        put("emitter_id", o.emitterId)
        put("label", o.label)
        put("protocol", o.protocol.name)
        put("freq_mhz", o.frequencyMhz)
        put("width_mhz", o.channelWidthMhz)
        put("std_label", o.standardLabel)
        put("rssi_dbm", o.rssiDbm)
        if (o.advertisedTxPowerDbm != null) put("tx_power_dbm", o.advertisedTxPowerDbm) else putNull("tx_power_dbm")
        if (o.rttDistanceMeters != null) put("rtt_dist_m", o.rttDistanceMeters) else putNull("rtt_dist_m")
        if (o.rttStdDevMeters != null) put("rtt_std_m", o.rttStdDevMeters) else putNull("rtt_std_m")
        put("is_connected", if (o.isConnectedLink) 1 else 0)
    }
}
