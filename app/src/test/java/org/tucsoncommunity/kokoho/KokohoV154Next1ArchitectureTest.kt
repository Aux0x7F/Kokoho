package org.tucsoncommunity.kokoho

import com.google.gson.Gson
import org.junit.Assert.assertEquals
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
}
