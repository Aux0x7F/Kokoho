package org.tucsoncommunity.kokoho.capture

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.posture.CautionPolicy
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.PostureSnapshot
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.settings.DetectionLogSheet
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.usb.HeardBy
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor
import org.tucsoncommunity.kokoho.util.Prefs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Slice3UiAndSensorHealthTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoSignatures.ensureLoaded(ctx)
        SensorHealthSupervisor.resetForTest()
        UsbSensorSupervisor.resetForTest()
        UsbSensorSupervisor.suppressAudioForTest = true
        StatusWidget.resetThrottleForTest()
        ScanSchedulerTelemetry.forceEnableForTest = true
        ScanSchedulerTelemetry.reset()
        KokohoPostureEngine.clearExternalSensorDisconnectStateForTests()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        DeviceRegistry.startSession()
        HeardBy.usb.clear()
        HeardBy.phone.clear()
    }

    @After
    fun tearDown() {
        SensorHealthSupervisor.resetForTest()
        UsbSensorSupervisor.resetForTest()
        StatusWidget.resetThrottleForTest()
        ScanSchedulerTelemetry.reset()
        ScanSchedulerTelemetry.forceEnableForTest = false
        KokohoPostureEngine.clearExternalSensorDisconnectStateForTests()
        KokohoLocale.setLocaleOverride(ctx, "")
        HeardBy.usb.clear()
        HeardBy.phone.clear()
    }

    private fun collectAllViews(root: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    private fun sampleThreat(
        uuid: String,
        agency: KokohoAgency = KokohoAgency.DHS_ICE,
        label: String = "ICE Vehicle",
        posture: PostureColor = PostureColor.ORANGE,
        distM: Int = 644,
        threatLevel: Int = CautionPolicy.THREAT_HIGH,
        updatedAtMs: Long = System.currentTimeMillis()
    ): EvaluatedThreat = EvaluatedThreat(
        uuid = uuid,
        trackUuid = uuid,
        agency = agency,
        label = label,
        posture = posture,
        overallConfidence = 88,
        classificationConfidence = 88,
        spatialConfidence = 82,
        estimatedDistanceM = distM,
        uncertaintyRadiusM = 60,
        bearingDeg = null,
        closingVelocityMps = null,
        recurrenceSummary = label,
        evidenceSources = listOf(
            EvidenceBadge("WIFI_FLEET_ROUTER", "hw:mac:00:30:44:AA:BB:CC", "Cradlepoint router", 0.9, updatedAtMs)
        ),
        updatedAtMs = updatedAtMs,
        lat = 32.2226,
        lon = -110.9747,
        hardwareIdentifier = "00:30:44:AA:BB:CC",
        threatLevel = threatLevel
    )

    private fun snapshotOf(color: PostureColor, threats: List<EvaluatedThreat>): PostureSnapshot = PostureSnapshot(
        color = color,
        headline = if (threats.isEmpty()) "No threats detected" else threats.first().agency.friendlyLabel,
        subheadline = "",
        distanceAndBearingText = "",
        bottomConfidenceText = "",
        primaryThreat = threats.firstOrNull(),
        activeThreats = threats,
        monitorGroups = emptyList(),
        mapThreats = threats,
        enabledScopeText = "All"
    )

    @Test
    fun statusWidgetIsObserverOnlyZeroButtonsAndPostureColored() {
        val inflated = LayoutInflater.from(ctx).inflate(R.layout.widget_status, null)
        val views = collectAllViews(inflated)
        assertTrue("Observer-only widget must contain ZERO Button views", views.none { it is Button })
        assertNotNull(inflated.findViewById<View>(R.id.widgetRoot))
        assertNotNull(inflated.findViewById<TextView>(R.id.widgetHeadline))
        assertNotNull(inflated.findViewById<TextView>(R.id.widgetSubtitle))
        assertEquals("Only root + headline + subtitle should exist", 3, views.size)

        // 1. Paused -> Slate
        val paused = StatusWidget.buildPresentation(ctx, isRunning = false, snapshot = null)
        assertEquals(StatusWidget.CardTone.SLATE, paused.tone)
        assertEquals("Scanning Paused", paused.headline)
        assertEquals("Tap to open Kokoho", paused.subtitle)

        // 2. Running All Clear -> Green
        val clear = StatusWidget.buildPresentation(
            ctx,
            isRunning = true,
            snapshot = snapshotOf(PostureColor.GREEN, emptyList()),
            sensorSubtitle = "Onboard scanning"
        )
        assertEquals(StatusWidget.CardTone.GREEN, clear.tone)
        assertEquals("All Clear", clear.headline)
        assertEquals("Onboard scanning · 0 nearby", clear.subtitle)

        // 3. Running Suspicious Activity -> Yellow
        val tYellow = sampleThreat("u-yel", posture = PostureColor.YELLOW, label = "Suspicious Vehicle", distM = 805)
        val yellow = StatusWidget.buildPresentation(ctx, isRunning = true, snapshot = snapshotOf(PostureColor.YELLOW, listOf(tYellow)))
        assertEquals(StatusWidget.CardTone.YELLOW, yellow.tone)
        assertEquals("Suspicious Activity", yellow.headline)
        assertTrue(yellow.subtitle.contains("1 active nearby"))
        assertTrue(yellow.subtitle.contains("Suspicious Vehicle"))

        // 4. Running Agency Nearby -> Orange
        val tOrange = sampleThreat("u-org", posture = PostureColor.ORANGE, label = "ICE Vehicle", distM = 644)
        val tSecond = sampleThreat("u-org-2", posture = PostureColor.YELLOW, label = "CBP Router", distM = 1200)
        val orange = StatusWidget.buildPresentation(ctx, isRunning = true, snapshot = snapshotOf(PostureColor.ORANGE, listOf(tOrange, tSecond)))
        assertEquals(StatusWidget.CardTone.ORANGE, orange.tone)
        assertEquals("Agency Nearby", orange.headline)
        assertTrue(orange.subtitle.contains("2 active nearby"))
        assertTrue(orange.subtitle.contains("ICE Vehicle"))

        // 5. Running Confirmed Alert -> Red + RemoteViews builds cleanly
        val tRed = sampleThreat("u-red", posture = PostureColor.RED, label = "ICE Vehicle", distM = 160, threatLevel = CautionPolicy.THREAT_VERY_HIGH)
        val red = StatusWidget.buildPresentation(ctx, isRunning = true, snapshot = snapshotOf(PostureColor.RED, listOf(tRed)))
        assertEquals(StatusWidget.CardTone.RED, red.tone)
        assertEquals("Confirmed Alert", red.headline)
        val rv = StatusWidget.buildRemoteViews(ctx, red)
        assertNotNull(rv)
    }

    @Test
    fun settingsActivityRemovesCautionLevelHasPreferencesAndSystemAndDetectionLog() {
        // Seed a persisted detection in KokohoDatabaseV2 before opening SettingsActivity.
        val now = System.currentTimeMillis()
        val persisted = sampleThreat(
            uuid = "11111111-2222-3333-4444-555555555555",
            agency = KokohoAgency.DHS_CBP,
            label = "CBP Mobile Router",
            posture = PostureColor.ORANGE,
            distM = 480,
            threatLevel = CautionPolicy.THREAT_HIGH,
            updatedAtMs = now - 60_000L
        )
        KokohoDatabaseV2.getDatabase(ctx)
        KokohoEntityLedger.upsert(ctx, persisted, now)
        KokohoEntityLedger.flushForTest()

        // Also trigger Wi-Fi throttle so Settings -> System -> Sensor Health Summary surfaces the hint.
        SensorHealthSupervisor.onWifiScanRequestResult(started = false, consecutiveRefusals = 2, nowMs = now)

        val ctrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val act = ctrl.get()
        try {
            assertEquals(
                listOf("Privacy & Sharing", "Preferences", "System"),
                act.sectionTitlesForTest()
            )

            val allText = collectAllViews(act.window.decorView)
                .filterIsInstance<TextView>()
                .map { it.text?.toString().orEmpty() }
                .joinToString("\n")

            assertFalse("Caution Level must be removed from Settings", allText.contains("Caution Level", ignoreCase = true))
            assertFalse("No regional qualifier allowed before Spanish", allText.contains("Sonoran", ignoreCase = true))
            assertFalse("Zero em-dashes allowed in Settings UI", allText.contains('\u2014'))
            assertFalse("Zero en-dashes allowed in Settings UI", allText.contains('\u2013'))

            // Preferences items
            assertTrue(allText.contains("Theme"))
            assertTrue(allText.contains("Language"))
            assertTrue(allText.contains("Spanish"))
            assertTrue(allText.contains("Distance Units"))
            assertTrue(allText.contains("Keep Screen Awake"))
            assertTrue(allText.contains("Alert Sound"))
            assertTrue(allText.contains("Alert Vibration"))

            // System items
            assertTrue(allText.contains("Background Location"))
            assertTrue(allText.contains("Unrestricted Battery Usage"))
            assertTrue(allText.contains("Sensor Health Summary"))
            assertTrue(allText.contains("Detection Log"))
            assertTrue(allText.contains("Export Diagnostic & Crash Logs"))
            assertTrue(allText.contains("OTA Updates"))
            assertTrue(allText.contains("Clear Cache"))
            assertTrue(allText.contains("Version & Build Info"))

            // Wi-Fi throttle hint surfaced in Settings -> System
            val healthText = act.sensorHealthSubView?.text?.toString().orEmpty()
            assertTrue("Expected Wi-Fi throttle hint in Settings -> System, got: $healthText", healthText.contains("Developer Options"))

            // Caution pref remains intact for Map Filters
            assertNotNull(Prefs.cautionLevel(act))

            // Native Detection Log reads directly from KokohoDatabaseV2 and opens DeviceDetailActivity
            val rows = DetectionLogSheet.loadRecentEntries(act, nowMs = now)
            assertEquals(1, rows.size)
            assertEquals("11111111-2222-3333-4444-555555555555", rows[0].uuid)
            assertEquals("CBP Mobile Router", rows[0].title)
            assertEquals(CautionPolicy.THREAT_HIGH, rows[0].threatLevel)
            assertTrue(rows[0].metaLine.contains("T4 High"))

            val detailIntent = DetectionLogSheet.buildDetailIntent(act, rows[0].uuid)
            assertEquals(DeviceDetailActivity::class.java.name, detailIntent.component?.className)
            assertEquals("kokoho:11111111-2222-3333-4444-555555555555", detailIntent.getStringExtra(DeviceDetailActivity.EXTRA_MAC))

            // Diagnostic export includes SensorHealthSummary + DEBUG ScanSchedulerTelemetry
            val exportText = act.buildDiagnosticExportText()
            assertTrue(exportText.contains("Sensor Health Summary"))
            assertTrue(exportText.contains("ONBOARD_WIFI") || exportText.contains("Onboard Wi-Fi"))
            assertTrue(exportText.contains("ScanScheduler Telemetry"))
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun sensorHealthSupervisorDetectsWifiThrottleAndFlushesUsbOnlyDetections() {
        val now = 1_796_200_100_000L

        // 1. Onboard Wi-Fi scan throttling detection
        SensorHealthSupervisor.onWifiScanRequestResult(started = false, consecutiveRefusals = 1, nowMs = now)
        assertFalse(SensorHealthSupervisor.snapshot(now).isWifiThrottled)

        SensorHealthSupervisor.onWifiScanRequestResult(started = false, consecutiveRefusals = 2, nowMs = now + 5_000L)
        val throttledSnap = SensorHealthSupervisor.snapshot(now + 5_000L)
        assertTrue(throttledSnap.isWifiThrottled)
        assertEquals(
            SensorHealthSupervisor.SensorHealth.Throttled(SensorHealthSupervisor.WIFI_THROTTLE_REASON),
            throttledSnap.statusOf(SensorHealthSupervisor.SensorKind.ONBOARD_WIFI).health
        )
        assertNotNull(throttledSnap.wifiThrottleHint)

        // Recovery when Android accepts a fresh scan request
        SensorHealthSupervisor.onWifiScanRequestResult(started = true, consecutiveRefusals = 0, nowMs = now + 125_000L)
        val recoveredSnap = SensorHealthSupervisor.snapshot(now + 125_000L)
        assertFalse(recoveredSnap.isWifiThrottled)
        assertNull(recoveredSnap.wifiThrottleHint)

        // 2. USB Wi-Fi connect + USB-only detection + disconnect flush + immediate re-evaluation
        val usbMac = "00:30:44:11:22:33"
        val bleMac = "AA:BB:CC:DD:EE:01"
        SensorHealthSupervisor.onUsbWifiConnected("/dev/bus/usb/001/002", "RTL8814AU", now)
        HeardBy.usb.mark(usbMac, now)
        HeardBy.phone.mark(bleMac, now)

        val usbAdvert = Advert(
            mac = usbMac,
            source = Advert.Source.WIFI,
            rssi = -58,
            name = "CBP-Unit",
            timestamp = now
        )
        val bleAdvert = Advert(
            mac = bleMac,
            source = Advert.Source.BLE,
            rssi = -62,
            name = "Axon Body 3",
            timestamp = now
        )
        DeviceRegistry.report(usbAdvert, emptyList(), DeviceIntel.Identity("Router", emptyList()), "Cradlepoint", null, null, now)
        DeviceRegistry.report(bleAdvert, emptyList(), DeviceIntel.Identity("Camera", emptyList()), "Axon", null, null, now)
        assertEquals(2, DeviceRegistry.snapshot(now).size)

        val flushed = SensorHealthSupervisor.onUsbWifiDisconnected(
            context = ctx,
            deviceName = "/dev/bus/usb/001/002",
            reason = "detached",
            unexpectedDrop = true,
            nowMs = now + 2_000L,
            evaluateSynchronously = true
        )
        assertTrue("USB-exclusive MAC must be flushed on disconnect", usbMac in flushed)
        assertFalse("Onboard BLE MAC must NOT be flushed on USB Wi-Fi disconnect", bleMac in flushed)

        val remainingMacs = DeviceRegistry.snapshot(now + 2_000L).map { it.mac }.toSet()
        assertFalse("USB-only track must be removed immediately from DeviceRegistry", usbMac in remainingMacs)
        assertTrue("Onboard BLE track must stay in DeviceRegistry", bleMac in remainingMacs)

        val usbStatus = SensorHealthSupervisor.snapshot(now + 2_000L).statusOf(SensorHealthSupervisor.SensorKind.USB_WIFI)
        assertTrue("Unexpected USB Wi-Fi disconnect must set Dropped posture", usbStatus.health is SensorHealthSupervisor.SensorHealth.Dropped)

        // 3. BLE stall watchdog auto-restart (18s moving threshold)
        var bleRestarts = 0
        val restarted = SensorHealthSupervisor.checkBleStall(
            nowMs = now + 20_000L,
            speedMps = 5.0f,
            screenInteractive = true,
            bleEnabled = true,
            lastResultAtMs = now,
            startedAtMs = now
        ) { bleRestarts++ }
        assertTrue(restarted)
        assertEquals(1, bleRestarts)
        assertEquals(1, SensorHealthSupervisor.snapshot(now + 20_000L).statusOf(SensorHealthSupervisor.SensorKind.ONBOARD_BLE).recoveryCount)

        // 4. USB SDR stall recovery + unexpected disconnect
        SensorHealthSupervisor.onUsbSdrConnected("/dev/bus/usb/001/003", "RTL-SDR", now)
        SensorHealthSupervisor.onUsbSdrStallRecovery("/dev/bus/usb/001/003", 1, now + 3_000L)
        assertTrue(
            SensorHealthSupervisor.snapshot(now + 3_000L).statusOf(SensorHealthSupervisor.SensorKind.USB_SDR).health is SensorHealthSupervisor.SensorHealth.Degraded
        )
        SensorHealthSupervisor.onUsbSdrDisconnected(
            context = ctx,
            deviceName = "/dev/bus/usb/001/003",
            reason = "detached",
            unexpectedDrop = true,
            nowMs = now + 4_000L,
            evaluateSynchronously = true
        )
        assertTrue(
            SensorHealthSupervisor.snapshot(now + 4_000L).statusOf(SensorHealthSupervisor.SensorKind.USB_SDR).health is SensorHealthSupervisor.SensorHealth.Dropped
        )
    }
}
