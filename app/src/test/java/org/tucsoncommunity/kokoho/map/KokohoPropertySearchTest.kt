package org.tucsoncommunity.kokoho.map

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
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
import org.robolectric.shadows.ShadowDialog
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.ui.KokohoSearchView
import org.tucsoncommunity.kokoho.ui.MapFragment
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoPropertySearchTest {

    private lateinit var ctx: Context

    private val samplePropertySearchJson = """
        [
          {
            "item_kind": "PROPERTY",
            "id": "parcel:12701005D",
            "title": "5151 E BROADWAY BL",
            "subtitle": "Office Building · Owner: TUCSON 5151 INVESTMENTS 68.45% &",
            "meta": "Zone OCR-2 · 7.80 ac · APN 12701005D · Tucson",
            "agency_code": "PROPERTY",
            "lat": 32.22256,
            "lon": -110.88259,
            "property": {
              "apn": "12701005D",
              "address": "5151 E BROADWAY BL",
              "owner": "TUCSON 5151 INVESTMENTS 68.45% &",
              "parcel_type": "Office Building",
              "use_code": "1310",
              "jurisdiction": "Tucson",
              "zoning": "OCR-2",
              "acres": 7.8041,
              "lat": 32.22256,
              "lon": -110.88259
            }
          }
        ]
    """.trimIndent()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoHubClient.hubSearchOverrideForTest = null
        KokohoHubClient.clearPropertySearchCacheForTest()
        Prefs.setMapAdminBoundariesEnabled(ctx, false)
    }

    @After
    fun tearDown() {
        KokohoHubClient.hubSearchOverrideForTest = null
        KokohoHubClient.clearPropertySearchCacheForTest()
        Prefs.setMapAdminBoundariesEnabled(ctx, false)
        ShadowDialog.reset()
    }

    @Test
    fun parsesHubPropertySearchJsonArrayWithTypedPropertyObject() {
        val items = KokohoHubClient.parseHubSearchResponse(samplePropertySearchJson)
        assertEquals(1, items.size)
        val item = items[0]
        assertTrue(item.isProperty)
        assertEquals("PROPERTY", item.itemKind)
        assertEquals("parcel:12701005D", item.id)
        assertEquals("5151 E BROADWAY BL", item.title)
        assertEquals(32.22256, item.lat ?: 0.0, 1e-6)
        assertEquals(-110.88259, item.lon ?: 0.0, 1e-6)

        val prop = item.resolvedProperty()
        assertNotNull(prop)
        assertEquals("12701005D", prop!!.apn)
        assertEquals("5151 E BROADWAY BL", prop.address)
        assertEquals("TUCSON 5151 INVESTMENTS 68.45% &", prop.owner)
        assertEquals("Office Building", prop.parcelType)
        assertEquals("1310", prop.useCode)
        assertEquals("Tucson", prop.jurisdiction)
        assertEquals("OCR-2", prop.zoning)
        assertEquals(7.8041, prop.acres ?: 0.0, 1e-5)
        assertEquals(32.22256, prop.lat, 1e-6)
        assertEquals(-110.88259, prop.lon, 1e-6)

        val fields = KokohoSearchView.formatPropertyDetailFields(prop)
        val map = fields.toMap()
        assertEquals("Office Building (DOR 1310)", map["Property Type"])
        assertEquals("TUCSON 5151 INVESTMENTS 68.45% &", map["Owner"])
        assertEquals("OCR-2", map["Zoning"])
        assertEquals("7.80 ac", map["Size"])
        assertEquals("12701005D", map["APN"])
        assertEquals("Tucson", map["Jurisdiction"])
        assertEquals("32.22256, -110.88259", map["Coordinates"])
    }

    @Test
    fun parsesMinimalPropertyItemWithOptionalFieldsNull() {
        val minimalJson = """
            {
              "items": [
                {
                  "item_kind": "PROPERTY",
                  "id": "parcel:9990001A",
                  "title": "Parcel 9990001A",
                  "lat": 32.1558,
                  "lon": -110.9270,
                  "property": {
                    "apn": "9990001A",
                    "address": null,
                    "owner": null,
                    "parcel_type": null,
                    "zoning": null,
                    "acres": null,
                    "lat": 32.1558,
                    "lon": -110.9270
                  }
                }
              ]
            }
        """.trimIndent()
        val items = KokohoHubClient.parseHubSearchResponse(minimalJson)
        assertEquals(1, items.size)
        val prop = items[0].resolvedProperty()!!
        assertEquals("9990001A", prop.apn)
        assertEquals("Parcel 9990001A", prop.address)
        assertEquals("", prop.owner)
        assertEquals("", prop.parcelType)
        assertEquals(null, prop.acres)
        assertTrue(prop.hasValidCoordinates())
    }

    @Test
    fun propertySearchUiOpensDetailCardAndZoomToPropertyTriggersMapFocus() {
        val parsedItems = KokohoHubClient.parseHubSearchResponse(samplePropertySearchJson)
        KokohoHubClient.hubSearchOverrideForTest = { q ->
            if (q.contains("broadway", ignoreCase = true) || q.contains("5151", ignoreCase = true)) {
                parsedItems
            } else {
                emptyList()
            }
        }

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val act = controller.get()
            act.setTheme(R.style.Theme_Kokoho)
            var zoomedProp: KokohoHubClient.HubSearchProperty? = null
            val searchView = KokohoSearchView(act) { prop -> zoomedProp = prop }
            try {
                // Hint advertises properties & owners, and "+ Property" appears in base filter suggestions
                assertTrue(searchView.searchInput.hint.toString().contains("properties", ignoreCase = true))
                assertTrue(searchView.searchInput.hint.toString().contains("owners", ignoreCase = true))
                searchView.refreshNowSynchronously()
                assertTrue(searchView.getCurrentSuggestions().contains("Property"))

                // Filtering by Property pill + address query returns the typed PROPERTY row
                searchView.addFilterPill("Property")
                searchView.searchInput.setText("5151 E Broadway")
                searchView.refreshNowSynchronously()

                val rows = searchView.getCurrentResults()
                assertEquals(1, rows.size)
                val row = rows[0]
                assertEquals(KokohoSearchView.SchemaKind.PROPERTY, row.schema)
                assertEquals("5151 E BROADWAY BL", row.title)
                assertNotNull(row.property)

                // Tapping row opens Property detail modal with all metadata + Zoom to Property button
                searchView.openRowDetails(row)
                val dialog = ShadowDialog.getLatestDialog()
                assertNotNull("Property detail modal must be shown", dialog)
                assertTrue(dialog.isShowing)

                val decor = dialog.window!!.decorView
                fun collectTexts(v: View, out: MutableList<String>) {
                    if (v is TextView) out += v.text.toString()
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
                    }
                }
                val texts = mutableListOf<String>()
                collectTexts(decor, texts)
                assertTrue(texts.contains("5151 E BROADWAY BL"))
                assertTrue(texts.contains("Office Building (DOR 1310)"))
                assertTrue(texts.contains("TUCSON 5151 INVESTMENTS 68.45% &"))
                assertTrue(texts.contains("OCR-2"))
                assertTrue(texts.contains("7.80 ac"))
                assertTrue(texts.contains("12701005D"))
                assertTrue(texts.contains("Tucson"))
                assertTrue(texts.contains("32.22256, -110.88259"))

                val zoomBtn = decor.findViewWithTag<View>("property_zoom_button")
                assertNotNull("Zoom to Property button must be present in modal", zoomBtn)
                zoomBtn.performClick()
                assertFalse("Modal must dismiss after tapping Zoom to Property", dialog.isShowing)
                assertNotNull("Zoom callback must receive selected property", zoomedProp)
                assertEquals("12701005D", zoomedProp!!.apn)
                assertEquals(32.22256, zoomedProp!!.lat, 1e-6)
                assertEquals(-110.88259, zoomedProp!!.lon, 1e-6)
            } finally {
                searchView.destroy()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun agencyFilterExcludesNonAgencyPropertiesInSearch() {
        val parsedItems = KokohoHubClient.parseHubSearchResponse(samplePropertySearchJson)
        KokohoHubClient.hubSearchOverrideForTest = { parsedItems }

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val act = controller.get()
            act.setTheme(R.style.Theme_Kokoho)
            val searchView = KokohoSearchView(act)
            try {
                searchView.addFilterPill("ICE")
                searchView.searchInput.setText("5151 E Broadway")
                searchView.refreshNowSynchronously()
                assertTrue(
                    "Agency-filtered search must exclude non-agency PROPERTY records",
                    searchView.getCurrentResults().none { it.schema == KokohoSearchView.SchemaKind.PROPERTY }
                )
            } finally {
                searchView.destroy()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun focusPropertyOnMapEnablesBoundariesToggleAndQueuesFocus() {
        assertFalse(Prefs.mapAdminBoundariesEnabled(ctx))
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val act = controller.get()
            act.setTheme(R.style.Theme_Kokoho)
            val container = FrameLayout(act).apply { id = View.generateViewId() }
            act.setContentView(container)
            val mapFrag = MapFragment()
            act.supportFragmentManager.beginTransaction()
                .add(container.id, mapFrag)
                .commitNow()

            mapFrag.focusPropertyOnMap(32.22256, -110.88259)
            assertTrue(
                "Zoom to Property must enable the Boundaries/Parcels toggle",
                Prefs.mapAdminBoundariesEnabled(act)
            )
            assertEquals(17.2, MapFragment.PROPERTY_ZOOM_LEVEL, 1e-6)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
