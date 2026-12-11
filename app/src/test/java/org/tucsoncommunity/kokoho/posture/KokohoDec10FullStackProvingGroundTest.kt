package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.Intent
import android.location.Location
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.runtime.KokohoRuntime
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.NanRemoteId
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.util.Prefs

/**
 * Full-stack Android Robolectric proving-ground replay for Dec 10, 2026 field testing
 * (`Speedway & Columbus` Unit 20 2D laps + `4730 N Oracle` BLE monitor & hotspot health).
 *
 * Drives raw sensor frames end-to-end through the REAL production stack:
 *   `DeviceRegistry -> KokohoGraphIngestAdapter -> JNI kokoho-graph -> KokohoEntityReconciler -> KokohoSnapshotPublisher`
 * asserting user-visible invariants rather than isolated helper mocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-night-420dpi")
class KokohoDec10FullStackProvingGroundTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoRuntime.resetForTest()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        DeviceRegistry.clear()
        RadioLog.clear()
        NanRemoteId.resetHotspotNoticeForTest()
        ScanForegroundService.setLastFixForTest(null)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
        Prefs.setAircraftAlertMilesFloat(ctx, 1.5f)
    }

    @After
    fun tearDown() {
        NanRemoteId.resetHotspotNoticeForTest()
        ScanForegroundService.setLastFixForTest(null)
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        KokohoRuntime.resetForTest()
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private data class SpeedwaySample(
        val lat: Double,
        val lon: Double,
        val rssi: Int,
        val speedMps: Float,
        val offsetMs: Long
    )

    private fun makeLocation(lat: Double, lon: Double, speedMps: Float, tsMs: Long): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            speed = speedMps
            accuracy = 6f
            time = tsMs
        }

    @Test
    fun dec10SpeedwayUnit20FullStackNeverJumpsAcrossSpeedwayOrEmitsBowtieCorridor() {
        val baseTs = 1_796_923_160_000L
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        val speedwaySamples = listOf(
            SpeedwaySample(32.236126, -110.902293, -90, 4.0f, 0L),
            SpeedwaySample(32.236062, -110.901237, -92, 5.0f, 70_000L),
            SpeedwaySample(32.236636, -110.901124, -84, 5.0f, 180_000L),
            SpeedwaySample(32.237063, -110.901713, -90, 4.5f, 200_000L),
            SpeedwaySample(32.236446, -110.902114, -75, 1.5f, 336_000L),
            SpeedwaySample(32.236495, -110.902179, -68, 0.4f, 352_000L),
            SpeedwaySample(32.236494, -110.902181, -56, 0.2f, 392_000L),
            SpeedwaySample(32.236473, -110.902184, -58, 0.3f, 426_000L),
            SpeedwaySample(32.236485, -110.902193, -50, 0.1f, 487_000L),
            SpeedwaySample(32.236484, -110.902187, -65, 0.1f, 581_000L),
            SpeedwaySample(32.236278, -110.902667, -90, 3.0f, 625_000L),
            SpeedwaySample(32.236992, -110.902111, -86, 1.8f, 1_205_000L),
            SpeedwaySample(32.236861, -110.902118, -80, 1.5f, 1_231_000L),
            SpeedwaySample(32.236334, -110.902777, -84, 3.0f, 1_342_000L)
        )

        val observedUuids = LinkedHashSet<String>()
        var lastSnap: PostureSnapshot? = null
        for (row in speedwaySamples) {
            val lat = row.lat
            val lon = row.lon
            val rssi = row.rssi
            val spd = row.speedMps
            val ts = baseTs + row.offsetMs
            ScanForegroundService.setLastFixForTest(makeLocation(lat, lon, spd, ts))
            val geo = DeviceRegistry.GeoSample(ts, lat, lon)
            val adv = Advert(
                mac = "D4:13:F8:61:29:68",
                source = Advert.Source.WIFI,
                rssi = rssi,
                name = "Unit 20",
                wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = ts - 3600_000L),
                timestamp = ts
            )
            DeviceRegistry.report(adv, emptyList(), idWifi, "Peplink International Ltd.", null, geo, ts, here = geo)
            val snap = KokohoPostureEngine.evaluate(ctx, ts)
            lastSnap = snap
            val hsiUnits = snap.mapThreats.filter {
                it.agency == KokohoAgency.DHS_HSI || it.label.contains("Unit 20", ignoreCase = true)
            }
            for (u in hsiUnits) {
                observedUuids += u.uuid
                assertTrue(
                    "Unit 20 must NEVER jump south across Speedway Blvd (got lat=${u.lat})",
                    (u.lat ?: 0.0) >= 32.23605
                )
                assertFalse(
                    "Unit 20 parking-lot laps must NEVER emit a SlidingCorridor bowtie",
                    u.motionCorridor?.regime.equals("SLIDING_CORRIDOR", ignoreCase = true)
                )
            }
        }

        val finalSnap = lastSnap!!
        val finalUnit = finalSnap.mapThreats.firstOrNull {
            it.agency == KokohoAgency.DHS_HSI || it.label.contains("Unit 20", ignoreCase = true)
        }
        assertNotNull("Unit 20 must surface cleanly on map", finalUnit)
        assertEquals("Unit 20 must maintain a single stable canonical UUID (no ping-pong)", 1, observedUuids.size)
        val errM = KokohoPostureEngine.haversineMeters(
            32.23645,
            -110.90230,
            finalUnit!!.lat!!,
            finalUnit.lon!!
        )
        assertTrue(
            "Unit 20 must settle within 45 m of true lot stall (32.23645, -110.90230), got ${"%.1f".format(errM)} m",
            errM <= 45.0
        )
    }

    @Test
    fun dec10StaleDistantBleRadioClearsMonitorWhileNearbyFreshRendersActionableTitleAndBearing() {
        val t0 = 1_796_920_600_000L
        // 1. Stale 7 min old, 1.4 mi away single BLE hit (exact Dec 10 10:04 MST scenario) -> Monitor MUST be GREEN!
        val oracleLat = 32.29217
        val oracleLon = -110.97790
        val staleThreat = EvaluatedThreat(
            uuid = "07b63c27-d932-58d9-93e1-9506a1ec32dc",
            trackUuid = "07b63c27-d932-58d9-93e1-9506a1ec32dc",
            agency = KokohoAgency.SUSPICIOUS,
            label = "Tactical Radio (Bluetooth)",
            posture = PostureColor.ORANGE,
            overallConfidence = 80,
            classificationConfidence = 80,
            spatialConfidence = 75,
            estimatedDistanceM = 2_250,
            uncertaintyRadiusM = 52,
            closingVelocityMps = null,
            recurrenceSummary = "4730 N Oracle",
            evidenceSources = listOf(
                EvidenceBadge("COMPANION_RADIO", "hw:kit:radio:B8:E2:8C:45:8F:2A", "BLE Radio", 0.78, t0)
            ),
            updatedAtMs = t0,
            lat = oracleLat,
            lon = oracleLon,
            bearingDeg = null,
            whatCode = "TACTICAL_RADIO",
            sightingCount = 1,
            shouldPersistLedger = true
        )
        val farLoc = makeLocation(32.2720, -110.9779, 12f, t0 + 7 * 60_000L)
        ScanForegroundService.setLastFixForTest(farLoc)
        val nearby7m = KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
            threat = staleThreat,
            hasUserLoc = true,
            nowMs = t0 + 7 * 60_000L,
            heardLocallyLive = false,
            maxRadiusM = Prefs.cautionRadiusMeters(ctx)
        )
        assertFalse("1.4 mi / 7 min stale BLE hit must NOT stay active on Monitor", nearby7m)

        // 2. Fresh nearby BLE radio 200 m North -> Actionable headline + cardinal direction "N"
        val nearLoc = makeLocation(32.29037, -110.97790, 0f, t0 + 30_000L)
        ScanForegroundService.setLastFixForTest(nearLoc)
        val freshNear = staleThreat.copy(estimatedDistanceM = 200, updatedAtMs = t0 + 20_000L)
        val group = AgencyMonitorGroup(
            agency = KokohoAgency.SUSPICIOUS,
            posture = PostureColor.ORANGE,
            distinctUnits = listOf(freshNear),
            primaryCount = 1,
            primaryRadiusM = 52,
            primaryEdgeDistanceM = 148,
            widerCount = 0,
            widerRadiusM = null,
            lastSeenMs = t0 + 20_000L
        )
        assertEquals("Tactical Radio (Bluetooth)", group.formatMonitorHeadline())
        val sub = group.formatMonitorSubtext(ctx, t0 + 30_000L)
        assertTrue("Monitor subtext must include cardinal bearing ' N', got: $sub", sub.contains(" N"))
    }

    @Test
    fun unifiedNonLinearAlertRadiusSnapsAndHotspotAwareNoticeToggleCleanly() {
        assertEquals(
            listOf(0.5f, 1.0f, 1.5f, 3.0f, 6.0f, 10.0f, 20.0f, 50.0f),
            Prefs.ALERT_RADIUS_SNAP_MILES.toList()
        )
        Prefs.setAircraftAlertMilesFloat(ctx, 0.5f)
        assertEquals(0.5f, Prefs.cautionRadiusMilesFloat(ctx), 0.01f)
        assertEquals(0, Prefs.nearestAlertRadiusSnapIndex(0.5f))
        Prefs.setAircraftAlertMilesFloat(ctx, 50.0f)
        assertEquals(50.0f, Prefs.cautionRadiusMilesFloat(ctx), 0.01f)
        assertEquals(7, Prefs.nearestAlertRadiusSnapIndex(50.0f))

        // Hotspot / Wi-Fi Aware pause banner state
        assertFalse(NanRemoteId.shouldShowHotspotAwareNotice(ctx))
        NanRemoteId.isPausedForHotspotConcurrency = true
        assertTrue(NanRemoteId.shouldShowHotspotAwareNotice(ctx))
        NanRemoteId.resetHotspotNoticeForTest()
        assertFalse(NanRemoteId.shouldShowHotspotAwareNotice(ctx))
    }

    @Test
    fun phase15ZeroShadowFiltersPresentAgents2AndFacilityDetectionsSurfaceEndToEnd() {
        val nowMs = System.currentTimeMillis()
        // Real staging /v1/trends JSON containing BOTH Mission Support Motorola radios (07b63c27 + bce5bc8f 10:74:6F sc=1),
        // nearby vehicle 6cb611f3, and Speedway Unit 20 f9cae6a5 (15m SHIFTED_AREA, NOT ringless PINPOINT).
        val trendsJson = """
            {
              "server_time_ms": $nowMs,
              "catalog_revision": ${nowMs + 1000L},
              "entities": [
                {
                  "entity_uuid": "07b63c27-d932-58d9-93e1-9506a1ec32dc",
                  "primary_facet_key": "hw:kit:radio:B8:E2:8C:45:8F:2A",
                  "category": "SUSPICIOUS",
                  "label": "Tactical Radio (Bluetooth)",
                  "first_seen_ms": ${nowMs - 600_000L},
                  "last_seen_ms": ${nowMs - 60_000L},
                  "sighting_count": 38,
                  "corroboration_count": 2,
                  "estimated_lat": 32.29219,
                  "estimated_lon": -110.97805,
                  "uncertainty_radius_m": 52,
                  "facets": ["hw:kit:radio:B8:E2:8C:45:8F:2A"],
                  "visibility_set": "OPTIMIZED",
                  "what_code": "TACTICAL_RADIO",
                  "spatial_resolution": "SHIFTED_AREA",
                  "threat_level": 3
                },
                {
                  "entity_uuid": "bce5bc8f-94c1-5547-99d4-03b2d74db7a1",
                  "primary_facet_key": "hw:kit:radio:10:74:6F:E6:42:40",
                  "category": "SUSPICIOUS",
                  "label": "Tactical Radio (Bluetooth)",
                  "first_seen_ms": ${nowMs - 120_000L},
                  "last_seen_ms": ${nowMs - 120_000L},
                  "sighting_count": 1,
                  "corroboration_count": 1,
                  "estimated_lat": 32.29214,
                  "estimated_lon": -110.97808,
                  "uncertainty_radius_m": 52,
                  "facets": ["hw:kit:radio:10:74:6F:E6:42:40"],
                  "visibility_set": "OPTIMIZED",
                  "what_code": "TACTICAL_RADIO",
                  "spatial_resolution": "OBSERVER_RING",
                  "threat_level": 3
                },
                {
                  "entity_uuid": "6cb611f3-1111-5555-8888-000000000003",
                  "primary_facet_key": "hw:mac:00:30:44:2A:44:B0",
                  "category": "SUSPICIOUS",
                  "label": "Suspicious",
                  "first_seen_ms": ${nowMs - 180_000L},
                  "last_seen_ms": ${nowMs - 90_000L},
                  "sighting_count": 3,
                  "corroboration_count": 2,
                  "estimated_lat": 32.29205,
                  "estimated_lon": -110.97820,
                  "uncertainty_radius_m": 145,
                  "facets": ["hw:mac:00:30:44:2A:44:B0"],
                  "visibility_set": "OPTIMIZED",
                  "what_code": "EQUIPPED_VEHICLE",
                  "spatial_resolution": "OBSERVER_RING",
                  "threat_level": 3
                },
                {
                  "entity_uuid": "f9cae6a5-fc7f-59a2-9ea5-032ed6f868be",
                  "primary_facet_key": "hw:mac:D4:13:F8:61:29:68",
                  "category": "DHS_HSI",
                  "label": "HSI [Tactical RF]",
                  "first_seen_ms": ${nowMs - 300_000L},
                  "last_seen_ms": ${nowMs - 30_000L},
                  "sighting_count": 66,
                  "corroboration_count": 6,
                  "estimated_lat": 32.23645,
                  "estimated_lon": -110.90225,
                  "uncertainty_radius_m": 15,
                  "facets": ["hw:mac:D4:13:F8:61:29:68", "ssid:Unit 20", "rf:chan:165925000:169"],
                  "visibility_set": "OPTIMIZED",
                  "what_code": "EQUIPPED_VEHICLE",
                  "spatial_resolution": "SHIFTED_AREA",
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
            nowMs = nowMs,
            minThreat = 1,
            includeMilitary = true,
            explicitWindowMs = 86_400_000L
        )
        val snap = KokohoPostureEngine.peekImmediateMapSnapshot(ctx)
        val uuids = snap.mapThreats.map { it.uuid }.toSet()
        assertTrue("07b63c27 must be present in mapThreats", "07b63c27-d932-58d9-93e1-9506a1ec32dc" in uuids)
        assertTrue(
            "bce5bc8f (10:74:6F sc=1 Motorola radio) must NOT be shadow-filtered on Android",
            "bce5bc8f-94c1-5547-99d4-03b2d74db7a1" in uuids
        )
        val u20 = snap.mapThreats.firstOrNull { it.uuid == "f9cae6a5-fc7f-59a2-9ea5-032ed6f868be" }
        assertNotNull("Unit 20 must be present", u20)
        assertEquals(SpatialResolution.SHIFTED_AREA, u20!!.spatialResolution)
        assertFalse("15 m (+/- 50 ft) Unit 20 must NOT be ringless PINPOINT", u20.isPinpointed)

        // Verify high-zoom split at zoom >= 16.5 surfaces BOTH radios individually
        val missionSupport = KokohoDirectory.FacilityLocation(
            id = "loc:dhs:mission-support",
            title = "Mission Support",
            agencyCode = "DHS_CBP",
            address = "4730-4760 N Oracle Rd, Tucson, AZ",
            lat = 32.292656,
            lon = -110.977695,
            description = "CBP Mission Support"
        )
        val partLow = RfMap.partitionFacilityPresentAgents(snap.mapThreats, listOf(missionSupport), zoom = 14.5)
        assertEquals(2, partLow.presentAgentsByFacilityId["loc:dhs:mission-support"]?.size)
        val partHigh = RfMap.partitionFacilityPresentAgents(snap.mapThreats, listOf(missionSupport), zoom = 17.0)
        assertEquals(2, partHigh.presentAgentsByFacilityId["loc:dhs:mission-support"]?.size)
        assertTrue(
            "Both merged radios must split visibly at zoom >= 16.5",
            partHigh.visibleGroundThreats.count { it.uuid.startsWith("07b63c27") || it.uuid.startsWith("bce5bc8f") } == 2
        )

        // Verify real DeviceDetailActivity surface for Mission Support renders PRESENT AGENTS (2) & FACILITY DETECTIONS (1)
        KokohoDirectory.putLocationForTest(ctx, missionSupport)
        val controller = Robolectric.buildActivity(
            DeviceDetailActivity::class.java,
            Intent(ctx, DeviceDetailActivity::class.java).putExtra(DeviceDetailActivity.EXTRA_MAC, "loc:dhs:mission-support")
        ).create().start().resume()
        val root = controller.get().window.decorView
        val allTexts = ArrayList<String>()
        fun collectText(v: View) {
            if (v is TextView && !v.text.isNullOrBlank()) allTexts += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) collectText(v.getChildAt(i))
        }
        collectText(root)
        val joined = allTexts.joinToString("\n")
        assertTrue("Mission Support detail must render PRESENT AGENTS (2), got:\n$joined", joined.contains("PRESENT AGENTS (2)"))
        assertTrue("Mission Support detail must render FACILITY & NEARBY DETECTIONS (1), got:\n$joined", joined.contains("FACILITY & NEARBY DETECTIONS (1)"))
        controller.pause().stop().destroy()
    }
}
