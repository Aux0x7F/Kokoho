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
        // Every canonical Ontology v2 Hub AgencyCategory code must round-trip 1:1 on Android
        val canonical = listOf(
            "DHS_CBP", "DHS_ICE", "DHS_HSI", "DHS_AMO", "DHS_FPS", "DHS_INTEROP",
            "FBI", "DEA", "USMS", "DOJ", "FEDERAL",
            "STATE_POLICE", "COUNTY_SHERIFF", "CITY_POLICE",
            "DRONE", "FIRE", "SAR",
            "MILITARY", "SUSPICIOUS", "UNKNOWN"
        )
        for (code in canonical) {
            val ag = KokohoAgency.fromCode(code)
            assertNotNull("Canonical Hub code $code must resolve on Android", ag)
            assertEquals(code, ag!!.id)
        }
        // Legacy v1 codes normalize deterministically to Ontology v2 canonical codes
        assertEquals(KokohoAgency.STATE_POLICE, KokohoAgency.fromCode("AZDPS"))
        assertEquals(KokohoAgency.COUNTY_SHERIFF, KokohoAgency.fromCode("SHERIFF"))
        assertEquals(KokohoAgency.CITY_POLICE, KokohoAgency.fromCode("POLICE"))
        // US Navy / USMC / USAF / Army NG NEVER coerce to DHS_INTEROP ("Likely Federal")
        for (mil in listOf("DOD_USN_USMC", "DOD_USAF", "DOD_ARMY_NG", "DOD_OTHER", "USMC", "US NAVY", "MILITARY")) {
            val ag = KokohoAgency.fromCode(mil)
            assertEquals(KokohoAgency.MILITARY, ag)
            assertFalse("MILITARY must never be isDhs", ag!!.isDhs)
        }
        assertEquals(KokohoAgency.AZDPS, KokohoAgency.fromCode("ARIZONA DEPARTMENT OF PUBLIC SAFETY"))
        assertNull("Unrecognized bogus code returns null (callers default to UNKNOWN, never DHS_INTEROP)", KokohoAgency.fromCode("BOGUS_XYZ"))
    }

    @Test
    fun holdingTrusteesAndGenericCorporateAircraftRequireExactAgencyMatch() {
        // 1. Unattributed TVPX / BANK OF UTAH / WILMINGTON TRUST / WELLS FARGO / U S BANK / AIRCRAFT GUARANTY
        //    and generic TRUST / TRUSTEE / LEASING / HOLDINGS aircraft (even King Air, PC-12, Cessna) MUST return null
        val civilianTrusteeCases = listOf(
            Triple("TVPX AIRCRAFT SOLUTIONS INC TRUSTEE", "N11898", "PC12" to "a04d9f"),
            Triple("TVPX AIRCRAFT SOLUTIONS", "N106AN", "C208" to "a01b0b"),
            Triple("TVPX AIRCRAFT SOLUTIONS", "N700TV", "King Air B350" to "a99001"),
            Triple("BANK OF UTAH TRUSTEE", "N130BD", "B350" to "a07b4e"),
            Triple("BANK OF UTAH TRUSTEE", "N175AC", "PC-12" to "a12bc3"),
            Triple("BANK OF UTAH TRUSTEE", "N818BU", "C182" to "a99002"),
            Triple("WILMINGTON TRUST CO TRUSTEE", "N550WT", "B350" to "a99003"),
            Triple("WELLS FARGO BANK NORTHWEST NA TRUSTEE", "N650WF", "PC12" to "a99004"),
            Triple("U S BANK NA TRUSTEE", "N750UB", "C206" to "a99005"),
            Triple("AIRCRAFT GUARANTY CORP TRUSTEE", "N850AG", "BE20" to "a99006"),
            Triple("DESERT SKY HOLDINGS LLC", "N901DS", "King Air" to "a99007"),
            Triple("APEX AVIATION LEASING INC", "N902AP", "Cessna 208" to "a99008"),
            Triple("PINNACLE AIRCRAFT TRUST", "N903PT", "PC12" to "a99009")
        )
        for ((owner, tail, modelAndHex) in civilianTrusteeCases) {
            val (model, hex) = modelAndHex
            assertNull(
                "Unattributed $owner ($tail, $model) must return null (never standalone SUSPICIOUS/DHS_AMO)",
                KokohoSignatures.classifyAircraftAgency(
                    owner = owner,
                    registration = tail,
                    callsign = tail,
                    hitLabel = null,
                    type = model,
                    hex = hex,
                    speedKt = 145.0,
                    isCircling = false
                )
            )
        }

        // 2. Exact-matched agency ICAO hex in KokohoReferenceTables STILL resolves to its agency even under a trustee name
        assertEquals(
            KokohoAgency.DHS_AMO,
            KokohoSignatures.classifyAircraftAgency(
                owner = "TVPX AIRCRAFT SOLUTIONS INC TRUSTEE",
                registration = "N999TV",
                callsign = null,
                hitLabel = null,
                type = "B350",
                hex = "a022e9",
                speedKt = 160.0,
                isCircling = false
            )
        )
        assertEquals(
            KokohoAgency.POLICE,
            KokohoSignatures.classifyAircraftAgency(
                owner = "BANK OF UTAH TRUSTEE",
                registration = "N888BU",
                callsign = null,
                hitLabel = null,
                type = "B06",
                hex = "a32f77",
                speedKt = 95.0,
                isCircling = false
            )
        )

        // 3. Exact-matched agency tail/registration in KokohoReferenceTables STILL resolves to its agency
        assertEquals(
            KokohoAgency.DHS_AMO,
            KokohoSignatures.classifyAircraftAgency(
                owner = "TVPX AIRCRAFT SOLUTIONS",
                registration = "N142CS",
                callsign = "N142CS",
                hitLabel = null,
                type = "P3",
                hex = "a99999",
                speedKt = 190.0,
                isCircling = false
            )
        )
        assertEquals(
            KokohoAgency.POLICE,
            KokohoSignatures.classifyAircraftAgency(
                owner = "BANK OF UTAH TRUSTEE",
                registration = "N304PD",
                callsign = null,
                hitLabel = null,
                type = "B06",
                hex = null,
                speedKt = 90.0,
                isCircling = false
            )
        )
        assertEquals(
            KokohoAgency.AZDPS,
            KokohoSignatures.classifyAircraftAgency(
                owner = "BANK OF UTAH TRUSTEE",
                registration = "N56AZ",
                callsign = null,
                hitLabel = null,
                type = "B407",
                hex = null,
                speedKt = 105.0,
                isCircling = false
            )
        )

        // 4. Named tactical/ISR contractors classify as DHS_AMO, while PMC operators (kokoho_aviation_rules.json) classify as MILITARY
        for (contractor in listOf(
            "OBRERO LEASING LLC",
            "PXW SERVICES LLC",
            "FVX RESEARCH INC",
            "DYNAMIC AVIATION GROUP INC",
            "LASAI AVIATION II LLC",
            "STRAIGHT FLIGHT INC"
        )) {
            assertEquals(
                "Named tactical/ISR contractor $contractor must classify as DHS_AMO",
                KokohoAgency.DHS_AMO,
                KokohoSignatures.classifyAircraftAgency(
                    owner = contractor,
                    registration = "N404KR",
                    callsign = "N404KR",
                    hitLabel = null,
                    type = "PC12",
                    hex = "a4bc12",
                    speedKt = 135.0,
                    isCircling = false
                )
            )
        }
        for (pmc in listOf(
            "SIERRA NEVADA CORP",
            "TENAX AEROSPACE LLC"
        )) {
            assertEquals(
                "Declarative PMC policy operator $pmc must classify as MILITARY",
                KokohoAgency.MILITARY,
                KokohoSignatures.classifyAircraftAgency(
                    owner = pmc,
                    registration = "N404KR",
                    callsign = "N404KR",
                    hitLabel = null,
                    type = "PC12",
                    hex = "a4bc12",
                    speedKt = 135.0,
                    isCircling = false
                )
            )
        }
        assertEquals(
            "True low-altitude 360-degree circling by an unattributed trustee airframe resolves to SUSPICIOUS (never DHS_AMO)",
            KokohoAgency.SUSPICIOUS,
            KokohoSignatures.classifyAircraftAgency(
                owner = "BANK OF UTAH TRUSTEE",
                registration = "N130BD",
                callsign = "N130BD",
                hitLabel = org.tucsoncommunity.kokoho.online.PoliceAircraft.CIRCLING,
                type = "B350",
                hex = "a07b4e",
                speedKt = 125.0,
                isCircling = true
            )
        )
    }

    @Test
    fun v140HexRes5DiskCsvAndFalsePositiveRfAndAircraftHygiene() {
        assertTrue("Native kokoho_graph v0.4.0 JNI must be loaded", KokohoGraphBridge.isNativeAvailable)
        val smallDisk = KokohoGraphBridge.hexRes5DiskCsv(32.2226, -110.9747, 20_000.0)
        val largeDisk = KokohoGraphBridge.hexRes5DiskCsv(32.2226, -110.9747, 65_000.0)
        val smallIds = smallDisk.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val largeIds = largeDisk.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue("hexRes5DiskCsv(20km) must return valid signed i64 hex IDs, got '$smallDisk'", smallIds.isNotEmpty())
        assertTrue(smallIds.all { it.toLongOrNull() != null })
        assertTrue("65km disk (${largeIds.size}) must cover strictly more hex_res5 cells than 20km (${smallIds.size})", largeIds.size > smallIds.size)

        // Solo unverified 806987500:ANY / 808625000:ANY / 171250000:ANY and PS-700/800-IN are suppressed in ledger
        for (badFacet in listOf(
            "rf:chan:806987500:ANY",
            "rf:chan:808625000:ANY",
            "rf:chan:171250000:ANY"
        )) {
            assertTrue(
                "Solo $badFacet must be suppressed by KokohoEntityLedger",
                KokohoEntityLedger.isSuppressedFalsePositiveRow("11111111-2222-4333-8444-555555555555", badFacet, "Tactical Radio")
            )
        }
        assertTrue(
            "Solo unverified PS-800-IN must be suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow("11111111-2222-4333-8444-555555555556", "rf:chan:807125000:ANY", "PS-800-IN", "RF_FM")
        )
        assertTrue(
            "Solo RF:CHAN:* row (even with P25 NAC) must be suppressed from durable ledger without vehicle/unit/witness anchor",
            KokohoEntityLedger.isSuppressedFalsePositiveRow("11111111-2222-4333-8444-555555555557", "rf:chan:807125000:293", "PS-800-IN", "rf:chan:807125000:293")
        )
        assertFalse(
            "P25 unit RID / LRRP row must NOT be suppressed in ledger",
            KokohoEntityLedger.isSuppressedFalsePositiveRow("11111111-2222-4333-8444-555555555559", "RID 4102", "P25 LRRP", "rf:rid:4102")
        )
        assertFalse(
            "Vehicle-colocated RF hit must NOT be suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow("11111111-2222-4333-8444-555555555558", "hw:mac:00:30:44:74:AB:80", "PS-800-IN", "hw:mac:00:30:44:74:AB:80 rf:chan:806987500:ANY")
        )
        assertNull("171.250 MHz VAMC repeater splatter without P25 NAC must not match", KokohoSignatures.matchFrequency(171_250_000L, snrDb = 42))
        assertNull("171.250 MHz VAMC splatter must be excluded from close-range federal band", KokohoSignatures.matchCloseRangeFederalBand(171_250_000L, 45))

        // Zero adsb:icao:<uuid> fabrication on non-6-char-hex strings
        assertTrue(
            "UUID string must never be fabricated into adsb:icao:<uuid>",
            KokohoSignatures.canonicalConfirmableFacetKeys(
                listOf("adsb:icao:01966a10-1234-7000-8000-abcdef012345"),
                "01966a10-1234-7000-8000-abcdef012345"
            ).none { it.startsWith("adsb:icao:") }
        )
        assertTrue(
            "Valid 6-char hex ICAO code continues to normalize cleanly",
            "adsb:icao:A83E12" in KokohoSignatures.canonicalConfirmableFacetKeys(listOf("adsb:icao:a83e12"))
        )
        assertTrue(
            "Aircraft rows must always be flagged by KokohoEntityLedger.isAircraftRow",
            KokohoEntityLedger.isAircraftRow(false, "HELICOPTER", null, false, emptyList())
        )
    }
}
