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
                listOf(KokohoViews.Tab.MONITOR, KokohoViews.Tab.MAP, KokohoViews.Tab.SEARCH),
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

        // 1. Two co-located OBSERVER_RING threats at zoom 16.5: showDot MUST be false and NO 7m radial split!
        val ring1 = threat("ring-1", SpatialResolution.OBSERVER_RING, lat = 32.2226, lon = -110.9747)
        val ring2 = threat("ring-2", SpatialResolution.OBSERVER_RING, what = "AGENT", lat = 32.2226, lon = -110.9747)
        // 2. Co-located SHIFTED_AREA *Agent* and *Vehicle* at zoom 16.5: both showDot == true and split apart!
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
        val ringPin1 = pins.first { it.mac == "kokoho:ring-1" }
        val ringPin2 = pins.first { it.mac == "kokoho:ring-2" }
        assertFalse("OBSERVER_RING must NEVER draw center dot even at zoom 16.5", ringPin1.showDot)
        assertFalse("OBSERVER_RING agent must NEVER draw center dot even at zoom 16.5", ringPin2.showDot)
        assertNotNull("OBSERVER_RING must keep translucent radius", ringPin1.radiusM)
        assertEquals("OBSERVER_RING must NEVER be radially split", 32.2226, ringPin1.lat, 1e-6)
        assertEquals("OBSERVER_RING must NEVER be radially split", 32.2226, ringPin2.lat, 1e-6)

        val vehPin = pins.first { it.mac == "kokoho:veh-shifted" }
        val agtPin = pins.first { it.mac == "kokoho:agt-shifted" }
        assertTrue("SHIFTED_AREA vehicle must draw center puck", vehPin.showDot)
        assertTrue("SHIFTED_AREA agent must draw center puck", agtPin.showDot)
        val splitDistM = DeviceRegistry.metersBetween(vehPin.lat, vehPin.lon, agtPin.lat, agtPin.lon)
        assertTrue("Co-located resolved Agent and Vehicle must radially split apart, got $splitDistM m", splitDistM >= 10.0)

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
}
