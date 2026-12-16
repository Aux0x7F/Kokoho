package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import android.os.Looper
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.databinding.ActivityMainBinding
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.MapEngine
import org.tucsoncommunity.kokoho.ui.MapSurfaceLease
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.usb.BulkRx
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor
import org.tucsoncommunity.kokoho.usb.UsbWifi
import org.tucsoncommunity.kokoho.util.Beeper
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Slice45UiAndSensorsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        VpnGeoGate.resetForTest()
        UsbSensorSupervisor.resetForTest()
        UsbSensorSupervisor.suppressAudioForTest = true
        MapSurfaceLease.resetForTest()
        SdrRadio.clearPriorityP25CacheForTest()
        DeviceTrustManager.resetTrustForTest(ctx)
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
    }

    @After
    fun tearDown() {
        VpnGeoGate.resetForTest()
        UsbSensorSupervisor.resetForTest()
        MapSurfaceLease.resetForTest()
        SdrRadio.clearPriorityP25CacheForTest()
        DeviceTrustManager.resetTrustForTest(ctx)
        KokohoLocale.setLocaleOverride(ctx, "")
    }

    private fun seedSeatedRole(role: String) {
        val seatFile = File(ctx.noBackupFilesDir, "seat_identity.json")
        ctx.noBackupFilesDir.mkdirs()
        seatFile.writeText("""{"seat_id":"seat-test-1","slug":"test-seat","voucher":"v1"}""", Charsets.UTF_8)
        ctx.getSharedPreferences("kokoho_trust_prefs", Context.MODE_PRIVATE).edit()
            .putString("trust_status", "ENROLLED")
            .putString("trust_role", role)
            .putString("trust_roles", """["$role"]""")
            .commit()
    }

    @Test
    fun vpnNoticeCopyAndStrictElevatedOnlyGate() {
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val binding = ActivityMainBinding.inflate(act.layoutInflater)
        act.setContentView(binding.root)
        val views = KokohoViews(act, binding, onSwitchPanes = {}, onFilterChanged = {})
        try {
            val pillParent = views.vpnNoticePill.parent as View

            // 1. Unseated user NEVER sees VPN notice even when geo verdict is BLOCKED_TUCSON
            VpnGeoGate.testOverrideVerdict = VpnGeoGate.Verdict.BLOCKED_TUCSON
            VpnGeoGate.checkHubEgressAllowedBlocking(act, forceSeatedCheck = false, bypassCache = true)
            views.syncVpnNoticeVisibility()
            assertFalse("Unseated user must never have elevated role", DeviceTrustManager.hasElevatedRole(act))
            assertFalse("Unseated user must never see VPN notice", VpnGeoGate.shouldShowVpnNotice(act))
            assertEquals(View.GONE, pillParent.visibility)

            // 2. RESPONDER-only seated user NEVER sees VPN notice
            seedSeatedRole("RESPONDER")
            VpnGeoGate.checkHubEgressAllowedBlocking(act, forceSeatedCheck = false, bypassCache = true)
            views.syncVpnNoticeVisibility()
            assertFalse("RESPONDER-only user must return false for hasElevatedRole", DeviceTrustManager.hasElevatedRole(act))
            assertFalse("RESPONDER-only user must never see VPN notice", VpnGeoGate.shouldShowVpnNotice(act))
            assertEquals(View.GONE, pillParent.visibility)

            // 3. Elevated VALIDATOR user on blocked local metro sees exact English copy
            seedSeatedRole("VALIDATOR")
            VpnGeoGate.checkHubEgressAllowedBlocking(act, forceSeatedCheck = false, bypassCache = true)
            views.syncVpnNoticeVisibility()
            assertTrue(DeviceTrustManager.hasElevatedRole(act))
            assertTrue(VpnGeoGate.shouldShowVpnNotice(act))
            assertEquals(View.VISIBLE, pillParent.visibility)
            assertEquals("VPN needed for elevated features", views.vpnNoticePill.text.toString())
            assertFalse(views.vpnNoticePill.text.toString().contains("Standard Mode"))

            // 4. Spanish localization exact copy
            KokohoLocale.setLocaleOverride(act, "es")
            views.syncVpnNoticeVisibility()
            assertEquals("Se requiere VPN para funciones elevadas", views.vpnNoticePill.text.toString())
        } finally {
            views.destroy()
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun publicSearchTabIsAlwaysAvailableForUnseatedUsers() {
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val binding = ActivityMainBinding.inflate(act.layoutInflater)
        act.setContentView(binding.root)
        val views = KokohoViews(act, binding, onSwitchPanes = {}, onFilterChanged = {})
        try {
            assertFalse("Test must start unseated", DeviceTrustManager.isEnrolled(act))
            assertEquals(
                listOf(KokohoViews.Tab.MONITOR, KokohoViews.Tab.MAP, KokohoViews.Tab.CAPTURE, KokohoViews.Tab.SEARCH),
                views.visibleTabs
            )
            assertNotNull("Public user must see Search tab button", views.tabButton(KokohoViews.Tab.SEARCH))
            views.selectTab(KokohoViews.Tab.SEARCH)
            assertEquals(KokohoViews.Tab.SEARCH, views.currentTab)
        } finally {
            views.destroy()
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun usbSensorSupervisorTransitionsHeaderSubtitleAndAudioTones() {
        val clock = AtomicLong(1_000L)
        UsbSensorSupervisor.clockMs = { clock.get() }

        // 1. Initial state -> ONBOARD_ONLY ("Onboard scanning")
        assertEquals(UsbSensorSupervisor.State.ONBOARD_ONLY, UsbSensorSupervisor.currentState())
        assertEquals("Onboard scanning", UsbSensorSupervisor.subtitleFor(ctx).text)
        KokohoLocale.setLocaleOverride(ctx, "es")
        assertEquals("Escaneo integrado", UsbSensorSupervisor.subtitleFor(ctx).text)
        KokohoLocale.setLocaleOverride(ctx, "en")

        // 2. Connect USB Wi-Fi -> USB_ACTIVE ("USB scanning")
        UsbSensorSupervisor.onUsbConnected("wifi:/dev/bus/usb/001/002", ctx)
        assertEquals(UsbSensorSupervisor.State.USB_ACTIVE, UsbSensorSupervisor.currentState())
        assertEquals("USB scanning", UsbSensorSupervisor.subtitleFor(ctx).text)
        KokohoLocale.setLocaleOverride(ctx, "es")
        assertEquals("Escaneo USB", UsbSensorSupervisor.subtitleFor(ctx).text)
        KokohoLocale.setLocaleOverride(ctx, "en")

        // 3. Drop USB -> immediately USB_DROPPED in red (#FF5252) for 10,000 ms
        clock.set(10_000L)
        UsbSensorSupervisor.onUsbDropped("wifi:/dev/bus/usb/001/002", "detached", ctx)
        val dropped = UsbSensorSupervisor.subtitleFor(ctx)
        assertEquals(UsbSensorSupervisor.State.USB_DROPPED, dropped.state)
        assertEquals("USB Dropped!", dropped.text)
        assertEquals(0xFFFF5252.toInt(), dropped.colorArgb)
        KokohoLocale.setLocaleOverride(ctx, "es")
        assertEquals("¡USB desconectado!", UsbSensorSupervisor.subtitleFor(ctx).text)
        KokohoLocale.setLocaleOverride(ctx, "en")

        // Still USB_DROPPED at t + 9,999 ms
        clock.set(19_999L)
        assertEquals(UsbSensorSupervisor.State.USB_DROPPED, UsbSensorSupervisor.currentState())

        // Reverts to ONBOARD_ONLY at t + 10,000 ms
        clock.set(20_000L)
        val reverted = UsbSensorSupervisor.subtitleFor(ctx)
        assertEquals(UsbSensorSupervisor.State.ONBOARD_ONLY, reverted.state)
        assertEquals("Onboard scanning", reverted.text)
        assertEquals(UsbSensorSupervisor.HEADER_NORMAL_COLOR_ARGB, reverted.colorArgb)

        // 4. Drop then reconnect before 10 s -> immediately returns to USB_ACTIVE
        clock.set(30_000L)
        UsbSensorSupervisor.onUsbConnected("sdr:/dev/bus/usb/001/003", ctx)
        clock.set(32_000L)
        UsbSensorSupervisor.onUsbDropped("sdr:/dev/bus/usb/001/003", "detached", ctx)
        assertEquals(UsbSensorSupervisor.State.USB_DROPPED, UsbSensorSupervisor.currentState())
        clock.set(35_000L)
        UsbSensorSupervisor.onUsbConnected("sdr:/dev/bus/usb/001/003", ctx)
        assertEquals(UsbSensorSupervisor.State.USB_ACTIVE, UsbSensorSupervisor.currentState())

        // 5. Clean stop does NOT trigger USB_DROPPED
        UsbSensorSupervisor.onUsbStopped("sdr:/dev/bus/usb/001/003")
        assertEquals(UsbSensorSupervisor.State.ONBOARD_ONLY, UsbSensorSupervisor.currentState())

        // 6. KokohoViews headerSubtitle binds to UsbSensorSupervisor and omits legacy copy
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val binding = ActivityMainBinding.inflate(act.layoutInflater)
        act.setContentView(binding.root)
        val views = KokohoViews(act, binding, onSwitchPanes = {}, onFilterChanged = {})
        try {
            views.syncRunningState(true)
            assertEquals("Onboard scanning", views.headerSubtitle.text.toString())
            assertFalse(views.headerSubtitle.text.toString().contains("Local private"))
            assertFalse(views.headerSubtitle.text.toString().contains("Sharing live"))

            UsbSensorSupervisor.onUsbConnected("wifi:test", act)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("USB scanning", views.headerSubtitle.text.toString())

            clock.set(50_000L)
            UsbSensorSupervisor.onUsbDropped("wifi:test", "stall", act)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("USB Dropped!", views.headerSubtitle.text.toString())
            assertEquals(0xFFFF5252.toInt(), views.headerSubtitle.currentTextColor)
        } finally {
            views.destroy()
            ctrl.pause().stop().destroy()
        }

        // 7. Synthesized USB audio tones (rising connect chime, falling drop tone)
        assertTrue(Beeper.usbConnected.first().fromHz < Beeper.usbConnected.last().toHz)
        assertTrue(Beeper.usbDropped.first().fromHz > Beeper.usbDropped.last().toHz)
        assertTrue(Beeper.tonePcm(Beeper.usbConnected).maxOf { it.toInt() } > 10_000)
        assertTrue(Beeper.tonePcm(Beeper.usbDropped).maxOf { it.toInt() } > 10_000)
    }

    @Test
    fun bulkRxStallWatchdogWeightedPatrolScheduleBleWatchdogAnd806VerifyDwell() {
        // 1. BulkRx 6 s soft-reset -> 8 s hard-drop escalation
        var softResets = 0
        var hardDrops = 0
        val wd = BulkRx.StallWatchdog(
            startMs = 1_000L,
            onSoftReset = { softResets++ },
            onHardDrop = { hardDrops++ }
        )
        wd.tick(6_999L)
        assertEquals(0, softResets)
        assertEquals(0, hardDrops)
        wd.tick(7_000L) // +6,000 ms
        assertEquals(1, softResets)
        assertEquals(0, hardDrops)
        wd.tick(8_999L) // +7,999 ms
        assertEquals(1, softResets)
        assertEquals(0, hardDrops)
        wd.tick(9_000L) // +8,000 ms
        assertEquals(1, softResets)
        assertEquals(1, hardDrops)

        // Data arriving after soft-reset cancels hard-drop escalation
        wd.onData(10_000L)
        wd.tick(16_500L)
        assertEquals(2, softResets)
        assertEquals(1, hardDrops)
        wd.onData(17_000L)
        wd.tick(22_000L)
        assertEquals(2, softResets)
        assertEquals(1, hardDrops)

        // 2. Weighted patrol Wi-Fi schedule: 4:1 (>= 80% dwell) while preserving multi-adapter share()
        val dualBand = UsbWifi.HOP_24.toList() + listOf(36, 40, 44, 48, 52, 56, 149, 153, 157, 161, 165)
        val weighted = UsbWifi.weightPatrolChannels(dualBand)
        val priorityCount = weighted.count { it in UsbWifi.PATROL_PRIORITY_CHANNELS }
        val priorityFraction = priorityCount.toDouble() / weighted.size.toDouble()
        assertTrue("Expected >= 80% dwell on primary patrol channels, got $priorityFraction", priorityFraction >= 0.80)
        assertEquals("Every channel in input must be visited", dualBand.toSet(), weighted.toSet())

        val split0 = UsbWifi.split(dualBand, 0, listOf(dualBand.toSet(), dualBand.toSet()))
        val split1 = UsbWifi.split(dualBand, 1, listOf(dualBand.toSet(), dualBand.toSet()))
        val w0 = UsbWifi.weightPatrolChannels(split0)
        val w1 = UsbWifi.weightPatrolChannels(split1)
        assertTrue("Multi-adapter disjointness must remain preserved", w0.toSet().intersect(w1.toSet()).isEmpty())
        assertEquals(dualBand.toSet(), (w0 + w1).toSet())

        // 3. BLE watchdog thresholds: 18 s moving (>= 1.5 m/s), 30 s stationary
        assertEquals(18_000L, ScanForegroundService.computeBleSilenceThresholdMs(1.5f))
        assertEquals(18_000L, ScanForegroundService.computeBleSilenceThresholdMs(12.0f))
        assertEquals(30_000L, ScanForegroundService.computeBleSilenceThresholdMs(1.49f))
        assertEquals(30_000L, ScanForegroundService.computeBleSilenceThresholdMs(0.0f))
        assertEquals(30_000L, ScanForegroundService.computeBleSilenceThresholdMs(null))

        // 4. 806.0-815.0 MHz >= 28 dB SNR narrowband P25/TDMA verification dwell gate
        val t0 = 100_000L
        assertTrue(SdrRadio.shouldQueue806VerifyDwell(806_000_000L, 28, alreadyVerified = false, lastAttemptAtMs = null, nowMs = t0))
        assertTrue(SdrRadio.shouldQueue806VerifyDwell(812_487_500L, 34, alreadyVerified = false, lastAttemptAtMs = null, nowMs = t0))
        assertFalse("Below 28 dB SNR must not queue 1.5 s dwell", SdrRadio.shouldQueue806VerifyDwell(812_487_500L, 27, alreadyVerified = false, lastAttemptAtMs = null, nowMs = t0))
        assertFalse("Out of 806-815 MHz band must not queue", SdrRadio.shouldQueue806VerifyDwell(805_987_500L, 35, alreadyVerified = false, lastAttemptAtMs = null, nowMs = t0))
        assertFalse("Out of 806-815 MHz band must not queue", SdrRadio.shouldQueue806VerifyDwell(815_012_500L, 35, alreadyVerified = false, lastAttemptAtMs = null, nowMs = t0))
        assertFalse("Already verified burst must not re-queue", SdrRadio.shouldQueue806VerifyDwell(812_487_500L, 35, alreadyVerified = true, lastAttemptAtMs = null, nowMs = t0))
        assertFalse("Cooldown suppresses rapid re-dwell", SdrRadio.shouldQueue806VerifyDwell(812_487_500L, 35, alreadyVerified = false, lastAttemptAtMs = t0 - 5_000L, nowMs = t0))
        assertEquals(1.5, SdrRadio.MOBILE_UPLINK_VERIFY_DWELL_S, 0.001)
    }

    private class FakeMapEngine(context: Context, private val zoomLevel: Double) : MapEngine {
        override val provider = MapEngine.Provider.OPENFREEMAP
        override val view: View = View(context)
        override val credit = "test"
        override val labelFont = listOf("Noto Sans Regular")
        override var styleLoaded: Boolean = true
        val dataBySource = LinkedHashMap<String, String>()
        val images = LinkedHashSet<String>()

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
        override fun addLayer(json: JSONObject) {}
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
    fun rfMapDumbProjectionObeysSpatialResolutionAndDeterministicDestroy() {
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val engine = FakeMapEngine(act, zoomLevel = 16.5)
        val rfMap = RfMap(act, engine)
        val now = 1_796_250_000_000L

        fun threat(
            uuid: String,
            res: SpatialResolution,
            what: String = "EQUIPPED_VEHICLE",
            lat: Double = 32.2226,
            lon: Double = -110.9747,
            isDrone: Boolean = false,
            isAircraft: Boolean = false,
            agency: KokohoAgency = KokohoAgency.DHS_CBP
        ) = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = agency,
            label = uuid,
            posture = PostureColor.ORANGE,
            overallConfidence = 80,
            classificationConfidence = 80,
            spatialConfidence = 60,
            estimatedDistanceM = 120,
            uncertaintyRadiusM = 140,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = uuid,
            evidenceSources = emptyList(),
            updatedAtMs = now - 5_000L,
            lat = lat,
            lon = lon,
            isApproximatedPosition = true, // Legacy field intentionally true to prove RfMap ignores it!
            isPinpointed = (res == SpatialResolution.PINPOINT),
            isDrone = isDrone,
            isAircraft = isAircraft,
            whatCode = what,
            spatialResolution = res,
            threatLevel = 4
        )

        // 1. Two co-located OBSERVER_RING threats at zoom 16.5: stack as one combined ring with showDot == false and NO radial split.
        val ring1 = threat("ring-1", SpatialResolution.OBSERVER_RING, lat = 32.2226, lon = -110.9747)
        val ring2 = threat("ring-2", SpatialResolution.OBSERVER_RING, what = "AGENT", lat = 32.2226, lon = -110.9747)
        // 2. Co-located SHIFTED_AREA *Agent* and *Vehicle* at zoom 16.5: stack as one combined puck with showDot == true and NO radial split.
        val vehShifted = threat("veh-shifted", SpatialResolution.SHIFTED_AREA, what = "EQUIPPED_VEHICLE", lat = 32.2300, lon = -110.9747)
        val agtShifted = threat("agt-shifted", SpatialResolution.SHIFTED_AREA, what = "AGENT", lat = 32.2300, lon = -110.9747)
        // 3. PINPOINT threat: showDot == true and radiusM == null
        val pin = threat("pin-1", SpatialResolution.PINPOINT, lat = 32.2400, lon = -110.9747)
        // 4. Unpinpointed drone dome and unpinpointed aircraft dome with OBSERVER_RING: showDot MUST be false!
        val obsDrone = threat("drone-ring", SpatialResolution.OBSERVER_RING, what = "UAS", isDrone = true, agency = KokohoAgency.DRONE, lat = 32.2500, lon = -110.9747)
        val obsAir = threat("air-ring", SpatialResolution.OBSERVER_RING, what = "AIRCRAFT", isAircraft = true, agency = KokohoAgency.DHS_AMO, lat = 32.2600, lon = -110.9747)

        val snap = PostureSnapshot(
            color = PostureColor.ORANGE,
            headline = "CBP",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = ring1,
            activeThreats = listOf(ring1, ring2, vehShifted, agtShifted, pin, obsDrone, obsAir),
            monitorGroups = emptyList(),
            mapThreats = listOf(ring1, ring2, vehShifted, agtShifted, pin, obsDrone, obsAir),
            enabledScopeText = "All",
            evaluatedAtMs = now
        )

        val pins = rfMap.drawLive(emptyList(), precomputedSnap = snap)
        val ringPin = pins.single { pinItem ->
            pinItem.groupMembers.any { it.uuid == "ring-1" } || pinItem.mac == "kokoho:ring-1"
        }
        assertFalse("OBSERVER_RING must NEVER draw center dot even at zoom 16.5", ringPin.showDot)
        assertNotNull("OBSERVER_RING must keep translucent radius", ringPin.radiusM)
        assertEquals("OBSERVER_RING must NEVER be radially split", 32.2226, ringPin.lat, 1e-6)
        assertEquals(
            "Co-located OBSERVER_RING hits must stack into one puck with all members selectable",
            setOf("ring-1", "ring-2"),
            ringPin.groupMembers.map { it.uuid }.toSet()
        )

        val shiftedPin = pins.single { pinItem ->
            pinItem.groupMembers.any { it.uuid == "veh-shifted" } || pinItem.mac == "kokoho:veh-shifted"
        }
        assertTrue("SHIFTED_AREA stacked puck must draw center puck", shiftedPin.showDot)
        assertEquals("Co-located SHIFTED_AREA hits must stay stacked at exact spot (no radial split)", 32.2300, shiftedPin.lat, 1e-6)
        assertEquals(
            "Co-located SHIFTED_AREA Agent and Vehicle must stack into one puck with selection list",
            setOf("veh-shifted", "agt-shifted"),
            shiftedPin.groupMembers.map { it.uuid }.toSet()
        )

        val pinpointPin = pins.first { it.mac == "kokoho:pin-1" }
        assertTrue("PINPOINT must draw crisp puck", pinpointPin.showDot)
        assertNull("PINPOINT must have no uncertainty ring", pinpointPin.radiusM)

        val droneDomePin = pins.first { it.mac == "kokoho:drone-ring" }
        val airDomePin = pins.first { it.mac == "kokoho:air-ring" }
        assertFalse("OBSERVER_RING drone dome must NOT draw center dot", droneDomePin.showDot)
        assertFalse("OBSERVER_RING aircraft dome must NOT draw center dot", airDomePin.showDot)

        // 5. OBSERVER_RING near SHIFTED_AREA at low zoom (zoomMergeM > 0) must NOT merge into resolved puck cluster
        val engineLowZoom = FakeMapEngine(act, zoomLevel = 12.0)
        val rfMapLowZoom = RfMap(act, engineLowZoom)
        val nearRing = threat("near-ring", SpatialResolution.OBSERVER_RING, lat = 32.2300, lon = -110.9747)
        val nearShifted = threat("near-shifted", SpatialResolution.SHIFTED_AREA, lat = 32.2300, lon = -110.9747)
        val mergePins = rfMapLowZoom.drawLive(
            emptyList(),
            precomputedSnap = snap.copy(
                activeThreats = listOf(nearRing, nearShifted),
                mapThreats = listOf(nearRing, nearShifted)
            )
        )
        assertEquals("OBSERVER_RING and SHIFTED_AREA must never merge into one cluster", 2, mergePins.size)
        assertFalse(mergePins.first { it.mac == "kokoho:near-ring" }.showDot)
        assertTrue(mergePins.first { it.mac == "kokoho:near-shifted" }.showDot)

        // 6. Deterministic teardown: RfMap.destroy() clears GeoJSON sources and recycles badgeBitmapsById
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        rfMap.seedCustomBadgeForTest("rf-test-badge", bmp)
        assertTrue(rfMap.hasBadgeBitmapForTest("rf-test-badge"))
        assertTrue(rfMap.badgeBitmapCountForTest() >= 1)
        rfMap.destroy()
        assertEquals(0, rfMap.badgeBitmapCountForTest())
        assertTrue("Cached badge bitmap must be recycled on destroy", bmp.isRecycled)
        assertEquals("""{"type":"FeatureCollection","features":[]}""", engine.dataBySource["rf-devices"])

        // 7. MapSurfaceLease evicts prior detail surface before allocating a second
        val firstEvicted = AtomicBoolean(false)
        MapSurfaceLease.acquireDetailSurface("detail-1") { firstEvicted.set(true) }
        assertFalse(firstEvicted.get())
        MapSurfaceLease.acquireDetailSurface("detail-2") {}
        assertTrue("Second detail surface must deterministically evict the first", firstEvicted.get())
        assertEquals("detail-2", MapSurfaceLease.activeDetailOwnerForTest())
        MapSurfaceLease.releaseDetailSurface("detail-2")
        assertNull(MapSurfaceLease.activeDetailOwnerForTest())

        ctrl.pause().stop().destroy()
    }

    @Test
    fun mapBarAircraftToggleZeroCautionPillAndFlightParityWithCautionPolicy() {
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        try {
            KokohoHubClient.clearCachedObjects()
            KokohoPostureEngine.clearLocalState()
            KokohoSignatures.setMapAircraftVisible(act, true)
            KokohoSignatures.setMapMilitaryEnabled(act, false)
            KokohoSignatures.setMapTimeWindow(act, KokohoSignatures.MapTimeWindow.HOURS_24)
            org.tucsoncommunity.kokoho.util.Prefs.setCautionLevel(act, org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE)

            // 1. Map bar contains ONLY [ Sat | Heat | Airplane | Wi-Fi | 3D | Boundaries ] and ZERO map_opt_caution
            val bar = org.tucsoncommunity.kokoho.ui.MapFragment.buildConsolidatedMapOptionsRow(
                context = act,
                capsuleBackground = { android.graphics.drawable.GradientDrawable() },
                pillHighlightDrawable = { if (it) android.graphics.drawable.GradientDrawable() else null },
                pillTextColor = { if (it) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
            )
            assertEquals(1, bar.row.childCount)
            assertEquals(6, bar.primaryPill.childCount)
            assertEquals("map_opt_heat", bar.primaryPill.getChildAt(0).tag)
            assertEquals("map_opt_aircraft", bar.primaryPill.getChildAt(1).tag)
            assertEquals("map_opt_detections", bar.primaryPill.getChildAt(2).tag)
            assertEquals("map_opt_3d", bar.primaryPill.getChildAt(3).tag)
            assertEquals("map_opt_boundaries", bar.primaryPill.getChildAt(4).tag)
            assertEquals("map_opt_sat", bar.primaryPill.getChildAt(5).tag)
            assertNull(bar.row.findViewWithTag("map_opt_caution"))
            assertNull(bar.row.findViewWithTag("map_caution_options_pill"))

            // 2. Cycling 3-state aircraft quick-toggle (MATCHES -> ALL -> OFF -> MATCHES) leaves enabled_aircraft_agencies untouched
            val agenciesBefore = KokohoSignatures.getEnabledAircraftAgencies(act)
            assertEquals(KokohoOntologyCatalog.MapAircraftMode.MATCHES, KokohoSignatures.getMapAircraftMode(act))
            bar.aircraftToggleBtn.performClick()
            assertEquals(KokohoOntologyCatalog.MapAircraftMode.ALL, KokohoSignatures.getMapAircraftMode(act))
            assertTrue(KokohoSignatures.isMapAircraftVisible(act))
            assertEquals(agenciesBefore, KokohoSignatures.getEnabledAircraftAgencies(act))
            bar.aircraftToggleBtn.performClick()
            assertEquals(KokohoOntologyCatalog.MapAircraftMode.OFF, KokohoSignatures.getMapAircraftMode(act))
            assertFalse(KokohoSignatures.isMapAircraftVisible(act))
            assertEquals(agenciesBefore, KokohoSignatures.getEnabledAircraftAgencies(act))
            bar.aircraftToggleBtn.performClick()
            assertEquals(KokohoOntologyCatalog.MapAircraftMode.MATCHES, KokohoSignatures.getMapAircraftMode(act))
            assertTrue(KokohoSignatures.isMapAircraftVisible(act))

            // 3. Caution Level still lives inside Filters (navigation menu)
            var filtersChanged = false
            val dlg = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showRootSandwichMenu(
                activity = act,
                onFiltersChanged = { filtersChanged = true }
            )
            val cautionRow = dlg.window?.decorView?.findViewWithTag<android.view.View>("filters_caution_row")
            val cautionPill = dlg.window?.decorView?.findViewWithTag<android.widget.TextView>("filters_caution_pill")
            assertNotNull("Caution Level row must still exist inside Filters", cautionRow)
            assertNotNull("Caution Level pill must still exist inside Filters", cautionPill)
            cautionRow!!.performClick()
            assertEquals(org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID, org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(act))
            assertTrue(filtersChanged)
            dlg.dismiss()
            org.tucsoncommunity.kokoho.util.Prefs.setCautionLevel(act, org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE)

            // 4. /v1/flights includes min_threat matching Caution Level and since_ms=0 for ALL_TIME
            val nowMs = 1_796_300_000_000L
            assertTrue(KokohoHubClient.buildFlightsRequestPath(act, windowMs = 24L * 3_600_000L, nowMs = nowMs).contains("min_threat=3"))
            assertTrue(KokohoHubClient.buildFlightsRequestPath(act, windowMs = 0L, nowMs = nowMs).contains("since_ms=0"))
            org.tucsoncommunity.kokoho.util.Prefs.setCautionLevel(act, org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.PARANOID)
            assertTrue(KokohoHubClient.buildFlightsRequestPath(act, windowMs = 24L * 3_600_000L, nowMs = nowMs).contains("min_threat=2"))
            org.tucsoncommunity.kokoho.util.Prefs.setCautionLevel(act, org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE)

            // 5. Incremental /v1/trends sync MUST NOT wipe cached flight tracks; explicit window sync cleanly replaces
            KokohoSignatures.setMapTimeWindow(act, KokohoSignatures.MapTimeWindow.MIN_30)
            assertEquals(3L * 3_600_000L, KokohoHubClient.activeMapTrendsWindowMs(act))
            KokohoSignatures.setMapTimeWindow(act, KokohoSignatures.MapTimeWindow.ALL_TIME)
            assertEquals(0L, KokohoHubClient.activeMapTrendsWindowMs(act))
            assertTrue(KokohoHubClient.buildTrendsRequestPath(act, explicitWindowMs = 0L, nowMs = nowMs).contains("since_ms=0"))
            KokohoSignatures.setMapTimeWindow(act, KokohoSignatures.MapTimeWindow.HOURS_24)

            val trackStart = nowMs - 20 * 60_000L
            val trackEnd = nowMs - 2 * 60_000L
            val fullTrendsJson = """
                {
                  "server_time_ms": $nowMs,
                  "tracks": [
                    {
                      "track_uuid": "trk-dhs-1",
                      "entity_uuid": "ent-dhs-air-1",
                      "category": "DHS_AMO",
                      "label": "DHS Air",
                      "started_at_ms": $trackStart,
                      "ended_at_ms": $trackEnd,
                      "avg_velocity_mps": 1.2,
                      "threat_level": 4,
                      "simplified_polyline": [[32.3300, -110.9747, $trackStart], [32.3350, -110.9700, $trackEnd]]
                    },
                    {
                      "track_uuid": "trk-susp-low",
                      "entity_uuid": "ent-susp-low",
                      "category": "SUSPICIOUS",
                      "label": "Unattributed GA",
                      "started_at_ms": $trackStart,
                      "ended_at_ms": $trackEnd,
                      "avg_velocity_mps": 40.0,
                      "threat_level": 2,
                      "simplified_polyline": [[32.3400, -110.9747, $trackStart], [32.3450, -110.9700, $trackEnd]]
                    }
                  ],
                  "entities": []
                }
            """.trimIndent()
            KokohoHubClient.applyTrendsSnapshotJsonForTest(act, fullTrendsJson, nowMs = nowMs, explicitWindowMs = 24L * 3_600_000L)
            assertEquals("Valid slow-hovering DHS Air track must NOT be dropped", 2, KokohoHubClient.cachedFlightTracks().size)

            // Incremental delta with 0 tracks must NOT wipe the 2 cached tracks!
            val emptyDeltaJson = """{"server_time_ms":${nowMs + 30_000L},"tracks":[],"entities":[]}"""
            KokohoHubClient.applyTrendsSnapshotJsonForTest(act, emptyDeltaJson, nowMs = nowMs + 30_000L, explicitWindowMs = null)
            assertEquals("Incremental /v1/trends delta must NEVER wipe cached tracks", 2, KokohoHubClient.cachedFlightTracks().size)

            // Authoritative explicit-window sync (e.g. after switching Caution Level) cleanly replaces tracks
            val attentiveOnlyJson = """
                {
                  "server_time_ms": ${nowMs + 60_000L},
                  "tracks": [
                    {
                      "track_uuid": "trk-dhs-1",
                      "entity_uuid": "ent-dhs-air-1",
                      "category": "DHS_AMO",
                      "label": "DHS Air",
                      "started_at_ms": $trackStart,
                      "ended_at_ms": $trackEnd,
                      "avg_velocity_mps": 1.2,
                      "threat_level": 4,
                      "simplified_polyline": [[32.3300, -110.9747, $trackStart], [32.3350, -110.9700, $trackEnd]]
                    }
                  ],
                  "entities": []
                }
            """.trimIndent()
            KokohoHubClient.applyTrendsSnapshotJsonForTest(act, attentiveOnlyJson, nowMs = nowMs + 60_000L, explicitWindowMs = 24L * 3_600_000L)
            assertEquals("Authoritative window sync must replace stale tracks", 1, KokohoHubClient.cachedFlightTracks().size)

            // 6. Map visibility shows distant DHS flight 12 km outside 1.5 mi alert radius,
            //    while Monitor alerts STILL enforce circling-in-radius and comb/grid-approach CPA gates.
            val userFix = Location("gps").apply {
                latitude = 32.2226
                longitude = -110.9747
                accuracy = 5f
                time = nowMs
            }
            ScanForegroundService.setLastFixForTest(userFix)
            val distantTrack = KokohoHubClient.cachedFlightTracks().first()
            assertTrue(
                "Map flight visibility must NOT drop DHS flight 12 km outside 1.5 mi radius",
                KokohoPostureEngine.isRemoteTrackAllowedOnMapByCautionPolicy(act, distantTrack)
            )
            // Render RfMap with Aircraft toggle ON vs OFF (must hide manned aircraft while keeping Drones visible)
            val engine = FakeMapEngine(act, zoomLevel = 12.0)
            val rfMap = RfMap(act, engine)
            val liveAir = EvaluatedThreat(
                uuid = "ent-dhs-air-1",
                trackUuid = "trk-dhs-1",
                agency = KokohoAgency.DHS_AMO,
                label = "CBP AS350",
                posture = PostureColor.YELLOW,
                overallConfidence = 88,
                classificationConfidence = 90,
                spatialConfidence = 90,
                estimatedDistanceM = 12_000,
                uncertaintyRadiusM = 30,
                bearingDeg = 0,
                closingVelocityMps = 35.0,
                recurrenceSummary = "CBP AS350",
                evidenceSources = emptyList(),
                updatedAtMs = nowMs - 30_000L,
                lat = 32.3350,
                lon = -110.9700,
                isPinpointed = true,
                isAircraft = true,
                whatCode = "HELICOPTER",
                spatialResolution = SpatialResolution.PINPOINT,
                threatLevel = 4
            )
            val liveDrone = EvaluatedThreat(
                uuid = "ent-drone-1",
                trackUuid = "ent-drone-1",
                agency = KokohoAgency.DRONE,
                label = "DJI Matrice 30",
                posture = PostureColor.ORANGE,
                overallConfidence = 88,
                classificationConfidence = 90,
                spatialConfidence = 90,
                estimatedDistanceM = 200,
                uncertaintyRadiusM = 20,
                bearingDeg = 90,
                closingVelocityMps = 8.0,
                recurrenceSummary = "DJI Matrice 30",
                evidenceSources = emptyList(),
                updatedAtMs = nowMs - 10_000L,
                lat = 32.2240,
                lon = -110.9735,
                isPinpointed = true,
                isDrone = true,
                whatCode = "DRONE",
                spatialResolution = SpatialResolution.PINPOINT,
                threatLevel = 4
            )
            val mapSnap = PostureSnapshot(
                color = PostureColor.ORANGE,
                headline = "Drone",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = liveDrone,
                activeThreats = listOf(liveDrone),
                monitorGroups = emptyList(),
                mapThreats = listOf(liveAir, liveDrone),
                enabledScopeText = "All",
                evaluatedAtMs = nowMs
            )
            KokohoSignatures.setMapAircraftVisible(act, true)
            rfMap.drawLive(emptyList(), precomputedSnap = mapSnap)
            assertTrue("Aircraft layer must render live air puck when map aircraft toggle is ON", engine.dataBySource["rf-aircraft"].orEmpty().contains("ent-dhs-air-1"))
            assertTrue("Tracks layer must render distant DHS flight track when map aircraft toggle is ON", engine.dataBySource["rf-flight-tracks"].orEmpty().contains("ent-dhs-air-1"))
            assertTrue("Drones layer must render drone when map aircraft toggle is ON", engine.dataBySource["rf-drones"].orEmpty().contains("ent-drone-1"))

            KokohoSignatures.setMapAircraftVisible(act, false)
            rfMap.drawLive(emptyList(), precomputedSnap = mapSnap)
            assertFalse("Aircraft layer must hide manned aircraft when map aircraft toggle is OFF", engine.dataBySource["rf-aircraft"].orEmpty().contains("ent-dhs-air-1"))
            assertFalse("Tracks layer must hide manned aircraft track when map aircraft toggle is OFF", engine.dataBySource["rf-flight-tracks"].orEmpty().contains("ent-dhs-air-1"))
            assertTrue("Drones must remain visible when map aircraft toggle is OFF", engine.dataBySource["rf-drones"].orEmpty().contains("ent-drone-1"))
            KokohoSignatures.setMapAircraftVisible(act, true)
            rfMap.destroy()

            // Monitor alert gates: circling elsewhere (orbitActive=false) never alerts in Attentive even overhead,
            // and distant comb/grid aircraft outside radius never fire forward-projection CPA alerts.
            val inactiveOrbitDecision = CautionPolicy.evaluateFlight(
                threatLevel = 4,
                isConfirmed = false,
                distanceM = 400.0,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M,
                caution = org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE,
                isCircling = true,
                orbitActive = false,
                observerLat = 32.2226,
                observerLon = -110.9747
            )
            assertFalse("Inactive earlier orbit must NOT alert on Monitor", inactiveOrbitDecision.alert)
            assertTrue("Inactive earlier orbit still shows on Map", inactiveOrbitDecision.showOnMap)

            val combApproachingDecision = CautionPolicy.evaluateFlight(
                threatLevel = 4,
                isConfirmed = false,
                distanceM = 4_500.0,
                radiusM = CautionPolicy.DEFAULT_RADIUS_M,
                caution = org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel.ATTENTIVE,
                isCombGrid = true,
                aircraftLat = 32.2630,
                aircraftLon = -110.9747,
                headingDeg = 180.0,
                speedMps = 45.0,
                observerLat = 32.2226,
                observerLon = -110.9747
            )
            assertFalse("Distant comb/grid survey aircraft outside radius must NOT alert on forward projection", combApproachingDecision.alert)
            assertTrue("Distant comb/grid survey aircraft still shows on Map", combApproachingDecision.showOnMap)
        } finally {
            ScanForegroundService.setLastFixForTest(null)
            KokohoHubClient.clearCachedObjects()
            KokohoPostureEngine.clearLocalState()
            ctrl.pause().stop().destroy()
        }
    }
}
