package org.tucsoncommunity.kokoho

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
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
import org.tucsoncommunity.kokoho.posture.ConfirmedFacetAuthorityRecord
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoFacetAuthority
import org.tucsoncommunity.kokoho.posture.KokohoGraphBridge
import org.tucsoncommunity.kokoho.posture.KokohoGraphIngestAdapter
import org.tucsoncommunity.kokoho.posture.KokohoGraphNative
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSightingsStore
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AbsoluteConfirmationPropagationTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kokoho_hub_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        KokohoWitnessStore.clearForTest(ctx)
        KokohoFacetAuthority.clearCacheForTest()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoSightingsStore.clearAll(ctx, synchronous = true)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
        ScanForegroundService.isRunning = false
        ScanForegroundService.setLastFixForTest(null)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
    }

    @After
    fun tearDown() {
        ScanForegroundService.isRunning = false
        ScanForegroundService.setLastFixForTest(null)
        KokohoPostureEngine.clearLocalState()
        KokohoSightingsStore.clearAll(ctx, synchronous = true)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoHubClient.clearCachedObjects()
        KokohoWitnessStore.clearForTest(ctx)
        KokohoFacetAuthority.clearCacheForTest()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        DeviceRegistry.clear()
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun makeLocation(lat: Double, lon: Double, timeMs: Long): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            time = timeMs
            speed = 0.0f
            accuracy = 5.0f
        }

    @Test
    fun confirmingBodycamRetroactivelyUpdatesEntitySightingsCatalogAndPersistsFacetMap() {
        val now = 1_797_200_000_000L
        val mac = "D8:1F:65:0A:36:AD"
        val facetKey = "hw:kit:bwc:$mac"
        val entityUuid = KokohoPostureEngine.deterministicUuidV5(facetKey)

        // Seed an unattributed SUSPICIOUS bodycam entity + historical sighting + evidence_catalog row
        val initialThreat = EvaluatedThreat(
            uuid = entityUuid,
            trackUuid = entityUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Unknown Agent",
            posture = PostureColor.YELLOW,
            overallConfidence = 62,
            classificationConfidence = 62,
            spatialConfidence = 70,
            estimatedDistanceM = 30,
            uncertaintyRadiusM = 35,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Axon Bodycam",
            evidenceSources = listOf(
                EvidenceBadge(
                    kind = "COMPANION_BODY_CAM",
                    facetKey = facetKey,
                    detail = "Axon Body 4 ($mac)",
                    weight = 0.85,
                    lastSeenMs = now - 3_600_000L
                )
            ),
            updatedAtMs = now - 3_600_000L,
            lat = 32.2226,
            lon = -110.9747,
            hardwareIdentifier = mac,
            capabilities = listOf("Bodycam"),
            shouldPersistLedger = true,
            whatCode = "BODYCAM"
        )
        KokohoEntityLedger.upsert(ctx, initialThreat, now - 3_600_000L)
        KokohoEntityLedger.flushForTest()
        KokohoSightingsStore.ingestEvaluation(
            context = ctx,
            delta = null,
            threats = listOf(initialThreat),
            nowMs = now - 3_600_000L,
            synchronous = true
        )
        KokohoSightingsStore.flushForTest()

        // Confirm the entity by UUID as APPROVED DHS_ICE sighting
        KokohoWitnessStore.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = entityUuid,
                entityUuid = entityUuid,
                agencyCode = "DHS_ICE",
                department = "ICE",
                notes = "Confirmed ICE officer wearing Axon Body 4",
                updatedAtMs = now,
                status = "APPROVED",
                reportKind = "SIGHTING",
                subjectKind = "AGENT",
                confidencePct = 100,
                suspicionRating = 1.0
            ),
            syncRemote = false
        )
        KokohoDatabaseV2.flushForTest()

        // 1. Entity in ledger and SQLite entities table must be DHS_ICE with class_conf = 100
        val updatedLedger = KokohoEntityLedger.findByUuid(ctx, entityUuid)
        assertNotNull("Expected entity in ledger", updatedLedger)
        assertEquals(KokohoAgency.DHS_ICE, updatedLedger!!.agency)
        assertEquals(100, updatedLedger.classificationConfidence)

        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        db.rawQuery(
            "SELECT agency_code, class_conf FROM entities WHERE uuid = ?",
            arrayOf(entityUuid)
        ).use { c ->
            assertTrue("Entity row must exist in kokoho_v2.db", c.moveToFirst())
            assertEquals("DHS_ICE", c.getString(0))
            assertEquals(100, c.getInt(1))
        }

        // 2. Retroactive location_sightings rows must have agency_code = DHS_ICE and supposition_pct = 100
        var sightingCount = 0
        db.rawQuery(
            "SELECT agency_code, supposition_pct FROM location_sightings WHERE entity_uuid = ? OR facet_key = ?",
            arrayOf(entityUuid, facetKey)
        ).use { c ->
            while (c.moveToNext()) {
                sightingCount++
                assertEquals("DHS_ICE", c.getString(0))
                assertEquals(100, c.getInt(1))
            }
        }
        assertTrue("Expected retroactive location_sightings rows to be updated", sightingCount >= 1)

        // 3. evidence_catalog row must have agency_hint = DHS_ICE
        db.rawQuery(
            "SELECT agency_hint FROM evidence_catalog WHERE facet_key = ?",
            arrayOf(facetKey)
        ).use { c ->
            assertTrue("Expected evidence_catalog row for $facetKey", c.moveToFirst())
            assertEquals("DHS_ICE", c.getString(0))
        }

        // 4. Durable confirmedFacetAgency persists across in-memory cache reload
        assertEquals(
            "DHS_ICE",
            KokohoWitnessStore.lookupConfirmedAgencyForHardware(ctx, facetKey, mac, null)
        )
        KokohoWitnessStore.clearInMemoryCaches()
        KokohoSignatures.ensureLoaded(ctx)
        assertEquals(
            "DHS_ICE",
            KokohoWitnessStore.lookupConfirmedAgencyForHardware(ctx, facetKey, mac, null)
        )
        assertEquals(
            "DHS_ICE",
            KokohoWitnessStore.lookupConfirmedAgencyForHardware(ctx, null, mac, null)
        )
        // Ambient TPMS sensors must never inherit confirmed hardware agency
        assertNull(
            KokohoWitnessStore.lookupConfirmedAgencyForHardware(ctx, "hw:kit:tpms:FORD:123456", null, null)
        )
    }

    @Test
    fun futureRawBleScanOfConfirmedBodycamEmitsExactAgencyAndValidatorConfirmed() {
        val now = 1_797_210_000_000L
        val mac = "D8:1F:65:0A:36:AD"
        val facetKey = "hw:kit:bwc:$mac"

        // Record confirmation (simulating a past session) and clear RAM caches to test cold reload
        KokohoWitnessStore.recordConfirmedHardwareAgency(
            context = ctx,
            facetKeys = listOf(facetKey),
            agencyCode = "DHS_ICE",
            entityUuid = KokohoPostureEngine.deterministicUuidV5(facetKey)
        )
        KokohoWitnessStore.clearInMemoryCaches()
        KokohoSignatures.ensureLoaded(ctx)

        // Weeks later: brand-new raw BLE scan of the Axon bodycam MAC
        val futureTs = now + 14L * 24L * 3_600_000L
        val loc = makeLocation(32.2300, -110.9700, futureTs)
        val geo = DeviceRegistry.GeoSample(futureTs, 32.2300, -110.9700)
        val bwcAdv = Advert(
            mac = mac,
            source = Advert.Source.BLE,
            rssi = -78,
            name = "Axon Body 4",
            manufacturerData = mapOf(0x067C to byteArrayOf(0x01, 0x02)),
            timestamp = futureTs
        )
        DeviceRegistry.report(
            bwcAdv,
            emptyList(),
            DeviceIntel.Identity("Axon Bodycam", emptyList()),
            "Axon Enterprise",
            null,
            geo,
            futureTs,
            here = geo
        )
        val snap = DeviceRegistry.get(mac)!!
        val norm = KokohoSignatures.normalizeMac(snap.mac)
        val grp = KokohoSignatures.routerRadioGroupKey(norm)
        val batch = ArrayList<KokohoGraphBridge.Observation>()
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = futureTs,
            userLoc = loc,
            observerSpeedMps = 0.0,
            localDevices = listOf(snap),
            snapshotsByGroup = mapOf(grp to listOf(snap)),
            snapshotsByNormMac = mapOf(norm to snap),
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = batch
        )

        val bwcObs = batch.single()
        assertEquals(facetKey, bwcObs.emitterKey)
        assertEquals(KokohoGraphBridge.EmitterKind.BODYCAM, bwcObs.emitterKind)
        assertEquals("DHS_ICE", bwcObs.exactAgencyCode)
        assertTrue("Confirmed bodycam must emit isValidatorConfirmed = true", bwcObs.isValidatorConfirmed)
    }

    @Test
    fun hubConfirmedBodycamRegistersMacForFutureOfflineScansAndPropagatesRetroactively() {
        val now = 1_797_220_000_000L
        val mac = "D8:1F:65:0A:36:AD"
        val facetKey = "hw:kit:bwc:$mac"
        val hubUuid = "11111111-2222-5333-8444-555555555555"

        // Pre-seed an older unattributed local sighting for the same MAC
        val olderThreat = EvaluatedThreat(
            uuid = hubUuid,
            trackUuid = hubUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Unknown Agent",
            posture = PostureColor.YELLOW,
            overallConfidence = 58,
            classificationConfidence = 58,
            spatialConfidence = 64,
            estimatedDistanceM = 40,
            uncertaintyRadiusM = 40,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Axon Bodycam",
            evidenceSources = listOf(
                EvidenceBadge("COMPANION_BODY_CAM", facetKey, "Axon Body 4 ($mac)", 0.85, now - 7_200_000L)
            ),
            updatedAtMs = now - 7_200_000L,
            lat = 32.2226,
            lon = -110.9747,
            hardwareIdentifier = mac,
            capabilities = listOf("Bodycam"),
            shouldPersistLedger = true,
            whatCode = "BODYCAM"
        )
        KokohoSightingsStore.ingestEvaluation(ctx, null, listOf(olderThreat), now - 7_200_000L, synchronous = true)
        KokohoSightingsStore.flushForTest()

        // Sync a CONFIRMED DHS_ICE bodycam from Hub /v1/trends
        val trendsJson = """
            {
              "server_time_ms": $now,
              "catalog_revision": 42,
              "entities": [
                {
                  "entity_uuid": "$hubUuid",
                  "primary_facet_key": "$facetKey",
                  "facets": ["$facetKey"],
                  "category": "DHS_ICE",
                  "label": "Confirmed ICE Bodycam",
                  "what_code": "BODYCAM",
                  "epistemic_status": "CONFIRMED",
                  "last_seen_ms": $now,
                  "estimated_lat": 32.2226,
                  "estimated_lon": -110.9747,
                  "uncertainty_radius_m": 25.0,
                  "sighting_count": 3,
                  "corroboration_count": 2,
                  "threat_level": 4
                }
              ],
              "tracks": [],
              "heatmap_cells": []
            }
        """.trimIndent()
        KokohoHubClient.applyTrendsSnapshotBody(
            app = ctx,
            body = trendsJson,
            nowMs = now,
            minThreat = 1,
            includeMilitary = false,
            explicitWindowMs = null
        )
        KokohoDatabaseV2.flushForTest()

        // Retroactive local sightings and evidence_catalog must now reflect DHS_ICE + 100%
        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        db.rawQuery(
            "SELECT agency_code, supposition_pct FROM location_sightings WHERE entity_uuid = ? OR facet_key = ?",
            arrayOf(hubUuid, facetKey)
        ).use { c ->
            assertTrue("Expected sighting rows after Hub sync", c.moveToFirst())
            do {
                assertEquals("DHS_ICE", c.getString(0))
                assertEquals(100, c.getInt(1))
            } while (c.moveToNext())
        }
        db.rawQuery(
            "SELECT agency_hint FROM evidence_catalog WHERE facet_key = ?",
            arrayOf(facetKey)
        ).use { c ->
            assertTrue("Expected catalog row after Hub sync", c.moveToFirst())
            assertEquals("DHS_ICE", c.getString(0))
        }

        // Simulate offline future session (clear Hub cache & witness RAM caches)
        KokohoHubClient.clearCachedObjects()
        KokohoWitnessStore.clearInMemoryCaches()
        KokohoSignatures.ensureLoaded(ctx)

        val offlineTs = now + 86_400_000L
        val loc = makeLocation(32.2400, -110.9600, offlineTs)
        val geo = DeviceRegistry.GeoSample(offlineTs, 32.2400, -110.9600)
        val adv = Advert(
            mac = mac,
            source = Advert.Source.BLE,
            rssi = -74,
            name = "Axon Body 4",
            manufacturerData = mapOf(0x067C to byteArrayOf(0x01, 0x02)),
            timestamp = offlineTs
        )
        DeviceRegistry.report(
            adv,
            emptyList(),
            DeviceIntel.Identity("Axon Bodycam", emptyList()),
            "Axon Enterprise",
            null,
            geo,
            offlineTs,
            here = geo
        )
        val snap = DeviceRegistry.get(mac)!!
        val norm = KokohoSignatures.normalizeMac(snap.mac)
        val grp = KokohoSignatures.routerRadioGroupKey(norm)
        val batch = ArrayList<KokohoGraphBridge.Observation>()
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = offlineTs,
            userLoc = loc,
            observerSpeedMps = 0.0,
            localDevices = listOf(snap),
            snapshotsByGroup = mapOf(grp to listOf(snap)),
            snapshotsByNormMac = mapOf(norm to snap),
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = batch
        )

        val obs = batch.single()
        assertEquals("DHS_ICE", obs.exactAgencyCode)
        assertTrue("Offline future scan of Hub-confirmed MAC must carry isValidatorConfirmed = true", obs.isValidatorConfirmed)
    }

    @Test
    fun confirmedIceBodycamFormatsWithCertaintyWhileUnattributedBodycamKeepsSuspiciousUnknownAgent() {
        val now = 1_797_230_000_000L
        val mac = "D8:1F:65:0A:36:AD"
        val facetKey = "hw:kit:bwc:$mac"
        val uuid = KokohoPostureEngine.deterministicUuidV5(facetKey)

        // 1. Unattributed SUSPICIOUS bodycam must keep "Suspicious Unknown Agent" unchanged
        val unattributedBodycam = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Unknown Agent",
            posture = PostureColor.YELLOW,
            overallConfidence = 60,
            classificationConfidence = 60,
            spatialConfidence = 65,
            estimatedDistanceM = 25,
            uncertaintyRadiusM = 30,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Axon Bodycam",
            evidenceSources = listOf(
                EvidenceBadge("COMPANION_BODY_CAM", facetKey, "Axon Body 4 ($mac)", 0.85, now)
            ),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            hardwareIdentifier = mac,
            capabilities = listOf("Bodycam"),
            whatCode = "BODYCAM"
        )
        assertEquals(
            "Suspicious Unknown Agent",
            KokohoTitleFormatter.formatHighestOrderTitle(unattributedBodycam, null)
        )

        // 2. Confirmed DHS_ICE bodycam via epistemicStatus = "CONFIRMED" must render "Confirmed ICE Bodycam"
        val confirmedHubBodycam = unattributedBodycam.copy(
            agency = KokohoAgency.DHS_ICE,
            classificationConfidence = 100,
            overallConfidence = 100,
            epistemicStatus = "CONFIRMED"
        )
        val hubTitle = KokohoTitleFormatter.formatHighestOrderTitle(confirmedHubBodycam, null)
        assertEquals("Confirmed ICE Bodycam", hubTitle)
        assertFalse(hubTitle.contains("Suspicious", ignoreCase = true))
        assertFalse(hubTitle.contains("Unattributed", ignoreCase = true))

        // 3. Confirmed DHS_ICE bodycam via APPROVED witness report (even if threat.agency is still SUSPICIOUS)
        val approvedWitness = WitnessReportRecord(
            targetKey = uuid,
            entityUuid = uuid,
            agencyCode = "DHS_ICE",
            department = "ICE",
            updatedAtMs = now,
            status = "APPROVED",
            reportKind = "SIGHTING",
            subjectKind = "AGENT",
            confidencePct = 100
        )
        val witnessTitle = KokohoTitleFormatter.formatHighestOrderTitle(unattributedBodycam, approvedWitness)
        assertEquals("Confirmed ICE Bodycam", witnessTitle)
        assertFalse(witnessTitle.contains("Suspicious", ignoreCase = true))
        assertFalse(witnessTitle.contains("Unattributed", ignoreCase = true))
    }

    @Test
    fun facetAuthorityMatrixViaLiveRustJniMatchesOntologyContract() {
        assertTrue("Host Rust JNI library must be loaded", KokohoGraphNative.isAvailable)

        val bwc = KokohoFacetAuthority.resolve("hw:kit:bwc:D8:1F:65:0A:36:AD")
        assertEquals("hw:kit:bwc:d8:1f:65:0a:36:ad", bwc.facetKeyNorm)
        assertEquals("facet:bwc_mac", bwc.ruleId)
        assertEquals("ISSUED_GEAR", bwc.identityScope)
        assertEquals("SAME_ENTITY", bwc.entityContinuity)
        assertEquals("ABSOLUTE", bwc.agencyInheritance)
        assertTrue(bwc.isAbsoluteAgency)
        assertTrue(bwc.isSameEntity)
        assertTrue(bwc.isPersistentIdentity)
        assertTrue(bwc.isPublicSyncSafe)

        val tg = KokohoFacetAuthority.resolve("rf:tg:45120")
        assertEquals("rf:tg:45120", tg.facetKeyNorm)
        assertEquals("ABSOLUTE", tg.agencyInheritance)
        assertEquals("NEVER_MERGE", tg.entityContinuity)
        assertTrue(tg.isAbsoluteAgency)
        assertFalse(tg.isSameEntity)
        assertTrue(tg.isPublicSyncSafe)

        val trunkedFreq = KokohoFacetAuthority.resolve("rf:freq:855987500")
        assertEquals("NONE", trunkedFreq.agencyInheritance)
        assertEquals("NEVER_MERGE", trunkedFreq.entityContinuity)
        assertFalse(trunkedFreq.isAbsoluteAgency)
        assertNotNull(trunkedFreq.rejectedReason)

        val convFreq = KokohoFacetAuthority.resolve("rf:freq:165237500")
        assertEquals("PRIOR_ONLY", convFreq.agencyInheritance)
        assertEquals("NEVER_MERGE", convFreq.entityContinuity)
        assertFalse(convFreq.isAbsoluteAgency)

        val plate = KokohoFacetAuthority.resolve("plate:AZ:XYZ123")
        assertEquals("ABSOLUTE", plate.agencyInheritance)
        assertEquals("PLATE", plate.identityScope)
        assertEquals("PLATE_MOUNT_RELATIONAL", plate.crossLinkMode)
        assertTrue(plate.isPlateMountRelational)
        assertTrue(plate.isPublicSyncSafe)

        val laaBwc = KokohoFacetAuthority.resolve("hw:kit:bwc:02:11:22:33:44:55")
        assertEquals("NONE", laaBwc.agencyInheritance)
        assertFalse(laaBwc.isAbsoluteAgency)
        assertEquals("locally_administered_mac", laaBwc.rejectedReason)

        val laaBle = KokohoFacetAuthority.resolve("ble:7A:11:22:33:44:55")
        assertEquals("NONE", laaBle.agencyInheritance)
        assertFalse(laaBle.isAbsoluteAgency)
        assertNotNull(laaBle.rejectedReason)

        val mlat = KokohoFacetAuthority.resolve("adsb:icao:~a1b2c3")
        assertEquals("NONE", mlat.agencyInheritance)
        assertFalse(mlat.isAbsoluteAgency)
        assertEquals("dynamic_mlat_icao", mlat.rejectedReason)

        val tpms = KokohoFacetAuthority.resolve("hw:kit:tpms:FORD:1234ABCD")
        assertEquals("NONE", tpms.agencyInheritance)
        assertFalse(tpms.isAbsoluteAgency)

        val oui = KokohoFacetAuthority.resolve("hw:oui:00:30:44")
        assertEquals("NONE", oui.agencyInheritance)
        assertFalse(oui.isAbsoluteAgency)

        val face = KokohoFacetAuthority.resolve("face:agent_007")
        assertTrue(face.isAbsoluteAgency)
        assertTrue(face.isSameEntity)
        assertFalse("Biometric face facets must never be public sync safe", face.isPublicSyncSafe)
    }

    @Test
    fun mergeRemoteFacetAuthorityHydratesPropagatesAndHonorsMonotonicExoneration() {
        val now = 1_797_240_000_000L
        val mac = "D8:1F:65:0A:35:E3"
        val facetKey = "hw:kit:bwc:$mac"
        val entityUuid = KokohoPostureEngine.deterministicUuidV5(facetKey)

        // Seed an older unattributed sighting in SQLite
        val unattr = EvaluatedThreat(
            uuid = entityUuid,
            trackUuid = entityUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Unknown Agent",
            posture = PostureColor.YELLOW,
            overallConfidence = 55,
            classificationConfidence = 55,
            spatialConfidence = 60,
            estimatedDistanceM = 35,
            uncertaintyRadiusM = 35,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Axon Bodycam",
            evidenceSources = listOf(
                EvidenceBadge("COMPANION_BODY_CAM", facetKey, "Axon Body 4 ($mac)", 0.85, now - 10L * 86_400_000L)
            ),
            updatedAtMs = now - 10L * 86_400_000L,
            lat = 32.2226,
            lon = -110.9747,
            hardwareIdentifier = mac,
            capabilities = listOf("Bodycam"),
            shouldPersistLedger = true,
            whatCode = "BODYCAM"
        )
        KokohoSightingsStore.ingestEvaluation(ctx, null, listOf(unattr), now - 10L * 86_400_000L, synchronous = true)
        KokohoSightingsStore.flushForTest()

        // Hydrate via Hub /v1/authority/facets JSON payload (including rejected non-identity noise that must be ignored)
        val authorityJson = """
            {
              "schema_version": "3.1.0",
              "version_ms": $now,
              "count": 4,
              "entries": [
                {
                  "facet_key_norm": "hw:kit:bwc:d8:1f:65:0a:35:e3",
                  "rule_id": "facet:bwc_mac",
                  "identity_scope": "ISSUED_GEAR",
                  "entity_continuity": "SAME_ENTITY",
                  "agency_inheritance": "ABSOLUTE",
                  "cross_link_mode": "SOFT_AGENT_OR_VEHICLE",
                  "verdict": "CONFIRMED",
                  "agency_code": "DHS_ICE",
                  "entity_uuid": "$entityUuid",
                  "witness_target_key": "$entityUuid",
                  "updated_at_ms": ${now - 1000L}
                },
                {
                  "facet_key_norm": "rf:tg:45120",
                  "rule_id": "facet:rf_talkgroup",
                  "identity_scope": "ORG_CHANNEL",
                  "entity_continuity": "NEVER_MERGE",
                  "agency_inheritance": "ABSOLUTE",
                  "cross_link_mode": "NONE",
                  "verdict": "CONFIRMED",
                  "agency_code": "DHS_CBP",
                  "entity_uuid": "",
                  "witness_target_key": "rf:tg:45120",
                  "updated_at_ms": ${now - 1000L}
                },
                {
                  "facet_key_norm": "hw:kit:tpms:ford:123456",
                  "verdict": "CONFIRMED",
                  "agency_code": "DHS_ICE",
                  "updated_at_ms": $now
                },
                {
                  "facet_key_norm": "hw:oui:00:30:44",
                  "verdict": "CONFIRMED",
                  "agency_code": "DHS_ICE",
                  "updated_at_ms": $now
                }
              ]
            }
        """.trimIndent()

        val merged = KokohoHubClient.applyFacetAuthorityBody(ctx, authorityJson, synchronous = true)
        KokohoDatabaseV2.flushForTest()
        assertEquals("Only the 2 absolute-authority facets must be stored", 2, merged)

        // Retroactive location_sightings must now show DHS_ICE + 100%
        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        db.rawQuery(
            "SELECT agency_code, supposition_pct FROM location_sightings WHERE entity_uuid = ? OR UPPER(facet_key) = UPPER(?)",
            arrayOf(entityUuid, facetKey)
        ).use { c ->
            assertTrue("Expected retroactive sighting rows", c.moveToFirst())
            do {
                assertEquals("DHS_ICE", c.getString(0))
                assertEquals(100, c.getInt(1))
            } while (c.moveToNext())
        }

        // Priority: SAME_ENTITY hardware beats NEVER_MERGE org channel
        val hit = KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf("rf:tg:45120", facetKey))
        assertNotNull(hit)
        assertEquals("DHS_ICE", hit!!.agencyCode)
        assertTrue(hit.isSameEntity)

        // Talkgroup-only lookup returns NEVER_MERGE authority
        val tgHit = KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf("rf:tg:45120"))
        assertNotNull(tgHit)
        assertEquals("DHS_CBP", tgHit!!.agencyCode)
        assertFalse(tgHit.isSameEntity)

        // Non-identity facets must not persist
        assertNull(KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf("hw:kit:tpms:ford:123456")))
        assertNull(KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf("hw:oui:00:30:44")))

        // Newer EXONERATED supersedes older CONFIRMED
        KokohoWitnessStore.mergeRemoteFacetAuthority(
            ctx,
            listOf(
                ConfirmedFacetAuthorityRecord(
                    facetKey = facetKey,
                    agencyCode = "UNKNOWN",
                    verdict = "EXONERATED",
                    entityUuid = entityUuid,
                    updatedAtMs = now + 5_000L
                )
            ),
            synchronous = true
        )
        assertTrue(KokohoWitnessStore.isFacetExonerated(ctx, listOf(facetKey), mac, entityUuid))
        assertNull(KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf(facetKey), mac, entityUuid))
        assertNull(KokohoWitnessStore.lookupConfirmedAgencyForHardware(ctx, facetKey, mac, entityUuid))

        // Older stale CONFIRMED must NOT overwrite newer EXONERATED
        KokohoWitnessStore.mergeRemoteFacetAuthority(
            ctx,
            listOf(
                ConfirmedFacetAuthorityRecord(
                    facetKey = facetKey,
                    agencyCode = "DHS_ICE",
                    verdict = "CONFIRMED",
                    entityUuid = entityUuid,
                    updatedAtMs = now + 1_000L
                )
            ),
            synchronous = true
        )
        assertNull(KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf(facetKey), mac, entityUuid))

        // Re-confirmed with even newer timestamp cleanly restores authority
        KokohoWitnessStore.mergeRemoteFacetAuthority(
            ctx,
            listOf(
                ConfirmedFacetAuthorityRecord(
                    facetKey = facetKey,
                    agencyCode = "DHS_ICE",
                    verdict = "CONFIRMED",
                    entityUuid = entityUuid,
                    updatedAtMs = now + 10_000L
                )
            ),
            synchronous = true
        )
        val reconfirmed = KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf(facetKey), mac, entityUuid)
        assertNotNull(reconfirmed)
        assertEquals("DHS_ICE", reconfirmed!!.agencyCode)
    }

    @Test
    fun singleSourceRustJniTitleFormatterParityAcrossAllCanonicalCases() {
        assertTrue("Host Rust JNI library must be loaded", KokohoGraphNative.isAvailable)
        val now = 1_797_250_000_000L

        fun baseThreat(
            agency: KokohoAgency,
            whatCode: String? = null,
            epistemicStatus: String? = null,
            conf: Int = 60,
            facets: List<EvidenceBadge> = emptyList(),
            caps: List<String> = emptyList(),
            label: String = "",
            summary: String = "",
            lat: Double? = 32.2226,
            lon: Double? = -110.9747
        ) = EvaluatedThreat(
            uuid = "test-title-uuid",
            trackUuid = "test-title-uuid",
            agency = agency,
            label = label,
            posture = PostureColor.YELLOW,
            overallConfidence = conf,
            classificationConfidence = conf,
            spatialConfidence = 70,
            estimatedDistanceM = 30,
            uncertaintyRadiusM = 30,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = summary,
            evidenceSources = facets,
            updatedAtMs = now,
            lat = lat,
            lon = lon,
            capabilities = caps,
            whatCode = whatCode,
            epistemicStatus = epistemicStatus
        )

        // 1. Confirmed ICE Bodycam
        val iceBwc = baseThreat(
            agency = KokohoAgency.DHS_ICE,
            whatCode = "BODYCAM",
            epistemicStatus = "CONFIRMED",
            conf = 100,
            facets = listOf(EvidenceBadge("COMPANION_BODY_CAM", "hw:kit:bwc:D8:1F:65:0A:35:E3", "Axon Body 4", 0.9, now)),
            caps = listOf("Bodycam")
        )
        assertEquals("Confirmed ICE Bodycam", KokohoTitleFormatter.formatHighestOrderTitle(iceBwc, null))

        // 2. Suspicious Unknown Agent
        val unattrAgent = baseThreat(
            agency = KokohoAgency.SUSPICIOUS,
            whatCode = "AGENT",
            facets = listOf(EvidenceBadge("COMPANION_BODY_CAM", "hw:kit:bwc:D8:1F:65:0A:35:E3", "Axon Body 4", 0.85, now)),
            caps = listOf("Bodycam")
        )
        assertEquals("Suspicious Unknown Agent", KokohoTitleFormatter.formatHighestOrderTitle(unattrAgent, null))

        // 3. Suspicious Unknown Vehicle
        val unattrVeh = baseThreat(
            agency = KokohoAgency.SUSPICIOUS,
            whatCode = "EQUIPPED_VEHICLE",
            facets = listOf(EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:12:34", "Fleet Router", 0.8, now))
        )
        assertEquals("Suspicious Unknown Vehicle", KokohoTitleFormatter.formatHighestOrderTitle(unattrVeh, null))

        // 4. Confirmed ICE: Veh #412 + zero double-prefixing
        val vehWitness = WitnessReportRecord(
            targetKey = "test-title-uuid",
            entityUuid = "test-title-uuid",
            agencyCode = "DHS_ICE",
            vehicleNumber = "412",
            status = "APPROVED",
            reportKind = "SIGHTING",
            subjectKind = "VEHICLE",
            updatedAtMs = now
        )
        assertEquals("Confirmed ICE: Veh #412", KokohoTitleFormatter.formatHighestOrderTitle(unattrVeh, vehWitness))

        val doublePrefixWitness = vehWitness.copy(vehicleNumber = "", agentName = "ICE Agent Smith")
        val noDouble = KokohoTitleFormatter.formatHighestOrderTitle(unattrVeh, doublePrefixWitness)
        assertEquals("Confirmed ICE: Agent Smith", noDouble)
        assertFalse(noDouble.contains("ICE ICE", ignoreCase = true))
        assertFalse(noDouble.contains("Confirmed Confirmed", ignoreCase = true))

        // 5. PCSD: Equipped Ford Vehicle
        val pcsdFord = baseThreat(
            agency = KokohoAgency.COUNTY_SHERIFF,
            whatCode = "EQUIPPED_VEHICLE",
            conf = 75,
            facets = listOf(
                EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:AB:CD", "PCSD Fleet Router", 0.85, now),
                EvidenceBadge("TPMS_CHASSIS", "hw:kit:tpms:ford:445566", "PCSD Vehicle TPMS Ford 445566", 0.75, now)
            ),
            summary = "PCSD Fleet Router"
        )
        assertEquals("PCSD: Equipped Ford Vehicle", KokohoTitleFormatter.formatHighestOrderTitle(pcsdFord, null))
    }

    @Test
    fun offlineFutureBodycamIngestAfterAuthoritySyncStaysConfirmedIce100Percent() {
        val now = 1_797_260_000_000L
        val mac = "D8:1F:65:0A:35:E4"
        val facetKey = "hw:kit:bwc:$mac"
        val entityUuid = KokohoPostureEngine.deterministicUuidV5(facetKey)

        // Hydrate from /v1/authority/facets (simulating a past online sync 30 days ago)
        val authorityJson = """
            {
              "schema_version": "3.1.0",
              "version_ms": $now,
              "count": 1,
              "entries": [
                {
                  "facet_key_norm": "hw:kit:bwc:d8:1f:65:0a:35:e4",
                  "rule_id": "facet:bwc_mac",
                  "identity_scope": "ISSUED_GEAR",
                  "entity_continuity": "SAME_ENTITY",
                  "agency_inheritance": "ABSOLUTE",
                  "cross_link_mode": "SOFT_AGENT_OR_VEHICLE",
                  "verdict": "CONFIRMED",
                  "agency_code": "DHS_ICE",
                  "entity_uuid": "$entityUuid",
                  "updated_at_ms": $now
                }
              ]
            }
        """.trimIndent()
        assertEquals(1, KokohoHubClient.applyFacetAuthorityBody(ctx, authorityJson, synchronous = true))
        KokohoDatabaseV2.flushForTest()

        // Completely offline 30 days later: wipe Hub cache & RAM caches and reload from SharedPreferences v2
        KokohoHubClient.clearCachedObjects()
        KokohoWitnessStore.clearInMemoryCaches()
        KokohoSignatures.ensureLoaded(ctx)

        val futureTs = now + 30L * 86_400_000L
        val loc = makeLocation(32.2350, -110.9650, futureTs)
        val geo = DeviceRegistry.GeoSample(futureTs, 32.2350, -110.9650)
        val adv = Advert(
            mac = mac,
            source = Advert.Source.BLE,
            rssi = -70,
            name = "Axon Body 4",
            manufacturerData = mapOf(0x067C to byteArrayOf(0x01, 0x02)),
            timestamp = futureTs
        )
        DeviceRegistry.report(
            adv,
            emptyList(),
            DeviceIntel.Identity("Axon Bodycam", emptyList()),
            "Axon Enterprise",
            null,
            geo,
            futureTs,
            here = geo
        )
        val snap = DeviceRegistry.get(mac)!!
        val norm = KokohoSignatures.normalizeMac(snap.mac)
        val grp = KokohoSignatures.routerRadioGroupKey(norm)
        val batch = ArrayList<KokohoGraphBridge.Observation>()
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = futureTs,
            userLoc = loc,
            observerSpeedMps = 0.0,
            localDevices = listOf(snap),
            snapshotsByGroup = mapOf(grp to listOf(snap)),
            snapshotsByNormMac = mapOf(norm to snap),
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = batch
        )
        val obs = batch.single()
        assertEquals(facetKey, obs.emitterKey)
        assertEquals("DHS_ICE", obs.exactAgencyCode)
        assertTrue(obs.isValidatorConfirmed)

        // Verify full threat evaluation / display resolves to Confirmed ICE Bodycam @ 100%
        val surfaced = EvaluatedThreat(
            uuid = entityUuid,
            trackUuid = entityUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Suspicious Unknown Agent",
            posture = PostureColor.YELLOW,
            overallConfidence = 55,
            classificationConfidence = 55,
            spatialConfidence = 70,
            estimatedDistanceM = 20,
            uncertaintyRadiusM = 25,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Axon Bodycam",
            evidenceSources = listOf(EvidenceBadge("COMPANION_BODY_CAM", facetKey, "Axon Body 4 ($mac)", 0.85, futureTs)),
            updatedAtMs = futureTs,
            lat = 32.2350,
            lon = -110.9650,
            hardwareIdentifier = mac,
            capabilities = listOf("Bodycam"),
            whatCode = "BODYCAM"
        )
        val authRecord = KokohoWitnessStore.lookupConfirmedAuthorityForFacets(ctx, listOf(facetKey), mac, entityUuid)
        assertNotNull(authRecord)
        assertEquals("DHS_ICE", authRecord!!.agencyCode)
        assertTrue(KokohoTitleFormatter.isExactEvidenceConfirmed(surfaced, null))
        assertEquals("Confirmed ICE Bodycam", KokohoTitleFormatter.formatHighestOrderTitle(surfaced, null))
    }
}
