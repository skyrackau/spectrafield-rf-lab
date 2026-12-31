package io.spectrafield.research.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.spectrafield.research.model.MobilityState
import io.spectrafield.research.model.RadioProtocol
import io.spectrafield.research.model.ResearchSession
import io.spectrafield.research.model.RfObservation
import io.spectrafield.research.model.RoamingBreadcrumb
import io.spectrafield.research.model.SessionKind
import io.spectrafield.research.model.TomographyResult
import io.spectrafield.research.model.TrajectoryPose
import io.spectrafield.research.model.WallSegment
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.PairSerializer
import kotlinx.serialization.builtins.SetSerializer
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
 * High-throughput WAL-mode SQLite scientific telemetry database (Schema v2).
 * Supports seamless in-place upgrade from v1.0.0 alongside multi-kilometer
 * Roaming World Trails and auto-clustered indoor RF Micro-Zones.
 */
class ResearchDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "spectrafield_research.db", null, 2) {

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
                gt_emitters_json TEXT,
                session_kind TEXT NOT NULL DEFAULT 'MANUAL_SURVEY',
                anchor_lat REAL,
                anchor_lon REAL,
                world_east_m REAL,
                world_north_m REAL,
                visit_count INTEGER NOT NULL DEFAULT 1,
                signature_json TEXT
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
                lat REAL,
                lon REAL,
                gps_acc_m REAL,
                speed_mps REAL,
                mobility_state TEXT NOT NULL DEFAULT 'INDOOR_WALK',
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
        createRoamingTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Non-destructive migration from v1.0.0 -> v1.1.0
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN session_kind TEXT NOT NULL DEFAULT 'MANUAL_SURVEY'") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN anchor_lat REAL") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN anchor_lon REAL") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN world_east_m REAL") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN world_north_m REAL") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN visit_count INTEGER NOT NULL DEFAULT 1") }
            runCatching { db.execSQL("ALTER TABLE sessions ADD COLUMN signature_json TEXT") }

            runCatching { db.execSQL("ALTER TABLE poses ADD COLUMN lat REAL") }
            runCatching { db.execSQL("ALTER TABLE poses ADD COLUMN lon REAL") }
            runCatching { db.execSQL("ALTER TABLE poses ADD COLUMN gps_acc_m REAL") }
            runCatching { db.execSQL("ALTER TABLE poses ADD COLUMN speed_mps REAL") }
            runCatching { db.execSQL("ALTER TABLE poses ADD COLUMN mobility_state TEXT NOT NULL DEFAULT 'INDOOR_WALK'") }

            createRoamingTable(db)
        }
    }

    private fun createRoamingTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS roaming_breadcrumbs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_ms INTEGER NOT NULL,
                east_m REAL NOT NULL,
                north_m REAL NOT NULL,
                lat REAL,
                lon REAL,
                gps_acc_m REAL,
                speed_mps REAL NOT NULL DEFAULT 0,
                mobility_state TEXT NOT NULL,
                wifi_cnt INTEGER NOT NULL DEFAULT 0,
                ble_cnt INTEGER NOT NULL DEFAULT 0,
                peak_rssi INTEGER NOT NULL DEFAULT -90,
                zone_id TEXT,
                zone_title TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_roam_ts ON roaming_breadcrumbs(timestamp_ms)")
    }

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
        val sigStr = if (session.signatureBssids.isNotEmpty()) {
            json.encodeToString(SetSerializer(String.serializer()), session.signatureBssids)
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
            put("session_kind", session.sessionKind.name)
            if (session.anchorLatitude != null) put("anchor_lat", session.anchorLatitude) else putNull("anchor_lat")
            if (session.anchorLongitude != null) put("anchor_lon", session.anchorLongitude) else putNull("anchor_lon")
            if (session.worldEastMeters != null) put("world_east_m", session.worldEastMeters) else putNull("world_east_m")
            if (session.worldNorthMeters != null) put("world_north_m", session.worldNorthMeters) else putNull("world_north_m")
            put("visit_count", session.visitCount)
            if (sigStr != null) put("signature_json", sigStr) else putNull("signature_json")
        }
        db.insertWithOnConflict("sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun updateZoneSignatureAndVisit(
        sessionId: String,
        signatureBssids: Set<String>,
        visitCount: Int,
        markUnsolvedForRefresh: Boolean
    ) {
        val db = writableDatabase
        val sigStr = json.encodeToString(SetSerializer(String.serializer()), signatureBssids)
        val cv = ContentValues().apply {
            put("signature_json", sigStr)
            put("visit_count", visitCount)
            if (markUnsolvedForRefresh) {
                put("is_solved", 0)
            }
        }
        db.update("sessions", cv, "session_id = ?", arrayOf(sessionId))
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

    fun getMaxPoseId(sessionId: String): Int {
        readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(pose_id), -1) FROM poses WHERE session_id = ?",
            arrayOf(sessionId)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else -1
        }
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
    fun insertRoamingBreadcrumb(crumb: RoamingBreadcrumb) {
        writableDatabase.insert("roaming_breadcrumbs", null, crumbToCv(crumb))
    }

    @Synchronized
    fun insertRoamingBreadcrumbsBatch(crumbs: List<RoamingBreadcrumb>) {
        if (crumbs.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (c in crumbs) {
                db.insert("roaming_breadcrumbs", null, crumbToCv(c))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadRecentRoamingTrail(limit: Int = 2500): List<RoamingBreadcrumb> {
        val out = ArrayList<RoamingBreadcrumb>()
        readableDatabase.rawQuery(
            """
            SELECT id, timestamp_ms, east_m, north_m, lat, lon, gps_acc_m, speed_mps,
                   mobility_state, wifi_cnt, ble_cnt, peak_rssi, zone_id, zone_title
            FROM roaming_breadcrumbs
            ORDER BY id DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val mob = runCatching { MobilityState.valueOf(c.getString(8)) }
                    .getOrDefault(MobilityState.OUTDOOR_WALK)
                out.add(
                    RoamingBreadcrumb(
                        id = c.getLong(0),
                        timestampMs = c.getLong(1),
                        eastMeters = c.getDouble(2),
                        northMeters = c.getDouble(3),
                        latitude = if (c.isNull(4)) null else c.getDouble(4),
                        longitude = if (c.isNull(5)) null else c.getDouble(5),
                        gpsAccuracyMeters = if (c.isNull(6)) null else c.getFloat(6),
                        speedMps = c.getFloat(7),
                        mobilityState = mob,
                        wifiCount = c.getInt(9),
                        bleCount = c.getInt(10),
                        peakRssiDbm = c.getInt(11),
                        activeZoneId = if (c.isNull(12)) null else c.getString(12),
                        activeZoneTitle = if (c.isNull(13)) null else c.getString(13)
                    )
                )
            }
        }
        return out.asReversed()
    }

    @Synchronized
    fun clearRoamingTrail() {
        writableDatabase.delete("roaming_breadcrumbs", null, null)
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
                   (SELECT COUNT(DISTINCT o2.emitter_id) FROM rf_observations o2 WHERE o2.session_id = s.session_id) AS em_cnt,
                   s.session_kind, s.anchor_lat, s.anchor_lon, s.world_east_m, s.world_north_m, s.visit_count, s.signature_json
            FROM sessions s
            ORDER BY s.created_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val isSynth = c.getInt(3) != 0
                val kind = runCatching { SessionKind.valueOf(c.getString(9)) }.getOrDefault(
                    if (isSynth) SessionKind.DIGITAL_TWIN else SessionKind.MANUAL_SURVEY
                )
                val sigJson = if (c.isNull(15)) null else c.getString(15)
                val sigSet = if (!sigJson.isNullOrBlank()) {
                    runCatching {
                        json.decodeFromString(SetSerializer(String.serializer()), sigJson)
                    }.getOrDefault(emptySet())
                } else emptySet()

                out.add(
                    ResearchSession(
                        sessionId = c.getString(0),
                        title = c.getString(1),
                        createdAtMs = c.getLong(2),
                        isSyntheticBenchmark = isSynth,
                        notes = c.getString(4),
                        isSolved = c.getInt(5) != 0,
                        poseCount = c.getInt(6),
                        rfSampleCount = c.getInt(7),
                        uniqueEmitterCount = c.getInt(8),
                        sessionKind = kind,
                        anchorLatitude = if (c.isNull(10)) null else c.getDouble(10),
                        anchorLongitude = if (c.isNull(11)) null else c.getDouble(11),
                        worldEastMeters = if (c.isNull(12)) null else c.getDouble(12),
                        worldNorthMeters = if (c.isNull(13)) null else c.getDouble(13),
                        visitCount = c.getInt(14),
                        signatureBssids = sigSet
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
            """
            SELECT s.session_id
            FROM sessions s
            WHERE s.is_solved = 0
              AND (SELECT COUNT(*) FROM poses p WHERE p.session_id = s.session_id) >= 3
            ORDER BY s.created_at ASC
            """.trimIndent(),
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
            """
            SELECT session_id, title, created_at, is_synthetic, notes, is_solved, walls_json, gt_emitters_json,
                   session_kind, anchor_lat, anchor_lon, world_east_m, world_north_m, visit_count, signature_json
            FROM sessions WHERE session_id = ?
            """.trimIndent(),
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
                val isSynth = c.getInt(3) != 0
                val kind = runCatching { SessionKind.valueOf(c.getString(8)) }.getOrDefault(
                    if (isSynth) SessionKind.DIGITAL_TWIN else SessionKind.MANUAL_SURVEY
                )
                val sigStr = if (c.isNull(14)) null else c.getString(14)
                val sigSet = if (!sigStr.isNullOrBlank()) {
                    runCatching { json.decodeFromString(SetSerializer(String.serializer()), sigStr) }.getOrDefault(emptySet())
                } else emptySet()

                session = ResearchSession(
                    sessionId = c.getString(0),
                    title = c.getString(1),
                    createdAtMs = c.getLong(2),
                    isSyntheticBenchmark = isSynth,
                    notes = c.getString(4),
                    isSolved = c.getInt(5) != 0,
                    sessionKind = kind,
                    anchorLatitude = if (c.isNull(9)) null else c.getDouble(9),
                    anchorLongitude = if (c.isNull(10)) null else c.getDouble(10),
                    worldEastMeters = if (c.isNull(11)) null else c.getDouble(11),
                    worldNorthMeters = if (c.isNull(12)) null else c.getDouble(12),
                    visitCount = c.getInt(13),
                    signatureBssids = sigSet
                )
            }
        }
        val baseSession = session ?: return null

        val poses = ArrayList<TrajectoryPose>()
        db.rawQuery(
            """
            SELECT pose_id, timestamp_ms, raw_x, raw_y, raw_z, slam_x, slam_y, heading_rad, step_count,
                   pressure_hpa, is_anchor, anchor_label, lat, lon, gps_acc_m, speed_mps, mobility_state
            FROM poses WHERE session_id = ? ORDER BY pose_id ASC
            """.trimIndent(),
            arrayOf(sessionId)
        ).use { c ->
            while (c.moveToNext()) {
                val mob = runCatching { MobilityState.valueOf(c.getString(16)) }
                    .getOrDefault(MobilityState.INDOOR_WALK)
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
                        anchorLabel = if (c.isNull(11)) null else c.getString(11),
                        latitude = if (c.isNull(12)) null else c.getDouble(12),
                        longitude = if (c.isNull(13)) null else c.getDouble(13),
                        gpsAccuracyMeters = if (c.isNull(14)) null else c.getFloat(14),
                        speedMps = if (c.isNull(15)) null else c.getFloat(15),
                        mobilityState = mob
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
        if (p.latitude != null) put("lat", p.latitude) else putNull("lat")
        if (p.longitude != null) put("lon", p.longitude) else putNull("lon")
        if (p.gpsAccuracyMeters != null) put("gps_acc_m", p.gpsAccuracyMeters) else putNull("gps_acc_m")
        if (p.speedMps != null) put("speed_mps", p.speedMps) else putNull("speed_mps")
        put("mobility_state", p.mobilityState.name)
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

    private fun crumbToCv(c: RoamingBreadcrumb) = ContentValues().apply {
        put("timestamp_ms", c.timestampMs)
        put("east_m", c.eastMeters)
        put("north_m", c.northMeters)
        if (c.latitude != null) put("lat", c.latitude) else putNull("lat")
        if (c.longitude != null) put("lon", c.longitude) else putNull("lon")
        if (c.gpsAccuracyMeters != null) put("gps_acc_m", c.gpsAccuracyMeters) else putNull("gps_acc_m")
        put("speed_mps", c.speedMps)
        put("mobility_state", c.mobilityState.name)
        put("wifi_cnt", c.wifiCount)
        put("ble_cnt", c.bleCount)
        put("peak_rssi", c.peakRssiDbm)
        if (c.activeZoneId != null) put("zone_id", c.activeZoneId) else putNull("zone_id")
        if (c.activeZoneTitle != null) put("zone_title", c.activeZoneTitle) else putNull("zone_title")
    }
}
