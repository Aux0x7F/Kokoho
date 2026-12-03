package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.posture.EvidenceRefRecord

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OntologyEvidenceRendererTest {

    private fun collectVisibleTexts(view: View): List<String> {
        if (view.visibility != View.VISIBLE) return emptyList()
        val out = ArrayList<String>()
        if (view is TextView) {
            val t = view.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out += t
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                out += collectVisibleTexts(view.getChildAt(i))
            }
        }
        return out
    }

    @Test
    fun wifiFleetRouterWithSsidRendersSsidInPrimarySlotsAndMacInCollapsibleTechnicalDetails() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val evRef = EvidenceRefRecord(
            refId = "evid:wifi_fleet_router",
            facetKey = "hw:mac:00:30:44:74:AD:30",
            tier = "1",
            slots = mapOf(
                "ssid" to "IBR900-FLEET-04",
                "vendor" to "Cradlepoint",
                "mac" to "00:30:44:74:AD:30",
                "band" to "2.4 / 5 GHz",
                "rssi_dbm" to "-62 dBm"
            )
        )

        val card = OntologyEvidenceRenderer.renderEvidenceCardView(
            context = ctx,
            evRef = evRef,
            isSpanish = false,
            lastSeenMs = 1_796_300_000_000L,
            nowMs = 1_796_300_010_000L
        )

        val visibleBeforeExpand = collectVisibleTexts(card)
        assertTrue(
            "Card must render ontology label 'In-Vehicle Wi-Fi Router', got $visibleBeforeExpand",
            visibleBeforeExpand.any { it == "In-Vehicle Wi-Fi Router" }
        )
        assertTrue(
            "Primary slots must prominently render Wi-Fi SSID 'IBR900-FLEET-04', got $visibleBeforeExpand",
            visibleBeforeExpand.any { it.contains("IBR900-FLEET-04") }
        )
        assertTrue(
            "Primary slots must render router vendor 'Cradlepoint', got $visibleBeforeExpand",
            visibleBeforeExpand.any { it.contains("Cradlepoint") }
        )
        assertFalse(
            "Raw MAC must be tucked inside collapsed Technical Details by default",
            visibleBeforeExpand.any { it.contains("00:30:44:74:AD:30") }
        )
        assertTrue(
            "Rendered texts must never contain em-dashes or en-dashes",
            visibleBeforeExpand.none { '\u2014' in it || '\u2013' in it }
        )

        val toggle = card.findViewWithTag<View>("onto_tech_toggle:evid:wifi_fleet_router")
        assertNotNull("Technical Details toggle must exist", toggle)
        toggle.performClick()

        val visibleAfterExpand = collectVisibleTexts(card)
        assertTrue(
            "Expanding Technical Details must reveal MAC address",
            visibleAfterExpand.any { it.contains("00:30:44:74:AD:30") }
        )
        assertTrue(
            "Expanding Technical Details must reveal peak RSSI",
            visibleAfterExpand.any { it.contains("-62 dBm") }
        )
    }

    @Test
    fun wifiFleetRouterWithoutSsidExplicitlyRendersHiddenNotBroadcastInEnglishAndSpanish() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val evRef = EvidenceRefRecord(
            refId = "evid:wifi_fleet_router",
            facetKey = "hw:mac:00:30:44:88:99:10",
            tier = "1",
            slots = mapOf(
                "vendor" to "Cradlepoint",
                "mac" to "00:30:44:88:99:10",
                "band" to "Wi-Fi"
            )
        )

        val enCard = OntologyEvidenceRenderer.renderEvidenceCardView(
            context = ctx,
            evRef = evRef,
            isSpanish = false
        )
        val enTexts = collectVisibleTexts(enCard)
        assertTrue(
            "English card without SSID must explicitly render 'Hidden / not broadcast', got $enTexts",
            enTexts.any { it == "Hidden / not broadcast" }
        )

        val esCard = OntologyEvidenceRenderer.renderEvidenceCardView(
            context = ctx,
            evRef = evRef,
            isSpanish = true
        )
        val esTexts = collectVisibleTexts(esCard)
        assertTrue(
            "Spanish card must render 'Router Wi-Fi Vehicular', got $esTexts",
            esTexts.any { it == "Router Wi-Fi Vehicular" }
        )
        assertTrue(
            "Spanish card without SSID must explicitly render 'Oculta / sin transmision', got $esTexts",
            esTexts.any { it == "Oculta / sin transmision" }
        )
        assertTrue(
            "Spanish texts must never contain em-dashes or en-dashes",
            esTexts.none { '\u2014' in it || '\u2013' in it }
        )
    }

    @Test
    fun adsbTransponderRendersFlightBehaviorUpfrontInPrimarySlots() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val evRef = EvidenceRefRecord(
            refId = "evid:adsb_transponder",
            facetKey = "adsb:icao:A05F12",
            tier = "1",
            slots = mapOf(
                "tail_registration" to "N123PD",
                "make_model" to "Airbus AS350",
                "registered_owner" to "Tucson Police Department",
                "flight_behavior" to "Hovering (~550 ft AGL)",
                "altitude_msl" to "3200 ft",
                "icao_hex" to "A05F12",
                "squawk" to "4521",
                "speed_kt" to "4 kt"
            )
        )

        val vm = OntologyEvidenceRenderer.resolveViewModel(evRef, isSpanish = false, context = ctx)
        assertEquals("Aircraft Transponder", vm.label)
        assertEquals("Hovering (~550 ft AGL)", vm.primarySlots.first { it.key == "flight_behavior" }.value)

        val card = OntologyEvidenceRenderer.renderEvidenceCardView(
            context = ctx,
            evRef = evRef,
            isSpanish = false
        )
        val visiblePrimary = collectVisibleTexts(card)
        assertTrue(
            "ADS-B card must surface flight_behavior upfront, got $visiblePrimary",
            visiblePrimary.any { it == "Hovering (~550 ft AGL)" }
        )
        assertTrue(
            "ADS-B card must surface tail registration upfront",
            visiblePrimary.any { it == "N123PD" }
        )
        assertFalse(
            "Squawk must live in collapsible Technical Details by default",
            visiblePrimary.any { it.contains("4521") }
        )

        card.findViewWithTag<View>("onto_tech_toggle:evid:adsb_transponder").performClick()
        val visibleAfter = collectVisibleTexts(card)
        assertTrue("Technical details must reveal ICAO hex", visibleAfter.any { it.contains("A05F12") })
        assertTrue("Technical details must reveal Squawk", visibleAfter.any { it.contains("4521") })
    }
}
