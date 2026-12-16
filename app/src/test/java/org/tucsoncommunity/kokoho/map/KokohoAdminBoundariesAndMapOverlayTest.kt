package org.tucsoncommunity.kokoho.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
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
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.ui.MapEngine
import org.tucsoncommunity.kokoho.ui.MapFragment
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KokohoAdminBoundariesAndMapOverlayTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoAdminBoundaries.clearParcelCacheForTest()
        Prefs.setMapAdminBoundariesEnabled(ctx, false)
    }

    @After
    fun tearDown() {
        KokohoAdminBoundaries.clearParcelCacheForTest()
        Prefs.setMapAdminBoundariesEnabled(ctx, false)
    }

    @Test
    fun loadsAll94OfficialAdminBoundaryFeaturesFromAssets() {
        val zones = KokohoAdminBoundaries.zones(ctx)
        assertEquals(94, zones.size)
        val countsByTier = zones.groupingBy { it.tier }.eachCount()
        assertEquals(15, countsByTier["county"])
        assertEquals(6, countsByTier["city"])
        assertEquals(3, countsByTier["tribal"])
        assertEquals(5, countsByTier["supervisor"])
        assertEquals(6, countsByTier["ward"])
        assertEquals(4, countsByTier["division"])
        assertEquals(55, countsByTier["beat"])
    }

    @Test
    fun resolves5151EBroadwayInTucsonMidtown() {
        val res = KokohoAdminBoundaries.resolveAt(ctx, 32.2216, -110.8824, includeParcel = false)
        assertEquals("Pima County", res.county?.name)
        assertEquals("City of Tucson", res.city?.name)
        assertEquals(true, res.city?.incorporated)
        assertNull(res.tribal)
        assertEquals("Sup. Dist. 5", res.supervisor?.shortName)
        assertEquals("Ward 6", res.ward?.shortName)
        assertEquals("TPD Midtown", res.division?.shortName)
        assertEquals("TPD Midtown 5 (T305)", res.beat?.name)
        assertEquals("CITY_POLICE", res.beat?.agency)

        val rows = MapFragment.buildAdminSideRailRows(res, zoom = 14.0)
        assertEquals(listOf("COUNTY", "CITY", "DISTRICT", "DIVISION", "BEAT"), rows.map { it.tag })
        assertEquals("Pima County", rows[0].value)
        assertEquals("City of Tucson", rows[1].value)
        assertEquals("Sup. Dist. 5 · Ward 6", rows[2].value)
        assertEquals("TPD Midtown", rows[3].value)
        assertEquals("TPD Midtown 5 (T305)", rows[4].value)
    }

    @Test
    fun resolvesIceFieldOfficeOnSCountryClub() {
        val res = KokohoAdminBoundaries.resolveAt(ctx, 32.1558, -110.9270, includeParcel = false)
        assertEquals("Pima County", res.county?.name)
        assertEquals("City of Tucson", res.city?.name)
        assertEquals("Sup. Dist. 2", res.supervisor?.shortName)
        assertEquals("Ward 5", res.ward?.shortName)
        assertEquals("TPD South", res.division?.shortName)
        assertEquals("TPD South 7 (T107)", res.beat?.name)
        assertEquals("CITY_POLICE", res.beat?.agency)
    }

    @Test
    fun resolvesOroValleyAndPcsdBeat() {
        val res = KokohoAdminBoundaries.resolveAt(ctx, 32.3909, -110.9665, includeParcel = false)
        assertEquals("Pima County", res.county?.name)
        assertEquals("Town of Oro Valley", res.city?.name)
        assertEquals(true, res.city?.incorporated)
        assertEquals("Sup. Dist. 1", res.supervisor?.shortName)
        assertNull(res.ward)
        assertNull(res.division)
        assertNotNull(res.beat)
        assertEquals("COUNTY_SHERIFF", res.beat?.agency)
        assertTrue(res.beat!!.name.startsWith("PCSD "))
    }

    @Test
    fun resolvesUnincorporatedPimaCountyAndPcsdBeat() {
        val res = KokohoAdminBoundaries.resolveAt(ctx, 32.2979, -110.9196, includeParcel = false)
        assertEquals("Pima County", res.county?.name)
        assertEquals("Unincorporated Pima County", res.city?.name)
        assertEquals(false, res.city?.incorporated)
        assertEquals("Sup. Dist. 1", res.supervisor?.shortName)
        assertNull(res.ward)
        assertNull(res.division)
        assertNotNull(res.beat)
        assertEquals("COUNTY_SHERIFF", res.beat?.agency)
        assertEquals("PCSD Rincon District Beat 3 (R3)", res.beat?.name)
    }

    @Test
    fun slippyTileMathAtZoom15AndParcelResolutionAndLruCap() {
        // 5151 E Broadway, Tucson AZ: exact z=15 Web Mercator slippy tile coordinates
        val tile = KokohoAdminBoundaries.latLonToTile(32.2216, -110.8824, 15)
        assertEquals(15, tile.z)
        assertEquals(6291, tile.x)
        assertEquals(13283, tile.y)

        // Bounded tile fanout for a tight street viewport around 5151 E Broadway
        val tiles = KokohoAdminBoundaries.tilesForBounds(
            north = 32.226,
            east = -110.878,
            south = 32.217,
            west = -110.887,
            z = 15,
            maxTiles = 9
        )
        assertTrue(tiles.isNotEmpty())
        assertTrue(tiles.size <= 9)
        assertEquals(tile, tiles.first())

        // Insert a synthetic parcel tile and verify point-in-polygon parcel resolution & overlay formatting
        val parcelGeoJson = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "type": "Feature",
                  "geometry": {
                    "type": "Polygon",
                    "coordinates": [[
                      [-110.8832, 32.2210],
                      [-110.8816, 32.2210],
                      [-110.8816, 32.2222],
                      [-110.8832, 32.2222],
                      [-110.8832, 32.2210]
                    ]]
                  },
                  "properties": {
                    "apn": "127-01-005D",
                    "address": "5151 E Broadway Bl",
                    "zoning": "OCR-2",
                    "acres": 1.85
                  }
                }
              ]
            }
        """.trimIndent()
        KokohoAdminBoundaries.putParcelTileForTest(tile, parcelGeoJson)

        val resolved = KokohoAdminBoundaries.resolveAt(ctx, 32.2216, -110.8824, includeParcel = true)
        assertNotNull(resolved.parcel)
        assertEquals("127-01-005D", resolved.parcel?.apn)
        assertEquals("5151 E Broadway Bl", resolved.parcel?.address)
        assertEquals("OCR-2", resolved.parcel?.zoning)
        assertEquals(1.85, resolved.parcel?.acres ?: 0.0, 1e-6)
        assertEquals("127-01-005D · 5151 E Broadway Bl (OCR-2)", resolved.parcel?.formatOverlayText())

        // Side-rail includes PARCEL row strictly at zoom >= 15.0
        val rowsZ14 = MapFragment.buildAdminSideRailRows(resolved, zoom = 14.9)
        assertFalse(rowsZ14.any { it.tag == "PARCEL" })
        val rowsZ15 = MapFragment.buildAdminSideRailRows(resolved, zoom = 15.0)
        assertEquals("127-01-005D · 5151 E Broadway Bl (OCR-2)", rowsZ15.last().value)
        assertEquals("PARCEL", rowsZ15.last().tag)

        // LRU cache caps cleanly at MAX_CACHED_PARCEL_TILES (24)
        for (i in 0 until 30) {
            KokohoAdminBoundaries.putParcelTileForTest(
                KokohoAdminBoundaries.TileCoord(15, 6200 + i, 13350),
                """{"type":"FeatureCollection","features":[]}"""
            )
        }
        assertEquals(KokohoAdminBoundaries.MAX_CACHED_PARCEL_TILES, KokohoAdminBoundaries.cachedParcelTileCount())
    }

    @Test
    fun osmCreditAndScaleBarAreAnchoredBottomLeftAndClearBottomPanels() {
        val themedCtx = ContextThemeWrapper(ctx, R.style.Theme_Kokoho)
        val root = LayoutInflater.from(themedCtx).inflate(R.layout.activity_map, FrameLayout(themedCtx), false)
        val osmCredit = root.findViewById<android.view.View>(R.id.osmCredit)
        val scaleBar = root.findViewById<android.view.View>(R.id.scaleBar)
        assertNotNull(osmCredit)
        assertNotNull(scaleBar)

        val creditLp = osmCredit.layoutParams as FrameLayout.LayoutParams
        val scaleLp = scaleBar.layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.BOTTOM or Gravity.START, creditLp.gravity)
        assertEquals(Gravity.BOTTOM or Gravity.START, scaleLp.gravity)

        // Idle map with no visible bottom panels (only system bottom inset)
        assertEquals(
            48,
            MapFragment.computeBottomLeftClearancePx(
                visibleBottomPanelChildrenHeightPx = 0,
                bottomPanelPaddingBottomPx = 0,
                compactControlsHeightPx = 0,
                compactControlsVisible = false,
                compactControlsMarginBottomPx = 0,
                compactControlsTranslationY = 0f,
                systemBottomInsetPx = 48,
                embedded = false
            )
        )
        // Selection card or controls visible inside bottomPanel lifts osmCredit cleanly above it
        assertEquals(
            240,
            MapFragment.computeBottomLeftClearancePx(
                visibleBottomPanelChildrenHeightPx = 220,
                bottomPanelPaddingBottomPx = 20,
                compactControlsHeightPx = 0,
                compactControlsVisible = false,
                compactControlsMarginBottomPx = 0,
                compactControlsTranslationY = 0f,
                systemBottomInsetPx = 48,
                embedded = false
            )
        )
        // Compact controls visible in embedded mode lifts osmCredit above the FAB row
        assertEquals(
            136,
            MapFragment.computeBottomLeftClearancePx(
                visibleBottomPanelChildrenHeightPx = 0,
                bottomPanelPaddingBottomPx = 0,
                compactControlsHeightPx = 120,
                compactControlsVisible = true,
                compactControlsMarginBottomPx = 16,
                compactControlsTranslationY = 0f,
                systemBottomInsetPx = 0,
                embedded = true
            )
        )
    }

    @Test
    fun boundariesTogglePersistsInPrefsAndAppearsInMapOptionsCapsule() {
        assertFalse(Prefs.mapAdminBoundariesEnabled(ctx))
        var callbackVal: Boolean? = null
        val bar = MapFragment.buildConsolidatedMapOptionsRow(
            context = ctx,
            capsuleBackground = { GradientDrawable() },
            pillHighlightDrawable = { if (it) GradientDrawable() else null },
            pillTextColor = { if (it) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() },
            onToggleBoundaries = { callbackVal = it }
        )
        assertEquals("map_opt_boundaries", bar.boundariesToggleBtn.tag)
        assertFalse(bar.boundariesToggleBtn.isSelected)

        bar.boundariesToggleBtn.performClick()
        assertTrue(Prefs.mapAdminBoundariesEnabled(ctx))
        assertEquals(true, callbackVal)
        assertTrue(bar.boundariesToggleBtn.isSelected)

        bar.boundariesToggleBtn.performClick()
        assertFalse(Prefs.mapAdminBoundariesEnabled(ctx))
        assertEquals(false, callbackVal)
        assertFalse(bar.boundariesToggleBtn.isSelected)
    }

    @Test
    fun rfMapInsertsAdminAndParcelLayersStrictlyBelowTacticalLayers() {
        val act = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val addedLayers = mutableListOf<String>()
        val addedLayerJsonById = LinkedHashMap<String, JSONObject>()
        val visibilityByLayer = LinkedHashMap<String, Boolean>()
        val sourceData = LinkedHashMap<String, String>()
        var styleReady = false
        val fakeEngine = object : MapEngine {
            override val provider = MapEngine.Provider.OPENFREEMAP
            override val view: View = View(act)
            override val credit = "test"
            override val labelFont = listOf("Noto Sans Regular")
            override fun onCreate(state: Bundle?) {}
            override fun onStart() {}
            override fun onResume() {}
            override fun onPause() {}
            override fun onStop() {}
            override fun onLowMemory() {}
            override fun onSaveInstanceState(out: Bundle) {}
            override fun onDestroy() {}
            override fun whenReady(ready: () -> Unit) { ready() }
            override fun setStyle(dark: Boolean, loaded: (Boolean) -> Unit) {
                styleReady = true
                loaded(true)
            }
            override val styleLoaded: Boolean get() = styleReady
            override fun hasSource(id: String): Boolean = sourceData.containsKey(id)
            override fun addImage(id: String, bitmap: Bitmap) {}
            override fun addSource(id: String) { sourceData[id] = "" }
            override fun setData(source: String, geoJson: String) { sourceData[source] = geoJson }
            override fun addLayer(json: JSONObject) {
                val id = json.getString("id")
                addedLayers += id
                addedLayerJsonById[id] = json
            }
            override fun setPaint(layer: String, name: String, value: String) {}
            override fun setLayerVisible(layer: String, visible: Boolean) { visibilityByLayer[layer] = visible }
            override val camera = MapEngine.Camera(32.2216, -110.8824, 15.5, 0.0, 0.0)
            override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {}
            override fun zoomTo(zoom: Double) {}
            override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
            override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
            override fun visibleBox() = MapEngine.Box(32.226, -110.878, 32.217, -110.887)
            override fun toLatLon(x: Float, y: Float): Pair<Double, Double>? = null
            override fun setMinZoom(zoom: Double) {}
            override var onCameraMove: (() -> Unit)? = null
            override var onIdle: (() -> Unit)? = null
            override var onClick: ((Float, Float) -> Unit)? = null
            override var onLongClick: ((Double, Double) -> Unit)? = null
            override var onUserGesture: (() -> Unit)? = null
            override fun query(box: RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
                result(layers.map { emptyList() })
            }
            override fun setMarker(bitmap: Bitmap?) {}
            override val draws3dMarker = false
            override fun setMarker3d(model: java.io.File?, size: Float) {}
            override fun startPuck() = false
            override val puckOn = false
            override fun pushFix(fix: Location) {}
            override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
            override var onFollowDismissed: (() -> Unit)? = null
            override fun placeBranding(topPx: Int, atEnd: Boolean) {}
        }

        val rf = RfMap(act, fakeEngine)
        rf.loadStyle(dark = true) {}

        // Every administrative & parcel layer must be inserted strictly before tactical layers.
        val firstTacticalIdx = addedLayers.indexOf("rf-nav-routes-alt")
        assertTrue("Expected rf-nav-routes-alt in style layers", firstTacticalIdx > 0)
        for (layerId in RfMap.ADMIN_BOUNDARY_LAYER_IDS) {
            val idx = addedLayers.indexOf(layerId)
            assertTrue("Missing layer $layerId", idx >= 0)
            assertTrue("Layer $layerId ($idx) must sit below tactical layers ($firstTacticalIdx)", idx < firstTacticalIdx)
        }

        // Verify terrain/orbit alignment on fills, lines, and viewport-aligned labels.
        for (id in listOf(RfMap.ADMIN_COUNTY_FILL_LAYER, RfMap.ADMIN_CITY_FILL_LAYER, RfMap.ADMIN_BEAT_FILL_LAYER, RfMap.PARCEL_HIGHLIGHT_LAYER)) {
            assertEquals("map", addedLayerJsonById[id]?.optJSONObject("paint")?.optString("fill-translate-anchor"))
        }
        for (id in listOf(RfMap.ADMIN_LINES_LAYER, RfMap.PARCEL_LINES_LAYER, RfMap.PARCEL_HIGHLIGHT_LINE_LAYER)) {
            assertEquals("map", addedLayerJsonById[id]?.optJSONObject("paint")?.optString("line-translate-anchor"))
        }
        for (id in listOf(RfMap.ADMIN_LABELS_LAYER, RfMap.PARCEL_LABELS_LAYER)) {
            val layout = addedLayerJsonById[id]?.optJSONObject("layout")
            assertEquals("viewport", layout?.optString("text-pitch-alignment"))
            assertEquals("viewport", layout?.optString("text-rotation-alignment"))
        }

        // Verify mutually-exclusive zoom crossfade bands: sum of overlapping fill opacities NEVER exceeds 0.50
        // at any zoom, and all fills fade to 0.0 by z >= 14.0.
        fun evalLayerOpacity(layerId: String, z: Double): Double {
            val spec = addedLayerJsonById[layerId]!!
            val minZ = spec.optDouble("minzoom", 0.0)
            val maxZ = spec.optDouble("maxzoom", 24.0)
            if (z < minZ || z >= maxZ) return 0.0
            val expr = spec.getJSONObject("paint").getJSONArray("fill-opacity")
            // ["interpolate", ["linear"], ["zoom"], z0, v0, z1, v1, ...]
            val stops = mutableListOf<Pair<Double, Double>>()
            var i = 3
            while (i + 1 < expr.length()) {
                stops += expr.getDouble(i) to expr.getDouble(i + 1)
                i += 2
            }
            if (z <= stops.first().first) return stops.first().second
            if (z >= stops.last().first) return stops.last().second
            for (k in 0 until stops.size - 1) {
                val (z0, v0) = stops[k]
                val (z1, v1) = stops[k + 1]
                if (z in z0..z1) {
                    val t = if (z1 == z0) 0.0 else (z - z0) / (z1 - z0)
                    return v0 + (v1 - v0) * t
                }
            }
            return 0.0
        }

        var step = 80 // z = 4.00 .. 18.00 in 0.05 increments
        while (step <= 360) {
            val z = step * 0.05
            val sum = evalLayerOpacity(RfMap.ADMIN_COUNTY_FILL_LAYER, z) +
                evalLayerOpacity(RfMap.ADMIN_CITY_FILL_LAYER, z) +
                evalLayerOpacity(RfMap.ADMIN_BEAT_FILL_LAYER, z)
            assertTrue("Overlapping fill opacity sum=$sum exceeded 0.50 at z=$z", sum <= 0.50 + 1e-6)
            if (z >= 14.0) {
                assertEquals("All boundary fills must be 0.0 at z=$z", 0.0, sum, 1e-6)
            }
            step++
        }

        // Enabling boundaries loads offline GeoJSON and flips all 9 layers visible.
        rf.setAdminBoundariesEnabled(true)
        assertTrue(sourceData[RfMap.ADMIN_BOUNDARIES_SRC]?.contains("Pima County") == true)
        assertTrue(sourceData[RfMap.ADMIN_LABELS_SRC]?.contains("Pima County") == true)
        for (layerId in RfMap.ADMIN_BOUNDARY_LAYER_IDS) {
            assertEquals(true, visibilityByLayer[layerId])
        }

        rf.setAdminBoundariesEnabled(false)
        for (layerId in RfMap.ADMIN_BOUNDARY_LAYER_IDS) {
            assertEquals(false, visibilityByLayer[layerId])
        }
        rf.destroy()
    }
}
