package org.tucsoncommunity.kokoho.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.core.view.MenuProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.tucsoncommunity.kokoho.data.AppDatabase
import org.tucsoncommunity.kokoho.data.TripDeviceEntity
import org.tucsoncommunity.kokoho.data.TripEntity
import org.tucsoncommunity.kokoho.databinding.ActivityMapBinding
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.nav.NavCamera
import org.tucsoncommunity.kokoho.nav.NavSearchActivity
import org.tucsoncommunity.kokoho.nav.Navigator
import org.tucsoncommunity.kokoho.nav.Place
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.service.TripRecorder
import org.tucsoncommunity.kokoho.util.Exporter
import org.tucsoncommunity.kokoho.util.Permissions
import org.tucsoncommunity.kokoho.util.Prefs
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The map of a scan, on the chosen [MapEngine] - OpenFreeMap or Mapbox ([RfMap] draws it). Live mode
 * shows your position, the trace being recorded and everything detected around you; trip mode
 * shows a saved trace. Devices are drawn where YOUR phone was when their signal was strongest -
 * an approximation - unless pinpointed.
 *
 * The map button turns it: north up -> heading up -> 3D driving view (a real 3D camera that
 * follows your heading, your arrow low on the screen, closer in town and further ahead at speed).
 *
 * Shown full screen by [MapActivity] (a saved trace, a place to look at, a notification) and
 * embedded in the main screen's Map view, where the main screen's filter chips drive it and
 * its menu items are in the main screen's menu.
 *
 * Network use: the map (OpenFreeMap, or Mapbox when chosen in Settings), cached by the map engine.
 */
class MapFragment : Fragment() {

    companion object {
        /** Heading up turns the map only above this speed (~5 km/h): stopped, GPS bearing is noise. */
        const val HEADING_MIN_SPEED_MS = 1.4f
        const val EXTRA_TRIP_ID = "trip_id"
        /** Open the map centred here (e.g. a cell tower), without following your position. */
        const val EXTRA_CENTER_LAT = "center_lat"
        const val EXTRA_CENTER_LON = "center_lon"
        /** Turn the cell tower layer on. */
        const val EXTRA_SHOW_TOWERS = "show_towers"
        /**
         * An aircraft's ICAO address (hex): the map opens on where it is now when the ADS-B feed still
         * has it, else on [EXTRA_CENTER_LAT] / [EXTRA_CENTER_LON] (its last known position), with its details.
         */
        const val EXTRA_AIRCRAFT = "aircraft"
        /** A Waze report's id: the map opens on it ([EXTRA_CENTER_LAT] / [EXTRA_CENTER_LON]) with its details while it's current. */
        const val EXTRA_WAZE = "waze"
        /** Open the map on a place to get directions to: plans the routes to it at once. */
        const val EXTRA_NAV_NAME = "nav_name"
        const val EXTRA_NAV_ADDRESS = "nav_address"
        const val EXTRA_NAV_LAT = "nav_lat"
        const val EXTRA_NAV_LON = "nav_lon"
        /** Inside the main screen (its chips drive the filter; the menu is a button on the map). */
        const val ARG_EMBEDDED = "embedded"
        /**
         * The last real heading, shared by every map (like [MapGps]): a map opened while stopped or crawling
         * turns the same way as the one before it, not north until you drive off.
         */
        @Volatile private var heldBearing: Float? = null
        /** A failed camera download stays in the status line this long (the retry runs after a minute). */
        private const val CAMERA_FAIL_SHOWN_MS = 90_000L
        /** [MapStart]'s levels are the classic raster map's: the vector map's are this much lower. */
        private const val ZOOM_SHIFT = MapStart.VECTOR_SHIFT
        /** A map screen opening carries on from the other one's view if it was on screen this recently; older, it starts on where you are. */
        private const val SHARED_VIEW_MS = 30 * 60_000L
        /** 3D: your arrow this far down the map (navigation apps: about 70 %), so you see more road ahead. */
        internal const val ARROW_HEIGHT = 0.72

        fun create(args: Bundle) = MapFragment().apply { arguments = args }

        /**
         * 3D camera zoom from speed: close street level in town, wider on fast roads so the next
         * kilometre stays on screen (vector zoom levels: 17 up to 30 km/h, 15.4 from 110 km/h).
         */
        internal fun zoomFor(kmh: Float, base: Double = Prefs.MAP_ZOOM_WAZE): Double = when {
            kmh <= 30f -> base
            kmh >= 110f -> base - 1.6
            else -> base - (kmh - 30f) / 80f * 1.6
        }

        /** The shortest re-center delay: after panning or zooming, the map follows you again once this long (Settings > Map: longer) has passed without a touch. */
        const val RECENTER_AFTER_MS = 10_000L

        /**
         * Whether the live map should take you back to your position now: the setting is on, it is not following you, nobody is
         * looking at a place's card, you are driving (guided, or moving at walking pace or faster) and the map has been left alone
         * for [afterMs]. Parked and browsing, it stays where you put it.
         */
        internal fun shouldRecenter(enabled: Boolean, following: Boolean, live: Boolean, guiding: Boolean, speedMs: Float,
                                    placeCardOpen: Boolean, idleMs: Long, afterMs: Long = RECENTER_AFTER_MS): Boolean =
            enabled && live && !following && !placeCardOpen && idleMs >= afterMs && (guiding || speedMs >= HEADING_MIN_SPEED_MS)

        /** The flat views (north up / heading up) sit this much wider than the 3D view at the same default. */
        internal const val FLAT_ZOOM_OFFSET = 0.5

        /** 3D tilt from speed: 50° in town (junctions readable), up to 60° on fast roads (further down the road). */
        internal fun tiltFor(kmh: Float, base: Double = Prefs.MAP_TILT_DEFAULT): Double = when {
            kmh <= 30f -> base
            kmh >= 110f -> (base + 10.0).coerceAtMost(MAX_TILT)
            else -> (base + (kmh - 30f) / 80f * 10.0).coerceAtMost(MAX_TILT)
        }

        /** The most the map engines tilt (MapLibre's limit). */
        internal const val MAX_TILT = 60.0

        /** Top padding (px) that puts the camera's focus - your arrow - [ARROW_HEIGHT] of the way down a [height] px map. */
        internal fun topPaddingFor(height: Int): Double = height * (2 * ARROW_HEIGHT - 1)
    }

    private var _binding: ActivityMapBinding? = null
    private val binding get() = _binding!!
    private val act get() = requireActivity() as androidx.appcompat.app.AppCompatActivity
    private val args get() = arguments ?: Bundle.EMPTY
    private val embedded get() = args.getBoolean(ARG_EMBEDDED, false)
    /**
     * Still on screen: delayed redraws / downloads and GPS callbacks can arrive after the map was
     * closed or the main screen's Map view turned off, and must then do nothing.
     */
    private val alive get() = _binding != null && isAdded && activity != null
    private var tripId: Long? = null
    private var trip: TripEntity? = null
    /** Which devices the map shows (live: every filter; a saved trace: those that work on saved devices). */
    private var filter = DeviceFilter.ALL
    private val filterChips = HashMap<DeviceFilter, com.google.android.material.chip.Chip>()
    private var centeredOnce = false
    /** The trace whose recording banner was hidden with its X. */
    private var recBannerHiddenFor: Long? = null
    /** The camera / CCTV download lines were hidden with the banner's X: they stay hidden until the map opens again. */
    private var downloadsHidden = false
    /** A camera / CCTV download line is on the banner now (its X hides those first). */
    private var downloadShown = false
    /** The live map opened on a world view because nothing was known about where you are: zoom in with the first fix. */
    private var startedOnWorld = false
    /** The map keeps your position centred until you pan it yourself. */
    private var following = false
    /** 3D: you pinched - your zoom until the follow button. */
    private var userZoom = false
    /** The [MapScreens] write this map has shown (its view; its place card): a newer one is picked up on resume. */
    private var viewSeen = -1
    private var cardSeen = -1

    private var engine: MapEngine? = null
    private var nav: MapNav? = null
    private var navArgsHandled = false
    private var alertCards: AlertCardController? = null
    private var stopAlertCards: (() -> Unit)? = null
    private var stopLiveRead: (() -> Unit)? = null
    private var rf: RfMap? = null
    private var airborneOverlayView: Airborne3dOverlayView? = null
    private val map: MapEngine? get() = rf?.map
    private var lastFix: Location? = null
    private var smoothKmh = -1f
    private var stopObservingBulk: (() -> Unit)? = null
    private var stopTrustStateListener: (() -> Unit)? = null
    private var stopThemeListener: (() -> Unit)? = null
    private var syncMilPillState: (() -> Unit)? = null
    private var syncModeCapsuleUi: (() -> Unit)? = null
    private var appliedStyleSig: String = ""
    private val dateFmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

    // Contextual map selection & bottom footer popup state
    private var currentSelection: RfMap.MapSelection? = null
    private var selectionSubmenuOpen: Boolean = false
    private var selectionCard: android.widget.LinearLayout? = null
    private var pendingWizardPhotoCb: ((String) -> Unit)? = null

    private val wizardPhotoLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null && alive) {
            WitnessPhotoCodec.encodePreservingZoomDetail(act, uri)?.let { dataUrl ->
                pendingWizardPhotoCb?.invoke(dataUrl)
            }
        }
        pendingWizardPhotoCb = null
    }

    /** Where to? The search screen's answer: a destination (plan the routes) or a stop on the way. */
    private val searchLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != android.app.Activity.RESULT_OK || !alive) return@registerForActivityResult
        val place = NavSearchActivity.placeOf(r.data) ?: return@registerForActivityResult
        when (r.data?.getStringExtra(NavSearchActivity.EXTRA_MODE)) {
            NavSearchActivity.MODE_STOP -> Navigator.addStop(act, place)
            // The pane on the main screen stays where it is: the card and routes open in it, and only a tap on
            // the guidance banner or arrival time goes to the full screen map.
            else -> nav?.showPlace(place, plan = true)
        }
    }

    private val navHost = object : MapNav.Host {
        override fun navLookAtRoute() {
            if (following) { following = false; applyMode(animate = false); styleFollowButton() }
        }

        override fun navGuidingChanged(on: Boolean) {
            if (!alive) return
            binding.root.keepScreenOn = on && Prefs.navKeepScreenOn(act)
            // The Record / Traces bar gives way to the arrival bar while you are being guided.
            // In the small pane the round buttons stay while guiding: they sit just above the arrival bar.
            if (!embedded) { binding.controls.visibility = if (on || immersive) View.GONE else View.VISIBLE; layoutBottomInset() }
            if (on) { following = true; userZoom = false; applyMode(animate = true); styleFollowButton() }
            else { lastZoomTarget = 0.0; applyMode(animate = true) } // the zoom for a turn goes with the guidance
            renderLive()
        }

        override fun navCheckStyle() {
            if (alive && rf != null && rf?.isDark != darkTiles()) loadStyle()
        }

        override fun navSearch(mode: String) = searchLauncher.launch(NavSearchActivity.intent(act, mode))

        override fun navOpenFull(place: Place?) = openFullMap(place)

        override fun navPanelsChanged() { if (alive) { renderLive(); fitSideButtonsSoon(); layoutBottomInset() } }
    }

    /** The map on its own screen, on [place] to plan a route to when given (else on the route being followed). */
    private fun openFullMap(place: Place?) {
        startActivity(fullMapIntent().apply {
            if (place != null) {
                putExtra(EXTRA_NAV_NAME, place.name); putExtra(EXTRA_NAV_ADDRESS, place.address)
                putExtra(EXTRA_NAV_LAT, place.lat); putExtra(EXTRA_NAV_LON, place.lon)
            }
        })
    }

    /** The map on its own screen, looking where this one looks (see [MapScreens], written as this one pauses). */
    private fun fullMapIntent() = Intent(act, MapActivity::class.java)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = ActivityMapBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        tripId = args.getLong(EXTRA_TRIP_ID, -1).takeIf { it > 0 }
        if (!embedded) act.title = if (tripId == null) "Scan map" else "Recorded trace"

        // Full screen, edge-to-edge: keep the bottom-most panel above the navigation bar.
        if (!embedded) {
            basePad = listOf(binding.navCard, binding.navBar, binding.mapFilterScroll, binding.controls).map { it.paddingBottom }
            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                bottomInset = bars.bottom
                layoutBottomInset()
                binding.statusBox.translationY = bars.top.toFloat()
                insets
            }
        }

        if (args.getBoolean(EXTRA_SHOW_TOWERS, false)) Prefs.setShowCellTowers(act, true)
        setupFilterChips()
        styleFollowButton()
        // Outlined "Traces" in the theme highlight (the stock dark teal was unreadable on dark themes).
        ChipStyle.accent(act).first.let { accent ->
            binding.tracesButton.setTextColor(accent)
            binding.tracesButton.strokeColor = android.content.res.ColorStateList.valueOf(accent)
        }
        // Long-press names an icon-only button; the ones whose meaning changes update it with their description.
        for (v in listOf(binding.searchButton, binding.fullscreenButton, binding.mapSettingsButton,
            binding.themeButton, binding.orientationButton, binding.centerButton,
            binding.buildings3dButton)) v.tooltipText = v.contentDescription
        binding.centerButton.setOnClickListener { if (tripId == null) setFollow(true) else centerOnMe() }
        binding.tracesButton.setOnClickListener { startActivity(Intent(act, TripsActivity::class.java)) }
        setupMapControlStack()
        setupThemeButton()
        setupSettingsButton()
        setupOrientationButton()
        setupBuildings3dButton()
        setupMenu()
        setupMapTimeWindowPills()
        setupSelectionFooter()
        hideLegacyMapChrome()
        binding.bottomPanel.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) fitSideButtonsSoon()
        }
        // The scale and the map credit sit just under the status banner, or at the very top when there is none.
        binding.statusBox.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) {
                placeScaleBar()
                if (embedded) fitSideButtonsSoon()
            }
        }
        binding.root.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob -> if (r - l != or - ol || bt - t != ob - ot) { placeScaleBar(); fitSideButtonsSoon() } }

        createEngine(savedInstanceState, null)
        if (tripId == null) {
            nav = null // Navigation features removed in v1.3.0
            if (!embedded) {
                val cards = AlertCardController(act, binding, { lastFix ?: knownFix() }) { lat, lon ->
                    if (following) setFollow(false, quiet = true)
                    navHost.navLookAtRoute()
                    rf?.map?.easeTo(lat, lon, ms = 500)
                }
                alertCards = cards
                stopAlertCards = AlertCards.addListener { cards.show(it) }
                AlertCards.latest?.takeIf { System.currentTimeMillis() - it.atMs < 6_000L }?.let { cards.show(it) }
            }
            if (!embedded) {
                val live = LiveReadCard(binding.liveRead)
                stopLiveRead = LiveRead.addListener { live.show(it) }
            }
        }
        binding.map.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyMode(animate = false)
        }

        if (tripId == null) {
            org.tucsoncommunity.kokoho.posture.KokohoDirectory.preloadAsync(act)
            org.tucsoncommunity.kokoho.posture.KokohoEntityLedger.preloadAsync(act)
            observeBulk()
            binding.recordButton.setOnClickListener { toggleRecording() }
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    val stopWaze = org.tucsoncommunity.kokoho.online.WazePolice.addListener {
                        activity?.runOnUiThread { if (alive && viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) renderLive() }
                    }
                    try {
                        while (isActive) {
                            renderLive()
                            rf?.safe("static") { rf?.maybeRedrawStatic() }
                            delay(3_000)
                        }
                    } finally {
                        stopWaze()
                    }
                }
            }
        } else {
            binding.recordButton.visibility = View.GONE
        }
        if (embedded) compactControls()
        hideLegacyMapChrome()
        binding.statusDismiss.setOnClickListener {
            // A download line goes first; the recording banner with the next tap.
            if (downloadShown) downloadsHidden = true else recBannerHiddenFor = TripRecorder.activeTripId
            renderLive()
        }
    }

    /** The main screen's filter chip, for the embedded map. */
    fun setFilter(f: DeviceFilter) {
        if (f == filter || _binding == null) { filter = f; rf?.filter = f; return }
        filter = f
        rf?.filter = f
        if (tripId != null) loadTrip() else renderLive()
        rf?.maybeRedrawStatic(force = true)
    }

    // ---- The map -----------------------------------------------------------------------------------

    /** The map engine chosen in Settings > Map; [restore] is where the one it replaces was looking. */
    private fun createEngine(state: Bundle?, restore: MapEngine.Camera?) {
        // The map's start-up is marked on disk until it has drawn: if the app dies in it, the next launch leaves the map off.
        safetyArmed = true
        MapSafety.arm(act, MapEngine.chosen(act))
        try {
            val e = MapEngine.create(act)
            engine = e
            markerKey = "" // the new engine has not been given the marker yet
            binding.map.addView(e.view, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (airborneOverlayView == null) {
                airborneOverlayView = Airborne3dOverlayView(act).also { overlay ->
                    binding.map.addView(
                        overlay,
                        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    )
                }
            } else {
                airborneOverlayView?.bringToFront()
            }
            binding.osmCredit.text = e.credit
            e.onCreate(state)
            e.whenReady { if (alive && engine === e) onMapReady(e, restore) }
        } catch (t: Throwable) {
            // A native library that will not load, a graphics context that cannot be made: an error that can be caught
            // is told, not crashed on (and the saved view stops asking for the map).
            android.util.Log.w("MapFragment", "the map could not start", t)
            engine = null
            safetyArmed = false
            MapSafety.disarm(act)
            if (embedded) Prefs.viewPanes(act).let { if ("map" in it) Prefs.setViewPanes(act, it - "map") }
            binding.statusText.text = "The map can't start on this phone (${t.javaClass.simpleName}). Everything else works."
            binding.statusText.visibility = View.VISIBLE
        }
    }

    private var safetyArmed = false

    /** The map has been up for a few seconds: its start-up did not take the app down. */
    private fun mapWorked() {
        if (!safetyArmed) return
        safetyArmed = false
        MapSafety.worked(act)
    }

    /** Back from Settings with the other map provider chosen: the map changes in place, looking at the same spot. */
    private fun swapEngineIfChanged() {
        val old = engine ?: return
        if (old.provider == MapEngine.chosen(act)) return
        val cam = old.camera.takeIf { rf != null }
        rf = null
        runCatching { old.onPause() }; runCatching { old.onStop() }; runCatching { old.onDestroy() }
        binding.map.removeView(old.view)
        createEngine(null, cam)
        engine?.apply { onStart(); onResume() }
    }

    private fun onMapReady(m: MapEngine, restore: MapEngine.Camera?) {
        // The graphics crash comes the moment the map's surface is made, long before this: a few seconds on, the
        // start-up is over. (Waiting for the camera to go idle is not enough: it never does while guiding.)
        binding.root.postDelayed({ if (alive && engine === m) mapWorked() }, MapSafety.SETTLE_MS)
        val r = RfMap(act, m).also { rf = it }
        r.filter = filter
        r.tripMode = tripId != null
        r.attachAirborneOverlay(if (tripId == null) airborneOverlayView else null)
        r.onStaticChanged = { if (alive) { renderLive(); refreshServiceLocation() } }
        m.setMinZoom(2.0)
        // Two fingers in 3D: a pinch is your zoom now (until the follow button).
        m.onUserGesture = { touchedAt = android.os.SystemClock.elapsedRealtime(); if (following) userZoom = true }
        m.onFollowDismissed = { touchedAt = android.os.SystemClock.elapsedRealtime(); if (alive && following) { following = false; styleFollowButton() } }
        var lastScaleZoom = Double.NaN
        var lastScaleLat = Double.NaN
        var lastScaleTiltAbove5: Boolean? = null
        m.onCameraMove = {
            val cam = m.camera
            val tiltAbove5 = cam.tilt > 5.0
            if (lastScaleTiltAbove5 != tiltAbove5 ||
                !lastScaleZoom.isFinite() ||
                kotlin.math.abs(cam.zoom - lastScaleZoom) >= 0.025 ||
                kotlin.math.abs(cam.lat - lastScaleLat) >= 0.008
            ) {
                lastScaleTiltAbove5 = tiltAbove5
                lastScaleZoom = cam.zoom
                lastScaleLat = cam.lat
                updateScale()
            }
            updateCompassButton()
            r.syncAirbornePitchState(lastFollowPad ?: 0.0)
        }
        var lastIdleZoom = m.camera.zoom
        var lastIdleLat = m.camera.lat
        var lastIdleLon = m.camera.lon
        var lastPanSyncAtMs = 0L
        m.onIdle = {
            r.safe("static") {
                r.maybeRedrawStatic()
                updateScale()
                updateCompassButton()
                r.syncAirbornePitchState(lastFollowPad ?: 0.0)
                val curZoom = m.camera.zoom
                val curLat = m.camera.lat
                val curLon = m.camera.lon
                val zoomMoved = kotlin.math.abs(curZoom - lastIdleZoom) >= 0.35
                val panMoved = kotlin.math.abs(curLat - lastIdleLat) >= 0.025 ||
                    kotlin.math.abs(curLon - lastIdleLon) >= 0.025
                if (tripId == null) {
                    if (zoomMoved) {
                        lastIdleZoom = curZoom
                        renderLive()
                    }
                    if (panMoved) {
                        lastIdleLat = curLat
                        lastIdleLon = curLon
                        val nowIdle = System.currentTimeMillis()
                        if (nowIdle - lastPanSyncAtMs >= 25_000L) {
                            lastPanSyncAtMs = nowIdle
                            val activeWin = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act)
                            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = activeWin.windowMs) { tracks ->
                                if (alive && tracks.isNotEmpty()) renderLive()
                            }
                        }
                    }
                }
            }
        }
        m.onClick = { x, y -> r.safe("tap") { r.onTap(x, y, myPosition()) } }
        if (tripId == null) {
            r.onSelectTarget = { sel ->
                if (alive) selectOnMap(sel, openSubmenu = false)
            }
            r.onTapEmpty = {
                if (alive) {
                    if (selectionSubmenuOpen) {
                        selectionSubmenuOpen = false
                        renderSelectionFooter()
                    } else if (currentSelection != null) {
                        selectOnMap(null)
                    }
                }
            }
            m.onLongClick = { lat, lon ->
                r.safe("long press") {
                    if (alive) {
                        selectOnMap(RfMap.MapSelection.DroppedPoint(lat, lon), openSubmenu = false)
                    }
                }
            }
        }
        if (restore != null) { m.jumpTo(restore.lat, restore.lon, restore.zoom); centeredOnce = true }
        else placeCameraAtStart(m)
        placeScaleBar()
        loadStyle()
    }

    private fun systemDark() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** Resolves dark vs light vector style from System (default), Day/Night solar, Light, or Dark mode. */
    private fun darkTiles(): Boolean = Prefs.resolveEffectiveDark(act)

    private fun currentStyleSig(): String = "${darkTiles()}|${Prefs.mapSatellite(act)}"

    private fun loadStyle() {
        val r = rf ?: return
        val dark = darkTiles()
        val sat = Prefs.mapSatellite(act)
        appliedStyleSig = "$dark|$sat"
        styleThemeButton()
        syncModeCapsuleUi?.invoke()
        val darkCredit = dark || sat
        binding.osmCredit.setBackgroundColor(if (darkCredit) 0x40000000 else 0x99FFFFFF.toInt())
        binding.osmCredit.setTextColor(if (darkCredit) 0xFFDDDDDD.toInt() else 0xFF333333.toInt())
        r.loadStyle(dark) {
            if (!alive) return@loadStyle
            updateCompassButton()
            styleBuildings3dButton()
            r.safe("location") { startLocation() }
            if (tripId != null) {
                loadTrip()
            } else {
                needsImmediateCachedRender = true
                renderLive()
                r.drawSelection(currentSelection)
                pendingFocusTarget?.let { (uuid, hLat, hLon) ->
                    pendingFocusTarget = null
                    focusDetectionOnMap(uuid, hLat, hLon)
                }
                val activeWin = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act)
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = activeWin.windowMs) {
                    if (alive) renderLive()
                }
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(act) {
                    if (alive) renderLive()
                }
            }
            r.safe("static") { r.maybeRedrawStatic(force = true) }
            r.safe("nav") { nav?.redraw() }
            // Opened from a search on the main screen's map: the routes to that place.
            // (Not again after a rotation once you are being guided: that would plan a second route over the first.)
            if (!navArgsHandled && args.containsKey(EXTRA_NAV_LAT) && !Navigator.active) {
                navArgsHandled = true
                nav?.showPlace(Place(args.getString(EXTRA_NAV_NAME).orEmpty(), args.getString(EXTRA_NAV_ADDRESS).orEmpty(),
                    args.getDouble(EXTRA_NAV_LAT), args.getDouble(EXTRA_NAV_LON)), plan = true)
            }
        }
    }

    /**
     * Where the map first looks: a place it was opened on (an aircraft, a Waze report, a tower), else
     * where you are or were (never open sea at street zoom), else a world view.
     */
    private fun placeCameraAtStart(m: MapEngine) {
        val planeHex = args.getString(EXTRA_AIRCRAFT)
        val wazeId = args.getString(EXTRA_WAZE)
        val focusPlane = planeHex?.let { org.tucsoncommunity.kokoho.online.PoliceAircraft.current(it) }
        val focusWaze = wazeId?.let { org.tucsoncommunity.kokoho.online.WazePolice.current(it) }
        val focus = focusPlane?.let { it.plane.lat to it.plane.lon }
            ?: focusWaze?.let { it.report.lat to it.report.lon }
            ?: if (args.containsKey(EXTRA_CENTER_LAT)) args.getDouble(EXTRA_CENTER_LAT) to args.getDouble(EXTRA_CENTER_LON) else null
        if (focus != null) {
            // Aircraft: room around it to see where it's going.
            m.jumpTo(focus.first, focus.second, (if (planeHex != null) 12.0 else 15.0) - ZOOM_SHIFT)
            centeredOnce = true
            binding.map.post {
                if (!alive) return@post
                when {
                    focusPlane != null -> rf?.showAircraft(focusPlane, myPosition())
                    focusWaze != null -> MapDialogs.showWaze(act, focusWaze)
                    planeHex != null -> Toast.makeText(act, "No longer in range - this is where it was last seen", Toast.LENGTH_LONG).show()
                    wazeId != null -> Toast.makeText(act, "This Waze report has expired - this is where it was", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        if (tripId != null) return // framed on the trace once it's loaded
        // The other map screen was looked at not long ago (opened full screen from the small map, or back to it):
        // carry on from its view rather than snap north.
        val shared = MapScreens.view?.takeIf { System.currentTimeMillis() - it.at < SHARED_VIEW_MS }
        if (shared != null) {
            viewSeen = MapScreens.version
            lookAsShared(m, shared)
            return
        }
        val knownFix = knownFix()
        val start = MapStart.camera(
            listOf(knownFix?.let { MapStart.Fix(it.latitude, it.longitude, it.time) }),
            Prefs.lastMapCenter(act), MapStart.savedZoom(Prefs.mapDefaultZoom(act) - FLAT_ZOOM_OFFSET), System.currentTimeMillis()
        )
        startedOnWorld = start.zoom <= MapStart.WORLD_ZOOM - ZOOM_SHIFT
        m.jumpTo(start.lat, start.lon, start.zoom)
        if (start.fresh) { centeredOnce = true; lastFix = knownFix }
        // Live map: keep your position centred until you pan away.
        if (Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)) following = true
        styleFollowButton()
    }

    /** A live map, not a trace or a map opened on one thing (an aircraft, a Waze report, a place): its view is the one both map screens share. */
    private fun liveMap() = tripId == null &&
        !args.containsKey(EXTRA_CENTER_LAT) && !args.containsKey(EXTRA_AIRCRAFT) && !args.containsKey(EXTRA_WAZE)

    private fun lookAsShared(m: MapEngine, v: MapScreens.View) {
        m.jumpTo(v.lat, v.lon, v.zoom)
        m.easeTo(bearing = v.bearing, tilt = v.tilt, ms = 0)
        centeredOnce = true
        lastFix = knownFix()
        following = v.following && Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)
        userZoom = following && v.userZoom
        styleFollowButton()
    }

    /** Leaving the screen: the other map screen opens on what this one shows. */
    private fun shareView() {
        if (!liveMap()) return
        val cam = map?.camera ?: return
        if (kotlin.math.abs(cam.lat) < 1e-4 && kotlin.math.abs(cam.lon) < 1e-4) return // it never looked anywhere
        MapScreens.save(MapScreens.View(cam.lat, cam.lon, cam.zoom, cam.bearing, cam.tilt, following, userZoom, System.currentTimeMillis()), nav?.card())
        viewSeen = MapScreens.version; cardSeen = MapScreens.version
    }

    /** Back on screen: what the other map screen showed since (its view, its place card and routes). */
    private fun pickUpShared() {
        if (!liveMap()) return
        if (cardSeen != MapScreens.version) { cardSeen = MapScreens.version; nav?.restore(MapScreens.card) }
        val m = map ?: return // not up yet: it starts on the shared view
        if (viewSeen != MapScreens.version) { viewSeen = MapScreens.version; MapScreens.view?.let { lookAsShared(m, it) } }
    }

    /** Your position (lat, lon) for distances in the details, when known. */
    private fun myPosition(): Pair<Double, Double>? =
        (lastFix ?: ScanForegroundService.lastFix)?.let { it.latitude to it.longitude }

    // ---- Light / dark map -----------------------------------------------------------------------------

    private fun setupThemeButton() {
        binding.themeButton.setOnClickListener {
            val dark = !darkTiles()
            Prefs.setMapDark(act, dark)
            loadStyle()
            Toast.makeText(act, if (dark) "Dark map" else "Light map", Toast.LENGTH_SHORT).show()
        }
        styleThemeButton()
    }

    /**
     * Floating top Map controls:
     *  - Row 1: Rolling time window pills (`30m` | `3h` | `24h` | `1wk` | `1mo` | `∞`)
     *  - Row 2 (immediately below): `Heat` overlay toggle + `Confirmed` | `Unconfirmed` | `All` 3-way filter
     */
    private fun setupMapTimeWindowPills() {
        if (tripId != null) return
        val density = resources.displayMetrics.density
        val padH = (5 * density).toInt()
        val padV = (4 * density).toInt()

        fun capsuleBackground(): android.graphics.drawable.GradientDrawable =
            android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                val darkUi = KokohoJourneyUi.isDarkUi(act)
                setColor(if (darkUi) 0xEB0F1622.toInt() else 0xF0FFFFFF.toInt())
                setStroke((1 * density).toInt(), if (darkUi) 0x5594A3B8 else 0x330F172A)
            }

        fun pillHighlightDrawable(active: Boolean): android.graphics.drawable.GradientDrawable =
            android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                if (active) {
                    val darkUi = KokohoJourneyUi.isDarkUi(act)
                    setColor(if (darkUi) 0xFF3B280C.toInt() else 0xFFF59E0B.toInt())
                    setStroke((1.5f * density).toInt(), if (darkUi) 0xFFF59E0B.toInt() else 0xFFB45309.toInt())
                } else {
                    setColor(0x00000000)
                }
            }

        val bar = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = capsuleBackground()
            elevation = 6f * density
        }

        val buttons = mutableMapOf<org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow, android.widget.TextView>()

        fun pillTextColor(active: Boolean): Int =
            if (active) 0xFFFFFFFF.toInt()
            else if (KokohoJourneyUi.isDarkUi(act)) 0xFFE2E8F0.toInt()
            else 0xFF1E293B.toInt()

        fun stylePills(selected: org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow) {
            bar.background = capsuleBackground()
            for ((win, tv) in buttons) {
                val active = win == selected
                tv.setTextColor(pillTextColor(active))
                tv.background = pillHighlightDrawable(active)
            }
        }

        for (win in org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow.ROLLING_UI_WINDOWS) {
            val pill = android.widget.TextView(act).apply {
                text = win.label
                textSize = 12.5f
                isSingleLine = true
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                val ph = (9.5f * density).toInt()
                val pv = (5 * density).toInt()
                setPadding(ph, pv, ph, pv)
                setOnClickListener {
                    org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapTimeWindow(act, win)
                    stylePills(win)
                    lastEvaluatedMapSnap = null
                    needsImmediateCachedRender = true
                    rf?.onTimeWindowChanged(win)
                    renderLive()
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = win.windowMs) {
                        if (alive) renderLive()
                    }
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(act) {
                        if (alive) renderLive()
                    }
                }
            }
            buttons[win] = pill
            bar.addView(pill, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (bar.childCount > 0) marginStart = (2 * density).toInt()
            })
        }

        stylePills(org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act))

        val scroller = android.widget.HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            val hp = (8 * density).toInt()
            setPadding(hp, 0, hp, 0)
            elevation = 6f * density
            addView(bar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // Secondary compact bar immediately below time window: [Map/Sat | Heat | 3D] + [Confirmed | Unconfirmed | Detections]
        val secondaryRow = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val heatPillWrap = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val hPad = (4 * density).toInt()
            val vPad = (3 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = capsuleBackground()
            elevation = 6f * density
        }

        val satToggleBtn = android.widget.ImageView(act).apply {
            contentDescription = "Toggle vector or satellite map"
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, "Toggle vector or satellite map")
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            val ph = (8 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }

        val heatToggleTv = android.widget.TextView(act).apply {
            text = "Heat"
            textSize = 11.5f
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            contentDescription = "Toggle heatmap overlay"
            val ph = (10 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }

        val bldg3dToggleTv = android.widget.TextView(act).apply {
            text = "3D"
            textSize = 11.5f
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            contentDescription = "Toggle 3D buildings"
            val ph = (9 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }

        var styleLayerTogglesRef: (() -> Unit)? = null

        fun refreshModeCapsuleStyles() {
            val satOn = Prefs.mapSatellite(act)
            val heatOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(act)
            val b3dOn = Prefs.mapBuildings3d(act) && !heatOn
            val darkUi = KokohoJourneyUi.isDarkUi(act)
            heatPillWrap.background = capsuleBackground()
            stylePills(org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act))

            satToggleBtn.isSelected = satOn
            satToggleBtn.background = pillHighlightDrawable(satOn)
            val satIconStroke = when {
                satOn -> 0xFFFFFFFF.toInt()
                darkUi -> 0xFFE2E8F0.toInt()
                else -> 0xFF1E293B.toInt()
            }
            satToggleBtn.setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    act,
                    if (satOn) KokohoJourneyUi.VectorIconKind.MAP_SATELLITE else KokohoJourneyUi.VectorIconKind.MAP_VECTOR,
                    strokeColor = satIconStroke
                )
            )
            val satDesc = if (satOn) "Satellite imagery active (tap for vector map)" else "Switch to satellite imagery"
            satToggleBtn.contentDescription = satDesc
            androidx.appcompat.widget.TooltipCompat.setTooltipText(satToggleBtn, satDesc)

            heatToggleTv.isSelected = heatOn
            heatToggleTv.setTextColor(pillTextColor(heatOn))
            heatToggleTv.background = pillHighlightDrawable(heatOn)

            bldg3dToggleTv.isSelected = b3dOn
            bldg3dToggleTv.isEnabled = !heatOn
            bldg3dToggleTv.alpha = if (heatOn) 0.40f else 1.0f
            bldg3dToggleTv.setTextColor(pillTextColor(b3dOn))
            bldg3dToggleTv.background = pillHighlightDrawable(b3dOn)
            val b3dDesc = when {
                heatOn -> "3D buildings disabled while Heat overlay is on"
                b3dOn -> "3D buildings enabled (tap to hide)"
                else -> "Toggle 3D buildings"
            }
            bldg3dToggleTv.contentDescription = b3dDesc
            androidx.appcompat.widget.TooltipCompat.setTooltipText(bldg3dToggleTv, b3dDesc)
            styleLayerTogglesRef?.invoke()
        }
        syncModeCapsuleUi = ::refreshModeCapsuleStyles

        satToggleBtn.setOnClickListener {
            val next = !Prefs.mapSatellite(act)
            Prefs.setMapSatellite(act, next)
            refreshModeCapsuleStyles()
            loadStyle()
        }

        heatToggleTv.setOnClickListener {
            val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(act)
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapHeatOverlayEnabled(act, next)
            refreshModeCapsuleStyles()
            map?.setBuildings3d(Prefs.mapBuildings3d(act) && !next)
            styleBuildings3dButton()
            needsImmediateCachedRender = true
            renderLive()
        }

        bldg3dToggleTv.setOnClickListener {
            val heatOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(act)
            if (heatOn) return@setOnClickListener
            val next = !Prefs.mapBuildings3d(act)
            Prefs.setMapBuildings3d(act, next)
            // Strict rule: never force-change camera orbit/tilt angle; only toggle 3D rendering when user orbits.
            map?.setBuildings3d(next)
            refreshModeCapsuleStyles()
            styleBuildings3dButton()
        }

        heatPillWrap.addView(satToggleBtn, android.widget.LinearLayout.LayoutParams(
            (33 * density).toInt(),
            (26 * density).toInt()
        ))
        heatPillWrap.addView(heatToggleTv, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = (2 * density).toInt() })
        heatPillWrap.addView(bldg3dToggleTv, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = (2 * density).toInt() })
        refreshModeCapsuleStyles()

        val milPillWrap = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val hPad = (4 * density).toInt()
            val vPad = (3 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = capsuleBackground()
            elevation = 6f * density
        }

        val milToggleTv = android.widget.TextView(act).apply {
            text = "Mil"
            textSize = 11.5f
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            contentDescription = "Toggle military airspace"
            val ph = (10 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }

        fun styleMilPill(enabled: Boolean) {
            milToggleTv.isSelected = enabled
            milToggleTv.setTextColor(if (enabled) 0xFFFFFFFF.toInt() else 0xFFE2E8F0.toInt())
            milToggleTv.background = pillHighlightDrawable(enabled)
        }

        val refreshMilVisibility = {
            // Military visibility is controlled strictly inside Filters -> Federal -> Military (Owner & Intelligence only), never as a map pill.
            milPillWrap.visibility = View.GONE
        }
        syncMilPillState = refreshMilVisibility

        milToggleTv.setOnClickListener {
            if (!org.tucsoncommunity.kokoho.posture.DeviceTrustManager.hasIntelligenceAccess(act)) {
                refreshMilVisibility()
                return@setOnClickListener
            }
            val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapMilitaryEnabled(act)
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapMilitaryEnabled(act, next)
            styleMilPill(next)
            val curWin = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = curWin.windowMs) {
                if (alive) renderLive()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(act) {
                if (alive) renderLive()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchStateSnapshot(act) {
                if (alive) renderLive()
            }
            renderLive()
        }
        milPillWrap.addView(milToggleTv)
        refreshMilVisibility()
        stopTrustStateListener?.invoke()
        stopTrustStateListener = org.tucsoncommunity.kokoho.posture.DeviceTrustManager.addTrustStateListener {
            if (alive) syncMilPillState?.invoke()
        }

        val confirmBar = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val hPad = (4 * density).toInt()
            val vPad = (3 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            background = capsuleBackground()
            elevation = 6f * density
        }

        val confBtn = android.widget.TextView(act).apply {
            text = "✓"
            textSize = 13f
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            contentDescription = "Confirmed sightings & corroborated reports"
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, "Confirmed sightings & reports")
            val ph = (10 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }
        val unconfBtn = android.widget.TextView(act).apply {
            text = "?"
            textSize = 13f
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            contentDescription = "Unconfirmed sightings & reports"
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, "Unconfirmed sightings & reports")
            val ph = (10 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }
        val detBtn = android.widget.ImageView(act).apply {
            contentDescription = "Wireless RF / Wi-Fi / BLE / ADS-B detections"
            androidx.appcompat.widget.TooltipCompat.setTooltipText(this, "Wireless RF / Wi-Fi / BLE / ADS-B detections")
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            val ph = (9 * density).toInt()
            val pv = (4 * density).toInt()
            setPadding(ph, pv, ph, pv)
        }

        fun styleLayerToggles() {
            val cOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapConfirmedEnabled(act)
            val uOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapUnconfirmedEnabled(act)
            val dOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapDetectionsEnabled(act)
            val darkUi = KokohoJourneyUi.isDarkUi(act)
            confirmBar.background = capsuleBackground()
            confBtn.isSelected = cOn
            confBtn.setTextColor(pillTextColor(cOn))
            confBtn.background = pillHighlightDrawable(cOn)
            unconfBtn.isSelected = uOn
            unconfBtn.setTextColor(pillTextColor(uOn))
            unconfBtn.background = pillHighlightDrawable(uOn)
            detBtn.isSelected = dOn
            detBtn.background = pillHighlightDrawable(dOn)
            detBtn.setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    act,
                    KokohoJourneyUi.VectorIconKind.WIFI_SIGNAL,
                    strokeColor = when {
                        dOn -> 0xFFFFFFFF.toInt()
                        darkUi -> 0xFF94A3B8.toInt()
                        else -> 0xFF475569.toInt()
                    }
                )
            )
        }
        styleLayerTogglesRef = ::styleLayerToggles

        stopThemeListener?.invoke()
        stopThemeListener = Prefs.addThemeListener {
            activity?.runOnUiThread {
                if (!alive) return@runOnUiThread
                syncModeCapsuleUi?.invoke()
                setupMapControlStack()
                styleOrientationButton()
                styleFollowButton()
                renderSelectionFooter()
                if (rf != null && appliedStyleSig != currentStyleSig()) {
                    loadStyle()
                }
            }
        }

        confBtn.setOnClickListener {
            val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapConfirmedEnabled(act)
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapConfirmedEnabled(act, next)
            styleLayerToggles()
            needsImmediateCachedRender = true
            renderLive()
        }
        unconfBtn.setOnClickListener {
            val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapUnconfirmedEnabled(act)
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapUnconfirmedEnabled(act, next)
            styleLayerToggles()
            needsImmediateCachedRender = true
            renderLive()
        }
        detBtn.setOnClickListener {
            val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapDetectionsEnabled(act)
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapDetectionsEnabled(act, next)
            styleLayerToggles()
            needsImmediateCachedRender = true
            renderLive()
        }
        confirmBar.addView(confBtn, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        confirmBar.addView(unconfBtn, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = (2 * density).toInt() })
        confirmBar.addView(detBtn, android.widget.LinearLayout.LayoutParams(
            (34 * density).toInt(),
            (26 * density).toInt()
        ).apply { marginStart = (2 * density).toInt() })
        styleLayerToggles()

        secondaryRow.addView(heatPillWrap, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        secondaryRow.addView(milPillWrap, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (6 * density).toInt()
        })
        secondaryRow.addView(confirmBar, android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (6 * density).toInt()
        })

        val secondaryScroller = android.widget.HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            val hp = (8 * density).toInt()
            setPadding(hp, 0, hp, 0)
            elevation = 6f * density
            addView(secondaryRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val topStack = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            elevation = 6f * density
            addView(scroller, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(secondaryScroller, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (5 * density).toInt()
            })
        }

        val lp = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        ).apply {
            topMargin = (10 * density).toInt()
        }
        binding.root.addView(topStack, lp)
    }

    private fun hideLegacyMapChrome() {
        val b = _binding ?: return
        b.searchButton.visibility = View.GONE
        b.navBanner.visibility = View.GONE
        b.navCard.visibility = View.GONE
        b.navBar.visibility = View.GONE
        b.mapFilterScroll.visibility = View.GONE
        b.themeButton.visibility = View.GONE
        b.mapSettingsButton.visibility = View.GONE
        b.fullscreenButton.visibility = View.GONE
        b.speedGauge.visibility = View.GONE
        if (tripId == null) {
            b.controls.visibility = View.GONE
            b.compactControls.visibility = View.GONE
            b.recordFab.visibility = View.GONE
            b.tracesFab.visibility = View.GONE
        }
    }

    private fun setupSelectionFooter() {
        if (tripId != null) return
        val density = resources.displayMetrics.density
        val card = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val padH = (14 * density).toInt()
            val padV = (12 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    18f * density, 18f * density,
                    18f * density, 18f * density,
                    0f, 0f,
                    0f, 0f
                )
                setColor(KokohoJourneyUi.surfaceBg(act))
                setStroke((1.2f * density).toInt(), KokohoJourneyUi.borderStrong(act))
            }
            elevation = 10f * density
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }
        selectionCard = card
        binding.bottomPanel.addView(
            card,
            android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private var pendingFocusTarget: Triple<String, Double?, Double?>? = null

    fun focusDetectionOnMap(entityUuid: String, hintLat: Double? = null, hintLon: Double? = null) {
        val normUuid = org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeEntityId(entityUuid)
        val m = map
        val r = rf
        if (!alive || m == null || r == null) {
            pendingFocusTarget = Triple(normUuid, hintLat, hintLon)
            return
        }
        val snap = lastEvaluatedMapSnap ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(act)
        val hit = (snap.activeThreats + snap.mapThreats).firstOrNull { it.uuid.equals(normUuid, ignoreCase = true) }
        val targetLat = hit?.lat ?: hintLat
        val targetLon = hit?.lon ?: hintLon
        val radM = hit?.uncertaintyRadiusM ?: 60
        if (targetLat != null && targetLon != null && targetLat.isFinite() && targetLon.isFinite()) {
            if (following) {
                following = false
                styleFollowButton()
            }
            val targetZoom = when {
                radM <= 45 -> 16.5
                radM <= 150 -> 15.6
                radM <= 500 -> 14.5
                radM <= 2000 -> 13.0
                else -> 11.8
            }
            m.jumpTo(targetLat, targetLon, targetZoom)
            centeredOnce = true
            val nowMs = System.currentTimeMillis()
            val sel = if (hit != null) {
                val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(nowMs, hit.lastSeenMs)
                val extra = when {
                    hit.isAircraft -> hit.altitudeFtAgl?.let { "$it ft" } ?: "ADS-B"
                    hit.isDrone -> hit.altitudeFtAgl?.let { "$it ft AGL" } ?: "Remote ID"
                    else -> "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(act, hit.uncertaintyRadiusM)}"
                }
                RfMap.MapSelection.Detection(
                    entityUuid = hit.uuid,
                    title = hit.title.ifBlank { hit.friendlyLabel },
                    subtitle = "${hit.agency.friendlyLabel} · $extra · $ageStr",
                    agencyCode = hit.agency.id,
                    lat = targetLat,
                    lon = targetLon,
                    radiusM = hit.uncertaintyRadiusM
                )
            } else {
                val wit = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getWitnessReport(act, normUuid, approvedOnly = false)
                val ag = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(wit?.agencyCode)
                    ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.UNKNOWN
                RfMap.MapSelection.Detection(
                    entityUuid = normUuid,
                    title = ag.friendlyLabel,
                    subtitle = ag.friendlyLabel,
                    agencyCode = ag.id,
                    lat = targetLat,
                    lon = targetLon,
                    radiusM = radM
                )
            }
            selectOnMap(sel, openSubmenu = false)
            renderLive()
        }
    }

    private fun selectOnMap(sel: RfMap.MapSelection?, openSubmenu: Boolean = false) {
        currentSelection = sel
        selectionSubmenuOpen = openSubmenu && sel != null
        rf?.drawSelection(sel)
        renderSelectionFooter()
        fitSideButtonsSoon()
    }

    private var lastEvaluatedMapSnap: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null
    private var liveRenderJob: kotlinx.coroutines.Job? = null
    private var liveRenderPending = false
    private var needsImmediateCachedRender = true

    private fun refreshSelectionMetadata() {
        val cur = currentSelection ?: return
        if (cur is RfMap.MapSelection.Detection) {
            viewLifecycleOwner.lifecycleScope.launch {
                val appCtx = act.applicationContext
                val snap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.latestOrEvaluate(appCtx, maxAgeMs = 1_500L)
                }
                if (!alive) return@launch
                lastEvaluatedMapSnap = snap
                val hit = snap.activeThreats.firstOrNull { it.uuid.equals(cur.entityUuid, ignoreCase = true) }
                    ?: snap.mapThreats.firstOrNull { it.uuid.equals(cur.entityUuid, ignoreCase = true) }
                if (hit != null) {
                    val ageStr = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(System.currentTimeMillis(), hit.lastSeenMs)
                    val extra = when {
                        hit.isAircraft -> hit.altitudeFtAgl?.let { "${it} ft" } ?: "ADS-B"
                        hit.isDrone -> hit.altitudeFtAgl?.let { "${it} ft AGL" } ?: "Remote ID"
                        else -> "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(act, hit.uncertaintyRadiusM)}"
                    }
                    currentSelection = cur.copy(
                        title = hit.title.ifBlank { hit.friendlyLabel },
                        subtitle = "${hit.agency.friendlyLabel} · $extra · $ageStr",
                        agencyCode = hit.agency.id,
                        lat = hit.lat ?: cur.lat,
                        lon = hit.lon ?: cur.lon,
                        radiusM = hit.uncertaintyRadiusM
                    )
                    renderSelectionFooter()
                }
            }
        }
    }

    private fun makeFooterButton(
        label: String,
        primary: Boolean = false,
        onClick: () -> Unit
    ): android.widget.TextView {
        val density = resources.displayMetrics.density
        val darkUi = KokohoJourneyUi.isDarkUi(act)
        return android.widget.TextView(act).apply {
            text = label
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setTextColor(if (primary) KokohoJourneyUi.onAccentFill(act) else KokohoJourneyUi.inkPrimary(act))
            val ph = (12 * density).toInt()
            val pv = (11 * density).toInt()
            setPadding(ph, pv, ph, pv)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(if (primary) KokohoJourneyUi.accentFill(act) else KokohoJourneyUi.surfaceElevated(act))
                setStroke(
                    (1.2f * density).toInt(),
                    if (primary) (if (darkUi) 0xFFFDE68A.toInt() else 0xFFB45309.toInt()) else KokohoJourneyUi.borderStrong(act)
                )
            }
            setOnClickListener { onClick() }
        }
    }

    private fun launchWizardFromFooter(
        mode: KokohoReportWizard.Mode,
        existingUuid: String?,
        agencyCode: String?,
        lat: Double,
        lon: Double
    ) {
        val initAgency = agencyCode?.let { org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(it) }
        KokohoReportWizard.open(
            activity = act,
            mode = mode,
            existingEntityUuid = existingUuid,
            initialAgency = initAgency,
            droppedLat = lat,
            droppedLon = lon,
            requestPickPhoto = { cb ->
                pendingWizardPhotoCb = cb
                wizardPhotoLauncher.launch("image/*")
            },
            onSubmitted = { submittedKey ->
                selectionSubmenuOpen = false
                if (mode == KokohoReportWizard.Mode.BUG_REPORT && existingUuid == null) {
                    selectOnMap(null)
                    Toast.makeText(act, "Bug report submitted. Thank you!", Toast.LENGTH_SHORT).show()
                    renderLive()
                    return@open
                }
                val normUuid = org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeEntityId(submittedKey)
                val snap = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(act)
                org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(act, urgent = true)
                renderLive()
                val threat = snap.activeThreats.firstOrNull { it.uuid.equals(normUuid, ignoreCase = true) }
                    ?: snap.mapThreats.firstOrNull { it.uuid.equals(normUuid, ignoreCase = true) }
                if (threat != null) {
                    currentSelection = RfMap.MapSelection.Detection(
                        entityUuid = threat.uuid,
                        title = threat.title.ifBlank { threat.friendlyLabel },
                        subtitle = "${threat.agency.friendlyLabel} · just reported",
                        agencyCode = threat.agency.id,
                        lat = threat.lat ?: lat,
                        lon = threat.lon ?: lon,
                        radiusM = threat.uncertaintyRadiusM
                    )
                } else if (currentSelection is RfMap.MapSelection.DroppedPoint) {
                    val wit = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getWitnessReport(act, normUuid, approvedOnly = false)
                    val ag = org.tucsoncommunity.kokoho.posture.KokohoAgency.fromCode(wit?.agencyCode) ?: org.tucsoncommunity.kokoho.posture.KokohoAgency.UNKNOWN
                    val detailTail = wit?.agentName?.takeIf { it.isNotBlank() }
                        ?: wit?.vehicleNumber?.takeIf { it.isNotBlank() }
                        ?: wit?.accessoryKind?.takeIf { it.isNotBlank() }
                        ?: "Field Sighting"
                    currentSelection = RfMap.MapSelection.Detection(
                        entityUuid = normUuid,
                        title = "Confirmed ${ag.friendlyLabel}: $detailTail",
                        subtitle = "${ag.friendlyLabel} · Reported sighting",
                        agencyCode = ag.id,
                        lat = lat,
                        lon = lon,
                        radiusM = 60
                    )
                }
                rf?.drawSelection(currentSelection)
                renderSelectionFooter()
                DeviceActions.openDetails(act, "kokoho:$normUuid")
            }
        )
    }

    private fun renderSelectionFooter() {
        val card = selectionCard ?: return
        val sel = currentSelection
        if (sel == null) {
            card.removeAllViews()
            card.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        card.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                18f * density, 18f * density,
                18f * density, 18f * density,
                0f, 0f,
                0f, 0f
            )
            setColor(KokohoJourneyUi.surfaceBg(act))
            setStroke((1.2f * density).toInt(), KokohoJourneyUi.borderStrong(act))
        }
        card.removeAllViews()
        card.visibility = View.VISIBLE

        val (rootTitle, rootSub) = when (sel) {
            is RfMap.MapSelection.Detection -> {
                val hit = lastEvaluatedMapSnap?.activeThreats?.firstOrNull { it.uuid.equals(sel.entityUuid, ignoreCase = true) }
                    ?: lastEvaluatedMapSnap?.mapThreats?.firstOrNull { it.uuid.equals(sel.entityUuid, ignoreCase = true) }
                    ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.findThreatByUuid(act, sel.entityUuid)
                val dc = hit?.derivedCard
                val derivedPrefix = if (dc != null && dc.whatResolution.isNotBlank() && dc.whoResolution.isNotBlank()) {
                    "${dc.whatResolution} · ${dc.whoResolution}"
                } else {
                    ""
                }
                val combinedSub = when {
                    derivedPrefix.isNotEmpty() && sel.subtitle.isNotBlank() && !sel.subtitle.startsWith(derivedPrefix) ->
                        "$derivedPrefix · ${sel.subtitle}"
                    derivedPrefix.isNotEmpty() -> derivedPrefix
                    else -> sel.subtitle
                }
                sel.title to combinedSub
            }
            is RfMap.MapSelection.Facility -> sel.location.title to "Location · ${sel.location.address}"
            is RfMap.MapSelection.DroppedPoint -> "Dropped Point" to String.format(Locale.US, "%.5f, %.5f", sel.lat, sel.lon)
        }

        // Header row: optional ← (when in Submit Report submenu), Title + Subtitle, and ✕ dismiss
        val headerRow = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        if (selectionSubmenuOpen) {
            val backBtn = android.widget.TextView(act).apply {
                text = "←"
                textSize = 18f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(KokohoJourneyUi.inkPrimary(act))
                val p = (8 * density).toInt()
                setPadding(p, (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                contentDescription = "Back to selection actions"
                setOnClickListener {
                    selectionSubmenuOpen = false
                    renderSelectionFooter()
                }
            }
            headerRow.addView(backBtn)
        }

        val titleCol = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(android.widget.TextView(act).apply {
            text = if (selectionSubmenuOpen) "Submit Report" else rootTitle
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(act))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        titleCol.addView(android.widget.TextView(act).apply {
            text = if (selectionSubmenuOpen) rootTitle else rootSub
            textSize = 12.5f
            setTextColor(KokohoJourneyUi.inkSecondary(act))
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        headerRow.addView(titleCol)

        val closeBtn = android.widget.TextView(act).apply {
            text = "✕"
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkSecondary(act))
            val p = (10 * density).toInt()
            setPadding(p, (6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt())
            contentDescription = "Dismiss selection"
            setOnClickListener { selectOnMap(null) }
        }
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        val btnRow = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * density).toInt()
            }
        }

        fun addWeighted(btn: View) {
            val lp = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (btnRow.childCount > 0) marginStart = (8 * density).toInt()
            }
            btnRow.addView(btn, lp)
        }

        if (!selectionSubmenuOpen) {
            when (sel) {
                is RfMap.MapSelection.Detection -> {
                    addWeighted(makeFooterButton("View Details", primary = true) {
                        DeviceActions.openDetails(act, "kokoho:${sel.entityUuid}")
                    })
                    addWeighted(makeFooterButton("Submit Report") {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
                is RfMap.MapSelection.Facility -> {
                    addWeighted(makeFooterButton("View Details", primary = true) {
                        DeviceDetailActivity.openLocation(act, sel.location.id)
                    })
                    addWeighted(makeFooterButton("Submit Report") {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
                is RfMap.MapSelection.DroppedPoint -> {
                    addWeighted(makeFooterButton("Submit Report", primary = true) {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
            }
        } else {
            when (sel) {
                is RfMap.MapSelection.Detection -> {
                    addWeighted(makeFooterButton("Confirm/Refine", primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.CONFIRM_REFINE,
                            sel.entityUuid,
                            sel.agencyCode,
                            sel.lat,
                            sel.lon
                        )
                    })
                    addWeighted(makeFooterButton("False Positive") {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.FALSE_POSITIVE,
                            sel.entityUuid,
                            sel.agencyCode,
                            sel.lat,
                            sel.lon
                        )
                    })
                    addWeighted(makeFooterButton("Bug Report") {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.BUG_REPORT,
                            sel.entityUuid,
                            sel.agencyCode,
                            sel.lat,
                            sel.lon
                        )
                    })
                }
                is RfMap.MapSelection.DroppedPoint -> {
                    addWeighted(makeFooterButton("Law Enforcement", primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.LAW_ENFORCEMENT,
                            null,
                            null,
                            sel.lat,
                            sel.lon
                        )
                    })
                    addWeighted(makeFooterButton("Bug Report") {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.BUG_REPORT,
                            null,
                            null,
                            sel.lat,
                            sel.lon
                        )
                    })
                }
                is RfMap.MapSelection.Facility -> {
                    addWeighted(makeFooterButton("Law Enforcement", primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.LAW_ENFORCEMENT,
                            null,
                            sel.location.agencyCode,
                            sel.location.lat,
                            sel.location.lon
                        )
                    })
                    addWeighted(makeFooterButton("Bug Report") {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.BUG_REPORT,
                            null,
                            sel.location.agencyCode,
                            sel.location.lat,
                            sel.location.lon
                        )
                    })
                }
            }
        }
        card.addView(btnRow)
    }

    /** The gear on the map: Settings > Map (the map provider, what the map shows). */
    private fun setupSettingsButton() {
        binding.mapSettingsButton.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        binding.mapSettingsButton.imageTintList = android.content.res.ColorStateList.valueOf(0xFF0B5C63.toInt())
        binding.mapSettingsButton.setOnClickListener { openMapSettings() }
    }

    private fun openMapSettings() {
        startActivity(Intent(act, org.tucsoncommunity.kokoho.settings.SettingsActivity::class.java)
            .putExtra(org.tucsoncommunity.kokoho.settings.SettingsActivity.EXTRA_SECTION,
                org.tucsoncommunity.kokoho.settings.SettingsActivity.SECTION_MAP))
    }

    private fun styleThemeButton() {
        val dark = darkTiles()
        binding.themeButton.setImageResource(if (dark) org.tucsoncommunity.kokoho.R.drawable.ic_light_mode else org.tucsoncommunity.kokoho.R.drawable.ic_dark_mode)
        binding.themeButton.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        binding.themeButton.imageTintList = android.content.res.ColorStateList.valueOf(0xFF0B5C63.toInt())
        binding.themeButton.contentDescription = if (dark) "Dark map (tap for light)" else "Light map (tap for dark)"
        binding.themeButton.tooltipText = binding.themeButton.contentDescription
    }

    // ---- Scale and credit ----------------------------------------------------------------------------

    private fun applyOsmCreditMaxWidth(b: org.tucsoncommunity.kokoho.databinding.ActivityMapBinding, targetMaxW: Int) {
        if (b.osmCredit.maxWidth == targetMaxW) return
        if (b.root.isInLayout || b.osmCredit.isInLayout) {
            b.osmCredit.post {
                val cur = _binding ?: return@post
                if (cur.osmCredit.maxWidth != targetMaxW) cur.osmCredit.maxWidth = targetMaxW
            }
        } else {
            b.osmCredit.maxWidth = targetMaxW
        }
    }

    private fun placeScaleBar() {
        val b = _binding ?: return
        val gap = (8 * resources.displayMetrics.density).toInt()
        val box = b.statusBox
        // On its side while guiding the banner fills the left and the arrival bar sits right under it: the credit goes
        // to the free top right corner instead of being hidden under the bar.
        val atEnd = wideScreen() && Navigator.active
        val y = (if (atEnd) box.translationY.toInt() + gap / 2 else if (box.height > 0) box.bottom + box.translationY.toInt() + gap else box.top + box.translationY.toInt()).coerceAtLeast(gap)
        // The credit wraps to a second line rather than run under the compass and follow buttons at the right.
        val d = resources.displayMetrics.density
        val (brandW, brandH) = engine?.brandingDp ?: (0f to 0f)
        if (brandW > 0f && !atEnd) {
            // Mapbox: its logo and info button at the very top, the credit line beside them, the scale under them.
            val rowH = (brandH * d).toInt()
            engine?.placeBranding(y, false)
            if (b.root.width > 0) {
                applyOsmCreditMaxWidth(b, (b.root.width - 84 * d - brandW * d).toInt().coerceAtLeast((100 * d).toInt()))
            }
            b.osmCredit.translationX = brandW * d - b.osmCredit.left
            b.osmCredit.translationY = (y + (rowH - b.osmCredit.height) / 2).toFloat()
            b.scaleBar.translationY = (y + maxOf(rowH, b.osmCredit.height) + gap / 2).toFloat()
            placeGauge()
            return
        }
        b.scaleBar.translationY = y.toFloat()
        if (b.root.width > 0) {
            applyOsmCreditMaxWidth(b, (b.root.width - 84 * d).toInt().coerceAtLeast((140 * d).toInt()))
        }
        val scaleH = if (b.scaleBar.visibility == View.GONE) 0 else b.scaleBar.height
        b.osmCredit.translationY = (y + scaleH).toFloat()
        b.osmCredit.translationX = if (atEnd && b.osmCredit.width > 0) (b.root.width - b.osmCredit.width - b.osmCredit.left - gap).toFloat() else 0f
        // Mapbox's logo and info button just under the credit line.
        engine?.placeBranding(y + scaleH + b.osmCredit.height + gap / 2, atEnd)
        placeGauge()
    }

    /** The CCTV line on one short line for the small pane: "CCTV 7/8 · 60 found". */
    private fun shortCctv(line: String) =
        line.replace("CCTV: downloading around you, ", "CCTV ").replace(" areas, ", " · ").replace(" area, ", " · ")

    private fun updateScale() {
        val m = map ?: return
        val b = _binding ?: return
        // The small pane while guiding has no room for it between the turn banner and the buttons above the
        // arrival bar: the credit moves up in its place.
        if ((embedded || wideScreen()) && Navigator.active) {
            if (b.scaleBar.visibility != View.GONE) { b.scaleBar.visibility = View.GONE; placeScaleBar() }
            return
        }
        val wasGone = b.scaleBar.visibility == View.GONE
        // Tilted, the scale differs across the screen: no single scale to show.
        if (m.camera.tilt > 5) { b.scaleBar.visibility = View.INVISIBLE; if (wasGone) placeScaleBar(); return }
        b.scaleBar.visibility = View.VISIBLE
        if (wasGone) placeScaleBar()
        // Measured on the ground between two points 100 px apart across the middle of the map.
        val w = b.map.width; val h = b.map.height
        if (w < 200 || h == 0) return
        val a = m.toLatLon(w / 2f - 50f, h / 2f) ?: return
        val z = m.toLatLon(w / 2f + 50f, h / 2f) ?: return
        b.scaleBar.setMetersPerPixel(DeviceRegistry.metersBetween(a.first, a.second, z.first, z.second) / 100.0)
    }

    // ---- Embedded in the main screen ------------------------------------------------------------------

    /**
     * Inside the main screen the map shares the space, so Record / Traces become small
     * round buttons on the map instead of a bar under it; everything else is the same.
     */
    private fun compactControls() {
        binding.controls.visibility = View.GONE
        binding.compactControls.visibility = View.GONE
        binding.recordFab.visibility = View.GONE
        binding.tracesFab.visibility = View.GONE
        binding.themeButton.visibility = View.GONE
        binding.searchButton.visibility = View.GONE
        binding.mapSettingsButton.visibility = View.GONE
        binding.fullscreenButton.visibility = View.GONE
        binding.statusText.textSize = 12f
        val relayout = View.OnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) fitSideButtonsSoon()
        }
        binding.root.addOnLayoutChangeListener(relayout)
        binding.navCard.addOnLayoutChangeListener(relayout)
        binding.navBar.addOnLayoutChangeListener(relayout)
    }

    /**
     * Under the place card or the arrival bar, the compass and follow buttons stack in the same column and
     * would squeeze the card's buttons off the bottom of a short pane. They give way, the compass first,
     * when the card (at the height it needs) and they do not all fit; they come back when the card goes.
     */
    private fun fitSideButtons() {
        val b = _binding ?: return
        b.buildings3dButton.visibility = View.GONE
        val stackButtons = listOf(b.orientationButton, b.centerButton)
        if (!embedded || b.root.height == 0) {
            for (v in stackButtons) if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
            return
        }
        val d = resources.displayMetrics.density
        val panel = listOf(b.navCard, b.navBar).firstOrNull { it.visibility == View.VISIBLE }
        var hide = emptyList<View>()
        val btnH = 44 * d
        if (panel == null && b.statusText.visibility == View.VISIBLE && b.statusBox.height > 0) {
            val top = b.statusBox.top + b.statusBox.translationY + b.statusBox.height + 4 * d
            val rowLift = if (rowCrowdsSideButtons()) b.compactControls.height + 8 * d else 0f
            val room = b.root.height - 8 * d - rowLift - top
            hide = when {
                2 * btnH <= room -> emptyList()
                btnH <= room -> listOf(b.orientationButton)
                else -> stackButtons
            }
        }
        if (panel != null) {
            panel.measure(View.MeasureSpec.makeMeasureSpec(b.root.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val top = if (b.navBanner.visibility == View.VISIBLE) b.statusBox.bottom + b.statusBox.translationY + 8 * d else 0f
            val room = b.root.height - 8 * d - top
            val rowLift = if (rowCrowdsSideButtons()) b.compactControls.height + 8 * d else 0f
            val used = panel.measuredHeight + rowLift
            hide = when {
                used + 2 * btnH <= room -> emptyList()
                used + btnH <= room -> listOf(b.orientationButton)
                else -> stackButtons
            }
        }
        for (v in stackButtons) {
            val want = if (v in hide) View.GONE else View.VISIBLE
            if (v.visibility != want) v.visibility = want
        }
    }

    private var bottomInset = 0
    private var basePad: List<Int> = emptyList()

    /**
     * The navigation bar's height is added under the panel that is really at the bottom (the Record / Traces
     * bar, or the filter chips while guiding), not under every panel: the place card sits above the chips and
     * the Record bar, and carrying the inset too left a big empty band between its buttons and the chips.
     */
    private fun layoutBottomInset() {
        val b = _binding ?: return
        if (embedded || basePad.isEmpty()) return
        val panels = listOf(b.navCard, b.navBar, b.mapFilterScroll, b.controls)
        val last = panels.lastOrNull { it.visibility == View.VISIBLE }
        val six = (6 * resources.displayMetrics.density).toInt()
        panels.forEachIndexed { i, p ->
            val want = if (p === last) bottomInset + six else basePad[i]
            if (p.paddingBottom != want) p.updatePadding(bottom = want)
        }
    }

    private var sidePending = false

    /** Changing visibility or padding inside a layout pass is not reliably laid out again: do it right after. */
    private fun fitSideButtonsSoon() {
        val b = _binding ?: return
        if (sidePending) return
        sidePending = true
        b.root.post { sidePending = false; if (_binding != null) { arrangeForShape(); fitCompactRow(); liftSideButtons(); fitSideButtons(); placeGauge(); refollowForPanels() } }
    }

    /**
     * The small pane's row of round buttons (Record, History, Search, Settings, light / dark, full screen) must fit the
     * pane's width whatever it is: the space between them shrinks first (down to none), then the buttons themselves
     * (down to 32 dp), so the last one is never cut off at the edge.
     */
    private fun fitCompactRow() {
        val b = _binding ?: return
        val row = b.compactControls
        if (!embedded || row.visibility != View.VISIBLE || row.width == 0 || b.root.width == 0) return
        val d = resources.displayMetrics.density
        val kids = row.children.filter { it.visibility != View.GONE }.toList()
        if (kids.size < 2) return
        // Worked out from what is on screen now: how much room is left (or missing) between the row's end and the pane's edge.
        val diff = b.root.width - (8 * d).toInt() - row.left - row.width
        if (kotlin.math.abs(diff) < 2) return
        val fabs = kids.filterIsInstance<com.google.android.material.floatingactionbutton.FloatingActionButton>()
        val natural = (40 * d).toInt()
        val gapMax = (8 * d).toInt()
        val curGap = (kids[1].layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: return
        val gap = curGap + diff / (kids.size - 1)
        fun setGap(g: Int) = kids.forEachIndexed { i, v ->
            val lp = v.layoutParams as? ViewGroup.MarginLayoutParams ?: return@forEachIndexed
            val want = if (i == 0) 0 else g
            if (lp.marginStart != want) { lp.marginStart = want; v.layoutParams = lp }
        }
        fun resize(by: Int) {
            for (f in fabs) {
                val now = if (f.customSize > 0) f.customSize else f.width
                val to = (now + by).coerceIn((32 * d).toInt(), natural)
                if (to != f.customSize) f.customSize = to
            }
        }
        when {
            gap in 0..gapMax -> setGap(gap)
            // More room than the spacing needs: the buttons grow back to their size.
            gap > gapMax -> { setGap(gapMax); if (fabs.isNotEmpty()) resize((diff - (gapMax - curGap) * (kids.size - 1)) / fabs.size) }
            // Not enough even without spacing: the buttons get smaller (not under 32 dp).
            else -> { setGap(0); if (fabs.isNotEmpty()) resize((diff + curGap * (kids.size - 1)) / fabs.size) }
        }
    }

    private var origBasePad: List<Int>? = null
    private var compactLand = false
    private var landPad = -1

    /**
     * On its side every row of the screen counts: less padding in the turn banner, the arrival bar, the chips and the
     * Record bar. The padding is a share of the screen's height (between 4 and 12 dp), so a short phone gets less and a
     * tall tablet keeps the usual.
     */
    private fun compactForLandscape(on: Boolean) {
        val b = _binding ?: return
        val d = resources.displayMetrics.density
        for (c in b.mapFilterChips.children) (c as? com.google.android.material.chip.Chip)?.setEnsureMinTouchTargetSize(!on)
        val pad = if (on) (b.root.height * 0.017f).toInt().coerceIn((4 * d).toInt(), (12 * d).toInt()) else (12 * d).toInt()
        if (on == compactLand && pad == landPad) return
        compactLand = on; landPad = pad
        val small = pad / 3 // the bars' own top and bottom: a third of the banner's
        b.navBanner.setPadding(pad, pad, pad, pad)
        b.navDistance.textSize = if (on) 22f else 28f
        (b.navLanes.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = if (on) small else (8 * d).toInt()
        (b.navThen.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = if (on) 0 else (6 * d).toInt()
        b.navEta.textSize = if (on) 17f else 20f
        b.navBar.updatePadding(top = if (on) 0 else (6 * d).toInt())
        b.controls.updatePadding(top = if (on) small else (6 * d).toInt())
        val orig = origBasePad ?: basePad.also { origBasePad = it }
        basePad = orig.mapIndexed { i, v -> if (on && (i == 1 || i == 3)) small else v } // the arrival bar and the Record bar
        layoutBottomInset()
        b.root.requestLayout()
    }

    /** The full screen map is wider than tall (a phone on its side). */
    private fun wideScreen(): Boolean { val b = _binding ?: return false; return !embedded && b.root.width > b.root.height && b.root.height > 0 }

    /**
     * On its side the screen has no height for a column of five round buttons under the turn banner (they climbed
     * under the toolbar and the banner's mute button): they become a row above the bottom panels, at the right, and
     * the banner and the alert card stop at about half the width so the two never meet. Upright: the column as before.
     */
    private fun arrangeForShape() {
        val b = _binding ?: return
        if (embedded || b.root.width == 0) return
        val wide = wideScreen()
        val want = if (wide) android.widget.LinearLayout.HORIZONTAL else android.widget.LinearLayout.VERTICAL
        val d = resources.displayMetrics.density
        if (b.sideButtons.orientation != want) {
            b.sideButtons.orientation = want
            val gap = (3 * d).toInt()
            val stackButtons = listOf(b.orientationButton, b.centerButton)
            stackButtons.forEachIndexed { idx, btn ->
                val mlp = btn.layoutParams as? android.widget.LinearLayout.LayoutParams ?: return@forEachIndexed
                mlp.topMargin = if (!wide && idx > 0) gap else 0
                mlp.marginStart = if (wide && idx > 0) gap else 0
                btn.layoutParams = mlp
            }
        }
        val shown = b.sideButtons.children.count { it.visibility != View.GONE }
        val rowW = (shown * 46 * d + 28 * d).toInt()
        val width = if (wide) (b.root.width - rowW).coerceIn((b.root.width * 0.4f).toInt(), (520 * d).toInt().coerceAtLeast((b.root.width * 0.4f).toInt()))
            else ViewGroup.LayoutParams.MATCH_PARENT
        val lp = b.statusBox.layoutParams
        if (lp.width != width) { lp.width = width; b.statusBox.layoutParams = lp }
        compactForLandscape(wide)
        updateScale()
        placeScaleBar()
    }

    private fun liftSideButtons() {
        val b = _binding ?: return
        val row = b.compactControls
        val d = resources.displayMetrics.density
        row.translationY = if (row.visibility == View.VISIBLE && b.navBar.visibility == View.VISIBLE) -b.navBar.height.toFloat() else 0f
        val lift = if (rowCrowdsSideButtons()) (row.height + 8 * d).toInt() else 0
        val lp = b.sideButtons.layoutParams as? android.widget.LinearLayout.LayoutParams ?: return
        val want = (10 * d).toInt() + lift
        if (lp.bottomMargin != want) { lp.bottomMargin = want; b.sideButtons.layoutParams = lp }
    }

    /** The status line of [lines] lines would reach down to the small pane's row of round buttons. */
    private fun rowCrowdsStatus(lines: Int): Boolean {
        val b = _binding ?: return false
        val row = b.compactControls
        if (row.visibility != View.VISIBLE || row.height == 0 || b.root.height == 0) return false
        val t = b.statusText
        val bottom = b.statusBox.top + b.statusBox.translationY + t.paddingTop + t.paddingBottom + t.lineHeight * lines.coerceAtLeast(1)
        return bottom + 4 * resources.displayMetrics.density > row.top + row.translationY
    }

    /** The row of round buttons is too long to sit beside the compass and follow buttons (worked out from sizes alone). */
    private fun rowCrowdsSideButtons(): Boolean {
        val b = _binding ?: return false
        val row = b.compactControls
        val d = resources.displayMetrics.density
        val rightZone = (14 + 48 + 8) * d // the buttons' margin, their width and a gap
        return row.visibility == View.VISIBLE && row.width > 0 && row.width + 10 * d + rightZone > b.root.width
    }

    // ---- Speedometer -----------------------------------------------------------------------------------

    /** The newest fix from the screen's own GPS (not a position remembered from before). */
    private var gpsFix: Location? = null

    /** Speedometer disabled in v1.3.0: always hidden. */
    private fun updateGauge() {
        val b = _binding ?: return
        if (b.speedGauge.visibility != View.GONE) {
            b.speedGauge.visibility = View.GONE
            fitSideButtonsSoon()
        }
    }

    /**
     * The gauge sits bottom left, just above whatever is at the bottom of the screen on that side: the filter chips, the
     * Record bar, the arrival bar or place card, or the small pane's row of round buttons (which may ride above the arrival
     * bar). Only moved, never resized: no layout pass of its own.
     */
    private fun placeGauge() {
        val b = _binding ?: return
        val g = b.speedGauge
        if (g.visibility != View.VISIBLE || b.root.height == 0) return
        val d = resources.displayMetrics.density
        var top = b.root.height.toFloat() - (if (embedded) 0 else bottomInset)
        for (p in listOf(b.navCard, b.navBar, b.mapFilterScroll, b.controls)) {
            if (p.visibility == View.VISIBLE && p.height > 0) top = minOf(top, (b.bottomPanel.top + p.top).toFloat())
        }
        val row = b.compactControls
        if (row.visibility == View.VISIBLE && row.height > 0) top = minOf(top, row.top + row.translationY)
        // Never over the scale and the credit line at the top left: a short pane gives up the gap above the buttons first.
        val below = listOf(b.osmCredit, b.scaleBar).filter { it.visibility == View.VISIBLE && it.height > 0 }
            .maxOfOrNull { it.top + it.translationY + it.height + 4 * d } ?: 0f
        g.translationY = maxOf(-(b.root.height - top + 8 * d), below - g.top)
    }

    // ---- Hiding the bars -------------------------------------------------------------------------------

    private val immersive get() = !embedded && Prefs.mapImmersive(act)

    /** The map's own button (full screen map only): hide the toolbar, the system bars and the bottom bar, or bring them back. */
    private fun setupImmersiveButton() {
        val btn = binding.fullscreenButton
        btn.visibility = View.VISIBLE
        btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        btn.imageTintList = android.content.res.ColorStateList.valueOf(0xFF0B5C63.toInt())
        btn.setOnClickListener {
            val on = !Prefs.mapImmersive(act)
            Prefs.setMapImmersive(act, on)
            applyImmersive()
            if (on) Toast.makeText(act, "Bars hidden - swipe from the screen's edge for the system bars, tap again to bring the rest back", Toast.LENGTH_LONG).show()
        }
        applyImmersive()
    }

    /**
     * Full screen map hiding even more: the toolbar, the status and navigation bars, the filter chips, the Record bar and the
     * status line go; the map, its round buttons, the speedometer, the alert cards and the turn banner and arrival bar while
     * guiding stay (the credit line too - it is the map's licence).
     */
    private fun applyImmersive() {
        val b = _binding ?: return
        if (embedded) return
        val on = Prefs.mapImmersive(act)
        b.fullscreenButton.setImageResource(if (on) org.tucsoncommunity.kokoho.R.drawable.ic_fullscreen_exit else org.tucsoncommunity.kokoho.R.drawable.ic_fullscreen)
        b.fullscreenButton.contentDescription = if (on) "Show the toolbars again" else "Hide the toolbars (full screen)"
        b.fullscreenButton.tooltipText = b.fullscreenButton.contentDescription
        act.supportActionBar?.let { if (on) it.hide() else it.show() }
        val bars = androidx.core.view.WindowCompat.getInsetsController(act.window, b.root)
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on || Prefs.fullscreen(act)) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
        b.mapFilterScroll.visibility = View.GONE
        b.controls.visibility = if (on || Navigator.active) View.GONE else View.VISIBLE
        layoutBottomInset()
        renderLive()
        fitSideButtonsSoon()
    }

    // ---- Your position --------------------------------------------------------------------------------

    private var markerKey = ""

    /** The marker chosen in Settings > Map: given to the map engine whenever the choice has changed. */
    private fun applyMarker() {
        val m = map ?: return
        val choice = MarkerPicker.effective(act)
        val key = choice.key
        if (key == markerKey) return
        markerKey = key
        val style = MarkerArt.Style.of(choice.style)
        // A car on a map that draws 3D models (Mapbox) is a 3D model; everything else the flat picture.
        val model = if (m.draws3dMarker && Car3d.supports(style))
            runCatching { Car3d.modelFile(act, style, MarkerArt.colorOf(choice.color).argb) }.getOrNull() else null
        m.setMarker(MarkerPicker.current(act))
        m.setMarker3d(model, choice.size)
    }

    private fun startLocation() {
        val m = map ?: return
        applyMarker()
        if (!m.startPuck()) return
        (lastFix ?: knownFix())?.let { m.pushFix(steady(onRoute(it))) }
        applyMode(animate = false)
    }

    /**
     * A fix as the map gets it: stopped or crawling, the GPS course is noise - keep the last real
     * heading so a turning map doesn't swing around at a red light.
     */
    private fun steady(fix: Location): Location {
        val moving = fix.hasSpeed() && fix.speed >= HEADING_MIN_SPEED_MS && fix.hasBearing()
        if (moving) { heldBearing = fix.bearing; return fix }
        return Location(fix).apply { heldBearing?.let { bearing = it } }
    }

    /** When the map was last touched (panned, pinched...): the auto-recenter counts from it. */
    private var touchedAt = 0L

    private fun onFix(fix: Location) {
        if (!alive) return
        val bestFix = MapGps.best(listOf(fix, lastFix, ScanForegroundService.lastFix)) ?: fix
        if (!MapGps.shouldAcceptLiveFix(bestFix, lastFix)) return
        lastFix = bestFix
        gpsFix = bestFix
        if (shouldRecenter(Prefs.mapAutoRecenter(act), following, tripId == null, Navigator.active, if (bestFix.hasSpeed()) bestFix.speed else 0f,
                nav?.cardShown == true, android.os.SystemClock.elapsedRealtime() - touchedAt, Prefs.mapRecenterSec(act) * 1000L)) setFollow(true, quiet = true)
        if (tripId == null && !Navigator.active && Prefs.mapSpeedometer(act) && Prefs.mapSpeedLimitLive(act) && bestFix.hasSpeed())
            org.tucsoncommunity.kokoho.nav.SpeedLimits.Live.onFix(bestFix.latitude, bestFix.longitude, bestFix.speed)
        updateGauge()
        val m = map?.takeIf { it.puckOn } ?: return
        m.pushFix(steady(onRoute(bestFix)))
        val kmh = if (bestFix.hasSpeed()) bestFix.speed * 3.6f else 0f
        val before = smoothKmh
        smoothKmh = if (smoothKmh < 0f) kmh else smoothKmh * 0.7f + kmh * 0.3f
        if (!centeredOnce && following) {
            centeredOnce = true
            if (startedOnWorld) { startedOnWorld = false; m.zoomTo(Prefs.mapDefaultZoom(act) - FLAT_ZOOM_OFFSET) }
            applyMode(animate = false)
        }
        // 3D: re-aim only when the speed changed enough to matter (no constant zoom pumping).
        val base = Prefs.mapDefaultZoom(act)
        val drives = is3d() || (tripId == null && Prefs.mapHeadingUp(act))
        // Zoom in as a turn comes up while guided, out again after it (the speed's own zoom otherwise).
        val target = (if (drives) zoomFor(smoothKmh, base) else base) + turnBoost()
        val moved = kotlin.math.abs(target - lastZoomTarget) > 0.1
        if ((drives && before < 0f) || (moved && (drives || Navigator.active))) { lastZoomTarget = target; applyMode(animate = true) }
    }

    private var snapState: org.tucsoncommunity.kokoho.nav.RouteProgress.State? = null

    /** While guided and close to the route: the fix drawn on it, turned along it ([org.tucsoncommunity.kokoho.nav.RouteSnap]); else as it is. */
    private fun onRoute(fix: Location): Location {
        val route = org.tucsoncommunity.kokoho.nav.Navigator.route
        if (!Navigator.active || route == null) { snapState = null; return fix }
        val moving = fix.hasSpeed() && fix.speed >= HEADING_MIN_SPEED_MS && fix.hasBearing()
        val s = org.tucsoncommunity.kokoho.nav.RouteSnap.snap(route, fix.latitude, fix.longitude, if (moving) fix.bearing.toDouble() else null,
            if (fix.hasAccuracy()) fix.accuracy.toDouble() else null, snapState?.takeIf { route === snappedRoute })
        snappedRoute = route
        if (s == null) { snapState = null; return fix }
        snapState = s.state
        return Location(fix).apply {
            latitude = s.lat; longitude = s.lon
            if (moving) bearing = s.bearingDeg.toFloat()
        }
    }
    private var snappedRoute: org.tucsoncommunity.kokoho.nav.Route? = null

    /** Zoom levels added for the turn coming up (only while guiding). */
    private fun turnBoost(): Double {
        val s = Navigator.state ?: return 0.0
        return if (Navigator.active) NavCamera.turnBoost(s.toManeuverM, smoothKmh.coerceAtLeast(0f)) else 0.0
    }
    private var lastZoomTarget = 0.0

    // ---- Battery: the map's own GPS ---------------------------------------------------------------------

    /**
     * The position arrow's GPS is [MapGps], shared by every map: the small map on the main screen and the full screen
     * map use the same one, so switching between them doesn't restart it. It runs while a map is on screen and stops a
     * little after the last one goes.
     */
    private var listening = false
    private val mapGpsListener: (Location) -> Unit = { fix -> rf?.safe("fix") { onFix(fix) } ?: onFix(fix) }

    private fun startGps() {
        if (listening || !Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)) return
        listening = true
        MapGps.subscribe(act, mapGpsListener)
    }

    private fun stopGps() {
        if (!listening) return
        MapGps.unsubscribe(mapGpsListener)
        listening = false
    }

    // ---- Cohesive 3-button map control stack (Compass, Location Reticle, 3D Buildings) -------

    private fun is3d() = tripId == null && Prefs.map3d(act) && Prefs.mapHeadingUp(act)

    /**
     * Points the camera for the mode: following you while preserving manual pinch rotation & pitch
     * (or turning with your heading if enabled in Prefs); not following, it stays where you left it.
     */
    private fun applyMode(animate: Boolean) {
        val m = map?.takeIf { it.puckOn } ?: return
        val ms = if (animate) 1_000L else 0L
        if (!following || tripId != null) {
            m.follow(MapEngine.Follow.NONE, null, null, null, 0)
            return
        }
        val h = binding.map.height
        val base = Prefs.mapDefaultZoom(act)
        val kmh = smoothKmh.coerceAtLeast(0f)
        val boost = turnBoost()
        if (is3d()) {
            val pad = followPadding(h, ARROW_HEIGHT)
            lastFollowPad = pad
            m.follow(MapEngine.Follow.HEADING, pad, tiltFor(kmh, Prefs.map3dTilt(act)), if (userZoom) null else zoomFor(kmh, base) + boost, ms)
        } else if (Prefs.mapHeadingUp(act)) {
            lastFollowPad = followPadding(h, 0.5)
            m.follow(MapEngine.Follow.HEADING, lastFollowPad ?: 0.0, null, if (userZoom) null else zoomFor(kmh, base) - FLAT_ZOOM_OFFSET + boost, ms)
        } else {
            lastFollowPad = followPadding(h, 0.5)
            m.follow(MapEngine.Follow.NORTH, lastFollowPad ?: 0.0, null, if (userZoom) null else base - FLAT_ZOOM_OFFSET + boost, ms)
        }
    }

    private var lastFollowPad: Double? = null

    /**
     * The camera's top padding that puts your arrow [fraction] of the way down the part of the map you can see.
     * Full screen that is the whole map (as ever). In the small pane the turn banner covers the top and the
     * round buttons and the arrival bar the bottom, so the arrow is placed in what is left between them -
     * otherwise it sits behind the buttons.
     */
    private fun followPadding(h: Int, fraction: Double): Double? {
        if (h <= 0) return null
        if (!embedded) return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0
        val b = _binding ?: return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0
        val mapTop = IntArray(2).also { b.map.getLocationInWindow(it) }[1]
        fun top(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1] - mapTop.toFloat()
        val topLimit = if (b.navBanner.visibility == View.VISIBLE) top(b.statusBox) + b.statusBox.height else 0f
        var bottomLimit = h.toFloat()
        for (v in listOf(b.navBar, b.compactControls, b.navCard)) if (v.visibility == View.VISIBLE && v.height > 0) bottomLimit = minOf(bottomLimit, top(v))
        if (bottomLimit <= topLimit + 40) return if (fraction == ARROW_HEIGHT) topPaddingFor(h) else 0.0 // no room to speak of
        val y = topLimit + fraction * (bottomLimit - topLimit)
        return (2 * y - h).coerceAtLeast(0.0)
    }

    /** After the pane's panels moved (the arrival bar and the buttons above it appeared), the arrow is placed again if it should move. */
    private fun refollowForPanels() {
        val b = _binding ?: return
        if (!embedded || !following || tripId != null || b.map.height == 0) return
        val want = followPadding(b.map.height, if (is3d()) ARROW_HEIGHT else 0.5)
        val had = lastFollowPad
        if (want != null && (had == null || kotlin.math.abs(want - had) > 8.0)) applyMode(animate = false)
    }

    private fun setupMapControlStack() {
        val b = _binding ?: return
        val d = resources.displayMetrics.density
        val darkUi = KokohoJourneyUi.isDarkUi(act)
        val pad = (4 * d).toInt()
        b.sideButtons.setPadding(pad, pad, pad, pad)
        b.sideButtons.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 999f * d
            setColor(if (darkUi) 0xEB0F1622.toInt() else 0xF0FFFFFF.toInt())
            setStroke((1f * d).toInt().coerceAtLeast(1), if (darkUi) 0x5594A3B8 else 0x330F172A)
        }
        b.sideButtons.elevation = 6f * d
    }

    private fun circularControlBg(active: Boolean, subtleActive: Boolean = false): android.graphics.drawable.GradientDrawable {
        val d = resources.displayMetrics.density
        val darkUi = KokohoJourneyUi.isDarkUi(act)
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            if (active) {
                if (darkUi) {
                    setColor(if (subtleActive) 0x883B280C.toInt() else 0xFF3B280C.toInt())
                    setStroke((1.4f * d).toInt().coerceAtLeast(1), 0xFFF59E0B.toInt())
                } else {
                    setColor(if (subtleActive) 0x33F59E0B else 0xFFFEF3C7.toInt())
                    setStroke((1.4f * d).toInt().coerceAtLeast(1), 0xFFD97706.toInt())
                }
            } else {
                setColor(0x00000000)
            }
        }
    }

    /** Live Compass button: rotates live with `-mapBearing` and resets camera smoothly to flat-down-north (`bearing = 0`, `pitch = 0`). */
    private fun setupOrientationButton() {
        val btn = binding.orientationButton
        btn.setImageResource(org.tucsoncommunity.kokoho.R.drawable.ic_map_compass)
        btn.imageTintList = null
        btn.setOnClickListener {
            Prefs.setMapHeadingUp(act, false)
            Prefs.setMap3d(act, false)
            val m = map
            if (m != null) {
                if (following && m.puckOn && tripId == null) {
                    val pad = followPadding(binding.map.height, 0.5) ?: 0.0
                    lastFollowPad = pad
                    m.follow(MapEngine.Follow.NORTH, pad, tilt = 0.0, zoom = null, ms = 450)
                    m.easeTo(bearing = 0.0, tilt = 0.0, ms = 450)
                } else {
                    m.easeTo(bearing = 0.0, tilt = 0.0, flat = true, ms = 450)
                }
            }
            updateCompassButton(forceBearing = 0.0, forceTilt = 0.0)
            rf?.syncAirbornePitchState(lastFollowPad ?: 0.0)
        }
        updateCompassButton()
    }

    private var lastCompassActiveState: Boolean? = null

    private fun updateCompassButton(forceBearing: Double? = null, forceTilt: Double? = null, forceRestyle: Boolean = false) {
        val b = _binding ?: return
        val cam = map?.camera
        val bearing = forceBearing ?: cam?.bearing ?: 0.0
        val tilt = forceTilt ?: cam?.tilt ?: 0.0
        val normBearing = (((bearing % 360.0) + 540.0) % 360.0) - 180.0
        val offNorthOrTilted = kotlin.math.abs(normBearing) > 1.5 || tilt > 1.5
        b.orientationButton.rotation = if (kotlin.math.abs(normBearing) <= 0.5) 0f else (-normBearing).toFloat()
        b.orientationButton.rotationX = (tilt * 0.42).toFloat().coerceIn(0f, 26f)
        if (forceRestyle || lastCompassActiveState != offNorthOrTilted) {
            lastCompassActiveState = offNorthOrTilted
            b.orientationButton.background = circularControlBg(active = offNorthOrTilted, subtleActive = true)
            b.orientationButton.contentDescription = if (offNorthOrTilted) {
                "Compass: rotated or tilted (tap to reset flat north-up)"
            } else {
                "Compass: flat north-up"
            }
            b.orientationButton.tooltipText = b.orientationButton.contentDescription
        }
    }

    private fun styleOrientationButton() = updateCompassButton(forceRestyle = true)

    private fun setupBuildings3dButton() {
        // 3D toggle lives inside the top [Map/Sat | Heat | 3D] capsule; keep legacy bottom-right button hidden.
        binding.buildings3dButton.visibility = View.GONE
        styleBuildings3dButton()
    }

    private fun styleBuildings3dButton() {
        val b = _binding ?: return
        b.buildings3dButton.visibility = View.GONE
        syncModeCapsuleUi?.invoke()
    }

    /** Turns following on (re-centres now and keeps you centred) or off (after you pan). */
    private fun setFollow(on: Boolean, quiet: Boolean = false) {
        following = on
        if (on) {
            userZoom = false
            val freshest = MapGps.best(listOf(lastFix, ScanForegroundService.lastFix, org.tucsoncommunity.kokoho.nav.Navigator.lastFix, systemLastKnown()))
                ?: lastFix
                ?: knownFix()
            if (freshest != null) {
                lastFix = freshest
                gpsFix = freshest
                map?.takeIf { it.puckOn }?.pushFix(steady(onRoute(freshest)))
            }
            if (map?.puckOn != true && !quiet) Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
            else if (freshest == null && !quiet) Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
        }
        applyMode(animate = true)
        styleFollowButton()
    }

    /** Amber circular highlight inside the control stack while actively locked/following, crisp slate otherwise. */
    private fun styleFollowButton() {
        val b = _binding ?: return
        val on = following && tripId == null
        val darkUi = KokohoJourneyUi.isDarkUi(act)
        b.centerButton.setImageResource(org.tucsoncommunity.kokoho.R.drawable.ic_map_reticle)
        b.centerButton.background = circularControlBg(active = on)
        b.centerButton.imageTintList = android.content.res.ColorStateList.valueOf(
            when {
                on && darkUi -> KokohoJourneyUi.HIGHLIGHT_AMBER
                on -> 0xFFB45309.toInt()
                darkUi -> KokohoJourneyUi.COLOR_TEXT_PRIMARY
                else -> 0xFF0F172A.toInt()
            }
        )
        b.centerButton.contentDescription = if (on) "Following your position" else "Center on my location"
        b.centerButton.tooltipText = b.centerButton.contentDescription
    }

    /** A saved trace: glides to where you are (the map doesn't follow you there). */
    private fun centerOnMe() {
        val p = myPosition() ?: TripRecorder.lastPoint()?.let { it.lat to it.lon }
        if (p != null) map?.easeTo(p.first, p.second, ms = 600)
        else Toast.makeText(act, "Waiting for a GPS fix...", Toast.LENGTH_SHORT).show()
    }

    /** The best position known before this screen's own GPS answers: the freshest precise fix from any source (see [MapGps.best]). */
    private fun knownFix(): Location? = MapGps.best(listOf(ScanForegroundService.lastFix, org.tucsoncommunity.kokoho.nav.Navigator.lastFix, systemLastKnown()))

    @SuppressLint("MissingPermission")
    private fun systemLastKnown(): Location? {
        if (!Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION) &&
            !Permissions.granted(act, android.Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val manager = act.getSystemService(android.content.Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return runCatching {
            manager.getProviders(true).mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        }.getOrNull()
    }

    /** Remembers where the live map is looking, so it can open there next time. */
    private fun saveView() {
        if (tripId != null || args.containsKey(EXTRA_CENTER_LAT) || args.containsKey(EXTRA_AIRCRAFT) || args.containsKey(EXTRA_WAZE)) return
        val cam = map?.camera ?: return
        if (kotlin.math.abs(cam.lat) < 1e-4 && kotlin.math.abs(cam.lon) < 1e-4) return // it never looked anywhere
        if (startedOnWorld) return
        Prefs.saveMapView(act, cam.lat, cam.lon, MapStart.savedZoom(cam.zoom))
    }

    // ---- Lifecycle (the map engine needs every step) ------------------------------------------------

    override fun onStart() { super.onStart(); runCatching { engine?.onStart() } }

    override fun onResume() {
        super.onResume()
        runCatching { engine?.onResume() }
        swapEngineIfChanged()
        pickUpShared()
        applyMarker() // back from Settings > Map: a new marker shows at once
        startGps()
        // Precise GPS while the map is on screen, so devices land where they were heard.
        if (tripId == null) ScanForegroundService.mapShown(act)
        org.tucsoncommunity.kokoho.alpr.CctvStore.onChanged = { activity?.runOnUiThread { if (alive) rf?.safe("static") { rf?.maybeRedrawStatic(force = true); renderLive() } } }
        // Back from Settings > Map: show what's switched on now (and nothing that was switched off).
        // The saved cameras first: right after the app starts they may still be loading, and a map drawn without
        // them would stay empty until a new download finished.
        // Each kind is drawn as soon as it is read (the plate readers don't wait for the CCTV).
        viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { org.tucsoncommunity.kokoho.alpr.AlprStore.load(act) }
            rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }
        }
        if (Prefs.showCctv(act)) viewLifecycleOwner.lifecycleScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { org.tucsoncommunity.kokoho.alpr.CctvStore.load(act) }
            rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }
        }
        if (rf != null && appliedStyleSig != currentStyleSig()) loadStyle()
        syncMilPillState?.invoke()
        syncModeCapsuleUi?.invoke()
        map?.setBuildings3d(Prefs.mapBuildings3d(act) && !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(act))
        styleOrientationButton()
        styleFollowButton()
        styleBuildings3dButton()
        applyMode(animate = false)
        hideLegacyMapChrome()
        if (tripId == null) {
            // Returning from Details or switching to the Map tab: render cached pins immediately (< 50ms) before background evaluate()!
            selectionSubmenuOpen = false
            refreshSelectionMetadata()
            rf?.drawSelection(currentSelection)
            renderSelectionFooter()
            needsImmediateCachedRender = true
            renderLive()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && alive && tripId == null) {
            needsImmediateCachedRender = true
            renderLive()
        }
    }

    override fun onPause() {
        if (safetyArmed) { safetyArmed = false; MapSafety.disarm(act) } // paused normally: not a crash
        saveView()
        shareView()
        stopGps()
        if (tripId == null) ScanForegroundService.mapHidden(act)
        runCatching { engine?.onPause() }
        super.onPause()
    }

    override fun onStop() { runCatching { engine?.onStop() }; super.onStop() }

    override fun onLowMemory() { super.onLowMemory(); runCatching { engine?.onLowMemory() } }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        runCatching { engine?.onSaveInstanceState(outState) }
    }

    override fun onDestroyView() {
        if (safetyArmed) { safetyArmed = false; MapSafety.disarm(act) } // leaving normally is not a crash
        stopAlertCards?.invoke(); stopAlertCards = null
        stopLiveRead?.invoke(); stopLiveRead = null
        alertCards?.hide(); alertCards = null
        nav?.destroy(); nav = null
        stopObservingBulk?.invoke()
        stopTrustStateListener?.invoke(); stopTrustStateListener = null
        stopThemeListener?.invoke(); stopThemeListener = null
        syncMilPillState = null
        syncModeCapsuleUi = null
        org.tucsoncommunity.kokoho.alpr.CctvStore.onChanged = null
        stopGps()
        rf = null
        airborneOverlayView = null
        runCatching { engine?.onDestroy() }
        engine = null
        _binding = null
        super.onDestroyView()
    }

    // ---- Filter chips ---------------------------------------------------------------------------------

    private fun setupFilterChips() {
        binding.mapFilterScroll.visibility = View.GONE
        filter = DeviceFilter.FLAGGED
    }

    /** The Aircraft filter: stops following you and zooms out to show every aircraft (and you). */
    private fun frameAircraft() {
        val m = map ?: return
        val air = org.tucsoncommunity.kokoho.online.PoliceAircraft.all().map { it.plane.lat to it.plane.lon }
        if (air.isEmpty()) {
            Toast.makeText(act, "No aircraft in range right now", Toast.LENGTH_SHORT).show()
            return
        }
        if (following) { following = false; applyMode(animate = false); styleFollowButton() }
        val pts = air + listOfNotNull(myPosition())
        rf?.safe("frame") {
            if (pts.size == 1) m.jumpTo(pts[0].first, pts[0].second, 11.0 - ZOOM_SHIFT)
            else m.fit(pts, (56 * resources.displayMetrics.density).toInt())
        }
    }

    /** Chip labels with how many devices each filter would show ("Trackers 2"). */
    private fun updateFilterCounts(devices: List<DeviceRegistry.Snapshot>) {
        val placed = devices.filter { it.place != null }
        for ((f, chip) in filterChips) {
            val n = when (f) {
                DeviceFilter.CELLS -> rf?.towerCount ?: 0
                DeviceFilter.WAZE -> org.tucsoncommunity.kokoho.online.WazePolice.latest.size
                DeviceFilter.AIRCRAFT -> org.tucsoncommunity.kokoho.online.PoliceAircraft.all().size
                DeviceFilter.RADIO, DeviceFilter.TALKGROUPS -> 0
                else -> placed.count { f.matches(it) }
            }
            chip.text = if (f == DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
        }
    }

    // ---- Live mode ----------------------------------------------------------------

    internal fun renderImmediateCachedPass(): Boolean {
        if (!alive || tripId != null || _binding == null) return false
        val r = rf ?: return false
        if (!r.map.styleLoaded) return false
        val fastSnap = lastEvaluatedMapSnap
            ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(act)
            ?: return false
        applyLiveSnapshotOnMain(DeviceRegistry.snapshot(), fastSnap)
        return true
    }

    private fun renderLive() {
        if (!alive || tripId != null) return
        if (needsImmediateCachedRender) {
            if (renderImmediateCachedPass()) {
                needsImmediateCachedRender = false
            }
        }
        if (liveRenderJob?.isActive == true) {
            liveRenderPending = true
            return
        }
        liveRenderJob = viewLifecycleOwner.lifecycleScope.launch {
            do {
                liveRenderPending = false
                if (!alive || tripId != null) return@launch
                val appCtx = act.applicationContext
                val (devices, snap) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    org.tucsoncommunity.kokoho.posture.KokohoDirectory.ensureLoaded(appCtx)
                    val devs = DeviceRegistry.snapshot()
                    val s = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(appCtx)
                    devs to s
                }
                if (!alive || tripId != null || _binding == null) return@launch
                lastEvaluatedMapSnap = snap
                needsImmediateCachedRender = false
                applyLiveSnapshotOnMain(devices, snap)
            } while (liveRenderPending && alive)
        }
    }

    private fun applyLiveSnapshotOnMain(
        devices: List<DeviceRegistry.Snapshot>,
        snap: org.tucsoncommunity.kokoho.posture.PostureSnapshot
    ) {
        if (!alive || tripId != null || _binding == null) return
        val recording = TripRecorder.isRecording
        binding.recordButton.text = if (recording) "Stop recording" else "Record trace"
        val (accent, onAccent) = ChipStyle.accent(act)
        binding.recordButton.backgroundTintList = android.content.res.ColorStateList.valueOf(if (recording) 0xFFB3261E.toInt() else accent)
        val recordFg = if (recording) 0xFFFFFFFF.toInt() else onAccent
        binding.recordButton.setTextColor(recordFg)
        binding.recordButton.iconTint = android.content.res.ColorStateList.valueOf(recordFg)
        // Embedded: the round record button, red with a stop square while recording.
        binding.recordFab.backgroundTintList = android.content.res.ColorStateList.valueOf(if (recording) 0xFFB3261E.toInt() else accent)
        binding.recordFab.imageTintList = android.content.res.ColorStateList.valueOf(recordFg)
        binding.recordFab.setImageResource(if (recording) org.tucsoncommunity.kokoho.R.drawable.ic_car_stop else org.tucsoncommunity.kokoho.R.drawable.ic_record)
        binding.recordFab.contentDescription = if (recording) "Stop recording" else "Record trace"

        var drawn = emptyList<MapPin>()
        rf?.let { r -> r.safe("live") { drawn = r.drawLive(devices, snap) } }
        updateFilterCounts(devices)

        val positioned = devices.count { it.place != null }
        // Hidden with its X: stays hidden for this trace, comes back with the next one.
        val showRec = recording && TripRecorder.activeTripId != recBannerHiddenFor
        val download = when {
            downloadsHidden -> null
            bulkStatus() != null -> bulkStatus() // a camera download's progress wins
            System.currentTimeMillis() - org.tucsoncommunity.kokoho.alpr.AlprStore.lastAutoFailureAt < CAMERA_FAIL_SHOWN_MS ->
                "Couldn't download the cameras for this area (map server busy or offline) - retrying"
            else -> null
        }
        val cctv = rf?.cctvLine?.takeUnless { downloadsHidden }
        val status = when {
            download != null -> download
            Navigator.active && !showRec -> null // the guidance banner is the status
            // In the small pane the place card needs the room: the scan status is on the main screen above it anyway.
            embedded && nav?.cardShown == true && !showRec -> null
            !ScanForegroundService.isRunning -> null
            showRec -> {
                val mins = (System.currentTimeMillis() - TripRecorder.startedAt) / 60000
                String.format(
                    Locale.US, "● Recording %d:%02d · %s · %s (%d flagged)",
                    mins / 60, mins % 60, org.tucsoncommunity.kokoho.util.Units.trip(TripRecorder.distanceM), devicesLabel(TripRecorder.deviceCount()), TripRecorder.flaggedCount()
                )
            }
            positioned == 0 -> "Scanning · waiting for GPS to place devices"
            // On the main screen the device count is already in the status line above the map.
            embedded -> null
            else -> "Scanning · ${drawn.size} on map" + if (filter != DeviceFilter.ALL) " (${filter.label} only)" else ""
        }
        // The small pane has no height to spare (scale, credit, speed and buttons share it): one short line each.
        val lines = listOfNotNull(status, cctv?.let { if (embedded) shortCctv(it) else it })
        val text = lines.joinToString("\n")
        binding.statusText.text = text
        binding.statusText.maxLines = if (embedded) lines.size.coerceAtLeast(1) else Int.MAX_VALUE
        binding.statusText.ellipsize = if (embedded) android.text.TextUtils.TruncateAt.END else null
        // A small pane dragged very short: the round buttons stay usable, the status line gives way.
        val noRoom = embedded && rowCrowdsStatus(lines.size)
        binding.statusText.visibility = if (text.isEmpty() || noRoom || (immersive && !Navigator.active)) View.GONE else View.VISIBLE
        downloadShown = download != null || cctv != null
        val dismissable = (showRec || downloadShown) && binding.statusText.visibility == View.VISIBLE
        binding.statusDismiss.visibility = if (dismissable) View.VISIBLE else View.GONE
        binding.statusText.setPaddingRelative(binding.statusText.paddingStart, binding.statusText.paddingTop,
            ((if (dismissable) 48 else 12) * resources.displayMetrics.density).toInt(), binding.statusText.paddingBottom)
        updateGauge()
        binding.statusText.background.mutate().setTint(if (showRec) 0xFFB3261E.toInt() else 0xCC0B5C63.toInt())
    }

    private fun toggleRecording() {
        if (TripRecorder.isRecording) {
            val id = TripRecorder.activeTripId
            // Written in the app's scope: leaving the map (or rotating) mid-write must not lose the trace.
            val app = act.application as org.tucsoncommunity.kokoho.KokohoApp
            val ended = TripRecorder.detach()
            val saving = app.appScope.async { ended?.let { runCatching { TripRecorder.persist(app, it) } } }
            viewLifecycleOwner.lifecycleScope.launch {
                saving.await()
                refreshServiceLocation()
                val saved = id?.let { AppDatabase.getInstance(act).tripDao().get(it) }
                if (saved != null) {
                    MaterialAlertDialogBuilder(act)
                        .setTitle("Trace saved")
                        .setMessage(String.format(Locale.US, "%s\n%s · %s (%d flagged)",
                            saved.name, org.tucsoncommunity.kokoho.util.Units.trip(saved.distanceM), devicesLabel(saved.deviceCount), saved.flaggedCount))
                        .setPositiveButton("View") { _, _ -> openTrip(saved.id) }
                        .setNeutralButton("Export") { _, _ -> Exporter.showTripExport(act, saved.id) }
                        .setNegativeButton("Close", null)
                        .show()
                } else {
                    Toast.makeText(act, "Nothing recorded (no GPS fix)", Toast.LENGTH_LONG).show()
                }
                renderLive()
            }
            return
        }
        if (Permissions.missingRequired(act).isNotEmpty()) {
            Toast.makeText(act, "Grant location and nearby-devices first (Start scanning on the main screen)", Toast.LENGTH_LONG).show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (!ScanForegroundService.isRunning) {
                runCatching { ScanForegroundService.start(act) }
                delay(600)
            }
            TripRecorder.start(act)
            refreshServiceLocation()
            Toast.makeText(act, "Recording your trace - keeps going with the screen off", Toast.LENGTH_SHORT).show()
            renderLive()
        }
    }

    /** Tells the running service to switch location updates to trace mode (or back). */
    private fun refreshServiceLocation() {
        // Only a running scanner needs refreshing; sending it otherwise would start scanning.
        if (!ScanForegroundService.isRunning) return
        runCatching {
            act.startService(Intent(act, ScanForegroundService::class.java).setAction(ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }

    private fun openTrip(id: Long) {
        startActivity(Intent(act, MapActivity::class.java).putExtra(EXTRA_TRIP_ID, id))
    }

    // ---- Trip mode ------------------------------------------------------------------

    private fun loadTrip() {
        val id = tripId ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val dao = AppDatabase.getInstance(act).tripDao()
            val t = dao.get(id) ?: run { act.finish(); return@launch }
            trip = t
            val points = dao.points(id).map { it.lat to it.lon }
            val devices = dao.devices(id)
            val pings = dao.pings(id)
            if (!alive) return@launch
            val r = rf
            r?.safe("trip") {
                r.drawTrace(points, RfMap.PAST_TRACE_COLOR)
                r.drawPins(devices.filter { it.lat != null && filter.matches(it) }.map { it.toPin() })
                r.drawPings(pings)
            }
            val placed = devices.filter { it.lat != null }
            for ((f, chip) in filterChips) {
                val n = placed.count { f.matches(it) }
                chip.text = if (f == DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
            }
            val mins = ((t.endTime ?: System.currentTimeMillis()) - t.startTime) / 60000
            // A snapshot has no route: where its devices were, and how many.
            binding.statusText.text = if (t.snapshot) String.format(
                Locale.US, "%s\n%s · %s (%d flagged) · %d on the map",
                t.name, dateFmt.format(Date(t.startTime)), devicesLabel(t.deviceCount), t.flaggedCount, devices.count { it.lat != null }
            ) else String.format(
                Locale.US, "%s\n%s · %d:%02d · %s · %s (%d flagged)",
                t.name, dateFmt.format(Date(t.startTime)), mins / 60, mins % 60, org.tucsoncommunity.kokoho.util.Units.trip(t.distanceM),
                devicesLabel(t.deviceCount), t.flaggedCount
            )
            binding.statusText.background.mutate().setTint(0xCC1F5FBF.toInt())
            val all = points + devices.filter { it.lat != null }.map { it.lat!! to it.lon!! }
            val m = map
            if (all.isNotEmpty() && m != null && !centeredOnce) {
                centeredOnce = true
                binding.map.post {
                    if (!alive) return@post
                    r?.safe("frame") {
                        if (all.size == 1) m.jumpTo(all[0].first, all[0].second, MapStart.DEFAULT_ZOOM - ZOOM_SHIFT)
                        else m.fit(all, (48 * resources.displayMetrics.density).toInt())
                    }
                }
            }
        }
    }

    private fun TripDeviceEntity.toPin(): MapPin {
        val cat = Category.parse(category)
        return MapPin(
            mac, lat!!, lon!!, DeviceIntel.savedLabel(label, deviceType, vendor, mac), flagged,
            DeviceColors.forMatch(act, if (flagged) cat else null, confidence),
            buildString {
                append(mac)
                vendor?.let { append("\n").append(it) }
                DeviceIntel.savedType(deviceType, vendor, mac)?.takeIf { it != deviceType }?.let { append("\n").append(it) }
                if (cat != null) append("\n${cat.title} · ${Tier.of(confidence).label} $confidence%")
                evidence?.let { append("\n").append(it) }
                probedList.takeIf { it.isNotEmpty() }?.let { append("\nAsked for networks: ").append(it.joinToString(", ")) }
                append("\nStrongest signal here: $bestRssi dBm")
                append("\nHeard ${dateFmt.format(Date(firstSeen))}")
            }
        )
    }

    // ---- DeFlock downloads ----------------------------------------------------------------

    /** Status text while a DeFlock download runs, or null when none does. */
    private fun bulkStatus(): String? = when (val s = org.tucsoncommunity.kokoho.alpr.DeflockBulk.state) {
        is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.Downloading ->
            "Downloading plate cameras · ${s.detail.ifEmpty { "${s.done}/${s.total} regions" }} · ${s.found} found"
        is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.CheckingExtras ->
            "${s.cameras} plate cameras on the map · checking OpenStreetMap for more (up to 45 s)..."
        else -> null
    }

    /** Follows every DeFlock download (from here, Settings or the weekly refresh) with the progress bar. */
    private fun observeBulk() {
        stopObservingBulk = org.tucsoncommunity.kokoho.alpr.DeflockBulk.observe { s ->
            if (!alive) return@observe
            val bar = binding.downloadProgress
            when (s) {
                is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.Downloading -> {
                    if (bar.isIndeterminate) { bar.visibility = View.INVISIBLE; bar.isIndeterminate = false }
                    bar.visibility = View.VISIBLE
                    bar.setProgressCompat((s.fraction * 100).toInt(), true)
                }
                is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.CheckingExtras -> {
                    // DeFlock's cameras are saved: show them now; the bar keeps moving for the extras.
                    Prefs.setShowKnownAlpr(act, true)
                    rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }; refreshServiceLocation()
                    bar.visibility = View.INVISIBLE; bar.isIndeterminate = true; bar.visibility = View.VISIBLE
                }
                is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.Done -> {
                    bar.visibility = View.GONE
                    rf?.safe("static") { rf?.maybeRedrawStatic(force = true) }; refreshServiceLocation()
                }
                is org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.Failed -> {
                    bar.visibility = View.GONE
                }
                org.tucsoncommunity.kokoho.alpr.DeflockBulk.State.Idle -> bar.visibility = View.GONE
            }
            bulkStatus()?.let { binding.statusText.text = it; binding.statusText.visibility = View.VISIBLE }
        }
    }

    // ---- Menu ---------------------------------------------------------------------------

    /** Full screen: the action bar's menu. Embedded, the main screen's menu has the same items (Waze, Settings). */
    private fun setupMenu() {
        if (embedded) return
        act.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) = addMenuItems(menu)
            override fun onMenuItemSelected(menuItem: MenuItem) = onMenuItem(menuItem.itemId)
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    private fun addMenuItems(menu: Menu) {
        if (tripId != null) {
            menu.add(0, 1, 0, "Export trace...")
            menu.add(0, 2, 1, "Rename")
            menu.add(0, 3, 2, "Delete")
        } else {
            menu.add(0, 13, 1, "Check Waze now")
            menu.add(0, 14, 2, "Waze status")
            // The map's options live in Settings > Map.
            menu.add(0, 12, 0, "Map settings").apply {
                setIcon(org.tucsoncommunity.kokoho.R.drawable.ic_settings)
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
        }
    }

    private fun onMenuItem(itemId: Int): Boolean {
        val id = tripId
        return when (itemId) {
            1 -> { id?.let { Exporter.showTripExport(act, it) }; true }
            2 -> { id?.let { rename(it) }; true }
            3 -> { id?.let { confirmDelete(it) }; true }
            12 -> { openMapSettings(); true }
            13 -> { WazeUi.checkNow(act); true }
            14 -> { WazeUi.openStatus(act); true }
            else -> false
        }
    }

    private fun rename(id: Long) {
        val input = EditText(act).apply { setText(trip?.name ?: ""); setSelection(text.length) }
        MaterialAlertDialogBuilder(act)
            .setTitle("Rename trace")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    AppDatabase.getInstance(act).tripDao().rename(id, input.text.toString().trim().ifEmpty { "Trace" })
                    loadTrip()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(id: Long) {
        MaterialAlertDialogBuilder(act)
            .setTitle("Delete this trace?")
            .setMessage("The route and its device list are deleted from this phone.")
            .setPositiveButton("Delete") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    AppDatabase.getInstance(act).tripDao().delete(id)
                    act.finish()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

/** "1 device" / "3 devices". */
internal fun devicesLabel(n: Int) = if (n == 1) "1 device" else "$n devices"
