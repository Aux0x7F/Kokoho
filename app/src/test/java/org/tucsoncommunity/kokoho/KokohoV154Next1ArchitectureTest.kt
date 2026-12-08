package org.tucsoncommunity.kokoho

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.EvidenceRefRecord
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoGraphBridge
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoV154Next1ArchitectureTest {

    @Test
    fun adsbTransponderEvidenceEnrichesOwnerCallsignModelAndMatchProvenance() {
        val threat = EvaluatedThreat(
            uuid = "ae163d44-ae36-515b-aa55-314fc622842e",
            trackUuid = "ae163d44-ae36-515b-aa55-314fc622842e",
            agency = KokohoAgency.DHS_ICE,
            label = "ICE Air Charter (Eastern Air Express · N917XA · B738)",
            posture = PostureColor.RED,
            overallConfidence = 92,
            classificationConfidence = 95,
            spatialConfidence = 90,
            estimatedDistanceM = 12000,
            uncertaintyRadiusM = 50,
            bearingDeg = 180,
            closingVelocityMps = null,
            updatedAtMs = 1_796_620_000_000L,
            recurrenceSummary = "Live ADS-B",
            evidenceSources = listOf(
                EvidenceBadge("ADSB_AIR", "adsb:icao:ACB2BA", "N917XA", 0.95, 1_796_620_000_000L),
                EvidenceBadge("META", "air:owner:EASTERN 737 ASSET HOLDINGS LLC", "", 0.5, 1_796_620_000_000L),
                EvidenceBadge("META", "air:callsign:BBQ9804", "", 0.5, 1_796_620_000_000L),
                EvidenceBadge("META", "air:model:B738", "", 0.5, 1_796_620_000_000L),
                EvidenceBadge("META", "air:match_source:ICE Air Charter (Eastern Air Express)", "", 0.5, 1_796_620_000_000L)
            ),
            lat = 33.69642,
            lon = -109.04102,
            isAircraft = true,
            aircraftHex = "ACB2BA",
            altitudeFtAgl = 36000
        )
        val baseRef = EvidenceRefRecord(
            refId = "evid:adsb_transponder",
            slots = mapOf("tail_registration" to "N917XA")
        )
        val enriched = OntologyEvidenceRenderer.resolveOrSynthesizeEvidenceRefs(
            existingRefs = listOf(baseRef),
            descriptors = emptyList(),
            badges = threat.evidenceSources,
            threat = threat,
            isSpanish = false
        )
        assertEquals(1, enriched.size)
        val slots = enriched[0].slots
        assertEquals("EASTERN 737 ASSET HOLDINGS LLC", slots["registered_owner"])
        assertEquals("BBQ9804", slots["callsign"])
        assertEquals("B738", slots["make_model"])
        assertEquals("ICE Air Charter (Eastern Air Express)", slots["match_source"])
    }

    @Test
    fun surfacedEntityDeserializesIntelligenceFacilityAndThreeLaneMotionCorridor() {
        val json = """
            {
              "entity_uuid": "01a247cd-083d-7529-b98e-83334754c3dd",
              "what_code": "EQUIPPED_VEHICLE",
              "who_code": "DHS_HSI",
              "agency_code": "DHS_HSI",
              "threat_level": 3,
              "is_intelligence_only": false,
              "motion_corridor": {
                "regime": "SLIDING_CORRIDOR",
                "terminal_heading_deg": 90.0,
                "samples": [
                  { "lat": 32.23622, "lon": -110.90354, "half_width_m": 4.2, "ts_ms": 1796613966000 },
                  { "lat": 32.23622, "lon": -110.89980, "half_width_m": 5.8, "ts_ms": 1796613991000 }
                ]
              }
            }
        """.trimIndent()
        val parsed = Gson().fromJson(json, KokohoGraphBridge.SurfacedEntity::class.java).normalized()
        val corr = parsed.motionCorridor
        assertNotNull(corr)
        assertEquals("SLIDING_CORRIDOR", corr!!.regime)
        assertEquals(90.0f, corr.terminalHeadingDeg!!, 0.01f)
        assertEquals(2, corr.samples.size)
        assertTrue(corr.samples.all { it.halfWidthM <= 6.0f })
    }

    @Test
    fun ledgerPreservesIntelligenceFacilityAndReconcilesEvolvingHubFusions() {
        KokohoEntityLedger.clearAll(null)
        val nowMs = 1_796_670_000_000L
        // 1. Intelligence suspected facility must NOT be rejected by isSuppressedFalsePositiveRow
        assertFalse(
            "Intelligence FACILITY puck must not be suppressed on Android",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "573033b5-4934-5d9e-b572-a5a7616fc1c5",
                hwRaw = "hw:mac:E6:55:B8:06:0B:39",
                summaryRaw = "HSI Suspected Facility",
                extraText = "ssid:HSI - Arizona - Staff ssid:DHS-WiFi what:FACILITY",
                whatCode = "FACILITY",
                isIntelligenceOnly = true
            )
        )
        // Visitor/guest facility SSID must remain suppressed
        assertTrue(
            "CBP_GUEST_M visitor SSID must stay suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "guest-ap-1",
                hwRaw = "hw:mac:00:18:0A:52:2C:01",
                summaryRaw = "CBP Facility",
                extraText = "ssid:CBP_GUEST_M",
                whatCode = "FACILITY",
                isIntelligenceOnly = false
            )
        )

        // 2. Seed 3 stale pre-reconsider EQUIPPED_VEHICLE rows (simulating old Broadway APs on device)
        val staleVeh1 = EvaluatedThreat(
            uuid = "fb73b1a3-418f-5b8c-8eaf-dc1118a504e5",
            trackUuid = "fb73b1a3-418f-5b8c-8eaf-dc1118a504e5",
            agency = KokohoAgency.DHS_HSI,
            label = "HSI Equipped Vehicle",
            posture = PostureColor.YELLOW,
            overallConfidence = 80,
            classificationConfidence = 80,
            spatialConfidence = 80,
            estimatedDistanceM = 9_999,
            uncertaintyRadiusM = 35,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "HSI Equipped Vehicle",
            evidenceSources = listOf(EvidenceBadge("WIFI", "hw:mac:E4:55:A8:05:FD:B7", "HSI", 0.8, nowMs)),
            updatedAtMs = nowMs,
            lat = 32.22159,
            lon = -110.87974,
            hardwareIdentifier = "hw:mac:E4:55:A8:05:FD:B7",
            whatCode = "EQUIPPED_VEHICLE",
            threatLevel = 4
        )
        val staleVeh2 = staleVeh1.copy(
            uuid = "04c4f438-2193-5a71-8f53-04e8906bd61b",
            trackUuid = "04c4f438-2193-5a71-8f53-04e8906bd61b",
            agency = KokohoAgency.FEDERAL,
            label = "Federal",
            recurrenceSummary = "Federal",
            evidenceSources = listOf(EvidenceBadge("WIFI", "hw:mac:AC:8B:A9:8B:C6:09", "DHS-WiFi", 0.8, nowMs)),
            hardwareIdentifier = "hw:mac:AC:8B:A9:8B:C6:09"
        )
        val localUnsynced = staleVeh1.copy(
            uuid = "local-only-unit-1",
            trackUuid = "local-only-unit-1",
            estimatedDistanceM = 45,
            hardwareIdentifier = "hw:mac:00:30:44:74:AA:BB",
            evidenceSources = listOf(EvidenceBadge("WIFI", "hw:mac:00:30:44:74:AA:BB", "PCSD", 0.9, nowMs))
        )
        KokohoEntityLedger.upsertBatch(null, listOf(staleVeh1, staleVeh2, localUnsynced), nowMs)
        assertEquals(3, KokohoEntityLedger.snapshotMemoryMirror(null).size)

        // 3. Hub evolves: fuses the Broadway APs into 1 authoritative FACILITY puck
        val fusedFacility = EvaluatedThreat(
            uuid = "573033b5-4934-5d9e-b572-a5a7616fc1c5",
            trackUuid = "573033b5-4934-5d9e-b572-a5a7616fc1c5",
            agency = KokohoAgency.DHS_HSI,
            label = "HSI Suspected Facility",
            posture = PostureColor.YELLOW,
            overallConfidence = 85,
            classificationConfidence = 85,
            spatialConfidence = 85,
            estimatedDistanceM = 9_999,
            uncertaintyRadiusM = 30,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "HSI Suspected Facility",
            evidenceSources = listOf(
                EvidenceBadge("WIFI", "hw:mac:E6:55:B8:06:0B:39", "HSI", 0.9, nowMs),
                EvidenceBadge("WIFI", "hw:mac:E4:55:A8:05:FD:B7", "HSI", 0.8, nowMs),
                EvidenceBadge("WIFI", "hw:mac:AC:8B:A9:8B:C6:09", "DHS-WiFi", 0.8, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.22155,
            lon = -110.88195,
            hardwareIdentifier = "hw:mac:E6:55:B8:06:0B:39",
            whatCode = "FACILITY",
            threatLevel = 2,
            isIntelligenceOnly = true
        )
        val removed = KokohoEntityLedger.reconcileAuthoritativeHubWindow(
            context = null,
            authoritativeThreats = listOf(fusedFacility),
            windowStartMs = 0L,
            nowMs = nowMs
        )
        assertTrue(removed.contains(staleVeh1.uuid))
        assertTrue(removed.contains(staleVeh2.uuid))
        assertFalse("Unsynced local detection must be preserved", removed.contains(localUnsynced.uuid))

        val after = KokohoEntityLedger.snapshotMemoryMirror(null)
        assertEquals(2, after.size)
        val facAfter = after[fusedFacility.uuid]!!
        assertEquals("FACILITY", facAfter.whatCode)
        assertEquals("HSI Suspected Facility", facAfter.label)
        assertTrue(facAfter.isIntelligenceOnly)
        KokohoEntityLedger.clearAll(null)
    }

    @Test
    fun suspectedFacilityUncertaintyRingHonestyAndConfirmedPinLock() {
        val gson = com.google.gson.Gson()
        val wireJson = """
            {
              "location_id": "loc:intel:suspected:dhs-hsi-322216--1108820",
              "title": "HSI Suspected Facility",
              "agency_code": "DHS_HSI",
              "lat": 32.22225,
              "lon": -110.88246,
              "address": "Near 5151 East Broadway Boulevard, Tucson, AZ",
              "description": "Suspected HSI facility emerged from 7 co-located Wi-Fi APs.",
              "location_group": "FEDERAL",
              "state_code": "AZ",
              "epistemic_status": "SUSPECTED",
              "evidence_facets": ["hw:mac:E4:55:A8:05:FD:B7", "ssid:HSI - Arizona - Staff"],
              "last_observed_ms": 1796700000000,
              "uncertainty_radius_m": 115.0,
              "position_mode": "UNCERTAINTY_RING",
              "building_confidence": 0.58,
              "candidate_buildings": ["5151 East Broadway Boulevard (58%)", "5150 E Broadway Plaza (19%)"]
            }
        """.trimIndent()
        val dto = gson.fromJson(wireJson, org.tucsoncommunity.kokoho.posture.PriorityVault.SyncedLocationDto::class.java)
        assertEquals("UNCERTAINTY_RING", dto.positionMode)
        assertEquals(115.0, dto.uncertaintyRadiusM ?: 0.0, 0.01)
        assertEquals(2, dto.candidateBuildings.size)

        val suspected = org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation(
            id = dto.locationId,
            title = dto.title,
            agencyCode = dto.agencyCode,
            lat = dto.lat,
            lon = dto.lon,
            address = dto.address,
            description = dto.description,
            locationGroup = dto.locationGroup,
            stateCode = dto.stateCode,
            epistemicStatus = dto.epistemicStatus,
            evidenceFacets = dto.evidenceFacets,
            lastObservedMs = dto.lastObservedMs,
            uncertaintyRadiusM = dto.uncertaintyRadiusM,
            positionMode = dto.positionMode,
            buildingConfidence = dto.buildingConfidence,
            candidateBuildings = dto.candidateBuildings
        )
        assertTrue(suspected.isSuspected)
        assertTrue(suspected.shouldShowUncertaintyRing)

        val confirmed = suspected.copy(
            epistemicStatus = "CONFIRMED",
            positionMode = "CONFIRMED_PIN",
            uncertaintyRadiusM = null,
            buildingConfidence = 1.0f
        )
        assertFalse(confirmed.isSuspected)
        assertFalse(confirmed.shouldShowUncertaintyRing)
    }
}
