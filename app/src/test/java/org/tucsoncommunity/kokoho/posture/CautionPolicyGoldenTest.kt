package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CautionPolicyGoldenTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        KokohoAlertDriver.resetForTest()
    }

    @After
    fun tearDown() {
        KokohoAlertDriver.resetForTest()
    }

    @Test
    fun cautionPolicyMatchesAllGoldenVectors() {
        val goldenPath = File(
            "C:/projects/TCO-guests/kokoho-hub/tests/golden/kokoho_golden_vectors.json"
        )
        assertTrue("Expected golden file at ${goldenPath.absolutePath}", goldenPath.exists())
        val root = JSONObject(goldenPath.readText(Charsets.UTF_8)).getJSONObject("caution_policy")
        assertEquals(CautionPolicy.DEFAULT_RADIUS_M, root.getDouble("radius_default_m"), 0.001)

        val vectors = root.getJSONArray("vectors")
        assertTrue("Golden vector file must contain >= 24 contract vectors", vectors.length() >= 24)

        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val caution = v.getString("caution")
            val threatLevel = v.getInt("threat_level")
            val isConfirmed = v.optBoolean("is_confirmed", false)
            val distanceM = v.getDouble("distance_m")
            val radiusM = v.getDouble("radius_m")
            val expectedAlert = v.getBoolean("alert")
            val expectedShow = v.getBoolean("show_on_map")

            val actual = CautionPolicy.evaluate(
                threatLevel = threatLevel,
                isConfirmed = isConfirmed,
                distanceM = distanceM,
                radiusM = radiusM,
                cautionName = caution
            )
            assertEquals("Vector #$i ($caution T$threatLevel conf=$isConfirmed d=$distanceM r=$radiusM) alert mismatch", expectedAlert, actual.alert)
            assertEquals("Vector #$i ($caution T$threatLevel conf=$isConfirmed d=$distanceM r=$radiusM) showOnMap mismatch", expectedShow, actual.showOnMap)
        }
    }

    @Test
    fun radiusDefaultAndLegacyMigrationPreserveExplicitPicks() {
        val prefs = ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        assertEquals(1.5f, Prefs.cautionRadiusMilesFloat(ctx), 0.001f)
        assertEquals(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.cautionLevel(ctx))

        // Untouched legacy 3 mi default migrates to 1.5 mi
        prefs.edit().clear().putInt("aircraft_alert_miles", 3).commit()
        assertEquals(1.5f, Prefs.cautionRadiusMilesFloat(ctx), 0.001f)

        // Explicit legacy non-3 pick is preserved
        prefs.edit().clear().putInt("aircraft_alert_miles", 5).commit()
        assertEquals(5.0f, Prefs.cautionRadiusMilesFloat(ctx), 0.001f)

        // Explicit v2 user pick of 3.0 mi is preserved
        Prefs.setCautionRadiusMilesFloat(ctx, 3.0f)
        assertEquals(3.0f, Prefs.cautionRadiusMilesFloat(ctx), 0.001f)
    }

    @Test
    fun alertDriverEnforcesCasualConfirmedOnlyAttentiveMediumPlusAndParanoidLowPlus() {
        val now = 1_796_200_000_000L
        fun makeThreat(uuid: String, level: Int, distM: Int): EvaluatedThreat = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = KokohoAgency.DHS_ICE,
            label = "ICE Vehicle T$level",
            posture = PostureColor.ORANGE,
            overallConfidence = 82,
            classificationConfidence = 82,
            spatialConfidence = 70,
            estimatedDistanceM = distM,
            uncertaintyRadiusM = 60,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "ICE T$level",
            evidenceSources = emptyList(),
            updatedAtMs = now - 2_000L,
            lat = 32.2226,
            lon = -110.9747,
            spatialResolution = SpatialResolution.SHIFTED_AREA,
            threatLevel = level
        )

        fun snapOf(vararg threats: EvaluatedThreat) = PostureSnapshot(
            color = PostureColor.ORANGE,
            headline = "ICE",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = threats.firstOrNull(),
            activeThreats = threats.toList(),
            monitorGroups = emptyList(),
            mapThreats = threats.toList(),
            enabledScopeText = "All",
            evaluatedAtMs = now
        )

        // Casual: T4 and T3 do NOT alert even inside radius, while T5 DOES alert inside radius
        val t4Near = makeThreat("t4-near", 4, 800)
        val t3Near = makeThreat("t3-near", 3, 800)
        val t5Near = makeThreat("t5-near", 5, 800)
        val t5Far = makeThreat("t5-far", 5, 3_000)
        val t2Near = makeThreat("t2-near", 2, 800)
        val t1Near = makeThreat("t1-near", 1, 100)

        assertFalse(
            "Casual must NOT alert on T4 HIGH heuristic",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t4Near, t3Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.CASUAL,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )
        assertTrue(
            "Casual MUST alert on T5 confirmed inside radius",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t5Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.CASUAL,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )
        assertFalse(
            "Casual must NOT alert on T5 outside radius",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t5Far),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.CASUAL,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )

        // Attentive: T3 alerts inside radius, T2 does NOT alert
        assertTrue(
            "Attentive must alert on T3 inside radius",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t3Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )
        assertFalse(
            "Attentive must NOT alert on T2",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t2Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )

        // Paranoid: T2 alerts inside radius, T1 never alerts
        assertTrue(
            "Paranoid must alert on T2 inside radius",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t2Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.PARANOID,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )
        assertFalse(
            "Paranoid must NEVER alert on T1 clutter",
            KokohoAlertDriver.computeMonitorAlertAction(
                snapshot = snapOf(t1Near),
                previousMemory = emptyMap(),
                nowMs = now,
                cautionLevel = Prefs.FlightCautionLevel.PARANOID,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M
            ).shouldAlert
        )
    }
}
