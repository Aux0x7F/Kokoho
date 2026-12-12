package org.tucsoncommunity.kokoho.posture

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies Android Kotlin matches the single cross-language golden contract shared with
 * Rust (`kokoho-graph`, `kokoho-hub`) and JavaScript (`static/app.js`, `static/kokoho_taxonomy.js`),
 * plus guards critical Gson/JNI DTO keep-rule parity for R8-minified builds.
 */
class GoldenVectorsContractTest {

    private fun loadGoldenJson(): JsonObject {
        val candidates = listOf(
            File("C:/projects/TCO-guests/kokoho-hub/tests/golden/kokoho_golden_vectors.json"),
            File("../TCO-guests/kokoho-hub/tests/golden/kokoho_golden_vectors.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate kokoho_golden_vectors.json in ${candidates.map { it.absolutePath }}")
        return JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
    }

    @Test
    fun cautionPolicyMatchesSharedCrossLanguageGoldenVectors() {
        val root = loadGoldenJson().getAsJsonObject("caution_policy")
        assertEquals(CautionPolicy.DEFAULT_RADIUS_M, root.get("radius_default_m").asDouble, 0.001)

        val minThreat = root.getAsJsonObject("min_threat_by_caution")
        assertEquals(minThreat.get("Casual").asInt, CautionPolicy.minThreatForCaution("Casual"))
        assertEquals(minThreat.get("Attentive").asInt, CautionPolicy.minThreatForCaution("Attentive"))
        assertEquals(minThreat.get("Paranoid").asInt, CautionPolicy.minThreatForCaution("Paranoid"))

        val vectors = root.getAsJsonArray("vectors")
        assertTrue("Expected >= 24 caution vectors", vectors.size() >= 24)
        for (i in 0 until vectors.size()) {
            val v = vectors.get(i).asJsonObject
            val caution = v.get("caution").asString
            val threatLevel = v.get("threat_level").asInt
            val isConfirmed = v.get("is_confirmed").asBoolean
            val distanceM = v.get("distance_m").asDouble
            val radiusM = v.get("radius_m").asDouble
            val expectedAlert = v.get("alert").asBoolean
            val expectedShow = v.get("show_on_map").asBoolean

            val actual = CautionPolicy.evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = distanceM,
                radiusM = radiusM,
                cautionName = caution
            )
            assertEquals("Caution vector #$i ($caution T$threatLevel conf=$isConfirmed d=$distanceM) alert", expectedAlert, actual.alert)
            assertEquals("Caution vector #$i ($caution T$threatLevel conf=$isConfirmed d=$distanceM) showOnMap", expectedShow, actual.showOnMap)
        }
    }

    @Test
    fun agencyTaxonomyMatchesSharedCrossLanguageGoldenVectors() {
        val tax = loadGoldenJson().getAsJsonObject("agency_taxonomy")
        val canonical = tax.getAsJsonArray("canonical_codes")
        assertTrue("Canonical taxonomy must contain at least 20 codes", canonical.size() >= 20)
        for (i in 0 until canonical.size()) {
            val code = canonical.get(i).asString
            val parsed = KokohoAgency.fromCode(code)
            assertNotNull("Canonical code $code must parse", parsed)
            assertEquals(code, parsed!!.id)
        }

        val vectors = tax.getAsJsonArray("normalization_vectors")
        assertTrue("Expected >= 50 taxonomy vectors", vectors.size() >= 50)
        for (i in 0 until vectors.size()) {
            val v = vectors.get(i).asJsonObject
            val raw = v.get("raw").asString
            val expected = v.get("expected").asString
            val actual = (KokohoAgency.fromCode(raw) ?: KokohoAgency.UNKNOWN).id
            assertEquals("Taxonomy vector #$i raw='$raw'", expected, actual)
        }
    }

    @Test
    fun spatialResolutionMatchesSharedCrossLanguageGoldenVectors() {
        val spatial = loadGoldenJson().getAsJsonObject("spatial_resolution")
        val vectors = spatial.getAsJsonArray("vectors")
        assertTrue("Expected >= 8 spatial vectors", vectors.size() >= 8)
        for (i in 0 until vectors.size()) {
            val v = vectors.get(i).asJsonObject
            val expectedRes = v.get("expected").asString
            val parsed = SpatialResolution.fromWire(expectedRes)
            assertEquals("Spatial wire token $expectedRes must round-trip", expectedRes, parsed.name)
            val renderPuck = v.get("render_puck").asBoolean
            if (parsed == SpatialResolution.OBSERVER_RING) {
                assertEquals("OBSERVER_RING must never render a center puck", false, renderPuck)
            }
        }
    }

    @Test
    fun proguardRulesRetainCriticalJniAndGsonContracts() {
        val proguard = File("proguard-rules.pro").takeIf { it.exists() }
            ?: File("app/proguard-rules.pro")
        assertTrue("proguard-rules.pro must exist", proguard.exists())
        val rules = proguard.readText(Charsets.UTF_8)

        val requiredRules = listOf(
            "org.tucsoncommunity.kokoho.posture.KokohoGraphNative",
            "org.tucsoncommunity.kokoho.posture.EvidenceRefRecord",
            "org.tucsoncommunity.kokoho.posture.FlightPhaseInput",
            "org.tucsoncommunity.kokoho.posture.FlightPhaseAssessment",
            "org.tucsoncommunity.kokoho.posture.KokohoGraphBridge\$Observation",
            "org.tucsoncommunity.kokoho.posture.KokohoGraphBridge\$SurfacedEntity",
            "org.tucsoncommunity.kokoho.posture.KokohoHubClient\$RemoteTrendEntity",
            "org.tucsoncommunity.kokoho.posture.KokohoHubClient\$RemotePanicAlert",
            "org.tucsoncommunity.kokoho.posture.DeviceTrustManager\$AeadEnvelopeDto",
            "org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer\$EvidenceNodeSpecDto"
        )
        for (rule in requiredRules) {
            assertTrue("proguard-rules.pro must retain $rule", rules.contains(rule))
        }

        // Verify Gson round-trip of core JNI/Hub DTOs (including Wi-Fi SSID preservation).
        val gson = Gson()
        val obs = KokohoGraphBridge.Observation(
            timestampMs = 1_796_200_000_000L,
            emitterKey = "hw:mac:00:30:44:11:22:33",
            emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
            lat = 32.2226,
            lon = -110.9747,
            rssiDbm = -62,
            ssid = "IBR900-FLEET-04",
            labelHint = "Cradlepoint Router"
        )
        val roundTripped = gson.fromJson(gson.toJson(obs), KokohoGraphBridge.Observation::class.java)
        assertEquals(obs.emitterKey, roundTripped.emitterKey)
        assertEquals(obs.ssid, roundTripped.ssid)
        assertEquals(obs.emitterKind, roundTripped.emitterKind)
    }

    @Test
    fun flightPhaseMatchesSharedCrossLanguageGoldenVectorsViaJni() {
        assertTrue(
            "Host kokoho_graph JNI library must be loaded (${KokohoGraphNative.lastLoadError})",
            KokohoGraphBridge.isNativeAvailable
        )
        val section = loadGoldenJson().getAsJsonObject("flight_phase")
        val vectors = section.getAsJsonArray("vectors")
        assertTrue("Expected >= 4 flight_phase vectors", vectors.size() >= 4)

        for (i in 0 until vectors.size()) {
            val v = vectors.get(i).asJsonObject
            val id = v.get("id").asString
            val lat = v.get("lat").asDouble
            val lon = v.get("lon").asDouble
            val altMsl = v.get("alt_msl_ft")?.takeIf { !it.isJsonNull }?.asDouble
            val onGround = v.get("alt_baro_is_ground").asBoolean
            val gsKt = v.get("gs_kt")?.takeIf { !it.isJsonNull }?.asDouble
            val icaoType = v.get("icao_type")?.takeIf { !it.isJsonNull }?.asString
            val wasAirborne = v.get("was_recently_airborne").asBoolean

            val res = KokohoGraphBridge.evaluateFlightPhase(
                FlightPhaseInput(
                    lat = lat,
                    lon = lon,
                    altMslFt = altMsl,
                    altBaroIsGround = onGround,
                    gsKt = gsKt,
                    icaoType = icaoType,
                    wasRecentlyAirborne = wasAirborne
                )
            )
            assertEquals("flight_phase[$id] envelope", v.get("expected_envelope").asString, res.airframeEnvelope)
            assertEquals("flight_phase[$id] phase", v.get("expected_phase").asString, res.phase)
            assertEquals(
                "flight_phase[$id] shouldDiscardGrounded",
                v.get("expected_discard_grounded").asBoolean,
                res.shouldDiscardGrounded
            )

            // Verify PoliceAircraft.isGroundedOrParked delegates to the exact same elevation-aware model.
            val plane = org.tucsoncommunity.kokoho.online.PoliceAircraft.Plane(
                hex = "a05f12",
                callsign = null,
                registration = "N123PD",
                type = icaoType,
                owner = "Tucson Police Department",
                lat = lat,
                lon = lon,
                altitudeFt = altMsl?.toInt(),
                speedKt = gsKt,
                trackDeg = 90.0,
                military = false,
                onGround = onGround
            )
            assertEquals(
                "PoliceAircraft.isGroundedOrParked[$id]",
                v.get("expected_discard_grounded").asBoolean,
                org.tucsoncommunity.kokoho.online.PoliceAircraft.isGroundedOrParked(plane, wasAirborne)
            )
        }
    }

    @Test
    fun ontologyV3EvidenceMatchesSharedCrossLanguageGoldenVectorsAndPreservesWifiSsid() {
        assertTrue(
            "Host kokoho_graph JNI library must be loaded (${KokohoGraphNative.lastLoadError})",
            KokohoGraphBridge.isNativeAvailable
        )
        val ontoJson = KokohoGraphBridge.ontologyJson()
        assertTrue("JNI ontologyJson must contain evidence_nodes", ontoJson.contains("\"evidence_nodes\""))
        org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer.loadFromJson(ontoJson)

        val section = loadGoldenJson().getAsJsonObject("ontology_v3_evidence")
        val vectors = section.getAsJsonArray("vectors")
        assertTrue("Expected >= 4 ontology_v3_evidence vectors", vectors.size() >= 4)

        for (i in 0 until vectors.size()) {
            val v = vectors.get(i).asJsonObject
            val id = v.get("id").asString
            val slotsObj = v.getAsJsonObject("slots")
            val slotsMap = LinkedHashMap<String, String>()
            for ((k, el) in slotsObj.entrySet()) {
                if (!el.isJsonNull) slotsMap[k] = el.asString
            }
            val evRef = EvidenceRefRecord(
                refId = v.get("ref_id").asString,
                facetKey = v.get("facet_key").asString,
                tier = "1",
                slots = slotsMap
            )

            val vmEn = org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer.resolveViewModel(evRef, isSpanish = false)
            val vmEs = org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer.resolveViewModel(evRef, isSpanish = true)

            assertEquals("ontology_v3[$id] label_en", v.get("expected_label_en").asString, vmEn.label)
            assertEquals("ontology_v3[$id] label_es", v.get("expected_label_es").asString, vmEs.label)
            assertTrue("ontology_v3[$id] primarySlots non-empty", vmEn.primarySlots.isNotEmpty())
            assertEquals("ontology_v3[$id] first primary key", v.get("expected_first_primary_key").asString, vmEn.primarySlots[0].key)
            assertEquals("ontology_v3[$id] first primary en", v.get("expected_first_primary_en").asString, vmEn.primarySlots[0].value)
            assertEquals("ontology_v3[$id] first primary es", v.get("expected_first_primary_es").asString, vmEs.primarySlots[0].value)
            assertEquals("ontology_v3[$id] first primary missing", v.get("expected_first_primary_missing").asBoolean, vmEn.primarySlots[0].isMissing)

            v.getAsJsonObject("expected_slot_checks_en")?.entrySet()?.forEach { (slotKey, expectedEl) ->
                val actualSlot = vmEn.primarySlots.firstOrNull { it.key == slotKey }
                assertNotNull("ontology_v3[$id] missing expected en slot $slotKey", actualSlot)
                assertEquals("ontology_v3[$id] en slot $slotKey", expectedEl.asString, actualSlot!!.value)
            }
            v.getAsJsonObject("expected_slot_checks_es")?.entrySet()?.forEach { (slotKey, expectedEl) ->
                val actualSlot = vmEs.primarySlots.firstOrNull { it.key == slotKey }
                assertNotNull("ontology_v3[$id] missing expected es slot $slotKey", actualSlot)
                assertEquals("ontology_v3[$id] es slot $slotKey", expectedEl.asString, actualSlot!!.value)
            }
        }

        // Real JNI graph session end-to-end Wi-Fi SSID preservation vs hidden-SSID honesty
        KokohoGraphBridge.newSession().use { session ->
            assertTrue("JNI graph session must be valid", session.isValid)
            val t0 = 1_796_300_000_000L
            session.ingestBatch(
                listOf(
                    KokohoGraphBridge.Observation(
                        timestampMs = t0,
                        emitterKey = "hw:mac:00:30:44:74:AD:30",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2226,
                        lon = -110.9747,
                        rssiDbm = -62,
                        ssid = "IBR900-FLEET-04",
                        labelHint = "Cradlepoint"
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = t0,
                        emitterKey = "hw:mac:00:30:44:88:99:10",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2350,
                        lon = -110.9500,
                        rssiDbm = -66,
                        ssid = null,
                        labelHint = "Cradlepoint"
                    )
                ),
                t0
            )
            val snap = session.snapshot(t0 + 1_000L, "en")
            val withSsid = snap.entities.firstOrNull { ent ->
                ent.derivedCard.evidenceRefs.any {
                    it.refId == "evid:wifi_fleet_router" && it.slots["ssid"] == "IBR900-FLEET-04"
                }
            }
            assertNotNull("JNI snapshot must preserve Wi-Fi SSID IBR900-FLEET-04 in evidence_refs", withSsid)
            assertEquals("what:equipped_vehicle", withSsid!!.derivedCard.whatRef)

            val hiddenSsid = snap.entities.firstOrNull { ent ->
                ent.derivedCard.evidenceRefs.any {
                    it.refId == "evid:wifi_fleet_router" && it.facetKey.contains("00:30:44:88:99", ignoreCase = true)
                }
            }
            assertNotNull("JNI snapshot must compile evid:wifi_fleet_router when SSID is absent", hiddenSsid)
            val hiddenEv = hiddenSsid!!.derivedCard.evidenceRefs.first { it.refId == "evid:wifi_fleet_router" }
            assertTrue("Absent SSID must be omitted from slots", !hiddenEv.slots.containsKey("ssid"))
            val hiddenVm = org.tucsoncommunity.kokoho.ui.OntologyEvidenceRenderer.resolveViewModel(hiddenEv, isSpanish = false)
            assertEquals("Hidden / not broadcast", hiddenVm.primarySlots.first { it.key == "ssid" }.value)
            assertTrue(hiddenVm.primarySlots.first { it.key == "ssid" }.isMissing)
        }
    }
}
