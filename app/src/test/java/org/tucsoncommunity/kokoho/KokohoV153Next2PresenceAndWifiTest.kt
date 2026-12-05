package org.tucsoncommunity.kokoho

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoViews
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoV153Next2PresenceAndWifiTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PassByWifiScanScheduler.reset()
        SensorHealthSupervisor.resetForTest()
        Prefs.setWifiEnabled(context, true)
        KokohoLocale.setLocaleOverride(context, "en")
    }

    @After
    fun tearDown() {
        PassByWifiScanScheduler.reset()
        SensorHealthSupervisor.resetForTest()
    }

    @Test
    fun adaptiveWifiSchedulerCruisesAtEightSecondsWhenUnthrottledAndFallsBackOnRefusal() {
        PassByWifiScanScheduler.setOsThrottleSetting(false)
        assertFalse(PassByWifiScanScheduler.isOsThrottled)

        val t0 = 1_796_460_000_000L
        var scans = 0
        // Simulate 100s of driving at 15 m/s: should fire far more than 4 scans (~12 scans at 8s cadence).
        for (sec in 0..96 step 2) {
            if (PassByWifiScanScheduler.tryRoutinePoll(t0 + sec * 1_000L, 15.0) { scans++; true }) {
                // accepted
            }
        }
        assertTrue("Unthrottled cruising must exceed 4 scans in 100s (got $scans)", scans >= 10)

        // Simulate 2 consecutive OS scan refusals -> automatic fallback to throttled pacing.
        PassByWifiScanScheduler.onScanRequestResult(started = false, consecutiveRefusals = 1)
        assertFalse(PassByWifiScanScheduler.isOsThrottled)
        PassByWifiScanScheduler.onScanRequestResult(started = false, consecutiveRefusals = 2)
        assertTrue("2 consecutive refusals must activate throttled fallback", PassByWifiScanScheduler.isOsThrottled)

        // Once OS accepts a scan again (and setting is off), unthrottled mode resumes cleanly.
        PassByWifiScanScheduler.onScanRequestResult(started = true, consecutiveRefusals = 0)
        assertFalse(PassByWifiScanScheduler.isOsThrottled)
    }

    @Test
    fun wifiThrottleNoticePillTracksSettingUsbWifiAndLocalization() {
        Settings.Global.putInt(context.contentResolver, "wifi_scan_throttle_enabled", 1)
        assertTrue(PassByWifiScanScheduler.shouldShowWifiThrottleNotice(context))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = controller.get()
        val views = act.kokohoViews
        views.syncWifiThrottleNoticeVisibility()
        val wrapper = views.wifiThrottleNoticePill.parent as View
        assertEquals(View.VISIBLE, wrapper.visibility)
        assertEquals("Internal WiFi scanning is being throttled", views.wifiThrottleNoticePill.text.toString())

        // Spanish localization check
        KokohoLocale.setLocaleOverride(act, "es")
        views.syncWifiThrottleNoticeVisibility()
        assertEquals("El escaneo WiFi interno esta siendo limitado", views.wifiThrottleNoticePill.text.toString())

        // Attaching an external USB Wi-Fi monitor hides the internal Wi-Fi throttling warning
        SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU")
        views.syncWifiThrottleNoticeVisibility()
        assertEquals(View.GONE, wrapper.visibility)

        // Disconnecting USB Wi-Fi while still OS-throttled restores the warning
        SensorHealthSupervisor.onUsbWifiDisconnected(act, "/dev/bus/usb/001/002", "unplugged", false)
        views.syncWifiThrottleNoticeVisibility()
        assertEquals(View.VISIBLE, wrapper.visibility)

        // Disabling OS Wi-Fi scan throttling hides the warning immediately
        Settings.Global.putInt(context.contentResolver, "wifi_scan_throttle_enabled", 0)
        views.syncWifiThrottleNoticeVisibility()
        assertEquals(View.GONE, wrapper.visibility)
        controller.pause().stop().destroy()
    }

    @Test
    fun tappingWifiThrottleNoticeOpensOverviewAndBothHardwareAndInstructionSubModals() {
        Settings.Global.putInt(context.contentResolver, "wifi_scan_throttle_enabled", 1)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = controller.get()
        val views = act.kokohoViews
        views.syncWifiThrottleNoticeVisibility()

        // 1. Tap the amber warning pill -> opens brief overview modal with both sections
        views.wifiThrottleNoticePill.performClick()
        val overviewDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
        assertTrue("Overview dialog should be showing", overviewDialog != null && overviewDialog.isShowing)
        val overviewTexts = collectTexts(overviewDialog.window!!.decorView)
        assertTrue("Overview must include Scan Throttling section", overviewTexts.any { it.contains("Scan Throttling") })
        assertTrue("Overview must include External WiFi section", overviewTexts.any { it.contains("External WiFi") })

        // 2. Click "How to Turn Off Scan Throttling" -> opens Developer Options instruction sub-modal
        val throttleBtn = findButtonWithText(overviewDialog.window!!.decorView, "How to Turn Off Scan Throttling")
        assertTrue("Overview must have throttle instructions button", throttleBtn != null)
        throttleBtn!!.performClick()
        val instrDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
        val instrTexts = collectTexts(instrDialog.window!!.decorView)
        assertTrue("Instructions must mention Build number 7 times", instrTexts.any { it.contains("Build number") && it.contains("7 times") })
        assertTrue("Instructions must mention Developer options & Networking", instrTexts.any { it.contains("Developer options") && it.contains("Networking") })
        instrDialog.dismiss()

        // 3. Re-open overview and click "External WiFi & Hardware Guide" -> opens supported models & USB-C hub modal
        views.wifiThrottleNoticePill.performClick()
        val overview2 = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
        val extBtn = findButtonWithText(overview2.window!!.decorView, "External WiFi & Hardware Guide")
        assertTrue("Overview must have External WiFi guide button", extBtn != null)
        extBtn!!.performClick()
        val hwDialog = org.robolectric.shadows.ShadowAlertDialog.getLatestDialog()
        val hwTexts = collectTexts(hwDialog.window!!.decorView)
        assertTrue("External WiFi guide must list supported models", hwTexts.any { it.contains("AWUS036ACH") && it.contains("AWUS1900") })
        assertTrue("External WiFi guide must recommend USB-C hub", hwTexts.any { it.contains("USB-C") && it.contains("hub") })
        assertTrue("External WiFi guide must note SMA-Female RTL-SDR / SMA-Male antenna", hwTexts.any { it.contains("SMA-Female") && it.contains("SMA-Male") })
        hwDialog.dismiss()
        controller.pause().stop().destroy()
    }

    private fun collectTexts(view: View): List<String> {
        val out = mutableListOf<String>()
        if (view is android.widget.TextView) {
            out += view.text?.toString().orEmpty()
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                out += collectTexts(view.getChildAt(i))
            }
        }
        return out
    }

    private fun findButtonWithText(view: View, needle: String): android.widget.TextView? {
        if (view is android.widget.TextView && view.text?.toString()?.contains(needle) == true && view.isClickable) {
            return view
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                findButtonWithText(view.getChildAt(i), needle)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun shiftCruiser24hUptimeAndFreshHiddenAxonWifiAreNotPreDropped() {
        val now = 1_796_460_000_000L
        val twentyFourHoursMs = 24L * 3_600_000L
        val sixtyHoursMs = 60L * 3_600_000L

        assertEquals(48L * 3_600_000L, KokohoHardwareSignatures.MAX_MOBILE_BEACON_UPTIME_MS)
        assertEquals(48L * 3_600_000L, KokohoSignatures.MAX_MOBILE_BEACON_UPTIME_MS)

        val cruiserAdvert = Advert(
            mac = "00:30:44:99:88:11",
            source = Advert.Source.WIFI,
            rssi = -64,
            name = null,
            wifi = Advert.WifiInfo(
                frequencyMhz = 2437,
                capabilities = "[WPA2-PSK-CCMP][ESS]",
                standard = "802.11n",
                infoElements = emptyList(),
                client = false,
                upSince = now - twentyFourHoursMs
            ),
            timestamp = now
        )
        val cruiserSnap = DeviceRegistry.Snapshot(
            mac = "00:30:44:99:88:11",
            source = Advert.Source.WIFI,
            sources = setOf(Advert.Source.WIFI),
            name = null,
            vendor = "Cradlepoint",
            deviceType = "Router",
            facts = emptyList(),
            hits = emptyList(),
            rssi = -64,
            bestRssi = -64,
            distanceM = 12.0,
            addressType = org.tucsoncommunity.kokoho.detect.AddressType.PUBLIC,
            firstSeen = now - 5_000L,
            lastSeen = now,
            sightings = 2,
            remoteId = null,
            following = false,
            known = null,
            advert = cruiserAdvert,
            history = emptyList(),
            path = emptyList(),
            bestPosition = null,
            upSince = now - twentyFourHoursMs
        )
        assertFalse(
            "24-hour patrol shift Cradlepoint must NOT be dropped as fixed building AP",
            KokohoSignatures.isFixedRoomOrBuildingWifiAp(cruiserSnap)
        )

        val fixedAdvert = Advert(
            mac = "00:30:44:99:88:11",
            source = Advert.Source.WIFI,
            rssi = -64,
            name = null,
            wifi = Advert.WifiInfo(
                frequencyMhz = 2437,
                capabilities = "[WPA2-PSK-CCMP][ESS]",
                standard = "802.11n",
                infoElements = emptyList(),
                client = false,
                upSince = now - sixtyHoursMs
            ),
            timestamp = now
        )
        val fixedRouterSnap = cruiserSnap.copy(
            upSince = now - sixtyHoursMs,
            advert = fixedAdvert
        )
        assertTrue(
            "60-hour continuous uptime router (>48h) is still treated as fixed building AP",
            KokohoSignatures.isFixedRoomOrBuildingWifiAp(fixedRouterSnap)
        )

        // Fresh hidden 00:25:DF Axon Fleet Wi-Fi passes through; >48h stationary dock is suppressed.
        assertFalse(
            "Fresh hidden-SSID 00:25:DF Axon Wi-Fi must not be hard-dropped pre-graph",
            KokohoSignatures.isHiddenWifiAxonOuiInfra(
                mac = "00:25:DF:AA:BB:CC",
                source = Advert.Source.WIFI,
                nameOrSsid = "",
                uptimeMs = 3L * 3_600_000L
            )
        )
        assertTrue(
            "Stationary >48h hidden-SSID 00:25:DF dock stays suppressed",
            KokohoSignatures.isHiddenWifiAxonOuiInfra(
                mac = "00:25:DF:AA:BB:CC",
                source = Advert.Source.WIFI,
                nameOrSsid = "",
                uptimeMs = sixtyHoursMs
            )
        )
    }

    @Test
    fun mainActivityPreservesMapTabAcrossOrientationRecreate() {
        val controller1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act1 = controller1.get()
        act1.kokohoViews.selectTab(KokohoViews.Tab.MAP)
        assertEquals(KokohoViews.Tab.MAP, act1.kokohoViews.currentTab)

        val savedState = Bundle()
        controller1.saveInstanceState(savedState)
        assertEquals("MAP", savedState.getString(MainActivity.STATE_CURRENT_TAB))
        controller1.pause().stop().destroy()

        val controller2 = Robolectric.buildActivity(MainActivity::class.java).setup(savedState)
        val act2 = controller2.get()
        assertEquals(
            "Rotating phone on Map tab must preserve Tab.MAP across Activity recreation",
            KokohoViews.Tab.MAP,
            act2.kokohoViews.currentTab
        )
        controller2.pause().stop().destroy()
    }
}
