package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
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
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.ui.MapEngine
import org.tucsoncommunity.kokoho.ui.MapFragment
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SliceBPostureLocalizationAndUiTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoLocale.setLocaleOverride(ctx, "en")
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
        Prefs.setCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)
        Prefs.setScreenMode(ctx, Prefs.ScreenMode.ON_WHILE_CHARGING)
    }

    @After
    fun tearDown() {
        KokohoLocale.setLocaleOverride(ctx, "")
        Prefs.setCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)
        Prefs.setScreenMode(ctx, Prefs.ScreenMode.ON_WHILE_CHARGING)
    }

    @Test
    fun reactiveLocaleRoundTripRestoresShareAndScanWithoutStuckCompartir() {
        val container = LinearLayout(ctx)
        val shareTv = TextView(ctx).apply { text = "Share" }
        val scanTv = TextView(ctx).apply { text = "Scan" }
        val mapTv = TextView(ctx).apply { text = "Map" }
        val searchTv = TextView(ctx).apply { text = "Search" }
        container.addView(shareTv)
        container.addView(scanTv)
        container.addView(mapTv)
        container.addView(searchTv)

        // Start in EN
        KokohoLocale.setLocaleOverride(ctx, "en")
        assertEquals("en", KokohoLocale.localeFlow.value)
        KokohoLocale.translateViewTree(ctx, container)
        assertEquals("Share", shareTv.text.toString())
        assertEquals("Scan", scanTv.text.toString())

        // Switch EN -> ES
        KokohoLocale.setLocaleOverride(ctx, "es")
        assertEquals("es", KokohoLocale.localeFlow.value)
        KokohoLocale.translateViewTree(ctx, container)
        assertEquals("Compartir", shareTv.text.toString())
        assertEquals("Escanear", scanTv.text.toString())
        assertEquals("Mapa", mapTv.text.toString())
        assertEquals("Buscar", searchTv.text.toString())

        // Switch ES -> EN: EVERY view deterministically restores to English (zero stuck "Compartir")
        KokohoLocale.setLocaleOverride(ctx, "en")
        assertEquals("en", KokohoLocale.localeFlow.value)
        KokohoLocale.translateViewTree(ctx, container)
        assertEquals("Share", shareTv.text.toString())
        assertEquals("Scan", scanTv.text.toString())
        assertEquals("Map", mapTv.text.toString())
        assertEquals("Search", searchTv.text.toString())

        // Verify live KokohoViews reacts via KokohoLocale.localeFlow
        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val binding = ActivityMainBinding.inflate(act.layoutInflater)
        act.setContentView(binding.root)
        val views = KokohoViews(act, binding, onSwitchPanes = {}, onFilterChanged = {})
        try {
            KokohoLocale.setLocaleOverride(act, "es")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Compartir", views.shareToggleButton.text.toString())
            assertEquals("Mapa", views.tabButton(KokohoViews.Tab.MAP)?.text?.toString())
            assertEquals("Buscar", views.tabButton(KokohoViews.Tab.SEARCH)?.text?.toString())

            KokohoLocale.setLocaleOverride(act, "en")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Share", views.shareToggleButton.text.toString())
            assertEquals("Map", views.tabButton(KokohoViews.Tab.MAP)?.text?.toString())
            assertEquals("Search", views.tabButton(KokohoViews.Tab.SEARCH)?.text?.toString())
        } finally {
            views.destroy()
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun settingsActivityWakelockSubtitleMatchesPersistedScreenModeOnCreateAndResume() {
        Prefs.setScreenMode(ctx, Prefs.ScreenMode.ALWAYS_ON)
        val ctrl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val act = ctrl.get()
        try {
            val subView = act.screenAwakeSubView
            assertNotNull("Keep Screen Awake subtitle view must be bound", subView)
            assertEquals(
                SettingsActivity.screenModeSubtitle(act, Prefs.ScreenMode.ALWAYS_ON),
                subView!!.text.toString()
            )
            assertTrue(subView.text.toString().startsWith("Always awake."))

            // Change persisted ScreenMode while paused, then resume -> subtitle must refresh
            ctrl.pause()
            Prefs.setScreenMode(act, Prefs.ScreenMode.NORMAL)
            ctrl.resume()
            assertEquals(
                SettingsActivity.screenModeSubtitle(act, Prefs.ScreenMode.NORMAL),
                subView.text.toString()
            )
            assertTrue(subView.text.toString().startsWith("Normal system timeout."))
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    private class FakeMapEngine(context: Context) : MapEngine {
        override val provider = MapEngine.Provider.OPENFREEMAP
        override val view: View = View(context)
        override val credit = "test"
        override val labelFont = listOf("Noto Sans Regular")
        override var styleLoaded: Boolean = true
        val dataBySource = LinkedHashMap<String, String>()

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
        override fun addImage(id: String, bitmap: Bitmap) {}
        override fun addSource(id: String) { dataBySource[id] = "" }
        override fun setData(source: String, geoJson: String) { dataBySource[source] = geoJson }
        override fun addLayer(json: JSONObject) {}
        override fun setPaint(layer: String, name: String, value: String) {}
        override val camera get() = MapEngine.Camera(32.2226, -110.9747, 15.0, 0.0, 0.0)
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
    fun t2ConsumerDroneHiddenInAttentiveAndCasualShownInParanoidAndNeverLabeledTactical() {
        val now = 1_796_250_000_000L
        val consumerDrone = EvaluatedThreat(
            uuid = "dji-consumer-t2",
            trackUuid = "dji-consumer-t2",
            agency = KokohoAgency.DRONE,
            label = "Consumer Drone · DJI Aircraft",
            posture = PostureColor.YELLOW,
            overallConfidence = 85,
            classificationConfidence = 85,
            spatialConfidence = 90,
            estimatedDistanceM = 300,
            uncertaintyRadiusM = 20,
            bearingDeg = 45,
            closingVelocityMps = 4.0,
            recurrenceSummary = "Airborne at 120 ft AGL",
            evidenceSources = listOf(
                EvidenceBadge("REMOTE_ID_UAS", "uas:mac:60:60:1F:AA:BB:CC", "DJI Aircraft", 0.9, now),
                EvidenceBadge("REMOTE_ID_OP", "uas:op:32.22100,-110.97300", "Pilot GPS", 0.8, now)
            ),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            isApproximatedPosition = false,
            isPinpointed = true,
            isDrone = true,
            altitudeFtAgl = 120,
            operatorLat = 32.2210,
            operatorLon = -110.9730,
            whatCode = "DRONE",
            spatialResolution = SpatialResolution.PINPOINT,
            threatLevel = CautionPolicy.THREAT_LOW
        )

        // Never labeled "Tactical Drone" when threatLevel <= 2
        assertEquals("Consumer Drone", KokohoPostureEngine.defaultDroneLabelForThreatLevel(2))
        val fallbackCard = KokohoPostureEngine.buildFallbackDerivedCard(ctx, consumerDrone)
        assertFalse(
            "T2 Consumer Drone must never be labeled Tactical Drone",
            fallbackCard.whatResolution.equals("Tactical Drone", ignoreCase = true)
        )

        val snap = PostureSnapshot(
            color = PostureColor.GREEN,
            headline = "No threats detected",
            subheadline = "",
            distanceAndBearingText = "",
            bottomConfidenceText = "",
            primaryThreat = null,
            activeThreats = listOf(consumerDrone),
            monitorGroups = emptyList(),
            mapThreats = listOf(consumerDrone),
            enabledScopeText = "All",
            evaluatedAtMs = now
        )

        val ctrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val act = ctrl.get()
        val engine = FakeMapEngine(act)
        val rfMap = RfMap(act, engine)
        try {
            // Attentive: hidden on map & monitor
            Prefs.setCautionLevel(act, Prefs.FlightCautionLevel.ATTENTIVE)
            assertFalse(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = false))
            assertFalse(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = true))
            rfMap.drawLive(emptyList(), precomputedSnap = snap)
            assertEquals(0, JSONObject(engine.dataBySource["rf-drones"]!!).getJSONArray("features").length())

            // Casual: hidden on map & monitor
            Prefs.setCautionLevel(act, Prefs.FlightCautionLevel.CASUAL)
            assertFalse(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = false))
            assertFalse(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = true))
            rfMap.drawLive(emptyList(), precomputedSnap = snap)
            assertEquals(0, JSONObject(engine.dataBySource["rf-drones"]!!).getJSONArray("features").length())

            // Paranoid: shown on map with pilot marker + tether!
            Prefs.setCautionLevel(act, Prefs.FlightCautionLevel.PARANOID)
            assertTrue(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = false))
            assertTrue(KokohoPostureEngine.isDroneAllowedByCautionPolicy(act, consumerDrone, forAlert = true))
            rfMap.drawLive(emptyList(), precomputedSnap = snap)
            assertEquals(1, JSONObject(engine.dataBySource["rf-drones"]!!).getJSONArray("features").length())
            assertEquals(1, JSONObject(engine.dataBySource["rf-drone-ops"]!!).getJSONArray("features").length())
            assertEquals(1, JSONObject(engine.dataBySource["rf-drone-lines"]!!).getJSONArray("features").length())
        } finally {
            rfMap.destroy()
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun uasOpPilotCoordinatesAreNotStrippedAsEphemeralAndParseCleanly() {
        val opFacet = "uas:op:32.22150,-110.97320"
        assertFalse(
            "uas:op:<lat>,<lon> must NEVER be stripped as ephemeral telemetry in Android",
            KokohoSightingsStore.isEphemeralTelemetryFacet(opFacet)
        )
        assertTrue(KokohoSightingsStore.isEphemeralTelemetryFacet("uas:alt_ft_agl:120"))

        val parsed = KokohoPostureEngine.extractDroneTelemetryFromFacets(
            listOf("uas:mac:60:60:1F:11:22:33", opFacet, "uas:alt_ft_agl:150")
        )
        assertTrue(parsed.isDroneFacet)
        assertEquals(32.22150, parsed.operatorLat ?: Double.NaN, 1e-5)
        assertEquals(-110.97320, parsed.operatorLon ?: Double.NaN, 1e-5)
        assertEquals(150, parsed.altFtAgl)
    }

    @Test
    fun inlineCautionCyclingBubbleCyclesCasualAttentiveParanoidAndUpdatesHubMinThreat() {
        Prefs.setCautionLevel(ctx, Prefs.FlightCautionLevel.CASUAL)
        val pill = TextView(ctx)
        val observed = mutableListOf<Prefs.FlightCautionLevel>()
        MapFragment.bindInlineCautionPill(ctx, pill) { observed += it }

        assertEquals("Casual", pill.text.toString())
        assertEquals(3, KokohoHubClient.minThreatForCurrentCaution(ctx))

        // Tap 1: Casual -> Attentive
        pill.performClick()
        assertEquals(Prefs.FlightCautionLevel.ATTENTIVE, Prefs.cautionLevel(ctx))
        assertEquals("Attentive", pill.text.toString())
        assertEquals(3, KokohoHubClient.minThreatForCurrentCaution(ctx))

        // Tap 2: Attentive -> Paranoid
        pill.performClick()
        assertEquals(Prefs.FlightCautionLevel.PARANOID, Prefs.cautionLevel(ctx))
        assertEquals("Paranoid", pill.text.toString())
        assertEquals(2, KokohoHubClient.minThreatForCurrentCaution(ctx))

        // Tap 3: Paranoid -> Casual
        pill.performClick()
        assertEquals(Prefs.FlightCautionLevel.CASUAL, Prefs.cautionLevel(ctx))
        assertEquals("Casual", pill.text.toString())
        assertEquals(3, KokohoHubClient.minThreatForCurrentCaution(ctx))

        assertEquals(
            listOf(
                Prefs.FlightCautionLevel.ATTENTIVE,
                Prefs.FlightCautionLevel.PARANOID,
                Prefs.FlightCautionLevel.CASUAL
            ),
            observed
        )
    }

    @Test
    fun randomStaticBleMacBlockedFromRadioKitAndZebraZd421Suppressed() {
        assertTrue(KokohoSignatures.isRandomStaticBleMac("FC:81:DF:4F:D7:CF"))
        assertFalse(KokohoSignatures.isRandomStaticBleMac("00:1F:92:11:22:33"))

        val fakeRadioAdvert = Advert(
            mac = "FC:81:DF:4F:D7:CF",
            name = null,
            rssi = -65,
            source = Advert.Source.BLE,
            manufacturerData = mapOf(0x04EC to byteArrayOf(0x01, 0x02, 0x03)),
            serviceUuids = listOf(UUID.fromString("0000FD8E-0000-1000-8000-00805F9B34FB"))
        )
        assertNull(
            "Random static BLE MAC FC:81:DF:4F:D7:CF must NEVER classify as MOTOROLA_RADIO",
            KokohoSignatures.classifyBleTacticalPayload(fakeRadioAdvert)
        )

        assertTrue(KokohoSignatures.isDesktopOrRetailZebraPrinter("ZEBRA ZD421", "Zebra Technologies"))
        assertFalse(KokohoSignatures.isZebraCitationPrinter("88:BC:AC:11:22:33", "ZEBRA ZD421", "Zebra Technologies"))
        val zd421Advert = Advert(
            mac = "88:BC:AC:11:22:33",
            name = "ZEBRA ZD421",
            rssi = -60,
            source = Advert.Source.BLE,
            serviceUuids = listOf(UUID.fromString("0000FE79-0000-1000-8000-00805F9B34FB"))
        )
        assertNull(
            "Desktop ZEBRA ZD421 must NOT classify as a patrol citation printer",
            KokohoSignatures.classifyBleTacticalPayload(zd421Advert)
        )
    }
}
