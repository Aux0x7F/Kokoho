package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.detect.FixedRouter
import org.tucsoncommunity.kokoho.detect.RemoteId
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Slice23AndroidDataRecoveryTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoDatabaseV2.deleteLegacyV1Artifacts(ctx, forceAll = true)
        ctx.getDatabasePath(KokohoDatabaseV2.DB_FILE_NAME).let { SQLiteDatabase.deleteDatabase(it) }
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.invalidateSignatureMemoCaches()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        PriorityVault.destroyVaultKeyAndFiles(ctx)
        DeviceTrustManager.resetTrustForTest(ctx)
        DeviceRegistry.clear()
        FixedRouter.load(emptyList())
        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kokoho_hub_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.setFlightCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)
        KokohoSignatures.setMapMilitaryEnabled(ctx, false)
    }

    @After
    fun tearDown() {
        PriorityVault.cancelAndAwaitAsyncForTest()
        PriorityVault.destroyVaultKeyAndFiles(ctx)
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        FixedRouter.load(emptyList())
        ScanForegroundService.setLastFixForTest(null)
    }

    @Test
    fun spatialResolutionAndThreatLevelRoundTripAcrossWireAndDbV2Restart() {
        assertEquals(SpatialResolution.OBSERVER_RING, SpatialResolution.fromWire(null))
        assertEquals(SpatialResolution.OBSERVER_RING, SpatialResolution.fromWire("unknown"))
        assertEquals(SpatialResolution.SHIFTED_AREA, SpatialResolution.fromWire("SHIFTED_AREA"))
        assertEquals(SpatialResolution.PINPOINT, SpatialResolution.fromWire("pinpoint"))

        val gson = Gson()
        val surfaced = gson.fromJson(
            """{"entity_uuid":"ent-sr-1","spatial_resolution":"SHIFTED_AREA","threat_level":4}""",
            KokohoGraphBridge.SurfacedEntity::class.java
        ).normalized()
        assertEquals(SpatialResolution.SHIFTED_AREA, surfaced.spatialResolution)
        assertEquals(4, surfaced.threatLevel)

        val defaultSurfaced = gson.fromJson(
            """{"entity_uuid":"ent-sr-default"}""",
            KokohoGraphBridge.SurfacedEntity::class.java
        ).normalized()
        assertEquals(SpatialResolution.OBSERVER_RING, defaultSurfaced.spatialResolution)
        assertEquals(1, defaultSurfaced.threatLevel)

        val now = 1_764_400_000_000L
        val threat = EvaluatedThreat(
            uuid = "ent-dbv2-sr-1",
            trackUuid = "ent-dbv2-sr-1",
            agency = KokohoAgency.COUNTY_SHERIFF,
            label = "Sheriff Vehicle",
            posture = PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 90,
            spatialConfidence = 86,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = 55,
            bearingDeg = 90,
            closingVelocityMps = null,
            recurrenceSummary = "00:30:44:74:AA:11",
            evidenceSources = listOf(
                EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:AA:11", "PCSD Router", 0.9, now)
            ),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = true,
            isPinpointed = false,
            hardwareIdentifier = "00:30:44:74:AA:11",
            shouldPersistLedger = true,
            whatCode = "EQUIPPED_VEHICLE",
            spatialResolution = SpatialResolution.SHIFTED_AREA,
            threatLevel = 4
        )
        KokohoEntityLedger.upsert(ctx, threat, now)
        KokohoEntityLedger.simulateProcessRestartForTest(ctx)

        val reloaded = KokohoEntityLedger.findByUuid(ctx, "ent-dbv2-sr-1")
        assertNotNull(reloaded)
        assertEquals(SpatialResolution.SHIFTED_AREA, reloaded!!.spatialResolution)
        assertEquals(4, reloaded.threatLevel)
        assertTrue(reloaded.isApproximatedPosition)
        assertFalse(reloaded.isPinpointed)
    }

    @Test
    fun idempotentCanonicalFacetNormalizationAndZeroHubSelfEchoClones() {
        // 1. Canonical facet normalization (`CONTRACT.md` Section 1)
        val p1 = KokohoSignatures.canonicalFacetKey("hw:kit:printer:PRINTER:78:B8:00:11:22:33")
        assertEquals("hw:kit:printer:78:B8:00:11:22:33", p1)
        assertEquals(p1, KokohoSignatures.canonicalFacetKey(p1))

        val p2 = KokohoSignatures.canonicalFacetKey("hw:kit:PRINTER:78:b8:00:11:22:33")
        assertEquals("hw:kit:printer:78:B8:00:11:22:33", p2)

        val t1 = KokohoSignatures.canonicalFacetKey("tpms:HW:KIT:TPMS:TOYOTA:DA039DF8")
        assertEquals("hw:kit:tpms:TOYOTA:DA039DF8", t1)
        assertEquals(t1, KokohoSignatures.canonicalFacetKey(t1))

        val b1 = KokohoSignatures.canonicalFacetKey("hw:kit:BWC:BWC:00:25:DF:AA:BB:CC")
        assertEquals("hw:kit:bwc:00:25:DF:AA:BB:CC", b1)
        assertEquals(b1, KokohoSignatures.canonicalFacetKey(b1))

        val r1 = KokohoSignatures.canonicalFacetKey("hw:kit:RADIO:RADIO:4C:CC:34:11:22:33")
        assertEquals("hw:kit:radio:4C:CC:34:11:22:33", r1)

        // 2. handleRoomIngestResponse NEVER inserts self-echo RemoteThreatObject into objects
        val now = 1_764_401_000_000L
        val ingestRespJson = """
            {
              "uuid": "01941234-5678-7000-8000-000000000001",
              "updated_at_ms": $now,
              "location": {"lat": 32.2226, "lon": -110.9747, "uncertainty_radius_m": 45.0},
              "confidence": {"overall": 0.9, "classification": 0.9, "spatial": 0.9},
              "classification": {
                "category": "COUNTY_SHERIFF",
                "label": "Sheriff Vehicle",
                "evidence_sources": [{"kind":"WIFI_BLE_OUI","facet_key":"hw:mac:00:30:44:74:11:22","detail":"PCSD","weight":0.9,"last_seen_ms":$now}]
              },
              "spatial_resolution": "SHIFTED_AREA",
              "threat_level": 4
            }
        """.trimIndent()
        KokohoHubClient.handleRoomIngestResponse(ctx, ingestRespJson, "hw:mac:00:30:44:74:11:22", now, allowInvestigativeFlush = false)
        assertTrue(
            "handleRoomIngestResponse must NEVER insert a self-echo object into KokohoHubClient.objects",
            KokohoHubClient.activeObjects(now).isEmpty()
        )

        // 3. ingestEpochCheckpoints keeps checkpoints purely as correlation metadata (0 synthetic objects)
        val cp = KokohoGraphBridge.EpochCheckpoint(
            checkpointId = "cp-1",
            entityUuid = "01941234-5678-7000-8000-000000000002",
            epochId = now / 10_000L,
            agencyCode = "COUNTY_SHERIFF",
            lat = 32.2228,
            lon = -110.9745,
            sigmaM = 60.0,
            observerCount = 2,
            externalObserverCount = 1,
            primaryFacetKey = "hw:mac:00:30:44:74:11:22",
            updatedAtMs = now
        )
        KokohoHubClient.ingestEpochCheckpointsForTest(ctx, listOf(cp))
        assertEquals(1, KokohoHubClient.cachedCheckpoints().size)
        assertTrue(
            "ingestEpochCheckpoints must NEVER synthesize a RemoteThreatObject in objects",
            KokohoHubClient.activeObjects(now).isEmpty()
        )

        // 4. Reconciler absorbs Hub UUIDv7 overlapping active local entity without spawning a duplicate.
        // First clear the extObs=1 checkpoint cached in step 3 so we test 0-external-observer self-echo first.
        KokohoHubClient.clearCachedObjects()
        val localUuid = "local-v5-router-1"
        val hubUuid = "01941234-5678-7000-8000-000000000099"
        val localThreat = EvaluatedThreat(
            uuid = localUuid,
            trackUuid = localUuid,
            agency = KokohoAgency.COUNTY_SHERIFF,
            label = "Sheriff Vehicle",
            posture = PostureColor.ORANGE,
            overallConfidence = 85,
            classificationConfidence = 88,
            spatialConfidence = 82,
            estimatedDistanceM = 80,
            uncertaintyRadiusM = 95,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "00:30:44:74:11:22",
            evidenceSources = listOf(EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:11:22", "Router", 0.9, now)),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = false,
            isPinpointed = false,
            hardwareIdentifier = "00:30:44:74:11:22",
            spatialResolution = SpatialResolution.OBSERVER_RING,
            threatLevel = 4
        )
        val hubEcho = localThreat.copy(
            uuid = hubUuid,
            trackUuid = hubUuid,
            lat = 32.2230,
            lon = -110.9740,
            uncertaintyRadiusM = 60,
            activePlate = "AZ-12345"
        )
        val evaluatedMap = LinkedHashMap<String, EvaluatedThreat>().apply { put(localUuid, localThreat) }
        KokohoPostureEngine.reconcileRemoteAndLocalForTest(ctx, evaluatedMap, mapOf(hubUuid to hubEcho), now)
        assertEquals("Hub self-echo must never create a second EvaluatedThreat", 1, evaluatedMap.size)
        val absorbed = evaluatedMap[localUuid]!!
        assertEquals("AZ-12345", absorbed.activePlate)
        assertEquals("Self-echo with 0 external observers must NOT shift OBSERVER_RING", SpatialResolution.OBSERVER_RING, absorbed.spatialResolution)
        assertEquals(32.2226, absorbed.lat!!, 1e-6)

        // With an external peer checkpoint (external_observer_count >= 1), CI shifts OBSERVER_RING -> SHIFTED_AREA without duplicating
        KokohoHubClient.ingestEpochCheckpointsForTest(ctx, listOf(cp))
        KokohoPostureEngine.reconcileRemoteAndLocalForTest(ctx, evaluatedMap, mapOf(hubUuid to hubEcho), now)
        assertEquals(1, evaluatedMap.size)
        val peerShifted = evaluatedMap[localUuid]!!
        assertEquals(SpatialResolution.SHIFTED_AREA, peerShifted.spatialResolution)
        assertTrue(peerShifted.isApproximatedPosition)
        assertTrue(peerShifted.uncertaintyRadiusM < localThreat.uncertaintyRadiusM)
    }

    @Test
    fun startupDeduplicationMergesDuplicateEntitiesWithin15MinAnd500m() {
        val now = 1_764_402_000_000L
        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        fun insertRaw(uuid: String, updatedAtMs: Long, lat: Double, lon: Double, plate: String?, spatRes: String, threatLvl: Int) {
            val cv = ContentValues().apply {
                put("uuid", uuid)
                put("agency_code", "COUNTY_SHERIFF")
                put("label", "Sheriff Vehicle")
                put("posture", "ORANGE")
                put("class_conf", 85)
                put("spatial_conf", 80)
                put("est_dist_m", 100)
                put("base_radius_m", 70)
                put("summary", "00:30:44:74:BB:10")
                put("first_seen_ms", updatedAtMs - 10_000L)
                put("updated_at_ms", updatedAtMs)
                put("lat", lat)
                put("lon", lon)
                put("hardware_id", "hw:mac:00:30:44:74:BB:10")
                put("sighting_count", 2)
                put("capabilities_json", """["Fleet Router"]""")
                put("evidence_json", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:30:44:74:BB:10","detail":"PCSD","weight":0.9,"lastSeenMs":$updatedAtMs}]""")
                if (plate != null) put("active_plate", plate)
                put("spatial_resolution", spatRes)
                put("threat_level", threatLvl)
            }
            db.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        insertRaw("local-dup-1", now, 32.2226, -110.9747, null, "OBSERVER_RING", 3)
        insertRaw("01941234-hub-dup-2", now - 120_000L, 32.2229, -110.9745, "G-9988", "SHIFTED_AREA", 4)

        val removed = KokohoDatabaseV2.deduplicateEntitiesTable(db)
        assertEquals("Duplicate row within 15 min & 500 m must be merged and removed", 1, removed)

        db.rawQuery("SELECT COUNT(*), MAX(active_plate), MAX(spatial_resolution), MAX(threat_level) FROM entities", null).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
            assertEquals("G-9988", c.getString(1))
            assertEquals("SHIFTED_AREA", c.getString(2))
            assertEquals(4, c.getInt(3))
        }
    }

    @Test
    fun incrementalTrendsCursorAndMinThreatAcrossEndpoints() {
        val now = 1_764_403_000_000L
        Prefs.setFlightCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)
        assertTrue(KokohoHubClient.buildStreamRequestPath(ctx).contains("min_threat=3"))
        assertTrue(KokohoHubClient.buildCheckinRequestPath(ctx).contains("min_threat=3"))
        assertTrue(KokohoHubClient.buildStateRequestPath(ctx).contains("min_threat=3"))

        val coldPath = KokohoHubClient.buildTrendsRequestPath(ctx, nowMs = now)
        val expectedColdSince = now - 24L * 3_600_000L
        assertTrue("Cold start must fetch 24h window, not since_ms=0: $coldPath", coldPath.contains("since_ms=$expectedColdSince"))
        assertTrue(coldPath.contains("min_threat=3"))

        val serverTs = now + 5_000L
        KokohoHubClient.applyTrendsSnapshotJsonForTest(ctx, """{"server_time_ms":$serverTs,"entities":[]}""", nowMs = now)
        val nextPath = KokohoHubClient.buildTrendsRequestPath(ctx, nowMs = now + 300_000L)
        assertTrue("Routine check-in must use persisted cursor $serverTs, got $nextPath", nextPath.contains("since_ms=$serverTs"))

        val weekWindowMs = 7L * 24L * 3_600_000L
        val weekPath = KokohoHubClient.buildTrendsRequestPath(ctx, explicitWindowMs = weekWindowMs, nowMs = now + 300_000L)
        val expectedWeekSince = (now + 300_000L) - weekWindowMs
        assertTrue("Explicit 1wk window must override cursor: $weekPath", weekPath.contains("since_ms=$expectedWeekSince"))

        // Paranoid switches min_threat to 2 with its own independent cursor
        Prefs.setFlightCautionLevel(ctx, Prefs.FlightCautionLevel.PARANOID)
        assertTrue(KokohoHubClient.buildStreamRequestPath(ctx).contains("min_threat=2"))
        assertTrue(KokohoHubClient.buildCheckinRequestPath(ctx).contains("min_threat=2"))
        assertTrue(KokohoHubClient.buildStateRequestPath(ctx).contains("min_threat=2"))
        val paranoidCold = KokohoHubClient.buildTrendsRequestPath(ctx, nowMs = now)
        assertTrue(paranoidCold.contains("min_threat=2"))
        assertTrue(paranoidCold.contains("since_ms=$expectedColdSince"))
    }

    @Test
    fun publicPlatesSyncWorksWithoutSeatEnrollmentAndSearchIsAlwaysAvailable() {
        assertFalse(DeviceTrustManager.isEnrolled(ctx))
        assertTrue("Search tab must be available for unseated/public users", PriorityVault.isSearchAvailable(ctx))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val plateJson = """
            {
              "mode": "SNAPSHOT",
              "server_time_ms": 1764404000000,
              "plates": [
                {
                  "plate_id": "pl-pub-1",
                  "plate_number": "G-5541",
                  "state_code": "AZ",
                  "agency_code": "COUNTY_SHERIFF",
                  "suspected_agency": "Sheriff",
                  "make": "Ford",
                  "model": "Explorer",
                  "updated_at_ms": 1764404000000
                }
              ]
            }
        """.trimIndent()
        var sawPath: String? = null
        server.createContext("/v1/sync/p1-plates") { exchange ->
            sawPath = exchange.requestURI.rawPath + "?" + (exchange.requestURI.rawQuery ?: "")
            val bytes = plateJson.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            KokohoHubClient.setHubUrl(ctx, "http://127.0.0.1:${server.address.port}")
            val synced = PriorityVault.syncP1PlatesBlocking(ctx)
            assertTrue("Unseated/public user must sync /v1/sync/p1-plates over plain HTTPS GET", synced)
            assertEquals("/v1/sync/p1-plates?since_ms=0", sawPath)
            val plates = KokohoHubClient.syncedPlates(ctx)
            assertEquals(1, plates.size)
            assertEquals("G-5541", plates[0].plateNumber)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun fixedRouterHydrationSightingsGuardsGraphIngestRoundTripAndZeroAppDatabase() {
        // 1. FixedRouter hydration from kokoho_v2.db stationary_clutter
        val now = 1_764_405_000_000L
        val mac = "00:30:44:DE:AD:01"
        KokohoDatabaseV2.recordStationaryClutter(ctx, mac, 32.2217, -110.9747, now - 3_600_000L, synchronous = true)
        KokohoDatabaseV2.recordStationaryClutter(ctx, mac, 32.2218, -110.9746, now - 1_800_000L, synchronous = true)
        KokohoDatabaseV2.recordStationaryClutter(ctx, mac, 32.2217, -110.9748, now, synchronous = true)
        val loadedCount = KokohoDatabaseV2.hydrateFixedRouter(ctx, now)
        assertEquals(1, loadedCount)
        assertTrue(FixedRouter.isFamiliarAt(mac, 32.2217, -110.9747))
        assertFalse("Stationary router heard 4 km away must NOT be suppressed", FixedRouter.isFamiliarAt(mac, 32.2577, -110.9747))

        // 2. Ephemeral catalog guard + RAM cap in KokohoSightingsStore
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("uas:alt_ft_agl:140"))
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("uas:alt_m_agl:42"))
        assertFalse("uas:op:<lat>,<lon> pilot coordinates must NEVER be stripped as ephemeral telemetry", KokohoSightingsStore.isEphemeralTelemetryFacet("uas:op:32.22,-110.97"))
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("uas:hdg:180"))
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("air:alt_ft_msl:3500"))
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("air:hdg:270"))
        assertFalse(KokohoSightingsStore.isEphemeralTelemetryFacet("hw:mac:00:30:44:74:AA:11"))

        val droneThreat = EvaluatedThreat(
            uuid = "ent-drone-ephemeral",
            trackUuid = "ent-drone-ephemeral",
            agency = KokohoAgency.DRONE,
            label = "DJI Matrice 30",
            posture = PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 90,
            spatialConfidence = 86,
            estimatedDistanceM = 200,
            uncertaintyRadiusM = 20,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "DJI Matrice 30",
            evidenceSources = listOf(
                EvidenceBadge("REMOTE_ID", "uas:mac:60:60:1F:11:22:33", "Matrice 30", 0.9, now),
                EvidenceBadge("REMOTE_ID", "uas:alt_ft_agl:180", "180 ft AGL", 0.5, now),
                EvidenceBadge("REMOTE_ID", "uas:op:32.2220,-110.9740", "Pilot", 0.5, now),
                EvidenceBadge("REMOTE_ID", "uas:hdg:90", "90 deg", 0.5, now)
            ),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            isDrone = true,
            whatCode = "DRONE",
            spatialResolution = SpatialResolution.PINPOINT,
            threatLevel = 4
        )
        KokohoSightingsStore.ingestEvaluation(ctx, delta = null, threats = listOf(droneThreat), nowMs = now, synchronous = true)
        val catKeys = KokohoSightingsStore.allCatalogEntries(ctx).map { it.facetKey }.toSet()
        assertTrue("Durable uas:mac facet must be cataloged", "uas:mac:60:60:1F:11:22:33" in catKeys)
        assertFalse("Ephemeral uas:alt_ft_agl must NEVER be cataloged", catKeys.any { it.startsWith("uas:alt_ft_agl:") })
        assertTrue("Pilot uas:op coordinates must survive ingestion without being stripped", catKeys.any { it.startsWith("uas:op:") })
        assertFalse("Ephemeral uas:hdg must NEVER be cataloged", catKeys.any { it.startsWith("uas:hdg:") })

        // Verify RAM sightings cap (<= 2,500)
        val bulkSightings = (1..2_650).map { i ->
            KokohoGraphBridge.LocationSightingRecord(
                sightingId = "cap-s-$i",
                subjectKey = "hw:mac:00:30:44:00:${"%02X".format(i / 256)}:${"%02X".format(i % 256)}",
                h3Res8 = 1000L + i,
                lat = 32.22 + (i % 100) * 0.0001,
                lon = -110.97 + (i / 100) * 0.0001,
                uncertaintyM = 40.0,
                seenStartMs = now + i,
                seenEndMs = now + i,
                whatCode = "EQUIPPED_VEHICLE",
                agencyCode = "COUNTY_SHERIFF",
                suppositionPct = 85,
                semanticSummary = "Vehicle $i"
            )
        }
        KokohoSightingsStore.ingestEvaluation(
            ctx,
            delta = KokohoGraphBridge.GraphDelta(bakedSightings = bulkSightings),
            threats = emptyList(),
            nowMs = now,
            synchronous = true
        )
        assertTrue(
            "In-memory sightings cache must stay capped at <= ${KokohoSightingsStore.MAX_MEMORY_SIGHTINGS}, was ${KokohoSightingsStore.memorySightingsCountForTest()}",
            KokohoSightingsStore.memorySightingsCountForTest() <= KokohoSightingsStore.MAX_MEMORY_SIGHTINGS
        )

        // 3. FieldTelemetryLogger.recordGraphIngest round-trip
        val obsJson = """[{"timestamp_ms":$now,"emitter_key":"hw:mac:00:30:44:74:AA:22","emitter_kind":"FLEET_ROUTER","observer_lat":32.2226,"observer_lon":-110.9747,"rssi_dbm":-62}]"""
        FieldTelemetryLogger.setEnabled(ctx, true)
        FieldTelemetryLogger.recordGraphIngest(obsJson, now)
        val telDir = File(ctx.filesDir, "field_telemetry")
        val deadline = System.currentTimeMillis() + 2_000L
        var foundGraphIngest = false
        while (System.currentTimeMillis() < deadline && !foundGraphIngest) {
            val files = telDir.listFiles()?.filter { it.name.endsWith(".jsonl") }.orEmpty()
            foundGraphIngest = files.any { f ->
                runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("").contains("\"type\":\"GRAPH_INGEST\"")
            }
            if (!foundGraphIngest) Thread.sleep(40)
        }
        assertTrue("FieldTelemetryLogger.recordGraphIngest must persist a GRAPH_INGEST JSONL record", foundGraphIngest)

        // 4. Complete AppDatabase & dead RF Sentinel baggage deletion gate
        val deletedClasses = listOf(
            "org.tucsoncommunity.kokoho.data.AppDatabase",
            "org.tucsoncommunity.kokoho.service.TripRecorder",
            "org.tucsoncommunity.kokoho.ui.TripsActivity",
            "org.tucsoncommunity.kokoho.ui.SnapshotActivity",
            "org.tucsoncommunity.kokoho.data.Snapshots",
            "org.tucsoncommunity.kokoho.ui.HistoryActivity",
            "org.tucsoncommunity.kokoho.ui.DeviceHistoryActivity",
            "org.tucsoncommunity.kokoho.util.DeviceHistoryImport"
        )
        for (cls in deletedClasses) {
            val exists = runCatching { Class.forName(cls); true }.getOrDefault(false)
            assertFalse("Deleted legacy class $cls must NOT exist on classpath", exists)
        }
    }

    @Test
    fun driverPhysicalFactsContract_noPrinterAgencyGuessAndNoDroneDualMint() {
        val now = 1_764_406_000_000L
        val fix = Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            accuracy = 6f
            speed = 0.0f
            time = now
        }
        ScanForegroundService.setLastFixForTest(fix)

        // 1. DJI Air 3S (8C:1E:D9:04:8E:B5) with Remote ID must never dual-mint a ground hw:mac:* fleet-router entity
        val air3sMac = "8C:1E:D9:04:8E:B5"
        val geo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        val ridInfo = RemoteId.Info(
            uasId = "1581F89500001234",
            idType = "Serial",
            uaType = "Helicopter / multirotor",
            status = "Airborne",
            latitude = 32.2240,
            longitude = -110.9735,
            altitudeGeoM = 50.0,
            heightM = 45.0,
            speedMs = 8.0,
            directionDeg = 90,
            operatorLatitude = 32.2220,
            operatorLongitude = -110.9750
        )
        DeviceRegistry.report(
            Advert(air3sMac, Advert.Source.BLE, -64, "DJI Air 3S", timestamp = now),
            emptyList(),
            DeviceIntel.Identity("Drone", emptyList()),
            "DJI",
            ridInfo,
            geo,
            now,
            here = geo
        )
        // Follow-up Wi-Fi frame on the same MAC without Remote ID
        DeviceRegistry.report(
            Advert(air3sMac, Advert.Source.WIFI, -66, "", timestamp = now + 2_000L),
            emptyList(),
            DeviceIntel.Identity("WiFi access point", emptyList()),
            "DJI",
            null,
            geo,
            now + 2_000L,
            here = geo
        )
        val snap = KokohoPostureEngine.evaluate(ctx, now + 3_000L)
        val allThreats = (snap.activeThreats + snap.mapThreats).distinctBy { it.uuid }
        val groundAir3s = allThreats.filter { t ->
            !t.isDrone && (
                t.hardwareIdentifier?.contains(air3sMac, ignoreCase = true) == true ||
                    t.evidenceSources.any { it.facetKey.equals("hw:mac:$air3sMac", ignoreCase = true) }
                )
        }
        assertTrue("DJI Air 3S with Remote ID must NEVER dual-mint a ground hw:mac:* entity", groundAir3s.isEmpty())

        // 2. Uncorroborated Zebra ZQ520 printer with no agency token in name must NEVER be stamped as CITY_POLICE/COUNTY_SHERIFF
        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        ScanForegroundService.setLastFixForTest(fix)
        val zebraMac = "94:FB:29:11:22:33"
        DeviceRegistry.report(
            Advert(zebraMac, Advert.Source.BLE, -62, "ZQ520-TEST", timestamp = now + 10_000L),
            emptyList(),
            DeviceIntel.Identity("BLE peripheral", emptyList()),
            "Zebra Technologies",
            null,
            geo,
            now + 10_000L,
            here = geo
        )
        val zebraSnap = KokohoPostureEngine.evaluate(ctx, now + 11_000L)
        val zebraThreats = (zebraSnap.activeThreats + zebraSnap.mapThreats).distinctBy { it.uuid }
        assertTrue(
            "Uncorroborated Zebra printer without agency token in name must NEVER assert CITY_POLICE or COUNTY_SHERIFF",
            zebraThreats.none { it.agency == KokohoAgency.CITY_POLICE || it.agency == KokohoAgency.COUNTY_SHERIFF }
        )
    }
}
