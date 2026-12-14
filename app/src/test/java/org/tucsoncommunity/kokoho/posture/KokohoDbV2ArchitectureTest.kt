package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoDbV2ArchitectureTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoDatabaseV2.deleteLegacyV1Artifacts(ctx, forceAll = true)
        ctx.getDatabasePath(KokohoDatabaseV2.DB_FILE_NAME).let { SQLiteDatabase.deleteDatabase(it) }
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoPostureEngine.clearLocalState()
        KokohoAlertDriver.resetForTest()
        DeviceRegistry.clear()
        VpnGeoGate.resetForTest()
        DeviceTrustManager.resetTrustForTest(ctx)
        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
        VpnGeoGate.resetForTest()
        ScanForegroundService.setLastFixForTest(null)
    }

    @Test
    fun v1DatabasesAndWitnessJsonMigrateCleanlyToUnifiedKokohoV2DbAndDeleteV1Files() {
        val now = 1_764_360_000_000L
        val dbDir = ctx.getDatabasePath("ledger.db").parentFile!!.apply { mkdirs() }

        // 1. Seed legacy ledger.db with v1 agency codes (SHERIFF, AZDPS, POLICE)
        val ledgerFile = File(dbDir, "ledger.db")
        SQLiteDatabase.openOrCreateDatabase(ledgerFile, null).use { ldb ->
            ldb.execSQL(
                """
                CREATE TABLE local_entities (
                    uuid TEXT PRIMARY KEY, agency_code TEXT NOT NULL, label TEXT NOT NULL, posture TEXT NOT NULL,
                    class_conf INTEGER NOT NULL, spatial_conf INTEGER NOT NULL, est_dist_m INTEGER NOT NULL,
                    base_radius_m INTEGER NOT NULL, summary TEXT NOT NULL, first_seen_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL, lat REAL, lon REAL, is_approx INTEGER NOT NULL DEFAULT 0,
                    is_pinpointed INTEGER NOT NULL DEFAULT 0, is_aircraft INTEGER NOT NULL DEFAULT 0,
                    is_helicopter INTEGER NOT NULL DEFAULT 0, is_circling INTEGER NOT NULL DEFAULT 0,
                    is_drone INTEGER NOT NULL DEFAULT 0, alt_ft INTEGER, hardware_id TEXT,
                    sighting_count INTEGER NOT NULL DEFAULT 1, capabilities_json TEXT NOT NULL DEFAULT '[]',
                    evidence_json TEXT NOT NULL DEFAULT '[]'
                )
                """.trimIndent()
            )
            val cv = ContentValues().apply {
                put("uuid", "ent-legacy-sheriff-1")
                put("agency_code", "SHERIFF")
                put("label", "Likely Sheriff Vehicle")
                put("posture", "ORANGE")
                put("class_conf", 88)
                put("spatial_conf", 80)
                put("est_dist_m", 140)
                put("base_radius_m", 65)
                put("summary", "00:30:44:74:AD:36")
                put("first_seen_ms", now - 60_000L)
                put("updated_at_ms", now)
                put("lat", 32.2226)
                put("lon", -110.9747)
                put("hardware_id", "00:30:44:74:AD:36")
                put("sighting_count", 3)
                put("capabilities_json", """["Fleet Router"]""")
                put("evidence_json", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:30:44:74:AD:36","detail":"PCSD-Vehicle","weight":0.9,"lastSeenMs":$now}]""")
            }
            ldb.insertOrThrow("local_entities", null, cv)
        }

        // 2. Seed legacy kokoho.db with 1 whitelist entry, 1 user alias, 1 favorite, and 10 ambient rando rows
        val kokohoV1 = File(dbDir, "kokoho.db")
        SQLiteDatabase.openOrCreateDatabase(kokohoV1, null).use { rdb ->
            rdb.execSQL("CREATE TABLE whitelist (mac TEXT PRIMARY KEY NOT NULL, note TEXT NOT NULL, addedAt INTEGER NOT NULL)")
            rdb.execSQL("INSERT INTO whitelist (mac, note, addedAt) VALUES ('AA:BB:CC:11:22:33', 'Home Router', $now)")
            rdb.execSQL(
                "CREATE TABLE known_devices (mac TEXT PRIMARY KEY NOT NULL, firstSeen INTEGER NOT NULL, lastSeen INTEGER NOT NULL, " +
                    "sessions INTEGER NOT NULL, detectCount INTEGER NOT NULL, name TEXT, vendor TEXT, deviceType TEXT, " +
                    "favorite INTEGER NOT NULL DEFAULT 0, note TEXT, alias TEXT)"
            )
            rdb.execSQL("INSERT INTO known_devices VALUES ('DD:EE:FF:44:55:66', $now, $now, 2, 5, 'Unit4', 'Cradlepoint', 'WIFI', 1, 'Parked North', 'Watched Unit 4')")
            for (i in 0 until 10) {
                rdb.execSQL("INSERT INTO known_devices VALUES ('12:34:56:78:90:0$i', $now, $now, 1, 1, 'Rando$i', null, 'BLE', 0, null, null)")
            }
        }

        // 3. Seed orphan rfsentinel.db and witness_reports_v2.json (with legacy reportKind = "LE" and agencyCode = "AZDPS")
        val orphanRfDb = File(dbDir, "rfsentinel.db").apply { writeBytes(ByteArray(32)) }
        val witnessFile = File(ctx.filesDir, "witness_reports_v2.json").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [{"targetKey":"witness-azdps-1","entityUuid":"witness-azdps-1","agencyCode":"AZDPS","reportKind":"LE","subjectKind":"VEHICLE","plateNumber":"G-4412","plateState":"AZ","status":"APPROVED","updatedAtMs":$now,"lat":33.0454,"lon":-111.3797}]
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        assertTrue(ledgerFile.exists())
        assertTrue(kokohoV1.exists())
        assertTrue(orphanRfDb.exists())
        assertTrue(witnessFile.exists())

        // 4. Open KokohoDatabaseV2 -> triggers atomic v1 -> v2 migration + v1 file deletion
        val v2Db = KokohoDatabaseV2.getDatabase(ctx)
        assertNotNull("KokohoDatabaseV2 failed to open: ${KokohoDatabaseV2.lastError}", v2Db)
        v2Db!!.rawQuery("PRAGMA user_version", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(2, c.getInt(0))
        }

        assertFalse("ledger.db must be deleted after v2 migration", ledgerFile.exists())
        assertFalse("kokoho.db must be deleted after v2 migration", kokohoV1.exists())
        assertFalse("rfsentinel.db must be deleted after v2 migration", orphanRfDb.exists())
        assertFalse("witness_reports_v2.json must be deleted after v2 migration", witnessFile.exists())

        // 5. Verify migrated entities, canonical SIGHTING + STATE_POLICE report, whitelist, alias, favorite, and zero rando bloat
        val hydratedEntity = KokohoEntityLedger.findByUuid(ctx, "ent-legacy-sheriff-1")
        assertNotNull(hydratedEntity)
        assertEquals(KokohoAgency.COUNTY_SHERIFF, hydratedEntity!!.agency)

        val reports = KokohoSignatures.getAllWitnessReports(ctx)
        assertEquals(1, reports.size)
        assertEquals("SIGHTING", reports[0].reportKind)
        assertTrue(reports[0].isSighting)
        assertEquals("STATE_POLICE", reports[0].agencyCode)

        assertTrue(KokohoDatabaseV2.isWhitelistedInTable("AA:BB:CC:11:22:33"))
        assertEquals("Watched Unit 4", KokohoDatabaseV2.getAliases(ctx)["DD:EE:FF:44:55:66"])
        assertTrue("DD:EE:FF:44:55:66" in KokohoDatabaseV2.getFavorites(ctx))
        assertFalse("Ambient rando BLE rows must NOT migrate into kokoho_v2.db", "12:34:56:78:90:00" in KokohoDatabaseV2.getAliases(ctx))

        // Utilities -> Logs & Archive contains ONLY the 2 intentional detections (1 entity + 1 sighting report)
        val logRows = KokohoDatabaseV2.intentionalDetectionRows(ctx)
        assertEquals(2, logRows.size)
    }

    @Test
    fun ontologyV2DrivesAgencyDefaultsRegionalLabelsCsoMatchingAndFlorenceDirectory() {
        // 1. Ontology v2 threat_leaning defaults: STATE_POLICE, COUNTY_SHERIFF, CITY_POLICE all enabled by default; FIRE/SAR/MILITARY/DHS_FPS off
        val enabled = KokohoSignatures.getEnabledAgencies(ctx)
        assertTrue(KokohoAgency.STATE_POLICE in enabled)
        assertTrue(KokohoAgency.COUNTY_SHERIFF in enabled)
        assertTrue(KokohoAgency.CITY_POLICE in enabled)
        assertTrue(KokohoAgency.DHS_ICE in enabled)
        assertFalse(KokohoAgency.FIRE in enabled)
        assertFalse(KokohoAgency.MILITARY in enabled)
        assertFalse(KokohoAgency.DHS_FPS in enabled)

        // 2. Regional label disambiguation: generic until reinforced, never hardcoded PCSD/TPD outside Tucson
        assertEquals("Sheriff", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.COUNTY_SHERIFF, "IBR1700-abc", 33.0636, -111.3798))
        assertEquals("Pinal Sheriff", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.COUNTY_SHERIFF, "PINAL COUNTY SHERIFF N110SD", 32.95, -111.52))
        assertEquals("MCSO", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.COUNTY_SHERIFF, "MARICOPA COUNTY SHERIFF N812LE", 33.45, -112.07))
        assertEquals("PCSD", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.COUNTY_SHERIFF, "00:30:44:74:AD:36", 32.2226, -110.9747))
        assertEquals("Sheriff", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.COUNTY_SHERIFF, "00:30:44:74:AD:36", 33.0636, -111.3798))
        assertEquals("Police", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.CITY_POLICE, "Patrol Router", 33.0636, -111.3798))
        assertEquals("TPD", KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.CITY_POLICE, "TPD_PATROL_12", 32.2226, -110.9747))

        // 3. Community Service Officer (4bc61022): matches TPD-CSO / CSO_ without false-matching "TUCSON"
        val csoMatch = KokohoSignatures.matchOuiOrSsid("AA:11:22:33:44:55", "TPD-CSO-214", "Cisco")
        assertNotNull("CSO vehicle SSID must match CITY_POLICE", csoMatch)
        assertEquals(KokohoAgency.CITY_POLICE, csoMatch!!.first)
        val tucsonCivil = KokohoSignatures.matchOuiOrSsid("AA:11:22:33:44:56", "TUCSON_BOOKSTORE", "Generic")
        assertEquals(null, tucsonCivil)

        // 4. Florence Detention Complex present in KokohoDirectory
        val allLocs = KokohoDirectory.allLocations(ctx)
        assertTrue(allLocs.any { it.id == "loc:florence-spc-ice" })
        assertTrue(allLocs.any { it.id == "loc:florence-cadc-federal" })
    }

    @Test
    fun florenceCoPresentCradlepointAndAxonSurfaceSeparateVehicleAndAgentEntities() {
        val now = 1_764_362_000_000L
        val florenceLat = 33.06366
        val florenceLon = -111.37983
        val fix = Location("gps").apply {
            latitude = florenceLat
            longitude = florenceLon
            accuracy = 6f
            time = now
        }
        ScanForegroundService.setLastFixForTest(fix)

        // Unmarked Cradlepoint router (even with >20m uptime!) + Axon Bodycam co-present at Florence
        val routerMac = "00:30:44:AA:BB:10"
        val axonMac = "00:25:DF:CC:DD:22"
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        val idBle = DeviceIntel.Identity("BLE beacon", emptyList())
        val routerAdv = Advert(
            mac = routerMac,
            source = Advert.Source.WIFI,
            rssi = -58,
            name = "",
            wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 3 * 3_600_000L),
            timestamp = now
        )
        val axonAdv = Advert(
            mac = axonMac,
            source = Advert.Source.BLE,
            rssi = -61,
            name = "Axon Body 3",
            serviceUuids = listOf(java.util.UUID.fromString("00000eaa-0000-1000-8000-00805f9b34fb")),
            timestamp = now
        )
        val geo = DeviceRegistry.GeoSample(now, florenceLat, florenceLon)
        DeviceRegistry.report(routerAdv, emptyList(), idWifi, "Cradlepoint", null, geo, now, here = geo)
        DeviceRegistry.report(axonAdv, emptyList(), idBle, "Axon Enterprise", null, geo, now, here = geo)

        val snap = KokohoPostureEngine.evaluate(ctx, now)
        val activeAndMap = (snap.activeThreats + snap.mapThreats).distinctBy { it.uuid }
        val agentEntity = activeAndMap.firstOrNull { it.whatCode.equals("AGENT", ignoreCase = true) }
        val vehicleEntity = activeAndMap.firstOrNull {
            it.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) || it.whatCode.equals("VEHICLE", ignoreCase = true)
        }
        assertNotNull("Co-present Axon Bodycam must surface as its own separate *Agent* entity", agentEntity)
        assertNotNull("Co-present Cradlepoint must surface as its own separate *Vehicle* entity even at >20m uptime", vehicleEntity)
        assertTrue("Agent title '${agentEntity!!.label}' must conspicuously contain 'Agent'", agentEntity.label.contains("Agent"))
        assertTrue("Vehicle title '${vehicleEntity!!.label}' must conspicuously contain 'Vehicle'", vehicleEntity.label.contains("Vehicle"))
        assertFalse("Agent and Vehicle must have distinct UUIDs", agentEntity.uuid == vehicleEntity.uuid)
    }

    @Test
    fun alertDriverEnforcesCoordinateMapParityAndFiveMinuteAirborneUasFreshness() {
        val now = 1_764_365_000_000L

        // 1. Unlocated threat (lat=null, lon=null) NEVER triggers an alert (fixes dc4f5c58 mountain phantom beeps)
        val unlocated = EvaluatedThreat(
            uuid = "unloc-rf-1",
            trackUuid = "unloc-rf-1",
            agency = KokohoAgency.DHS_CBP,
            label = "Likely CBP Tactical RF",
            posture = PostureColor.RED,
            overallConfidence = 85,
            classificationConfidence = 88,
            spatialConfidence = 40,
            estimatedDistanceM = 80,
            uncertaintyRadiusM = 200,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "CBP RF",
            evidenceSources = emptyList(),
            updatedAtMs = now,
            lat = null,
            lon = null
        )
        val snapUnlocated = PostureSnapshot(
            color = PostureColor.RED,
            headline = "CBP",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = unlocated,
            activeThreats = listOf(unlocated),
            monitorGroups = emptyList(),
            mapThreats = emptyList(),
            enabledScopeText = "All",
            evaluatedAtMs = now
        )
        val unlocAction = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = snapUnlocated,
            previousMemory = emptyMap(),
            nowMs = now,
            requireMapPresence = false
        )
        assertFalse("Threat without finite lat/lon must never trigger audio/notification alert", unlocAction.shouldAlert)

        // 2. Stale <24h UAS / DRONE track (12 hours old) NEVER triggers an alert (fixes 1febbb73)
        val staleUas = unlocated.copy(
            uuid = "stale-uas-12h",
            agency = KokohoAgency.DHS_AMO,
            label = "DHS Air UAS",
            lat = 32.22,
            lon = -110.97,
            isDrone = true,
            whatCode = "UAS",
            updatedAtMs = now - 12 * 3_600_000L
        )
        val snapStaleUas = snapUnlocated.copy(
            primaryThreat = staleUas,
            activeThreats = listOf(staleUas),
            mapThreats = listOf(staleUas)
        )
        val staleAction = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = snapStaleUas,
            previousMemory = emptyMap(),
            nowMs = now,
            requireMapPresence = true
        )
        assertFalse("12-hour-old UAS/drone track must never trigger an alert", staleAction.shouldAlert)

        // 3. Live located threat present on BOTH Monitor and Map DOES alert cleanly
        val liveVehicle = unlocated.copy(
            uuid = "live-veh-1",
            label = "Likely ICE Equipped Vehicle",
            agency = KokohoAgency.DHS_ICE,
            lat = 33.0454,
            lon = -111.3797,
            whatCode = "EQUIPPED_VEHICLE",
            updatedAtMs = now - 5_000L
        )
        val snapLive = snapUnlocated.copy(
            primaryThreat = liveVehicle,
            activeThreats = listOf(liveVehicle),
            mapThreats = listOf(liveVehicle)
        )
        val liveAction = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = snapLive,
            previousMemory = emptyMap(),
            nowMs = now,
            requireMapPresence = true
        )
        assertTrue("Live located entity present on Monitor and Map must alert", liveAction.shouldAlert)
    }

    @Test
    fun v160OneTimeCacheResyncClearsStaleDetectionsWhilePreservingUserStateAndIsIdempotent() {
        val now = 1_797_200_000_000L
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(ctx)
        prefs.edit().remove(KokohoEpistemicMigrations.MIGRATION_V160_CACHE_RESET).commit()

        // Seed stale pre-1.6.0 detection, sync cursor, landed-air cache, and user-owned prefs
        val staleThreat = EvaluatedThreat(
            uuid = "stale-pre160-uuid",
            trackUuid = "stale-pre160-uuid",
            agency = KokohoAgency.DHS_AMO,
            label = "Stale Pre-1.6.0 Detection",
            posture = PostureColor.ORANGE,
            overallConfidence = 80,
            classificationConfidence = 80,
            spatialConfidence = 40,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = 299,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Stale",
            evidenceSources = emptyList(),
            updatedAtMs = now,
            lat = 32.2373,
            lon = -110.89085
        )
        KokohoEntityLedger.upsertBatch(ctx, listOf(staleThreat), nowMs = now)
        KokohoDatabaseV2.writeMeta(ctx, "hub_full_catalog_revision_public", "12", now)
        KokohoDatabaseV2.writeMeta(ctx, "trends_cursor_ms_2_0_public", now.toString(), now)
        ctx.getSharedPreferences("kokoho_landed_air", android.content.Context.MODE_PRIVATE)
            .edit().putString("N12345", "cached").commit()

        // User-owned state that MUST survive
        KokohoDatabaseV2.addWhitelist(ctx, org.tucsoncommunity.kokoho.data.WhitelistEntity("AA:BB:CC:11:22:33", "mine"), synchronous = true)
        KokohoDatabaseV2.setFavorite(ctx, "DD:EE:FF:44:55:66", true, synchronous = true)
        KokohoDatabaseV2.setAlias(ctx, "DD:EE:FF:44:55:66", "My Unit", synchronous = true)

        assertTrue("First call must run the 1.6.0 cache reset", KokohoEpistemicMigrations.ensureV160CacheResyncIfDue(ctx))
        assertTrue("Stale entities must be purged", KokohoEntityLedger.snapshotMemoryMirror(ctx).isEmpty())
        assertTrue("Persisted entities table must be purged", KokohoDatabaseV2.intentionalDetectionRows(ctx).isEmpty())
        assertEquals("Catalog revision cursor must be cleared", null, KokohoDatabaseV2.readMeta(ctx, "hub_full_catalog_revision_public"))
        assertEquals("Trends cursor must be cleared", null, KokohoDatabaseV2.readMeta(ctx, "trends_cursor_ms_2_0_public"))
        assertTrue(
            "Landed air cache must be cleared",
            ctx.getSharedPreferences("kokoho_landed_air", android.content.Context.MODE_PRIVATE).all.isEmpty()
        )
        assertTrue("Whitelist must be preserved", KokohoDatabaseV2.isWhitelistedInTable("AA:BB:CC:11:22:33"))
        assertTrue("Favorites must be preserved", "DD:EE:FF:44:55:66" in KokohoDatabaseV2.getFavorites(ctx))
        assertEquals("Aliases must be preserved", "My Unit", KokohoDatabaseV2.getAliases(ctx)["DD:EE:FF:44:55:66"])

        // Re-seed after migration and ensure second call is a strict no-op
        KokohoEntityLedger.upsertBatch(ctx, listOf(staleThreat.copy(uuid = "fresh-post160-uuid")), nowMs = now + 1000L)
        assertFalse("Second call must be idempotent no-op", KokohoEpistemicMigrations.ensureV160CacheResyncIfDue(ctx))
        assertEquals(1, KokohoEntityLedger.snapshotMemoryMirror(ctx).size)
    }
}
