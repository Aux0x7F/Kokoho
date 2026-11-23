package org.tucsoncommunity.kokoho.posture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokohoObjecthoodTest {

    @Test
    fun suppressedStationaryAndCommercialIspAreExcluded() {
        val cox = KokohoObjecthood.classifyObservation(
            KokohoObjecthood.RawObservation(
                facetKey = "hw:mac:82:DA:C2:E2:84:84",
                modality = "WIFI_PASSIVE_INFRA",
                ssidHint = "Cox WiFi by Spectrum",
                labelHint = "Suppressed Stationary/Cabinet Router",
                lat = 32.231,
                lon = -110.796,
                timestampMs = 1_000L,
                isStationaryOrCabinet = true,
                isFlagged = false
            )
        )
        assertTrue(cox is KokohoObjecthood.ClassificationVerdict.Excluded)
        assertFalse(cox.canPublishLiveRoomIngest)
    }

    @Test
    fun mobileUnattributedFleetRouterBecomesUnknownFleetRouterVehicle() {
        val router = KokohoObjecthood.classifyObservation(
            KokohoObjecthood.RawObservation(
                facetKey = "hw:mac:00:30:44:11:22:33",
                modality = "WIFI",
                ssidHint = null,
                labelHint = "Cradlepoint",
                lat = 32.22,
                lon = -110.97,
                timestampMs = 2_000L,
                isFleetRouterHardware = true,
                isFlagged = true
            )
        )
        assertEquals(
            KokohoObjecthood.ClassificationVerdict.UnknownFleetRouter(
                KokohoObjecthood.DeviceEstimate.FLEET_ROUTER,
                KokohoObjecthood.EntityNode.VEHICLE
            ),
            router
        )
        assertTrue(router.canPublishLiveRoomIngest)
    }

    @Test
    fun rawTpmsIsBackgroundOnlyUntilDirectlyAttestedToVehicleAgency() {
        val rawTpms = KokohoObjecthood.classifyObservation(
            KokohoObjecthood.RawObservation(
                facetKey = "hw:kit:tpms:schrader:abc123",
                modality = "TPMS_CANDIDATE",
                ssidHint = "Schrader abc123",
                labelHint = "Vehicle TPMS",
                lat = 32.22,
                lon = -110.97,
                timestampMs = 3_000L,
                isFlagged = false
            )
        )
        assertTrue(rawTpms is KokohoObjecthood.ClassificationVerdict.BackgroundOnly)
        assertFalse(rawTpms.canPublishLiveRoomIngest)

        val attestedTpms = KokohoObjecthood.classifyObservation(
            KokohoObjecthood.RawObservation(
                facetKey = "hw:kit:tpms:schrader:abc123",
                modality = "TPMS",
                ssidHint = "Schrader abc123",
                labelHint = "Vehicle TPMS",
                lat = 32.22,
                lon = -110.97,
                timestampMs = 4_000L,
                attestedVehicleUid = "veh-001",
                attestedAgency = KokohoObjecthood.AgencyNode.ICE,
                isFlagged = true
            )
        )
        assertEquals(
            KokohoObjecthood.ClassificationVerdict.Attributed(
                KokohoObjecthood.AgencyNode.ICE,
                KokohoObjecthood.EntityNode.VEHICLE,
                KokohoObjecthood.DeviceEstimate.TPMS_SENSOR
            ),
            attestedTpms
        )
    }

    @Test
    fun encounterStoryElevatesToTrackedAcrossMovingHighwayLocationsAndSeparatesAgentFromVehicle() {
        val tracker = KokohoObjecthood.EncounterStoryTracker()
        // Encounter 1 at location A: suspicious fleet router + 4 TPMS
        val e1 = tracker.recordEncounter(
            entityId = "veh-susp-1",
            agency = KokohoObjecthood.AgencyNode.UNKNOWN,
            entityType = KokohoObjecthood.EntityNode.VEHICLE,
            facets = setOf("router:aa", "tpms:1", "tpms:2", "tpms:3", "tpms:4"),
            lat = 32.2200,
            lon = -110.9700,
            nowMs = 10_000L
        )
        assertEquals(KokohoObjecthood.EncounterPosture.SUSPICIOUS, e1.posture)

        // Encounter 2 ~1.1km away: router dropped out, but 3 TPMS still match -> links to same entity & elevates to TRACKED!
        val e2 = tracker.recordEncounter(
            entityId = "veh-new-window",
            agency = KokohoObjecthood.AgencyNode.UNKNOWN,
            entityType = KokohoObjecthood.EntityNode.VEHICLE,
            facets = setOf("tpms:1", "tpms:2", "tpms:3"),
            lat = 32.2300,
            lon = -110.9700,
            nowMs = 90_000L
        )
        assertEquals("veh-susp-1", e2.entityId)
        assertEquals(KokohoObjecthood.EncounterPosture.TRACKED, e2.posture)
        assertEquals(2, tracker.storyFor("veh-susp-1").size)

        // Agent entity (Axon BWC) stays separate from Vehicle entity so switching cars never corrupts vehicle facets
        val ag1 = tracker.recordEncounter(
            entityId = "agent-bwc-9",
            agency = KokohoObjecthood.AgencyNode.ICE,
            entityType = KokohoObjecthood.EntityNode.AGENT,
            facets = setOf("bwc:99"),
            lat = 32.2300,
            lon = -110.9700,
            nowMs = 90_000L
        )
        assertEquals("agent-bwc-9", ag1.entityId)
        assertEquals(KokohoObjecthood.EntityNode.AGENT, ag1.entityType)
    }

    @Test
    fun canonicalAgencyTaxonomyParityWithHub() {
        // Every canonical Hub AgencyCategory code must round-trip 1:1 on Android
        val canonical = listOf(
            "DHS_CBP", "DHS_ICE", "DHS_HSI", "DHS_AMO", "DHS_FPS", "DHS_INTEROP",
            "FBI", "DEA", "USMS", "DOJ", "FEDERAL",
            "AZDPS", "SHERIFF", "POLICE",
            "DRONE", "FIRE", "SAR",
            "MILITARY", "SUSPICIOUS", "UNKNOWN"
        )
        for (code in canonical) {
            val ag = KokohoAgency.fromCode(code)
            assertNotNull("Canonical Hub code $code must resolve on Android", ag)
            assertEquals(code, ag!!.id)
        }
        // US Navy / USMC / USAF / Army NG NEVER coerce to DHS_INTEROP ("Likely Federal")
        for (mil in listOf("DOD_USN_USMC", "DOD_USAF", "DOD_ARMY_NG", "DOD_OTHER", "USMC", "US NAVY", "MILITARY")) {
            val ag = KokohoAgency.fromCode(mil)
            assertEquals(KokohoAgency.MILITARY, ag)
            assertFalse("MILITARY must never be isDhs", ag!!.isDhs)
        }
        assertEquals(KokohoAgency.AZDPS, KokohoAgency.fromCode("ARIZONA DEPARTMENT OF PUBLIC SAFETY"))
        assertNull("Unrecognized bogus code returns null (callers default to UNKNOWN, never DHS_INTEROP)", KokohoAgency.fromCode("BOGUS_XYZ"))
    }
}
