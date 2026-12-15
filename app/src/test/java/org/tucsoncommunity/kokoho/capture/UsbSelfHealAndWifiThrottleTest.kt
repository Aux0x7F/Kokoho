package org.tucsoncommunity.kokoho.capture

import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import org.tucsoncommunity.kokoho.settings.DetectionLogSheet
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.usb.Rtl8814auMonitor
import org.tucsoncommunity.kokoho.usb.Rtl8822buMonitor
import org.tucsoncommunity.kokoho.usb.UsbWifi
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbSelfHealAndWifiThrottleTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoLocale.setLocaleOverride(ctx, "en")
        PassByWifiScanScheduler.reset()
        SensorHealthSupervisor.resetForTest()
        Prefs.setWifiEnabled(ctx, true)
        SdrRadio.clearPriorityP25CacheForTest()
        UsbWifi.clearDroneBeaconPriorityForTest()
        UsbWifi.band = Prefs.WifiBand.ALL
    }

    @After
    fun tearDown() {
        PassByWifiScanScheduler.reset()
        SensorHealthSupervisor.resetForTest()
        SdrRadio.clearPriorityP25CacheForTest()
        UsbWifi.clearDroneBeaconPriorityForTest()
        UsbWifi.band = Prefs.WifiBand.ALL
        KokohoLocale.setLocaleOverride(ctx, "")
    }

    private fun collectText(root: View?): List<String> {
        if (root == null) return emptyList()
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView && v.visibility == View.VISIBLE) {
                val t = v.text?.toString().orEmpty()
                if (t.isNotBlank()) out += t
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    @Test
    fun wifiPatrolDropsOverlapping24GhzAndRunsFast1900MsDualBandCycle() {
        val policy = ScanStrategyTable.DEFAULT.wifi
        val overlapping24 = setOf(2, 3, 4, 5, 7, 8, 9, 10)
        val expectedPrimary24 = listOf(1, 6, 11)
        val expected5Ghz = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165)

        assertEquals(160L, policy.patrolDwell24Ms)
        assertEquals(160L, policy.patrolDwell5Ms)
        assertEquals(expectedPrimary24, policy.primary24Channels)
        assertTrue(policy.secondary24Channels.isEmpty())

        // Explicit locks still allow all US-legal 2.4 GHz channels 1..11.
        for (ch in 1..11) {
            assertTrue("Channel $ch must remain US-legal for explicit lock", policy.isUsLegalPatrolChannel(ch))
        }
        assertFalse(policy.isUsLegalPatrolChannel(12))
        assertFalse(policy.isUsLegalPatrolChannel(13))
        assertFalse(policy.isUsLegalPatrolChannel(14))

        // Shared catch-all patrol plan drops overlapping 2..10, non-US 12..14, and DFS 52..144.
        val noisyHardwareCaps = (1..14).toList() + listOf(36, 40, 44, 48, 52, 56, 100, 144, 149, 153, 157, 161, 165)
        val policyPlan = policy.buildWeightedPatrolPlan(noisyHardwareCaps)
        val hopsPlan = UsbWifi.hops(noisyHardwareCaps.toIntArray()).toList()
        val buCycle = Rtl8822buMonitor.hopCycle(0).toList()

        for (plan in listOf(policyPlan, hopsPlan, buCycle)) {
            assertEquals("Dual-band routine patrol should visit 12 channels (3x 2.4G + 9x 5G)", 12, plan.size)
            assertTrue("Overlapping 2.4 GHz channels must be dropped", plan.none { it in overlapping24 })
            assertTrue("Non-US 12..14 must be dropped", plan.none { it in 12..14 })
            assertTrue("DFS channels must be dropped", plan.none { it in 52..144 })
            assertEquals((expectedPrimary24 + expected5Ghz).toSet(), plan.toSet())
            val totalCycleMs = plan.sumOf { policy.dwellMsForChannel(it) }
            assertEquals("12 channels x 160 ms should equal 1920 ms (~1.9 s)", 1_920L, totalCycleMs)
        }

        assertEquals(160L, Rtl8814auMonitor.dwellMsForChannel(6))
        assertEquals(160L, Rtl8814auMonitor.dwellMsForChannel(149))
    }

    @Test
    fun wifiThrottleIsOnlyReportedWhenOsThrottleEnabled() {
        val t0 = 1_797_000_000_000L

        // When Android OS Wi-Fi scan throttling is disabled in Developer Options, scan refusals
        // must keep ONBOARD_WIFI Healthy with honest deferral copy and zero throttle pill.
        SensorHealthSupervisor.onWifiScanRequestResult(
            started = false,
            consecutiveRefusals = 5,
            nowMs = t0,
            osThrottleEnabled = false
        )
        val unthrottledSnap = SensorHealthSupervisor.snapshot(t0)
        assertFalse(unthrottledSnap.isWifiThrottled)
        assertNull(unthrottledSnap.wifiThrottleHint)
        assertNull(SensorHealthSupervisor.wifiThrottleHintLocalized(ctx))
        val unthrottledStatus = unthrottledSnap.statusOf(SensorHealthSupervisor.SensorKind.ONBOARD_WIFI)
        assertEquals(SensorHealthSupervisor.SensorHealth.Healthy, unthrottledStatus.health)
        assertEquals(
            "Onboard Wi-Fi scan deferred by Android (radio busy or idle); passive scans active",
            unthrottledStatus.detail
        )

        // When OS Wi-Fi scan throttling is enabled, >= 2 refusals must transition to Throttled + hint.
        SensorHealthSupervisor.onWifiScanRequestResult(
            started = false,
            consecutiveRefusals = 5,
            nowMs = t0 + 1_000L,
            osThrottleEnabled = true
        )
        val throttledSnap = SensorHealthSupervisor.snapshot(t0 + 1_000L)
        assertTrue(throttledSnap.isWifiThrottled)
        assertNotNull(throttledSnap.wifiThrottleHint)
        assertNotNull(SensorHealthSupervisor.wifiThrottleHintLocalized(ctx))
        assertEquals(
            SensorHealthSupervisor.SensorHealth.Throttled(SensorHealthSupervisor.WIFI_THROTTLE_REASON),
            throttledSnap.statusOf(SensorHealthSupervisor.SensorKind.ONBOARD_WIFI).health
        )
    }

    @Test
    fun usbBusObservedStatesAndGraduatedStallRepairTrackHonestly() {
        val t0 = 1_797_000_100_000L

        // 1. USB Wi-Fi attached without permission -> Degraded("USB permission needed"), never "All sensors ready".
        SensorHealthSupervisor.onUsbWifiBusObserved(
            attachedCount = 1,
            missingPermissionCount = 1,
            activeCount = 0,
            nowMs = t0
        )
        val permSnap = SensorHealthSupervisor.snapshot(t0)
        val permStatus = permSnap.statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI)
        assertEquals(SensorHealthSupervisor.SensorHealth.Degraded("USB permission needed"), permStatus.health)
        assertEquals("Attached on USB - tap to grant access", permStatus.detail)
        assertFalse(permSnap.compactSummary(ctx).contains("All sensors ready", ignoreCase = true))

        // 2. USB Wi-Fi attached with permission but not mounted -> Degraded("Not mounted"), never "All sensors ready".
        SensorHealthSupervisor.onUsbWifiBusObserved(
            attachedCount = 1,
            missingPermissionCount = 0,
            activeCount = 0,
            nowMs = t0 + 1_000L
        )
        val unmountedSnap = SensorHealthSupervisor.snapshot(t0 + 1_000L)
        val unmountedStatus = unmountedSnap.statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI)
        assertEquals(SensorHealthSupervisor.SensorHealth.Degraded("Not mounted"), unmountedStatus.health)
        assertEquals("Attached on USB - tap to mount", unmountedStatus.detail)
        assertFalse(unmountedSnap.compactSummary(ctx).contains("All sensors ready", ignoreCase = true))

        // 3. USB SDR attached without permission -> Degraded("USB permission needed"), never "All sensors ready".
        SensorHealthSupervisor.onUsbSdrBusObserved(
            attachedCount = 1,
            missingPermissionCount = 1,
            activeCount = 0,
            nowMs = t0 + 2_000L
        )
        val sdrPermSnap = SensorHealthSupervisor.snapshot(t0 + 2_000L)
        assertEquals(
            SensorHealthSupervisor.SensorHealth.Degraded("USB permission needed"),
            sdrPermSnap.statusOf(SensorHealthSupervisor.SensorKind.USB_SDR).health
        )
        assertFalse(sdrPermSnap.compactSummary(ctx).contains("All sensors ready", ignoreCase = true))

        // 4. Reconnecting state updates health and recovery count.
        SensorHealthSupervisor.onUsbWifiReconnecting("/dev/bus/usb/001/002", attempt = 1, nowMs = t0 + 3_000L)
        val reconnectingStatus = SensorHealthSupervisor.snapshot(t0 + 3_000L)
            .statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI)
        assertTrue(reconnectingStatus.health is SensorHealthSupervisor.SensorHealth.Degraded)
        assertTrue((reconnectingStatus.health as SensorHealthSupervisor.SensorHealth.Degraded).reason.contains("Reconnecting"))
        assertEquals(1, reconnectingStatus.recoveryCount)

        // 5. Detached cleanly (0 attached, 0 active) returns to standby.
        SensorHealthSupervisor.onUsbWifiBusObserved(0, 0, 0, nowMs = t0 + 4_000L)
        SensorHealthSupervisor.onUsbSdrBusObserved(0, 0, 0, nowMs = t0 + 4_000L)
        val standbySnap = SensorHealthSupervisor.snapshot(t0 + 4_000L)
        assertEquals(SensorHealthSupervisor.SensorHealth.Healthy, standbySnap.statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI).health)
        assertEquals(SensorHealthSupervisor.SensorHealth.Healthy, standbySnap.statusOf(SensorHealthSupervisor.SensorKind.USB_SDR).health)
        assertTrue(standbySnap.compactSummary(ctx).contains("All sensors ready"))

        // 6. Graduated stall repair tracker: 3 stalls -> 5 s, 15 s, 30 s, max 3 attempts, 15 s healthy reset.
        val tracker = SensorHealthSupervisor.UsbStallRepairTracker()
        assertNull(tracker.onStall())
        assertNull(tracker.onStall())
        val d1 = tracker.onStall()
        assertNotNull(d1)
        assertEquals(1, d1!!.attempt)
        assertEquals(5_000L, d1.delayMs)

        val d2 = tracker.onStall(stallCountOverride = 3)
        assertNotNull(d2)
        assertEquals(2, d2!!.attempt)
        assertEquals(15_000L, d2.delayMs)

        val d3 = tracker.onStall(stallCountOverride = 3)
        assertNotNull(d3)
        assertEquals(3, d3!!.attempt)
        assertEquals(30_000L, d3.delayMs)

        // 4th attempt without healthy recovery is blocked (max 3 per attach).
        assertNull(tracker.onStall(stallCountOverride = 3))

        // Healthy packets flowing for < 15 s do not reset attempts; >= 15 s resets cleanly.
        tracker.onHealthyData(100_000L)
        tracker.onHealthyData(114_999L)
        assertEquals(3, tracker.reconnectAttempts)
        tracker.onHealthyData(115_000L)
        assertEquals(0, tracker.reconnectAttempts)
        val dAfterReset = tracker.onStall(stallCountOverride = 3)
        assertNotNull(dAfterReset)
        assertEquals(1, dAfterReset!!.attempt)
        assertEquals(5_000L, dAfterReset.delayMs)
    }

    @Test
    fun sensorHealthSheetRendersTappableUsbRowsAndUpdatesLive() {
        val t0 = 1_797_000_200_000L
        SensorHealthSupervisor.onUsbWifiBusObserved(
            attachedCount = 1,
            missingPermissionCount = 1,
            activeCount = 0,
            nowMs = t0
        )
        SensorHealthSupervisor.onUsbSdrBusObserved(
            attachedCount = 1,
            missingPermissionCount = 0,
            activeCount = 0,
            nowMs = t0
        )

        val act = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val dialog = DetectionLogSheet.showSensorHealthSheet(act)
        assertTrue(dialog.isShowing)

        val decor = dialog.window?.decorView
        assertNotNull(decor)

        val wifiRow = decor!!.findViewWithTag<View>("sensor_health_row_USB_WIFI")
        val sdrRow = decor.findViewWithTag<View>("sensor_health_row_USB_SDR")
        val bleRow = decor.findViewWithTag<View>("sensor_health_row_ONBOARD_BLE")
        assertNotNull("USB_WIFI row must be rendered", wifiRow)
        assertNotNull("USB_SDR row must be rendered", sdrRow)
        assertNotNull("ONBOARD_BLE row must be rendered", bleRow)
        assertTrue("USB_WIFI row must be tappable", wifiRow.isClickable && wifiRow.hasOnClickListeners())
        assertTrue("USB_SDR row must be tappable", sdrRow.isClickable && sdrRow.hasOnClickListeners())
        assertFalse("ONBOARD_BLE row should not have USB retry click listener", bleRow.hasOnClickListeners())

        val initialTexts = collectText(decor)
        assertTrue(initialTexts.any { it.contains("USB permission needed") })
        assertTrue(initialTexts.any { it.contains("Not mounted") })

        // Tapping USB_WIFI and USB_SDR shows concise localized Toasts.
        wifiRow.performClick()
        assertEquals("Checking USB Wi-Fi...", ShadowToast.getTextOfLatestToast())
        sdrRow.performClick()
        assertEquals("Checking USB SDR...", ShadowToast.getTextOfLatestToast())

        // Live updates from SensorHealthSupervisor refresh row badges while open.
        SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU", nowMs = t0 + 1_000L)
        shadowOf(Looper.getMainLooper()).idle()
        val updatedTexts = collectText(wifiRow)
        assertTrue("Live update must refresh USB_WIFI badge to Healthy", updatedTexts.any { it == "Healthy" })
        assertTrue("Live update must refresh USB_WIFI detail", updatedTexts.any { it.contains("RTL8814AU") })

        dialog.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
    }

    @Test
    fun sdrP25NegativeCacheBacksOffForFiveMinutesAfterThreeMissesAndResetsOnHit() {
        val freqHz = 172_500_000L // Federal VHF repeater slot
        val t0 = 1_797_000_300_000L

        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, t0))
        assertTrue(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = freqHz,
                snrDb = 30,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = null,
                nowMs = t0
            )
        )

        // Misses 1 and 2 do not suppress yet.
        SdrRadio.p25NegativeCache.recordMiss(freqHz, t0)
        assertEquals(1, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, t0 + 11_000L))

        SdrRadio.p25NegativeCache.recordMiss(freqHz, t0 + 11_000L)
        assertEquals(2, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, t0 + 22_000L))

        // Miss 3 triggers 5 min (300,000 ms) backoff on this 12.5 kHz slot.
        val miss3At = t0 + 22_000L
        SdrRadio.p25NegativeCache.recordMiss(freqHz, miss3At)
        assertEquals(3, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
        assertTrue(SdrRadio.p25NegativeCache.isSuppressed(freqHz, miss3At + 1_000L))
        assertTrue(SdrRadio.p25NegativeCache.isSuppressed(freqHz, miss3At + 299_999L))
        assertFalse(
            "shouldPriorityIdentifyP25 must skip suppressed slot",
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = freqHz,
                snrDb = 35,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = null,
                nowMs = miss3At + 60_000L
            )
        )

        // Adjacent 12.5 kHz slot stays unaffected.
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz + 12_500L, miss3At + 1_000L))

        // After 5 min (300,000 ms), the slot is allowed again.
        val afterBackoff = miss3At + 300_000L
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, afterBackoff))
        assertTrue(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = freqHz,
                snrDb = 35,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = null,
                nowMs = afterBackoff
            )
        )

        // Decoded P25 hit immediately resets failure counter.
        SdrRadio.p25NegativeCache.recordMiss(freqHz, afterBackoff)
        SdrRadio.p25NegativeCache.recordMiss(freqHz, afterBackoff + 11_000L)
        assertEquals(2, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
        SdrRadio.recordDecodedPriorityP25(freqHz, nac = 0x293, nowMs = afterBackoff + 22_000L)
        assertEquals(0, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, afterBackoff + 22_000L))

        // clearPriorityP25CacheForTest clears negative cache too.
        repeat(3) { i -> SdrRadio.p25NegativeCache.recordMiss(freqHz, afterBackoff + 100_000L + i * 1_000L) }
        assertTrue(SdrRadio.p25NegativeCache.isSuppressed(freqHz, afterBackoff + 103_000L))
        SdrRadio.clearPriorityP25CacheForTest()
        assertFalse(SdrRadio.p25NegativeCache.isSuppressed(freqHz, afterBackoff + 103_000L))
        assertEquals(0, SdrRadio.p25NegativeCache.consecutiveMisses(freqHz))
    }

    @Test
    fun wifiThrottleOffSuppressesMainNagAndSurfacesHonestUsbWifiGuidanceInSensorHealth() {
        val t0 = 1_797_000_500_000L

        // 1. OS Wi-Fi scan throttling is OFF, even after repeated runtime scan deferrals/refusals.
        Settings.Global.putInt(ctx.contentResolver, "wifi_scan_throttle_enabled", 0)
        PassByWifiScanScheduler.onScanRequestResult(started = false, consecutiveRefusals = 3)
        SensorHealthSupervisor.onWifiScanRequestResult(
            started = false,
            consecutiveRefusals = 3,
            nowMs = t0,
            osThrottleEnabled = false
        )
        assertFalse(
            "Main-screen Wi-Fi throttle nag must stay suppressed when OS throttling is OFF even after runtime deferrals",
            PassByWifiScanScheduler.shouldShowWifiThrottleNotice(ctx)
        )

        val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val mainAct = mainCtrl.get()
            mainAct.kokohoViews.syncWifiThrottleNoticeVisibility()
            val noticeWrapper = mainAct.kokohoViews.wifiThrottleNoticePill.parent as View
            assertEquals(
                "Main monitoring surface throttle pill must be GONE when OS throttling is OFF",
                View.GONE,
                noticeWrapper.visibility
            )
        } finally {
            mainCtrl.pause().stop().destroy()
        }

        // English & Spanish copy check (no em-dashes, no en-dashes, candid ~7 s / ~2 s USB Wi-Fi note)
        val guidanceEn = SensorHealthSupervisor.resolveWifiGuidance(ctx)
        assertNotNull(guidanceEn)
        assertEquals(SensorHealthSupervisor.WifiGuidanceKind.UNTHROTTLED_EXTERNAL_USB_NOTE, guidanceEn!!.kind)
        assertTrue(guidanceEn.text.contains("~7 s"))
        assertTrue(guidanceEn.text.contains("~2 s"))
        assertTrue(guidanceEn.text.contains("external USB Wi-Fi adapter"))
        assertFalse("English copy must not use em-dash or en-dash", guidanceEn.text.contains('\u2014') || guidanceEn.text.contains('\u2013'))

        KokohoLocale.setLocaleOverride(ctx, "es")
        val guidanceEs = SensorHealthSupervisor.resolveWifiGuidance(ctx)
        assertNotNull(guidanceEs)
        assertEquals(SensorHealthSupervisor.WifiGuidanceKind.UNTHROTTLED_EXTERNAL_USB_NOTE, guidanceEs!!.kind)
        assertTrue(guidanceEs.text.contains("~7 s"))
        assertTrue(guidanceEs.text.contains("~2 s"))
        assertTrue(guidanceEs.text.contains("adaptador Wi-Fi USB externo"))
        assertFalse("Spanish copy must not use em-dash or en-dash", guidanceEs.text.contains('\u2014') || guidanceEs.text.contains('\u2013'))
        KokohoLocale.setLocaleOverride(ctx, "en")

        // Interactive Sensor Health sheet: throttling OFF + no USB Wi-Fi -> warning card GONE, USB guidance card VISIBLE.
        val settingsCtrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val settingsAct = settingsCtrl.get()
            val dialogOff = DetectionLogSheet.showSensorHealthSheet(settingsAct)
            val decorOff = dialogOff.window!!.decorView
            val throttleCardOff = decorOff.findViewWithTag<View>("sensor_health_wifi_throttle_hint")
            val usbGuidanceCardOff = decorOff.findViewWithTag<View>("sensor_health_wifi_usb_guidance")
            assertNotNull(throttleCardOff)
            assertNotNull(usbGuidanceCardOff)
            assertEquals("Throttle warning card must be GONE when OS throttling is OFF", View.GONE, throttleCardOff.visibility)
            assertEquals("Honest external USB Wi-Fi guidance must be VISIBLE when OS throttling is OFF and no USB Wi-Fi attached", View.VISIBLE, usbGuidanceCardOff.visibility)
            val usbTexts = collectText(usbGuidanceCardOff)
            assertTrue(usbTexts.any { it.contains("~7 s") && it.contains("~2 s") })

            // Attaching an external USB Wi-Fi adapter hides the guidance note live.
            SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU", nowMs = t0 + 1_000L)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.GONE, throttleCardOff.visibility)
            assertEquals("External USB Wi-Fi guidance must hide once USB Wi-Fi is connected", View.GONE, usbGuidanceCardOff.visibility)
            dialogOff.dismiss()
            shadowOf(Looper.getMainLooper()).idle()

            // 2. OS Wi-Fi scan throttling is ON + USB Wi-Fi disconnected -> main notice & Sensor Health warning active.
            SensorHealthSupervisor.onUsbWifiDisconnected(settingsAct, "/dev/bus/usb/001/002", "unplugged", false, nowMs = t0 + 2_000L)
            Settings.Global.putInt(ctx.contentResolver, "wifi_scan_throttle_enabled", 1)
            SensorHealthSupervisor.onWifiScanRequestResult(
                started = false,
                consecutiveRefusals = 2,
                nowMs = t0 + 3_000L,
                osThrottleEnabled = true
            )
            assertTrue("Main notice must be active when OS throttling is ON and no USB Wi-Fi attached", PassByWifiScanScheduler.shouldShowWifiThrottleNotice(ctx))

            val dialogOn = DetectionLogSheet.showSensorHealthSheet(settingsAct)
            val decorOn = dialogOn.window!!.decorView
            val throttleCardOn = decorOn.findViewWithTag<View>("sensor_health_wifi_throttle_hint")
            val usbGuidanceCardOn = decorOn.findViewWithTag<View>("sensor_health_wifi_usb_guidance")
            assertEquals("Throttle warning card must be VISIBLE when OS throttling is ON and no USB Wi-Fi attached", View.VISIBLE, throttleCardOn.visibility)
            assertEquals("Unthrottled USB note must be GONE while throttling warning is shown", View.GONE, usbGuidanceCardOn.visibility)

            // Re-attaching USB Wi-Fi while throttling is ON suppresses the warning completely.
            SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU", nowMs = t0 + 4_000L)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(PassByWifiScanScheduler.shouldShowWifiThrottleNotice(ctx))
            assertFalse(SensorHealthSupervisor.snapshot(t0 + 4_000L).isWifiThrottled)
            assertNull(SensorHealthSupervisor.snapshot(t0 + 4_000L).wifiThrottleHint)
            assertEquals(View.GONE, throttleCardOn.visibility)
            assertEquals(View.GONE, usbGuidanceCardOn.visibility)
            dialogOn.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            settingsCtrl.pause().stop().destroy()
        }
    }
}
