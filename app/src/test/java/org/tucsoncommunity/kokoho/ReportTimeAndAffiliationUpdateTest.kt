package org.tucsoncommunity.kokoho

import android.content.Intent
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.KokohoReportWizard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReportTimeAndAffiliationUpdateTest {

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        DeviceRegistry.clear()
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        DeviceRegistry.clear()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun collectTextViews(root: View): List<TextView> {
        val out = ArrayList<TextView>()
        if (root is TextView) out += root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                out += collectTextViews(root.getChildAt(i))
            }
        }
        return out
    }

    @Test
    fun reportWizardHasSection4TimeDefaultingToDetectionTimeAndNowButton() {
        val hostCtrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = hostCtrl.get()
        activity.setTheme(R.style.Theme_Kokoho)
        val detTs = System.currentTimeMillis() - 7_200_000L // 2 hours ago
        val uuid = "aaaaaaaa-bbbb-5ccc-8ddd-eeeeeeeeeeee"

        var submittedKey: String? = null
        val dialog = KokohoReportWizard.open(
            activity = activity,
            mode = KokohoReportWizard.Mode.CONFIRM_ADJUST,
            existingEntityUuid = uuid,
            initialAgency = KokohoAgency.SUSPICIOUS,
            droppedLat = 32.2226,
            droppedLon = -110.9747,
            initialObservedAtMs = detTs,
            onSubmitted = { submittedKey = it }
        )
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val root = (ShadowDialog.getLatestDialog() ?: dialog).window?.decorView ?: error("Missing dialog decorView")
        val allTvs = collectTextViews(root)
        val texts = allTvs.map { it.text?.toString().orEmpty() }

        val idxTime = texts.indexOfFirst { it.equals("4. Time", ignoreCase = true) }
        val idxDetails = texts.indexOfFirst { it.equals("5. Additional Details", ignoreCase = true) }
        assertTrue("Expected '4. Time' section in wizard, got: $texts", idxTime >= 0)
        assertTrue("Expected '5. Additional Details' section after '4. Time', got: $texts", idxDetails > idxTime)

        val timeDisp = root.findViewWithTag<TextView>("wizard_time_display")
        assertNotNull("Expected wizard_time_display view", timeDisp)
        val expectedFmt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(detTs))
        assertEquals("Time display must default to detection time", expectedFmt, timeDisp.text.toString())

        // Select DHS pill and submit WITHOUT tapping Now: saved report must keep detection timestamp
        allTvs.firstOrNull { it.text?.toString()?.contains("DHS") == true }?.performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val submitBtn = collectTextViews(root).first { it.text?.toString() == "Submit Report" }
        submitBtn.performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertNotNull("Report should submit", submittedKey)
        val saved = KokohoSignatures.getWitnessReport(activity, uuid, approvedOnly = false)
        assertNotNull("Witness report should persist locally", saved)
        assertEquals("Saved witness updatedAtMs must preserve detection timestamp", detTs, saved!!.updatedAtMs)

        // Open again and tap Now button: display must advance to current time
        val dialog2 = KokohoReportWizard.open(
            activity = activity,
            mode = KokohoReportWizard.Mode.CONFIRM_ADJUST,
            existingEntityUuid = uuid,
            initialAgency = KokohoAgency.DHS_ICE,
            droppedLat = 32.2226,
            droppedLon = -110.9747,
            initialObservedAtMs = detTs,
            onSubmitted = {}
        )
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val root2 = (ShadowDialog.getLatestDialog() ?: dialog2).window?.decorView ?: error("Missing dialog2 decorView")
        val nowBtn = root2.findViewWithTag<View>("wizard_time_now_btn")
        val timeDisp2 = root2.findViewWithTag<TextView>("wizard_time_display")
        assertNotNull("Expected wizard_time_now_btn", nowBtn)
        val beforeNowClick = System.currentTimeMillis()
        nowBtn.performClick()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        val nowFmt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault()).format(Date(beforeNowClick))
        assertEquals("Tapping Now must update display to current time", nowFmt, timeDisp2.text.toString())
        dialog2.dismiss()
        hostCtrl.pause().stop().destroy()
    }

    @Test
    fun entitySummaryAndAtAGlanceUpdateAffiliationAndConfidenceAfter100PctIceReport() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val nowMs = System.currentTimeMillis()
        val detTs = nowMs
        val geo = DeviceRegistry.GeoSample(detTs, 32.2217, -110.9747)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        DeviceRegistry.report(
            Advert(
                mac = "00:30:44:DE:AD:01",
                source = Advert.Source.WIFI,
                rssi = -62,
                name = null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = detTs
            ),
            emptyList(),
            idWifi,
            "Cradlepoint",
            null,
            geo,
            detTs,
            here = geo
        )

        val snap = KokohoPostureEngine.evaluate(ctx, detTs)
        val susp = snap.mapThreats.firstOrNull { it.hardwareIdentifier?.startsWith("00:30:44:DE:AD") == true }
        assertNotNull("Expected unattributed Cradlepoint detection", susp)
        assertEquals(KokohoAgency.SUSPICIOUS, susp!!.agency)
        val uuid = susp.uuid

        // 1. Pending (Public / unapproved) 100% ICE report: must show ICE (Pending Review), NOT Confirmed, NOT Unattributed
        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = uuid,
                entityUuid = uuid,
                agencyCode = "DHS_ICE",
                department = "ICE",
                notes = "Public sighting of unmarked ICE SUV",
                updatedAtMs = detTs,
                status = "PENDING",
                reportKind = "SIGHTING",
                subjectKind = "VEHICLE",
                confidencePct = 100,
                suspicionRating = 1.0,
                agencyPills = listOf("DHS", "ICE")
            ),
            syncRemote = false
        )
        KokohoSignatures.saveSuspicionFeedback(
            ctx,
            KokohoSignatures.SuspicionFeedbackRecord(
                targetKey = uuid,
                entityUuid = uuid,
                facetKeys = susp.evidenceSources.map { it.facetKey },
                weight = 1.0,
                notes = "Public sighting of unmarked ICE SUV"
            )
        )

        val intent = Intent(ctx, DeviceDetailActivity::class.java).apply {
            putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")
        }
        val pendingCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val decor = pendingCtrl.get().window.decorView
            val allTexts = collectTextViews(decor).map { it.text?.toString().orEmpty() }
            val glanceTexts = collectTextViews(decor.findViewWithTag("section_at_a_glance")).map { it.text?.toString().orEmpty() }
            val summaryTexts = collectTextViews(decor.findViewWithTag("section_entity_summary")).map { it.text?.toString().orEmpty() }

            assertTrue("Pending At a Glance must show ICE (Pending Review), got: $glanceTexts", glanceTexts.any { it.contains("ICE") && it.contains("Pending Review") })
            assertFalse("Pending At a Glance must NOT show Unattributed, got: $glanceTexts", glanceTexts.any { it.contains("Unattributed", ignoreCase = true) })
            assertTrue("Pending Entity Summary Confidence must be '100% (Pending Review)', got: $summaryTexts", summaryTexts.any { it == "100% (Pending Review)" })
            assertFalse("Pending report must NOT show CONFIRMED badge before approval, got: $allTexts", allTexts.any { it == "CONFIRMED" })
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            pendingCtrl.pause().stop().destroy()
        }

        // 2. Approved (Option B Responder/Validator adjustment) 100% ICE report: must show ICE + 100% (Confirmed) + CONFIRMED
        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = uuid,
                entityUuid = uuid,
                agencyCode = "DHS_ICE",
                department = "ICE",
                notes = "Confirmed unmarked ICE SUV",
                updatedAtMs = detTs,
                status = "APPROVED",
                reportKind = "SIGHTING",
                subjectKind = "VEHICLE",
                confidencePct = 100,
                suspicionRating = 1.0,
                agencyPills = listOf("DHS", "ICE")
            ),
            syncRemote = false
        )

        val detailCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, intent).setup()
        try {
            val act = detailCtrl.get()
            val decor = act.window.decorView
            val allTexts = collectTextViews(decor).map { it.text?.toString().orEmpty() }
            val glanceCard = decor.findViewWithTag<View>("section_at_a_glance")
            val summaryCard = decor.findViewWithTag<View>("section_entity_summary")
            assertNotNull("Expected At a Glance section", glanceCard)
            assertNotNull("Expected Entity Summary section", summaryCard)

            val glanceTexts = collectTextViews(glanceCard).map { it.text?.toString().orEmpty() }
            val summaryTexts = collectTextViews(summaryCard).map { it.text?.toString().orEmpty() }

            assertTrue(
                "At a Glance must show ICE affiliation, got: $glanceTexts",
                glanceTexts.any { it.contains("ICE", ignoreCase = true) && !it.contains("Pending Review") }
            )
            assertFalse(
                "At a Glance must NOT show Unattributed · Suspicious, got: $glanceTexts",
                glanceTexts.any { it.contains("Unattributed", ignoreCase = true) }
            )
            assertTrue(
                "Entity Summary Affiliation must show ICE, got: $summaryTexts",
                summaryTexts.any { it.contains("ICE", ignoreCase = true) && !it.contains("Pending Review") }
            )
            assertFalse(
                "Entity Summary Affiliation must NOT remain 'Unattributed · Suspicious (+1.0)', got: $summaryTexts",
                summaryTexts.any { it.contains("Unattributed", ignoreCase = true) || it.contains("(+1.0)") }
            )
            assertTrue(
                "Entity Summary Confidence must update to '100% (Confirmed)', got: $summaryTexts",
                summaryTexts.any { it == "100% (Confirmed)" }
            )
            assertTrue(
                "Identity epistemic badge must reflect CONFIRMED, got: $allTexts",
                allTexts.any { it == "CONFIRMED" }
            )
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            detailCtrl.pause().stop().destroy()
        }
    }
}
