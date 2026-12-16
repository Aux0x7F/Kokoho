package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.ui.MapFragment
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class Slice2FlightMapBackSyncTest {

    private lateinit var ctx: Context
    private val nowMs = 1_796_100_000_000L
    private val obsLat = 32.2226
    private val obsLon = -110.9747

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoAlertDriver.reset()
        Prefs.setCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)
        KokohoSignatures.setMapDetectionsEnabled(ctx, true)
        KokohoSignatures.setMapHeatOverlayEnabled(ctx, false)
        Prefs.setMapSatellite(ctx, false)
        Prefs.setMapBuildings3d(ctx, false)
    }

    @After
    fun tearDown() {
        KokohoAlertDriver.reset()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        KokohoDatabaseV2.closeAndResetForTest()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun makeAircraftThreat(
        uuid: String,
        lat: Double,
        lon: Double,
        threatLevel: Int,
        isCircling: Boolean = false,
        orbitActive: Boolean? = null,
        orbitCenterLat: Double? = null,
        orbitCenterLon: Double? = null,
        headingDeg: Double? = null,
        speedMps: Double? = null,
        isCombGrid: Boolean = false
    ): EvaluatedThreat {
        val distM = CautionPolicy.haversineMeters(obsLat, obsLon, lat, lon).toInt()
        return EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = KokohoAgency.DHS_AMO,
            label = "Aircraft $uuid",
            posture = PostureColor.ORANGE,
            overallConfidence = 90,
            classificationConfidence = 90,
            spatialConfidence = 90,
            estimatedDistanceM = distM,
            uncertaintyRadiusM = 50,
            bearingDeg = headingDeg?.toInt(),
            closingVelocityMps = speedMps,
            recurrenceSummary = "Test aircraft",
            evidenceSources = listOf(
                EvidenceBadge("ADSB_AIR", "adsb:icao:a1b2c3", "ADS-B", 0.95, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = lat,
            lon = lon,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            aircraftTrackDeg = headingDeg,
            aircraftHex = "A1B2C3",
            isCircling = isCircling,
            spatialResolution = SpatialResolution.PINPOINT,
            threatLevel = threatLevel,
            orbitActive = orbitActive,
            orbitCenterLat = orbitCenterLat,
            orbitCenterLon = orbitCenterLon,
            aircraftSpeedMps = speedMps,
            isCombGrid = isCombGrid
        )
    }

    private fun makeSnapshot(vararg threats: EvaluatedThreat): PostureSnapshot = PostureSnapshot(
        color = PostureColor.ORANGE,
        headline = "Air",
        subheadline = "",
        distanceAndBearingText = "",
        bottomConfidenceText = "",
        primaryThreat = threats.firstOrNull(),
        activeThreats = threats.toList(),
        monitorGroups = emptyList(),
        mapThreats = threats.toList(),
        enabledScopeText = "All",
        evaluatedAtMs = nowMs
    )

    @Test
    fun flightCirclingDistantOrbitFlyoverSuppressedAndInRadiusActiveOrbitAlerts() {
        val radiusM = CautionPolicy.DEFAULT_RADIUS_M // 2,414 m

        // 1. Aircraft circled 10 km away earlier (`orbit_active = false`), now flying straight over observer (200 m away).
        //    Must NEVER trigger a circling alert!
        val flyover = makeAircraftThreat(
            uuid = "air-flyover",
            lat = obsLat + 0.0018, // ~200 m north
            lon = obsLon,
            threatLevel = CautionPolicy.THREAT_HIGH,
            isCircling = true,
            orbitActive = false,
            orbitCenterLat = obsLat + 0.09, // ~10 km north
            orbitCenterLon = obsLon,
            headingDeg = 180.0,
            speedMps = 55.0
        )
        val snapFlyover = makeSnapshot(flyover)
        val actFlyover = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = snapFlyover,
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("Aircraft that circled elsewhere earlier (orbit_active=false) must NOT alert on straight fly-over", actFlyover.shouldAlert)

        // 2. Active orbit whose orbit_center is 5 km away (outside 2,414 m radius), even if aircraft edge is near.
        val distantActiveOrbit = makeAircraftThreat(
            uuid = "air-distant-orbit",
            lat = obsLat + 0.020, // ~2.2 km north (inside radius)
            lon = obsLon,
            threatLevel = CautionPolicy.THREAT_HIGH,
            isCircling = true,
            orbitActive = true,
            orbitCenterLat = obsLat + 0.045, // ~5.0 km north (outside radius!)
            orbitCenterLon = obsLon
        )
        val actDistantCenter = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = makeSnapshot(distantActiveOrbit),
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("Active orbit whose orbit_center is outside Caution Radius must NOT alert", actDistantCenter.shouldAlert)

        // 3. Active orbit with orbit_center INSIDE Caution Radius (~1.0 km away): T3 & T4 alert in Attentive & Paranoid.
        for (level in listOf(CautionPolicy.THREAT_MEDIUM, CautionPolicy.THREAT_HIGH)) {
            val activeInRadius = makeAircraftThreat(
                uuid = "air-active-t$level",
                lat = obsLat + 0.010,
                lon = obsLon,
                threatLevel = level,
                isCircling = true,
                orbitActive = true,
                orbitCenterLat = obsLat + 0.009, // ~1.0 km north
                orbitCenterLon = obsLon
            )
            for (caution in listOf(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.FlightCautionLevel.PARANOID)) {
                val res = KokohoAlertDriver.computeMonitorAlertAction(
                    snapshot = makeSnapshot(activeInRadius),
                    previousMemory = emptyMap(),
                    nowMs = nowMs,
                    cautionLevel = caution,
                    radiusM = radiusM,
                    observerLat = obsLat,
                    observerLon = obsLon
                )
                assertTrue("T$level active in-radius orbit must alert in $caution", res.shouldAlert)
            }
        }

        // 4. T2 (loose civilian GA circling): stays hidden/quiet in Attentive, active in Paranoid.
        val t2Orbit = makeAircraftThreat(
            uuid = "air-ga-t2",
            lat = obsLat + 0.008,
            lon = obsLon,
            threatLevel = CautionPolicy.THREAT_LOW,
            isCircling = true,
            orbitActive = true,
            orbitCenterLat = obsLat + 0.008,
            orbitCenterLon = obsLon
        )
        val t2Attentive = CautionPolicy.evaluateFlight(
            threatLevel = t2Orbit.threatLevel,
            distanceM = t2Orbit.effectiveProximityM.toDouble(),
            radiusM = radiusM,
            caution = Prefs.FlightCautionLevel.ATTENTIVE,
            isCircling = true,
            orbitActive = true,
            orbitCenterLat = t2Orbit.orbitCenterLat,
            orbitCenterLon = t2Orbit.orbitCenterLon,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("T2 loose GA circling must stay quiet in Attentive", t2Attentive.alert)
        assertFalse("T2 loose GA circling must stay hidden on map in Attentive", t2Attentive.showOnMap)

        val t2Paranoid = CautionPolicy.evaluateFlight(
            threatLevel = t2Orbit.threatLevel,
            distanceM = t2Orbit.effectiveProximityM.toDouble(),
            radiusM = radiusM,
            caution = Prefs.FlightCautionLevel.PARANOID,
            isCircling = true,
            orbitActive = true,
            orbitCenterLat = t2Orbit.orbitCenterLat,
            orbitCenterLon = t2Orbit.orbitCenterLon,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertTrue("T2 loose GA circling must alert in Paranoid when orbit center is in radius", t2Paranoid.alert)
        assertTrue("T2 loose GA circling must show on map in Paranoid", t2Paranoid.showOnMap)
    }

    @Test
    fun combGridSurveyAircraftNeverAlertsOnDistantForwardProjectionInAttentive() {
        val radiusM = CautionPolicy.DEFAULT_RADIUS_M // 2,414 m
        // Aircraft is ~8 km North (outside 2,414 m radius), flying South (180 deg) at 60 m/s.
        // All forward-projection / CPA alerts are disabled: must stay silent outside radius.
        val approachingComb = makeAircraftThreat(
            uuid = "air-comb-approaching",
            lat = obsLat + 0.072, // ~8.0 km North
            lon = obsLon,
            threatLevel = CautionPolicy.THREAT_HIGH,
            headingDeg = 180.0,
            speedMps = 60.0,
            isCombGrid = true
        )
        val actApproach = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = makeSnapshot(approachingComb),
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("Distant comb/grid survey aircraft outside radius must NOT alert on forward projection", actApproach.shouldAlert)

        // Same aircraft heading North (0 deg, receding): must NOT alert.
        val recedingComb = approachingComb.copy(uuid = "air-comb-receding", aircraftTrackDeg = 0.0)
        val actRecede = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = makeSnapshot(recedingComb),
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("Comb/Grid survey aircraft moving away must NOT alert", actRecede.shouldAlert)

        // Same aircraft 25 km North heading South at 50 m/s (15 km in 5 min -> still 10 km away at t=300s): must NOT alert yet.
        val tooFarComb = approachingComb.copy(
            uuid = "air-comb-far",
            lat = obsLat + 0.225, // ~25 km North
            aircraftSpeedMps = 50.0,
            closingVelocityMps = 50.0
        )
        val actTooFar = KokohoAlertDriver.computeMonitorAlertAction(
            snapshot = makeSnapshot(tooFarComb),
            previousMemory = emptyMap(),
            nowMs = nowMs,
            cautionLevel = Prefs.FlightCautionLevel.ATTENTIVE,
            radiusM = radiusM,
            observerLat = obsLat,
            observerLon = obsLon
        )
        assertFalse("Comb/Grid aircraft beyond 5-min approach horizon must NOT alert", actTooFar.shouldAlert)

        // Verify Hub stream JSON parsing populates orbit_active, orbit_center_lat/lon, heading_deg, speed_mps, and is_comb_grid.
        val streamJson = """
            {
              "uuid": "air-stream-1",
              "track_uuid": "air-stream-1",
              "updated_at_ms": $nowMs,
              "threat_level": 4,
              "spatial_resolution": "PINPOINT",
              "orbit_active": false,
              "orbit_center_lat": 32.3000,
              "orbit_center_lon": -110.9000,
              "heading_deg": 182.5,
              "speed_mps": 62.0,
              "is_comb_grid": true,
              "location": { "lat": 32.2900, "lon": -110.9747, "uncertainty_radius_m": 25.0, "propagation_class": "AIRBORNE" },
              "classification": {
                "category": "DHS_AMO",
                "label": "CBP Air",
                "evidence_sources": [
                  { "kind": "ADSB_AIR", "facet_key": "adsb:icao:a99999", "detail": "ADS-B", "weight": 0.9, "last_seen_ms": $nowMs },
                  { "kind": "ALERT", "facet_key": "ALERT:COMB_GRID_SURVEY", "detail": "Grid", "weight": 0.9, "last_seen_ms": $nowMs }
                ]
              }
            }
        """.trimIndent()
        val parsed = KokohoHubClient.ingestThreatObjectJson(streamJson)
        assertNotNull(parsed)
        assertEquals(false, parsed!!.orbitActive)
        assertEquals(32.3000, parsed.orbitCenterLat!!, 1e-5)
        assertEquals(-110.9000, parsed.orbitCenterLon!!, 1e-5)
        assertEquals(182.5, parsed.headingDeg!!, 1e-5)
        assertEquals(62.0, parsed.speedMps!!, 1e-5)
        assertEquals(true, parsed.isCombGrid)
    }

    @Test
    fun backSyncQueryPreservesOriginalDeviceTimestampAndFiltersClutter() {
        val db = KokohoDatabaseV2.getDatabase(ctx)!!
        val ts20mAgo = nowMs - 20L * 60_000L
        val ts90mAgo = nowMs - 90L * 60_000L
        val ts4hAgo = nowMs - 4L * 60L * 60_000L
        val ts8hAgo = nowMs - 8L * 60L * 60_000L

        fun insertSighting(
            id: String,
            facet: String,
            ts: Long,
            agency: String,
            summary: String,
            whatCode: String = "VEHICLE",
            coPresentJson: String = "[]"
        ) {
            db.insertWithOnConflict("location_sightings", null, ContentValues().apply {
                put("sighting_id", id)
                put("subject_key", facet)
                put("entity_uuid", "ent-$id")
                put("facet_key", facet)
                put("h3_res8", 0L)
                put("lat", obsLat)
                put("lon", obsLon)
                put("uncertainty_m", 45.0)
                put("seen_start_ms", ts - 5_000L)
                put("seen_end_ms", ts)
                put("peak_signal_db", -58)
                put("what_code", whatCode)
                put("agency_code", agency)
                put("supposition_pct", 88)
                put("semantic_summary", summary)
                put("co_present_facets_json", coPresentJson)
                put("ontology_tags_json", "[]")
            }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
        }

        // Eligible rows across windows: 20m, 90m, 4h; plus out-of-range 8h
        insertSighting(
            "s1",
            "hw:mac:00:30:44:74:ab:01",
            ts20mAgo,
            "COUNTY_SHERIFF",
            "PCSD Patrol",
            coPresentJson = "[\"air:alt_ft_msl:1200\",\"hw:kit:bwc:00:25:df:11:22:33\"]"
        )
        insertSighting("s2", "hw:mac:00:30:44:74:ab:02", ts90mAgo, "COUNTY_SHERIFF", "PCSD Patrol 2")
        insertSighting("s3", "hw:mac:00:30:44:74:ab:03", ts4hAgo, "DHS_CBP", "CBP Unit")
        insertSighting("s4", "hw:mac:00:30:44:74:ab:04", ts8hAgo, "DHS_CBP", "Old Unit")
        // Clutter / ineligible rows that MUST be excluded:
        insertSighting("retail", "hw:mac:aa:bb:cc:dd:ee:01", ts20mAgo, "UNKNOWN", "McDonalds Free WiFi")
        insertSighting("ephemeral", "uas:alt_ft_agl:320", ts20mAgo, "DRONE", "Altitude telemetry", "DRONE")
        insertSighting("unverified800", "rf:chan:806987500:ANY", ts20mAgo, "CITY_POLICE", "PS-800-IN")

        // 30m window -> only s1
        val w30 = KokohoDatabaseV2.queryBackSyncObservations(ctx, 30L * 60_000L, nowMs)
        assertEquals(1, w30.size)
        assertEquals("hw:mac:00:30:44:74:AB:01", w30[0].primaryFacet)
        assertEquals("Original device timestamp_ms must be preserved verbatim", ts20mAgo, w30[0].timestampMs)
        assertTrue("Ephemeral co-present telemetry must be stripped", w30[0].additionalFacets.none { it.startsWith("air:alt_ft_msl:") })

        // 1h window -> only s1; 3h window -> s1 + s2; 6h window -> s1 + s2 + s3 (not s4 at 8h)
        assertEquals(1, KokohoDatabaseV2.queryBackSyncObservations(ctx, 60L * 60_000L, nowMs).size)
        assertEquals(2, KokohoDatabaseV2.queryBackSyncObservations(ctx, 3L * 60L * 60_000L, nowMs).size)
        val w6h = KokohoDatabaseV2.queryBackSyncObservations(ctx, 6L * 60L * 60_000L, nowMs)
        assertEquals(3, w6h.size)
        assertEquals(listOf(ts4hAgo, ts90mAgo, ts20mAgo), w6h.map { it.timestampMs })

        // Seated user with live sharing OFF can still back-sync with `"back_sync": true` and original `timestamp_ms`!
        DeviceTrustManager.setEnrolledForTest(ctx, seatId = "seat-test-1", slug = "tester")
        KokohoHubClient.setSensorContributor(ctx, enabled = false, roomId = "tucson", roomKey = "")
        assertFalse(KokohoHubClient.isSensorContributor(ctx))

        val postedPayloads = ArrayList<JSONObject>()
        var callIdx = 0
        val result = KokohoHubClient.runBackSyncBlocking(
            context = ctx,
            windowMs = 3L * 60L * 60_000L,
            nowMs = nowMs
        ) { path, body, _ ->
            assertEquals("/v1/room/ingest", path)
            postedPayloads += JSONObject(body)
            callIdx++
            if (callIdx == 1) 200 to """{"ok":true,"already_shared":false}"""
            else 200 to """{"ok":true,"already_shared":true}"""
        }

        assertEquals(2, result.totalCandidates)
        assertEquals(1, result.uploaded)
        assertEquals(1, result.alreadyShared)
        assertEquals(0, result.failed)
        assertEquals(2, postedPayloads.size)
        assertTrue(postedPayloads.all { it.optBoolean("back_sync", false) })
        assertEquals(ts90mAgo, postedPayloads[0].getLong("timestamp_ms"))
        assertEquals(ts20mAgo, postedPayloads[1].getLong("timestamp_ms"))
    }

    @Test
    fun mapOptionsBarConsolidatesToSinglePrimaryPillWithAircraftToggleAndZeroCautionPill() {
        val bar = MapFragment.buildConsolidatedMapOptionsRow(
            context = ctx,
            capsuleBackground = { GradientDrawable() },
            pillHighlightDrawable = { if (it) GradientDrawable() else null },
            pillTextColor = { if (it) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        )

        // Row must contain ONLY 1 pill: primary [Sat | Heat | Airplane | Wi-Fi | 3D | Boundaries] (zero Caution or Confirmed/Unconfirmed pill).
        assertEquals(1, bar.row.childCount)
        assertEquals(bar.primaryPill, bar.row.getChildAt(0))
        assertNull("map_opt_caution must NOT exist on the map bar", bar.row.findViewWithTag("map_opt_caution"))
        assertNull("map_caution_options_pill must NOT exist on the map bar", bar.row.findViewWithTag("map_caution_options_pill"))

        // Primary pill order must be strictly [ Heat | Airplane | Wi-Fi | 3D | Boundaries | Sat ]
        assertEquals(6, bar.primaryPill.childCount)
        assertEquals("map_opt_heat", bar.primaryPill.getChildAt(0).tag)
        assertEquals("map_opt_aircraft", bar.primaryPill.getChildAt(1).tag)
        assertEquals("map_opt_detections", bar.primaryPill.getChildAt(2).tag)
        assertEquals("map_opt_3d", bar.primaryPill.getChildAt(3).tag)
        assertEquals("map_opt_boundaries", bar.primaryPill.getChildAt(4).tag)
        assertEquals("map_opt_sat", bar.primaryPill.getChildAt(5).tag)
        assertEquals("Heat", (bar.primaryPill.getChildAt(0) as TextView).text.toString())
        assertTrue(bar.primaryPill.getChildAt(1) is ImageView)
        assertTrue(bar.primaryPill.getChildAt(2) is ImageView)
        assertEquals("3D", (bar.primaryPill.getChildAt(3) as TextView).text.toString())
        assertTrue(bar.primaryPill.getChildAt(4) is ImageView)
        assertTrue(bar.primaryPill.getChildAt(5) is ImageView)

        // Verify zero Confirmed, Unconfirmed, or Caution text views exist anywhere in the row.
        fun collectTexts(v: View, out: MutableList<String>) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
            }
        }
        val allTexts = mutableListOf<String>()
        collectTexts(bar.row, allTexts)
        assertFalse("Confirmed toggle must be removed", allTexts.any { it == "✓" || it.contains("Confirmed", ignoreCase = true) })
        assertFalse("Unconfirmed toggle must be removed", allTexts.any { it == "?" || it.contains("Unconfirmed", ignoreCase = true) })
        assertFalse("Caution pill must be removed from map bar", allTexts.any { it.equals("Attentive", true) || it.equals("Paranoid", true) || it.equals("Casual", true) })

        // Tapping Airplane icon cycles 3-state map aircraft mode (MATCHES -> ALL -> OFF -> MATCHES)
        // WITHOUT touching enabled aircraft agencies.
        val airAgenciesBefore = KokohoSignatures.getEnabledAircraftAgencies(ctx)
        assertEquals(KokohoOntologyCatalog.MapAircraftMode.MATCHES, KokohoSignatures.getMapAircraftMode(ctx))
        assertTrue(KokohoSignatures.isMapAircraftVisible(ctx))
        bar.aircraftToggleBtn.performClick()
        assertEquals(KokohoOntologyCatalog.MapAircraftMode.ALL, KokohoSignatures.getMapAircraftMode(ctx))
        assertTrue(KokohoSignatures.isMapAircraftVisible(ctx))
        assertTrue(KokohoSignatures.isMapAllAircraftEnabled(ctx))
        assertEquals("Aircraft map toggle must NEVER modify enabled_aircraft_agencies", airAgenciesBefore, KokohoSignatures.getEnabledAircraftAgencies(ctx))
        bar.aircraftToggleBtn.performClick()
        assertEquals(KokohoOntologyCatalog.MapAircraftMode.OFF, KokohoSignatures.getMapAircraftMode(ctx))
        assertFalse(KokohoSignatures.isMapAircraftVisible(ctx))
        assertEquals("Aircraft map toggle must NEVER modify enabled_aircraft_agencies", airAgenciesBefore, KokohoSignatures.getEnabledAircraftAgencies(ctx))
        bar.aircraftToggleBtn.performClick()
        assertEquals(KokohoOntologyCatalog.MapAircraftMode.MATCHES, KokohoSignatures.getMapAircraftMode(ctx))
        assertTrue(KokohoSignatures.isMapAircraftVisible(ctx))

        // Tapping Wi-Fi icon toggles detections.
        assertTrue(KokohoSignatures.isMapDetectionsEnabled(ctx))
        bar.detectionsToggleBtn.performClick()
        assertFalse(KokohoSignatures.isMapDetectionsEnabled(ctx))
    }
}
