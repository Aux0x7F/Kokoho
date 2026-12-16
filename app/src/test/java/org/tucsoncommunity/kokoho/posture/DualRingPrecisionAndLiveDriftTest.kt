package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.ui.MapEngine
import org.tucsoncommunity.kokoho.ui.RfMap
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DualRingPrecisionAndLiveDriftTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearRamOnlyForTest()
    }

    @After
    fun tearDown() {
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearRamOnlyForTest()
    }

    private class FakeMapEngine(
        context: Context,
        private val zoomLevel: Double = 16.0
    ) : MapEngine {
        override val view: View = View(context)
        override val provider = MapEngine.Provider.OPENFREEMAP
        override val credit = "test"
        override val labelFont = listOf("Noto Sans Regular")
        override var styleLoaded = true
        val dataBySource = LinkedHashMap<String, String>()
        val layers = ArrayList<JSONObject>()
        val images = HashSet<String>()

        override fun onCreate(state: Bundle?) {}
        override fun onStart() {}
        override fun onResume() {}
        override fun onPause() {}
        override fun onStop() {}
        override fun onLowMemory() {}
        override fun onSaveInstanceState(out: Bundle) {}
        override fun onDestroy() { styleLoaded = false }
        override fun whenReady(ready: () -> Unit) { ready() }
        override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { styleLoaded = true; loaded(true) }
        override fun hasSource(id: String) = id in dataBySource
        override fun addImage(id: String, bitmap: Bitmap) { images += id }
        override fun addSource(id: String) { dataBySource[id] = "" }
        override fun setData(source: String, geoJson: String) { dataBySource[source] = geoJson }
        override fun addLayer(json: JSONObject) { layers += json }
        override fun setPaint(layer: String, name: String, value: String) {}
        override val camera get() = MapEngine.Camera(32.2226, -110.9747, zoomLevel, 0.0, 0.0)
        override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
        override fun zoomTo(zoom: Double) {}
        override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
        override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
        override fun visibleBox(): MapEngine.Box? = null
        override fun toLatLon(x: Float, y: Float): Pair<Double, Double>? = null
        override fun setMinZoom(zoom: Double) {}
        override var onCameraMove: (() -> Unit)? = null
        override var onIdle: (() -> Unit)? = null
        override var onClick: ((Float, Float) -> Unit)? = null
        override var onLongClick: ((Double, Double) -> Unit)? = null
        override var onUserGesture: (() -> Unit)? = null
        override fun query(box: RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) { result(layers.map { emptyList() }) }
        override fun setMarker(bitmap: Bitmap?) {}
        override val draws3dMarker = false
        override fun setMarker3d(model: File?, size: Float) {}
        override fun startPuck() = false
        override val puckOn = false
        override fun pushFix(fix: Location) {}
        override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
        override var onFollowDismissed: (() -> Unit)? = null
        override fun placeBranding(topPx: Int, atEnd: Boolean) {}
    }

    @Test
    fun nativeGraphSnapshotParsesMinPrecisionAndLiveDriftWithoutAlteringUncertainty() {
        val nowMs = 1_797_000_000_000L
        val rawJson = """
            {
              "now_ms": $nowMs,
              "locale": "en",
              "entities": [
                {
                  "entity_uuid": "ent-dual-1",
                  "what_code": "EQUIPPED_VEHICLE",
                  "agency_code": "DHS_ICE",
                  "display_title": "ICE Equipped Vehicle",
                  "lat": 32.2226,
                  "lon": -110.9747,
                  "uncertainty_radius_m": 82.0,
                  "min_uncertainty_radius_m": 28.0,
                  "live_drift_radius_m": 165.0,
                  "first_seen_ms": ${nowMs - 90_000L},
                  "last_seen_ms": ${nowMs - 45_000L},
                  "spatial_resolution": "SHIFTED_AREA"
                },
                {
                  "entity_uuid": "ent-legacy-1",
                  "what_code": "EQUIPPED_VEHICLE",
                  "agency_code": "POLICE",
                  "display_title": "TPD Patrol Vehicle",
                  "lat": 32.2250,
                  "lon": -110.9700,
                  "uncertainty_radius_m": 64.0,
                  "first_seen_ms": ${nowMs - 40_000L},
                  "last_seen_ms": ${nowMs - 10_000L},
                  "spatial_resolution": "SHIFTED_AREA"
                }
              ]
            }
        """.trimIndent()

        val snap = KokohoGraphBridge.parseSnapshotJsonForTest(rawJson, nowMs)
        assertEquals(2, snap.entities.size)

        val dual = snap.entities.first { it.entityUuid == "ent-dual-1" }
        assertEquals(82.0, dual.uncertaintyRadiusM, 0.001)
        assertEquals(28.0, dual.minUncertaintyRadiusM!!, 0.001)
        assertEquals(165.0, dual.liveDriftRadiusM!!, 0.001)

        val legacy = snap.entities.first { it.entityUuid == "ent-legacy-1" }
        assertEquals(64.0, legacy.uncertaintyRadiusM, 0.001)
        assertNull(legacy.minUncertaintyRadiusM)
        assertNull(legacy.liveDriftRadiusM)
    }

    @Test
    fun hubActiveObjectsAndTrendsParseMinPrecisionAndLiveDriftSafely() {
        val nowMs = 1_797_100_000_000L

        // 1. active_objects with nested location fields (live RF-only track)
        val liveRfObjJson = """
            {
              "uuid": "hub-rf-live-1",
              "track_uuid": "hub-rf-live-1",
              "updated_at_ms": ${nowMs - 45_000L},
              "location": {
                "lat": 32.2226,
                "lon": -110.9747,
                "uncertainty_radius_m": 75.0,
                "min_uncertainty_radius_m": 24.0,
                "live_drift_radius_m": 150.0,
                "propagation_class": "GROUND_DIRECT"
              },
              "classification": {
                "master_group": "DHS",
                "category": "DHS_ICE",
                "label": "ICE Equipped Vehicle",
                "evidence_sources": [
                  { "kind": "WIFI_BLE_OUI", "facet_key": "hw:mac:AA:BB:CC:DD:EE:01", "detail": "Cradlepoint", "weight": 0.9, "last_seen_ms": ${nowMs - 45_000L} }
                ]
              },
              "spatial_resolution": "SHIFTED_AREA"
            }
        """.trimIndent()
        val parsedLive = KokohoHubClient.ingestThreatObjectJson(liveRfObjJson)
        assertNotNull(parsedLive)
        assertEquals(75.0, parsedLive!!.location.uncertaintyRadiusM, 0.001)
        assertEquals(24.0, parsedLive.minUncertaintyRadiusM!!, 0.001)
        assertEquals(24.0, parsedLive.location.minUncertaintyRadiusM!!, 0.001)
        assertEquals(150.0, parsedLive.liveDriftRadiusM!!, 0.001)
        assertEquals(150.0, parsedLive.location.liveDriftRadiusM!!, 0.001)

        // 2. active_objects witness report: must keep uncertaintyRadiusM & minUncertaintyRadiusM, NEVER liveDriftRadiusM
        val witnessObjJson = """
            {
              "uuid": "hub-witness-1",
              "track_uuid": "hub-witness-1",
              "updated_at_ms": ${nowMs - 30_000L},
              "epistemic_status": "CONFIRMED",
              "min_uncertainty_radius_m": 20.0,
              "live_drift_radius_m": 180.0,
              "location": {
                "lat": 32.2230,
                "lon": -110.9750,
                "uncertainty_radius_m": 55.0,
                "propagation_class": "GROUND_DIRECT"
              },
              "classification": {
                "master_group": "DHS",
                "category": "DHS_ICE",
                "label": "Witness Sighting",
                "evidence_sources": [
                  { "kind": "WITNESS_REPORT", "facet_key": "witness:hub-witness-1", "detail": "Observed", "weight": 0.95, "last_seen_ms": ${nowMs - 30_000L} }
                ]
              },
              "spatial_resolution": "SHIFTED_AREA"
            }
        """.trimIndent()
        val parsedWitness = KokohoHubClient.ingestThreatObjectJson(witnessObjJson)
        assertNotNull(parsedWitness)
        assertEquals(55.0, parsedWitness!!.location.uncertaintyRadiusM, 0.001)
        assertEquals(20.0, parsedWitness.minUncertaintyRadiusM!!, 0.001)
        assertNull("Witness report must never carry liveDriftRadiusM", parsedWitness.liveDriftRadiusM)
        assertNull("Witness report location must never carry liveDriftRadiusM", parsedWitness.location.liveDriftRadiusM)

        // 3. /v1/trends snapshot with one fresh RF entity and one historical (> 5 min) entity
        val trendsJson = """
            {
              "server_time_ms": $nowMs,
              "catalog_revision": 42,
              "entities": [
                {
                  "entity_uuid": "trend-fresh-rf",
                  "primary_facet_key": "hw:mac:AA:BB:CC:DD:EE:02",
                  "category": "DHS_CBP",
                  "label": "CBP Patrol Vehicle",
                  "first_seen_ms": ${nowMs - 120_000L},
                  "last_seen_ms": ${nowMs - 60_000L},
                  "sighting_count": 3,
                  "estimated_lat": 32.2300,
                  "estimated_lon": -110.9600,
                  "uncertainty_radius_m": 90.0,
                  "min_uncertainty_radius_m": 32.0,
                  "live_drift_radius_m": 195.0,
                  "corroboration_count": 2,
                  "facets": ["hw:mac:AA:BB:CC:DD:EE:02"],
                  "what_code": "EQUIPPED_VEHICLE",
                  "spatial_resolution": "SHIFTED_AREA"
                },
                {
                  "entity_uuid": "trend-old-rf",
                  "primary_facet_key": "hw:mac:AA:BB:CC:DD:EE:03",
                  "category": "DHS_CBP",
                  "label": "Historical CBP Vehicle",
                  "first_seen_ms": ${nowMs - 900_000L},
                  "last_seen_ms": ${nowMs - 400_000L},
                  "sighting_count": 2,
                  "estimated_lat": 32.2350,
                  "estimated_lon": -110.9650,
                  "uncertainty_radius_m": 85.0,
                  "min_uncertainty_radius_m": 30.0,
                  "live_drift_radius_m": 220.0,
                  "corroboration_count": 1,
                  "facets": ["hw:mac:AA:BB:CC:DD:EE:03"],
                  "what_code": "EQUIPPED_VEHICLE",
                  "spatial_resolution": "SHIFTED_AREA"
                }
              ]
            }
        """.trimIndent()
        KokohoHubClient.applyTrendsSnapshotJsonForTest(ctx, trendsJson, nowMs)

        val activeByUuid = KokohoHubClient.activeObjects(nowMs, ttlMs = 3_600_000L).associateBy { it.uuid }
        val freshTrend = activeByUuid["trend-fresh-rf"]
        assertNotNull(freshTrend)
        assertEquals(90.0, freshTrend!!.location.uncertaintyRadiusM, 0.001)
        assertEquals(32.0, freshTrend.minUncertaintyRadiusM!!, 0.001)
        assertEquals(195.0, freshTrend.liveDriftRadiusM!!, 0.001)

        val oldTrend = activeByUuid["trend-old-rf"]
        assertNotNull(oldTrend)
        assertEquals(85.0, oldTrend!!.location.uncertaintyRadiusM, 0.001)
        assertEquals(30.0, oldTrend.minUncertaintyRadiusM!!, 0.001)
        assertNull("Historical sighting (> 5 min old) must drop liveDriftRadiusM", oldTrend.liveDriftRadiusM)
    }

    @Test
    fun reconcileMinUncertaintyPreservesTightestWithinSessionAndResetsOnRelocation() {
        val t0 = 1_797_200_000_000L

        // Same location (~12 m shift) and same session (30 s later): preserves tightest 26 m even when current radius widens to 85 m
        val preserved = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
            prevLat = 32.2226,
            prevLon = -110.9747,
            prevUpdatedAtMs = t0,
            prevMinM = 26,
            prevUncertaintyM = 40,
            newLat = 32.2227,
            newLon = -110.9747,
            newUpdatedAtMs = t0 + 30_000L,
            incomingMinM = 45,
            currentUncertaintyM = 85
        )
        assertEquals(26, preserved)

        // Incoming tighter precision (18 m) tightens minUncertaintyRadiusM to 18 m
        val tightened = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
            prevLat = 32.2226,
            prevLon = -110.9747,
            prevUpdatedAtMs = t0,
            prevMinM = 26,
            prevUncertaintyM = 40,
            newLat = 32.2226,
            newLon = -110.9747,
            newUpdatedAtMs = t0 + 15_000L,
            incomingMinM = 18,
            currentUncertaintyM = 55
        )
        assertEquals(18, tightened)

        // Significant relocation (~550 m north > 250 m threshold): resets cleanly to new location's own incomingMinM (70 m)
        val relocated = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
            prevLat = 32.2226,
            prevLon = -110.9747,
            prevUpdatedAtMs = t0,
            prevMinM = 22,
            prevUncertaintyM = 35,
            newLat = 32.2276,
            newLon = -110.9747,
            newUpdatedAtMs = t0 + 60_000L,
            incomingMinM = 70,
            currentUncertaintyM = 95
        )
        assertEquals(70, relocated)

        // New session (> 30 min gap at same spot): resets cleanly when incomingMinM is null
        val newSession = KokohoEntityReconciler.reconcileMinUncertaintyRadiusM(
            prevLat = 32.2226,
            prevLon = -110.9747,
            prevUpdatedAtMs = t0,
            prevMinM = 22,
            prevUncertaintyM = 35,
            newLat = 32.2226,
            newLon = -110.9747,
            newUpdatedAtMs = t0 + 45 * 60_000L,
            incomingMinM = null,
            currentUncertaintyM = 95
        )
        assertNull(newSession)
    }

    @Test
    fun rfMapEmitsDualPrecisionAndEphemeralDriftRingsWithAgencySortOrderAndWitnessGates() {
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val engine = FakeMapEngine(act, zoomLevel = 16.0)
        val rfMap = RfMap(act, engine)
        rfMap.loadStyle(dark = true) {}

        // Verify drift layers sit beneath primary/max_precision solid layers and use a dashed stroke
        val layerIds = engine.layers.map { it.getString("id") }
        val driftFillIdx = layerIds.indexOf("rf-precision-drift-fill")
        val driftLineIdx = layerIds.indexOf("rf-precision-drift-line")
        val primaryFillIdx = layerIds.indexOf("rf-precision-fill")
        val primaryLineIdx = layerIds.indexOf("rf-precision-line")
        assertTrue("Drift fill layer must be registered before primary fill", driftFillIdx in 0 until primaryFillIdx)
        assertTrue("Drift line layer must be registered before primary line", driftLineIdx in 0 until primaryLineIdx)
        val driftLinePaint = engine.layers[driftLineIdx].getJSONObject("paint")
        assertTrue("Drift line must configure line-dasharray", driftLinePaint.has("line-dasharray"))

        val nowMs = 1_797_300_000_000L
        fun groundThreat(
            uuid: String,
            agency: KokohoAgency,
            lat: Double,
            lon: Double,
            uncertaintyM: Int,
            minUncertM: Int? = null,
            liveDriftM: Int? = null,
            ageMs: Long = 45_000L,
            badges: List<EvidenceBadge> = listOf(EvidenceBadge("WIFI_BLE_OUI", "hw:mac:AA:BB:CC:00:00:01", "Router", 0.9, nowMs - ageMs)),
            epistemicStatus: String? = null,
            whatCode: String = "EQUIPPED_VEHICLE"
        ) = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = agency,
            label = uuid,
            posture = PostureColor.ORANGE,
            overallConfidence = 84,
            classificationConfidence = 86,
            spatialConfidence = 80,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = uncertaintyM,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = uuid,
            evidenceSources = badges,
            updatedAtMs = nowMs - ageMs,
            lat = lat,
            lon = lon,
            isApproximatedPosition = true,
            isPinpointed = false,
            whatCode = whatCode,
            spatialResolution = SpatialResolution.SHIFTED_AREA,
            threatLevel = 4,
            epistemicStatus = epistemicStatus,
            minUncertaintyRadiusM = minUncertM,
            liveDriftRadiusM = liveDriftM
        )

        // 1. Live RF-only ICE vehicle with tight inner precision (25 < 80 - 6) and outer live drift (180 > 80 + 15)
        val iceLive = groundThreat(
            uuid = "ice-dual",
            agency = KokohoAgency.DHS_ICE,
            lat = 32.2226,
            lon = -110.9747,
            uncertaintyM = 80,
            minUncertM = 25,
            liveDriftM = 180
        )
        // 2. Live RF-only TPD vehicle whose minUncert (75) is NOT < 80 - 6 and drift (92) is NOT > 80 + 15 -> primary only!
        val tpdMargin = groundThreat(
            uuid = "tpd-margin",
            agency = KokohoAgency.POLICE,
            lat = 32.2250,
            lon = -110.9747,
            uncertaintyM = 80,
            minUncertM = 75,
            liveDriftM = 92
        )
        // 3. Witness report with tight inner precision (22) AND a spurious liveDriftRadiusM (200) -> inner ring OK, drift MUST be omitted!
        val witnessThreat = groundThreat(
            uuid = "witness-no-drift",
            agency = KokohoAgency.DHS_CBP,
            lat = 32.2280,
            lon = -110.9747,
            uncertaintyM = 70,
            minUncertM = 22,
            liveDriftM = 200,
            badges = listOf(EvidenceBadge("WITNESS_REPORT", "witness:witness-no-drift", "Field report", 0.95, nowMs - 20_000L)),
            epistemicStatus = "CONFIRMED"
        )
        // 4. Historical RF-only sighting (> 5 min old) with minUncert (30) and stale liveDrift (210) -> inner ring OK, drift MUST be omitted!
        val historicalThreat = groundThreat(
            uuid = "hist-no-drift",
            agency = KokohoAgency.DHS_CBP,
            lat = 32.2310,
            lon = -110.9747,
            uncertaintyM = 90,
            minUncertM = 30,
            liveDriftM = 210,
            ageMs = 420_000L
        )
        // 5. TPD vehicle with dual rings to verify ICE strictly sorts above TPD across all rings
        val tpdDual = groundThreat(
            uuid = "tpd-dual",
            agency = KokohoAgency.POLICE,
            lat = 32.2340,
            lon = -110.9747,
            uncertaintyM = 80,
            minUncertM = 20,
            liveDriftM = 175
        )

        val snap = PostureSnapshot(
            color = PostureColor.ORANGE,
            headline = "ICE",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = iceLive,
            activeThreats = listOf(iceLive, tpdMargin, witnessThreat, historicalThreat, tpdDual),
            monitorGroups = emptyList(),
            mapThreats = listOf(iceLive, tpdMargin, witnessThreat, historicalThreat, tpdDual),
            enabledScopeText = "All",
            evaluatedAtMs = nowMs
        )

        rfMap.drawLive(emptyList(), precomputedSnap = snap)

        val precisionRaw = engine.dataBySource["rf-precision"]
        assertNotNull("rf-precision GeoJSON must be populated", precisionRaw)
        val features = JSONObject(precisionRaw!!).getJSONArray("features")

        fun featuresFor(mac: String): List<JSONObject> =
            (0 until features.length())
                .map { features.getJSONObject(it).getJSONObject("properties") }
                .filter { it.getString("mac") == mac }

        // Check ice-dual: all 3 rings (live_drift, primary, max_precision)
        val iceProps = featuresFor("kokoho:ice-dual")
        assertEquals(
            setOf(RfMap.RING_KIND_LIVE_DRIFT, RfMap.RING_KIND_PRIMARY, RfMap.RING_KIND_MAX_PRECISION),
            iceProps.map { it.getString("ringKind") }.toSet()
        )
        val iceDrift = iceProps.first { it.getString("ringKind") == RfMap.RING_KIND_LIVE_DRIFT }
        val icePrimary = iceProps.first { it.getString("ringKind") == RfMap.RING_KIND_PRIMARY }
        val iceInner = iceProps.first { it.getString("ringKind") == RfMap.RING_KIND_MAX_PRECISION }
        assertEquals(180.0, iceDrift.getDouble("radiusM"), 0.01)
        assertEquals(80.0, icePrimary.getDouble("radiusM"), 0.01)
        assertEquals(25.0, iceInner.getDouble("radiusM"), 0.01)
        assertTrue("Drift fill opacity must stay faint (<= 0.035)", iceDrift.getDouble("fillOpacity") <= 0.035)
        assertTrue("Drift line opacity must stay secondary (<= 0.44)", iceDrift.getDouble("lineOpacity") <= 0.44)
        assertTrue("Inner max-precision stroke must have higher contrast than primary", iceInner.getDouble("lineOpacity") > icePrimary.getDouble("lineOpacity"))
        assertTrue(
            "Inner ring sortKey must exceed primary sortKey, which must exceed drift sortKey",
            iceInner.getInt("sortKey") > icePrimary.getInt("sortKey") &&
                icePrimary.getInt("sortKey") > iceDrift.getInt("sortKey")
        )

        // Check tpd-margin: ONLY primary ring (margin thresholds respected strictly)
        val tpdMarginProps = featuresFor("kokoho:tpd-margin")
        assertEquals(listOf(RfMap.RING_KIND_PRIMARY), tpdMarginProps.map { it.getString("ringKind") })

        // Check witness-no-drift: primary + max_precision, ZERO live_drift
        val witnessProps = featuresFor("kokoho:witness-no-drift")
        val witnessKinds = witnessProps.map { it.getString("ringKind") }.toSet()
        assertEquals(setOf(RfMap.RING_KIND_PRIMARY, RfMap.RING_KIND_MAX_PRECISION), witnessKinds)
        assertFalse("Witness report must NEVER emit live_drift ring", RfMap.RING_KIND_LIVE_DRIFT in witnessKinds)

        // Check hist-no-drift: primary + max_precision, ZERO live_drift
        val histProps = featuresFor("kokoho:hist-no-drift")
        val histKinds = histProps.map { it.getString("ringKind") }.toSet()
        assertEquals(setOf(RfMap.RING_KIND_PRIMARY, RfMap.RING_KIND_MAX_PRECISION), histKinds)
        assertFalse("Historical sighting (> 5 min) must NEVER emit live_drift ring", RfMap.RING_KIND_LIVE_DRIFT in histKinds)

        // Check agency-rank sorting: ICE primary + inner sort strictly above TPD inner ring
        val tpdDualInner = featuresFor("kokoho:tpd-dual").first { it.getString("ringKind") == RfMap.RING_KIND_MAX_PRECISION }
        assertTrue(
            "ICE rings must strictly sort above TPD rings (${icePrimary.getInt("sortKey")} > ${tpdDualInner.getInt("sortKey")})",
            icePrimary.getInt("sortKey") > tpdDualInner.getInt("sortKey")
        )
    }
}
