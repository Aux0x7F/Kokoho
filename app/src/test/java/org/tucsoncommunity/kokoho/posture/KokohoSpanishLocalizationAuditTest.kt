package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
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
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries
import org.tucsoncommunity.kokoho.ui.KokohoSearchView
import org.tucsoncommunity.kokoho.ui.MapFragment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoSpanishLocalizationAuditTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoHubClient.hubSearchOverrideForTest = null
        KokohoHubClient.clearPropertySearchCacheForTest()
        KokohoAdminBoundaries.clearParcelCacheForTest()
    }

    @After
    fun tearDown() {
        KokohoLocale.setLocaleOverride(ctx, "")
        KokohoHubClient.hubSearchOverrideForTest = null
        KokohoHubClient.clearPropertySearchCacheForTest()
        KokohoAdminBoundaries.clearParcelCacheForTest()
        ShadowDialog.reset()
    }

    @Test
    fun all26CanonicalHubParcelTypesLocalizeCleanlyToEnglishAndSpanishWithZeroEmEnDashes() {
        val canonicalTypes = listOf(
            "Vacant Land" to "Terreno vacante",
            "Single Family Residential" to "Residencial unifamiliar",
            "Agricultural" to "Agrícola",
            "Multi-Family / Apartments" to "Multifamiliar / Departamentos",
            "Condominium / Townhome" to "Condominio / Casa adosada",
            "Residential / Rural" to "Residencial / Rural",
            "Manufactured / Mobile Home" to "Casa prefabricada / Móvil",
            "Residential Misc." to "Residencial vario",
            "Commercial Vacant" to "Comercial vacante",
            "Retail / Commercial" to "Minorista / Comercial",
            "Restaurant / Food Service" to "Restaurante / Comida",
            "Hotel / Motel" to "Hotel / Motel",
            "Automotive / Service" to "Automotriz / Servicio",
            "Office Building" to "Edificio de oficinas",
            "Shopping Center" to "Centro comercial",
            "Parking / Storage" to "Estacionamiento / Almacenamiento",
            "Medical / Healthcare" to "Médico / Salud",
            "Commercial / Mixed Use" to "Comercial / Uso mixto",
            "Industrial / Warehouse" to "Industrial / Bodega",
            "Utilities / Mining / Telecom" to "Servicios públicos / Minería / Telecom",
            "Institutional / School / Religious" to "Institucional / Escolar / Religioso",
            "Recreation / Club" to "Recreación / Club",
            "Agricultural / Ranch" to "Agrícola / Rancho",
            "Natural Resource / Open Space" to "Recurso natural / Espacio abierto",
            "Government / Public" to "Gobierno / Público",
            "Exempt / Common Area / ROW" to "Exento / Área común / Derecho de vía"
        )
        assertEquals(26, canonicalTypes.size)
        assertEquals(26, KokohoAdminBoundaries.CANONICAL_PARCEL_TYPE_RES.size)

        KokohoLocale.setLocaleOverride(ctx, "en")
        for ((en, _) in canonicalTypes) {
            val resolvedEn = KokohoAdminBoundaries.localizeParcelType(ctx, en)
            assertEquals("EN mismatch for $en", en, resolvedEn)
            assertFalse(resolvedEn.contains('\u2014') || resolvedEn.contains('\u2013'))
        }

        KokohoLocale.setLocaleOverride(ctx, "es")
        for ((en, expectedEs) in canonicalTypes) {
            val resolvedEs = KokohoAdminBoundaries.localizeParcelType(ctx, en)
            assertEquals("ES mismatch for $en", expectedEs, resolvedEs)
            assertFalse(resolvedEs.contains('\u2014') || resolvedEs.contains('\u2013'))
        }
    }

    @Test
    fun adminZonesAndParcelSummaryRenderNaturalSpanishWhenLocaleIsEsAndKeepCanonicalTags() {
        val tile = KokohoAdminBoundaries.latLonToTile(32.2216, -110.8824, 16)
        KokohoAdminBoundaries.putParcelTileForTest(
            tile,
            """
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
                    "parcel_type": "Industrial / Warehouse",
                    "use_code": "1310",
                    "owner": "BROADWAY OFFICE PLAZA LLC",
                    "acres": 1.85
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val res = KokohoAdminBoundaries.resolveAt(ctx, 32.2216, -110.8824, includeParcel = true)

        KokohoLocale.setLocaleOverride(ctx, "es")
        assertEquals("Estado", KokohoAdminBoundaries.localizeAdminTierLabel(ctx, "state"))
        assertEquals("NACIÓN TRIBAL", KokohoAdminBoundaries.localizeAdminTierLabel(ctx, "tribal_nation"))
        assertEquals("SECTOR PATRULLA TPD", KokohoAdminBoundaries.localizeAdminTierLabel(ctx, "tpd_beat"))
        assertEquals("SECTOR PATRULLA PCSD", KokohoAdminBoundaries.localizeAdminTierLabel(ctx, "pcsd_beat"))

        val section = MapFragment.buildDroppedPointAdminZonesSection(ctx, res, 15.0)
        assertNotNull(section)
        assertNotNull("Canonical cell tag must remain stable in ES", section!!.findViewWithTag<View>("admin_zone_cell_COUNTY"))
        assertNotNull(section.findViewWithTag<View>("admin_zone_cell_PATROL BEAT"))

        val texts = mutableListOf<String>()
        fun collect(v: View) {
            if (v is TextView) texts += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
        }
        collect(section)
        assertTrue(texts.contains("CONDADO"))
        assertTrue(texts.contains("CIUDAD"))
        assertTrue(texts.contains("DIST. SUPERVISOR"))
        assertTrue(texts.contains("DISTRITO CONCEJAL"))
        assertTrue(texts.contains("DIVISIÓN POLICIAL"))
        assertTrue(texts.contains("SECTOR PATRULLA"))
        assertTrue(texts.contains("Industrial / Bodega · Zona OCR-2 · 1.85 ac · APN 127-01-005D"))
        assertTrue(texts.contains("Propietario: BROADWAY OFFICE PLAZA LLC"))
    }

    @Test
    fun mapOptionsBarAndPropertySearchAndQrStringsLocalizeCleanlyInSpanish() {
        KokohoLocale.setLocaleOverride(ctx, "es")

        // Map options bar preserves exact pill order and localizes Heat + contentDescriptions
        val bar = MapFragment.buildConsolidatedMapOptionsRow(
            context = ctx,
            capsuleBackground = { GradientDrawable() },
            pillHighlightDrawable = { if (it) GradientDrawable() else null },
            pillTextColor = { if (it) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        )
        assertEquals("map_opt_heat", bar.primaryPill.getChildAt(0).tag)
        assertEquals("map_opt_sat", bar.primaryPill.getChildAt(5).tag)
        assertEquals("Calor", bar.heatToggleTv.text.toString())
        assertTrue(bar.boundariesToggleBtn.contentDescription.toString().contains("límites", ignoreCase = true))
        assertTrue(bar.satToggleBtn.contentDescription.toString().contains("satelital", ignoreCase = true))

        // QR scanner & auth strings resolve in Spanish
        assertEquals("Escanear código QR del Tablero", KokohoLocale.resString(ctx, R.string.qr_scanner_title))
        assertEquals("¿Autorizar sesión web?", KokohoLocale.resString(ctx, R.string.qr_confirm_web_title))
        assertEquals("Cambiar y aceptar", KokohoLocale.resString(ctx, R.string.qr_switch_claim_button))

        // SensorHealthSupervisor localizes canonical details in Spanish
        assertEquals("En espera", SensorHealthSupervisor.localizeHealthText(ctx, "Standby"))
        assertEquals(
            "Conectado por USB - toca para dar permiso",
            SensorHealthSupervisor.localizeHealthText(ctx, SensorHealthSupervisor.USB_PERMISSION_NEEDED_DETAIL)
        )

        // Property search card & detail modal localize in Spanish
        val sampleJson = """
            [
              {
                "item_kind": "PROPERTY",
                "id": "parcel:12701005D",
                "title": "5151 E BROADWAY BL",
                "subtitle": "Office Building · Owner: TUCSON 5151 INVESTMENTS",
                "meta": "Zone OCR-2 · 7.80 ac · APN 12701005D · Tucson",
                "agency_code": "PROPERTY",
                "lat": 32.22256,
                "lon": -110.88259,
                "property": {
                  "apn": "12701005D",
                  "address": "5151 E BROADWAY BL",
                  "owner": "TUCSON 5151 INVESTMENTS",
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
        val parsed = KokohoHubClient.parseHubSearchResponse(sampleJson)
        KokohoHubClient.hubSearchOverrideForTest = { parsed }

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val act = controller.get()
            act.setTheme(R.style.Theme_Kokoho)
            val sv = KokohoSearchView(act)
            try {
                assertTrue(sv.searchInput.hint.toString().contains("propiedades", ignoreCase = true))
                sv.addFilterPill("Property")
                sv.searchInput.setText("5151 E Broadway")
                sv.refreshNowSynchronously()

                val rows = sv.getCurrentResults()
                assertEquals(1, rows.size)
                assertTrue(rows[0].metaLine.contains("Propiedad"))
                assertTrue(rows[0].metaLine.contains("Edificio de oficinas"))
                assertTrue(rows[0].metaLine.contains("Propietario:"))
                assertTrue(rows[0].detailLine.contains("Zona OCR-2"))

                sv.openRowDetails(rows[0])
                val dialog = ShadowDialog.getLatestDialog()
                assertNotNull(dialog)
                val texts = mutableListOf<String>()
                fun collect(v: View) {
                    if (v is TextView) texts += v.text.toString()
                    if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i))
                }
                collect(dialog.window!!.decorView)
                assertTrue(texts.contains("Tipo de propiedad"))
                assertTrue(texts.contains("Edificio de oficinas (DOR 1310)"))
                assertTrue(texts.contains("Propietario"))
                assertTrue(texts.contains("Zonificación"))
                assertTrue(texts.contains("Tamaño"))
                assertTrue(texts.contains("Jurisdicción"))
                assertTrue(texts.contains("Coordenadas"))
                assertTrue(texts.contains("Acercar a la propiedad"))
            } finally {
                sv.destroy()
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
