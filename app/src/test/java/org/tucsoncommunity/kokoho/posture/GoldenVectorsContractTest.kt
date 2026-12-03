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
        assertEquals("Canonical taxonomy must contain 20 codes", 20, canonical.size())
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
            "org.tucsoncommunity.kokoho.posture.KokohoGraphBridge\$Observation",
            "org.tucsoncommunity.kokoho.posture.KokohoGraphBridge\$SurfacedEntity",
            "org.tucsoncommunity.kokoho.posture.KokohoHubClient\$RemoteTrendEntity",
            "org.tucsoncommunity.kokoho.posture.KokohoHubClient\$RemotePanicAlert",
            "org.tucsoncommunity.kokoho.posture.DeviceTrustManager\$AeadEnvelopeDto"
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
}
