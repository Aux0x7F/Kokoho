package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.data.DetectionEntity
import org.tucsoncommunity.kokoho.data.FalseAlerts
import org.tucsoncommunity.kokoho.data.Spot
import org.tucsoncommunity.kokoho.data.WhitelistEntity
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified SQLite v2 persistence engine (`kokoho_v2.db`, `PRAGMA user_version = 2`) for Kokoho.
 *
 * Consolidates all durable Android state into a single WAL-mode SQLite database:
 *  - `entities`: intentional surfaced/persisted entities (backing [KokohoEntityLedger])
 *  - `evidence_catalog`, `location_sightings`, `emitter_relations` (backing [KokohoSightingsStore])
 *  - `user_reports`: canonical user reports (`SIGHTING | FALSE_POSITIVE | FEEDBACK`)
 *  - `entity_mutes_watches`: user whitelist, false-alert mutes, aliases, notes, and favorites
 *  - `schema_meta`: migration & version metadata
 *
 * Performs a deterministic one-time v1 -> v2 migration on open and removes superseded v1 files
 * (`kokoho.db`, `rfsentinel.db`, `ledger.db`, `sightings.db`, `files/witness_reports_v2.json`).
 */
object KokohoDatabaseV2 {

    const val DB_FILE_NAME = "kokoho_v2.db"
    const val DB_SCHEMA_VERSION = 2

    const val KIND_WHITELIST = "WHITELIST"
    const val KIND_FALSE_ALERT = "FALSE_ALERT"
    const val KIND_ALIAS = "ALIAS"
    const val KIND_FAVORITE = "FAVORITE"
    const val KIND_NOTE = "NOTE"

    private val LEGACY_DB_NAMES = listOf(
        "ledger.db",
        "sightings.db",
        "rfsentinel.db",
        "kokoho.db"
    )
    private const val LEGACY_WITNESS_FILE = "witness_reports_v2.json"

    @Volatile
    private var dbHelper: SQLiteOpenHelper? = null

    @Volatile
    private var db: SQLiteDatabase? = null

    @Volatile
    private var dbOwnerDir: String? = null

    private val generationCounter = AtomicLong(0L)
    val currentGeneration: Long
        get() = generationCounter.get()

    @Volatile
    var lastMigrationSummary: String? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val gson = Gson()

    private val whitelistMap = ConcurrentHashMap<String, WhitelistEntity>()
    private val whitelistState = MutableStateFlow<List<WhitelistEntity>>(emptyList())
    private val aliasMap = ConcurrentHashMap<String, String>()
    private val noteMap = ConcurrentHashMap<String, String>()
    private val favoriteSet = ConcurrentHashMap.newKeySet<String>()
    private val falseAlertMap = ConcurrentHashMap<String, FalseAlerts.Entry>()

    @Volatile
    private var cachesHydratedForGen: Long = -1L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-db-v2-io").apply { isDaemon = true }
    }

    private fun isSynchronousEnv(): Boolean =
        android.os.Looper.getMainLooper() == null ||
            android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true

    fun normalizeAgencyCodeV2(raw: String?): String {
        if (raw.isNullOrBlank()) return "UNKNOWN"
        val norm = raw.trim().uppercase(Locale.US)
        return when (norm) {
            "STATE_POLICE", "AZDPS", "ARIZONA DPS", "ARIZONA DEPT OF PUBLIC SAFETY",
            "ARIZONA DEPARTMENT OF PUBLIC SAFETY", "HIGHWAY PATROL", "STATE POLICE" -> "STATE_POLICE"
            "COUNTY_SHERIFF", "SHERIFF", "PCSD", "PCSO", "MCSO", "SHERRIF",
            "PIMA COUNTY SHERIFF", "PINAL COUNTY SHERIFF", "MARICOPA COUNTY SHERIFF" -> "COUNTY_SHERIFF"
            "CITY_POLICE", "POLICE", "TPD", "MUNICIPAL_POLICE", "TUCSON POLICE",
            "PHOENIX POLICE", "OVPD", "MARANA PD", "FLORENCE PD", "CASA GRANDE PD" -> "CITY_POLICE"
            "CAMPUS_POLICE", "CAMPUS POLICE", "CAMPUS", "UAPD", "UA PD",
            "UNIVERSITY OF ARIZONA POLICE" -> "CAMPUS_POLICE"
            "ICE", "DHS_ICE", "ERO" -> "DHS_ICE"
            "AMO", "DHS_AMO", "DHS AIR", "DHS_AIR", "SPY_PLANE", "CONTRACTOR_ISR" -> "DHS_AMO"
            "CBP", "DHS_CBP", "BP", "USBP" -> "DHS_CBP"
            "HSI", "DHS_HSI" -> "DHS_HSI"
            "FPS", "DHS_FPS" -> "DHS_FPS"
            "DHS", "DHS_INTEROP", "FEDERAL INTEROP", "OTHER_GOV" -> "DHS_INTEROP"
            else -> KokohoAgency.fromCode(norm)?.id ?: norm
        }
    }

    fun normalizeReportKindV2(raw: String?): String {
        val norm = raw?.trim()?.uppercase(Locale.US).orEmpty()
        return when (norm) {
            "FALSE_POSITIVE" -> "FALSE_POSITIVE"
            "BUG", "FEEDBACK" -> "FEEDBACK"
            "SIGHTING", "LE", "" -> "SIGHTING"
            else -> "SIGHTING"
        }
    }

    @Synchronized
    fun getDatabase(context: Context): SQLiteDatabase? {
        val app = context.applicationContext ?: context
        val ownerDir = app.filesDir.absolutePath
        db?.let { existing ->
            if (existing.isOpen && ownerDir == dbOwnerDir) {
                if (hasUnmigratedLegacyFiles(app, existing)) {
                    runCatching { migrateFromV1IfNeeded(app, existing) }
                        .onFailure { lastError = it.stackTraceToString() }
                    hydrateUserPrefsTables(existing)
                } else if (cachesHydratedForGen != generationCounter.get()) {
                    hydrateUserPrefsTables(existing)
                }
                return existing
            }
            runCatching { existing.close() }
            runCatching { dbHelper?.close() }
            db = null
            dbHelper = null
            dbOwnerDir = null
            clearUserPrefsCachesInMemory()
        }
        return runCatching {
            app.getDatabasePath(DB_FILE_NAME).parentFile?.mkdirs()
            val helper = object : SQLiteOpenHelper(app, DB_FILE_NAME, null, DB_SCHEMA_VERSION) {
                override fun onConfigure(sqLiteDatabase: SQLiteDatabase) {
                    super.onConfigure(sqLiteDatabase)
                    runCatching { sqLiteDatabase.enableWriteAheadLogging() }
                }

                override fun onCreate(sqLiteDatabase: SQLiteDatabase) {
                    createSchema(sqLiteDatabase)
                }

                override fun onUpgrade(sqLiteDatabase: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    createSchema(sqLiteDatabase)
                }
            }
            val opened = helper.writableDatabase
            createSchema(opened)
            runCatching { opened.version = DB_SCHEMA_VERSION }
            val gen = generationCounter.incrementAndGet()
            dbHelper = helper
            db = opened
            dbOwnerDir = ownerDir
            migrateFromV1IfNeeded(app, opened)
            deduplicateEntitiesTableIfNeeded(opened)
            hydrateUserPrefsTables(opened)
            cachesHydratedForGen = gen
            opened
        }.onFailure { lastError = it.stackTraceToString() }.getOrNull()
    }

    fun createSchema(opened: SQLiteDatabase) {
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS schema_meta (
                meta_key        TEXT PRIMARY KEY,
                meta_value      TEXT NOT NULL,
                updated_at_ms   INTEGER NOT NULL
            )
            """.trimIndent()
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS entities (
                uuid                    TEXT PRIMARY KEY,
                agency_code             TEXT NOT NULL,
                label                   TEXT NOT NULL,
                posture                 TEXT NOT NULL,
                class_conf              INTEGER NOT NULL,
                spatial_conf            INTEGER NOT NULL,
                est_dist_m              INTEGER NOT NULL,
                base_radius_m           INTEGER NOT NULL,
                summary                 TEXT NOT NULL,
                first_seen_ms           INTEGER NOT NULL,
                updated_at_ms           INTEGER NOT NULL,
                lat                     REAL,
                lon                     REAL,
                is_approx               INTEGER NOT NULL DEFAULT 0,
                is_pinpointed           INTEGER NOT NULL DEFAULT 0,
                is_aircraft             INTEGER NOT NULL DEFAULT 0,
                is_helicopter           INTEGER NOT NULL DEFAULT 0,
                is_circling             INTEGER NOT NULL DEFAULT 0,
                is_drone                INTEGER NOT NULL DEFAULT 0,
                alt_ft                  INTEGER,
                hardware_id             TEXT,
                sighting_count          INTEGER NOT NULL DEFAULT 1,
                capabilities_json       TEXT NOT NULL DEFAULT '[]',
                evidence_json           TEXT NOT NULL DEFAULT '[]',
                derived_card_json       TEXT,
                active_plate            TEXT,
                prior_plates_json       TEXT NOT NULL DEFAULT '[]',
                what_code               TEXT,
                operation_id            TEXT,
                has_scene_corroboration INTEGER NOT NULL DEFAULT 0,
                spatial_resolution      TEXT NOT NULL DEFAULT 'OBSERVER_RING',
                threat_level            INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        runCatching { opened.execSQL("ALTER TABLE entities ADD COLUMN has_scene_corroboration INTEGER NOT NULL DEFAULT 0") }
        runCatching { opened.execSQL("ALTER TABLE entities ADD COLUMN spatial_resolution TEXT NOT NULL DEFAULT 'OBSERVER_RING'") }
        runCatching { opened.execSQL("ALTER TABLE entities ADD COLUMN threat_level INTEGER NOT NULL DEFAULT 1") }
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_updated ON entities(updated_at_ms DESC)")

        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS evidence_catalog (
                facet_key           TEXT PRIMARY KEY,
                semantic_title      TEXT NOT NULL,
                semantic_subtitle   TEXT NOT NULL,
                modality            TEXT NOT NULL,
                tier                INTEGER NOT NULL,
                vendor              TEXT,
                ssid_or_alpha       TEXT,
                make_model          TEXT,
                agency_hint         TEXT,
                ontology_tags_json  TEXT NOT NULL DEFAULT '[]',
                first_seen_ms       INTEGER NOT NULL,
                last_seen_ms        INTEGER NOT NULL,
                sighting_count      INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS location_sightings (
                sighting_id             TEXT PRIMARY KEY,
                subject_key             TEXT NOT NULL,
                entity_uuid             TEXT,
                facet_key               TEXT,
                h3_res8                 INTEGER NOT NULL,
                lat                     REAL NOT NULL,
                lon                     REAL NOT NULL,
                uncertainty_m           REAL NOT NULL,
                seen_start_ms           INTEGER NOT NULL,
                seen_end_ms             INTEGER NOT NULL,
                peak_signal_db          INTEGER,
                what_code               TEXT NOT NULL,
                agency_code             TEXT NOT NULL,
                supposition_pct         INTEGER NOT NULL,
                semantic_summary        TEXT NOT NULL,
                co_present_facets_json  TEXT NOT NULL DEFAULT '[]',
                ontology_tags_json      TEXT NOT NULL DEFAULT '[]'
            )
            """.trimIndent()
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS emitter_relations (
                id_a                TEXT NOT NULL,
                id_b                TEXT NOT NULL,
                co_presence_llr     REAL NOT NULL,
                kinematic_corr      REAL NOT NULL,
                shared_sightings    INTEGER NOT NULL DEFAULT 1,
                last_seen_ms        INTEGER NOT NULL,
                last_h3_res8        INTEGER NOT NULL,
                relation_kind       TEXT NOT NULL,
                PRIMARY KEY(id_a, id_b)
            )
            """.trimIndent()
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_sightings_entity ON location_sightings(entity_uuid, seen_end_ms DESC)")
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_sightings_facet ON location_sightings(facet_key, seen_end_ms DESC)")
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_sightings_seen_end ON location_sightings(seen_end_ms DESC)")
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_catalog_last_seen ON evidence_catalog(last_seen_ms DESC)")

        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS user_reports (
                target_key      TEXT PRIMARY KEY,
                entity_uuid     TEXT,
                report_kind     TEXT NOT NULL,
                agency_code     TEXT NOT NULL,
                subject_kind    TEXT NOT NULL,
                status          TEXT NOT NULL,
                lat             REAL,
                lon             REAL,
                updated_at_ms   INTEGER NOT NULL,
                payload_json    TEXT NOT NULL
            )
            """.trimIndent()
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_user_reports_updated ON user_reports(updated_at_ms DESC)")
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_user_reports_entity ON user_reports(entity_uuid)")

        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS entity_mutes_watches (
                kind            TEXT NOT NULL,
                item_key        TEXT NOT NULL,
                label           TEXT NOT NULL DEFAULT '',
                category        TEXT NOT NULL DEFAULT '',
                expires_at_ms   INTEGER,
                updated_at_ms   INTEGER NOT NULL,
                payload_json    TEXT NOT NULL DEFAULT '{}',
                PRIMARY KEY(kind, item_key)
            )
            """.trimIndent()
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_mutes_watches_kind ON entity_mutes_watches(kind, updated_at_ms DESC)")

        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS stationary_clutter (
                mac_key         TEXT PRIMARY KEY,
                session_count   INTEGER NOT NULL DEFAULT 1,
                min_lat         REAL NOT NULL,
                max_lat         REAL NOT NULL,
                min_lon         REAL NOT NULL,
                max_lon         REAL NOT NULL,
                first_seen_ms   INTEGER NOT NULL,
                last_seen_ms    INTEGER NOT NULL
            )
            """.trimIndent()
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_stationary_clutter_last_seen ON stationary_clutter(last_seen_ms DESC)")

        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS capture_shots (
                shot_id               TEXT PRIMARY KEY,
                captured_at_ms        INTEGER NOT NULL,
                lat                   REAL,
                lon                   REAL,
                accuracy_m            REAL,
                azimuth_deg           REAL,
                pitch_deg             REAL,
                hfov_deg              REAL,
                matched_entity_uuid   TEXT,
                photo_path            TEXT NOT NULL,
                plate_text            TEXT NOT NULL DEFAULT '',
                plate_conf            REAL NOT NULL DEFAULT 0,
                vehicle_make          TEXT NOT NULL DEFAULT '',
                vehicle_model         TEXT NOT NULL DEFAULT '',
                vehicle_year          TEXT NOT NULL DEFAULT '',
                vehicle_body_type     TEXT NOT NULL DEFAULT '',
                vehicle_color         TEXT NOT NULL DEFAULT '',
                mmr_conf              REAL NOT NULL DEFAULT 0,
                visual_embedding_b64  TEXT NOT NULL DEFAULT '',
                concurrent_uuids_json TEXT NOT NULL DEFAULT '[]',
                submitted_report_key  TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_capture_shots_time ON capture_shots(captured_at_ms DESC)")
    }

    private fun hasPendingEpistemicRebuildDetections(app: Context): Boolean {
        val kFile = app.getDatabasePath("kokoho.db")
        if (!kFile.isFile || kFile.length() == 0L) return false
        val sigPrefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
        if (sigPrefs.getBoolean(KokohoPostureEngine.MIGRATION_V1446_EPISTEMIC_REBUILD, false)) return false
        return runCatching {
            SQLiteDatabase.openDatabase(kFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rdb ->
                if (!tableExists(rdb, "detections")) return@use false
                rdb.rawQuery("SELECT 1 FROM detections LIMIT 1", null).use { it.moveToFirst() }
            }
        }.getOrDefault(false)
    }

    private fun hasUnmigratedLegacyFiles(app: Context, v2Db: SQLiteDatabase? = null): Boolean {
        if (File(app.filesDir, LEGACY_WITNESS_FILE).isFile) return true
        val sigPrefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
        if (!sigPrefs.getString("witness_reports_json", null).isNullOrBlank()) return true
        if (!sigPrefs.getString("witness_reports_json_v1", null).isNullOrBlank()) return true
        if (!org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.readLegacyString(app, "kokoho_agency_prefs", "witness_reports_json").isNullOrBlank()) return true
        if (!org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.readLegacyString(app, "kokoho_agency_prefs", "witness_reports_json_v1").isNullOrBlank()) return true
        val alreadyMigrated = v2Db != null && readSchemaMeta(v2Db, "migrated_from_v1") == "1"
        for (name in LEGACY_DB_NAMES) {
            if (!app.getDatabasePath(name).isFile) continue
            if (name == "kokoho.db" && alreadyMigrated && hasPendingEpistemicRebuildDetections(app)) continue
            return true
        }
        return false
    }

    fun readMeta(context: Context, key: String): String? {
        val opened = getDatabase(context) ?: return null
        return readSchemaMeta(opened, key)
    }

    fun writeMeta(context: Context, key: String, value: String, nowMs: Long = System.currentTimeMillis()) {
        val opened = getDatabase(context) ?: return
        runCatching { writeSchemaMeta(opened, key, value, nowMs) }
    }

    /**
     * Resets Hub sync cursors and catalog revision markers in `schema_meta` so the next Hub
     * sync executes a complete `since_ms=0` authoritative pull. Leaves all user-owned tables
     * (`entity_mutes_watches`, `user_reports`, `stationary_clutter`, `capture_shots`) untouched.
     */
    fun clearSyncCursorsForCacheReset(context: Context) {
        val opened = getDatabase(context) ?: return
        runCatching {
            opened.delete(
                "schema_meta",
                "meta_key LIKE ? OR meta_key LIKE ?",
                arrayOf("hub_full_catalog_revision_%", "trends_cursor_ms_%")
            )
        }
    }

    private fun readSchemaMeta(v2Db: SQLiteDatabase, key: String): String? = runCatching {
        v2Db.rawQuery("SELECT meta_value FROM schema_meta WHERE meta_key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun writeSchemaMeta(v2Db: SQLiteDatabase, key: String, value: String, nowMs: Long) {
        val cv = ContentValues(3).apply {
            put("meta_key", key)
            put("meta_value", value)
            put("updated_at_ms", nowMs)
        }
        v2Db.insertWithOnConflict("schema_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean = runCatching {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(table)
        ).use { it.moveToFirst() }
    }.getOrDefault(false)

    private fun columnIndexOrNeg(cursor: android.database.Cursor, name: String): Int =
        cursor.getColumnIndex(name)

    /**
     * Deterministic one-time migration from v1 SQLite/JSON stores into `kokoho_v2.db`, followed by
     * removal of superseded v1 files (`ledger.db*`, `sightings.db*`, `kokoho.db*`, `rfsentinel.db*`,
     * and `files/witness_reports_v2.json`).
     */
    @Synchronized
    fun migrateFromV1IfNeeded(context: Context, targetDb: SQLiteDatabase? = null) {
        val app = context.applicationContext ?: context
        val v2Db = targetDb ?: getDatabase(app) ?: return
        val alreadyMigrated = readSchemaMeta(v2Db, "migrated_from_v1") == "1"
        if (alreadyMigrated && !hasUnmigratedLegacyFiles(app, v2Db)) return

        val nowMs = System.currentTimeMillis()
        var importedEntities = 0
        var importedSightings = 0
        var importedReports = 0
        var importedMutes = 0

        v2Db.beginTransaction()
        try {
            // 1. Migrate ledger.db -> entities
            val ledgerFile = app.getDatabasePath("ledger.db")
            if (ledgerFile.isFile && ledgerFile.length() > 0L) {
                runCatching {
                    SQLiteDatabase.openDatabase(ledgerFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { ldb ->
                        if (tableExists(ldb, "local_entities")) {
                            ldb.rawQuery("SELECT * FROM local_entities", null).use { c ->
                                val iUuid = columnIndexOrNeg(c, "uuid")
                                val iAgency = columnIndexOrNeg(c, "agency_code")
                                val iLabel = columnIndexOrNeg(c, "label")
                                val iPosture = columnIndexOrNeg(c, "posture")
                                val iClassConf = columnIndexOrNeg(c, "class_conf")
                                val iSpatialConf = columnIndexOrNeg(c, "spatial_conf")
                                val iEstDist = columnIndexOrNeg(c, "est_dist_m")
                                val iBaseRad = columnIndexOrNeg(c, "base_radius_m")
                                val iSummary = columnIndexOrNeg(c, "summary")
                                val iFirst = columnIndexOrNeg(c, "first_seen_ms")
                                val iUpdated = columnIndexOrNeg(c, "updated_at_ms")
                                val iLat = columnIndexOrNeg(c, "lat")
                                val iLon = columnIndexOrNeg(c, "lon")
                                val iApprox = columnIndexOrNeg(c, "is_approx")
                                val iPin = columnIndexOrNeg(c, "is_pinpointed")
                                val iAir = columnIndexOrNeg(c, "is_aircraft")
                                val iHeli = columnIndexOrNeg(c, "is_helicopter")
                                val iCirc = columnIndexOrNeg(c, "is_circling")
                                val iDrone = columnIndexOrNeg(c, "is_drone")
                                val iAlt = columnIndexOrNeg(c, "alt_ft")
                                val iHw = columnIndexOrNeg(c, "hardware_id")
                                val iSight = columnIndexOrNeg(c, "sighting_count")
                                val iCaps = columnIndexOrNeg(c, "capabilities_json")
                                val iEv = columnIndexOrNeg(c, "evidence_json")
                                val iCard = columnIndexOrNeg(c, "derived_card_json")
                                val iPlate = columnIndexOrNeg(c, "active_plate")
                                val iPrior = columnIndexOrNeg(c, "prior_plates_json")
                                val iWhat = columnIndexOrNeg(c, "what_code")
                                val iOp = columnIndexOrNeg(c, "operation_id")
                                while (c.moveToNext()) {
                                    if (iUuid < 0 || c.isNull(iUuid)) continue
                                    val uuid = c.getString(iUuid)?.trim().orEmpty()
                                    if (uuid.isEmpty()) continue
                                    val cv = ContentValues().apply {
                                        put("uuid", uuid)
                                        put("agency_code", normalizeAgencyCodeV2(if (iAgency >= 0 && !c.isNull(iAgency)) c.getString(iAgency) else null))
                                        put("label", if (iLabel >= 0 && !c.isNull(iLabel)) c.getString(iLabel) else "Unknown")
                                        put("posture", if (iPosture >= 0 && !c.isNull(iPosture)) c.getString(iPosture) else "YELLOW")
                                        put("class_conf", if (iClassConf >= 0) c.getInt(iClassConf) else 50)
                                        put("spatial_conf", if (iSpatialConf >= 0) c.getInt(iSpatialConf) else 50)
                                        put("est_dist_m", if (iEstDist >= 0) c.getInt(iEstDist) else 100)
                                        put("base_radius_m", if (iBaseRad >= 0) c.getInt(iBaseRad) else 100)
                                        put("summary", if (iSummary >= 0 && !c.isNull(iSummary)) c.getString(iSummary) else "")
                                        put("first_seen_ms", if (iFirst >= 0) c.getLong(iFirst) else nowMs)
                                        put("updated_at_ms", if (iUpdated >= 0) c.getLong(iUpdated) else nowMs)
                                        if (iLat >= 0 && !c.isNull(iLat)) put("lat", c.getDouble(iLat)) else putNull("lat")
                                        if (iLon >= 0 && !c.isNull(iLon)) put("lon", c.getDouble(iLon)) else putNull("lon")
                                        put("is_approx", if (iApprox >= 0) c.getInt(iApprox) else 0)
                                        put("is_pinpointed", if (iPin >= 0) c.getInt(iPin) else 0)
                                        put("is_aircraft", if (iAir >= 0) c.getInt(iAir) else 0)
                                        put("is_helicopter", if (iHeli >= 0) c.getInt(iHeli) else 0)
                                        put("is_circling", if (iCirc >= 0) c.getInt(iCirc) else 0)
                                        put("is_drone", if (iDrone >= 0) c.getInt(iDrone) else 0)
                                        if (iAlt >= 0 && !c.isNull(iAlt)) put("alt_ft", c.getInt(iAlt)) else putNull("alt_ft")
                                        if (iHw >= 0 && !c.isNull(iHw)) put("hardware_id", c.getString(iHw)) else putNull("hardware_id")
                                        put("sighting_count", if (iSight >= 0) c.getInt(iSight) else 1)
                                        put("capabilities_json", if (iCaps >= 0 && !c.isNull(iCaps)) c.getString(iCaps) else "[]")
                                        put("evidence_json", if (iEv >= 0 && !c.isNull(iEv)) c.getString(iEv) else "[]")
                                        if (iCard >= 0 && !c.isNull(iCard)) put("derived_card_json", c.getString(iCard)) else putNull("derived_card_json")
                                        if (iPlate >= 0 && !c.isNull(iPlate)) put("active_plate", c.getString(iPlate)) else putNull("active_plate")
                                        put("prior_plates_json", if (iPrior >= 0 && !c.isNull(iPrior)) c.getString(iPrior) else "[]")
                                        if (iWhat >= 0 && !c.isNull(iWhat)) put("what_code", c.getString(iWhat)) else putNull("what_code")
                                        if (iOp >= 0 && !c.isNull(iOp)) put("operation_id", c.getString(iOp)) else putNull("operation_id")
                                        put("has_scene_corroboration", 0)
                                        val iSpatRes = columnIndexOrNeg(c, "spatial_resolution")
                                        val iThreatLvl = columnIndexOrNeg(c, "threat_level")
                                        val migSpatRes = when {
                                            iSpatRes >= 0 && !c.isNull(iSpatRes) -> SpatialResolution.fromWire(c.getString(iSpatRes)).name
                                            iPin >= 0 && c.getInt(iPin) != 0 -> SpatialResolution.PINPOINT.name
                                            iApprox >= 0 && c.getInt(iApprox) != 0 -> SpatialResolution.SHIFTED_AREA.name
                                            else -> SpatialResolution.OBSERVER_RING.name
                                        }
                                        val migThreatLvl = if (iThreatLvl >= 0 && !c.isNull(iThreatLvl)) c.getInt(iThreatLvl).coerceIn(1, 5) else 1
                                        put("spatial_resolution", migSpatRes)
                                        put("threat_level", migThreatLvl)
                                    }
                                    v2Db.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                                    importedEntities++
                                }
                            }
                        }
                    }
                }
            }

            // 2. Migrate sightings.db -> evidence_catalog, location_sightings, emitter_relations
            val sightingsFile = app.getDatabasePath("sightings.db")
            if (sightingsFile.isFile && sightingsFile.length() > 0L) {
                runCatching {
                    SQLiteDatabase.openDatabase(sightingsFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { sdb ->
                        if (tableExists(sdb, "evidence_catalog")) {
                            sdb.rawQuery("SELECT * FROM evidence_catalog", null).use { c ->
                                while (c.moveToNext()) {
                                    val fk = c.getString(c.getColumnIndexOrThrow("facet_key")) ?: continue
                                    val rawHint = c.getColumnIndex("agency_hint").takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) }
                                    val cv = ContentValues().apply {
                                        put("facet_key", fk)
                                        put("semantic_title", c.getString(c.getColumnIndexOrThrow("semantic_title")) ?: "")
                                        put("semantic_subtitle", c.getString(c.getColumnIndexOrThrow("semantic_subtitle")) ?: "")
                                        put("modality", c.getString(c.getColumnIndexOrThrow("modality")) ?: "")
                                        put("tier", c.getInt(c.getColumnIndexOrThrow("tier")))
                                        c.getColumnIndex("vendor").takeIf { it >= 0 && !c.isNull(it) }?.let { put("vendor", c.getString(it)) }
                                        c.getColumnIndex("ssid_or_alpha").takeIf { it >= 0 && !c.isNull(it) }?.let { put("ssid_or_alpha", c.getString(it)) }
                                        c.getColumnIndex("make_model").takeIf { it >= 0 && !c.isNull(it) }?.let { put("make_model", c.getString(it)) }
                                        if (!rawHint.isNullOrBlank()) put("agency_hint", normalizeAgencyCodeV2(rawHint))
                                        put("ontology_tags_json", c.getColumnIndex("ontology_tags_json").takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) } ?: "[]")
                                        put("first_seen_ms", c.getLong(c.getColumnIndexOrThrow("first_seen_ms")))
                                        put("last_seen_ms", c.getLong(c.getColumnIndexOrThrow("last_seen_ms")))
                                        put("sighting_count", c.getInt(c.getColumnIndexOrThrow("sighting_count")))
                                    }
                                    v2Db.insertWithOnConflict("evidence_catalog", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                                }
                            }
                        }
                        if (tableExists(sdb, "location_sightings")) {
                            sdb.rawQuery("SELECT * FROM location_sightings", null).use { c ->
                                while (c.moveToNext()) {
                                    val sid = c.getString(c.getColumnIndexOrThrow("sighting_id")) ?: continue
                                    val cv = ContentValues().apply {
                                        put("sighting_id", sid)
                                        put("subject_key", c.getString(c.getColumnIndexOrThrow("subject_key")) ?: "")
                                        c.getColumnIndex("entity_uuid").takeIf { it >= 0 && !c.isNull(it) }?.let { put("entity_uuid", c.getString(it)) }
                                        c.getColumnIndex("facet_key").takeIf { it >= 0 && !c.isNull(it) }?.let { put("facet_key", c.getString(it)) }
                                        put("h3_res8", c.getLong(c.getColumnIndexOrThrow("h3_res8")))
                                        put("lat", c.getDouble(c.getColumnIndexOrThrow("lat")))
                                        put("lon", c.getDouble(c.getColumnIndexOrThrow("lon")))
                                        put("uncertainty_m", c.getDouble(c.getColumnIndexOrThrow("uncertainty_m")))
                                        put("seen_start_ms", c.getLong(c.getColumnIndexOrThrow("seen_start_ms")))
                                        put("seen_end_ms", c.getLong(c.getColumnIndexOrThrow("seen_end_ms")))
                                        c.getColumnIndex("peak_signal_db").takeIf { it >= 0 && !c.isNull(it) }?.let { put("peak_signal_db", c.getInt(it)) }
                                        put("what_code", c.getString(c.getColumnIndexOrThrow("what_code")) ?: "UNKNOWN")
                                        put("agency_code", normalizeAgencyCodeV2(c.getString(c.getColumnIndexOrThrow("agency_code"))))
                                        put("supposition_pct", c.getInt(c.getColumnIndexOrThrow("supposition_pct")))
                                        put("semantic_summary", c.getString(c.getColumnIndexOrThrow("semantic_summary")) ?: "")
                                        put("co_present_facets_json", c.getColumnIndex("co_present_facets_json").takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) } ?: "[]")
                                        put("ontology_tags_json", c.getColumnIndex("ontology_tags_json").takeIf { it >= 0 && !c.isNull(it) }?.let { c.getString(it) } ?: "[]")
                                    }
                                    v2Db.insertWithOnConflict("location_sightings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                                    importedSightings++
                                }
                            }
                        }
                        if (tableExists(sdb, "emitter_relations")) {
                            sdb.rawQuery("SELECT * FROM emitter_relations", null).use { c ->
                                while (c.moveToNext()) {
                                    val idA = c.getString(c.getColumnIndexOrThrow("id_a")) ?: continue
                                    val idB = c.getString(c.getColumnIndexOrThrow("id_b")) ?: continue
                                    val cv = ContentValues().apply {
                                        put("id_a", idA)
                                        put("id_b", idB)
                                        put("co_presence_llr", c.getFloat(c.getColumnIndexOrThrow("co_presence_llr")))
                                        put("kinematic_corr", c.getFloat(c.getColumnIndexOrThrow("kinematic_corr")))
                                        put("shared_sightings", c.getInt(c.getColumnIndexOrThrow("shared_sightings")))
                                        put("last_seen_ms", c.getLong(c.getColumnIndexOrThrow("last_seen_ms")))
                                        put("last_h3_res8", c.getLong(c.getColumnIndexOrThrow("last_h3_res8")))
                                        put("relation_kind", c.getString(c.getColumnIndexOrThrow("relation_kind")) ?: "CO_PRESENT")
                                    }
                                    v2Db.insertWithOnConflict("emitter_relations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                                }
                            }
                        }
                    }
                }
            }

            // 3. Migrate witness_reports_v2.json (+ legacy prefs key) -> user_reports
            val witnessFile = File(app.filesDir, LEGACY_WITNESS_FILE)
            val witnessJsonSources = ArrayList<String>(2)
            if (witnessFile.isFile && witnessFile.length() > 0L) {
                runCatching { witnessFile.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
                    witnessJsonSources += it
                }
            }
            val sigPrefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(app)
            for (legacyKey in listOf("witness_reports_json", "witness_reports_json_v1")) {
                sigPrefs.getString(legacyKey, null)?.takeIf { it.isNotBlank() }?.let {
                    witnessJsonSources += it
                    sigPrefs.edit().remove(legacyKey).commit()
                }
                org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.readLegacyString(app, "kokoho_agency_prefs", legacyKey)
                    ?.takeIf { it.isNotBlank() }?.let {
                        if (it !in witnessJsonSources) witnessJsonSources += it
                        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.purgeLegacyKeys(app, "kokoho_agency_prefs", listOf(legacyKey))
                    }
            }
            for (rawJson in witnessJsonSources) {
                runCatching {
                    val parsedList = KokohoSignatures.parseWitnessReportsForV2Migration(app, rawJson)
                    for (rec in parsedList) {
                        val normalized = canonicalizeWitnessReport(app, rec)
                        insertReportRowSync(v2Db, normalized)
                        importedReports++
                    }
                }
            }

            // 4. Migrate user-curated whitelist/aliases/notes/favorites from rfsentinel.db & kokoho.db (never ambient MAC bloat)
            for (legacyRoomName in listOf("rfsentinel.db", "kokoho.db")) {
                val rFile = app.getDatabasePath(legacyRoomName)
                if (!rFile.isFile || rFile.length() == 0L) continue
                runCatching {
                    SQLiteDatabase.openDatabase(rFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rdb ->
                        if (tableExists(rdb, "whitelist")) {
                            rdb.rawQuery("SELECT * FROM whitelist", null).use { c ->
                                val iMac = columnIndexOrNeg(c, "mac")
                                val iNote = columnIndexOrNeg(c, "note")
                                val iLabel = columnIndexOrNeg(c, "label")
                                val iAdded = columnIndexOrNeg(c, "addedAt")
                                while (c.moveToNext()) {
                                    if (iMac < 0 || c.isNull(iMac)) continue
                                    val mac = c.getString(iMac)?.trim().orEmpty()
                                    if (mac.isEmpty()) continue
                                    val noteTxt = when {
                                        iNote >= 0 && !c.isNull(iNote) -> c.getString(iNote).orEmpty()
                                        iLabel >= 0 && !c.isNull(iLabel) -> c.getString(iLabel).orEmpty()
                                        else -> ""
                                    }
                                    val addedAt = if (iAdded >= 0 && !c.isNull(iAdded)) c.getLong(iAdded) else nowMs
                                    insertMuteWatchRowSync(v2Db, KIND_WHITELIST, mac, noteTxt, "", null, addedAt, "{}")
                                    importedMutes++
                                }
                            }
                        }
                        if (tableExists(rdb, "known_devices")) {
                            val hasAlias = runCatching {
                                rdb.rawQuery("PRAGMA table_info(known_devices)", null).use { ti ->
                                    var found = false
                                    while (ti.moveToNext()) {
                                        if (ti.getString(1).equals("alias", ignoreCase = true)) found = true
                                    }
                                    found
                                }
                            }.getOrDefault(false)
                            val sql = if (hasAlias) {
                                "SELECT mac, lastSeen, favorite, note, alias FROM known_devices WHERE favorite != 0 OR (note IS NOT NULL AND note != '') OR (alias IS NOT NULL AND alias != '')"
                            } else {
                                "SELECT mac, lastSeen, favorite, note, NULL AS alias FROM known_devices WHERE favorite != 0 OR (note IS NOT NULL AND note != '')"
                            }
                            rdb.rawQuery(sql, null).use { c ->
                                while (c.moveToNext()) {
                                    val mac = c.getString(0)?.trim().orEmpty()
                                    if (mac.isEmpty()) continue
                                    val seenAt = if (!c.isNull(1)) c.getLong(1) else nowMs
                                    val fav = if (!c.isNull(2)) c.getInt(2) != 0 else false
                                    val note = if (!c.isNull(3)) c.getString(3)?.trim().orEmpty() else ""
                                    val alias = if (!c.isNull(4)) c.getString(4)?.trim().orEmpty() else ""
                                    if (fav) {
                                        insertMuteWatchRowSync(v2Db, KIND_FAVORITE, mac, "", "", null, seenAt, "{}")
                                        importedMutes++
                                    }
                                    if (alias.isNotEmpty()) {
                                        insertMuteWatchRowSync(v2Db, KIND_ALIAS, mac, alias, "", null, seenAt, "{}")
                                        importedMutes++
                                    }
                                    if (note.isNotEmpty()) {
                                        insertMuteWatchRowSync(v2Db, KIND_NOTE, mac, note, "", null, seenAt, "{}")
                                        importedMutes++
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Migrate FalseAlerts SharedPreferences -> entity_mutes_watches
            val faKey = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.PREFIX_FALSE_ALERTS + "entries"
            val faRaw = sigPrefs.getString(faKey, null)
                ?: org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.readLegacyString(app, "false_alerts", "entries")
            if (!faRaw.isNullOrBlank()) {
                runCatching {
                    val listType = object : TypeToken<List<FalseAlerts.Entry>>() {}.type
                    val parsed: List<FalseAlerts.Entry> = gson.fromJson(faRaw, listType) ?: emptyList()
                    for (entry in parsed) {
                        val mac = entry.match.mac.trim()
                        if (mac.isEmpty()) continue
                        val normalizedMatch = entry.match.copy(
                            category = normalizeAgencyCodeV2(entry.match.category)
                        )
                        val normalizedEntry = entry.copy(match = normalizedMatch)
                        insertMuteWatchRowSync(
                            v2Db,
                            KIND_FALSE_ALERT,
                            mac,
                            normalizedEntry.note,
                            normalizedMatch.category,
                            null,
                            normalizedMatch.timestamp.takeIf { it > 0L } ?: nowMs,
                            gson.toJson(normalizedEntry)
                        )
                        importedMutes++
                    }
                    sigPrefs.edit().remove(faKey).apply()
                    org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.purgeLegacyKeys(app, "false_alerts", listOf("entries"))
                }
            }

            writeSchemaMeta(v2Db, "migrated_from_v1", "1", nowMs)
            writeSchemaMeta(v2Db, "db_schema_v2", "$DB_SCHEMA_VERSION", nowMs)
            v2Db.setTransactionSuccessful()
        } finally {
            v2Db.endTransaction()
        }
        runCatching { v2Db.version = DB_SCHEMA_VERSION }

        deleteLegacyV1Artifacts(app)
        lastMigrationSummary = "entities=$importedEntities sightings=$importedSightings reports=$importedReports mutes=$importedMutes"
    }

    @JvmOverloads
    fun deleteLegacyV1Artifacts(context: Context, forceAll: Boolean = false) {
        val app = context.applicationContext ?: context
        val preserveKokohoV1ForEpistemic = !forceAll && hasPendingEpistemicRebuildDetections(app)
        for (name in LEGACY_DB_NAMES) {
            if (name == "kokoho.db" && preserveKokohoV1ForEpistemic) continue
            val base = app.getDatabasePath(name)
            runCatching { SQLiteDatabase.deleteDatabase(base) }
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                val f = File(base.absolutePath + suffix)
                if (f.exists()) runCatching { f.delete() }
            }
        }
        for (suffix in listOf("", ".tmp")) {
            val wf = File(app.filesDir, LEGACY_WITNESS_FILE + suffix)
            if (wf.exists()) runCatching { wf.delete() }
        }
    }

    private fun canonicalizeWitnessReport(context: Context, raw: WitnessReportRecord): WitnessReportRecord {
        val normTarget = KokohoSignatures.normalizeEntityId(raw.targetKey)
        val kind = normalizeReportKindV2(raw.reportKind)
        val normAgency = normalizeAgencyCodeV2(raw.agencyCode)
        val spilled = KokohoSignatures.spillWitnessReportPhotosForV2(context, raw)
        return spilled.copy(
            targetKey = normTarget,
            reportKind = kind,
            agencyCode = normAgency,
            status = spilled.status.ifBlank { "APPROVED" }
        )
    }

    private fun insertReportRowSync(v2Db: SQLiteDatabase, r: WitnessReportRecord) {
        val cv = ContentValues(10).apply {
            put("target_key", r.targetKey)
            if (!r.entityUuid.isNullOrBlank()) put("entity_uuid", r.entityUuid) else putNull("entity_uuid")
            put("report_kind", normalizeReportKindV2(r.reportKind))
            put("agency_code", normalizeAgencyCodeV2(r.agencyCode))
            put("subject_kind", r.subjectKind.ifBlank { "AGENT" })
            put("status", r.status.ifBlank { "APPROVED" })
            if (r.lat != null && r.lat.isFinite()) put("lat", r.lat) else putNull("lat")
            if (r.lon != null && r.lon.isFinite()) put("lon", r.lon) else putNull("lon")
            put("updated_at_ms", r.updatedAtMs)
            put("payload_json", gson.toJson(r))
        }
        v2Db.insertWithOnConflict("user_reports", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertMuteWatchRowSync(
        v2Db: SQLiteDatabase,
        kind: String,
        itemKey: String,
        label: String,
        category: String,
        expiresAtMs: Long?,
        updatedAtMs: Long,
        payloadJson: String
    ) {
        val cv = ContentValues(7).apply {
            put("kind", kind)
            put("item_key", itemKey)
            put("label", label)
            put("category", category)
            if (expiresAtMs != null) put("expires_at_ms", expiresAtMs) else putNull("expires_at_ms")
            put("updated_at_ms", updatedAtMs)
            put("payload_json", payloadJson)
        }
        v2Db.insertWithOnConflict("entity_mutes_watches", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun clearUserPrefsCachesInMemory() {
        whitelistMap.clear()
        whitelistState.value = emptyList()
        aliasMap.clear()
        noteMap.clear()
        favoriteSet.clear()
        falseAlertMap.clear()
        cachesHydratedForGen = -1L
    }

    private fun hydrateUserPrefsTables(v2Db: SQLiteDatabase) {
        whitelistMap.clear()
        aliasMap.clear()
        noteMap.clear()
        favoriteSet.clear()
        falseAlertMap.clear()
        runCatching {
            v2Db.rawQuery(
                "SELECT kind, item_key, label, category, updated_at_ms, payload_json FROM entity_mutes_watches ORDER BY updated_at_ms DESC",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val kind = c.getString(0) ?: continue
                    val key = c.getString(1) ?: continue
                    val label = c.getString(2).orEmpty()
                    val updatedAt = c.getLong(4)
                    val payload = c.getString(5).orEmpty()
                    when (kind) {
                        KIND_WHITELIST -> whitelistMap[key] = WhitelistEntity(mac = key, note = label)
                        KIND_ALIAS -> if (label.isNotEmpty()) aliasMap[key] = label
                        KIND_NOTE -> if (label.isNotEmpty()) noteMap[key] = label
                        KIND_FAVORITE -> favoriteSet.add(key)
                        KIND_FALSE_ALERT -> {
                            runCatching { gson.fromJson(payload, FalseAlerts.Entry::class.java) }
                                .getOrNull()
                                ?.let { falseAlertMap[key] = it }
                        }
                    }
                }
            }
        }
        publishWhitelistState()
    }

    private fun publishWhitelistState() {
        whitelistState.value = whitelistMap.values.sortedBy { it.mac }
    }

    private fun runDbWrite(synchronous: Boolean = isSynchronousEnv(), block: () -> Unit) {
        if (synchronous) {
            block()
        } else {
            ioExecutor.execute(block)
        }
    }

    // ---- One-time startup deduplication of `entities` (15 min & 500 m canonical hardware facet overlap) ----

    private const val DEDUP_META_KEY = "dedup_entities_v1"
    private const val DEDUP_WINDOW_MS = 15 * 60_000L
    private const val DEDUP_MAX_DIST_M = 500.0

    private data class EntityDedupRow(
        val uuid: String,
        val agencyCode: String,
        val label: String,
        val posture: String,
        val classConf: Int,
        val spatialConf: Int,
        val estDistM: Int,
        val baseRadiusM: Int,
        val summary: String,
        val firstSeenMs: Long,
        val updatedAtMs: Long,
        val lat: Double?,
        val lon: Double?,
        val isApprox: Int,
        val isPinpointed: Int,
        val isAircraft: Int,
        val isHelicopter: Int,
        val isCircling: Int,
        val isDrone: Int,
        val altFt: Int?,
        val hardwareId: String?,
        val sightingCount: Int,
        val capabilitiesJson: String,
        val evidenceJson: String,
        val derivedCardJson: String?,
        val activePlate: String?,
        val priorPlatesJson: String,
        val whatCode: String?,
        val operationId: String?,
        val hasSceneCorroboration: Int,
        val spatialResolution: String,
        val threatLevel: Int,
        val canonKeys: Set<String>
    )

    private fun extractHardwareDedupKeys(hwId: String?, evidenceJson: String): Set<String> {
        val rawFacets = ArrayList<String>()
        if (!hwId.isNullOrBlank()) rawFacets += KokohoSignatures.canonicalFacetKey(hwId)
        if (evidenceJson.isNotBlank()) {
            runCatching {
                val arr = JSONArray(evidenceJson)
                for (i in 0 until arr.length()) {
                    val fk = arr.optJSONObject(i)?.optString("facetKey", "")?.trim().orEmpty()
                    if (fk.isNotEmpty()) rawFacets += KokohoSignatures.canonicalFacetKey(fk)
                }
            }
        }
        return KokohoPostureEngine.canonicalUnificationKeys(rawFacets, hwId)
            .filter { k ->
                k.startsWith("hw:mac:") ||
                    k.startsWith("hw:kit:") ||
                    k.startsWith("kitmac:") ||
                    k.startsWith("uas:mac:") ||
                    k.startsWith("uas:id:")
            }
            .toSet()
    }

    private fun mergeJsonStringArray(a: String, b: String): String {
        val merged = LinkedHashSet<String>()
        for (raw in listOf(a, b)) {
            if (raw.isBlank()) continue
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { merged += it }
                }
            }
        }
        return JSONArray().apply { merged.forEach { put(it) } }.toString()
    }

    private fun mergeEvidenceJson(a: String, b: String): String {
        val byFacet = LinkedHashMap<String, JSONObject>()
        for (raw in listOf(a, b)) {
            if (raw.isBlank()) continue
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val fk = KokohoSignatures.canonicalFacetKey(obj.optString("facetKey", ""))
                    if (fk.isNotEmpty()) obj.put("facetKey", fk)
                    val key = fk.ifEmpty { "${obj.optString("kind")}|${obj.optString("detail")}" }.lowercase(Locale.US)
                    val prev = byFacet[key]
                    if (prev == null || obj.optLong("lastSeenMs", 0L) >= prev.optLong("lastSeenMs", 0L)) {
                        byFacet[key] = obj
                    }
                }
            }
        }
        return JSONArray().apply { byFacet.values.forEach { put(it) } }.toString()
    }

    private fun deduplicateEntitiesTableIfNeeded(v2Db: SQLiteDatabase) {
        if (readSchemaMeta(v2Db, DEDUP_META_KEY) == "1") return
        runCatching {
            deduplicateEntitiesTable(v2Db)
            writeSchemaMeta(v2Db, DEDUP_META_KEY, "1", System.currentTimeMillis())
        }
    }

    internal fun deduplicateEntitiesTable(v2Db: SQLiteDatabase): Int {
        val rows = ArrayList<EntityDedupRow>()
        v2Db.rawQuery(
            "SELECT uuid, agency_code, label, posture, class_conf, spatial_conf, est_dist_m, base_radius_m, summary, " +
                "first_seen_ms, updated_at_ms, lat, lon, is_approx, is_pinpointed, is_aircraft, is_helicopter, is_circling, " +
                "is_drone, alt_ft, hardware_id, sighting_count, capabilities_json, evidence_json, derived_card_json, " +
                "active_plate, prior_plates_json, what_code, operation_id, has_scene_corroboration, spatial_resolution, threat_level " +
                "FROM entities ORDER BY updated_at_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val uuid = c.getString(0) ?: continue
                val hwId = if (c.isNull(20)) null else c.getString(20)
                val evJson = if (c.isNull(23)) "[]" else (c.getString(23) ?: "[]")
                rows += EntityDedupRow(
                    uuid = uuid,
                    agencyCode = c.getString(1) ?: "UNKNOWN",
                    label = c.getString(2) ?: "",
                    posture = c.getString(3) ?: "YELLOW",
                    classConf = c.getInt(4),
                    spatialConf = c.getInt(5),
                    estDistM = c.getInt(6),
                    baseRadiusM = c.getInt(7),
                    summary = c.getString(8) ?: "",
                    firstSeenMs = c.getLong(9),
                    updatedAtMs = c.getLong(10),
                    lat = if (c.isNull(11)) null else c.getDouble(11),
                    lon = if (c.isNull(12)) null else c.getDouble(12),
                    isApprox = c.getInt(13),
                    isPinpointed = c.getInt(14),
                    isAircraft = c.getInt(15),
                    isHelicopter = c.getInt(16),
                    isCircling = c.getInt(17),
                    isDrone = c.getInt(18),
                    altFt = if (c.isNull(19)) null else c.getInt(19),
                    hardwareId = hwId,
                    sightingCount = c.getInt(21).coerceAtLeast(1),
                    capabilitiesJson = if (c.isNull(22)) "[]" else (c.getString(22) ?: "[]"),
                    evidenceJson = evJson,
                    derivedCardJson = if (c.isNull(24)) null else c.getString(24),
                    activePlate = if (c.isNull(25)) null else c.getString(25),
                    priorPlatesJson = if (c.isNull(26)) "[]" else (c.getString(26) ?: "[]"),
                    whatCode = if (c.isNull(27)) null else c.getString(27),
                    operationId = if (c.isNull(28)) null else c.getString(28),
                    hasSceneCorroboration = c.getInt(29),
                    spatialResolution = if (c.isNull(30)) SpatialResolution.OBSERVER_RING.name else SpatialResolution.fromWire(c.getString(30)).name,
                    threatLevel = if (c.isNull(31)) 1 else c.getInt(31).coerceIn(1, 5),
                    canonKeys = extractHardwareDedupKeys(hwId, evJson)
                )
            }
        }
        if (rows.size < 2) return 0

        val kept = ArrayList<EntityDedupRow>(rows.size)
        val mergedUuidsToUpdate = LinkedHashMap<String, EntityDedupRow>()
        val duplicateUuidsToDelete = ArrayList<String>()

        for (row in rows) {
            if (row.canonKeys.isEmpty()) {
                kept += row
                continue
            }
            val matchIdx = kept.indexOfFirst { ex ->
                ex.canonKeys.isNotEmpty() &&
                    ex.canonKeys.any { it in row.canonKeys } &&
                    kotlin.math.abs(ex.updatedAtMs - row.updatedAtMs) <= DEDUP_WINDOW_MS &&
                    (ex.lat == null || ex.lon == null || row.lat == null || row.lon == null ||
                        KokohoPostureEngine.haversineMeters(ex.lat, ex.lon, row.lat, row.lon) <= DEDUP_MAX_DIST_M)
            }
            if (matchIdx < 0) {
                kept += row
                continue
            }
            val ex = kept[matchIdx]
            val winner = if (ex.derivedCardJson == null && row.derivedCardJson != null) row else ex
            val loser = if (winner === ex) row else ex
            val resA = SpatialResolution.fromWire(winner.spatialResolution)
            val resB = SpatialResolution.fromWire(loser.spatialResolution)
            val bestRes = if (resA.ordinal >= resB.ordinal) resA else resB
            val merged = winner.copy(
                firstSeenMs = kotlin.math.min(winner.firstSeenMs, loser.firstSeenMs),
                updatedAtMs = kotlin.math.max(winner.updatedAtMs, loser.updatedAtMs),
                sightingCount = kotlin.math.max(winner.sightingCount, loser.sightingCount),
                capabilitiesJson = mergeJsonStringArray(winner.capabilitiesJson, loser.capabilitiesJson),
                evidenceJson = mergeEvidenceJson(winner.evidenceJson, loser.evidenceJson),
                derivedCardJson = winner.derivedCardJson ?: loser.derivedCardJson,
                activePlate = winner.activePlate?.takeIf { it.isNotBlank() } ?: loser.activePlate?.takeIf { it.isNotBlank() },
                priorPlatesJson = mergeJsonStringArray(winner.priorPlatesJson, loser.priorPlatesJson),
                hasSceneCorroboration = kotlin.math.max(winner.hasSceneCorroboration, loser.hasSceneCorroboration),
                spatialResolution = bestRes.name,
                isApprox = if (bestRes != SpatialResolution.OBSERVER_RING) 1 else 0,
                isPinpointed = if (bestRes == SpatialResolution.PINPOINT) 1 else 0,
                threatLevel = kotlin.math.max(winner.threatLevel, loser.threatLevel).coerceIn(1, 5),
                canonKeys = winner.canonKeys + loser.canonKeys
            )
            kept[matchIdx] = merged
            mergedUuidsToUpdate[merged.uuid] = merged
            duplicateUuidsToDelete += loser.uuid
        }

        if (duplicateUuidsToDelete.isEmpty()) return 0

        v2Db.beginTransaction()
        try {
            for (u in mergedUuidsToUpdate.values) {
                val cv = ContentValues().apply {
                    put("first_seen_ms", u.firstSeenMs)
                    put("updated_at_ms", u.updatedAtMs)
                    put("sighting_count", u.sightingCount)
                    put("capabilities_json", u.capabilitiesJson)
                    put("evidence_json", u.evidenceJson)
                    if (u.derivedCardJson != null) put("derived_card_json", u.derivedCardJson)
                    if (u.activePlate != null) put("active_plate", u.activePlate)
                    put("prior_plates_json", u.priorPlatesJson)
                    put("has_scene_corroboration", u.hasSceneCorroboration)
                    put("spatial_resolution", u.spatialResolution)
                    put("is_approx", u.isApprox)
                    put("is_pinpointed", u.isPinpointed)
                    put("threat_level", u.threatLevel)
                }
                v2Db.update("entities", cv, "uuid = ?", arrayOf(u.uuid))
            }
            for (chunk in duplicateUuidsToDelete.chunked(200)) {
                val ph = chunk.joinToString(",") { "?" }
                v2Db.execSQL("DELETE FROM entities WHERE uuid IN ($ph)", chunk.toTypedArray())
            }
            v2Db.setTransactionSuccessful()
        } finally {
            v2Db.endTransaction()
        }
        return duplicateUuidsToDelete.size
    }

    // ---- Stationary Clutter Table (`stationary_clutter`) for FixedRouter Hydration ----

    const val STATIONARY_CLUTTER_TTL_MS = 7L * 24L * 3_600_000L
    const val MAX_STATIONARY_CLUTTER_ROWS = 5_000

    fun recordStationaryClutter(
        context: Context,
        mac: String,
        lat: Double,
        lon: Double,
        nowMs: Long = System.currentTimeMillis(),
        incrementSession: Boolean = true,
        synchronous: Boolean = isSynchronousEnv()
    ) {
        val cleanMac = KokohoSignatures.normalizeMac(mac)
        if (cleanMac.length != 17 || !lat.isFinite() || !lon.isFinite()) return
        val app = context.applicationContext ?: context
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            runCatching {
                var prevSessions = 0
                var minLat = lat
                var maxLat = lat
                var minLon = lon
                var maxLon = lon
                var firstSeen = nowMs
                var lastSeen = nowMs
                opened.rawQuery(
                    "SELECT session_count, min_lat, max_lat, min_lon, max_lon, first_seen_ms, last_seen_ms FROM stationary_clutter WHERE mac_key = ?",
                    arrayOf(cleanMac)
                ).use { c ->
                    if (c.moveToFirst()) {
                        prevSessions = c.getInt(0)
                        minLat = kotlin.math.min(c.getDouble(1), lat)
                        maxLat = kotlin.math.max(c.getDouble(2), lat)
                        minLon = kotlin.math.min(c.getDouble(3), lon)
                        maxLon = kotlin.math.max(c.getDouble(4), lon)
                        firstSeen = kotlin.math.min(c.getLong(5), nowMs)
                        lastSeen = c.getLong(6)
                    }
                }
                val nextSessions = when {
                    prevSessions == 0 -> 1
                    incrementSession && (nowMs - lastSeen >= 15 * 60_000L || prevSessions < org.tucsoncommunity.kokoho.detect.FixedRouter.MIN_SESSIONS) -> prevSessions + 1
                    else -> prevSessions
                }
                val cv = ContentValues(8).apply {
                    put("mac_key", cleanMac)
                    put("session_count", nextSessions)
                    put("min_lat", minLat)
                    put("max_lat", maxLat)
                    put("min_lon", minLon)
                    put("max_lon", maxLon)
                    put("first_seen_ms", firstSeen)
                    put("last_seen_ms", kotlin.math.max(lastSeen, nowMs))
                }
                opened.insertWithOnConflict("stationary_clutter", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                pruneStationaryClutterSync(opened, nowMs)
            }
        }
    }

    private fun pruneStationaryClutterSync(opened: SQLiteDatabase, nowMs: Long) {
        val cutoff = nowMs - STATIONARY_CLUTTER_TTL_MS
        opened.execSQL("DELETE FROM stationary_clutter WHERE last_seen_ms < ?", arrayOf(cutoff))
        opened.execSQL(
            """
            DELETE FROM stationary_clutter
            WHERE mac_key NOT IN (
                SELECT mac_key FROM stationary_clutter ORDER BY last_seen_ms DESC LIMIT $MAX_STATIONARY_CLUTTER_ROWS
            )
            """.trimIndent()
        )
    }

    /**
     * Loads familiar stationary routers/printers (`session_count >= FixedRouter.MIN_SESSIONS`, within 7-day TTL)
     * from `kokoho_v2.db` (`stationary_clutter`) and hydrates [org.tucsoncommunity.kokoho.detect.FixedRouter].
     */
    fun hydrateFixedRouter(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val opened = getDatabase(context) ?: return 0
        val cutoff = nowMs - STATIONARY_CLUTTER_TTL_MS
        val macs = ArrayList<String>()
        val spots = ArrayList<Spot>()
        runCatching {
            pruneStationaryClutterSync(opened, nowMs)
            opened.rawQuery(
                "SELECT mac_key, min_lat, max_lat, min_lon, max_lon FROM stationary_clutter " +
                    "WHERE session_count >= ? AND last_seen_ms >= ? ORDER BY last_seen_ms DESC LIMIT $MAX_STATIONARY_CLUTTER_ROWS",
                arrayOf(org.tucsoncommunity.kokoho.detect.FixedRouter.MIN_SESSIONS.toString(), cutoff.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val mac = c.getString(0) ?: continue
                    val minLat = c.getDouble(1)
                    val maxLat = c.getDouble(2)
                    val minLon = c.getDouble(3)
                    val maxLon = c.getDouble(4)
                    macs += mac
                    spots += Spot(
                        mac = mac,
                        lat = (minLat + maxLat) / 2.0,
                        lon = (minLon + maxLon) / 2.0,
                        minLat = minLat,
                        minLon = minLon,
                        maxLat = maxLat,
                        maxLon = maxLon
                    )
                }
            }
        }
        org.tucsoncommunity.kokoho.detect.FixedRouter.load(macs, spots)
        return macs.size
    }

    // ---- User Reports (`user_reports`) ----

    fun loadAllUserReports(context: Context): List<WitnessReportRecord> {
        val opened = getDatabase(context) ?: return emptyList()
        val out = ArrayList<WitnessReportRecord>()
        runCatching {
            opened.rawQuery("SELECT payload_json, report_kind, agency_code, status, updated_at_ms FROM user_reports ORDER BY updated_at_ms DESC", null).use { c ->
                while (c.moveToNext()) {
                    val rawJson = c.getString(0) ?: continue
                    val parsed = runCatching { gson.fromJson(rawJson, WitnessReportRecord::class.java) }.getOrNull() ?: continue
                    out += parsed.copy(
                        reportKind = normalizeReportKindV2(c.getString(1) ?: parsed.reportKind),
                        agencyCode = normalizeAgencyCodeV2(c.getString(2) ?: parsed.agencyCode),
                        status = (c.getString(3) ?: parsed.status).ifBlank { "APPROVED" },
                        updatedAtMs = c.getLong(4).takeIf { it > 0L } ?: parsed.updatedAtMs
                    )
                }
            }
        }
        return out
    }

    fun replaceAllUserReports(context: Context, reports: Collection<WitnessReportRecord>, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        val normalized = reports.map { canonicalizeWitnessReport(app, it) }
        runDbWrite(synchronous) {
            synchronized(this@KokohoDatabaseV2) {
                val opened = getDatabase(app) ?: return@runDbWrite
                if (!opened.isOpen) return@runDbWrite
                opened.beginTransaction()
                try {
                    opened.execSQL("DELETE FROM user_reports")
                    for (r in normalized) {
                        insertReportRowSync(opened, r)
                    }
                    opened.setTransactionSuccessful()
                } finally {
                    if (opened.isOpen && opened.inTransaction()) {
                        opened.endTransaction()
                    }
                }
            }
        }
    }

    fun upsertUserReport(context: Context, report: WitnessReportRecord, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        val normalized = canonicalizeWitnessReport(app, report)
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            insertReportRowSync(opened, normalized)
        }
    }

    // ---- Whitelist / Aliases / Notes / Favorites / False Alerts (`entity_mutes_watches`) ----

    fun whitelistFlow(context: Context): Flow<List<WhitelistEntity>> {
        getDatabase(context)
        return whitelistState.asStateFlow()
    }

    fun getWhitelistEntries(context: Context): List<WhitelistEntity> {
        getDatabase(context)
        return whitelistState.value
    }

    fun getWhitelistEntry(context: Context, mac: String): WhitelistEntity? {
        getDatabase(context)
        return whitelistMap[mac]
    }

    fun isWhitelistedInTable(mac: String): Boolean = whitelistMap.containsKey(mac)

    fun addWhitelist(context: Context, entry: WhitelistEntity, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        whitelistMap[entry.mac] = entry
        publishWhitelistState()
        val nowMs = System.currentTimeMillis()
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            insertMuteWatchRowSync(opened, KIND_WHITELIST, entry.mac, entry.note, "", null, nowMs, "{}")
        }
    }

    fun removeWhitelist(context: Context, mac: String, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        whitelistMap.remove(mac)
        publishWhitelistState()
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            opened.execSQL("DELETE FROM entity_mutes_watches WHERE kind = ? AND item_key = ?", arrayOf(KIND_WHITELIST, mac))
        }
    }

    fun getAliases(context: Context): Map<String, String> {
        getDatabase(context)
        return HashMap(aliasMap)
    }

    fun setAlias(context: Context, mac: String, alias: String?, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        val clean = alias?.trim()?.take(64)?.ifEmpty { null }
        val nowMs = System.currentTimeMillis()
        if (clean != null) aliasMap[mac] = clean else aliasMap.remove(mac)
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            if (clean != null) {
                insertMuteWatchRowSync(opened, KIND_ALIAS, mac, clean, "", null, nowMs, "{}")
            } else {
                opened.execSQL("DELETE FROM entity_mutes_watches WHERE kind = ? AND item_key = ?", arrayOf(KIND_ALIAS, mac))
            }
        }
    }

    fun getNote(context: Context, mac: String): String? {
        getDatabase(context)
        return noteMap[mac]
    }

    fun setNote(context: Context, mac: String, note: String?, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        val clean = note?.trim()?.take(1000)?.ifEmpty { null }
        val nowMs = System.currentTimeMillis()
        if (clean != null) noteMap[mac] = clean else noteMap.remove(mac)
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            if (clean != null) {
                insertMuteWatchRowSync(opened, KIND_NOTE, mac, clean, "", null, nowMs, "{}")
            } else {
                opened.execSQL("DELETE FROM entity_mutes_watches WHERE kind = ? AND item_key = ?", arrayOf(KIND_NOTE, mac))
            }
        }
    }

    fun getFavorites(context: Context): Set<String> {
        getDatabase(context)
        return HashSet(favoriteSet)
    }

    fun setFavorite(context: Context, mac: String, favorite: Boolean, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        val nowMs = System.currentTimeMillis()
        if (favorite) favoriteSet.add(mac) else favoriteSet.remove(mac)
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            if (favorite) {
                insertMuteWatchRowSync(opened, KIND_FAVORITE, mac, "", "", null, nowMs, "{}")
            } else {
                opened.execSQL("DELETE FROM entity_mutes_watches WHERE kind = ? AND item_key = ?", arrayOf(KIND_FAVORITE, mac))
            }
        }
    }

    fun getFalseAlerts(context: Context): List<FalseAlerts.Entry> {
        getDatabase(context)
        return falseAlertMap.values.sortedByDescending { it.match.timestamp }
    }

    fun replaceFalseAlerts(context: Context, list: List<FalseAlerts.Entry>, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        getDatabase(app)
        falseAlertMap.clear()
        for (e in list) {
            falseAlertMap[e.match.mac] = e
        }
        val nowMs = System.currentTimeMillis()
        runDbWrite(synchronous) {
            val opened = getDatabase(app) ?: return@runDbWrite
            opened.beginTransaction()
            try {
                opened.execSQL("DELETE FROM entity_mutes_watches WHERE kind = ?", arrayOf(KIND_FALSE_ALERT))
                for (e in list) {
                    insertMuteWatchRowSync(
                        opened,
                        KIND_FALSE_ALERT,
                        e.match.mac,
                        e.note,
                        e.match.category,
                        null,
                        e.match.timestamp.takeIf { it > 0L } ?: nowMs,
                        gson.toJson(e)
                    )
                }
                opened.setTransactionSuccessful()
            } finally {
                opened.endTransaction()
            }
        }
    }

    // ---- Intentional Detection Log Projection (`Utilities -> Logs & Archive`) ----

    fun intentionalDetectionRows(context: Context, sinceMs: Long = 0L): List<DetectionEntity> {
        val app = context.applicationContext ?: context
        getDatabase(app)
        val byKey = LinkedHashMap<String, DetectionEntity>()

        val liveSnap = runCatching { KokohoPostureEngine.evaluate(app) }.getOrNull()
        val combinedEntities = ArrayList<EvaluatedThreat>()
        liveSnap?.activeThreats?.let { combinedEntities.addAll(it) }
        combinedEntities.addAll(KokohoEntityLedger.allPersisted(app))

        for (t in combinedEntities.sortedByDescending { it.updatedAtMs }) {
            if (t.updatedAtMs < sinceMs) continue
            val normId = t.uuid.uppercase(Locale.US)
            if (byKey.containsKey(normId)) continue
            val customLabel = KokohoSignatures.getCustomEntityLabel(app, t.uuid)
            val title = customLabel ?: t.friendlyLabel
            byKey[normId] = DetectionEntity(
                id = (t.uuid.hashCode().toLong() and 0x7FFFFFFFL) + 1L,
                mac = t.uuid,
                timestamp = t.updatedAtMs,
                rssi = -65,
                label = title,
                category = t.agency.id,
                confidence = t.combinedConfidence,
                evidence = "${t.combinedConfidence}% confidence · ${t.evidenceCount} ${if (t.evidenceCount == 1) "signal" else "signals"}" +
                    (t.recurrenceSummary.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                vendor = t.agency.friendlyLabel,
                deviceName = t.whatCode ?: title,
                source = "KOKOHO",
                latitude = t.lat,
                longitude = t.lon
            )
        }

        for (wr in KokohoSignatures.getAllWitnessReports(app)) {
            if (!wr.isSighting) continue
            if (wr.updatedAtMs < sinceMs) continue
            val targetNorm = wr.targetKey.uppercase(Locale.US)
            val entityNorm = wr.entityUuid?.uppercase(Locale.US)
            if (byKey.containsKey(targetNorm) || (entityNorm != null && byKey.containsKey(entityNorm))) continue
            val ag = KokohoAgency.fromCode(wr.agencyCode) ?: KokohoAgency.UNKNOWN
            val label = listOfNotNull(
                ag.friendlyLabel,
                wr.subjectKind.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) },
                wr.plateNumber.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            byKey[targetNorm] = DetectionEntity(
                id = (wr.targetKey.hashCode().toLong() and 0x7FFFFFFFL) + 1_000_000L,
                mac = wr.entityUuid?.takeIf { it.isNotBlank() } ?: wr.targetKey,
                timestamp = wr.updatedAtMs,
                rssi = -60,
                label = label,
                category = ag.id,
                confidence = wr.confidencePct.coerceIn(1, 100),
                evidence = listOfNotNull(
                    "Sighting report (${wr.status})",
                    wr.notes.takeIf { it.isNotBlank() }
                ).joinToString(" · "),
                vendor = ag.friendlyLabel,
                deviceName = wr.subjectKind,
                source = "WITNESS",
                latitude = wr.lat,
                longitude = wr.lon
            )
        }

        return byKey.values.sortedByDescending { it.timestamp }
    }

    data class BackSyncObservation(
        val primaryFacet: String,
        val additionalFacets: List<String>,
        val lat: Double,
        val lon: Double,
        val signalDb: Double,
        val uncertaintyRadiusM: Double,
        val timestampMs: Long,
        val agencyCode: String,
        val label: String,
        val modality: String,
        val propagationClass: String
    )

    val BACK_SYNC_WINDOWS_MS: List<Long> = listOf(
        30L * 60_000L,
        60L * 60_000L,
        3L * 60L * 60_000L,
        6L * 60L * 60_000L
    )

    private fun isEphemeralTelemetryFacet(facetKey: String): Boolean {
        val low = facetKey.trim().lowercase(Locale.US)
        return low.startsWith("uas:alt_ft_agl:") ||
            low.startsWith("uas:alt_m_agl:") ||
            low.startsWith("uas:op:") ||
            low.startsWith("uas:hdg:") ||
            low.startsWith("air:alt_ft_msl:") ||
            low.startsWith("air:hdg:")
    }

    /**
     * Queries local `kokoho_v2.db` for non-ephemeral, upload-eligible observations/encounters in
     * `[nowMs - windowMs, nowMs]`, preserving each record's original device-assigned `timestampMs`
     * (never `System.currentTimeMillis()`) and excluding retail/bystander clutter and false positives.
     */
    fun queryBackSyncObservations(
        context: Context,
        windowMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        maxRows: Int = 250
    ): List<BackSyncObservation> {
        val app = context.applicationContext ?: context
        val database = getDatabase(app) ?: return emptyList()
        val cutoffMs = nowMs - windowMs.coerceAtLeast(60_000L)
        val milAllowed = KokohoSignatures.isMapMilitaryEnabled(app) && DeviceTrustManager.hasIntelligenceAccess(app)

        val stationaryClutterMacs = HashSet<String>()
        runCatching {
            database.rawQuery("SELECT mac_key FROM stationary_clutter", null).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
                        stationaryClutterMacs += it
                    }
                }
            }
        }

        val results = ArrayList<BackSyncObservation>()
        val seenKeys = HashSet<String>()

        fun isEligible(
            entityUuid: String,
            primaryFacet: String,
            additionalFacets: List<String>,
            lat: Double,
            lon: Double,
            timestampMs: Long,
            agencyCode: String,
            label: String,
            whatCode: String?
        ): Boolean {
            if (timestampMs < cutoffMs || timestampMs > nowMs) return false
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
            if (lat == 0.0 && lon == 0.0) return false
            if (primaryFacet.isBlank() || isEphemeralTelemetryFacet(primaryFacet)) return false
            val normAgency = normalizeAgencyCodeV2(agencyCode)
            if (!milAllowed && (normAgency == "MILITARY" || KokohoSignatures.isMilitaryOrPmcLabelOrCategory(normAgency, label))) {
                return false
            }
            val cleanKey = primaryFacet.removePrefix("hw:mac:").removePrefix("HW:MAC:").trim()
            if (cleanKey.uppercase(Locale.US) in stationaryClutterMacs) return false
            if (KokohoSignatures.isIgnoredInfrastructureOrRetail(cleanKey, label)) return false
            if (KokohoSignatures.isFlockCamera(cleanKey, label)) return false
            if (KokohoEntityLedger.isSuppressedFalsePositiveRow(
                    uuid = entityUuid,
                    hwRaw = primaryFacet,
                    summaryRaw = label,
                    extraText = additionalFacets.joinToString(" "),
                    forLedgerPersistence = false,
                    whatCode = whatCode
                )
            ) {
                return false
            }
            return true
        }

        fun modalityForFacet(facet: String): String {
            val low = facet.lowercase(Locale.US)
            return when {
                low.startsWith("adsb:") || low.startsWith("icao:") -> "ADSB"
                low.startsWith("uas:") -> "REMOTE_ID"
                low.startsWith("rf:") || low.startsWith("p25:") -> "RF_P25"
                low.startsWith("bt:") || low.startsWith("hw:kit:") -> "BLE"
                else -> "WIFI"
            }
        }

        fun propClassFor(facet: String, whatCode: String?): String {
            val low = facet.lowercase(Locale.US)
            val whatUp = whatCode?.trim()?.uppercase(Locale.US).orEmpty()
            return if (low.startsWith("adsb:") || low.startsWith("icao:") || low.startsWith("uas:") ||
                whatUp == "AIRCRAFT" || whatUp == "HELICOPTER" || whatUp == "FIXED_WING" || whatUp == "DRONE" || whatUp == "UAS"
            ) {
                "AIRBORNE"
            } else {
                "GROUND_DIRECT"
            }
        }

        // 1. Primary source: chronological location_sightings in [cutoffMs, nowMs]
        runCatching {
            database.rawQuery(
                "SELECT entity_uuid, facet_key, subject_key, lat, lon, uncertainty_m, seen_end_ms, peak_signal_db, what_code, agency_code, semantic_summary, co_present_facets_json " +
                    "FROM location_sightings WHERE seen_end_ms >= ? AND seen_end_ms <= ? ORDER BY seen_end_ms ASC LIMIT ?",
                arrayOf(cutoffMs.toString(), nowMs.toString(), (maxRows * 2).toString())
            ).use { c ->
                while (c.moveToNext() && results.size < maxRows) {
                    val entityUuid = c.getString(0)?.trim().orEmpty()
                    val rawFacet = c.getString(1)?.trim().orEmpty().ifBlank { c.getString(2)?.trim().orEmpty() }
                    val primaryFacet = KokohoSignatures.canonicalFacetKey(rawFacet)
                    val lat = c.getDouble(3)
                    val lon = c.getDouble(4)
                    val uncertaintyM = c.getDouble(5).takeIf { it.isFinite() && it > 0.0 } ?: 150.0
                    val tsMs = c.getLong(6)
                    val peakDb = if (c.isNull(7)) -65.0 else c.getInt(7).toDouble()
                    val whatCode = c.getString(8)?.trim()
                    val agencyCode = normalizeAgencyCodeV2(c.getString(9))
                    val label = c.getString(10)?.trim().orEmpty()
                    val coRaw = c.getString(11).orEmpty()
                    val additional = runCatching {
                        val arr = JSONArray(coRaw)
                        buildList {
                            for (i in 0 until arr.length()) {
                                val fk = KokohoSignatures.canonicalFacetKey(arr.optString(i))
                                if (fk.isNotEmpty() && fk != primaryFacet && !isEphemeralTelemetryFacet(fk)) {
                                    add(fk)
                                }
                            }
                        }.distinct()
                    }.getOrDefault(emptyList())

                    if (!isEligible(entityUuid, primaryFacet, additional, lat, lon, tsMs, agencyCode, label, whatCode)) {
                        continue
                    }
                    val dedupeKey = "$primaryFacet@${tsMs / 10_000L}"
                    if (!seenKeys.add(dedupeKey)) continue
                    results += BackSyncObservation(
                        primaryFacet = primaryFacet,
                        additionalFacets = additional,
                        lat = lat,
                        lon = lon,
                        signalDb = peakDb,
                        uncertaintyRadiusM = uncertaintyM,
                        timestampMs = tsMs,
                        agencyCode = agencyCode,
                        label = label.ifBlank { KokohoAgency.fromCode(agencyCode)?.friendlyLabel ?: agencyCode },
                        modality = modalityForFacet(primaryFacet),
                        propagationClass = propClassFor(primaryFacet, whatCode)
                    )
                }
            }
        }

        // 2. Secondary source: surfaced entities in [cutoffMs, nowMs] not already represented
        if (results.size < maxRows) {
            runCatching {
                database.rawQuery(
                    "SELECT uuid, agency_code, label, updated_at_ms, lat, lon, base_radius_m, hardware_id, evidence_json, what_code " +
                        "FROM entities WHERE updated_at_ms >= ? AND updated_at_ms <= ? AND lat IS NOT NULL AND lon IS NOT NULL ORDER BY updated_at_ms ASC LIMIT ?",
                    arrayOf(cutoffMs.toString(), nowMs.toString(), maxRows.toString())
                ).use { c ->
                    while (c.moveToNext() && results.size < maxRows) {
                        val uuid = c.getString(0)?.trim().orEmpty()
                        val agencyCode = normalizeAgencyCodeV2(c.getString(1))
                        val label = c.getString(2)?.trim().orEmpty()
                        val tsMs = c.getLong(3)
                        val lat = c.getDouble(4)
                        val lon = c.getDouble(5)
                        val radiusM = c.getInt(6).coerceAtLeast(15).toDouble()
                        val hwId = c.getString(7)?.trim().orEmpty()
                        val evJson = c.getString(8).orEmpty()
                        val whatCode = c.getString(9)?.trim()

                        val facetsFromEv = runCatching {
                            val arr = JSONArray(evJson)
                            buildList {
                                for (i in 0 until arr.length()) {
                                    val obj = arr.optJSONObject(i) ?: continue
                                    val fk = KokohoSignatures.canonicalFacetKey(obj.optString("facetKey"))
                                    if (fk.isNotEmpty() && !isEphemeralTelemetryFacet(fk)) add(fk)
                                }
                            }.distinct()
                        }.getOrDefault(emptyList())

                        val rawPrimary = facetsFromEv.firstOrNull()
                            ?: hwId.takeIf { it.isNotBlank() }?.let { KokohoSignatures.canonicalFacetKey(it) }
                            ?: ""
                        if (rawPrimary.isBlank()) continue
                        val additional = facetsFromEv.filter { it != rawPrimary }
                        if (!isEligible(uuid, rawPrimary, additional, lat, lon, tsMs, agencyCode, label, whatCode)) {
                            continue
                        }
                        val dedupeKey = "$rawPrimary@${tsMs / 10_000L}"
                        if (!seenKeys.add(dedupeKey)) continue
                        results += BackSyncObservation(
                            primaryFacet = rawPrimary,
                            additionalFacets = additional,
                            lat = lat,
                            lon = lon,
                            signalDb = -65.0,
                            uncertaintyRadiusM = radiusM,
                            timestampMs = tsMs,
                            agencyCode = agencyCode,
                            label = label.ifBlank { KokohoAgency.fromCode(agencyCode)?.friendlyLabel ?: agencyCode },
                            modality = modalityForFacet(rawPrimary),
                            propagationClass = propClassFor(rawPrimary, whatCode)
                        )
                    }
                }
            }
        }

        return results.sortedBy { it.timestampMs }
    }

    data class CaptureShotRecord(
        val shotId: String,
        val capturedAtMs: Long,
        val lat: Double?,
        val lon: Double?,
        val accuracyM: Float?,
        val azimuthDeg: Float?,
        val pitchDeg: Float?,
        val hfovDeg: Float?,
        val matchedEntityUuid: String?,
        val photoPath: String,
        val plateText: String = "",
        val plateConf: Float = 0f,
        val vehicleMake: String = "",
        val vehicleModel: String = "",
        val vehicleYear: String = "",
        val vehicleBodyType: String = "",
        val vehicleColor: String = "",
        val mmrConf: Float = 0f,
        val visualEmbeddingB64: String = "",
        val concurrentUuidsJson: String = "[]",
        val submittedReportKey: String = ""
    )

    fun saveCaptureShot(context: Context, rec: CaptureShotRecord) {
        val opened = getDatabase(context) ?: return
        runCatching {
            val cv = ContentValues().apply {
                put("shot_id", rec.shotId)
                put("captured_at_ms", rec.capturedAtMs)
                if (rec.lat != null) put("lat", rec.lat) else putNull("lat")
                if (rec.lon != null) put("lon", rec.lon) else putNull("lon")
                if (rec.accuracyM != null) put("accuracy_m", rec.accuracyM) else putNull("accuracy_m")
                if (rec.azimuthDeg != null) put("azimuth_deg", rec.azimuthDeg) else putNull("azimuth_deg")
                if (rec.pitchDeg != null) put("pitch_deg", rec.pitchDeg) else putNull("pitch_deg")
                if (rec.hfovDeg != null) put("hfov_deg", rec.hfovDeg) else putNull("hfov_deg")
                if (rec.matchedEntityUuid != null) put("matched_entity_uuid", rec.matchedEntityUuid) else putNull("matched_entity_uuid")
                put("photo_path", rec.photoPath)
                put("plate_text", rec.plateText)
                put("plate_conf", rec.plateConf)
                put("vehicle_make", rec.vehicleMake)
                put("vehicle_model", rec.vehicleModel)
                put("vehicle_year", rec.vehicleYear)
                put("vehicle_body_type", rec.vehicleBodyType)
                put("vehicle_color", rec.vehicleColor)
                put("mmr_conf", rec.mmrConf)
                put("visual_embedding_b64", rec.visualEmbeddingB64)
                put("concurrent_uuids_json", rec.concurrentUuidsJson)
                put("submitted_report_key", rec.submittedReportKey)
            }
            opened.insertWithOnConflict("capture_shots", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun recentCaptureShots(context: Context, limit: Int = 50): List<CaptureShotRecord> {
        val opened = getDatabase(context) ?: return emptyList()
        val out = ArrayList<CaptureShotRecord>()
        runCatching {
            opened.rawQuery(
                "SELECT shot_id, captured_at_ms, lat, lon, accuracy_m, azimuth_deg, pitch_deg, hfov_deg, " +
                    "matched_entity_uuid, photo_path, plate_text, plate_conf, vehicle_make, vehicle_model, " +
                    "vehicle_year, vehicle_body_type, vehicle_color, mmr_conf, visual_embedding_b64, " +
                    "concurrent_uuids_json, submitted_report_key FROM capture_shots ORDER BY captured_at_ms DESC LIMIT ?",
                arrayOf(limit.coerceIn(1, 500).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out += CaptureShotRecord(
                        shotId = c.getString(0),
                        capturedAtMs = c.getLong(1),
                        lat = if (c.isNull(2)) null else c.getDouble(2),
                        lon = if (c.isNull(3)) null else c.getDouble(3),
                        accuracyM = if (c.isNull(4)) null else c.getFloat(4),
                        azimuthDeg = if (c.isNull(5)) null else c.getFloat(5),
                        pitchDeg = if (c.isNull(6)) null else c.getFloat(6),
                        hfovDeg = if (c.isNull(7)) null else c.getFloat(7),
                        matchedEntityUuid = if (c.isNull(8)) null else c.getString(8),
                        photoPath = c.getString(9),
                        plateText = c.getString(10).orEmpty(),
                        plateConf = c.getFloat(11),
                        vehicleMake = c.getString(12).orEmpty(),
                        vehicleModel = c.getString(13).orEmpty(),
                        vehicleYear = c.getString(14).orEmpty(),
                        vehicleBodyType = c.getString(15).orEmpty(),
                        vehicleColor = c.getString(16).orEmpty(),
                        mmrConf = c.getFloat(17),
                        visualEmbeddingB64 = c.getString(18).orEmpty(),
                        concurrentUuidsJson = c.getString(19).orEmpty(),
                        submittedReportKey = c.getString(20).orEmpty()
                    )
                }
            }
        }
        return out
    }

    fun findSimilarCaptureShots(
        context: Context,
        queryEmbedding: FloatArray,
        minCosine: Float = 0.78f,
        limit: Int = 3
    ): List<Pair<CaptureShotRecord, Float>> {
        if (queryEmbedding.isEmpty()) return emptyList()
        val recent = recentCaptureShots(context, limit = 150)
        val matches = ArrayList<Pair<CaptureShotRecord, Float>>()
        for (shot in recent) {
            val emb = CaptureCvAnalyzer.decodeEmbeddingBase64(shot.visualEmbeddingB64) ?: continue
            val sim = CaptureCvAnalyzer.cosineSimilarity(queryEmbedding, emb)
            if (sim >= minCosine) {
                matches += shot to sim
            }
        }
        return matches.sortedByDescending { it.second }.take(limit)
    }

    // ---- Absolute Confirmation Lookup & Retroactive Propagation ----

    fun findEntityFacetsInDb(context: Context, entityUuids: Collection<String>): List<String> {
        val normIds = entityUuids
            .map { KokohoSignatures.normalizeEntityId(it).lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (normIds.isEmpty()) return emptyList()
        val opened = getDatabase(context) ?: return emptyList()
        val out = LinkedHashSet<String>()
        runCatching {
            val ph = normIds.joinToString(",") { "?" }
            val args = normIds.toTypedArray()
            opened.rawQuery(
                "SELECT hardware_id, evidence_json FROM entities WHERE LOWER(uuid) IN ($ph)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    if (!c.isNull(0)) {
                        c.getString(0)?.trim()?.takeIf { it.isNotEmpty() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                            ?.let { out += it }
                    }
                    val evRaw = if (c.isNull(1)) "" else c.getString(1).orEmpty()
                    if (evRaw.isNotBlank()) {
                        runCatching {
                            val arr = JSONArray(evRaw)
                            for (i in 0 until arr.length()) {
                                val fk = arr.optJSONObject(i)?.optString("facetKey").orEmpty().trim()
                                if (fk.isNotEmpty() && !KokohoWitnessStore.isAmbientTpmsKey(fk)) out += fk
                            }
                        }
                    }
                }
            }
            opened.rawQuery(
                "SELECT facet_key, co_present_facets_json FROM location_sightings WHERE LOWER(entity_uuid) IN ($ph)",
                args
            ).use { c ->
                while (c.moveToNext()) {
                    if (!c.isNull(0)) {
                        c.getString(0)?.trim()?.takeIf { it.isNotEmpty() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                            ?.let { out += it }
                    }
                    val coRaw = if (c.isNull(1)) "" else c.getString(1).orEmpty()
                    if (coRaw.isNotBlank()) {
                        runCatching {
                            val arr = JSONArray(coRaw)
                            for (i in 0 until arr.length()) {
                                val fk = arr.optString(i).trim()
                                if (fk.isNotEmpty() && !KokohoWitnessStore.isAmbientTpmsKey(fk)) out += fk
                            }
                        }
                    }
                }
            }
        }
        return out.toList()
    }

    fun lookupConfirmedAgencyFromDb(
        context: Context,
        facetKeys: Collection<String>,
        entityUuid: String? = null,
        facetConfirmedInStore: Boolean = false
    ): String? {
        if (KokohoWitnessStore.isFacetExonerated(null, facetKeys, null, entityUuid)) {
            return null
        }
        val opened = getDatabase(context) ?: return null
        val upperFacets = facetKeys
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() && !KokohoWitnessStore.isAmbientTpmsKey(it) }
            .distinct()
        return runCatching {
            if (facetConfirmedInStore && upperFacets.isNotEmpty()) {
                val ph = upperFacets.joinToString(",") { "?" }
                opened.rawQuery(
                    "SELECT agency_hint FROM evidence_catalog WHERE UPPER(facet_key) IN ($ph) AND agency_hint IS NOT NULL",
                    upperFacets.toTypedArray()
                ).use { c ->
                    while (c.moveToNext()) {
                        val ag = KokohoWitnessStore.canonicalConfirmedAgencyCode(c.getString(0))
                        if (ag != null) return@runCatching ag
                    }
                }
            }
            if (!entityUuid.isNullOrBlank()) {
                val normId = KokohoSignatures.normalizeEntityId(entityUuid)
                opened.rawQuery(
                    "SELECT agency_code FROM entities WHERE LOWER(uuid) = LOWER(?) AND class_conf >= 100 LIMIT 1",
                    arrayOf(normId)
                ).use { c ->
                    if (c.moveToFirst()) {
                        val ag = KokohoWitnessStore.canonicalConfirmedAgencyCode(c.getString(0))
                        if (ag != null) return@runCatching ag
                    }
                }
            }
            if (upperFacets.isNotEmpty()) {
                val ph = upperFacets.joinToString(",") { "?" }
                opened.rawQuery(
                    "SELECT agency_code FROM entities WHERE UPPER(hardware_id) IN ($ph) AND class_conf >= 100 LIMIT 1",
                    upperFacets.toTypedArray()
                ).use { c ->
                    if (c.moveToFirst()) {
                        val ag = KokohoWitnessStore.canonicalConfirmedAgencyCode(c.getString(0))
                        if (ag != null) return@runCatching ag
                    }
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Retroactively propagates a confirmed canonical agency attribution (`class_conf = 100`,
     * `supposition_pct = 100`, `agency_hint = agencyCode`) across `entities`, `location_sightings`,
     * and `evidence_catalog` in `kokoho_v2.db` AND their in-memory mirrors.
     */
    fun propagateConfirmedAgency(
        context: Context,
        entityUuid: String?,
        facetKeys: Collection<String>,
        agencyCode: String,
        synchronous: Boolean = isSynchronousEnv()
    ) {
        val canonAgency = KokohoWitnessStore.canonicalConfirmedAgencyCode(agencyCode) ?: return
        val agencyEnum = KokohoAgency.fromCode(canonAgency)
        val app = context.applicationContext ?: context
        val normUuid = entityUuid?.takeIf { it.isNotBlank() }?.let { KokohoSignatures.normalizeEntityId(it) }

        val expandedSet = LinkedHashSet<String>()
        for (k in KokohoWitnessStore.expandConfirmedHardwareKeys(facetKeys, null)) {
            if (!k.startsWith("entity:", ignoreCase = true) && !KokohoWitnessStore.isAmbientTpmsKey(k)) {
                expandedSet += k
            }
        }
        for (raw in facetKeys) {
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("entity:", ignoreCase = true) || KokohoWitnessStore.isAmbientTpmsKey(t)) continue
            val resolved = KokohoFacetAuthority.resolve(t)
            if (!resolved.isAbsoluteAgency) continue
            expandedSet += t
            expandedSet += resolved.facetKeyNorm
            KokohoSightingsStore.canonicalFacetOrNodeKey(t)
                .takeIf { it.isNotEmpty() && !it.startsWith("entity:", ignoreCase = true) && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                ?.let { expandedSet += it }
            KokohoSignatures.canonicalFacetKey(t)
                .takeIf { it.isNotEmpty() && !it.startsWith("entity:", ignoreCase = true) && !KokohoWitnessStore.isAmbientTpmsKey(it) }
                ?.let { expandedSet += it }
        }
        if (normUuid == null && expandedSet.isEmpty()) return

        val expandedUpper = expandedSet.map { it.uppercase(Locale.US) }.distinct()

        // 1. Immediately update in-memory mirrors so UI and synchronous reads converge right away.
        if (agencyEnum != null) {
            KokohoEntityLedger.applyConfirmedAgencyInMemory(app, normUuid, expandedSet, agencyEnum)
            KokohoPostureEngine.applyConfirmedAgencyInMemory(normUuid, expandedSet, agencyEnum)
        }
        KokohoSightingsStore.applyConfirmedAgencyInMemory(app, normUuid, expandedSet, canonAgency)

        // 2. Persist retroactively to SQLite kokoho_v2.db (`entities`, `location_sightings`, `evidence_catalog`).
        runDbWrite(synchronous) {
            if (synchronous) {
                KokohoEntityLedger.flushForTest()
                KokohoSightingsStore.flushForTest()
            }
            val opened = getDatabase(app) ?: return@runDbWrite
            if (!opened.isOpen) return@runDbWrite
            runCatching {
                opened.beginTransaction()
                try {
                    // 2a. Update matching `entities` rows
                    val matchedEntityUuids = LinkedHashSet<String>()
                    if (normUuid != null) {
                        matchedEntityUuids += normUuid
                        opened.execSQL(
                            "UPDATE entities SET agency_code = ?, class_conf = 100 WHERE LOWER(uuid) = LOWER(?)",
                            arrayOf(canonAgency, normUuid)
                        )
                    }
                    if (expandedUpper.isNotEmpty()) {
                        for (chunk in expandedUpper.chunked(200)) {
                            val ph = chunk.joinToString(",") { "?" }
                            val args = (listOf<Any>(canonAgency) + chunk).toTypedArray()
                            opened.execSQL(
                                "UPDATE entities SET agency_code = ?, class_conf = 100 WHERE UPPER(hardware_id) IN ($ph)",
                                args
                            )
                        }
                        val upperSet = expandedUpper.toSet()
                        opened.rawQuery("SELECT uuid, hardware_id, evidence_json FROM entities", null).use { c ->
                            while (c.moveToNext()) {
                                val rowUuid = c.getString(0)?.trim().orEmpty()
                                if (rowUuid.isEmpty() || rowUuid in matchedEntityUuids) continue
                                val hw = if (c.isNull(1)) "" else c.getString(1).orEmpty().trim()
                                val evRaw = if (c.isNull(2)) "" else c.getString(2).orEmpty()
                                var hit = hw.isNotEmpty() && hw.uppercase(Locale.US) in upperSet
                                if (!hit && evRaw.isNotBlank()) {
                                    runCatching {
                                        val arr = JSONArray(evRaw)
                                        for (i in 0 until arr.length()) {
                                            val fk = arr.optJSONObject(i)?.optString("facetKey").orEmpty().trim()
                                            if (fk.isEmpty()) continue
                                            if (fk.uppercase(Locale.US) in upperSet) {
                                                hit = true
                                                break
                                            }
                                            val expandedFk = KokohoWitnessStore.expandConfirmedHardwareKeys(listOf(fk), null)
                                            if (expandedFk.any { it.uppercase(Locale.US) in upperSet }) {
                                                hit = true
                                                break
                                            }
                                        }
                                    }
                                }
                                if (hit) {
                                    matchedEntityUuids += rowUuid
                                }
                            }
                        }
                        for (chunk in matchedEntityUuids.chunked(200)) {
                            val ph = chunk.joinToString(",") { "?" }
                            val args = (listOf<Any>(canonAgency) + chunk).toTypedArray()
                            opened.execSQL(
                                "UPDATE entities SET agency_code = ?, class_conf = 100 WHERE uuid IN ($ph)",
                                args
                            )
                        }
                    }

                    // 2b. Update ALL matching `location_sightings` rows
                    if (normUuid != null) {
                        opened.execSQL(
                            "UPDATE location_sightings SET agency_code = ?, supposition_pct = 100 WHERE LOWER(entity_uuid) = LOWER(?) OR LOWER(subject_key) = LOWER(?)",
                            arrayOf(canonAgency, normUuid, "entity:$normUuid")
                        )
                    }
                    if (expandedUpper.isNotEmpty()) {
                        for (chunk in expandedUpper.chunked(200)) {
                            val ph = chunk.joinToString(",") { "?" }
                            val args = (listOf<Any>(canonAgency) + chunk + chunk).toTypedArray()
                            opened.execSQL(
                                "UPDATE location_sightings SET agency_code = ?, supposition_pct = 100 WHERE UPPER(facet_key) IN ($ph) OR UPPER(subject_key) IN ($ph)",
                                args
                            )
                        }
                    }

                    // 2c. Update ALL matching `evidence_catalog` rows
                    if (expandedUpper.isNotEmpty()) {
                        for (chunk in expandedUpper.chunked(200)) {
                            val ph = chunk.joinToString(",") { "?" }
                            val args = (listOf<Any>(canonAgency) + chunk).toTypedArray()
                            opened.execSQL(
                                "UPDATE evidence_catalog SET agency_hint = ? WHERE UPPER(facet_key) IN ($ph)",
                                args
                            )
                        }
                    }

                    opened.setTransactionSuccessful()
                } finally {
                    if (opened.isOpen && opened.inTransaction()) {
                        opened.endTransaction()
                    }
                }
            }
        }
    }

    fun clearIntentionalHistory(context: Context, synchronous: Boolean = isSynchronousEnv()) {
        val app = context.applicationContext ?: context
        KokohoEntityLedger.clearAll(app, synchronous = synchronous)
        KokohoSightingsStore.clearAll(app, synchronous = synchronous)
    }

    fun flushForTest() {
        runCatching { ioExecutor.submit {}.get(5, TimeUnit.SECONDS) }
        KokohoEntityLedger.flushForTest()
        KokohoSightingsStore.flushForTest()
    }

    @Synchronized
    fun closeAndResetForTest() {
        flushForTest()
        runCatching { db?.close() }
        runCatching { dbHelper?.close() }
        db = null
        dbHelper = null
        dbOwnerDir = null
        clearUserPrefsCachesInMemory()
        generationCounter.incrementAndGet()
    }
}
