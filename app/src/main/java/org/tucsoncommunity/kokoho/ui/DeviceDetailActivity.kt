package org.tucsoncommunity.kokoho.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.EpistemicBadgeFormatter
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger
import org.tucsoncommunity.kokoho.posture.GalleryPhotoRecord
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDirectory
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoViews
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.usb.ProbeIntel
import org.tucsoncommunity.kokoho.util.applySystemBarInsets
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Unified Breadcrumb Details Activity (`v1.3.x`):
 *
 * Supports four navigable detail node types in one seamless breadcrumb stack:
 *  1. `Entity` (`kokoho:<uuid>`): Read-only highest-order dynamic title (`Suspected` / `Likely` / `Confirmed`),
 *     tap-to-expand photo carousel, 1/4-screen Map, coordinates, Witness/Report summary, and Constituent Devices list.
 *  2. `Device` (`device:<macOrFacet>`): Full constituent device telemetry (MAC/Frequency, OUI/Sub-block,
 *     802.11 TSF uptime `upSince`, capabilities, BLE company/service UUIDs, RSSI/SNR, probes).
 *  3. `Location` (`loc:<locationId>`): Title (type `Location`), address, unstructured description, and
 *     (when stationed personnel exist) a filterable table (`Full Name | Title | Agency | Suite`) with
 *     `Tab` / `Enter` autocomplete into independently dismissible `(✕)` filter pills.
 *  4. `Person` (`person:<personId>`): Structured person fields (blank when empty) plus tappable
 *     `Managed by` and `Manages` links when present.
 *
 * Navigation invariants:
 *  - `←` (or system Back) steps backward one breadcrumb; at root, returns to Map preserving selection.
 *  - `✕` dismisses the entire breadcrumb stack straight back to Map preserving selection.
 */
class DeviceDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MAC = "mac"
        private val RADIO_KEY = Regex("""^RADIO (\d+(?:\.\d+)?) MHz$""")

        fun radioHz(key: String): Long? =
            RADIO_KEY.find(key)?.groupValues?.get(1)?.toDoubleOrNull()?.let { Math.round(it * 1_000_000) }

        fun openLocation(activity: Context, locationId: String) {
            val key = KokohoDirectory.canonicalLocationId(locationId)
            if (activity is DeviceDetailActivity) {
                activity.pushNode(DetailNode.Location(key))
                return
            }
            activity.startActivity(
                Intent(activity, DeviceDetailActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_MAC, key)
            )
        }

        fun openPerson(activity: Context, personId: String) {
            val canonical = KokohoDirectory.canonicalPersonId(personId)
            if (activity is DeviceDetailActivity) {
                activity.pushNode(DetailNode.Person(canonical))
                return
            }
            val key = "person:$canonical"
            activity.startActivity(
                Intent(activity, DeviceDetailActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_MAC, key)
            )
        }
    }

    sealed class DetailNode {
        data class Entity(val uuid: String) : DetailNode()
        data class ConstituentDevice(val facetOrMac: String, val badge: EvidenceBadge? = null) : DetailNode()
        data class Location(val locationId: String) : DetailNode()
        data class Person(val personId: String) : DetailNode()
    }

    private val breadcrumbStack = ArrayDeque<DetailNode>()

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerHandle: KokohoJourneyUi.SubjourneyHeaderHandle
    lateinit var classificationText: TextView
        private set
    lateinit var headerSubtitleText: TextView
        private set
    lateinit var epistemicBadgeText: TextView
        private set
    lateinit var avatarImageView: ImageView
        private set
    lateinit var heroCarouselContainer: FrameLayout
        private set
    lateinit var heroPagerScroll: HorizontalScrollView
        private set
    lateinit var heroSlidesStrip: LinearLayout
        private set
    lateinit var heroQuickJumpPill: TextView
        private set
    lateinit var heroCounterPill: TextView
        private set
    lateinit var heroDotsRow: LinearLayout
        private set
    private lateinit var heroPrevBtn: TextView
    private lateinit var heroNextBtn: TextView
    lateinit var mapContainer: FrameLayout
        private set
    private lateinit var mapEmptyPlaceholder: TextView
    var currentHeroSlideIndex: Int = 0
        private set
    var currentHeroGalleryPhotos: List<GalleryPhotoRecord> = emptyList()
        private set
    private var lastHeroCarouselNodeKey: String? = null
    private var lastHeroCarouselPhotoCount: Int = 0
    private var heroSlideWidthPx: Int = 0
    private var activeAvatarBindId: String = ""
    private val activeHeroSlideBindIds = HashMap<Int, String>()
    private lateinit var bodyScroll: ScrollView
    private lateinit var bodyContent: LinearLayout
    internal var lastScrolledSectionTag: String? = null
        private set

    internal fun injectFetchedEntityDetailsForTest(
        uuid: String,
        details: KokohoHubClient.FetchedEntityDetails
    ) {
        val norm = KokohoSignatures.normalizeEntityId(uuid)
        fetchedEntityDetailsByUuid[uuid] = details
        if (norm.isNotBlank()) fetchedEntityDetailsByUuid[norm] = details
        fetchedEntityDetailsRequested.add(uuid)
        if (norm.isNotBlank()) fetchedEntityDetailsRequested.add(norm)
        if (!isFinishing && !isDestroyed) {
            renderCurrentNode()
        }
    }

    private fun scrollAndHighlightSection(target: View) {
        lastScrolledSectionTag = target.tag as? String
        target.post {
            val y = target.top.coerceAtLeast(0)
            bodyScroll.smoothScrollTo(0, y)
            target.animate().cancel()
            target.alpha = 0.72f
            target.animate().alpha(1.0f).setDuration(260L).start()
        }
    }

    private fun addAtAGlanceRow(card: LinearLayout, key: String, value: String, targetSection: View) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "at_a_glance_row:$key"
            isClickable = true
            isFocusable = true
            setPadding(dp(4), dp(6), dp(4), dp(6))
            setOnClickListener { scrollAndHighlightSection(targetSection) }
        }
        val keyTv = TextView(this).apply {
            text = key
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(dp(106), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val valTv = TextView(this).apply {
            text = value
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val jumpTv = TextView(this).apply {
            text = "↓"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
            setPadding(dp(8), 0, 0, 0)
        }
        row.addView(keyTv)
        row.addView(valTv)
        row.addView(jumpTv)
        card.addView(row)
    }

    private var mapEngine: MapEngine? = null
    private var rfMap: RfMap? = null
    private val mapLeaseOwnerId: String = "detail-${System.identityHashCode(this)}"
    private var mapTargetLat: Double = 32.2226
    private var mapTargetLon: Double = -110.9747
    private var mapTargetRadiusM: Int = 250
    private var mapTargetMinPrecisionRadiusM: Int? = null
    private var mapTargetLiveDriftRadiusM: Int? = null
    private var mapTargetColorArgb: Int = KokohoAgency.DHS_CBP.mapColorArgb
    private var mapTargetAgencyId: String = KokohoAgency.DHS_CBP.id
    private var mapTargetPinpointed: Boolean = false
    private var mapTargetShowDot: Boolean = true
    private var mapTargetIsFacility: Boolean = false
    private var mapTargetIsAircraft: Boolean = false
    private var mapTargetIsDirectoryLocation: Boolean = false
    private var mapTargetLabel: String = ""
    private var mapTargetIconKind: MapIcons.BadgeIconKind = MapIcons.BadgeIconKind.CAR
    private var mapTargetTrackPoints: List<Pair<Double, Double>> = emptyList()
    private var unregisterTrustListener: (() -> Unit)? = null
    private var lastIntelAccess: Boolean = false
    private var createdDarkUi: Boolean = true
    private var lastRenderedEntitySig: String? = null
    private val fetchedEntityDetailsByUuid = HashMap<String, org.tucsoncommunity.kokoho.posture.KokohoHubClient.FetchedEntityDetails>()
    private val fetchedEntityDetailsRequested = HashSet<String>()

    private var pendingPhotoCallback: ((String) -> Unit)? = null
    private val pickPhotoLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            encodeUriToDataUrl(uri)?.let { encoded ->
                pendingPhotoCallback?.invoke(encoded)
            }
        }
    }

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

        override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KokohoSignatures.ensureLoaded(this)
        KokohoDirectory.ensureLoaded(this)
        createdDarkUi = KokohoJourneyUi.isDarkUi(this)

        val rawKey = intent.getStringExtra(EXTRA_MAC)?.trim()
        if (rawKey.isNullOrEmpty()) {
            finish()
            return
        }

        FieldTelemetryLogger.recordUserInteraction(
            context = this,
            action = "OPEN_DETAILS",
            targetKey = rawKey
        )

        val initialNode = parseInitialNode(rawKey)
        breadcrumbStack.push(initialNode)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateBreadcrumbBack()
            }
        })

        val runtimePosture = org.tucsoncommunity.kokoho.runtime.KokohoRuntime.postureFlow.value
        val statusBgColor = if (runtimePosture.evaluatedAtMs > 0L) {
            runtimePosture.color.colorArgb
        } else {
            KokohoPostureEngine.peekLatestSnapshot()?.color?.colorArgb ?: PostureColor.GREEN.colorArgb
        }
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(statusBgColor)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.applySystemBarInsets()

        headerHandle = KokohoJourneyUi.createSubjourneyHeader(
            activity = this,
            initialTitle = "Details",
            showCloseAll = true,
            onBack = { navigateBreadcrumbBack() },
            onCloseAll = { finish() },
            menuItemsProvider = { buildContextMenuForCurrentNode() }
        )
        rootLayout.addView(headerHandle.root)

        // Shared Top Identity Banner (Read-Only Highest-Order Title + Optional Tappable Photo/Avatar)
        val identityBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        avatarImageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52)).apply {
                marginEnd = dp(12)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        classificationText = TextView(this).apply {
            textSize = 22f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        headerSubtitleText = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFDE68A.toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        }
        epistemicBadgeText = TextView(this).apply {
            tag = "epistemic_status_badge"
            textSize = 11.5f
            letterSpacing = 0.05f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(5)
            }
        }
        titleCol.addView(classificationText)
        titleCol.addView(headerSubtitleText)
        titleCol.addView(epistemicBadgeText)
        identityBanner.addView(avatarImageView)
        identityBanner.addView(titleCol)
        rootLayout.addView(identityBanner)

        // Shared Hero Carousel (Slide 0 = Interactive Map + "Go to Map"; Slides 1..N = Entity Photos)
        val quarterScreenPx = (resources.displayMetrics.heightPixels / 4).coerceAtLeast(dp(190))
        heroSlideWidthPx = resources.displayMetrics.widthPixels.coerceAtLeast(dp(320))
        heroCarouselContainer = FrameLayout(this).apply {
            tag = "hero_carousel_container"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                quarterScreenPx
            )
            setBackgroundColor(KokohoJourneyUi.surfaceBg(this@DeviceDetailActivity))
        }

        heroPagerScroll = object : HorizontalScrollView(this) {
            private var downX = 0f
            private var downScrollX = 0

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                // Keep Slide 0 map gestures conflict-free; swipe freely across photo slides (1..N).
                if (currentHeroGalleryPhotos.isEmpty() || currentHeroSlideIndex == 0) {
                    return false
                }
                if (ev.action == MotionEvent.ACTION_DOWN) {
                    downX = ev.x
                    downScrollX = scrollX
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (currentHeroGalleryPhotos.isEmpty() || currentHeroSlideIndex == 0) {
                    return false
                }
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downScrollX = scrollX
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val w = heroSlideWidthPx.coerceAtLeast(width).coerceAtLeast(1)
                        val deltaX = scrollX - downScrollX
                        val totalSlides = 1 + currentHeroGalleryPhotos.size
                        val target = when {
                            deltaX > w * 0.18f -> (currentHeroSlideIndex + 1).coerceAtMost(totalSlides - 1)
                            deltaX < -w * 0.18f -> (currentHeroSlideIndex - 1).coerceAtLeast(0)
                            else -> kotlin.math.round(scrollX.toFloat() / w.toFloat()).toInt().coerceIn(0, totalSlides - 1)
                        }
                        selectHeroSlide(target, smooth = true)
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            tag = "hero_carousel_pager"
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        heroSlidesStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mapContainer = FrameLayout(this).apply {
            tag = "hero_slide_map"
            layoutParams = LinearLayout.LayoutParams(
                heroSlideWidthPx,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(KokohoJourneyUi.surfaceBg(this@DeviceDetailActivity))
        }
        mapEmptyPlaceholder = TextView(this).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this@DeviceDetailActivity,
                "Awaiting GPS fix",
                "Esperando senal GPS"
            )
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        mapContainer.addView(mapEmptyPlaceholder)

        heroSlidesStrip.addView(mapContainer)
        heroPagerScroll.addView(heroSlidesStrip)
        heroCarouselContainer.addView(heroPagerScroll)

        // Top-left Quick-Jump Corner Pill ("Map (→)" when on a photo, "Photos (←)" when on Map)
        heroQuickJumpPill = TextView(this).apply {
            tag = "hero_quick_jump_pill"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = KokohoJourneyUi.pillDrawable(
                this@DeviceDetailActivity,
                0xCC0F172A.toInt(),
                0x99FFFFFF.toInt(),
                radiusDp = 999
            )
            setPadding(dp(12), dp(6), dp(12), dp(6))
            elevation = dp(6).toFloat()
            visibility = View.GONE
            setOnClickListener {
                if (currentHeroGalleryPhotos.isEmpty()) return@setOnClickListener
                if (currentHeroSlideIndex == 0) {
                    selectHeroSlide(1, smooth = true)
                } else {
                    selectHeroSlide(0, smooth = true)
                }
            }
        }
        heroCarouselContainer.addView(
            heroQuickJumpPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                marginStart = dp(10)
                topMargin = dp(10)
            }
        )

        // Top-right Slide Counter Pill ("Photo 1 / N")
        heroCounterPill = TextView(this).apply {
            tag = "hero_counter_pill"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = KokohoJourneyUi.pillDrawable(
                this@DeviceDetailActivity,
                0xCC0F172A.toInt(),
                0x66FFFFFF,
                radiusDp = 999
            )
            setPadding(dp(10), dp(5), dp(10), dp(5))
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }
        heroCarouselContainer.addView(
            heroCounterPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                marginEnd = dp(10)
                topMargin = dp(10)
            }
        )

        // Subtle Left/Right Step Chevrons
        heroPrevBtn = TextView(this).apply {
            tag = "hero_prev_btn"
            text = "‹"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = KokohoJourneyUi.pillDrawable(this@DeviceDetailActivity, 0x880F172A.toInt(), 0x55FFFFFF)
            elevation = dp(5).toFloat()
            visibility = View.GONE
            setOnClickListener {
                if (currentHeroSlideIndex > 0) selectHeroSlide(currentHeroSlideIndex - 1, smooth = true)
            }
        }
        heroNextBtn = TextView(this).apply {
            tag = "hero_next_btn"
            text = "›"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = KokohoJourneyUi.pillDrawable(this@DeviceDetailActivity, 0x880F172A.toInt(), 0x55FFFFFF)
            elevation = dp(5).toFloat()
            visibility = View.GONE
            setOnClickListener {
                val maxIdx = currentHeroGalleryPhotos.size
                if (currentHeroSlideIndex < maxIdx) selectHeroSlide(currentHeroSlideIndex + 1, smooth = true)
            }
        }
        heroCarouselContainer.addView(
            heroPrevBtn,
            FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = dp(8)
            }
        )
        heroCarouselContainer.addView(
            heroNextBtn,
            FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER_VERTICAL or Gravity.END).apply {
                marginEnd = dp(8)
            }
        )

        // Bottom Pagination Dots (distinct blue square dot for Map, round dots for photos)
        heroDotsRow = LinearLayout(this).apply {
            tag = "hero_dots_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = KokohoJourneyUi.pillDrawable(this@DeviceDetailActivity, 0x990F172A.toInt(), 0x44FFFFFF)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }
        heroCarouselContainer.addView(
            heroDotsRow,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(8)
            }
        )

        heroCarouselContainer.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val newW = (right - left).coerceAtLeast(0)
            val oldW = (oldRight - oldLeft).coerceAtLeast(0)
            if (newW > 0 && newW != oldW && newW != heroSlideWidthPx) {
                heroSlideWidthPx = newW
                for (i in 0 until heroSlidesStrip.childCount) {
                    val child = heroSlidesStrip.getChildAt(i)
                    val lp = child.layoutParams
                    if (lp != null && lp.width != newW) {
                        lp.width = newW
                        child.layoutParams = lp
                    }
                }
                heroPagerScroll.post {
                    heroPagerScroll.scrollTo(currentHeroSlideIndex * heroSlideWidthPx, 0)
                }
            }
        }
        rootLayout.addView(heroCarouselContainer)

        runCatching {
            MapSurfaceLease.acquireDetailSurface(mapLeaseOwnerId) { releaseMiniMap() }
            val engine = MapEngine.create(this)
            mapContainer.addView(
                engine.view,
                0,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            val openOnLiveMapOverlay = TextView(this).apply {
                tag = "hero_go_to_map_btn"
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this@DeviceDetailActivity,
                    "Go to Map",
                    "Ver en el Mapa"
                )
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(KokohoJourneyUi.onAccentFill(this@DeviceDetailActivity))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = KokohoJourneyUi.pillDrawable(
                    this@DeviceDetailActivity,
                    KokohoJourneyUi.accentFill(this@DeviceDetailActivity),
                    if (KokohoJourneyUi.isDarkUi(this@DeviceDetailActivity)) 0xFFFDE68A.toInt() else 0xFFB45309.toInt()
                )
                elevation = dp(6).toFloat()
                setOnClickListener { jumpToLiveMap() }
            }
            mapContainer.addView(
                openOnLiveMapOverlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    rightMargin = dp(12)
                    bottomMargin = dp(10)
                }
            )
            engine.onCreate(savedInstanceState)
            mapEngine = engine
            engine.whenReady {
                if (isFinishing || isDestroyed || mapEngine !== engine) return@whenReady
                engine.setMinZoom(2.0)
                val map = RfMap(this, engine).also { rfMap = it }
                engine.jumpTo(mapTargetLat, mapTargetLon, zoomForRadius(mapTargetRadiusM))
                map.loadStyle(dark = org.tucsoncommunity.kokoho.util.Prefs.resolveEffectiveDark(this)) {
                    if (!isFinishing && !isDestroyed) redrawMiniMap()
                }
            }
        }

        bodyScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        bodyContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(28))
        }
        bodyScroll.addView(bodyContent)
        rootLayout.addView(bodyScroll)

        setContentView(rootLayout)
        lastIntelAccess = DeviceTrustManager.hasIntelligenceAccess(this)
        val selfRef = java.lang.ref.WeakReference(this)
        unregisterTrustListener = DeviceTrustManager.addTrustStateListener {
            val act = selfRef.get()
            if (act == null || act.isDestroyed || act.isFinishing) {
                unregisterTrustListener?.invoke()
                unregisterTrustListener = null
            } else {
                val nowIntel = DeviceTrustManager.hasIntelligenceAccess(act)
                if (nowIntel != act.lastIntelAccess) {
                    act.lastIntelAccess = nowIntel
                    val top = act.breadcrumbStack.peek()
                    if (top is DetailNode.Person || top is DetailNode.Location || top is DetailNode.Entity) {
                        act.renderCurrentNode()
                    }
                }
            }
        }
        renderCurrentNode()
        observeActiveEntityUpdates()
    }

    private fun observeActiveEntityUpdates() {
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.ensureInitialized(applicationContext)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.postureFlow.collect { snap ->
                        if (!isDestroyed && !isFinishing && snap.evaluatedAtMs > 0L) {
                            rootLayout.setBackgroundColor(snap.color.colorArgb)
                        }
                    }
                }
                launch {
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.entitiesFlow.collect { entities ->
                        if (isDestroyed || isFinishing) return@collect
                        val top = breadcrumbStack.peek() as? DetailNode.Entity ?: return@collect
                        val normTarget = KokohoSignatures.normalizeEntityId(top.uuid)
                        val updated = entities.firstOrNull {
                            KokohoSignatures.normalizeEntityId(it.uuid).equals(normTarget, ignoreCase = true)
                        } ?: return@collect
                        val sig = entityRenderSignature(updated)
                        if (sig != lastRenderedEntitySig) {
                            lastRenderedEntitySig = sig
                            renderCurrentNode()
                        }
                    }
                }
            }
        }
    }

    private fun entityRenderSignature(threat: EvaluatedThreat): String {
        val witnessTs = KokohoSignatures.getWitnessReport(this, threat.uuid, approvedOnly = false)?.updatedAtMs ?: 0L
        val evidSig = threat.evidenceSources.joinToString(",") { "${it.facetKey}:${it.detail}:${it.lastSeenMs}" }
        return "${threat.uuid}|${threat.label}|${threat.agency.id}|${threat.posture.name}|${threat.updatedAtMs}|${threat.lat}|${threat.lon}|${threat.uncertaintyRadiusM}|$witnessTs|$evidSig"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val rawKey = intent.getStringExtra(EXTRA_MAC)?.trim()
        if (!rawKey.isNullOrEmpty()) {
            pushNode(parseInitialNode(rawKey))
        }
    }

    override fun onStart() {
        super.onStart()
        runCatching { mapEngine?.onStart() }
    }

    override fun onResume() {
        super.onResume()
        if (KokohoJourneyUi.isDarkUi(this) != createdDarkUi) {
            recreate()
            return
        }
        runCatching { mapEngine?.onResume() }
    }

    override fun onPause() {
        runCatching { mapEngine?.onPause() }
        super.onPause()
    }

    override fun onStop() {
        runCatching { mapEngine?.onStop() }
        super.onStop()
    }

    private fun releaseMiniMap() {
        MapSurfaceLease.releaseDetailSurface(mapLeaseOwnerId)
        val engine = mapEngine
        val map = rfMap
        rfMap = null
        mapEngine = null
        if (engine != null) {
            runCatching { engine.onPause() }
            runCatching { engine.onStop() }
        }
        if (map != null) {
            runCatching { map.destroy() }
        }
        if (engine != null) {
            runCatching { engine.onDestroy() }
        }
        if (::mapContainer.isInitialized) {
            runCatching { mapContainer.removeAllViews() }
        }
    }

    override fun onDestroy() {
        unregisterTrustListener?.invoke()
        unregisterTrustListener = null
        releaseMiniMap()
        super.onDestroy()
    }

    private fun jumpToLiveMap(explicitUuid: String? = null, explicitLat: Double? = null, explicitLon: Double? = null) {
        val current = breadcrumbStack.peek()
        val resolvedUuid = explicitUuid ?: when (current) {
            is DetailNode.Entity -> current.uuid
            is DetailNode.Location -> current.locationId
            else -> intent.getStringExtra(EXTRA_MAC)?.let { KokohoSignatures.normalizeEntityId(it) }.orEmpty()
        }
        val lat = explicitLat ?: mapTargetLat
        val lon = explicitLon ?: mapTargetLon
        val launchIntent = android.content.Intent(this, org.tucsoncommunity.kokoho.MainActivity::class.java).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (resolvedUuid.isNotBlank()) {
                putExtra(org.tucsoncommunity.kokoho.MainActivity.EXTRA_FOCUS_ENTITY_UUID, resolvedUuid)
            }
            if (lat.isFinite() && lon.isFinite()) {
                putExtra(org.tucsoncommunity.kokoho.MainActivity.EXTRA_FOCUS_LAT, lat)
                putExtra(org.tucsoncommunity.kokoho.MainActivity.EXTRA_FOCUS_LON, lon)
            }
        }
        startActivity(launchIntent)
        finish()
    }

    private fun parseInitialNode(rawKey: String): DetailNode = when {
        rawKey.startsWith("loc:", ignoreCase = true) -> DetailNode.Location(KokohoDirectory.canonicalLocationId(rawKey))
        rawKey.startsWith("person:", ignoreCase = true) -> DetailNode.Person(KokohoDirectory.canonicalPersonId(rawKey))
        rawKey.startsWith("device:", ignoreCase = true) -> DetailNode.ConstituentDevice(rawKey.substring(7).trim())
        rawKey.startsWith("kokoho:", ignoreCase = true) -> DetailNode.Entity(KokohoSignatures.normalizeEntityId(rawKey))
        KokohoDirectory.locationById(this, rawKey) != null -> DetailNode.Location(KokohoDirectory.canonicalLocationId(rawKey))
        else -> {
            // Direct MAC or radio key: check if an entity exists, otherwise open ConstituentDevice
            val threat = KokohoPostureEngine.findThreatByUuid(this, rawKey)
            if (threat != null) DetailNode.Entity(threat.uuid)
            else DetailNode.ConstituentDevice(rawKey)
        }
    }

    fun pushNode(node: DetailNode) {
        if (breadcrumbStack.peek() == node) return
        breadcrumbStack.push(node)
        bodyScroll.scrollTo(0, 0)
        renderCurrentNode()
    }

    fun navigateBreadcrumbBack() {
        if (breadcrumbStack.size > 1) {
            breadcrumbStack.pop()
            bodyScroll.scrollTo(0, 0)
            renderCurrentNode()
        } else {
            finish()
        }
    }

    private fun renderCurrentNode() {
        val current = breadcrumbStack.peek() ?: run {
            finish()
            return
        }
        headerHandle.closeAllButton.visibility = View.VISIBLE
        headerSubtitleText.text = ""
        headerSubtitleText.visibility = View.GONE
        epistemicBadgeText.text = ""
        epistemicBadgeText.visibility = View.GONE
        bodyContent.removeAllViews()

        when (current) {
            is DetailNode.Entity -> renderEntityNode(current.uuid)
            is DetailNode.ConstituentDevice -> renderDeviceNode(current.facetOrMac, current.badge)
            is DetailNode.Location -> renderLocationNode(current.locationId)
            is DetailNode.Person -> renderPersonNode(current.personId)
        }
    }

    // -------------------------------------------------------------------------
    // HERO CAROUSEL HELPERS (Slide 0 = Map, Slides 1..N = Entity Photos)
    // -------------------------------------------------------------------------
    private fun resolveEntityGalleryPhotos(
        uuid: String,
        remoteDetails: KokohoHubClient.FetchedEntityDetails?,
        witness: WitnessReportRecord?
    ): List<GalleryPhotoRecord> {
        val byKey = LinkedHashMap<String, GalleryPhotoRecord>()
        val seenInline = HashSet<String>()
        val hubPhotos = (remoteDetails?.galleryPhotos.orEmpty() + KokohoHubClient.galleryPhotosForEntity(uuid))
        for (p in hubPhotos) {
            val k = p.dedupKey()
            if (k.isEmpty() || byKey.containsKey(k)) continue
            byKey[k] = p
            p.inlineDataUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { seenInline += it }
        }
        val witnessLabel = listOfNotNull(
            witness?.vehicleColor?.takeIf { it.isNotBlank() },
            witness?.vehicleMake?.takeIf { it.isNotBlank() },
            witness?.vehicleModel?.takeIf { it.isNotBlank() },
            witness?.plateNumber?.takeIf { it.isNotBlank() }?.let { "Plate $it" },
            witness?.agentName?.takeIf { it.isNotBlank() }
        ).joinToString(" ").trim()
        for (raw in witness?.allPhotos().orEmpty()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed in seenInline) continue
            val rec = GalleryPhotoRecord.fromInlineDataUrl(
                dataUrl = trimmed,
                capturedAtMs = witness?.updatedAtMs ?: 0L,
                label = witnessLabel,
                targetKey = uuid
            )
            val k = rec.dedupKey()
            if (k.isNotEmpty() && !byKey.containsKey(k)) {
                byKey[k] = rec
                seenInline += trimmed
            }
        }
        return byKey.values
            .withIndex()
            .sortedWith(compareByDescending<IndexedValue<GalleryPhotoRecord>> { it.value.capturedAtMs }.thenBy { it.index })
            .map { it.value }
    }

    private fun configureHeroCarousel(
        nodeKey: String,
        photos: List<GalleryPhotoRecord>,
        hasMapLocation: Boolean
    ) {
        val prevNodeKey = lastHeroCarouselNodeKey
        val prevPhotoCount = lastHeroCarouselPhotoCount
        lastHeroCarouselNodeKey = nodeKey
        lastHeroCarouselPhotoCount = photos.size
        currentHeroGalleryPhotos = photos

        if (!hasMapLocation && photos.isEmpty()) {
            heroCarouselContainer.visibility = View.GONE
            mapContainer.visibility = View.GONE
            currentHeroSlideIndex = 0
            return
        }

        heroCarouselContainer.visibility = View.VISIBLE
        mapContainer.visibility = View.VISIBLE
        mapEmptyPlaceholder.visibility = if (hasMapLocation) View.GONE else View.VISIBLE

        val slideW = heroCarouselContainer.width.takeIf { it > 0 }
            ?: heroSlideWidthPx.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels.coerceAtLeast(dp(320))
        heroSlideWidthPx = slideW
        mapContainer.layoutParams = LinearLayout.LayoutParams(slideW, ViewGroup.LayoutParams.MATCH_PARENT)

        // Remove any previous photo slides (keep Slide 0 = mapContainer attached so MapView never detaches!)
        while (heroSlidesStrip.childCount > 1) {
            heroSlidesStrip.removeViewAt(heroSlidesStrip.childCount - 1)
        }
        activeHeroSlideBindIds.clear()

        val capFmt = SimpleDateFormat("MMM d · HH:mm", Locale.US)
        for ((idx, photo) in photos.withIndex()) {
            val slideFrame = FrameLayout(this).apply {
                tag = "hero_photo_slide_${idx + 1}"
                isClickable = true
                isFocusable = true
                setBackgroundColor(0xFF0B111E.toInt())
                layoutParams = LinearLayout.LayoutParams(slideW, ViewGroup.LayoutParams.MATCH_PARENT)
                setOnClickListener {
                    KokohoJourneyUi.showPhotoCarouselModal(
                        context = this@DeviceDetailActivity,
                        galleryPhotos = currentHeroGalleryPhotos,
                        initialIndex = idx
                    )
                }
            }

            val iv = ImageView(this).apply {
                tag = "hero_photo_image_${idx + 1}"
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            slideFrame.addView(iv)

            val inlineRef = photo.inlineDataUrl?.takeIf { it.isNotBlank() }
            val thumbRef = photo.effectiveThumbRef()
            val bindId = "hero_${idx}_${photo.dedupKey()}"
            activeHeroSlideBindIds[idx] = bindId
            if (inlineRef != null) {
                val bmp = KokohoJourneyUi.decodeDataUrlBitmap(inlineRef, maxSidePx = 640, context = this)
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                }
            } else if (thumbRef.isNotBlank()) {
                KokohoHubClient.fetchMediaBitmap(this, thumbRef, fullRes = false) { bmp ->
                    if (bmp != null && !isFinishing && !isDestroyed && activeHeroSlideBindIds[idx] == bindId) {
                        iv.setImageBitmap(bmp)
                    }
                }
            }

            val captionParts = ArrayList<String>(2)
            if (photo.capturedAtMs > 0L) captionParts += capFmt.format(Date(photo.capturedAtMs))
            if (photo.label.isNotBlank()) captionParts += photo.label.trim()
            if (captionParts.isNotEmpty()) {
                val scrim = FrameLayout(this).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.BOTTOM_TOP,
                        intArrayOf(0xCC070B12.toInt(), 0x00070B12)
                    )
                    setPadding(dp(12), dp(14), dp(12), dp(30))
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM
                    )
                }
                val capTv = TextView(this).apply {
                    tag = "hero_photo_caption_${idx + 1}"
                    text = captionParts.joinToString(" · ")
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                scrim.addView(capTv)
                slideFrame.addView(scrim)
            }
            heroSlidesStrip.addView(slideFrame)
        }

        // Default landing slide: Index 1 (Photo 1) when entity has >= 1 photo, Index 0 (Map) when no photos.
        val isNewNode = prevNodeKey != nodeKey
        val photosJustArrived = prevPhotoCount == 0 && photos.isNotEmpty()
        val targetSlide = when {
            photos.isEmpty() -> 0
            isNewNode || photosJustArrived -> 1
            else -> currentHeroSlideIndex.coerceIn(0, photos.size)
        }
        rebuildHeroDots()
        selectHeroSlide(targetSlide, smooth = false)
    }

    private fun rebuildHeroDots() {
        heroDotsRow.removeAllViews()
        val photoCount = currentHeroGalleryPhotos.size
        if (photoCount <= 0) {
            heroDotsRow.visibility = View.GONE
            return
        }
        heroDotsRow.visibility = View.VISIBLE
        val totalSlides = 1 + photoCount
        for (idx in 0 until totalSlides) {
            val dot = View(this).apply {
                tag = "hero_dot_$idx"
                isClickable = true
                isFocusable = true
                setOnClickListener { selectHeroSlide(idx, smooth = true) }
            }
            heroDotsRow.addView(dot)
        }
    }

    fun selectHeroSlide(index: Int, smooth: Boolean = true) {
        val totalSlides = 1 + currentHeroGalleryPhotos.size
        val clamped = index.coerceIn(0, (totalSlides - 1).coerceAtLeast(0))
        currentHeroSlideIndex = clamped
        val targetX = clamped * heroSlideWidthPx.coerceAtLeast(1)
        if (smooth) {
            heroPagerScroll.smoothScrollTo(targetX, 0)
        } else {
            heroPagerScroll.scrollTo(targetX, 0)
        }
        heroPagerScroll.post {
            if (!isFinishing && !isDestroyed && currentHeroSlideIndex == clamped) {
                val w = heroCarouselContainer.width.takeIf { it > 0 } ?: heroSlideWidthPx
                if (w > 0) heroPagerScroll.scrollTo(clamped * w, 0)
            }
        }
        updateHeroChrome()
    }

    private fun updateHeroChrome() {
        val photoCount = currentHeroGalleryPhotos.size
        if (photoCount <= 0) {
            heroQuickJumpPill.visibility = View.GONE
            heroCounterPill.visibility = View.GONE
            heroDotsRow.visibility = View.GONE
            heroPrevBtn.visibility = View.GONE
            heroNextBtn.visibility = View.GONE
            return
        }
        val idx = currentHeroSlideIndex.coerceIn(0, photoCount)
        heroQuickJumpPill.visibility = View.VISIBLE
        heroCounterPill.visibility = View.VISIBLE
        heroDotsRow.visibility = View.VISIBLE

        if (idx == 0) {
            heroQuickJumpPill.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "Photos (←)",
                "Fotos (←)"
            )
            heroCounterPill.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "Map",
                "Mapa"
            )
        } else {
            heroQuickJumpPill.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "Map (→)",
                "Mapa (→)"
            )
            heroCounterPill.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "Photo $idx / $photoCount",
                "Foto $idx / $photoCount"
            )
        }

        heroPrevBtn.visibility = if (idx > 0) View.VISIBLE else View.GONE
        heroNextBtn.visibility = if (idx < photoCount) View.VISIBLE else View.GONE

        for (i in 0 until heroDotsRow.childCount) {
            val dot = heroDotsRow.getChildAt(i)
            val isActive = i == idx
            if (i == 0) {
                // Distinct blue square dot for Slide 0 (Map)
                val wPx = if (isActive) dp(12) else dp(8)
                val hPx = dp(8)
                dot.layoutParams = LinearLayout.LayoutParams(wPx, hPx).apply {
                    marginEnd = dp(6)
                }
                dot.background = GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColor(if (isActive) 0xFF38BDF8.toInt() else 0x8838BDF8.toInt())
                    if (isActive) setStroke(dp(1), Color.WHITE)
                }
            } else {
                // Round dot for Photo slides; active pill elongated & highlighted
                val wPx = if (isActive) dp(16) else dp(7)
                val hPx = dp(7)
                dot.layoutParams = LinearLayout.LayoutParams(wPx, hPx).apply {
                    if (i < heroDotsRow.childCount - 1) marginEnd = dp(5)
                }
                dot.background = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(if (isActive) 0xFFFDE68A.toInt() else 0x88FFFFFF.toInt())
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. ENTITY DETAILS VIEW
    // -------------------------------------------------------------------------
    private fun renderEntityNode(uuid: String) {
        headerHandle.titleView.text = if (breadcrumbStack.size > 1) "Entity Details (${breadcrumbStack.size})" else "Entity Details"
        val nowMs = System.currentTimeMillis()
        val threat = org.tucsoncommunity.kokoho.runtime.KokohoRuntime.findEntity(uuid)
            ?: KokohoPostureEngine.findThreatByUuid(this, uuid, nowMs)
            ?: KokohoEntityLedger.findByUuid(this, uuid)
        lastRenderedEntitySig = threat?.let { entityRenderSignature(it) }
        val cachedTrack = org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedFlightTracks()
            .filter { it.entityUuid.equals(uuid, ignoreCase = true) }
            .maxByOrNull { it.endedAtMs }
        val trendSummary = org.tucsoncommunity.kokoho.posture.KokohoHubClient.trendSummaryForEntity(uuid)
        val cachedTrendCard = org.tucsoncommunity.kokoho.posture.KokohoHubClient.derivedCardForEntity(uuid)
        val cachedTrendFacets = org.tucsoncommunity.kokoho.posture.KokohoHubClient.facetsForEntity(uuid)
        val remoteDetails = fetchedEntityDetailsByUuid[uuid]
        if (fetchedEntityDetailsRequested.add(uuid)) {
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchEntityDetails(this, uuid) { fetched ->
                if (fetched != null && !isFinishing && !isDestroyed) {
                    fetchedEntityDetailsByUuid[uuid] = fetched
                    val cur = breadcrumbStack.peek()
                    if (cur is DetailNode.Entity && cur.uuid.equals(uuid, ignoreCase = true)) {
                        renderCurrentNode()
                    }
                }
            }
        }
        val witness = KokohoSignatures.getWitnessReport(this, uuid, approvedOnly = false)
            ?: remoteDetails?.approvedWitness
        val galleryPhotos = resolveEntityGalleryPhotos(uuid, remoteDetails, witness)

        val localeCode = org.tucsoncommunity.kokoho.posture.KokohoLocale.getLocaleCode(this)
        val graphEntity = org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.findEntity(uuid, nowMs, localeCode)
        val isDroneHint = threat?.isDrone == true ||
            threat?.agency == KokohoAgency.DRONE ||
            graphEntity?.whatCode.equals("DRONE", ignoreCase = true) ||
            trendSummary?.whatCode.equals("DRONE", ignoreCase = true) ||
            cachedTrendCard?.subjectKindHint.equals("DRONE", ignoreCase = true) ||
            witness?.subjectKind.equals("DRONE", ignoreCase = true)
        val witnessAgency = witness
            ?.takeIf { it.isSighting }
            ?.agencyCode
            ?.let { KokohoAgency.fromCode(it) }
            ?.takeUnless { isDroneHint && (it == KokohoAgency.UNKNOWN || it == KokohoAgency.SUSPICIOUS) }
        val threatFacets = threat?.evidenceSources?.map { it.facetKey }.orEmpty()
        val isExoneratedAuthority = threat != null &&
            KokohoWitnessStore.isFacetExonerated(this, threatFacets, threat.hardwareIdentifier, threat.uuid)
        val isFalsePosWitness = isExoneratedAuthority ||
            (witness != null && witness.reportKind.equals("FALSE_POSITIVE", ignoreCase = true))
        val confirmedHwAgency = if (!isFalsePosWitness && threat != null) {
            KokohoWitnessStore.lookupConfirmedAuthorityForFacets(this, threatFacets, threat.hardwareIdentifier, threat.uuid)
                ?.agencyCode?.let { KokohoAgency.fromCode(it) }
                ?.takeIf { it != KokohoAgency.UNKNOWN && it != KokohoAgency.SUSPICIOUS }
                ?: KokohoSignatures.lookupConfirmedAgencyForThreat(this, threat)
        } else {
            null
        }
        val agency = witnessAgency
            ?: confirmedHwAgency
            ?: threat?.agency
            ?: graphEntity?.agencyCode?.let { KokohoAgency.fromCode(it) }
            ?: trendSummary?.category?.let { KokohoAgency.fromCode(it) }
            ?: cachedTrack?.category?.let { KokohoAgency.fromCode(it) }
            ?: KokohoAgency.UNKNOWN
        val highestTitle = when {
            threat != null -> KokohoSignatures.formatHighestOrderTitle(threat, witness)
            witness != null && KokohoSignatures.hasConfirmingReport(witness) -> {
                val sub = witness.agentName.ifBlank { witness.vehicleNumber.ifBlank { witness.accessoryKind.ifBlank { agency.friendlyLabel } } }
                "Confirmed ${agency.friendlyLabel}: $sub"
            }
            graphEntity != null && graphEntity.displayTitle.isNotBlank() -> graphEntity.displayTitle
            trendSummary != null && trendSummary.label.isNotBlank() -> trendSummary.label
            cachedTrack != null && cachedTrack.label.isNotBlank() -> cachedTrack.label
            cachedTrack != null -> "${agency.friendlyLabel} Aircraft"
            agency == KokohoAgency.SUSPICIOUS -> "Suspicious Unknown Vehicle"
            agency == KokohoAgency.UNKNOWN -> "Unattributed Detection"
            else -> "Suspected ${agency.friendlyLabel}"
        }

        val trackAnchor = cachedTrack?.points?.lastOrNull()
        val lat = threat?.lat ?: witness?.lat ?: trackAnchor?.first ?: trendSummary?.estimatedLat?.takeIf { it.isFinite() }
        val lon = threat?.lon ?: witness?.lon ?: trackAnchor?.second ?: trendSummary?.estimatedLon?.takeIf { it.isFinite() }
        val isAirOrTrack = !isDroneHint && (
            threat?.isAircraft == true ||
                cachedTrendCard?.subjectKindHint.equals("AIRCRAFT", ignoreCase = true) ||
                remoteDetails?.derivedCard?.subjectKindHint.equals("AIRCRAFT", ignoreCase = true) ||
                trendSummary?.primaryFacetKey?.startsWith("adsb:", ignoreCase = true) == true ||
                trendSummary?.primaryFacetKey?.startsWith("icao:", ignoreCase = true) == true ||
                (threat == null && cachedTrack != null && agency != KokohoAgency.DRONE)
            )
        val isDroneEntity = isDroneHint || agency == KokohoAgency.DRONE
        val isHelicopterEntity = isAirOrTrack && (
            threat?.isHelicopter == true ||
                KokohoSignatures.isHelicopterAirframe(null, agency.id, highestTitle, agency)
            )
        val gravatarWhatCode = when {
            isDroneEntity -> "DRONE"
            isHelicopterEntity -> "HELICOPTER"
            isAirOrTrack -> "FIXED_WING"
            threat?.whatCode?.isNotBlank() == true -> threat.whatCode
            graphEntity?.whatCode?.isNotBlank() == true -> graphEntity.whatCode
            trendSummary?.whatCode?.isNotBlank() == true -> trendSummary.whatCode
            witness?.subjectKind?.isNotBlank() == true -> witness.subjectKind
            cachedTrendCard?.subjectKindHint?.isNotBlank() == true -> cachedTrendCard.subjectKindHint
            else -> "EQUIPPED_VEHICLE"
        }
        val gravatarHint = listOfNotNull(
            witness?.vehicleBodyType,
            witness?.vehicleMake,
            witness?.vehicleModel,
            threat?.derivedCard?.whatResolution,
            cachedTrendCard?.whatResolution,
            highestTitle
        ).joinToString(" ").takeIf { it.isNotBlank() }

        classificationText.text = highestTitle
        avatarImageView.visibility = View.VISIBLE
        val avatarSizePx = dp(52)
        val firstGallery = galleryPhotos.firstOrNull()
        val avatarBindTag = "avatar_${uuid}_${firstGallery?.dedupKey().orEmpty()}"
        activeAvatarBindId = avatarBindTag
        val gravatarBmp = KokohoViews.renderOntologicalGravatarBitmap(
            context = this,
            agency = agency,
            whatCode = gravatarWhatCode,
            bodyOrAirframeHint = gravatarHint,
            sizePx = avatarSizePx
        )
        if (firstGallery == null) {
            avatarImageView.setImageBitmap(gravatarBmp)
        } else if (!firstGallery.inlineDataUrl.isNullOrBlank()) {
            avatarImageView.setImageBitmap(
                KokohoViews.renderAgentAvatarBitmap(
                    context = this,
                    entityUuid = uuid,
                    photoDataUrl = firstGallery.inlineDataUrl,
                    sizePx = avatarSizePx,
                    agency = agency,
                    whatCode = gravatarWhatCode,
                    bodyOrAirframeHint = gravatarHint
                )
            )
        } else {
            avatarImageView.setImageBitmap(gravatarBmp)
            val thumbRef = firstGallery.effectiveThumbRef()
            if (thumbRef.isNotBlank()) {
                KokohoHubClient.fetchMediaBitmap(this, thumbRef, fullRes = false) { bmp ->
                    if (bmp != null && !isFinishing && !isDestroyed && activeAvatarBindId == avatarBindTag) {
                        val cropped = CaptureOrientationGeometry.centerCropToFill(bmp, avatarSizePx, avatarSizePx)
                        avatarImageView.setImageBitmap(cropped)
                    }
                }
            }
        }
        avatarImageView.setOnClickListener {
            if (galleryPhotos.isNotEmpty()) {
                KokohoJourneyUi.showPhotoCarouselModal(this, galleryPhotos, 0)
            } else {
                Toast.makeText(this, "No photos attached yet. Use Submit Report to attach photos.", Toast.LENGTH_SHORT).show()
            }
        }

        // Epistemic Status Badge in Identity Banner (`SUSPECTED · 58%`, `CORROBORATED · 84%`, `CONFIRMED`, `EXONERATED`)
        val cachedEpistemic = KokohoHubClient.epistemicStatusForEntity(uuid)
        val explicitEpistemic = EpistemicBadgeFormatter.normalizeStatus(
            remoteDetails?.epistemicStatus
                ?: threat?.epistemicStatus
                ?: cachedEpistemic.first
        )
        val explicitWeight = remoteDetails?.suspicionWeight
            ?: threat?.suspicionWeight
            ?: cachedEpistemic.second
        val effectiveConfForBadge = when {
            witness != null && witness.isSighting && witness.confidencePct > 0 -> witness.confidencePct.coerceIn(0, 100)
            else -> threat?.combinedConfidence ?: witness?.confidencePct ?: 90
        }
        val isConfirmedByEvidence = !isFalsePosWitness && (
            (witness != null && witness.isSighting && witness.isApproved) ||
                explicitEpistemic.equals("CONFIRMED", ignoreCase = true) ||
                confirmedHwAgency != null ||
                threat?.let { KokohoSignatures.isExactEvidenceConfirmed(it, witness) } == true
            )
        val derivedEpistemic = when {
            isExoneratedAuthority -> "EXONERATED"
            witness != null && witness.reportKind.equals("FALSE_POSITIVE", ignoreCase = true) && witness.isApproved -> "EXONERATED"
            isConfirmedByEvidence -> "CONFIRMED"
            witness != null && witness.isSighting -> {
                if (explicitEpistemic == "CONFIRMED") "CONFIRMED" else "SUSPECTED"
            }
            explicitEpistemic != null -> explicitEpistemic
            (remoteDetails?.corroborationCount ?: threat?.evidenceSources?.size ?: 0) >= 2 &&
                agency != KokohoAgency.UNKNOWN && agency != KokohoAgency.SUSPICIOUS -> "CORROBORATED"
            agency == KokohoAgency.SUSPICIOUS || agency == KokohoAgency.UNKNOWN -> "SUSPECTED"
            else -> null
        }
        val epistemicSpec = EpistemicBadgeFormatter.format(
            epistemicStatus = derivedEpistemic,
            suspicionWeight = explicitWeight ?: witness?.suspicionRating,
            fallbackPct = if (derivedEpistemic == "SUSPECTED" || derivedEpistemic == "CORROBORATED") effectiveConfForBadge else null
        )
        if (epistemicSpec != null) {
            epistemicBadgeText.text = epistemicSpec.label
            epistemicBadgeText.setTextColor(epistemicSpec.inkArgb)
            epistemicBadgeText.background = KokohoJourneyUi.pillDrawable(
                this,
                epistemicSpec.bgArgb,
                epistemicSpec.borderArgb
            )
            epistemicBadgeText.visibility = View.VISIBLE
        } else {
            epistemicBadgeText.text = ""
            epistemicBadgeText.visibility = View.GONE
        }

        mapTargetIconKind = when {
            threat?.whatCode.equals("FACILITY", ignoreCase = true) -> MapIcons.BadgeIconKind.CAR
            isDroneEntity -> MapIcons.BadgeIconKind.DRONE
            isHelicopterEntity -> MapIcons.BadgeIconKind.HELICOPTER
            isAirOrTrack -> MapIcons.BadgeIconKind.SMALL_PLANE
            threat?.whatCode.equals("AGENT", ignoreCase = true) ||
                threat?.whatCode.equals("BODYCAM", ignoreCase = true) ||
                (threat == null && witness?.subjectKind.equals("AGENT", ignoreCase = true)) ->
                MapIcons.BadgeIconKind.AGENT
            else -> MapIcons.BadgeIconKind.CAR
        }
        mapTargetTrackPoints = cachedTrack?.points?.takeIf { it.size >= 2 }
            ?.let { org.tucsoncommunity.kokoho.online.PoliceAircraft.chaikinSmooth(it, 2) }
            .orEmpty()
        if (lat != null && lon != null) {
            mapTargetLat = lat
            mapTargetLon = lon
            mapTargetRadiusM = threat?.uncertaintyRadiusM ?: if (cachedTrack != null) 25 else 40
            mapTargetMinPrecisionRadiusM = threat?.effectiveMinPrecisionRadiusM(mapTargetRadiusM)
            mapTargetLiveDriftRadiusM = if (threat != null && witness == null && threat.isEligibleForLiveDriftRing(nowMs, mapTargetRadiusM)) {
                threat.liveDriftRadiusM
            } else {
                null
            }
            mapTargetColorArgb = agency.mapColorArgb
            mapTargetAgencyId = agency.id
            mapTargetPinpointed = if (threat != null) {
                threat.spatialResolution == org.tucsoncommunity.kokoho.posture.SpatialResolution.PINPOINT
            } else {
                cachedTrack != null
            }
            mapTargetIsFacility = threat?.whatCode.equals("FACILITY", ignoreCase = true)
            mapTargetIsAircraft = isAirOrTrack && !isDroneEntity
            mapTargetIsDirectoryLocation = false
            mapTargetShowDot = mapTargetIsFacility || if (threat != null) {
                threat.spatialResolution != org.tucsoncommunity.kokoho.posture.SpatialResolution.OBSERVER_RING
            } else {
                true
            }
            mapTargetLabel = highestTitle
            redrawMiniMap()
        }
        configureHeroCarousel(
            nodeKey = "entity:$uuid",
            photos = galleryPhotos,
            hasMapLocation = lat != null && lon != null
        )

        if (lat != null && lon != null) {
            val viewOnMapBtn = KokohoJourneyUi.secondaryActionButton(
                this,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "View on Map", "Ver en el Mapa")
            ) {
                jumpToLiveMap(uuid, lat, lon)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            bodyContent.addView(viewOnMapBtn)
        }

        // Unified Entity Summary Card (joins Position & Confidence with Derived Entity Resolution)
        val updatedMs = threat?.updatedAtMs
            ?: witness?.updatedAtMs
            ?: cachedTrack?.endedAtMs?.takeIf { it > 0L }
            ?: trendSummary?.lastSeenMs?.takeIf { it > 0L }
            ?: nowMs
        val ageText = KokohoPostureEngine.formatStalenessAge(nowMs - updatedMs)
        val accText = KokohoPostureEngine.formatAccuracyRadius(
            this,
            threat?.uncertaintyRadiusM
                ?: trendSummary?.uncertaintyRadiusM?.toInt()?.takeIf { it > 0 }
                ?: if (cachedTrack != null) 25 else 40
        )
        val confirmedEvidence = isConfirmedByEvidence
        val confPct = when {
            confirmedEvidence -> 100
            witness != null && witness.isSighting && witness.confidencePct > 0 -> witness.confidencePct.coerceIn(0, 100)
            else -> threat?.combinedConfidence ?: 90
        }

        val isStandaloneBleRadio = threat?.let { org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.isStandaloneBluetoothTacticalRadio(it) } == true ||
            graphEntity?.whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
            trendSummary?.whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
            cachedTrendFacets.any { it.startsWith("hw:kit:radio:", ignoreCase = true) }

        val resolvedDerivedCard = threat?.derivedCard
            ?: graphEntity?.derivedCard
            ?: remoteDetails?.derivedCard
            ?: cachedTrendCard
            ?: run {
                val isUnattr = agency == KokohoAgency.UNKNOWN || agency == KokohoAgency.SUSPICIOUS || agency == KokohoAgency.DRONE
                val whatFallback = when {
                    isStandaloneBleRadio -> "Tactical Radio (Bluetooth)"
                    isDroneEntity -> KokohoPostureEngine.defaultDroneLabelForThreatLevel(threat?.threatLevel ?: 2)
                    isAirOrTrack && mapTargetIconKind == MapIcons.BadgeIconKind.HELICOPTER -> "Helicopter"
                    isAirOrTrack -> "Fixed-Wing Aircraft"
                    witness?.subjectKind.equals("AGENT", ignoreCase = true) -> "Agent"
                    witness?.subjectKind.equals("FACILITY", ignoreCase = true) -> "Facility"
                    else -> "Equipped Vehicle"
                }
                val whoFallback = when {
                    witness != null && witness.isSighting && !isUnattr -> "${agency.shortName} (Clamped 100%)"
                    isUnattr -> "Unattributed · Suspicious"
                    else -> "${agency.shortName} (${confPct}%)"
                }
                val identFallback = witness?.plateNumber?.takeIf { it.isNotBlank() }?.let { pn ->
                    if (witness.plateState.isNotBlank()) "${witness.plateState.uppercase()} ${pn.uppercase()}" else pn.uppercase()
                } ?: witness?.vehicleNumber?.takeIf { it.isNotBlank() }
                org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo(
                    whatResolution = whatFallback,
                    whoResolution = whoFallback,
                    subjectKindHint = when {
                        isStandaloneBleRadio -> "TACTICAL_RADIO"
                        isDroneEntity -> "DRONE"
                        isAirOrTrack -> "AIRCRAFT"
                        whatFallback == "Agent" -> "AGENT"
                        whatFallback == "Facility" -> "FACILITY"
                        else -> "VEHICLE"
                    },
                    agencyPillsHint = if (isUnattr) emptyList() else listOf(agency.id),
                    derivedMake = witness?.vehicleMake?.takeIf { it.isNotBlank() },
                    derivedModel = witness?.vehicleModel?.takeIf { it.isNotBlank() },
                    derivedIdentifier = identFallback,
                    kinematicState = if (cachedTrack != null) "Archived Track" else "Active",
                    affirmingEmittersCount = (threat?.evidenceSources?.size ?: 1).coerceAtLeast(1),
                    affirmingSummary = if (witness != null) "1 Witness Report" else "1 Signal",
                    constituentEmitterKeys = threat?.evidenceSources?.map { it.facetKey }.orEmpty()
                )
            }

        val isSpanishHeader = org.tucsoncommunity.kokoho.posture.KokohoLocale.isSpanish(this)
        val primaryWifiName = when {
            isAirOrTrack || isDroneEntity || isStandaloneBleRadio -> null
            threat != null -> org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.extractPrimaryWifiName(
                threat = threat,
                isSpanish = isSpanishHeader
            ) ?: org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.extractPrimaryWifiNameFromParts(
                evidenceRefs = resolvedDerivedCard.evidenceRefs,
                descriptors = resolvedDerivedCard.evidenceDescriptors,
                evidenceSources = threat.evidenceSources,
                extraFacets = cachedTrendFacets + resolvedDerivedCard.constituentEmitterKeys,
                hardwareIdentifier = threat.hardwareIdentifier,
                recurrenceSummary = threat.recurrenceSummary,
                isSpanish = isSpanishHeader
            )
            else -> org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.extractPrimaryWifiNameFromParts(
                evidenceRefs = resolvedDerivedCard.evidenceRefs,
                descriptors = resolvedDerivedCard.evidenceDescriptors,
                extraFacets = cachedTrendFacets + resolvedDerivedCard.constituentEmitterKeys,
                isSpanish = isSpanishHeader
            )
        }
        if (!primaryWifiName.isNullOrBlank()) {
            headerSubtitleText.text = org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.formatWifiNameLabel(
                wifiName = primaryWifiName,
                isSpanish = isSpanishHeader
            )
            headerSubtitleText.visibility = View.VISIBLE
        } else {
            headerSubtitleText.text = ""
            headerSubtitleText.visibility = View.GONE
        }

        // Concise Field-First At-a-Glance Strip (populated below once target sections are created;
        // tapping any row smoothly scrolls straight to its detailed section below).
        val atAGlanceCard = buildCard().apply { tag = "section_at_a_glance" }
        addCardHeader(
            atAGlanceCard,
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "AT A GLANCE", "RESUMEN RAPIDO")
        )
        bodyContent.addView(atAGlanceCard)

        val derivedCardView = buildCard().apply { tag = "section_entity_summary" }
        addCardHeader(
            derivedCardView,
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "ENTITY SUMMARY",
                "RESUMEN DE ENTIDAD"
            )
        )
        val coordLine = if (lat != null && lon != null) {
            String.format(Locale.US, "%.5f, %.5f  (Tap to copy)", lat, lon)
        } else {
            "Proximity only (awaiting GPS fix)"
        }
        val coordTv = TextView(this).apply {
            text = coordLine
            textSize = 14.5f
            typeface = Typeface.MONOSPACE
            setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
            setPadding(0, 0, 0, dp(6))
            setOnClickListener {
                if (lat != null && lon != null) copyToClipboard("Coordinates", String.format(Locale.US, "%.5f, %.5f", lat, lon))
            }
        }
        derivedCardView.addView(coordTv)

        addKeyValueRow(
            derivedCardView,
            "Entity Type",
            if (isStandaloneBleRadio) "Tactical Radio (Bluetooth)" else resolvedDerivedCard.whatResolution.ifBlank { "Equipped Vehicle" }
        )

        val hasAttributedSightingReport = witness != null && witness.isSighting &&
            agency != KokohoAgency.UNKNOWN && agency != KokohoAgency.SUSPICIOUS
        val isUnconfirmedOrSuspicious = !hasAttributedSightingReport && (witness == null || !witness.isSighting) && (
            agency == KokohoAgency.SUSPICIOUS ||
                agency == KokohoAgency.UNKNOWN ||
                resolvedDerivedCard.whoResolution.contains("Unattributed", ignoreCase = true) ||
                !confirmedEvidence
            )
        val affiliationText = when {
            hasAttributedSightingReport -> {
                val dept = witness.department.trim()
                val baseName = if (dept.isNotEmpty() &&
                    !agency.fullName.contains(dept, ignoreCase = true) &&
                    !agency.shortName.equals(dept, ignoreCase = true)
                ) {
                    "${agency.fullName} ($dept)"
                } else {
                    agency.fullName
                }
                val pendingLabel = KokohoLocale.t(this, "Pending Review", "Pendiente de revisión")
                if (witness.isApproved) baseName else "$baseName ($pendingLabel)"
            }
            agency == KokohoAgency.SUSPICIOUS ||
                agency == KokohoAgency.UNKNOWN ||
                (!confirmedEvidence && resolvedDerivedCard.whoResolution.contains("Unattributed", ignoreCase = true)) -> "Unattributed · Suspicious"
            confirmedEvidence && resolvedDerivedCard.whoResolution.contains("Unattributed", ignoreCase = true) -> agency.fullName
            resolvedDerivedCard.whoResolution.isNotBlank() -> resolvedDerivedCard.whoResolution
            else -> agency.fullName
        }
        val entityFacets = (threat?.evidenceSources?.map { it.facetKey }.orEmpty() + resolvedDerivedCard.constituentEmitterKeys).distinct()
        val savedFeedback = KokohoSignatures.getSuspicionFeedback(this, uuid, threat?.aircraftHex, entityFacets)
        val affiliationRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val affKeyTv = TextView(this).apply {
            text = "Affiliation"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(dp(132), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val affValWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val affValTv = TextView(this).apply {
            text = if (!hasAttributedSightingReport && savedFeedback != null) {
                String.format(Locale.US, "%s (%+.1f)", affiliationText, savedFeedback.weight)
            } else {
                affiliationText
            }
            textSize = 14f
            setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        affValWrap.addView(affValTv)
        if (!hasAttributedSightingReport && (isUnconfirmedOrSuspicious || savedFeedback != null)) {
            val thumbsBubble = KokohoJourneyUi.buildThumbsSurveyBubbleButton(
                context = this,
                hasSavedFeedback = savedFeedback != null
            ) {
                KokohoReportWizard.openSuspicionSurveyModal(
                    activity = this,
                    entityUuid = uuid,
                    initialAgency = agency,
                    lat = lat,
                    lon = lon,
                    isAirborneHint = isAirOrTrack && !isDroneEntity,
                    isDroneHint = isDroneEntity,
                    initialDerivedCard = resolvedDerivedCard,
                    initialObservedAtMs = updatedMs
                ) {
                    renderCurrentNode()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            }
            affValWrap.addView(thumbsBubble)
        }
        affiliationRow.addView(affKeyTv)
        affiliationRow.addView(affValWrap)
        derivedCardView.addView(affiliationRow)

        val allEntityFacets = ArrayList<String>().apply {
            threat?.evidenceSources?.forEach { add(it.facetKey) }
            addAll(cachedTrendFacets)
            addAll(resolvedDerivedCard.constituentEmitterKeys)
            resolvedDerivedCard.evidenceDescriptors.forEach { add(it.facetKey) }
        }
        fun facetVal(vararg prefixes: String): String? {
            for (raw in allEntityFacets) {
                val ft = raw.trim()
                val fl = ft.lowercase(java.util.Locale.US)
                for (p in prefixes) {
                    if (fl.startsWith(p)) {
                        val v = ft.substring(p.length).trim()
                        if (v.isNotEmpty()) return v
                    }
                }
            }
            return null
        }

        val makeModelJoined = listOfNotNull(
            witness?.vehicleMake?.trim()?.takeIf { it.isNotEmpty() } ?: resolvedDerivedCard.derivedMake,
            witness?.vehicleModel?.trim()?.takeIf { it.isNotEmpty() } ?: resolvedDerivedCard.derivedModel
        )
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
        val witnessPlateIdent = witness?.plateNumber?.trim()?.takeIf { it.isNotEmpty() }?.let { pn ->
            val st = witness.plateState.trim().uppercase(Locale.US)
            if (st.isNotEmpty()) "$st ${pn.uppercase(Locale.US)}" else pn.uppercase(Locale.US)
        }
        val primaryIdent = witnessPlateIdent
            ?: threat?.activePlate?.takeIf { it.isNotBlank() }
            ?: graphEntity?.activePlate?.takeIf { it.isNotBlank() }
            ?: resolvedDerivedCard.derivedIdentifier?.takeIf { it.isNotBlank() }
            ?: facetVal("adsb:tail:")
        val resolvedOwner = witness?.ownerName?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedDerivedCard.derivedOwner?.trim()?.takeIf { it.isNotEmpty() }
            ?: facetVal("air:owner:")
        val resolvedCallsign = witness?.callsign?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedDerivedCard.derivedCallsign?.trim()?.takeIf { it.isNotEmpty() }
            ?: facetVal("air:callsign:", "adsb:callsign:", "call:")
        val resolvedIcaoType = witness?.icaoType?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedDerivedCard.derivedIcaoType?.trim()?.takeIf { it.isNotEmpty() }
            ?: facetVal("air:model:", "air:type:")
        val resolvedIcaoHex = threat?.aircraftHex?.trim()?.takeIf { it.isNotEmpty() }
            ?: facetVal("adsb:icao:", "icao:")?.uppercase(java.util.Locale.US)
        val matchSource = facetVal("air:match_source:")
        val regKind = facetVal("air:reg_kind:")?.lowercase(java.util.Locale.US)?.replace('_', ' ')
            ?.replaceFirstChar { it.uppercaseChar() }

        if (isAirOrTrack && !isDroneEntity) {
            if (!primaryIdent.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "Tail / Registration", primaryIdent.uppercase(java.util.Locale.US))
            }
            if (!resolvedOwner.isNullOrBlank()) {
                val ownerDisp = if (!regKind.isNullOrBlank() && !resolvedOwner.contains(regKind, ignoreCase = true)) {
                    "$resolvedOwner ($regKind)"
                } else {
                    resolvedOwner
                }
                addKeyValueRow(derivedCardView, "Registered Owner", ownerDisp)
            }
            val airTypeDisp = when {
                makeModelJoined.isNotBlank() && !resolvedIcaoType.isNullOrBlank() &&
                    !makeModelJoined.contains(resolvedIcaoType, ignoreCase = true) ->
                    "$makeModelJoined ($resolvedIcaoType)"
                makeModelJoined.isNotBlank() -> makeModelJoined
                !resolvedIcaoType.isNullOrBlank() -> resolvedIcaoType
                else -> ""
            }
            if (airTypeDisp.isNotBlank()) {
                addKeyValueRow(derivedCardView, "Aircraft", airTypeDisp)
            }
            if (!resolvedCallsign.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "Callsign", resolvedCallsign.uppercase(java.util.Locale.US))
            }
            if (!resolvedIcaoHex.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "ICAO Hex", resolvedIcaoHex)
            }
            val flightParts = ArrayList<String>()
            val altAgl = threat?.altAglFt?.toInt()
                ?: trendSummary?.altAglFt?.toInt()
                ?: cachedTrack?.altAglFt?.toInt()
                ?: facetVal("air:alt_ft_agl:")?.toIntOrNull()
            val altMsl = threat?.altitudeFtAgl ?: facetVal("air:alt_ft_msl:")?.toIntOrNull()
            if (altAgl != null && altAgl >= 0) {
                flightParts += "%,d ft AGL".format(java.util.Locale.US, altAgl)
            } else if (altMsl != null && altMsl > 0) {
                flightParts += "%,d ft MSL".format(java.util.Locale.US, altMsl)
            }
            val gsKt = facetVal("air:gs_kt:")?.toIntOrNull()
                ?: (threat?.aircraftSpeedMps ?: trendSummary?.speedMps ?: cachedTrack?.speedMps)
                    ?.takeIf { it.isFinite() && it > 0.5 }
                    ?.let { (it * 1.943844).toInt() }
            if (gsKt != null && gsKt > 0) {
                flightParts += "$gsKt kt"
            }
            val phaseRaw = threat?.flightPhase
                ?: trendSummary?.flightPhase
                ?: cachedTrack?.flightPhase
                ?: facetVal("air:flight_phase:")
            if (!phaseRaw.isNullOrBlank()) {
                val prettyPhase = phaseRaw.trim().lowercase(java.util.Locale.US)
                    .split('_')
                    .joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
                flightParts += prettyPhase
            }
            if (flightParts.isNotEmpty()) {
                addKeyValueRow(derivedCardView, "Flight Profile", flightParts.joinToString(" · "))
            }
            if (!matchSource.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "Attribution Basis", matchSource)
            }
        } else {
            if (!primaryWifiName.isNullOrBlank()) {
                addKeyValueRow(
                    derivedCardView,
                    if (isSpanishHeader) "Nombre Wi-Fi" else "Wi-Fi name",
                    primaryWifiName
                )
            }
            if (makeModelJoined.isNotBlank()) {
                addKeyValueRow(derivedCardView, "Make / Model", makeModelJoined)
            }
            if (!primaryIdent.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "Identifier / Plate", primaryIdent)
            }
            if (!resolvedOwner.isNullOrBlank()) {
                addKeyValueRow(derivedCardView, "Owner / Operator", resolvedOwner)
            }
            val priorPlatesList = (threat?.priorPlates.orEmpty() + graphEntity?.priorPlates.orEmpty())
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(primaryIdent, ignoreCase = true) }
                .distinct()
            if (priorPlatesList.isNotEmpty()) {
                addKeyValueRow(derivedCardView, "Prior Plates", priorPlatesList.joinToString(", "))
            }
            threat?.altitudeFtAgl?.let { altFt ->
                addKeyValueRow(derivedCardView, "Altitude", if (isDroneEntity) "$altFt ft AGL" else "$altFt ft MSL")
            }
        }
        addKeyValueRow(derivedCardView, "Accuracy", accText)
        addKeyValueRow(derivedCardView, "Last Detected", ageText)
        val confStatusLabel = when {
            witness != null && witness.isSighting && !witness.isApproved ->
                KokohoLocale.t(this, "Pending Review", "Pendiente de revisión")
            else -> KokohoSignatures.epistemicPrefix(confPct, witness, evidenceConfirmedBefore = confirmedEvidence)
        }
        addKeyValueRow(derivedCardView, "Confidence", "$confPct% ($confStatusLabel)")
        val allCaps = (threat?.capabilities.orEmpty() + remoteDetails?.capabilities.orEmpty())
            .filter { cap ->
                val l = cap.trim().lowercase(Locale.US)
                l.isNotEmpty() &&
                    l != "mobile vehicle (co-moving tpms)" &&
                    l != "fixed / pole infrastructure" &&
                    !(isStandaloneBleRadio && (l == "tactical rf" || l == "vehicle tpms"))
            }
            .distinct()
        if (allCaps.isNotEmpty()) {
            addKeyValueRow(derivedCardView, "Capabilities", allCaps.joinToString(" · "))
        }
        bodyContent.addView(derivedCardView)

        // Witness / Report Card + Linked Person Record
        var repCardRef: LinearLayout? = null
        if (witness != null) {
            val repCard = buildCard().apply { tag = "section_field_report" }
            repCardRef = repCard
            val headerLabel = when (witness.reportKind) {
                "FALSE_POSITIVE" -> "FALSE POSITIVE REPORT"
                "SUSPICION_FEEDBACK" -> "SUSPICION FEEDBACK"
                "BUG" -> "BUG REPORT"
                else -> if (witness.isApproved) "CONFIRMED FIELD REPORT" else "FIELD REPORT (PENDING SYNC)"
            }
            addCardHeader(repCard, headerLabel)
            if (witness.agentName.isNotBlank()) addKeyValueRow(repCard, "Agent", witness.agentName)
            if (witness.titleOrRole.isNotBlank()) addKeyValueRow(repCard, "Title / Role", witness.titleOrRole)
            if (witness.badgeNumber.isNotBlank()) addKeyValueRow(repCard, "Badge #", witness.badgeNumber)
            if (witness.vehicleNumber.isNotBlank()) addKeyValueRow(repCard, "Vehicle / Fleet #", witness.vehicleNumber)
            if (witness.plateNumber.isNotBlank()) addKeyValueRow(repCard, "Plate / Tail #", witness.plateNumber)
            if (witness.accessoryKind.isNotBlank() && !(isDroneEntity && witness.accessoryKind.equals("Other Tactical Kit", ignoreCase = true))) {
                addKeyValueRow(repCard, "Accessory", witness.accessoryKind)
            }
            if (witness.notes.isNotBlank()) addKeyValueRow(repCard, "Notes", witness.notes)

            val linkedPid = witness.personId
            val linkedPerson = if (DeviceTrustManager.hasIntelligenceAccess(this)) {
                linkedPid?.let { KokohoDirectory.personById(this, it) }
            } else {
                null
            }
            if (linkedPerson != null) {
                val personBtn = KokohoJourneyUi.secondaryActionButton(
                    this,
                    "Open Person Profile: ${linkedPerson.fullName}  ▸"
                ) {
                    pushNode(DetailNode.Person(linkedPerson.personId))
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                repCard.addView(personBtn)
            }
            bodyContent.addView(repCard)
        }

        // Submit / Adjust Report Action Button
        val submitReportBtn = KokohoJourneyUi.primaryActionButton(this, "Submit Report") {
            KokohoJourneyUi.showActionSheetModal(
                this,
                "Submit Report",
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem("Confirm/Adjust") {
                        openWizardFromDetails(
                            KokohoReportWizard.Mode.CONFIRM_ADJUST,
                            uuid,
                            agency,
                            lat,
                            lon,
                            isAirborneHint = isAirOrTrack && !isDroneEntity,
                            isDroneHint = isDroneEntity,
                            initialDerivedCard = resolvedDerivedCard,
                            initialObservedAtMs = updatedMs
                        )
                    },
                    KokohoJourneyUi.SubjourneyMenuItem("Bug Report") {
                        openWizardFromDetails(KokohoReportWizard.Mode.BUG_REPORT, uuid, agency, lat, lon)
                    }
                )
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        bodyContent.addView(submitReportBtn)

        // Retroactive Link to Entity quick action for SUSPECTED / visual / face-only / unattributed entities
        val isVisualOrUnlinkedEntity = derivedEpistemic == "SUSPECTED" ||
            agency == KokohoAgency.SUSPICIOUS ||
            agency == KokohoAgency.UNKNOWN ||
            threat == null ||
            allEntityFacets.any {
                it.startsWith("visual:", ignoreCase = true) ||
                    it.startsWith("face:", ignoreCase = true) ||
                    it.startsWith("photo:", ignoreCase = true) ||
                    it.startsWith("plate:", ignoreCase = true)
            } ||
            (threat.evidenceSources.isEmpty() && galleryPhotos.isNotEmpty())
        if (isVisualOrUnlinkedEntity) {
            val linkBtn = KokohoJourneyUi.secondaryActionButton(
                this,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Link to Entity", "Vincular a Entidad")
            ) {
                showLinkToEntityModal(uuid, lat, lon)
            }.apply {
                tag = "btn_link_to_entity"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            bodyContent.addView(linkBtn)
        }

        // Contributing Evidence Section - definition-driven Ontology v3 renderer sectioned by Tier
        val devicesCard = buildCard().apply { tag = "section_contributing_evidence" }
        derivedCardView.setOnClickListener {
            scrollAndHighlightSection(devicesCard)
        }

        // Populate concise Field-First At-a-Glance rows (3 to 5 highest-specificity populated fields;
        // zero empty rows; tapping any row smoothly scrolls straight to its detailed section below).
        run {
            val macRegex = Regex("\\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\\b")
            val rssiRegex = Regex("(-\\d{2,3})\\s*dBm", RegexOption.IGNORE_CASE)
            val evidenceDetailsText = buildString {
                threat?.recurrenceSummary?.let { append(it).append(' ') }
                threat?.evidenceSources?.forEach { append(it.facetKey).append(' ').append(it.detail).append(' ') }
                allEntityFacets.forEach { append(it).append(' ') }
            }
            val extractedMac = threat?.hardwareIdentifier?.takeIf { macRegex.containsMatchIn(it) }
                ?: allEntityFacets.firstNotNullOfOrNull { f -> macRegex.find(f)?.groupValues?.get(1) }
                ?: macRegex.find(evidenceDetailsText)?.groupValues?.get(1)
            val peakRssiDbm = rssiRegex.findAll(evidenceDetailsText)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()
            val sightingsCount = (threat?.sightingCount ?: 0).coerceAtLeast(0)
            val nearbyFacilityName = if (lat != null && lon != null &&
                (threat?.uncertaintyRadiusM ?: Int.MAX_VALUE) <= RfMap.FACILITY_AGENT_MERGE_MAX_UNCERTAINTY_M
            ) {
                KokohoDirectory.visibleLocations(this)
                    .filter { !it.isSuspected }
                    .minByOrNull { DeviceRegistry.metersBetween(lat, lon, it.lat, it.lon) }
                    ?.takeIf { DeviceRegistry.metersBetween(lat, lon, it.lat, it.lon) <= RfMap.FACILITY_AGENT_MERGE_RADIUS_M }
                    ?.title
            } else {
                null
            }

            var glanceRows = 0
            fun emitGlance(key: String, value: String?, target: View) {
                val clean = value?.trim().orEmpty()
                if (clean.isEmpty() || glanceRows >= 5) return
                addAtAGlanceRow(atAGlanceCard, key, clean, target)
                glanceRows++
            }

            when {
                isStandaloneBleRadio -> {
                    val vendorLabel = when {
                        evidenceDetailsText.contains("L3Harris", ignoreCase = true) ||
                            evidenceDetailsText.contains("XL-200P", ignoreCase = true) -> "L3Harris"
                        evidenceDetailsText.contains("Motorola", ignoreCase = true) ||
                            evidenceDetailsText.contains("APX", ignoreCase = true) ||
                            extractedMac?.uppercase(Locale.US)?.let { m ->
                                m.startsWith("B8:E2:8C") || m.startsWith("00:1F:92") || m.startsWith("4C:CC:34") ||
                                    m.startsWith("00:18:85") || m.startsWith("00:04:7D") || m.startsWith("10:74:6F") || m.startsWith("9C:86:2B")
                            } == true -> "Motorola Solutions"
                        else -> null
                    }
                    val sigUuid = when {
                        evidenceDetailsText.contains("FD8E", ignoreCase = true) || vendorLabel == "Motorola Solutions" -> "0xFD8E"
                        evidenceDetailsText.contains("FE04", ignoreCase = true) -> "0xFE04"
                        else -> null
                    }
                    val signalSummary = listOfNotNull("Bluetooth LE", vendorLabel, sigUuid).joinToString(" · ")
                    emitGlance("Signal", signalSummary, devicesCard)
                    emitGlance("Address", extractedMac?.uppercase(Locale.US), devicesCard)
                    val strengthText = listOfNotNull(
                        peakRssiDbm?.let { "$it dBm peak" },
                        sightingsCount.takeIf { it > 0 }?.let { "$it sightings" }
                    ).joinToString(" · ")
                    emitGlance("Strength", strengthText, devicesCard)
                    val locText = listOfNotNull(
                        nearbyFacilityName?.let { "Near $it" },
                        accText,
                        ageText
                    ).joinToString(" · ")
                    emitGlance("Location", locText, derivedCardView)
                }
                isAirOrTrack && !isDroneEntity -> {
                    val tailOwner = listOfNotNull(
                        primaryIdent?.uppercase(Locale.US),
                        resolvedOwner
                    ).joinToString(" · ")
                    emitGlance("Tail / Owner", tailOwner, derivedCardView)
                    val airDisp = listOfNotNull(
                        makeModelJoined.takeIf { it.isNotBlank() },
                        resolvedIcaoType?.takeIf { makeModelJoined.isBlank() || !makeModelJoined.contains(it, ignoreCase = true) }
                    ).joinToString(" · ")
                    emitGlance("Aircraft", airDisp, derivedCardView)
                    val altGlance = (threat?.altAglFt?.toInt() ?: trendSummary?.altAglFt?.toInt() ?: cachedTrack?.altAglFt?.toInt())
                        ?.takeIf { it >= 0 }?.let { "%,d ft AGL".format(Locale.US, it) }
                        ?: threat?.altitudeFtAgl?.takeIf { it > 0 }?.let { "%,d ft MSL".format(Locale.US, it) }
                    val phaseGlance = (threat?.flightPhase ?: trendSummary?.flightPhase ?: cachedTrack?.flightPhase)
                        ?.takeIf { it.isNotBlank() }
                        ?.lowercase(Locale.US)
                        ?.split('_')
                        ?.joinToString(" ") { it.replaceFirstChar { c -> c.uppercaseChar() } }
                    emitGlance("Profile", listOfNotNull(altGlance, phaseGlance).joinToString(" · "), derivedCardView)
                    emitGlance("Attribution", if (hasAttributedSightingReport) affiliationText else (matchSource ?: affiliationText), derivedCardView)
                }
                isDroneEntity -> {
                    emitGlance("Drone", highestTitle, derivedCardView)
                    emitGlance("Remote ID", primaryIdent ?: threat?.hardwareIdentifier, devicesCard)
                    threat?.altitudeFtAgl?.let { emitGlance("Altitude", "$it ft AGL", derivedCardView) }
                    emitGlance("Last Seen", "$accText · $ageText", derivedCardView)
                }
                else -> {
                    if (!primaryWifiName.isNullOrBlank()) {
                        emitGlance(
                            if (isSpanishHeader) "Nombre Wi-Fi" else "Wi-Fi name",
                            primaryWifiName,
                            devicesCard
                        )
                    }
                    emitGlance("Affiliation", affiliationText, derivedCardView)
                    val ssidHint = threat?.evidenceSources
                        ?.firstNotNullOfOrNull { b ->
                            Regex("·\\s*([^(\\[]+)").find(b.detail)?.groupValues?.get(1)?.trim()
                        }
                        ?.takeIf { it.isNotBlank() && !it.contains("dBm", ignoreCase = true) }
                    val identGlance = primaryIdent ?: ssidHint ?: extractedMac?.uppercase(Locale.US)
                    emitGlance("Identifier", identGlance, devicesCard)
                    val kitGlance = makeModelJoined.ifBlank { allCaps.take(2).joinToString(" · ") }
                    emitGlance("Equipment", kitGlance, derivedCardView)
                    val posGlance = listOfNotNull(
                        nearbyFacilityName?.let { "Near $it" },
                        accText,
                        ageText
                    ).joinToString(" · ")
                    emitGlance("Position", posGlance, derivedCardView)
                    if (witness != null && repCardRef != null) {
                        val repSummary = listOfNotNull(
                            witness.agentName.takeIf { it.isNotBlank() },
                            witness.vehicleNumber.takeIf { it.isNotBlank() }?.let { "Veh #$it" },
                            witness.plateNumber.takeIf { it.isNotBlank() }?.let { "Plate $it" }
                        ).joinToString(" · ").ifBlank { "Field report attached" }
                        emitGlance("Report", repSummary, repCardRef!!)
                    }
                }
            }
            if (glanceRows == 0) {
                atAGlanceCard.visibility = View.GONE
            }
        }
        addCardHeader(
            devicesCard,
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                this,
                "CONTRIBUTING EVIDENCE",
                "EVIDENCIA CONTRIBUYENTE"
            )
        )
        val isSpanishUi = org.tucsoncommunity.kokoho.posture.KokohoLocale.isSpanish(this)
        val badges = threat?.evidenceSources.orEmpty()
        val cardDescriptors = resolvedDerivedCard.evidenceDescriptors
        val resolvedEvidenceRefs = OntologyEvidenceRenderer.resolveOrSynthesizeEvidenceRefs(
            existingRefs = resolvedDerivedCard.evidenceRefs,
            descriptors = cardDescriptors,
            badges = badges,
            threat = threat,
            isSpanish = isSpanishUi
        )
        data class RenderedEvidenceRow(
            val ref: org.tucsoncommunity.kokoho.posture.EvidenceRefRecord,
            val facetKey: String,
            val headline: String,
            val tier: Int,
            val lastSeenMs: Long,
            val badge: EvidenceBadge?
        )
        val renderedEvidence: List<RenderedEvidenceRow> = resolvedEvidenceRefs.map { evRef ->
            val fk = evRef.facetKey
            val matchedBadge = badges.firstOrNull {
                it.facetKey.equals(fk, ignoreCase = true) ||
                    org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(it.facetKey) ==
                    org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(fk)
            }
            val matchedDesc = cardDescriptors.firstOrNull {
                it.facetKey.equals(fk, ignoreCase = true) ||
                    org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(it.facetKey) ==
                    org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(fk)
            }
            val vm = OntologyEvidenceRenderer.resolveViewModel(evRef, isSpanish = isSpanishUi, context = this)
            val tierNum = if (evRef.tierInt >= 2 ||
                evRef.refId.equals("evid:tpms_chassis", ignoreCase = true) ||
                fk.contains("tpms", ignoreCase = true) ||
                fk.contains("tisb_handoff", ignoreCase = true) ||
                fk.contains("tier_b", ignoreCase = true)
            ) 2 else 1
            val seenAt = matchedDesc?.lastSeenMs?.takeIf { it > 0L }
                ?: matchedBadge?.lastSeenMs?.takeIf { it > 0L }
                ?: updatedMs
            RenderedEvidenceRow(
                ref = evRef,
                facetKey = fk,
                headline = vm.label,
                tier = tierNum,
                lastSeenMs = seenAt,
                badge = matchedBadge
            )
        }

        if (renderedEvidence.isEmpty()) {
            devicesCard.addView(
                TextView(this).apply {
                    text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                        this@DeviceDetailActivity,
                        "Point report (no passive RF/BLE/Wi-Fi constituent devices attached).",
                        "Reporte puntual (sin sensores RF/BLE/Wi-Fi secundarios adjuntos)."
                    )
                    textSize = 13.5f
                    setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                }
            )
        } else {
            val primaryItems = renderedEvidence.filter { it.tier <= 1 }
            val secondaryItems = renderedEvidence.filter { it.tier >= 2 }

            fun addTierGroup(tierTitle: String, items: List<RenderedEvidenceRow>, accentColor: Int) {
                if (items.isEmpty()) return
                devicesCard.addView(
                    TextView(this).apply {
                        text = tierTitle
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(accentColor)
                        setPadding(0, dp(8), 0, dp(2))
                    }
                )
                for (item in items) {
                    val cardView = OntologyEvidenceRenderer.renderEvidenceCardView(
                        context = this,
                        evRef = item.ref,
                        isSpanish = isSpanishUi,
                        lastSeenMs = item.lastSeenMs,
                        nowMs = nowMs,
                        accentColor = accentColor,
                        onInspectClick = if (item.facetKey.isNotBlank()) {
                            { pushNode(DetailNode.ConstituentDevice(item.facetKey, item.badge)) }
                        } else null
                    )
                    devicesCard.addView(cardView)
                }
            }

            addTierGroup(
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "TIER 1 · PRIMARY / ATTRIBUTION ANCHORS", "NIVEL 1 · EVIDENCIA PRINCIPAL / ATRIBUCION"),
                primaryItems,
                KokohoJourneyUi.accentText(this)
            )
            addTierGroup(
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "TIER 2 · SECONDARY / CO-OCCURRING SENSORS (TPMS / AUX)", "NIVEL 2 · SENSORES SECUNDARIOS / CO-OCURRENTES (TPMS / AUX)"),
                secondaryItems,
                if (KokohoJourneyUi.isDarkUi(this)) 0xFF93C5FD.toInt() else 0xFF1D4ED8.toInt()
            )
        }
        bodyContent.addView(devicesCard)

        // Past Sightings Card (location-centric sightings from KokohoSightingsStore; tapping pans mini-map)
        val storedSightings = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.sightingsForEntity(this, uuid)
        val entitySightings = if (storedSightings.isNotEmpty()) {
            storedSightings
        } else if (lat != null && lon != null) {
            listOf(
                org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.LocationSightingRecord(
                    sightingId = "live-$uuid",
                    subjectKey = "entity:${KokohoSignatures.normalizeEntityId(uuid)}",
                    entityUuid = KokohoSignatures.normalizeEntityId(uuid),
                    h3Res8 = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.approxH3Res8(lat, lon),
                    lat = lat,
                    lon = lon,
                    uncertaintyM = (threat?.uncertaintyRadiusM ?: 40).toDouble(),
                    seenStartMs = updatedMs,
                    seenEndMs = updatedMs,
                    whatCode = threat?.whatCode ?: "EQUIPPED_VEHICLE",
                    agencyCode = agency.id,
                    suppositionPct = confPct,
                    semanticSummary = renderedEvidence.joinToString(" + ") { it.headline }.ifBlank { highestTitle },
                    coPresentFacets = renderedEvidence.map { it.facetKey }
                )
            )
        } else emptyList()

        if (entitySightings.isNotEmpty()) {
            val sightingsCard = buildCard()
            addCardHeader(
                sightingsCard,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this,
                    "PAST SIGHTINGS (${entitySightings.size})",
                    "AVISTAMIENTOS PREVIOS (${entitySightings.size})"
                )
            )
            val sightFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            for (s in entitySightings.take(25)) {
                val sRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = KokohoJourneyUi.cardDrawable(
                        this@DeviceDetailActivity,
                        KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                        KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                        10
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    setOnClickListener {
                        heroCarouselContainer.visibility = View.VISIBLE
                        mapContainer.visibility = View.VISIBLE
                        mapTargetLat = s.lat
                        mapTargetLon = s.lon
                        mapTargetRadiusM = kotlin.math.round(s.uncertaintyM).toInt().coerceAtLeast(15)
                        mapTargetMinPrecisionRadiusM = null
                        mapTargetLiveDriftRadiusM = null
                        redrawMiniMap()
                        selectHeroSlide(0, smooth = true)
                        bodyScroll.smoothScrollTo(0, 0)
                    }
                }
                val topLine = TextView(this).apply {
                    val tsStr = sightFmt.format(Date(s.seenEndMs.takeIf { it > 0L } ?: nowMs))
                    text = "$tsStr · ${s.suppositionPct}% confidence"
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                }
                val coordSub = TextView(this).apply {
                    val accStr = KokohoPostureEngine.formatAccuracyRadius(
                        this@DeviceDetailActivity,
                        kotlin.math.round(s.uncertaintyM).toInt().coerceAtLeast(15)
                    )
                    text = String.format(Locale.US, "%.5f, %.5f · %s", s.lat, s.lon, accStr)
                    textSize = 12.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                    setPadding(0, dp(2), 0, 0)
                }
                sRow.addView(topLine)
                sRow.addView(coordSub)
                if (s.semanticSummary.isNotBlank()) {
                    val sumTv = TextView(this).apply {
                        text = s.semanticSummary
                        textSize = 12.5f
                        setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                        setPadding(0, dp(2), 0, 0)
                    }
                    sRow.addView(sumTv)
                }
                sightingsCard.addView(sRow)
            }
            bodyContent.addView(sightingsCard)
        }

        // Related Neighborhood Section (1..2-hop co-observed hardware & entities)
        val selfDirectFacets = renderedEvidence.mapTo(HashSet()) {
            org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(it.facetKey)
        }
        val neighbors = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore
            .relatedNeighborhood(this, "entity:${KokohoSignatures.normalizeEntityId(uuid)}", maxHops = 2)
            .filterNot { n ->
                (!n.isEntity && org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(n.targetId) in selfDirectFacets) ||
                    (n.isEntity && n.targetId.equals(KokohoSignatures.normalizeEntityId(uuid), ignoreCase = true))
            }
        if (neighbors.isNotEmpty()) {
            val relCard = buildCard()
            addCardHeader(
                relCard,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this,
                    "RELATED NEIGHBORHOOD (${neighbors.size})",
                    "VECINDARIO RELACIONADO (${neighbors.size})"
                )
            )
            for (nb in neighbors.take(16)) {
                val nbRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = KokohoJourneyUi.cardDrawable(
                        this@DeviceDetailActivity,
                        KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                        KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                        10
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    setOnClickListener {
                        if (nb.isEntity) pushNode(DetailNode.Entity(nb.targetId))
                        else pushNode(DetailNode.ConstituentDevice(nb.targetId))
                    }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(
                    TextView(this).apply {
                        text = nb.headline
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                    }
                )
                col.addView(
                    TextView(this).apply {
                        text = nb.subtext
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                        setPadding(0, dp(2), 0, 0)
                    }
                )
                nbRow.addView(col)
                nbRow.addView(
                    TextView(this).apply {
                        text = "▸"
                        textSize = 18f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                        setPadding(dp(8), 0, 0, 0)
                    }
                )
                relCard.addView(nbRow)
            }
            bodyContent.addView(relCard)
        }
    }

    // -------------------------------------------------------------------------
    // 2. CONSTITUENT DEVICE DETAILS VIEW
    // -------------------------------------------------------------------------
    private fun renderDeviceNode(facetOrMac: String, badge: EvidenceBadge?) {
        headerHandle.titleView.text = if (breadcrumbStack.size > 1) "Device Details (${breadcrumbStack.size})" else "Device Details"
        avatarImageView.visibility = View.GONE

        val cleanMac = facetOrMac
            .removePrefix("hw:mac:")
            .removePrefix("hw:kit:bwc:")
            .removePrefix("hw:kit:printer:")
            .removePrefix("hw:kit:radio:")
            .removePrefix("hw:kit:mdt:")
            .removePrefix("hw:kit:acc:")
            .removePrefix("hw:kit:")
            .removePrefix("uas:mac:")
            .trim()

        val snap = DeviceRegistry.get(cleanMac)
            ?: DeviceRegistry.peekSnapshots().firstOrNull {
                val nm = KokohoSignatures.normalizeMac(it.mac)
                val targetNorm = KokohoSignatures.normalizeMac(cleanMac)
                nm == targetNorm || (targetNorm.length == 17 && KokohoSignatures.routerRadioGroupKey(nm) == KokohoSignatures.routerRadioGroupKey(targetNorm))
            }

        val rfHz = if (facetOrMac.startsWith("rf:chan:", ignoreCase = true)) {
            facetOrMac.substring(8).substringBefore(':').toLongOrNull()
        } else {
            radioHz(facetOrMac)
        }
        val rfEntry = rfHz?.let { hz -> RadioLog.peekEntries().firstOrNull { kotlin.math.abs(it.freqHz - hz) <= 6_250L } }

        val catalogEntry = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.evidenceEntry(this, facetOrMac)
        val onto = KokohoSignatures.describeEvidenceOntologically(this, facetOrMac, snap ?: badge, rfEntry)
        val displayTitle = catalogEntry?.semanticTitle?.takeIf { it.isNotBlank() } ?: onto.headline
        classificationText.text = displayTitle

        val facetSightings = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.sightingsForFacet(this, facetOrMac)
        val latestSighting = facetSightings.firstOrNull()
        val devLat = latestSighting?.lat ?: snap?.broadcast?.lat ?: snap?.located?.lat ?: snap?.lastPosition?.lat ?: snap?.place?.lat
        val devLon = latestSighting?.lon ?: snap?.broadcast?.lon ?: snap?.located?.lon ?: snap?.lastPosition?.lon ?: snap?.place?.lon
        if (devLat != null && devLon != null) {
            val ag = (latestSighting?.agencyCode ?: onto.agencyHint)?.let { KokohoAgency.fromCode(it) } ?: KokohoAgency.SUSPICIOUS
            mapTargetLat = devLat
            mapTargetLon = devLon
            mapTargetRadiusM = latestSighting?.uncertaintyM?.let { kotlin.math.round(it).toInt() }?.coerceAtLeast(15)
                ?: snap?.located?.radiusM?.toInt()?.coerceAtLeast(15)
                ?: 60
            mapTargetMinPrecisionRadiusM = null
            mapTargetLiveDriftRadiusM = null
            mapTargetColorArgb = ag.mapColorArgb
            mapTargetAgencyId = ag.id
            mapTargetPinpointed = mapTargetRadiusM <= KokohoPostureEngine.PINPOINT_POINT_RADIUS_M
            mapTargetIsFacility = false
            mapTargetIsAircraft = false
            mapTargetLabel = displayTitle
            mapTargetIconKind = if (rfHz != null) MapIcons.BadgeIconKind.RADIO else MapIcons.BadgeIconKind.CAR
            mapTargetTrackPoints = emptyList()
            redrawMiniMap()
            configureHeroCarousel("device:$facetOrMac", emptyList(), hasMapLocation = true)
        } else {
            configureHeroCarousel("device:$facetOrMac", emptyList(), hasMapLocation = false)
        }

        val card = buildCard()
        addCardHeader(card, "CONSTITUENT DEVICE TELEMETRY")
        addKeyValueRow(card, "Classification", displayTitle)
        if ((catalogEntry?.semanticSubtitle ?: onto.subtext).isNotBlank()) {
            addKeyValueRow(card, "Descriptor", catalogEntry?.semanticSubtitle ?: onto.subtext)
        }
        addKeyValueRow(card, "Facet / Key", facetOrMac)

        if (snap != null) {
            val normMac = KokohoSignatures.normalizeMac(snap.mac)
            val subblock = org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupMacSubblock(normMac)
            addKeyValueRow(card, "MAC / BSSID", normMac)
            addKeyValueRow(card, "Radio Source", snap.source.name)
            addKeyValueRow(card, "SSID / BLE Name", snap.name ?: "-")
            addKeyValueRow(card, "IEEE Vendor", subblock?.vendor ?: snap.vendor ?: onto.vendor ?: "-")
            if (subblock != null) {
                addKeyValueRow(card, "IEEE Sub-Block", "${subblock.prefixHex} (/${subblock.bitLen} · ${subblock.role})")
            }
            addKeyValueRow(card, "Signal Strength", "${snap.rssi} dBm (peak ${snap.bestRssi} dBm)")
            addKeyValueRow(card, "Sightings", "${maxOf(snap.sightings, facetSightings.size)}")

            val wifi = snap.advert?.wifi
            if (wifi != null) {
                addKeyValueRow(card, "Wi-Fi Channel", "${wifi.frequencyMhz} MHz (${if (wifi.client) "Client Station" else "Access Point"})")
                addKeyValueRow(card, "Capabilities", wifi.capabilities.ifBlank { "-" })
                val upSince = snap.upSince ?: wifi.upSince
                if (upSince != null && snap.lastSeen > upSince) {
                    val upHrs = (snap.lastSeen - upSince) / 3_600_000.0
                    addKeyValueRow(card, "Beacon TSF Uptime", String.format(Locale.US, "%.1f hours", upHrs))
                }
            }
            val adv = snap.advert
            if (adv != null && adv.isBle) {
                addKeyValueRow(card, "BLE Address Type", adv.addressType.label)
                if (adv.manufacturerData.isNotEmpty()) {
                    val mfgIds = adv.manufacturerData.keys.joinToString(", ") { String.format("0x%04X", it) }
                    addKeyValueRow(card, "BLE Company IDs", mfgIds)
                }
                if (adv.serviceUuids.isNotEmpty()) {
                    val uuids = adv.serviceUuids.joinToString(", ") { u ->
                        org.tucsoncommunity.kokoho.detect.Advert.shortOf(u)?.let { String.format("0x%04X", it) } ?: u.toString()
                    }
                    addKeyValueRow(card, "BLE Service UUIDs", uuids)
                }
            }
            val probes = ProbeIntel.of(snap.mac)?.probed.orEmpty()
            if (probes.isNotEmpty()) {
                addKeyValueRow(card, "Probed Networks", probes.joinToString(", "))
            }
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            addKeyValueRow(card, "First Seen", fmt.format(Date(snap.firstSeen)))
            addKeyValueRow(card, "Last Seen", fmt.format(Date(snap.lastSeen)))
        } else if (rfHz != null) {
            val sig = KokohoSignatures.matchFrequency(rfHz, includeRepeaters = true)
            addKeyValueRow(card, "Frequency", String.format(Locale.US, "%.4f MHz", rfHz / 1_000_000.0))
            if (sig != null) {
                addKeyValueRow(card, "Channel Alpha", sig.alpha)
                addKeyValueRow(card, "Description", sig.description)
                addKeyValueRow(card, "Role", sig.role)
                addKeyValueRow(card, "Mode / NAC", "${sig.mode}${sig.nac?.let { " · NAC $it" } ?: ""}")
            }
            if (rfEntry != null) {
                addKeyValueRow(card, "Peak SNR", "${rfEntry.peakSnrDb} dB")
                addKeyValueRow(card, "Along-Track Span", "${rfEntry.travelSpanM.toInt()} m")
            }
        } else if (badge != null) {
            addKeyValueRow(card, "Signal Type", badge.kind)
            addKeyValueRow(card, "Summary", badge.detail)
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            if (badge.lastSeenMs > 0L) addKeyValueRow(card, "Last Seen", fmt.format(Date(badge.lastSeenMs)))
        }
        val tags = (catalogEntry?.ontologyTags.orEmpty() + onto.ontologyTags).distinct()
        if (tags.isNotEmpty()) {
            addKeyValueRow(card, "Ontology Tags", tags.joinToString(" · "))
        }
        bodyContent.addView(card)

        // Past Sightings for this exact piece of evidence
        if (facetSightings.isNotEmpty()) {
            val sCard = buildCard()
            addCardHeader(
                sCard,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this,
                    "PAST SIGHTINGS (${facetSightings.size})",
                    "AVISTAMIENTOS PREVIOS (${facetSightings.size})"
                )
            )
            val sightFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            for (s in facetSightings.take(25)) {
                val sRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = KokohoJourneyUi.cardDrawable(
                        this@DeviceDetailActivity,
                        KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                        KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                        10
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    setOnClickListener {
                        heroCarouselContainer.visibility = View.VISIBLE
                        mapContainer.visibility = View.VISIBLE
                        mapTargetLat = s.lat
                        mapTargetLon = s.lon
                        mapTargetRadiusM = kotlin.math.round(s.uncertaintyM).toInt().coerceAtLeast(15)
                        mapTargetMinPrecisionRadiusM = null
                        mapTargetLiveDriftRadiusM = null
                        redrawMiniMap()
                        selectHeroSlide(0, smooth = true)
                        bodyScroll.smoothScrollTo(0, 0)
                    }
                }
                val agLabel = KokohoAgency.fromCode(s.agencyCode)?.friendlyLabel ?: s.agencyCode
                sRow.addView(
                    TextView(this).apply {
                        val tsStr = sightFmt.format(Date(s.seenEndMs.takeIf { it > 0L } ?: System.currentTimeMillis()))
                        text = "$tsStr · $agLabel · ${s.suppositionPct}%"
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                    }
                )
                sRow.addView(
                    TextView(this).apply {
                        val accStr = KokohoPostureEngine.formatAccuracyRadius(
                            this@DeviceDetailActivity,
                            kotlin.math.round(s.uncertaintyM).toInt().coerceAtLeast(15)
                        )
                        val peakPart = s.peakSignalDb?.let { " · Peak $it dB" }.orEmpty()
                        text = String.format(Locale.US, "%.5f, %.5f · %s%s", s.lat, s.lon, accStr, peakPart)
                        textSize = 12.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                        setPadding(0, dp(2), 0, 0)
                    }
                )
                if (s.semanticSummary.isNotBlank()) {
                    sRow.addView(
                        TextView(this).apply {
                            text = s.semanticSummary
                            textSize = 12.5f
                            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                            setPadding(0, dp(2), 0, 0)
                        }
                    )
                }
                sCard.addView(sRow)
            }
            bodyContent.addView(sCard)
        }

        // Seen With (Related Entities / Hardware) - pushes onto breadcrumbStack
        val storeNeighbors = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.relatedNeighborhood(this, facetOrMac, maxHops = 2)
        val canonTarget = org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(facetOrMac)
        val extraLinkedEntities = KokohoPostureEngine.allSearchableThreats(this)
            .filter { t ->
                storeNeighbors.none { it.isEntity && it.targetId.equals(t.uuid, ignoreCase = true) } &&
                    t.evidenceSources.any { b ->
                        b.facetKey.equals(facetOrMac, ignoreCase = true) ||
                            org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.canonicalFacetOrNodeKey(b.facetKey) == canonTarget
                    }
            }
            .map { t ->
                org.tucsoncommunity.kokoho.posture.KokohoSightingsStore.RelatedNeighborItem(
                    targetId = t.uuid,
                    isEntity = true,
                    headline = t.label.ifBlank { t.agency.friendlyLabel },
                    subtext = "${t.agency.friendlyLabel} · ${t.sightingCount}x sightings",
                    hopDistance = 1,
                    relationKind = "CONSTITUENT_OF",
                    sharedSightings = t.sightingCount,
                    coPresenceLlr = 3.5f,
                    kinematicCorr = 0.75f,
                    lastSeenMs = t.updatedAtMs
                )
            }
        val seenWith = (extraLinkedEntities + storeNeighbors).distinctBy { "${it.isEntity}:${it.targetId}" }
        if (seenWith.isNotEmpty()) {
            val seenCard = buildCard()
            addCardHeader(
                seenCard,
                org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    this,
                    "SEEN WITH (RELATED ENTITIES / HARDWARE)",
                    "VISTO CON (ENTIDADES / HARDWARE RELACIONADO)"
                )
            )
            for (item in seenWith.take(16)) {
                val linkRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = KokohoJourneyUi.cardDrawable(
                        this@DeviceDetailActivity,
                        KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                        KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                        10
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    setOnClickListener {
                        if (item.isEntity) pushNode(DetailNode.Entity(item.targetId))
                        else pushNode(DetailNode.ConstituentDevice(item.targetId))
                    }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(
                    TextView(this).apply {
                        text = item.headline
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                    }
                )
                col.addView(
                    TextView(this).apply {
                        text = item.subtext
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                        setPadding(0, dp(2), 0, 0)
                    }
                )
                linkRow.addView(col)
                linkRow.addView(
                    TextView(this).apply {
                        text = "▸"
                        textSize = 18f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                        setPadding(dp(8), 0, 0, 0)
                    }
                )
                seenCard.addView(linkRow)
            }
            bodyContent.addView(seenCard)
        }
    }

    // -------------------------------------------------------------------------
    // 3. LOCATION DETAILS VIEW + FILTERABLE STATIONED PERSONNEL TABLE
    // -------------------------------------------------------------------------
    private fun renderLocationNode(locationId: String) {
        headerHandle.titleView.text = "Location Details"
        val loc = KokohoDirectory.locationById(this, locationId) ?: run {
            avatarImageView.visibility = View.GONE
            configureHeroCarousel("loc:$locationId", emptyList(), hasMapLocation = false)
            classificationText.text = "Unknown Location"
            return
        }

        avatarImageView.visibility = View.GONE
        classificationText.text = loc.title

        mapTargetLat = loc.lat
        mapTargetLon = loc.lon
        mapTargetRadiusM = 45
        mapTargetMinPrecisionRadiusM = null
        mapTargetLiveDriftRadiusM = null
        mapTargetColorArgb = loc.agency.mapColorArgb
        mapTargetAgencyId = loc.agency.id
        mapTargetPinpointed = true
        mapTargetIsFacility = true
        mapTargetIsDirectoryLocation = true
        mapTargetLabel = loc.title
        redrawMiniMap()
        configureHeroCarousel("loc:${loc.id}", emptyList(), hasMapLocation = true)

        // Type Badge ("Location" + Agency + optional "Suspected" epistemic pill)
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        badgeRow.addView(buildTypeTag("Location", KokohoJourneyUi.accentFill(this), KokohoJourneyUi.onAccentFill(this)))
        badgeRow.addView(
            buildTypeTag(loc.agency.friendlyLabel, KokohoJourneyUi.surfaceElevated(this), KokohoJourneyUi.inkPrimary(this)).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            }
        )
        if (loc.isSuspected) {
            badgeRow.addView(
                buildTypeTag("Suspected", 0xFFD97706.toInt(), Color.WHITE).apply {
                    (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
                }
            )
        }
        bodyContent.addView(badgeRow)

        // Address & Unstructured Description Card
        val infoCard = buildCard()
        addCardHeader(infoCard, if (loc.isSuspected) "SUSPECTED FACILITY DETAILS" else "FACILITY DETAILS")
        addKeyValueRow(infoCard, "Status", if (loc.isSuspected) "Suspected (RF/Wi-Fi Emerged)" else "Confirmed Directory Facility")
        addKeyValueRow(infoCard, "Address", loc.address.ifBlank { "-" })
        val coordStr = String.format(Locale.US, "%.5f, %.5f", loc.lat, loc.lon)
        val coordRow = TextView(this).apply {
            text = "Coordinates: $coordStr  (Tap to copy)"
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
            setPadding(0, dp(4), 0, dp(6))
            setOnClickListener { copyToClipboard("Coordinates", coordStr) }
        }
        infoCard.addView(coordRow)

        if (loc.description.isNotBlank()) {
            val descTv = TextView(this).apply {
                text = loc.description
                textSize = 14f
                setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                setPadding(0, dp(4), 0, 0)
            }
            infoCard.addView(descTv)
        }
        val assocCounts = KokohoEntityLedger.getFacilityAssociatedDeviceCounts(this, loc.id)
        if (assocCounts.totalCount > 0) {
            val parts = ArrayList<String>(3)
            if (assocCounts.fixtureCount > 0) parts += "${assocCounts.fixtureCount} fixtures"
            if (assocCounts.recurringCount > 0) parts += "${assocCounts.recurringCount} recurring"
            if (assocCounts.transientCount > 0) parts += "${assocCounts.transientCount} visiting"
            addKeyValueRow(infoCard, "Associated Devices", parts.joinToString(" · "))
        }
        bodyContent.addView(infoCard)

        // Present Agents (N): live BLE tactical radios and BWCs localized honestly inside this facility's footprint
        // (strictly distinct from parked vehicles, which remain on streets/parking lots).
        val presentAgents = KokohoPostureEngine.peekImmediateMapSnapshot(this).mapThreats
            .filter { t ->
                val tLat = t.lat
                val tLon = t.lon
                tLat != null && tLon != null &&
                    RfMap.isFacilityPresentAgentThreat(t) &&
                    t.uncertaintyRadiusM <= RfMap.FACILITY_AGENT_MERGE_MAX_UNCERTAINTY_M &&
                    DeviceRegistry.metersBetween(tLat, tLon, loc.lat, loc.lon) <= RfMap.FACILITY_AGENT_MERGE_RADIUS_M
            }
            .sortedByDescending { it.lastSeenMs }
        if (presentAgents.isNotEmpty()) {
            val agentsCard = buildCard().apply { tag = "section_present_agents" }
            addCardHeader(agentsCard, "PRESENT AGENTS (${presentAgents.size})")
            val nowPresentMs = System.currentTimeMillis()
            for (agent in presentAgents) {
                val agentTitle = KokohoSignatures.formatHighestOrderTitle(agent, null)
                val staleness = KokohoPostureEngine.formatStaleness(nowPresentMs, agent.lastSeenMs)
                val macHint = agent.hardwareIdentifier?.takeIf { it.isNotBlank() }
                val accHint = "±${KokohoPostureEngine.formatShortDistance(this, agent.uncertaintyRadiusM)}"
                val subText = listOfNotNull(macHint, accHint, staleness).joinToString(" · ")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    setOnClickListener { pushNode(DetailNode.Entity(agent.uuid)) }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(
                    TextView(this).apply {
                        text = agentTitle
                        textSize = 14.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                    }
                )
                if (subText.isNotBlank()) {
                    col.addView(
                        TextView(this).apply {
                            text = subText
                            textSize = 12.5f
                            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                            setPadding(0, dp(2), 0, 0)
                        }
                    )
                }
                row.addView(col)
                row.addView(
                    TextView(this).apply {
                        text = "▸"
                        textSize = 18f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                        setPadding(dp(8), 0, 0, 0)
                    }
                )
                agentsCard.addView(row)
            }
            bodyContent.addView(agentsCard)
        }

        // Facility & Nearby Detections (N): co-located tactical RF emissions (<= 250 m) and
        // parked/affiliated vehicles (<= 160 m) observed at this facility, distinct from BLE Present Agents.
        val presentAgentIds = presentAgents.map { it.uuid }.toHashSet()
        val facilityDetections = KokohoPostureEngine.peekImmediateMapSnapshot(this).mapThreats
            .filter { t ->
                val tLat = t.lat
                val tLon = t.lon
                if (tLat == null || tLon == null || t.uuid in presentAgentIds) return@filter false
                if (t.isAircraft || t.isDrone || t.whatCode.equals("FACILITY", ignoreCase = true)) return@filter false
                val hwL = t.hardwareIdentifier.orEmpty().lowercase(Locale.US)
                val isRf = hwL.startsWith("rf:") || hwL.startsWith("freq:") ||
                    t.evidenceSources.any {
                        val fk = it.facetKey.lowercase(Locale.US)
                        fk.startsWith("rf:chan:") || fk.startsWith("rf:freq:")
                    }
                val maxDistM = if (isRf) 250.0 else 160.0
                DeviceRegistry.metersBetween(tLat, tLon, loc.lat, loc.lon) <= maxDistM
            }
            .sortedByDescending { it.lastSeenMs }
        if (facilityDetections.isNotEmpty()) {
            val detCard = buildCard().apply { tag = "section_facility_detections" }
            addCardHeader(detCard, "FACILITY & NEARBY DETECTIONS (${facilityDetections.size})")
            val nowDetMs = System.currentTimeMillis()
            for (det in facilityDetections.take(12)) {
                val detTitle = KokohoSignatures.formatHighestOrderTitle(det, null)
                val staleness = KokohoPostureEngine.formatStaleness(nowDetMs, det.lastSeenMs)
                val dMeters = DeviceRegistry.metersBetween(det.lat!!, det.lon!!, loc.lat, loc.lon).toInt()
                val distHint = KokohoPostureEngine.formatShortDistance(this, dMeters)
                val accHint = "±${KokohoPostureEngine.formatShortDistance(this, det.uncertaintyRadiusM)}"
                val subText = listOfNotNull(det.hardwareIdentifier?.takeIf { it.isNotBlank() }, "$distHint away", accHint, staleness)
                    .joinToString(" · ")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    setOnClickListener { pushNode(DetailNode.Entity(det.uuid)) }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(
                    TextView(this).apply {
                        text = detTitle
                        textSize = 14.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                    }
                )
                if (subText.isNotBlank()) {
                    col.addView(
                        TextView(this).apply {
                            text = subText
                            textSize = 12.5f
                            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                            setPadding(0, dp(2), 0, 0)
                        }
                    )
                }
                row.addView(col)
                row.addView(
                    TextView(this).apply {
                        text = "▸"
                        textSize = 18f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                        setPadding(dp(8), 0, 0, 0)
                    }
                )
                detCard.addView(row)
            }
            bodyContent.addView(detCard)
        }

        if (loc.evidenceFacets.isNotEmpty() || loc.isSuspected) {
            val evCard = buildCard()
            addCardHeader(evCard, "SUPPORTING RF EVIDENCE (${loc.evidenceFacets.size})")
            if (loc.isSuspected && loc.uncertaintyRadiusM != null) {
                val modeText = if (loc.positionMode.equals("BUILDING_POSTERIOR", ignoreCase = true)) {
                    "Building Posterior (~${loc.uncertaintyRadiusM.toInt()} m)"
                } else {
                    "Estimated Area (~${loc.uncertaintyRadiusM.toInt()} m radius, shiftable until confirmed)"
                }
                addKeyValueRow(evCard, "Positioning", modeText)
            }
            if (loc.candidateBuildings.isNotEmpty()) {
                addKeyValueRow(evCard, "Plausible Buildings", loc.candidateBuildings.joinToString("\n"))
            }
            loc.lastObservedMs?.takeIf { it > 0L }?.let { obsMs ->
                val age = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(System.currentTimeMillis(), obsMs)
                addKeyValueRow(evCard, "Last Observed", age)
            }
            for (f in loc.evidenceFacets.take(24)) {
                val fTv = TextView(this).apply {
                    text = "• $f"
                    textSize = 12.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                    setPadding(0, dp(2), 0, dp(2))
                }
                evCard.addView(fTv)
            }
            if (loc.isSuspected && DeviceTrustManager.hasIntelligenceAccess(this)) {
                val btnRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(10), 0, 0)
                }
                val confirmBtn = buildInfoBadgePill("Confirm & Place Pin") {
                    FacilityPinConfirmDialog.show(this@DeviceDetailActivity, loc) {
                        finish()
                    }
                }
                val dismissBtn = buildInfoBadgePill("Dismiss") {
                    KokohoHubClient.reviewFacilityLocation(this@DeviceDetailActivity, loc.id, "DISMISSED") { ok, msg ->
                        Toast.makeText(this@DeviceDetailActivity, msg, Toast.LENGTH_SHORT).show()
                        if (ok) finish()
                    }
                }
                btnRow.addView(confirmBtn)
                btnRow.addView(
                    dismissBtn.apply {
                        (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
                    }
                )
                evCard.addView(btnRow)
            }
            bodyContent.addView(evCard)
        }

        // Stationed Personnel Filterable Table (Rendered when Intelligence access is held and personnel exist)
        val totalStationed = if (DeviceTrustManager.hasIntelligenceAccess(this)) {
            KokohoDirectory.stationedPersonnelCount(this, loc.id)
        } else {
            0
        }
        if (totalStationed > 0) {
            val tableCard = buildCard()
            val tableHeaderTv = addCardHeader(tableCard, "STATIONED PERSONNEL ($totalStationed)")

            val activePills = ArrayList<String>()
            val pillsScroll = HorizontalScrollView(this).apply {
                visibility = View.GONE
                setPadding(0, 0, 0, dp(6))
            }
            val pillsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            pillsScroll.addView(pillsRow)

            val filterInput = EditText(this).apply {
                hint = "Filter Name, Title, Agency, Suite (Tab / Enter adds pill)..."
                textSize = 14f
                setSingleLine(true)
                imeOptions = EditorInfo.IME_ACTION_DONE
                setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                setHintTextColor(KokohoJourneyUi.inkMuted(this@DeviceDetailActivity))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = KokohoJourneyUi.cardDrawable(
                    this@DeviceDetailActivity,
                    KokohoJourneyUi.surfaceBg(this@DeviceDetailActivity),
                    KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                    10
                )
            }

            val suggestionsContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(0, dp(4), 0, dp(4))
            }

            val rowsContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }

            fun rebuildTableAndSuggestions() {
                // 1. Render active dismissible (✕) pills
                pillsRow.removeAllViews()
                pillsScroll.visibility = if (activePills.isEmpty()) View.GONE else View.VISIBLE
                val darkUi = KokohoJourneyUi.isDarkUi(this@DeviceDetailActivity)
                val pillStroke = if (darkUi) Color.WHITE else 0xFFB45309.toInt()
                val pillInk = KokohoJourneyUi.onAccentFill(this@DeviceDetailActivity)
                for (pillText in activePills.toList()) {
                    val pill = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = KokohoJourneyUi.pillDrawable(
                            this@DeviceDetailActivity,
                            KokohoJourneyUi.accentFill(this@DeviceDetailActivity),
                            pillStroke
                        )
                        setPadding(dp(10), dp(5), dp(8), dp(5))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(6) }
                    }
                    val pLabel = TextView(this).apply {
                        text = pillText
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(pillInk)
                    }
                    val pDismiss = TextView(this).apply {
                        text = "  ✕"
                        textSize = 12.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(pillInk)
                        setOnClickListener {
                            activePills.remove(pillText)
                            rebuildTableAndSuggestions()
                        }
                    }
                    pill.addView(pLabel)
                    pill.addView(pDismiss)
                    pillsRow.addView(pill)
                }

                // 2. Render autocomplete suggestions
                val liveQ = filterInput.text?.toString()?.trim().orEmpty()
                suggestionsContainer.removeAllViews()
                val suggestions = if (liveQ.isNotEmpty()) {
                    KokohoDirectory.suggestTableFilterTokens(this, loc.id, liveQ, activePills, limit = 5)
                } else emptyList()

                if (suggestions.isNotEmpty()) {
                    suggestionsContainer.visibility = View.VISIBLE
                    val sugWrap = HorizontalScrollView(this)
                    val sugRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    for (sug in suggestions) {
                        val chip = TextView(this).apply {
                            text = "+ $sug"
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                            background = KokohoJourneyUi.pillDrawable(
                                this@DeviceDetailActivity,
                                KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                                KokohoJourneyUi.accentText(this@DeviceDetailActivity)
                            )
                            setPadding(dp(10), dp(5), dp(10), dp(5))
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { marginEnd = dp(6) }
                            setOnClickListener {
                                if (activePills.none { it.equals(sug, ignoreCase = true) }) {
                                    activePills += sug
                                }
                                filterInput.setText("")
                                rebuildTableAndSuggestions()
                            }
                        }
                        sugRow.addView(chip)
                    }
                    sugWrap.addView(sugRow)
                    suggestionsContainer.addView(sugWrap)
                } else {
                    suggestionsContainer.visibility = View.GONE
                }

                // 3. Render filtered table rows (`Full Name | Title | Agency | Suite`: City/State strictly excluded)
                val filtered = KokohoDirectory.stationedPersonnel(this, loc.id, activePills, liveQ)
                tableHeaderTv.text = "STATIONED PERSONNEL (${filtered.size} / $totalStationed)"
                rowsContainer.removeAllViews()

                // Column Header Row
                val colHead = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = KokohoJourneyUi.cardDrawable(
                        this@DeviceDetailActivity,
                        KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
                        KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                        8
                    )
                }
                fun headCell(label: String, weight: Float): TextView = TextView(this).apply {
                    text = label
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                        marginEnd = dp(4)
                    }
                }
                colHead.addView(headCell("Full Name", 1.35f))
                colHead.addView(headCell("Title", 1.35f))
                colHead.addView(headCell("Agency", 0.65f))
                colHead.addView(headCell("Suite", 0.75f))
                rowsContainer.addView(colHead)

                if (filtered.isEmpty()) {
                    rowsContainer.addView(
                        TextView(this).apply {
                            text = "No personnel match active filters."
                            textSize = 13.5f
                            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                            setPadding(dp(8), dp(12), dp(8), dp(8))
                        }
                    )
                } else {
                    for ((idx, p) in filtered.withIndex()) {
                        val tr = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(9), dp(8), dp(9))
                            setBackgroundColor(
                                if (darkUi) {
                                    if (idx % 2 == 0) 0x22000000 else 0x44000000
                                } else {
                                    if (idx % 2 == 0) 0x0A0F172A else 0x140F172A
                                }
                            )
                            setOnClickListener {
                                pushNode(DetailNode.Person(p.personId))
                            }
                        }
                        fun bodyCell(value: String, weight: Float, bold: Boolean = false): TextView = TextView(this).apply {
                            text = value.ifBlank { "-" }
                            textSize = 12.5f
                            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                            setTextColor(if (bold) KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity) else KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                                marginEnd = dp(4)
                            }
                        }
                        tr.addView(bodyCell(p.fullName, 1.35f, bold = true))
                        tr.addView(bodyCell(p.title, 1.35f))
                        tr.addView(bodyCell(p.resolvedAgencyDisplay, 0.65f))
                        tr.addView(bodyCell(p.suite, 0.75f))
                        rowsContainer.addView(tr)
                    }
                }
            }

            fun commitCurrentTokenOrFirstSuggestion(): Boolean {
                val raw = filterInput.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) return false
                val best = KokohoDirectory.suggestTableFilterTokens(this, loc.id, raw, activePills, limit = 1)
                    .firstOrNull() ?: raw
                if (activePills.none { it.equals(best, ignoreCase = true) }) {
                    activePills += best
                }
                filterInput.setText("")
                rebuildTableAndSuggestions()
                return true
            }

            filterInput.setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    commitCurrentTokenOrFirstSuggestion()
                    true
                } else {
                    false
                }
            }
            filterInput.setOnKeyListener { _, keyCode, event ->
                if ((keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_ENTER) && event.action == KeyEvent.ACTION_DOWN) {
                    commitCurrentTokenOrFirstSuggestion()
                } else {
                    false
                }
            }
            filterInput.doAfterTextChanged { rebuildTableAndSuggestions() }

            tableCard.addView(pillsScroll)
            tableCard.addView(filterInput)
            tableCard.addView(suggestionsContainer)
            tableCard.addView(
                FrameLayout(this).apply {
                    setPadding(0, dp(8), 0, 0)
                    addView(rowsContainer)
                }
            )
            rebuildTableAndSuggestions()
            bodyContent.addView(tableCard)
        }
    }

    // -------------------------------------------------------------------------
    // 4. PERSON DETAILS VIEW + MANAGED BY / MANAGES ORG NAVIGATION
    // -------------------------------------------------------------------------
    private fun renderPersonNode(personId: String) {
        headerHandle.titleView.text = "Person Details"
        avatarImageView.visibility = View.VISIBLE
        configureHeroCarousel("person:$personId", emptyList(), hasMapLocation = false)

        if (!DeviceTrustManager.hasIntelligenceAccess(this)) {
            avatarImageView.visibility = View.GONE
            classificationText.text = "Access Restricted"
            return
        }

        val person = KokohoDirectory.personById(this, personId) ?: run {
            classificationText.text = "Person Not Found"
            return
        }

        classificationText.text = person.fullName
        avatarImageView.setImageBitmap(
            KokohoViews.renderAgentAvatarBitmap(
                context = this,
                entityUuid = person.personId,
                photoDataUrl = null,
                sizePx = dp(52),
                agency = KokohoAgency.fromCode(person.resolvedAgencyDisplay),
                whatCode = "PERSON",
                bodyOrAirframeHint = person.title
            )
        )
        avatarImageView.setOnClickListener(null)

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        badgeRow.addView(buildTypeTag("Person", KokohoJourneyUi.accentFill(this), KokohoJourneyUi.onAccentFill(this)))
        badgeRow.addView(
            buildTypeTag(person.resolvedAgencyDisplay, KokohoJourneyUi.surfaceElevated(this), KokohoJourneyUi.inkPrimary(this)).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
            }
        )
        bodyContent.addView(badgeRow)

        val detailsCard = buildCard()
        addCardHeader(detailsCard, "PERSONNEL RECORD")
        addBlankSafePersonField(detailsCard, "Full Name", person.fullName)
        addBlankSafePersonField(detailsCard, "Title", person.title)
        addBlankSafePersonField(detailsCard, "Agency", person.resolvedAgencyDisplay)
        addBlankSafePersonField(detailsCard, "Badge #", person.badgeNumber)
        addBlankSafePersonField(detailsCard, "Suite", person.suite)
        addBlankSafePersonField(detailsCard, "Street Address", person.streetAddress)
        addBlankSafePersonField(detailsCard, "Email", person.email, copyable = true)
        if (person.secondEmail.isNotBlank()) {
            addBlankSafePersonField(detailsCard, "Secondary Email", person.secondEmail, copyable = true)
        }
        addBlankSafePersonField(detailsCard, "Work Phone", person.primaryPhone, copyable = true)
        addBlankSafePersonField(detailsCard, "Mobile Phone", person.mobilePhone, copyable = true)

        val stationedLoc = person.locationId.takeIf { it.isNotBlank() }?.let { KokohoDirectory.locationById(this, it) }
        if (stationedLoc != null) {
            val locBtn = KokohoJourneyUi.secondaryActionButton(
                this,
                "Stationed Location: ${stationedLoc.title}  ▸"
            ) {
                pushNode(DetailNode.Location(stationedLoc.id))
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            detailsCard.addView(locBtn)
        }
        bodyContent.addView(detailsCard)

        // Managed By & Manages (Displayed ONLY when non-empty!)
        val manager = KokohoDirectory.managedBy(this, person.personId)
        val directReports = KokohoDirectory.manages(this, person.personId)

        if (manager != null) {
            val mgrCard = buildCard()
            addCardHeader(mgrCard, "MANAGED BY")
            mgrCard.addView(buildPersonLinkRow(manager))
            bodyContent.addView(mgrCard)
        }

        if (directReports.isNotEmpty()) {
            val repCard = buildCard()
            addCardHeader(repCard, "MANAGES (${directReports.size})")
            for (rep in directReports) {
                repCard.addView(buildPersonLinkRow(rep))
            }
            bodyContent.addView(repCard)
        }

        // Associated Field Reports / Detections for this Person
        val linkedReports = KokohoSignatures.getAllWitnessReports(this).filter {
            it.personId == person.personId || it.agentName.equals(person.fullName, ignoreCase = true)
        }
        if (linkedReports.isNotEmpty()) {
            val assocCard = buildCard()
            addCardHeader(assocCard, "ASSOCIATED DETECTIONS (${linkedReports.size})")
            for (wr in linkedReports) {
                val entId = wr.entityUuid ?: wr.targetKey
                val btn = KokohoJourneyUi.secondaryActionButton(
                    this,
                    "Detection ${entId.take(8)} · ${KokohoPostureEngine.formatStalenessAge(System.currentTimeMillis() - wr.updatedAtMs)}  ▸"
                ) {
                    pushNode(DetailNode.Entity(entId))
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                assocCard.addView(btn)
            }
            bodyContent.addView(assocCard)
        }
    }

    private fun buildPersonLinkRow(p: KokohoDirectory.PersonRecord): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = KokohoJourneyUi.cardDrawable(
            this@DeviceDetailActivity,
            KokohoJourneyUi.surfaceElevated(this@DeviceDetailActivity),
            KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
            10
        )
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
        setOnClickListener { pushNode(DetailNode.Person(p.personId)) }

        val col = LinearLayout(this@DeviceDetailActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(this@DeviceDetailActivity).apply {
            text = p.fullName
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
        }
        val subTv = TextView(this@DeviceDetailActivity).apply {
            text = listOf(p.title, p.resolvedAgencyDisplay, p.suite).filter { it.isNotBlank() }.joinToString(" · ")
            textSize = 12.5f
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
        }
        val chev = TextView(this@DeviceDetailActivity).apply {
            text = "▸"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
        }
        col.addView(nameTv)
        if (subTv.text.isNotBlank()) col.addView(subTv)
        addView(col)
        addView(chev)
    }

    private fun buildContextMenuForCurrentNode(): List<KokohoJourneyUi.SubjourneyMenuItem> {
        val node = breadcrumbStack.peek() ?: return emptyList()
        return when (node) {
            is DetailNode.Entity -> {
                val uuid = node.uuid
                val isWatched = KokohoSignatures.isEntityWatched(this, uuid)
                val isWhitelisted = KokohoSignatures.isEntityWhitelisted(this, uuid)
                listOf(
                    KokohoJourneyUi.SubjourneyMenuItem(
                        org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, "Link to Entity", "Vincular a Entidad")
                    ) {
                        showLinkToEntityModal(uuid, mapTargetLat.takeIf { it.isFinite() }, mapTargetLon.takeIf { it.isFinite() })
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(if (isWatched) "Remove Watch Priority" else "Pin / Watch Entity") {
                        KokohoSignatures.setEntityWatched(this, uuid, !isWatched)
                        Toast.makeText(this, if (!isWatched) "Entity pinned" else "Watch removed", Toast.LENGTH_SHORT).show()
                        renderCurrentNode()
                    },
                    KokohoJourneyUi.SubjourneyMenuItem(if (isWhitelisted) "Restore Suppressed Entity" else "Suppress / Hide Entity") {
                        KokohoSignatures.setEntityWhitelisted(this, uuid, !isWhitelisted)
                        Toast.makeText(this, if (!isWhitelisted) "Entity suppressed" else "Entity restored", Toast.LENGTH_SHORT).show()
                        if (!isWhitelisted) finish() else renderCurrentNode()
                    },
                    KokohoJourneyUi.SubjourneyMenuItem("Copy Coordinates") {
                        copyToClipboard("Coordinates", String.format(Locale.US, "%.5f, %.5f", mapTargetLat, mapTargetLon))
                    }
                )
            }
            is DetailNode.Location -> {
                val loc = KokohoDirectory.locationById(this, node.locationId)
                listOfNotNull(
                    loc?.let {
                        KokohoJourneyUi.SubjourneyMenuItem("Copy Facility Address") {
                            copyToClipboard("Address", "${it.title}: ${it.address}")
                        }
                    },
                    loc?.let {
                        KokohoJourneyUi.SubjourneyMenuItem("New Sighting") {
                            openWizardFromDetails(KokohoReportWizard.Mode.NEW_SIGHTING, null, it.agency, it.lat, it.lon)
                        }
                    },
                    loc?.let {
                        KokohoJourneyUi.SubjourneyMenuItem("Submit Bug Report Here") {
                            openWizardFromDetails(KokohoReportWizard.Mode.BUG_REPORT, null, it.agency, it.lat, it.lon)
                        }
                    }
                )
            }
            is DetailNode.Person -> {
                val p = if (DeviceTrustManager.hasIntelligenceAccess(this)) {
                    KokohoDirectory.personById(this, node.personId)
                } else {
                    null
                }
                listOfNotNull(
                    p?.takeIf { it.email.isNotBlank() }?.let {
                        KokohoJourneyUi.SubjourneyMenuItem("Copy Email") { copyToClipboard("Email", it.email) }
                    },
                    p?.let {
                        KokohoJourneyUi.SubjourneyMenuItem("Copy Name & Title") {
                            copyToClipboard("Person", "${it.fullName}: ${it.title}")
                        }
                    }
                )
            }
            is DetailNode.ConstituentDevice -> listOf(
                KokohoJourneyUi.SubjourneyMenuItem("Copy Device Key") {
                    copyToClipboard("Device Key", node.facetOrMac)
                }
            )
        }
    }

    internal fun showLinkToEntityModal(
        sourceUuid: String,
        sourceLat: Double? = null,
        sourceLon: Double? = null
    ) {
        val normSource = KokohoSignatures.normalizeEntityId(sourceUuid)
        val nowMs = System.currentTimeMillis()
        val combined = LinkedHashMap<String, EvaluatedThreat>()
        for (t in KokohoPostureEngine.allSearchableThreats(this) + KokohoEntityLedger.snapshotMemoryMirror(this).values) {
            val nt = KokohoSignatures.normalizeEntityId(t.uuid)
            if (nt.isBlank() || nt.equals(normSource, ignoreCase = true)) continue
            val prev = combined[nt]
            if (prev == null || t.updatedAtMs > prev.updatedAtMs) {
                combined[nt] = t
            }
        }
        val candidates = combined.values
            .sortedWith(
                compareByDescending<EvaluatedThreat> { it.evidenceSources.isNotEmpty() || !it.hardwareIdentifier.isNullOrBlank() }
                    .thenBy { cand ->
                        if (sourceLat != null && sourceLon != null && cand.lat != null && cand.lon != null) {
                            DeviceRegistry.metersBetween(sourceLat, sourceLon, cand.lat, cand.lon)
                        } else {
                            Double.MAX_VALUE
                        }
                    }
                    .thenByDescending { it.updatedAtMs }
            )
            .take(25)

        val T: (String, String) -> String = { en, es ->
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(this, en, es)
        }
        KokohoJourneyUi.showModal(
            activity = this,
            title = T("Link to Entity", "Vincular a Entidad"),
            subtitle = T(
                "Connect this record to a recent or nearby emission entity",
                "Conecta este registro a una entidad de emision reciente o cercana"
            )
        ) { body, dismiss ->
            body.tag = "link_to_entity_modal_body"
            val reasonInput = EditText(this).apply {
                tag = "link_entity_reason_input"
                hint = T("Reason (optional, e.g. same vehicle on scene)", "Motivo (opcional, ej. mismo vehiculo en escena)")
                textSize = 14f
                setSingleLine(true)
                setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
                setHintTextColor(KokohoJourneyUi.inkMuted(this@DeviceDetailActivity))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = KokohoJourneyUi.cardDrawable(
                    this@DeviceDetailActivity,
                    KokohoJourneyUi.surfaceBg(this@DeviceDetailActivity),
                    KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
                    10
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            body.addView(reasonInput)

            if (candidates.isEmpty()) {
                body.addView(
                    TextView(this).apply {
                        text = T(
                            "No other recent emission entities found locally yet.",
                            "Aun no hay otras entidades de emision recientes guardadas localmente."
                        )
                        textSize = 13.5f
                        setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
                        setPadding(0, dp(4), 0, dp(10))
                    }
                )
            } else {
                for (cand in candidates) {
                    val title = KokohoSignatures.formatHighestOrderTitle(cand, null)
                    val distPart = if (sourceLat != null && sourceLon != null && cand.lat != null && cand.lon != null) {
                        val d = DeviceRegistry.metersBetween(sourceLat, sourceLon, cand.lat, cand.lon).toInt()
                        KokohoPostureEngine.formatShortDistance(this, d)
                    } else null
                    val hwPart = cand.hardwareIdentifier?.takeIf { it.isNotBlank() }
                        ?: cand.evidenceSources.firstOrNull()?.facetKey?.takeIf { it.isNotBlank() }
                    val agePart = KokohoPostureEngine.formatStalenessAge(nowMs - cand.updatedAtMs)
                    val sub = listOfNotNull(cand.agency.friendlyLabel, hwPart, distPart, agePart).joinToString(" · ")
                    val row = KokohoJourneyUi.buildActionRow(this, title, sub) {
                        val reason = reasonInput.text?.toString()?.trim().orEmpty()
                        KokohoHubClient.linkEntity(this, sourceUuid, cand.uuid, reason) { ok, msg ->
                            if (isFinishing || isDestroyed) return@linkEntity
                            Toast.makeText(
                                this,
                                msg ?: if (ok) T("Entities linked.", "Entidades vinculadas.") else T("Could not link entities.", "No se pudieron vincular."),
                                Toast.LENGTH_SHORT
                            ).show()
                            if (ok) {
                                dismiss()
                                renderCurrentNode()
                            }
                        }
                    }.apply {
                        tag = "link_candidate_${cand.uuid}"
                    }
                    body.addView(row)
                }
            }
        }
    }

    private fun openWizardFromDetails(
        mode: KokohoReportWizard.Mode,
        existingUuid: String?,
        agency: KokohoAgency,
        lat: Double?,
        lon: Double?,
        isAirborneHint: Boolean = false,
        isDroneHint: Boolean = false,
        isFacilityHint: Boolean = false,
        initialDerivedCard: org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo? = null,
        initialObservedAtMs: Long? = null
    ) {
        KokohoReportWizard.open(
            activity = this,
            mode = mode,
            existingEntityUuid = existingUuid,
            initialAgency = agency,
            droppedLat = lat,
            droppedLon = lon,
            isAirborneHint = isAirborneHint,
            isDroneHint = isDroneHint,
            isFacilityHint = isFacilityHint,
            initialDerivedCard = initialDerivedCard,
            initialObservedAtMs = initialObservedAtMs,
            requestPickPhoto = { cb ->
                pendingPhotoCallback = cb
                pickPhotoLauncher.launch("image/*")
            },
            onSubmitted = { entityKey ->
                if (mode == KokohoReportWizard.Mode.BUG_REPORT && existingUuid == null) {
                    Toast.makeText(this, "Bug report submitted. Thank you!", Toast.LENGTH_SHORT).show()
                    renderCurrentNode()
                    return@open
                }
                val newUuid = KokohoSignatures.normalizeEntityId(entityKey)
                KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
                if (breadcrumbStack.peek() is DetailNode.Entity && (breadcrumbStack.peek() as DetailNode.Entity).uuid == newUuid) {
                    renderCurrentNode()
                } else {
                    pushNode(DetailNode.Entity(newUuid))
                }
            }
        )
    }

    // -------------------------------------------------------------------------
    // UI & Map Helpers
    // -------------------------------------------------------------------------
    private fun buildCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = KokohoJourneyUi.cardDrawable(
            this@DeviceDetailActivity,
            if (KokohoJourneyUi.isDarkUi(this@DeviceDetailActivity)) 0xCC0F172A.toInt() else 0xF5FFFFFF.toInt(),
            KokohoJourneyUi.borderSubtle(this@DeviceDetailActivity),
            14
        )
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun addCardHeader(card: LinearLayout, title: String): TextView = TextView(this).apply {
        text = title
        textSize = 12.5f
        letterSpacing = 0.08f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
        setPadding(0, 0, 0, dp(6))
        card.addView(this)
    }

    private fun addKeyValueRow(card: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(3), 0, dp(3))
        }
        val k = TextView(this).apply {
            text = label
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(dp(128), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val v = TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(k)
        row.addView(v)
        card.addView(row)
    }

    /** Shows structured Person fields cleanly, leaving the value blank when empty per spec. */
    private fun addBlankSafePersonField(card: LinearLayout, label: String, value: String, copyable: Boolean = false) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
            if (copyable && value.isNotBlank()) {
                setOnClickListener { copyToClipboard(label, value) }
            }
        }
        val k = TextView(this).apply {
            text = label
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkSecondary(this@DeviceDetailActivity))
            layoutParams = LinearLayout.LayoutParams(dp(132), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val v = TextView(this).apply {
            text = value // Intentionally blank ("") when empty
            textSize = 14f
            setTextColor(
                if (copyable && value.isNotBlank()) {
                    KokohoJourneyUi.accentText(this@DeviceDetailActivity)
                } else {
                    KokohoJourneyUi.inkPrimary(this@DeviceDetailActivity)
                }
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(k)
        row.addView(v)
        card.addView(row)
    }

    private fun buildTypeTag(textStr: String, bgArgb: Int, inkArgb: Int): TextView = TextView(this).apply {
        text = textStr
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(inkArgb)
        background = KokohoJourneyUi.pillDrawable(this@DeviceDetailActivity, bgArgb, KokohoJourneyUi.borderStrong(this@DeviceDetailActivity))
        setPadding(dp(12), dp(4), dp(12), dp(4))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun buildInfoBadgePill(textStr: String, onClick: () -> Unit): TextView = TextView(this).apply {
        val darkUi = KokohoJourneyUi.isDarkUi(this@DeviceDetailActivity)
        text = textStr
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(KokohoJourneyUi.accentText(this@DeviceDetailActivity))
        gravity = Gravity.CENTER
        background = KokohoJourneyUi.pillDrawable(
            this@DeviceDetailActivity,
            if (darkUi) 0x550F172A else 0xFFFEF3C7.toInt(),
            KokohoJourneyUi.accentText(this@DeviceDetailActivity)
        )
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun redrawMiniMap() {
        val map = rfMap ?: return
        val engine = mapEngine ?: return
        if (mapTargetTrackPoints.size >= 2) {
            engine.fit(mapTargetTrackPoints, dp(24))
        } else {
            engine.jumpTo(mapTargetLat, mapTargetLon, zoomForRadius(mapTargetRadiusM))
        }
        map.safe("detailMap") {
            if (mapTargetIsDirectoryLocation) {
                map.drawPins(emptyList())
                map.drawTrace(emptyList(), RfMap.TRACE_COLOR)
                map.drawLocations()
            } else {
                val hexCol = String.format("#%06X", mapTargetColorArgb and 0xFFFFFF)
                map.drawTrace(
                    mapTargetTrackPoints,
                    hexCol,
                    opacity = if (mapTargetIsAircraft) RfMap.AIRCRAFT_TRACK_OPACITY else null
                )
                val facCustomIconId = if (mapTargetIsFacility) {
                    if (mapTargetAgencyId == KokohoAgency.FIRE.id) "rf-facility-fire" else "rf-facility-$mapTargetAgencyId"
                } else {
                    null
                }
                val pin = MapPin(
                    mac = "detail-preview",
                    lat = mapTargetLat,
                    lon = mapTargetLon,
                    label = mapTargetLabel,
                    flagged = true,
                    color = mapTargetColorArgb,
                    details = mapTargetLabel,
                    radiusM = if (mapTargetPinpointed) null else mapTargetRadiusM.toDouble(),
                    whereNote = "",
                    showDot = mapTargetShowDot,
                    opacity = 1.0,
                    iconKind = mapTargetIconKind,
                    agencyId = mapTargetAgencyId,
                    customIconId = facCustomIconId,
                    minPrecisionRadiusM = if (mapTargetPinpointed) null else mapTargetMinPrecisionRadiusM?.toDouble(),
                    liveDriftRadiusM = if (mapTargetPinpointed) null else mapTargetLiveDriftRadiusM?.toDouble()
                )
                map.drawPins(listOf(pin))
            }
        }
    }

    private fun zoomForRadius(radiusM: Int): Double = when {
        radiusM <= 50 -> 16.2
        radiusM <= 150 -> 15.2
        radiusM <= 350 -> 14.3
        radiusM <= 800 -> 13.3
        radiusM <= 2000 -> 12.1
        else -> 11.0
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "$label copied", Toast.LENGTH_SHORT).show()
    }

    private fun encodeUriToDataUrl(uri: Uri): String? =
        WitnessPhotoCodec.encodePreservingZoomDetail(this, uri)
}
