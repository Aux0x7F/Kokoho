package org.tucsoncommunity.kokoho

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow
import org.tucsoncommunity.kokoho.ui.Airborne3dOverlayView
import org.tucsoncommunity.kokoho.ui.TerrainElevationSampler
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class KokohoMapTerrainAndTracksTest {

    @After
    fun tearDown() {
        TerrainElevationSampler.clearCacheForTest()
        PoliceAircraft.clearTrailsForTest()
    }

    @Test
    fun terrariumDecodingAndTrueMslTucsonElevationNeverReturnNegative() {
        // Sea level in Terrarium: (128 * 256 + 0 + 0) - 32768 = 0.0 m MSL
        assertEquals(0.0, TerrainElevationSampler.decodeTerrariumMeters(128, 0, 0), 0.001)
        // ~736 m MSL (Downtown Tucson): 32768 + 736 = 33504 -> R=130, G=224, B=0
        assertEquals(736.0, TerrainElevationSampler.decodeTerrariumMeters(130, 224, 0), 0.001)
        // ~2,791 m MSL (Mt. Lemmon): 32768 + 2791 = 35559 -> R=138, G=231, B=0
        assertEquals(2791.0, TerrainElevationSampler.decodeTerrariumMeters(138, 231, 0), 0.001)

        // Regional true-MSL fallback across Tucson, KTUS (~805 m), Foothills (~850+ m), and Mt. Lemmon (> 2,500 m)
        val downtownM = TerrainElevationSampler.estimateRegionalElevationM(32.2226, -110.9747)
        val ktusM = TerrainElevationSampler.estimateRegionalElevationM(32.1161, -110.9410)
        val foothillsM = TerrainElevationSampler.estimateRegionalElevationM(32.3200, -110.8900)
        val lemmonM = TerrainElevationSampler.estimateRegionalElevationM(32.4430, -110.7880)
        val maranaM = TerrainElevationSampler.estimateRegionalElevationM(32.4367, -111.2224)

        assertTrue("Downtown Tucson should be ~720-780 m MSL, got $downtownM", downtownM in 700.0..790.0)
        assertTrue("KTUS should be ~770-850 m MSL, got $ktusM", ktusM in 760.0..860.0)
        assertTrue("Catalina Foothills should exceed Downtown Tucson, got $foothillsM", foothillsM > downtownM + 60.0)
        assertTrue("Mt. Lemmon should exceed 2,500 m MSL, got $lemmonM", lemmonM > 2500.0)
        assertTrue("Marana basin must be positive true MSL, got $maranaM", maranaM > 500.0)

        // Cached Terrarium tile overrides regional estimate with exact bilinear interpolation
        val tc = TerrainElevationSampler.tileCoords(32.2226, -110.9747, TerrainElevationSampler.TERRAIN_SAMPLE_ZOOM)
        val grid = FloatArray(256 * 256) { 812.5f }
        TerrainElevationSampler.putTileForTest(tc.zoom, tc.tileX, tc.tileY, grid)
        val sampled = TerrainElevationSampler.sampleElevationM(null, 32.2226, -110.9747, allowAsyncFetch = false)
        assertEquals(812.5, sampled, 0.05)
    }

    @Test
    fun cameraOrbitElevationCompensationRaisesCameraSmoothlyWithoutSlammingOrWildJumps() {
        val baseZoom = 14.5
        val zoomUpMountain = TerrainElevationSampler.computeZoomForElevationDelta(
            lat = 32.4430,
            currentZoom = baseZoom,
            deltaElevM = 1950.0,
            viewportHeightPx = 1920
        )
        val zoomDownValley = TerrainElevationSampler.computeZoomForElevationDelta(
            lat = 32.2226,
            currentZoom = zoomUpMountain,
            deltaElevM = -1950.0,
            viewportHeightPx = 1920
        )
        // Positive ground shift raises camera eye distance (lower zoom number), bounded smoothly within 1.6 levels
        assertTrue("Climbing 1,950 m should pull zoom back smoothly, got $zoomUpMountain", zoomUpMountain < baseZoom)
        assertTrue("Zoom compensation must be clamped against wild jumps, got $zoomUpMountain", baseZoom - zoomUpMountain <= 1.61)
        assertTrue("Descending back to valley should zoom back in, got $zoomDownValley", zoomDownValley > zoomUpMountain)
    }

    @Test
    fun airborne3dPuckHeightAndProjectionNeverRenderUndergroundAndRespectPitchThreshold() {
        val foothillsGroundM = 920.0
        val lemmonGroundM = 2790.0

        // ADS-B helicopter at 4,200 ft MSL (1,280.16 m) over Foothills (920 m) -> ~360 m AGL
        val heliAglM = TerrainElevationSampler.computeAirborneHeightAboveGroundM(
            isAircraft = true,
            altitudeFtRaw = 4200,
            groundElevM = foothillsGroundM
        )
        assertEquals(1280.16 - 920.0, heliAglM, 0.5)

        // ADS-B aircraft whose barometric MSL is below Mt. Lemmon summit still clamps >= MIN_AIRBORNE_AGL_M
        val mountainSafeAglM = TerrainElevationSampler.computeAirborneHeightAboveGroundM(
            isAircraft = true,
            altitudeFtRaw = 8500,
            groundElevM = lemmonGroundM
        )
        assertTrue("Aircraft must never render underground on mountain terrain", mountainSafeAglM >= TerrainElevationSampler.MIN_AIRBORNE_AGL_M)

        // Remote ID drone at 220 ft AGL -> ~67 m AGL; WGS84 2,750 ft MSL over Tucson (740 m) -> ~98 m AGL
        val droneAglM = TerrainElevationSampler.computeAirborneHeightAboveGroundM(
            isAircraft = false,
            altitudeFtRaw = 220,
            groundElevM = 740.0
        )
        assertEquals(220 * 0.3048, droneAglM, 0.2)
        val droneGeoMslConverted = TerrainElevationSampler.computeAirborneHeightAboveGroundM(
            isAircraft = false,
            altitudeFtRaw = 2750,
            groundElevM = 740.0
        )
        assertEquals(2750 * 0.3048 - 740.0, droneGeoMslConverted, 0.5)

        // Screen projection stays flat at pitch <= 6 deg and lifts upward at pitch > 6 deg
        val flatProj = Airborne3dOverlayView.projectElevatedPoint3d(
            groundX = 540f,
            groundY = 960f,
            viewportWidthPx = 1080,
            viewportHeightPx = 1920,
            topPaddingPx = 0.0,
            cameraTiltDeg = 5.0,
            metersPerPixelAtTarget = 4.0,
            heightAboveGroundM = 350.0
        )
        assertEquals(0f, flatProj.liftPx, 0.001f)
        assertEquals(960f, flatProj.airY, 0.001f)

        val pitchedProj = Airborne3dOverlayView.projectElevatedPoint3d(
            groundX = 540f,
            groundY = 960f,
            viewportWidthPx = 1080,
            viewportHeightPx = 1920,
            topPaddingPx = 0.0,
            cameraTiltDeg = 48.0,
            metersPerPixelAtTarget = 4.0,
            heightAboveGroundM = 350.0
        )
        assertTrue("Pitched 3D airborne puck must lift above ground shadow, got airY=${pitchedProj.airY}", pitchedProj.airY < 920f)
        assertTrue(pitchedProj.liftPx > 40f)
    }

    @Test
    fun flightTracksAndLocalTrailsStrictlyFilterAndVertexClipToSelectedMapTimeWindow() {
        val nowMs = 1_770_000_000_000L
        val minMs = 60_000L

        // 1. Flight from 2 hours ago ([now - 135m, now - 105m]): hidden in 30m, shown in 3h / 24h / 1wk / 1mo
        val twoHoursAgoTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "tr-2h",
            entityUuid = "ent-amo-1",
            category = "DHS_AMO",
            label = "CBP Air Helicopter",
            startedAtMs = nowMs - 135 * minMs,
            endedAtMs = nowMs - 105 * minMs,
            simplifiedPolyline = listOf(
                listOf(32.2000, -110.9800),
                listOf(32.2200, -110.9600),
                listOf(32.2400, -110.9400)
            )
        )
        assertTrue(twoHoursAgoTrack.clippedPointsForWindow(nowMs, MapTimeWindow.MIN_30.windowMs).isEmpty())
        assertEquals(3, twoHoursAgoTrack.clippedPointsForWindow(nowMs, MapTimeWindow.HOURS_3.windowMs).size)
        assertEquals(3, twoHoursAgoTrack.clippedPointsForWindow(nowMs, MapTimeWindow.HOURS_24.windowMs).size)
        assertEquals(3, twoHoursAgoTrack.clippedPointsForWindow(nowMs, MapTimeWindow.WEEK_1.windowMs).size)
        assertEquals(3, twoHoursAgoTrack.clippedPointsForWindow(nowMs, MapTimeWindow.MONTH_1.windowMs).size)

        // 2. Active 60-minute flight ([now - 60m, now]): vertex-clipped to recent half in 30m, full in 3h
        val straddlingTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "tr-straddle",
            entityUuid = "ent-tpd-1",
            category = "POLICE",
            label = "TPD Air Support",
            startedAtMs = nowMs - 60 * minMs,
            endedAtMs = nowMs,
            simplifiedPolyline = listOf(
                listOf(32.1000, -110.9500),
                listOf(32.2000, -110.9500),
                listOf(32.3000, -110.9500)
            )
        )
        val clipped30m = straddlingTrack.clippedPointsForWindow(nowMs, MapTimeWindow.MIN_30.windowMs)
        assertTrue(clipped30m.size >= 2)
        // First vertex must be clipped near midpoint lat ~32.2000, not start lat 32.1000
        assertEquals(32.2000, clipped30m.first().first, 0.002)
        assertEquals(32.3000, clipped30m.last().first, 0.0001)
        val full3h = straddlingTrack.clippedPointsForWindow(nowMs, MapTimeWindow.HOURS_3.windowMs)
        assertEquals(32.1000, full3h.first().first, 0.0001)
        assertEquals(32.3000, full3h.last().first, 0.0001)

        // 3. Local ADS-B & pinpoint drone trails retain 24h non-destructively when toggling 30m <-> 3h <-> 24h
        PoliceAircraft.recordAirborneFix("A1B2C3", 32.2100, -110.9700, nowMs - 130 * minMs)
        PoliceAircraft.recordAirborneFix("A1B2C3", 32.2250, -110.9550, nowMs - 120 * minMs)
        PoliceAircraft.recordPinpointDroneFix("uas-1", "DRONE", "Autel Drone", 32.2200, -110.9700, nowMs - 125 * minMs)
        PoliceAircraft.recordPinpointDroneFix("uas-1", "DRONE", "Autel Drone", 32.2220, -110.9680, nowMs - 118 * minMs)

        assertTrue(PoliceAircraft.recentAirborneTrail("A1B2C3", nowMs, MapTimeWindow.MIN_30.windowMs, includeLandedWithinWindow = true).isEmpty())
        assertTrue(PoliceAircraft.recentDroneTrailsForWindow(nowMs, MapTimeWindow.MIN_30.windowMs).isEmpty())

        // Switching back up to 3h must still have the 2h-old fixes intact
        assertEquals(2, PoliceAircraft.recentAirborneTrail("A1B2C3", nowMs, MapTimeWindow.HOURS_3.windowMs, includeLandedWithinWindow = true).size)
        assertEquals(1, PoliceAircraft.recentDroneTrailsForWindow(nowMs, MapTimeWindow.HOURS_3.windowMs).size)
    }

    @Test
    fun mobileMapControlStackHasExact3ButtonsWithTerrainButtonRemoved() {
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val binding = org.tucsoncommunity.kokoho.databinding.ActivityMapBinding.inflate(android.view.LayoutInflater.from(act))

        // terrainButton and ic_map_terrain must be absent from the mobile layout and resources
        val terrainResId = act.resources.getIdentifier("terrainButton", "id", act.packageName)
        assertEquals("terrainButton must be removed from mobile map layout", 0, terrainResId)
        val terrainDrawableId = act.resources.getIdentifier("ic_map_terrain", "drawable", act.packageName)
        assertEquals("ic_map_terrain drawable must be removed", 0, terrainDrawableId)

        // Visible stack children in sideButtons must be [Compass, Location Reticle]; 3D moved to [Map/Sat | Heat | 3D] capsule
        val visibleStackIds = (0 until binding.sideButtons.childCount)
            .map { binding.sideButtons.getChildAt(it) }
            .filter { it.visibility == android.view.View.VISIBLE }
            .map { it.id }
        assertEquals(
            listOf(
                binding.orientationButton.id,
                binding.centerButton.id
            ),
            visibleStackIds
        )
        assertEquals(android.view.View.GONE, binding.buildings3dButton.visibility)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(Prefs.mapBuildings3d(ctx))
        Prefs.setMapBuildings3d(ctx, true)
        assertTrue(Prefs.mapBuildings3d(ctx))
        Prefs.setMapBuildings3d(ctx, false)
        assertFalse(Prefs.mapBuildings3d(ctx))

        // Default theme mode is strictly "system", and all map style URIs are self-hosted on Hub (zero openfreemap.org)
        assertEquals(Prefs.THEME_SYSTEM, Prefs.themeMode(ctx))
        assertFalse(Prefs.mapSatellite(ctx))
        Prefs.setMapSatellite(ctx, true)
        assertTrue(Prefs.mapSatellite(ctx))
        Prefs.setMapSatellite(ctx, false)
        for (uri in listOf(
            org.tucsoncommunity.kokoho.ui.MapLibreEngine.lightStyleUri(ctx),
            org.tucsoncommunity.kokoho.ui.MapLibreEngine.darkStyleUri(ctx),
            org.tucsoncommunity.kokoho.ui.MapLibreEngine.satelliteStyleUri(ctx)
        )) {
            assertFalse("Map style URI must not hit third-party openfreemap.org: $uri", uri.contains("openfreemap.org"))
            assertTrue("Map style URI must point to Hub /tiles/styles/: $uri", uri.contains("/tiles/styles/"))
        }
    }

    @Test
    fun rfMapTapOnFlightTrackSelectsAircraftAndWindowSwitchUpdatesFlightTracksImmediately() {
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val sourceData = mutableMapOf<String, String>()
        val addedSources = mutableSetOf<String>()
        var simulatedTrackHitUuid: String? = null
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 12.5, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.35, -110.75, 32.10, -111.05)
            override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { (layer, _) ->
                    if (layer == "rf-flight-tracks" && simulatedTrackHitUuid != null) listOf(simulatedTrackHitUuid!!) else emptyList()
                })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val nowMs = System.currentTimeMillis()
        PoliceAircraft.recordAirborneFix("AC9911", 32.2100, -110.9800, nowMs - 20_000L)
        PoliceAircraft.recordAirborneFix("AC9911", 32.2300, -110.9600, nowMs - 5_000L)

        val airThreat = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "air-uuid-9911",
            trackUuid = "air-uuid-9911",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO,
            label = "CBP Air",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            overallConfidence = 95,
            classificationConfidence = 96,
            spatialConfidence = 94,
            estimatedDistanceM = 1200,
            uncertaintyRadiusM = 25,
            bearingDeg = 45,
            closingVelocityMps = null,
            recurrenceSummary = "CBP Air AS350 (N123AB)",
            evidenceSources = emptyList(),
            updatedAtMs = nowMs - 5_000L,
            lat = 32.2300,
            lon = -110.9600,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            isHelicopter = true,
            aircraftHex = "AC9911",
            altitudeFtAgl = 3800
        )
        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            headline = "Elevated",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = airThreat,
            activeThreats = listOf(airThreat),
            monitorGroups = emptyList(),
            mapThreats = listOf(airThreat),
            enabledScopeText = ""
        )

        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        var selected: org.tucsoncommunity.kokoho.ui.RfMap.MapSelection? = null
        rfMap.onSelectTarget = { selected = it }
        rfMap.loadStyle(dark = true) {}

        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.MIN_30)
        rfMap.drawLive(emptyList(), snap)
        val tracksJson = sourceData["rf-flight-tracks"].orEmpty()
        assertTrue("rf-flight-tracks must encode entity hex property for hit testing", tracksJson.contains("\"hex\":\"air-uuid-9911\""))

        // Tapping the flight track line selects the aircraft for details
        simulatedTrackHitUuid = "air-uuid-9911"
        rfMap.onTap(200f, 200f, null)
        val det = selected as? org.tucsoncommunity.kokoho.ui.RfMap.MapSelection.Detection
        assertEquals("air-uuid-9911", det?.entityUuid)
        assertEquals("DHS_AMO", det?.agencyCode)

        // Switching to ∞ (ALL_TIME) retains flight tracks across history; Confirmed filter hides unconfirmed tracks
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.HEAT)
        rfMap.onTimeWindowChanged(MapTimeWindow.HEAT)
        rfMap.drawLive(emptyList(), snap)
        assertTrue("∞ all-time window must retain rf-flight-tracks", sourceData["rf-flight-tracks"].orEmpty().contains("\"hex\":\"air-uuid-9911\""))
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapConfirmationFilter(
            act,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapConfirmationFilter.CONFIRMED
        )
        rfMap.drawLive(emptyList(), snap)
        assertTrue("Confirmed filter must hide unconfirmed flight tracks", sourceData["rf-flight-tracks"].orEmpty().contains("\"features\":[]"))
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapConfirmationFilter(
            act,
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapConfirmationFilter.ALL
        )
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.MIN_30)
    }

    @Test
    fun unpinpointedDroneAirspaceDomeCappedAt400FtRendersAndHitTestsIn3dAndCollapsesAtLowPitch() {
        // 1. Physics: R <= 121.92 m -> full hemisphere peaking at R; R > 121.92 m -> capped at 121.92 m (400 ft AGL)
        assertEquals(80.0, TerrainElevationSampler.droneDomeCeilingHeightM(80.0), 0.001)
        assertEquals(80.0, TerrainElevationSampler.droneDomeSliceRadiusM(80.0, 0.0), 0.001)
        assertEquals(0.0, TerrainElevationSampler.droneDomeSliceRadiusM(80.0, 80.0), 0.001)

        assertEquals(121.92, TerrainElevationSampler.droneDomeCeilingHeightM(250.0), 0.001)
        assertEquals(250.0, TerrainElevationSampler.droneDomeSliceRadiusM(250.0, 0.0), 0.001)
        val expectedCapR = kotlin.math.sqrt(250.0 * 250.0 - 121.92 * 121.92)
        assertEquals(expectedCapR, TerrainElevationSampler.droneDomeSliceRadiusM(250.0, 121.92), 0.01)

        // 2. End-to-end RfMap + Airborne3dOverlayView across pitch <= 4 deg and pitch > 4 deg
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val layerVisibility = mutableMapOf<String, Boolean>()
        val addedSources = mutableSetOf<String>()
        var currentTilt = 0.0
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) {}
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override fun setLayerVisible(layer: String, visible: Boolean) { layerVisibility[layer] = visible }
            override val camera get() = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 15.0, 0.0, currentTilt)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.25, -110.94, 32.20, -111.00)
            override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
            override fun projectScreen(lat: Double, lon: Double): android.graphics.PointF {
                val dx = ((lon - (-110.9747)) * 93000.0 / 2.5).toFloat()
                val dy = -((lat - 32.2226) * 111000.0 / 2.5).toFloat()
                return android.graphics.PointF(540f + dx, 960f + dy)
            }
            override fun metersPerPixelAtLat(lat: Double): Double = 2.5
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { emptyList() })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val nowMs = System.currentTimeMillis()
        val unpinpointedDrone = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "uas-oui-dome-1",
            trackUuid = "uas-oui-dome-1",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE,
            label = "Drone",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 92,
            spatialConfidence = 70,
            estimatedDistanceM = 200,
            uncertaintyRadiusM = 200,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Tactical Drone Beacon",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge("TACTICAL_DRONE_OUI", "uas:mac:60:60:1F:AA:BB:CC", "DJI sUAS", 0.9, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = false,
            isPinpointed = false,
            isDrone = true
        )
        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            headline = "Elevated",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = unpinpointedDrone,
            activeThreats = listOf(unpinpointedDrone),
            monitorGroups = emptyList(),
            mapThreats = listOf(unpinpointedDrone),
            enabledScopeText = ""
        )

        val overlay = Airborne3dOverlayView(act)
        overlay.layout(0, 0, 1080, 1920)
        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        var selected: org.tucsoncommunity.kokoho.ui.RfMap.MapSelection? = null
        rfMap.onSelectTarget = { selected = it }
        rfMap.attachAirborneOverlay(overlay)
        rfMap.loadStyle(dark = true) {}

        // At pitch = 3.0 deg (<= 4 deg), 2D circle stays visible and 3D dome overlay stays hidden
        currentTilt = 3.0
        rfMap.drawLive(emptyList(), snap)
        assertEquals(android.view.View.GONE, overlay.visibility)
        assertEquals(true, layerVisibility["rf-drone-dome-2d-fill"])

        // At pitch = 42.0 deg (> 4 deg), 2D circle hides and 3D capped dome renders + hit-tests cleanly
        currentTilt = 42.0
        rfMap.syncAirbornePitchState(0.0)
        assertEquals(android.view.View.VISIBLE, overlay.visibility)
        assertEquals(false, layerVisibility["rf-drone-dome-2d-fill"])

        val canvasBmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
        overlay.draw(android.graphics.Canvas(canvasBmp))

        // Tapping inside the 3D airspace dome selects the unpinpointed drone detection
        rfMap.onTap(540f, 945f, null)
        val det = selected as? org.tucsoncommunity.kokoho.ui.RfMap.MapSelection.Detection
        assertEquals("uas-oui-dome-1", det?.entityUuid)
        assertEquals("DRONE", det?.agencyCode)
    }

    @Test
    fun operatorsNeverRenderBubblesAndRemoteIdDronesUpTo40mArePinpointed() {
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val sourceData = mutableMapOf<String, String>()
        val addedSources = mutableSetOf<String>()
        var currentTilt = 0.0
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera get() = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 15.0, 0.0, currentTilt)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.25, -110.94, 32.20, -111.00)
            override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
            override fun projectScreen(lat: Double, lon: Double): android.graphics.PointF {
                val dx = ((lon - (-110.9747)) * 93000.0 / 2.5).toFloat()
                val dy = -((lat - 32.2226) * 111000.0 / 2.5).toFloat()
                return android.graphics.PointF(540f + dx, 960f + dy)
            }
            override fun metersPerPixelAtLat(lat: Double): Double = 2.5
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { emptyList() })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val nowMs = System.currentTimeMillis()
        assertEquals(
            "Tactical Drone",
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix("Tactical Drone + Operator")
        )

        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        val overlay = Airborne3dOverlayView(act)
        overlay.layout(0, 0, 1080, 1920)
        rfMap.attachAirborneOverlay(overlay)
        rfMap.loadStyle(dark = true) {}

        // 1. Remote ID drone with uncertaintyRadiusM = 36 (<= 40) and uas:alt_ft_agl / uas:op evidence is treated as pinpointed!
        val ridDrone36m = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "rid-drone-36m",
            trackUuid = "rid-drone-36m",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE,
            label = "Likely Tactical Drone + Operator",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.RED,
            overallConfidence = 94,
            classificationConfidence = 95,
            spatialConfidence = 92,
            estimatedDistanceM = 140,
            uncertaintyRadiusM = 36,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Airborne at 180 ft AGL + Operator",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge("REMOTE_ID_UAS", "uas:mac:60:60:1F:11:22:33", "DJI Mavic 3E", 0.92, nowMs),
                org.tucsoncommunity.kokoho.posture.EvidenceBadge("REMOTE_ID_OP", "uas:op:32.22100,-110.97300", "Pilot GPS", 0.80, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = true,
            isPinpointed = false,
            isDrone = true,
            altitudeFtAgl = 180,
            operatorLat = 32.2210,
            operatorLon = -110.9730
        )
        assertTrue("Remote ID drone with uncertaintyRadiusM <= 40 must be pinpointed", rfMap.isPinpointedDrone(ridDrone36m))
        assertFalse(rfMap.isUnpinpointedDrone(ridDrone36m))

        // 2. Unpinpointed drone with operatorLat/operatorLon + standalone uas:op:* entity:
        //    ONLY the flying unpinpointed drone gets a bubble; neither operator gets a 2D circle or 3D sphere!
        val unpinpointedWithOp = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "unpin-drone-with-op",
            trackUuid = "unpin-drone-with-op",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE,
            label = "Suspected Tactical Drone + Operator",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            overallConfidence = 82,
            classificationConfidence = 90,
            spatialConfidence = 68,
            estimatedDistanceM = 190,
            uncertaintyRadiusM = 190,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "DJI DroneID + Operator",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge("TACTICAL_DRONE_OUI", "uas:mac:60:60:1F:44:55:66", "DJI sUAS", 0.90, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.2232,
            lon = -110.9740,
            isApproximatedPosition = false,
            isPinpointed = false,
            isDrone = true,
            operatorLat = 32.2218,
            operatorLon = -110.9752
        )
        val standaloneOp = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "standalone-uas-op-1",
            trackUuid = "standalone-uas-op-1",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DRONE,
            label = "Drone + Operator",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW,
            overallConfidence = 80,
            classificationConfidence = 85,
            spatialConfidence = 75,
            estimatedDistanceM = 210,
            uncertaintyRadiusM = 160,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Remote ID Pilot + Operator",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge("REMOTE_ID_OP", "uas:op:32.22050,-110.97600", "Pilot GPS", 0.85, nowMs)
            ),
            updatedAtMs = nowMs,
            lat = 32.2205,
            lon = -110.9760,
            isApproximatedPosition = true,
            isPinpointed = false,
            isDrone = true,
            operatorLat = 32.2205,
            operatorLon = -110.9760,
            hardwareIdentifier = "uas:op:32.22050,-110.97600"
        )
        assertTrue(rfMap.isStandaloneDroneOperator(standaloneOp))
        assertFalse(rfMap.isDroneDetection(standaloneOp))

        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.RED,
            headline = "Drone",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = ridDrone36m,
            activeThreats = listOf(ridDrone36m, unpinpointedWithOp, standaloneOp),
            monitorGroups = emptyList(),
            mapThreats = listOf(ridDrone36m, unpinpointedWithOp, standaloneOp),
            enabledScopeText = ""
        )
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.MIN_30)
        val pins = rfMap.drawLive(emptyList(), snap)

        // Exactly ONE pin/bubble in PRECISION (for unpinpointedWithOp only; ridDrone36m and standaloneOp have ZERO bubbles!)
        assertEquals(1, pins.size)
        assertEquals("kokoho:unpin-drone-with-op", pins.single().mac)
        assertFalse("Legacy '+ Operator' suffix must be stripped", pins.single().label.contains("+ Operator", ignoreCase = true))

        val precisionFeatures = org.json.JSONObject(sourceData["rf-precision"]!!).getJSONArray("features")
        assertEquals("Only the unpinpointed flying drone may have a radius polygon", 1, precisionFeatures.length())
        assertEquals("kokoho:unpin-drone-with-op", precisionFeatures.getJSONObject(0).getJSONObject("properties").getString("mac"))

        // All 3 operators render as crisp ground dots in rf-drone-ops, and both flying drones with operators render tethers
        val opsFeatures = org.json.JSONObject(sourceData["rf-drone-ops"]!!).getJSONArray("features")
        assertEquals("All 3 operators must render as crisp ground dots in rf-drone-ops", 3, opsFeatures.length())
        val lineFeatures = org.json.JSONObject(sourceData["rf-drone-lines"]!!).getJSONArray("features")
        assertEquals("Both flying drones with operator coordinates must render dashed tethers", 2, lineFeatures.length())

        // Tilt to 3D (pitch = 45 deg) and verify 3D overlay draws cleanly with zero operator bubbles
        currentTilt = 45.0
        rfMap.syncAirbornePitchState(0.0)
        val bmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
        overlay.draw(android.graphics.Canvas(bmp))
    }

    @Test
    fun unpinpointedAircraft3dSpheresCapAt8000FtOrModeSAltitudeAndHitTestCleanly() {
        // 1. Physics: unpinpointed aircraft ceiling defaults to 2,438.4 m (8,000 ft AGL) vs 121.92 m (400 ft AGL) for drones
        assertEquals(1200.0, TerrainElevationSampler.aircraftDomeCeilingHeightM(1200.0), 0.001)
        assertEquals(2438.4, TerrainElevationSampler.aircraftDomeCeilingHeightM(3500.0), 0.001)
        val expectedAirCapR = kotlin.math.sqrt(3500.0 * 3500.0 - 2438.4 * 2438.4)
        assertEquals(expectedAirCapR, TerrainElevationSampler.aircraftDomeSliceRadiusM(3500.0, 2438.4), 0.05)

        // When Mode-S altitude is known (e.g. 4,500 ft MSL over ~742 m MSL Tucson -> ~629.6 m AGL), sphere caps at Mode-S AGL
        val tucsonElevM = TerrainElevationSampler.estimateRegionalElevationM(32.2226, -110.9747)
        val knownModeSAglM = TerrainElevationSampler.computeAirborneHeightAboveGroundM(true, 4500, tucsonElevM)
        assertEquals(knownModeSAglM, TerrainElevationSampler.aircraftDomeCeilingHeightM(2400.0, knownModeSAglM), 0.01)
        assertTrue(knownModeSAglM < TerrainElevationSampler.MAX_AIRCRAFT_AIRSPACE_M)
        assertTrue(knownModeSAglM > TerrainElevationSampler.MAX_DRONE_AIRSPACE_M)

        // 2. Mode-S heardNearby without CPR GPS produces isPinpointed = false in KokohoPostureEngine
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = System.currentTimeMillis()
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.clearLocalState()
        org.tucsoncommunity.kokoho.posture.KokohoHubClient.clearCachedObjects()
        org.tucsoncommunity.kokoho.service.ScanForegroundService.setLastFixForTest(
            android.location.Location("test").apply {
                latitude = 32.2226
                longitude = -110.9747
                time = nowMs
            }
        )
        PoliceAircraft.clearTrailsForTest()
        PoliceAircraft.shared.clear()
        PoliceAircraft.latest = emptyList()
        PoliceAircraft.latestAt = 0L
        PoliceAircraft.local = emptyList()
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setAdsbEnabled(ctx, true)
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setEnabledAgencies(ctx, org.tucsoncommunity.kokoho.posture.KokohoAgency.entries.toSet())
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapVisibleAgencies(ctx, org.tucsoncommunity.kokoho.posture.KokohoAgency.entries.toSet())
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setEnabledAircraftAgencies(ctx, org.tucsoncommunity.kokoho.posture.KokohoAgency.entries.toSet())
        PoliceAircraft.localUnlocated = listOf(
            PoliceAircraft.Seen(
                plane = PoliceAircraft.Plane(
                    hex = "a0aa61",
                    callsign = "OMAHA1",
                    registration = "N142CS",
                    type = "P3",
                    owner = "US CUSTOMS AND BORDER PROTECTION",
                    lat = Double.NaN,
                    lon = Double.NaN,
                    altitudeFt = 5200,
                    speedKt = null,
                    trackDeg = null,
                    military = false
                ),
                hit = org.tucsoncommunity.kokoho.detect.Hit(
                    org.tucsoncommunity.kokoho.detect.Category.AIRCRAFT,
                    "Police aircraft in radio range: US Customs And Border Protection",
                    60,
                    "Mode-S transponder heard without CPR GPS",
                    PoliceAircraft.VIA_LOCAL
                )
            )
        )
        PoliceAircraft.localAt = nowMs
        val evalSnap = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(ctx, nowMs)
        val modeSThreat = evalSnap.mapThreats.firstOrNull { it.aircraftHex == "A0AA61" }
        org.junit.Assert.assertNotNull("Unlocated Mode-S CBP aircraft must appear in mapThreats", modeSThreat)
        assertTrue(modeSThreat!!.isAircraft)
        assertFalse("Unlocated Mode-S aircraft without CPR GPS must have isPinpointed = false", modeSThreat.isPinpointed)
        assertTrue("Unlocated Mode-S aircraft must have wide uncertainty radius > 65m", modeSThreat.uncertaintyRadiusM > 65)

        // 3. RfMap + Airborne3dOverlayView renders unpinpointed aircraft in DRONE_DOME_2D at pitch <= 4 deg and 3D sphere at pitch > 4 deg
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val sourceData = mutableMapOf<String, String>()
        val layerVisibility = mutableMapOf<String, Boolean>()
        val addedSources = mutableSetOf<String>()
        var currentTilt = 0.0
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override fun setLayerVisible(layer: String, visible: Boolean) { layerVisibility[layer] = visible }
            override val camera get() = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 12.2, 0.0, currentTilt)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.35, -110.80, 32.10, -111.10)
            override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
            override fun projectScreen(lat: Double, lon: Double): android.graphics.PointF {
                val dx = ((lon - (-110.9747)) * 93000.0 / 28.0).toFloat()
                val dy = -((lat - 32.2226) * 111000.0 / 28.0).toFloat()
                return android.graphics.PointF(540f + dx, 960f + dy)
            }
            override fun metersPerPixelAtLat(lat: Double): Double = 28.0
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { emptyList() })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val overlay = Airborne3dOverlayView(act)
        overlay.layout(0, 0, 1080, 1920)
        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        var selected: org.tucsoncommunity.kokoho.ui.RfMap.MapSelection? = null
        rfMap.onSelectTarget = { selected = it }
        rfMap.attachAirborneOverlay(overlay)
        rfMap.loadStyle(dark = true) {}

        currentTilt = 2.0
        rfMap.drawLive(emptyList(), evalSnap)
        assertEquals(android.view.View.GONE, overlay.visibility)
        assertEquals(true, layerVisibility["rf-drone-dome-2d-fill"])
        // Unpinpointed aircraft must NOT appear as a pinpoint icon in rf-aircraft
        assertEquals(0, org.json.JSONObject(sourceData["rf-aircraft"]!!).getJSONArray("features").length())
        assertTrue(sourceData["rf-precision"].orEmpty().contains(modeSThreat.uuid))

        // Tilt to 46 deg (> 4 deg): 3D aircraft sphere renders and interior tap selects the aircraft
        currentTilt = 46.0
        rfMap.syncAirbornePitchState(0.0)
        assertEquals(android.view.View.VISIBLE, overlay.visibility)
        assertEquals(false, layerVisibility["rf-drone-dome-2d-fill"])
        val canvasBmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
        overlay.draw(android.graphics.Canvas(canvasBmp))

        rfMap.onTap(540f, 940f, null)
        val det = selected as? org.tucsoncommunity.kokoho.ui.RfMap.MapSelection.Detection
        assertEquals(modeSThreat.uuid, det?.entityUuid)
    }

    @Test
    fun monitorCenterCentroidDistanceDrivesPostureAndFormatsDistanceWithParenthesizedAccuracy() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = 1_775_000_000_000L
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setImperialUnits(ctx, true)

        val centroidLat = 32.2226
        val centroidLon = -110.9747
        // CBP centroid with uncertainty_radius_m = 450m (~0.3 mi), stationary (velocity_mps = 0)
        KokohoHubClient.ingestThreatObjectJson(
            """
            {
              "uuid": "cbp-tcr-centroid-0001",
              "track_uuid": "cbp-tcr-track-0001",
              "updated_at_ms": $nowMs,
              "confidence": { "overall": 0.91, "classification": 0.95, "spatial": 0.82, "temporal_freshness": 1.0 },
              "location": {
                "lat": $centroidLat,
                "lon": $centroidLon,
                "uncertainty_radius_m": 450.0,
                "h3_res8": 614259430555648010,
                "bearing_deg": 0.0,
                "velocity_mps": 0.0,
                "propagation_class": "GROUND_DIRECT"
              },
              "classification": {
                "master_group": "DHS",
                "category": "DHS_CBP",
                "label": "CBP Fleet Unit",
                "recurrence_summary": "CBP Fleet Router",
                "evidence_sources": [
                  {
                    "kind": "WIFI_BLE_OUI",
                    "facet_key": "hw:mac:00:30:44:77:88:99",
                    "detail": "CBP Fleet Router",
                    "weight": 0.90,
                    "last_seen_ms": $nowMs
                  }
                ]
              }
            }
            """.trimIndent()
        )

        fun setUserMetersNorth(distM: Double, ts: Long) {
            val (uLat, uLon) = org.tucsoncommunity.kokoho.ui.MapGeo.offset(centroidLat, centroidLon, distM, 0.0)
            org.tucsoncommunity.kokoho.service.ScanForegroundService.setLastFixForTest(
                android.location.Location("test").apply {
                    latitude = uLat
                    longitude = uLon
                    time = ts
                }
            )
        }

        // 1. At 1,000 m (> 850 m) from center centroid -> YELLOW, subtext shows center distance + (±accuracy)
        setUserMetersNorth(1_000.0, nowMs + 1_000L)
        val snap1000 = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(ctx, nowMs + 1_000L)
        assertEquals(org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW, snap1000.color)
        assertTrue("Expected ~0.6 mi (±0.3 mi) in subheadline, got '${snap1000.subheadline}'", snap1000.subheadline.contains("~0.6 mi (±0.3 mi)"))

        // 2. Driving closer to 500 m (301..850 m) from center centroid -> ORANGE
        setUserMetersNorth(500.0, nowMs + 5_000L)
        val snap500 = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(ctx, nowMs + 5_000L)
        assertEquals(org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE, snap500.color)
        assertTrue("Expected ~0.3 mi (±0.3 mi) in subheadline, got '${snap500.subheadline}'", snap500.subheadline.contains("~0.3 mi (±0.3 mi)"))

        // 3. Driving right past at 120 m (<= 300 m, inside the 450 m circle!) -> RED (never stuck at ORANGE or bare ±0.3 mi!)
        setUserMetersNorth(120.0, nowMs + 10_000L)
        val snap120 = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(ctx, nowMs + 10_000L)
        assertEquals(
            "Driving 120 m from centroid must trigger RED even when uncertaintyRadiusM = 450 m",
            org.tucsoncommunity.kokoho.posture.PostureColor.RED,
            snap120.color
        )
        assertEquals(120.0, snap120.primaryThreat!!.estimatedDistanceM.toDouble(), 5.0)
        assertTrue(
            "Monitor subtext inside uncertainty circle must show center distance ~400 ft (±0.3 mi), never bare ±0.3 mi; got '${snap120.subheadline}'",
            snap120.subheadline.contains("~400 ft (±0.3 mi)")
        )

        KokohoHubClient.clearCachedObjects()
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.clearLocalState()
    }

    @Test
    fun peplinkPosSuppressionDronePilotSeparationAndMonotonicGpsGuard() {
        val sig = org.tucsoncommunity.kokoho.posture.KokohoSignatures
        // 1. South-side TrakkaStream, RV/SOHO PEPLINK_<4hex>, municipal sc-RD*-Maint, and Aloha_POS are suppressed
        assertEquals(null, sig.matchOuiOrSsid("D4:13:F8:18:DB:A9", "TrakkaStream", "Peplink"))
        assertEquals(null, sig.matchOuiOrSsid("D4:13:F8:04:AB:CA", "PEPLINK_3BE0", "Peplink"))
        assertEquals(null, sig.matchOuiOrSsid("10:56:CA:92:29:48", "sc-RD3147-Maint", "Peplink"))
        assertFalse(sig.isCompanionKitDevice("00:01:21:1F:77:40", "Aloha_POS391944", "WatchGuard"))

        // Bare 24-bit Peplink OUI resolves honestly to SUSPICIOUS, while field-attested subblocks remain active HSI signatures
        assertEquals(
            org.tucsoncommunity.kokoho.posture.KokohoAgency.SUSPICIOUS,
            sig.matchOuiOrSsid("D4:13:F8:99:11:22", "", "Peplink")?.first
        )
        assertEquals(
            org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_HSI,
            sig.matchOuiOrSsid("D4:13:F8:0A:41:08", "PEPLINK_4594", "Peplink")?.first
        )

        // 2. Drone airframes never conflate "[Drone Operator]" capability or suffix
        val droneCaps = sig.inferCapabilitiesFromEvidence(
            listOf("uas:mac:60:60:1F:32:99:8B", "uas:op:32.14801,-110.91989"),
            listOf("Tactical Drone")
        )
        assertFalse("Drone airframe must not infer Drone Operator capability", "Drone Operator" in droneCaps)
        assertEquals(
            "Tactical Drone",
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.sanitizeDroneOperatorSuffix("Tactical Drone [Drone Operator]")
        )

        // 3. Monotonic GPS guard rejects older or sudden coarse fused fixes after a precise GPS fix
        val preciseRef = android.location.Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            time = 1_000_000L
            accuracy = 6f
        }
        val olderFix = android.location.Location("fused").apply {
            latitude = 32.2100
            longitude = -110.9800
            time = 995_000L
            accuracy = 8f
        }
        val coarseNetworkJump = android.location.Location("fused").apply {
            latitude = 32.2150
            longitude = -110.9820
            time = 1_002_000L
            accuracy = 120f
        }
        val newerPrecise = android.location.Location("gps").apply {
            latitude = 32.2230
            longitude = -110.9747
            time = 1_001_000L
            accuracy = 7f
        }
        assertFalse(org.tucsoncommunity.kokoho.ui.MapGps.shouldAcceptLiveFix(olderFix, preciseRef))
        assertFalse(org.tucsoncommunity.kokoho.ui.MapGps.shouldAcceptLiveFix(coarseNetworkJump, preciseRef))
        assertTrue(org.tucsoncommunity.kokoho.ui.MapGps.shouldAcceptLiveFix(newerPrecise, preciseRef))
    }

    @Test
    fun updateCheckerComparesNextSubversionsAndLedgerPreservesDronePilotTether() {
        val uc = org.tucsoncommunity.kokoho.util.UpdateChecker
        assertTrue(uc.isNewer("1.3.15-next.7", "1.3.15-next.6"))
        assertFalse(uc.isNewer("1.3.15-next.6", "1.3.15-next.7"))
        assertTrue(uc.isNewer("1.3.16", "1.3.16-next.7"))
        assertFalse(uc.isNewer("1.3.16-next.7", "1.3.16"))
        assertTrue(uc.isNewer("1.3.17-next.1", "1.3.16-next.9"))

        // Legacy debug build with currentChannel="public" + "-next.6" must still accept "/v1/update/next" updates
        val nextManifest = uc.parseLatest(
            """
            {
              "channel": "next",
              "version": "1.3.17-next.1",
              "version_code": 1433,
              "apk_url": "https://kokoho.tucsoncommunity.online/v1/update/next/kokoho-next-debug.apk"
            }
            """.trimIndent()
        )
        assertTrue(
            uc.isUpdateAvailable(
                latest = nextManifest,
                currentChannel = "public",
                currentVersionCode = 1428,
                currentVersionName = "1.3.15-next.6",
                currentManifestPath = "/v1/update/next"
            )
        )
        assertFalse(
            "Public release channel must never cross-contaminate next manifest",
            uc.isUpdateAvailable(
                latest = nextManifest,
                currentChannel = "public",
                currentVersionCode = 1432,
                currentVersionName = "1.3.16",
                currentManifestPath = "/v1/update/latest"
            )
        )

        // Ledger round-trip preserves Remote ID operator GPS, AGL altitude, and pinpoint status for 18m drones
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = System.currentTimeMillis()
        val droneBadges = listOf(
            org.tucsoncommunity.kokoho.posture.EvidenceBadge("DERIVED_ENTITY", "uas:mac:38:1D:14:10:51:57", "Skydio X2E", 0.9, nowMs),
            org.tucsoncommunity.kokoho.posture.EvidenceBadge("DERIVED_ENTITY", "uas:alt_ft_agl:377", "Skydio X2E", 0.9, nowMs),
            org.tucsoncommunity.kokoho.posture.EvidenceBadge("DERIVED_ENTITY", "uas:op:32.34023,-110.98364", "Skydio X2E", 0.9, nowMs)
        )
        val extracted = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.extractDroneTelemetryFromFacets(
            droneBadges.map { it.facetKey }
        )
        assertEquals(32.34023, extracted.operatorLat!!, 1e-5)
        assertEquals(-110.98364, extracted.operatorLon!!, 1e-5)
        assertEquals(377, extracted.altFtAgl)
        assertTrue(extracted.isDroneFacet)

        // Stale (>15m) ground detections >450m down the street do not nag Monitor
        val staleDownStreet = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "stale-cbp-down-street",
            trackUuid = "stale-cbp-down-street",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_CBP,
            label = "CBP",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW,
            overallConfidence = 80,
            classificationConfidence = 80,
            spatialConfidence = 80,
            estimatedDistanceM = 950,
            uncertaintyRadiusM = 40,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "CBP",
            evidenceSources = emptyList(),
            updatedAtMs = nowMs - 60 * 60_000L,
            lat = 32.2300,
            lon = -110.8100,
            isApproximatedPosition = true,
            isPinpointed = false
        )
        assertFalse(
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
                threat = staleDownStreet,
                hasUserLoc = true,
                nowMs = nowMs,
                heardLocallyLive = false
            )
        )
        assertTrue(
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
                threat = staleDownStreet.copy(updatedAtMs = nowMs - 2 * 60_000L),
                hasUserLoc = true,
                nowMs = nowMs,
                heardLocallyLive = false
            )
        )
    }

    @Test
    fun manifestDisablesBackupAndCleartextAndLocksExtractionRules() {
        val root = java.io.File("src/main")
        val manifest = java.io.File(root, "AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))

        val netCfg = java.io.File(root, "res/xml/network_security_config.xml").readText()
        assertTrue(netCfg.contains("<base-config cleartextTrafficPermitted=\"false\">"))

        val extraction = java.io.File(root, "res/xml/data_extraction_rules.xml").readText()
        val transferBlock = extraction.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        assertTrue(transferBlock.contains("<exclude domain=\"database\" path=\".\" />"))
        assertTrue(transferBlock.contains("<exclude domain=\"sharedpref\" path=\".\" />"))
        assertFalse(transferBlock.contains("<include"))
    }

    @Test
    fun tildeTisbUnificationPrefersCleanerSourceComplimentsDiversityAndProjectsCurvedTrendAndPuckHalo() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowMs = 1_795_760_000_000L

        // 1. Canonical unification keys normalize leading `~` across `adsb:icao:~268A43`, `ICAO ~268A43`, and `~268a43`
        val keysTilde = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys(
            facets = listOf("adsb:icao:~268a43"),
            hardwareIdentifier = "ICAO ~268A43",
            aircraftHex = "~268a43"
        )
        val keysClean = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.canonicalUnificationKeys(
            facets = listOf("adsb:icao:268A43")
        )
        assertEquals(setOf("adsb:icao:268A43"), keysTilde)
        assertEquals(keysClean, keysTilde)

        // 2. Multi-source aircraft reconciliation: local jumpy UUIDv7 (`180 m`) + Hub gate-smoothed UUIDv5 (`25 m`)
        val localUuidV7 = "019a9f00-1111-7222-8333-444455556666"
        val hubUuidV5 = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.deterministicUuidV5("adsb:icao:268A43")
        val localJumpy = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = localUuidV7,
            trackUuid = localUuidV7,
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.SUSPICIOUS,
            label = "Aircraft · 268A43",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW,
            overallConfidence = 66,
            classificationConfidence = 62,
            spatialConfidence = 70,
            estimatedDistanceM = 1_450,
            uncertaintyRadiusM = 180,
            bearingDeg = null,
            closingVelocityMps = 46.0,
            recurrenceSummary = "Aircraft · 268A43",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "TISB_AIR",
                    facetKey = "adsb:icao:~268A43",
                    detail = "Aircraft circling overhead (ICAO 268A43 · TIS-B Radar · 3000 ft)",
                    weight = 0.72,
                    lastSeenMs = nowMs - 4_000L
                )
            ),
            updatedAtMs = nowMs - 4_000L,
            lat = 32.2265,
            lon = -110.8330,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            isCircling = true,
            aircraftHex = "~268A43",
            altitudeFtAgl = 3000,
            sightingCount = 4,
            capabilities = listOf("1090 MHz Receiver")
        )
        val hubClean = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = hubUuidV5,
            trackUuid = hubUuidV5,
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.SUSPICIOUS,
            label = "Suspicious Aircraft (Obscured Hex)",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            overallConfidence = 82,
            classificationConfidence = 78,
            spatialConfidence = 88,
            estimatedDistanceM = 1_120,
            uncertaintyRadiusM = 25,
            bearingDeg = 180,
            closingVelocityMps = 48.0,
            recurrenceSummary = "Suspicious Aircraft (Obscured Hex) · 8 orbits over Broadway & Pantano Wash",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "ADSB_AIR",
                    facetKey = "adsb:icao:268A43",
                    detail = "Hub TIS-B Gate Tracker (8 orbits · 420 ft AGL)",
                    weight = 0.90,
                    lastSeenMs = nowMs - 2_000L
                )
            ),
            updatedAtMs = nowMs - 2_000L,
            lat = 32.2208,
            lon = -110.8231,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            isCircling = true,
            aircraftTrackDeg = 180.0,
            aircraftHex = "268A43",
            altitudeFtAgl = 3000,
            sightingCount = 8,
            capabilities = listOf("Loiter Orbit Gate")
        )
        val evaluated = linkedMapOf(localUuidV7 to localJumpy)
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.reconcileRemoteAndLocalForTest(
            context = ctx,
            evaluated = evaluated,
            remoteThreats = mapOf(hubUuidV5 to hubClean),
            nowMs = nowMs
        )
        assertEquals("Local and Hub TIS-B copies must collapse to exactly 1 entity", 1, evaluated.size)
        val unified = evaluated[hubUuidV5]!!
        assertEquals(32.2208, unified.lat!!, 1e-5)
        assertEquals(-110.8231, unified.lon!!, 1e-5)
        assertEquals(25, unified.uncertaintyRadiusM)
        assertEquals("Suspicious Aircraft (Obscured Hex)", unified.label)
        assertEquals("268A43", unified.aircraftHex)
        assertEquals("Both local receiver and Hub gate badges must be retained", 2, unified.evidenceSources.size)
        assertTrue(unified.capabilities.contains("1090 MHz Receiver"))
        assertTrue(unified.capabilities.contains("Loiter Orbit Gate"))
        assertTrue(unified.capabilities.contains("Multi-Source Air Track"))
        assertEquals("Multi-source corroboration must boost classification confidence (+6)", 84, unified.classificationConfidence)

        // 3. Curvature-aware kinematic trend path: orbital curve vs linear transit vs wild radar jitter
        val orbitCenterLat = 32.2208
        val orbitCenterLon = -110.8273
        val orbitRadiusM = 420.0
        val omegaRadPerSec = Math.toRadians(5.0) // ~5 deg/s clockwise orbit (~72s full turn)
        val orbitFixes = (0..6).map { idx ->
            val tSec = -30.0 + idx * 5.0 // -30s .. 0s
            val ang = omegaRadPerSec * tSec
            val lat = orbitCenterLat + (orbitRadiusM * kotlin.math.cos(ang)) / 111_132.0
            val lon = orbitCenterLon + (orbitRadiusM * kotlin.math.sin(ang)) / (111_320.0 * kotlin.math.cos(Math.toRadians(orbitCenterLat)))
            PoliceAircraft.FlightFix(nowMs + (tSec * 1000.0).toLong(), lat, lon, 914.0)
        }
        // Inject a single-frame radar spike into secondary fixes; mergeMultiSourceFlightFixes must filter it out
        val noisySecondary = listOf(
            PoliceAircraft.FlightFix(nowMs - 17_500L, orbitCenterLat + 0.045, orbitCenterLon - 0.045, 914.0)
        )
        val cleanMerged = PoliceAircraft.mergeMultiSourceFlightFixes(orbitFixes, noisySecondary, nowMs)
        assertEquals("Single-frame teleportation radar spike must be rejected", orbitFixes.size, cleanMerged.size)

        val anchorFix = orbitFixes.last()
        val curvedTrend = PoliceAircraft.projectKinematicTrendPath(
            anchorLat = anchorFix.lat,
            anchorLon = anchorFix.lon,
            recentFixes = cleanMerged,
            nowMs = nowMs,
            horizonSec = 45.0
        )
        assertEquals(11, curvedTrend.size)
        assertEquals(anchorFix.lat, curvedTrend.first().first, 1e-6)
        assertEquals(anchorFix.lon, curvedTrend.first().second, 1e-6)
        // At t=0 on top of the clockwise circle (north of center, heading east = 90 deg), a straight tangent would stay at
        // `lat == anchorFix.lat`, whereas a 45s (~225 deg) clockwise orbit curves south past `orbitCenterLat`!
        assertTrue(
            "Orbiting aircraft trend must curve clockwise south of center rather than flying off on a straight tangent",
            curvedTrend.last().first < orbitCenterLat
        )

        // Wild alternating-sign radar jitter around one spot must suppress trend projection (`emptyList()`)
        val jitterFixes = listOf(
            PoliceAircraft.FlightFix(nowMs - 25_000L, 32.2208, -110.8273),
            PoliceAircraft.FlightFix(nowMs - 20_000L, 32.2220, -110.8273),
            PoliceAircraft.FlightFix(nowMs - 15_000L, 32.2206, -110.8271),
            PoliceAircraft.FlightFix(nowMs - 10_000L, 32.2219, -110.8274),
            PoliceAircraft.FlightFix(nowMs - 5_000L, 32.2209, -110.8272)
        )
        assertTrue(
            "Alternating radar jitter must not project a bogus trend vector",
            PoliceAircraft.projectKinematicTrendPath(32.2209, -110.8272, jitterFixes, nowMs).isEmpty()
        )

        // 4. RfMap: zero doubled aircraft pucks, dashed `rf-flight-trends` emitted, and selection halo centered on latest puck!
        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val sourceData = mutableMapOf<String, String>()
        val addedSources = mutableSetOf<String>()
        var simulatedTrackHitUuid: String? = null
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) {}
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2208, -110.8273, 13.5, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.35, -110.75, 32.10, -111.05)
            override fun toLatLon(x: Float, y: Float) = 32.1900 to -110.8800 // deliberately far from latest puck!
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { (layer, _) ->
                    if (layer == "rf-flight-tracks" && simulatedTrackHitUuid != null) listOf(simulatedTrackHitUuid!!) else emptyList()
                })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val liveWallMs = System.currentTimeMillis()
        for (idx in 0..6) {
            val tSec = -30.0 + idx * 5.0
            val ang = omegaRadPerSec * tSec
            val lat = orbitCenterLat + (orbitRadiusM * kotlin.math.cos(ang)) / 111_132.0
            val lon = orbitCenterLon + (orbitRadiusM * kotlin.math.sin(ang)) / (111_320.0 * kotlin.math.cos(Math.toRadians(orbitCenterLat)))
            PoliceAircraft.recordAirborneFix("~268A43", lat, lon, liveWallMs + (tSec * 1000.0).toLong(), 914.0, hubUuidV5)
        }
        val latestPuckLat = orbitCenterLat + orbitRadiusM / 111_132.0
        val latestPuckLon = orbitCenterLon
        val liveUnifiedThreat = unified.copy(
            updatedAtMs = liveWallMs - 1_000L,
            lat = latestPuckLat,
            lon = latestPuckLon
        )
        // Also include a historical aircraft track whose flight-path center-of-mass is miles away from its latest puck!
        val histTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "tr-hist-puck",
            entityUuid = "hist-air-uuid",
            category = "DHS_AMO",
            label = "CBP Air AS350",
            startedAtMs = liveWallMs - 20 * 60_000L,
            endedAtMs = liveWallMs - 8 * 60_000L,
            simplifiedPolyline = listOf(
                listOf(32.1000, -110.9900, (liveWallMs - 20 * 60_000L).toDouble()),
                listOf(32.1500, -110.9400, (liveWallMs - 14 * 60_000L).toDouble()),
                listOf(32.2450, -110.8550, (liveWallMs - 8 * 60_000L).toDouble()) // latest puck of historical track!
            )
        )
        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        var selected: org.tucsoncommunity.kokoho.ui.RfMap.MapSelection? = null
        rfMap.onSelectTarget = {
            selected = it
            rfMap.drawSelection(it)
        }
        rfMap.loadStyle(dark = true) {}
        rfMap.seedCachedAirStateForTest(tracks = mapOf("hist-air-uuid" to histTrack))
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.MIN_30)
        org.tucsoncommunity.kokoho.util.Prefs.setFlightCautionLevel(
            act,
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID
        )

        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            headline = "Elevated",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = liveUnifiedThreat,
            activeThreats = listOf(liveUnifiedThreat),
            monitorGroups = emptyList(),
            mapThreats = listOf(liveUnifiedThreat),
            enabledScopeText = "",
            evaluatedAtMs = liveWallMs
        )
        rfMap.drawLive(emptyList(), snap)

        // Verify `rf-flight-trends` dashed prediction path is emitted for the live circling aircraft
        val trendsGeoJson = org.json.JSONObject(sourceData["rf-flight-trends"].orEmpty())
        val trendFeats = trendsGeoJson.getJSONArray("features")
        assertEquals("Live circling aircraft must emit 1 dashed forward trend path", 1, trendFeats.length())
        val trendCoords = trendFeats.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertTrue("Forward trend curve must contain multi-step curved vertices", trendCoords.length() >= 8)

        // Tap near the start/middle of the historical flight path (`toLatLon` = 32.1900, -110.8800):
        // selection halo MUST snap to the aircraft's latest puck `(32.2450, -110.8550)`, NOT the tap point or path centroid!
        simulatedTrackHitUuid = "hist-air-uuid"
        rfMap.onTap(120f, 120f, null)
        val histSel = selected as? org.tucsoncommunity.kokoho.ui.RfMap.MapSelection.Detection
        assertEquals("hist-air-uuid", histSel?.entityUuid)
        assertEquals(32.2450, histSel!!.lat, 1e-4)
        assertEquals(-110.8550, histSel.lon, 1e-4)
        val selPinJson = org.json.JSONObject(sourceData["rf-selected-pin"].orEmpty())
        val selPinCoord = selPinJson.getJSONArray("features").getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(-110.8550, selPinCoord.getDouble(0), 1e-4)
        assertEquals(32.2450, selPinCoord.getDouble(1), 1e-4)

        // Even if an external caller passes a stale/centroid coordinate for the aircraft selection,
        // `drawSelection` and `drawLive` must snap the halo onto the latest rendered aircraft puck!
        rfMap.drawSelection(
            histSel.copy(lat = 32.1500, lon = -110.9400) // bogus center-of-mass coordinate
        )
        val snappedPinJson = org.json.JSONObject(sourceData["rf-selected-pin"].orEmpty())
        val snappedCoord = snappedPinJson.getJSONArray("features").getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(-110.8550, snappedCoord.getDouble(0), 1e-4)
        assertEquals(32.2450, snappedCoord.getDouble(1), 1e-4)
    }

    @Test
    fun aircraftTrackPolylinesResolveTo75PercentOpacityAcrossLayersAndEmitters() {
        assertEquals(0.75, org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_OPACITY, 1e-6)
        assertEquals(0.75f, org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_OPACITY_F, 1e-6f)
        assertEquals(0xBF, org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_ALPHA)
        assertEquals(191, org.tucsoncommunity.kokoho.ui.RfMap.AIRCRAFT_TRACK_ALPHA)

        val act = org.robolectric.Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).setup().get()
        val addedSources = mutableSetOf<String>()
        val sourceData = mutableMapOf<String, String>()
        val addedLayers = mutableMapOf<String, org.json.JSONObject>()
        val fakeEngine = object : org.tucsoncommunity.kokoho.ui.MapEngine {
            override val provider = org.tucsoncommunity.kokoho.ui.MapEngine.Provider.OPENFREEMAP
            override val view = android.view.View(act)
            override val credit = ""
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: android.os.Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: android.os.Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) { loaded(true) }
            override val styleLoaded = true
            override fun hasSource(id: String) = id in addedSources
            override fun addImage(id: String, bitmap: android.graphics.Bitmap) {}
            override fun addSource(id: String) { addedSources += id }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: org.json.JSONObject) { addedLayers[json.getString("id")] = json }
            override fun setPaint(layer: String, name: String, value: String) {}
            override val camera = org.tucsoncommunity.kokoho.ui.MapEngine.Camera(32.2226, -110.9747, 12.5, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = org.tucsoncommunity.kokoho.ui.MapEngine.Box(32.35, -110.75, 32.10, -111.05)
            override fun toLatLon(x: Float, y: Float) = 32.2226 to -110.9747
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: android.graphics.RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { emptyList() })
            }
            override fun setMarker(bitmap: android.graphics.Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = true
            override val puckOn = true
            override fun pushFix(fix: android.location.Location) {}
            override fun follow(mode: org.tucsoncommunity.kokoho.ui.MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val rfMap = org.tucsoncommunity.kokoho.ui.RfMap(act, fakeEngine)
        rfMap.loadStyle(dark = true) {}

        // 1. Style layer default line-opacity for both rf-flight-tracks and highlighted aircraft rf-trace must be 0.75
        val flightTracksLayer = addedLayers["rf-flight-tracks"]
        val traceLayer = addedLayers["rf-trace"]
        org.junit.Assert.assertNotNull("rf-flight-tracks layer must be registered", flightTracksLayer)
        org.junit.Assert.assertNotNull("rf-trace layer must be registered", traceLayer)
        val flightTracksOpacityExpr = flightTracksLayer!!.getJSONObject("paint").getJSONArray("line-opacity")
        val traceOpacityExpr = traceLayer!!.getJSONObject("paint").getJSONArray("line-opacity")
        assertEquals(0.75, flightTracksOpacityExpr.getDouble(flightTracksOpacityExpr.length() - 1), 1e-6)
        assertEquals(0.75, traceOpacityExpr.getDouble(traceOpacityExpr.length() - 1), 1e-6)

        // 2. Local ADS-B aircraft trail + Hub projected aircraft track both emit feature opacity = 0.75
        val nowMs = System.currentTimeMillis()
        PoliceAircraft.recordAirborneFix("AB1234", 32.2100, -110.9800, nowMs - 20_000L)
        PoliceAircraft.recordAirborneFix("AB1234", 32.2300, -110.9600, nowMs - 5_000L)

        val localAirThreat = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = "air-local-op75",
            trackUuid = "air-local-op75",
            agency = org.tucsoncommunity.kokoho.posture.KokohoAgency.DHS_AMO,
            label = "CBP Air",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            overallConfidence = 95,
            classificationConfidence = 96,
            spatialConfidence = 94,
            estimatedDistanceM = 1200,
            uncertaintyRadiusM = 25,
            bearingDeg = 45,
            closingVelocityMps = null,
            recurrenceSummary = "CBP Air AS350",
            evidenceSources = emptyList(),
            updatedAtMs = nowMs - 5_000L,
            lat = 32.2300,
            lon = -110.9600,
            isApproximatedPosition = true,
            isPinpointed = true,
            isAircraft = true,
            isHelicopter = true,
            aircraftHex = "AB1234",
            altitudeFtAgl = 3800
        )
        val hubTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "trk-hub-op75",
            entityUuid = "air-hub-op75",
            category = "DHS_AMO",
            label = "CBP Air (N999BP)",
            startedAtMs = nowMs - 120_000L,
            endedAtMs = nowMs - 10_000L,
            avgVelocityMps = 45.0,
            simplifiedPolyline = listOf(
                listOf(32.2000, -110.9500, (nowMs - 120_000L).toDouble()),
                listOf(32.2150, -110.9400, (nowMs - 60_000L).toDouble()),
                listOf(32.2300, -110.9300, (nowMs - 10_000L).toDouble())
            )
        )
        rfMap.seedCachedAirStateForTest(tracks = mapOf("air-hub-op75" to hubTrack))
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, MapTimeWindow.MIN_30)
        org.tucsoncommunity.kokoho.util.Prefs.setFlightCautionLevel(
            act,
            org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID
        )
        val snap = org.tucsoncommunity.kokoho.posture.PostureSnapshot(
            color = org.tucsoncommunity.kokoho.posture.PostureColor.ORANGE,
            headline = "Elevated",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = localAirThreat,
            activeThreats = listOf(localAirThreat),
            monitorGroups = emptyList(),
            mapThreats = listOf(localAirThreat),
            enabledScopeText = "",
            evaluatedAtMs = nowMs
        )
        rfMap.drawLive(emptyList(), snap)

        val tracksGeo = org.json.JSONObject(sourceData["rf-flight-tracks"].orEmpty()).getJSONArray("features")
        assertTrue("Expected both local ADS-B and Hub aircraft tracks rendered", tracksGeo.length() >= 2)
        for (i in 0 until tracksGeo.length()) {
            val props = tracksGeo.getJSONObject(i).getJSONObject("properties")
            if (!props.optBoolean("is_drone", false)) {
                assertEquals(
                    "Aircraft track feature ${props.optString("hex")} must have 0.75 opacity",
                    0.75,
                    props.getDouble("opacity"),
                    1e-6
                )
            }
        }

        // 3. Highlighted selected aircraft trace on rf-trace also resolves to 0.75 opacity
        rfMap.drawTrace(
            points = listOf(32.2100 to -110.9800, 32.2300 to -110.9600),
            color = "#38BDF8",
            entityUuid = "air-local-op75",
            isAircraft = true
        )
        val traceGeo = org.json.JSONObject(sourceData["rf-trace"].orEmpty()).getJSONArray("features")
        assertEquals(1, traceGeo.length())
        val traceProps = traceGeo.getJSONObject(0).getJSONObject("properties")
        assertTrue(traceProps.getBoolean("is_aircraft"))
        assertEquals(0.75, traceProps.getDouble("opacity"), 1e-6)
    }
}
