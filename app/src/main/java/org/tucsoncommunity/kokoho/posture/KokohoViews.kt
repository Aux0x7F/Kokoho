package org.tucsoncommunity.kokoho.posture

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.databinding.ActivityMainBinding
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.util.UpdateChecker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages Kokoho's 3 top-level activity categories and full-bleed posture UI:
 *  1. [Tab.MONITOR] (Default): Full-screen background color screen (Green / Yellow / Orange / Red)
 *     displaying each currently detected agency in strict priority order:
 *     ICE -> DHS Air -> CBP -> HSI -> Other Federal -> Sheriff / TPD / Tactical Drone.
 *     Beneath each agency headline is its inline subtext: `x2 · ±650 ft · 1m ago` (and optional `+1 (~0.5 mi)`).
 *     Tapping any agency opens the Distinct Agents List modal for that agency; tapping an agent opens Entity Details.
 *  2. [Tab.MAP]: Full-screen FOSS Map view showing merged radius circles, aircraft tracks, and drone altitude.
 *  3. [Tab.UTILITY]: P25 trunking monitor, radio waterfall, antenna check, Logs, Update App, and Settings.
 */
class KokohoViews(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val onSwitchPanes: (Set<String>) -> Unit,
    private val onFilterChanged: () -> Unit,
    initialTab: Tab = Tab.MONITOR,
    initialRailCollapsed: Boolean = false
) {

    enum class Tab(val title: String, val esTitle: String) {
        MONITOR("Monitor", "Monitor"),
        MAP("Map", "Mapa"),
        CAPTURE("Capture", "Capturar"),
        SEARCH("Search", "Buscar")
    }

    var currentTab: Tab = Tab.MONITOR
        private set

    enum class SharingIndicatorMode {
        PULSING_RED_DOT,
        PAUSED_BARS,
        DISABLED_BARS
    }

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private val sharingIndicatorDrawable = SharingIndicatorDrawable(density)
    private var sharePulseAnimator: ValueAnimator? = null

    val isSharingPulsingRed: Boolean
        get() = sharingIndicatorDrawable.mode == SharingIndicatorMode.PULSING_RED_DOT &&
            (sharePulseAnimator?.isStarted == true)

    val isSharingShowingPause: Boolean
        get() = shareToggleButton.icon != null && (
            sharingIndicatorDrawable.mode == SharingIndicatorMode.PAUSED_BARS ||
                sharingIndicatorDrawable.mode == SharingIndicatorMode.DISABLED_BARS
            )

    val topHeaderBar: LinearLayout
    private val headerLogo: ImageView
    private val headerTitle: TextView
    val stagingChannelPill: TextView
    val headerSubtitle: TextView
    val shareToggleButton: MaterialButton
    val menuButton: MaterialButton

    val tabRow: LinearLayout
    val landscapeRail: KokohoLandscapeRail
    private val rightMainColumn: LinearLayout
    private val tabButtons = LinkedHashMap<Tab, TextView>()
    var visibleTabs: List<Tab> = emptyList()
        private set
    var isLandscapeShellActive: Boolean = false
        private set
    val isLandscapeRailCollapsed: Boolean
        get() = landscapeRail.isCollapsed

    fun setLandscapeRailCollapsed(collapsed: Boolean) {
        landscapeRail.setCollapsed(collapsed)
    }

    fun toggleLandscapeRailCollapsed() {
        landscapeRail.toggleCollapsed()
    }

    fun tabButton(tab: Tab): TextView? =
        if (isLandscapeShellActive) landscapeRail.tabButton(tab) else tabButtons[tab]

    private val monitorContainer: LinearLayout
    private val heroInner: LinearLayout
    private val bottomFooterWrapper: LinearLayout
    var captureView: org.tucsoncommunity.kokoho.ui.KokohoCaptureView? = null
        private set
    var searchView: org.tucsoncommunity.kokoho.ui.KokohoSearchView? = null
        private set
    private var unregisterTrustListener: (() -> Unit)? = null
    private var unregisterThemeListener: (() -> Unit)? = null
    private var unregisterUsbListener: (() -> Unit)? = null
    @Volatile
    private var destroyed = false
    internal val initialSyncCompleted = AtomicBoolean(false)
    private var lifecycleObserver: DefaultLifecycleObserver? = null
    private val vpnNoticeWrapper: FrameLayout
    val vpnNoticePill: MaterialButton
    private val wifiThrottleNoticeWrapper: FrameLayout
    val wifiThrottleNoticePill: MaterialButton
    private val hotspotAwareNoticeWrapper: FrameLayout
    val hotspotAwareNoticePill: MaterialButton
    private val bluetoothNoticePill: MaterialButton
    private val postureBadge: TextView
    val postureHeadline: TextView
    val postureDistance: TextView
    private val agencyStackContainer: LinearLayout
    val bottomConfidenceBar: TextView
    private val panicKyrButton: MaterialButton
    private val panicSubtext: TextView
    private val panicHoldButton: MaterialButton
    private val panicActionRow: LinearLayout
    private val panicAllClearButton: MaterialButton
    private val panicFalseAlarmButton: MaterialButton
    private var panicPulseAnimator: ValueAnimator? = null
    private var panicHoldHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var panicHoldRunnable: Runnable? = null
    private var panicHoldStartMs: Long = 0L
    private var activePanicState: PanicAlertManager.ActivePanicUiState? = null

    internal fun panicHoldButtonForTest(): MaterialButton = panicHoldButton
    internal fun panicSubtextForTest(): TextView = panicSubtext

    private fun panicIdleLabel(): String =
        KokohoLocale.t(activity, "Hold to Panic", "Manten para Panico")

    private fun panicSubtextCopy(): String =
        KokohoLocale.t(
            activity,
            "Hold 5 seconds to send an alert to nearby devices within 150 ft and mark your location on the public map.",
            "Manten presionado 5 segundos para enviar alerta a dispositivos cercanos en 150 pies y marcar tu ubicacion en el mapa publico."
        )

    private fun computeIdlePanicMinWidthPx(landscape: Boolean): Int {
        val baseMinW = if (landscape) dp(184) else dp(220)
        val idleTextW = kotlin.math.ceil(panicHoldButton.paint.measureText(panicIdleLabel()).toDouble()).toInt()
        val paddedW = idleTextW + panicHoldButton.paddingLeft + panicHoldButton.paddingRight + dp(12)
        return maxOf(baseMinW, paddedW)
    }

    private fun syncPanicButtonWidthLock(landscape: Boolean = isLandscapeShellActive) {
        val targetMinW = computeIdlePanicMinWidthPx(landscape)
        panicHoldButton.minWidth = targetMinW
        panicHoldButton.minimumWidth = targetMinW
        if (panicHoldRunnable == null) {
            (panicHoldButton.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                    panicHoldButton.layoutParams = lp
                }
            }
        }
    }

    private fun restorePanicHoldIdleUi() {
        panicHoldButton.gravity = Gravity.CENTER
        panicHoldButton.textAlignment = View.TEXT_ALIGNMENT_CENTER
        panicHoldButton.text = panicIdleLabel()
        syncPanicButtonWidthLock()
    }

    private var latestSnapshot: PostureSnapshot? = null
    private var runningState: Boolean = ScanForegroundService.isRunning
    private var localeCollectJob: Job? = null

    init {
        KokohoSignatures.ensureLoaded(activity)
        KokohoSignatures.ensureSharingStartsOff(activity)
        syncSdrTargets()

        // Hide legacy top controls and filter chips so Kokoho has a clean, unified layout
        binding.themedHeader.visibility = View.GONE
        KokohoEntityLedger.preloadAsync(activity)
        KokohoDirectory.preloadAsync(activity)
        binding.threatBanner.visibility = View.GONE
        binding.bannerClose.visibility = View.GONE
        binding.statusText.visibility = View.GONE
        (binding.startStopButton.parent as? View)?.visibility = View.GONE
        binding.viewToggle.visibility = View.GONE
        binding.toolsButton.visibility = View.GONE
        (binding.filterChips.parent as? View)?.visibility = View.GONE

        val rootLinear = binding.root as LinearLayout
        rootLinear.setPadding(0, 0, 0, 0)

        // 1. Unified Top Header Bar
        val isDebugBuild = org.tucsoncommunity.kokoho.BuildConfig.DEBUG
        headerLogo = ImageView(activity).apply {
            contentDescription = activity.getString(R.string.app_name)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginEnd = dp(10)
            }
            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.applyThemedBrandIcon(activity, this, radiusDp = 7, padDp = 4)
        }

        headerTitle = TextView(activity).apply {
            text = "KOKOHO"
            textSize = 16f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.06f
            setSingleLine(true)
        }

        stagingChannelPill = TextView(activity).apply {
            text = "STAGING"
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(0xFFFBBF24.toInt())
            setPadding(dp(6), dp(1), dp(6), dp(1))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x33F59E0B)
                setStroke(dp(1), 0xAAF59E0B.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            val isStagingHost = KokohoHubClient.hubUrl(activity).contains("kokoho-next", ignoreCase = true)
            visibility = if (isStagingHost || isDebugBuild) View.VISIBLE else View.GONE
        }

        headerSubtitle = TextView(activity).apply {
            val pres = org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.subtitleFor(activity)
            text = pres.text
            setTextColor(pres.colorArgb)
            textSize = 11.5f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }

        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(headerTitle)
            addView(stagingChannelPill)
        }

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(titleRow)
            addView(headerSubtitle)
        }

        shareToggleButton = MaterialButton(activity).apply {
            minHeight = dp(38)
            minimumHeight = dp(38)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(999)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(15), 0, dp(15), 0)
            icon = null
            iconTint = null
            iconSize = dp(15)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    syncSharePillState()
                }
                override fun onViewDetachedFromWindow(v: View) {
                    stopSharePulse()
                }
            })
            setOnClickListener { toggleSharingFromUi() }
        }

        menuButton = MaterialButton(activity).apply {
            minHeight = dp(38)
            minimumHeight = dp(38)
            minWidth = dp(42)
            minimumWidth = dp(42)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(999)
            text = ""
            contentDescription = "Menu"
            setPadding(dp(11), 0, dp(11), 0)
            icon = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconDrawable(
                activity,
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconKind.SANDWICH_MENU,
                strokeColor = Color.WHITE
            )
            iconTint = null
            iconSize = dp(20)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            backgroundTintList = ColorStateList.valueOf(0x7712161F)
            strokeColor = ColorStateList.valueOf(0x99FFFFFF.toInt())
            strokeWidth = dp(1)
            setOnClickListener {
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showRootSandwichMenu(activity) {
                    syncSdrTargets()
                    updatePosture()
                    onFilterChanged()
                }
            }
        }

        topHeaderBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            addView(headerLogo)
            addView(titleCol)
            addView(shareToggleButton)
            addView(menuButton)
        }

        // 2. Segmented Tab Bar (Monitor | Map | Search - plates are public for all users)
        tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(2), dp(12), dp(8))
        }

        vpnNoticePill = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, VpnGeoGate.VPN_NOTICE_TEXT_EN, VpnGeoGate.VPN_NOTICE_TEXT_ES)
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.HIGHLIGHT_AMBER)
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.SURFACE_DARK)
            strokeColor = ColorStateList.valueOf(Color.WHITE)
            strokeWidth = dp(1)
            setOnClickListener {
                showTucsonVpnAdvisoryModal(activity) { syncVpnNoticeVisibility() }
            }
        }
        vpnNoticeWrapper = FrameLayout(activity).apply {
            setPadding(dp(14), 0, dp(14), dp(6))
            visibility = View.GONE
            addView(
                vpnNoticePill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL
                )
            )
        }

        wifiThrottleNoticePill = MaterialButton(activity).apply {
            text = KokohoLocale.t(
                activity,
                org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.WIFI_THROTTLE_NOTICE_TEXT_EN,
                org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.WIFI_THROTTLE_NOTICE_TEXT_ES
            )
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.HIGHLIGHT_AMBER)
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.SURFACE_DARK)
            strokeColor = ColorStateList.valueOf(Color.WHITE)
            strokeWidth = dp(1)
            setOnClickListener {
                showWifiThrottleAdvisoryModal(activity) { syncWifiThrottleNoticeVisibility() }
            }
        }
        wifiThrottleNoticeWrapper = FrameLayout(activity).apply {
            setPadding(dp(14), 0, dp(14), dp(6))
            visibility = View.GONE
            addView(
                wifiThrottleNoticePill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL
                )
            )
        }

        hotspotAwareNoticePill = MaterialButton(activity).apply {
            text = KokohoLocale.t(
                activity,
                org.tucsoncommunity.kokoho.service.NanRemoteId.HOTSPOT_AWARE_NOTICE_TEXT_EN,
                org.tucsoncommunity.kokoho.service.NanRemoteId.HOTSPOT_AWARE_NOTICE_TEXT_ES
            )
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.HIGHLIGHT_AMBER)
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.SURFACE_DARK)
            strokeColor = ColorStateList.valueOf(Color.WHITE)
            strokeWidth = dp(1)
            setOnClickListener {
                showHotspotAwareAdvisoryModal(activity) { syncHotspotAwareNoticeVisibility() }
            }
        }
        hotspotAwareNoticeWrapper = FrameLayout(activity).apply {
            setPadding(dp(14), 0, dp(14), dp(6))
            visibility = View.GONE
            addView(
                hotspotAwareNoticePill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_HORIZONTAL
                )
            )
        }

        landscapeRail = KokohoLandscapeRail(
            activity = activity,
            onToggleSharing = { toggleSharingFromUi() },
            onSelectTab = { tab -> selectTab(tab) },
            onMenuFiltersChanged = {
                syncSdrTargets()
                updatePosture()
                onFilterChanged()
            }
        )
        landscapeRail.setCollapsed(initialRailCollapsed)

        (binding.contentArea.parent as? ViewGroup)?.removeView(binding.contentArea)
        // Hide ALL remaining legacy XML children in rootLinear (including the unnamed threatBanner
        // FrameLayout wrapper) so none can keep width=MATCH_PARENT and collapse rightMainColumn in landscape.
        for (i in 0 until rootLinear.childCount) {
            rootLinear.getChildAt(i).visibility = View.GONE
        }
        binding.contentArea.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        )

        rightMainColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(vpnNoticeWrapper)
            addView(wifiThrottleNoticeWrapper)
            addView(hotspotAwareNoticeWrapper)
            addView(binding.contentArea)
        }

        rootLinear.addView(topHeaderBar, 0)
        rootLinear.addView(tabRow, 1)
        rootLinear.addView(landscapeRail.root, 2)
        rootLinear.addView(rightMainColumn, 3)

        // 3. Build Full-Screen MONITOR View:
        //    - Status pill ("PERIPHERY PRESENCE", "HEADING THIS WAY", "IMMINENT PROXIMITY")
        //    - Stacked agency blocks in strict priority rank order (ICE, DHS Air, CBP, HSI, Other Fed, Sheriff/TPD/Drone)
        //    - Inline subtext below each agency: `x2 · ±650 ft · 1m ago`
        //    - Tapping an agency opens the Distinct Agents List modal
        postureBadge = TextView(activity).apply {
            text = PostureColor.GREEN.badgeLabel
            textSize = 12f
            letterSpacing = 0.08f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(6), dp(16), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x38000000)
                setStroke(dp(1), 0x44FFFFFF)
            }
            visibility = View.GONE
        }

        postureHeadline = TextView(activity).apply {
            text = "No detections nearby"
            textSize = 36f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(14), dp(20), dp(4))
        }

        postureDistance = TextView(activity).apply {
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xEEFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(2), dp(20), dp(10))
            visibility = View.GONE
        }

        agencyStackContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
        }

        panicKyrButton = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, "Know your rights!", "Conoce tus derechos!")
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(Color.WHITE)
            setTextColor(0xFFB71C1C.toInt())
            strokeColor = ColorStateList.valueOf(0xFFB71C1C.toInt())
            strokeWidth = dp(2)
            visibility = View.GONE
            setOnClickListener {
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                    activity = activity,
                    title = KokohoLocale.kyrTitle(activity)
                ) { body, dismiss ->
                    val msgTv = TextView(activity).apply {
                        text = KokohoLocale.kyrBody(activity)
                        textSize = 14.5f
                        setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
                        setLineSpacing(0f, 1.3f)
                        setPadding(0, dp(2), 0, dp(14))
                    }
                    body.addView(msgTv)
                    val btnRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                    }
                    val closeBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(
                        activity,
                        KokohoLocale.t(activity, "Close", "Cerrar")
                    ) {
                        dismiss()
                    }
                    btnRow.addView(closeBtn)
                    body.addView(btnRow)
                }
            }
        }

        heroInner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(18), dp(16), dp(18), dp(16))
            addView(postureBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            addView(postureHeadline)
            addView(postureDistance)
            addView(panicKyrButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
                bottomMargin = dp(6)
            })
            addView(agencyStackContainer)
        }

        val heroScroll = ScrollView(activity).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(
                FrameLayout(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    addView(
                        heroInner,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER
                        )
                    )
                }
            )
        }

        bottomConfidenceBar = TextView(activity).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x3D000000)
                setStroke(dp(1), 0x55FFFFFF)
            }
            visibility = View.GONE
            setOnClickListener {
                val primary = latestSnapshot?.primaryThreat ?: return@setOnClickListener
                activity.startActivity(
                    Intent(activity, DeviceDetailActivity::class.java)
                        .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${primary.uuid}")
                )
            }
        }

        panicSubtext = TextView(activity).apply {
            text = panicSubtextCopy()
            textSize = 12.5f
            setTextColor(0xD9FFFFFF.toInt())
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.15f)
            setPadding(dp(8), dp(2), dp(8), 0)
            visibility = View.VISIBLE
        }

        panicHoldButton = MaterialButton(activity).apply {
            text = panicIdleLabel()
            isAllCaps = false
            textSize = 19f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            minHeight = dp(68)
            minimumHeight = dp(68)
            minWidth = dp(220)
            minimumWidth = dp(220)
            setPadding(dp(32), dp(14), dp(32), dp(14))
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(0xFFC62828.toInt())
            setTextColor(Color.WHITE)
            strokeColor = ColorStateList.valueOf(0xCCFFFFFF.toInt())
            strokeWidth = dp(2)
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (panicHoldRunnable == null && v.width > 0) {
                    val locked = maxOf(minWidth, v.width)
                    if (locked != minWidth || locked != minimumWidth) {
                        minWidth = locked
                        minimumWidth = locked
                    }
                }
            }
            setOnTouchListener { v, ev ->
                when (ev.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        panicHoldStartMs = System.currentTimeMillis()
                        val lockW = maxOf(width, measuredWidth, minWidth, minimumWidth, computeIdlePanicMinWidthPx(isLandscapeShellActive))
                        if (lockW > 0) {
                            minWidth = lockW
                            minimumWidth = lockW
                            val lp = (layoutParams as? LinearLayout.LayoutParams)
                                ?: LinearLayout.LayoutParams(lockW, ViewGroup.LayoutParams.WRAP_CONTENT)
                            lp.width = lockW
                            layoutParams = lp
                        }
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                        text = "5s..."
                        panicHoldRunnable?.let { panicHoldHandler.removeCallbacks(it) }
                        val tick = object : Runnable {
                            override fun run() {
                                val elapsed = System.currentTimeMillis() - panicHoldStartMs
                                val remSec = ((5000L - elapsed + 999L) / 1000L).coerceIn(1L, 5L)
                                if (elapsed >= 5000L) {
                                    panicHoldRunnable = null
                                    restorePanicHoldIdleUi()
                                    triggerPanicFromMonitor()
                                } else {
                                    text = "${remSec}s..."
                                    panicHoldHandler.postDelayed(this, 200L)
                                }
                            }
                        }
                        panicHoldRunnable = tick
                        panicHoldHandler.postDelayed(tick, 200L)
                        true
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        panicHoldRunnable?.let { panicHoldHandler.removeCallbacks(it) }
                        panicHoldRunnable = null
                        restorePanicHoldIdleUi()
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        syncPanicButtonWidthLock(landscape = false)

        panicAllClearButton = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, "All Clear", "Todo Despejado")
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(0xFF15803D.toInt())
            setTextColor(Color.WHITE)
            setOnClickListener {
                val st = activePanicState ?: return@setOnClickListener
                PanicAlertManager.sendAllClear(activity, st.panic.panicId) {
                    activity.runOnUiThread { updatePosture() }
                }
                Toast.makeText(
                    activity,
                    KokohoLocale.t(activity, "All Clear reported (3 people needed to clear).", "Despejado reportado (se necesitan 3 personas)."),
                    Toast.LENGTH_SHORT
                ).show()
                updatePosture()
            }
        }

        panicFalseAlarmButton = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, "False Alarm", "Falsa Alarma")
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(0xFF334155.toInt())
            setTextColor(Color.WHITE)
            visibility = View.GONE
            setOnClickListener {
                val st = activePanicState ?: return@setOnClickListener
                PanicAlertManager.sendFalseAlarm(activity, st.panic.panicId) {
                    activity.runOnUiThread { updatePosture() }
                }
            }
        }

        panicActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            addView(panicAllClearButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            })
            addView(panicFalseAlarmButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        bottomFooterWrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(16), dp(6), dp(16), dp(18))
            addView(
                bottomConfidenceBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            )
            addView(
                panicHoldButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                panicSubtext,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(12)
                    marginEnd = dp(12)
                    topMargin = dp(8)
                }
            )
            addView(
                panicActionRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        bluetoothNoticePill = MaterialButton(activity).apply {
            text = KokohoLocale.t(activity, "Turn On Bluetooth for Bodycam & Cruiser BLE", "Enciende Bluetooth para camaras y patrullas")
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            cornerRadius = dp(999)
            backgroundTintList = ColorStateList.valueOf(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.HIGHLIGHT_AMBER)
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.SURFACE_DARK)
            strokeColor = ColorStateList.valueOf(Color.WHITE)
            strokeWidth = dp(1)
            visibility = View.GONE
            setOnClickListener {
                runCatching {
                    activity.startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }.onFailure {
                    runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
            }
        }

        monitorContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(
                FrameLayout(activity).apply {
                    setPadding(dp(16), dp(6), dp(16), 0)
                    addView(
                        bluetoothNoticePill,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER_HORIZONTAL
                        )
                    )
                }
            )
            addView(heroScroll)
            addView(bottomFooterWrapper)
        }

        binding.contentArea.addView(monitorContainer)
        refreshSearchTabVisibility()

        val selfRef = java.lang.ref.WeakReference(this)
        val unregisterRef = AtomicReference<(() -> Unit)?>(null)
        val unreg = DeviceTrustManager.addTrustStateListener {
            val v = selfRef.get()
            if (v == null || v.destroyed || v.activity.isDestroyed || v.activity.isFinishing) {
                unregisterRef.getAndSet(null)?.invoke()
            } else {
                v.syncVpnNoticeVisibility()
                v.refreshSearchTabVisibility()
                v.searchView?.onTrustOrVaultUpdated()
                v.onFilterChanged()
            }
        }
        unregisterRef.set(unreg)
        unregisterTrustListener = unreg

        val themeUnregRef = AtomicReference<(() -> Unit)?>(null)
        val themeUnreg = org.tucsoncommunity.kokoho.util.Prefs.addThemeListener {
            val v = selfRef.get()
            if (v == null || v.destroyed || v.activity.isDestroyed || v.activity.isFinishing) {
                themeUnregRef.getAndSet(null)?.invoke()
            } else {
                v.activity.runOnUiThread {
                    if (!v.destroyed && !v.activity.isDestroyed && !v.activity.isFinishing) {
                        v.applySurfaceThemeColors()
                    }
                }
            }
        }
        themeUnregRef.set(themeUnreg)
        unregisterThemeListener = themeUnreg

        val usbUnregRef = AtomicReference<(() -> Unit)?>(null)
        val usbUnreg = org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.addListener { usbState ->
            val v = selfRef.get()
            if (v == null || v.destroyed || v.activity.isDestroyed || v.activity.isFinishing) {
                usbUnregRef.getAndSet(null)?.invoke()
            } else {
                v.activity.runOnUiThread {
                    if (!v.destroyed && !v.activity.isDestroyed && !v.activity.isFinishing) {
                        v.syncHeaderSubtitle()
                        if (usbState == org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.State.USB_DROPPED ||
                            usbState == org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.State.ONBOARD_ONLY
                        ) {
                            KokohoPostureEngine.requestEvaluationAsync(v.activity, urgent = true)
                        }
                    }
                }
            }
        }
        usbUnregRef.set(usbUnreg)
        unregisterUsbListener = usbUnreg

        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                selfRef.get()?.destroy()
            }
        }
        lifecycleObserver = observer
        activity.lifecycle.addObserver(observer)

        DeviceTrustManager.ensureEnrolledAsync(activity) {
            val v = selfRef.get()
            if (v == null || v.destroyed || v.activity.isDestroyed || v.activity.isFinishing) {
                return@ensureEnrolledAsync
            }
            v.initialSyncCompleted.set(true)
            v.syncVpnNoticeVisibility()
            v.refreshSearchTabVisibility()
            v.searchView?.onTrustOrVaultUpdated()
            v.onFilterChanged()
        }

        syncRunningState(ScanForegroundService.isRunning)
        syncWifiThrottleNoticeVisibility()
        applyOrientationLayout(activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
        selectTab(initialTab)

        KokohoLocale.getLocaleCode(activity)
        localeCollectJob = activity.lifecycleScope.launch {
            KokohoLocale.localeFlow.collect {
                val v = selfRef.get() ?: return@collect
                if (!v.destroyed && !v.activity.isDestroyed && !v.activity.isFinishing) {
                    v.refreshLocalization()
                }
            }
        }
    }

    private fun toggleSharingFromUi() {
        if (!KokohoSignatures.isContributionAllowedInSettings(activity)) {
            Toast.makeText(
                activity,
                "Contribution is disabled. Enable it in Settings > Privacy to share observations.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            val next = !KokohoSignatures.isSharingActive(activity)
            KokohoSignatures.setSharingActive(activity, next)
            syncSharePillState()
            val msg = if (next) {
                "Sharing ON"
            } else {
                "Sharing paused (local-only mode)"
            }
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        if (destroyed || activity.isDestroyed || activity.isFinishing) return
        applyOrientationLayout(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }

    fun applyOrientationLayout(landscape: Boolean) {
        if (destroyed) return
        isLandscapeShellActive = landscape
        val rootLinear = binding.root as LinearLayout
        rootLinear.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        topHeaderBar.visibility = if (landscape) View.GONE else View.VISIBLE
        tabRow.visibility = if (landscape) View.GONE else View.VISIBLE
        landscapeRail.root.visibility = if (landscape) View.VISIBLE else View.GONE

        rightMainColumn.layoutParams = if (landscape) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        monitorContainer.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        captureView?.root?.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        searchView?.root?.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )

        // Compact Monitor vertical spacing in landscape so headlines, agency stack, and PANIC fit cleanly without clipping
        if (landscape) {
            heroInner.setPadding(dp(14), dp(6), dp(14), dp(6))
            postureHeadline.textSize = 28f
            postureHeadline.setPadding(dp(14), dp(4), dp(14), dp(2))
            postureDistance.textSize = 14.5f
            postureDistance.setPadding(dp(14), dp(2), dp(14), dp(4))
            panicHoldButton.textSize = 16f
            panicHoldButton.minHeight = dp(48)
            panicHoldButton.minimumHeight = dp(48)
            panicHoldButton.setPadding(dp(24), dp(8), dp(24), dp(8))
            syncPanicButtonWidthLock(landscape = true)
            panicSubtext.textSize = 11.5f
            panicSubtext.setPadding(dp(8), 0, dp(8), 0)
            (panicSubtext.layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = dp(4)
                bottomMargin = 0
                marginStart = dp(12)
                marginEnd = dp(12)
            }
            bottomFooterWrapper.setPadding(dp(12), dp(4), dp(12), dp(6))
        } else {
            heroInner.setPadding(dp(18), dp(16), dp(18), dp(16))
            postureHeadline.textSize = 36f
            postureHeadline.setPadding(dp(20), dp(14), dp(20), dp(4))
            postureDistance.textSize = 16.5f
            postureDistance.setPadding(dp(20), dp(2), dp(20), dp(10))
            panicHoldButton.textSize = 19f
            panicHoldButton.minHeight = dp(68)
            panicHoldButton.minimumHeight = dp(68)
            panicHoldButton.setPadding(dp(32), dp(14), dp(32), dp(14))
            syncPanicButtonWidthLock(landscape = false)
            panicSubtext.textSize = 12.5f
            panicSubtext.setPadding(dp(8), dp(2), dp(8), 0)
            (panicSubtext.layoutParams as? LinearLayout.LayoutParams)?.apply {
                topMargin = dp(8)
                bottomMargin = 0
                marginStart = dp(12)
                marginEnd = dp(12)
            }
            bottomFooterWrapper.setPadding(dp(16), dp(6), dp(16), dp(14))
        }

        captureView?.applyOrientationLayout(landscape)
        searchView?.applyOrientationLayout(landscape)
        lastAppliedThemeKey = ""
        applySurfaceThemeColors()
        rootLinear.requestLayout()
    }

    fun refreshLocalization() {
        if (destroyed || activity.isDestroyed || activity.isFinishing) return
        lastShareVisualKey = ""
        syncSharePillState()
        for ((tab, tv) in tabButtons) {
            KokohoLocale.tagCanonicalText(tv, tab.title)
            tv.text = KokohoLocale.t(activity, tab.title, tab.esTitle)
        }
        syncVpnNoticeVisibility()
        syncWifiThrottleNoticeVisibility()
        syncHeaderSubtitle()
        bluetoothNoticePill.text = KokohoLocale.t(
            activity,
            "Turn On Bluetooth for Bodycam & Cruiser BLE",
            "Enciende Bluetooth para camaras y patrullas"
        )
        panicKyrButton.text = KokohoLocale.t(activity, "Know your rights!", "Conoce tus derechos!")
        panicSubtext.text = panicSubtextCopy()
        if (panicHoldRunnable == null) {
            restorePanicHoldIdleUi()
        }
        KokohoLocale.translateViewTree(activity, topHeaderBar)
        KokohoLocale.translateViewTree(activity, tabRow)
        landscapeRail.refreshLocalization()
        searchView?.refreshLocalization()
        latestSnapshot?.let { updatePosture(System.currentTimeMillis(), it) }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        localeCollectJob?.cancel()
        localeCollectJob = null
        unregisterTrustListener?.invoke()
        unregisterTrustListener = null
        unregisterThemeListener?.invoke()
        unregisterThemeListener = null
        unregisterUsbListener?.invoke()
        unregisterUsbListener = null
        lifecycleObserver?.let { obs ->
            runCatching { activity.lifecycle.removeObserver(obs) }
        }
        lifecycleObserver = null
        stopSharePulse()
        stopPanicPulse()
        panicHoldRunnable?.let { panicHoldHandler.removeCallbacks(it) }
        panicHoldRunnable = null
        captureView?.destroy()
        captureView = null
        searchView?.destroy()
        searchView = null
    }

    fun handleVolumeKeyShutter(): Boolean =
        currentTab == Tab.CAPTURE && (captureView?.triggerShutter() == true)

    fun refreshSearchTabVisibility() {
        if (destroyed || activity.isDestroyed || activity.isFinishing) return
        // Plates are public: Monitor | Map | Capture | Search is always available to all users.
        val wantSearch = PriorityVault.isSearchAvailable(activity)
        val nextTabs = if (wantSearch) {
            listOf(Tab.MONITOR, Tab.MAP, Tab.CAPTURE, Tab.SEARCH)
        } else {
            listOf(Tab.MONITOR, Tab.MAP, Tab.CAPTURE)
        }

        if (captureView == null) {
            val cv = org.tucsoncommunity.kokoho.ui.KokohoCaptureView(
                activity = activity,
                onRequestCameraPermission = {
                    (activity as? org.tucsoncommunity.kokoho.MainActivity)?.requestCaptureCameraPermission()
                },
                onSubmittedReport = { updatePosture() }
            )
            cv.root.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            cv.root.visibility = View.GONE
            captureView = cv
            binding.contentArea.addView(cv.root)
        }

        if (wantSearch && searchView == null) {
            val sv = org.tucsoncommunity.kokoho.ui.KokohoSearchView(activity)
            sv.root.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            sv.root.visibility = View.GONE
            searchView = sv
            binding.contentArea.addView(sv.root)
        } else if (!wantSearch && searchView != null) {
            if (currentTab == Tab.SEARCH) {
                selectTab(Tab.MONITOR)
            }
            val oldSv = searchView
            searchView = null
            oldSv?.onTabUnselected()
            oldSv?.destroy()
            oldSv?.root?.let { binding.contentArea.removeView(it) }
        }

        if (nextTabs != visibleTabs) {
            visibleTabs = nextTabs
            tabButtons.clear()
            tabRow.removeAllViews()
            for (tab in visibleTabs) {
                val tv = TextView(activity).apply {
                    text = KokohoLocale.t(activity, tab.title, tab.esTitle)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(2)
                        marginEnd = dp(2)
                    }
                    setOnClickListener { selectTab(tab) }
                }
                tabButtons[tab] = tv
                tabRow.addView(tv)
            }
            val snapColor = (latestSnapshot?.color ?: PostureColor.GREEN).colorArgb
            landscapeRail.setTabs(visibleTabs, currentTab, snapColor)
            lastAppliedThemeKey = ""
            applySurfaceThemeColors()
        }
    }

    private fun startSharePulse() {
        if (sharePulseAnimator?.isStarted == true) return
        sharePulseAnimator = ValueAnimator.ofFloat(0.18f, 1.0f).apply {
            duration = 1_150L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val frac = (anim.animatedValue as? Float) ?: 1.0f
                sharingIndicatorDrawable.pulseFraction = frac
                sharingIndicatorDrawable.invalidateSelf()
                shareToggleButton.invalidate()
                landscapeRail.updateSharePulseFraction(frac)
            }
            start()
        }
    }

    private fun stopSharePulse() {
        sharePulseAnimator?.cancel()
        sharePulseAnimator = null
    }

    private var lastShareVisualKey = ""

    fun syncSharePillState() {
        val allowedInSettings = KokohoSignatures.isContributionAllowedInSettings(activity)
        val sharingNow = KokohoSignatures.isSharingActive(activity)
        val localeCode = KokohoLocale.getLocaleCode(activity)
        val shareKey = "$allowedInSettings|$sharingNow|$runningState|$localeCode"
        if (shareKey == lastShareVisualKey) return
        lastShareVisualKey = shareKey
        when {
            !allowedInSettings -> {
                stopSharePulse()
                shareToggleButton.icon = null
                shareToggleButton.iconPadding = 0
                shareToggleButton.setPadding(dp(15), 0, dp(15), 0)
                KokohoLocale.tagCanonicalText(shareToggleButton, "Share")
                shareToggleButton.text = KokohoLocale.t(activity, "Share", "Compartir")
                shareToggleButton.backgroundTintList = ColorStateList.valueOf(0x33455A64)
                shareToggleButton.strokeColor = ColorStateList.valueOf(0x55FFFFFF)
                shareToggleButton.strokeWidth = dp(1)
                shareToggleButton.setTextColor(0xAAFFFFFF.toInt())
                shareToggleButton.alpha = 0.55f
                shareToggleButton.invalidate()
                TooltipCompat.setTooltipText(
                    shareToggleButton,
                    "Contribution disabled. Enable in Settings > Privacy."
                )
            }
            sharingNow -> {
                sharingIndicatorDrawable.mode = SharingIndicatorMode.PULSING_RED_DOT
                shareToggleButton.icon = sharingIndicatorDrawable
                shareToggleButton.iconSize = dp(15)
                shareToggleButton.iconPadding = dp(6)
                shareToggleButton.setPadding(dp(11), 0, dp(14), 0)
                startSharePulse()
                sharingIndicatorDrawable.invalidateSelf()
                KokohoLocale.tagCanonicalText(shareToggleButton, "Stop")
                shareToggleButton.text = KokohoLocale.t(activity, "Stop", "Pausar")
                shareToggleButton.backgroundTintList = ColorStateList.valueOf(0xD912161F.toInt())
                shareToggleButton.strokeColor = ColorStateList.valueOf(0xFFFF6B6B.toInt())
                shareToggleButton.strokeWidth = dp(1)
                shareToggleButton.setTextColor(Color.WHITE)
                shareToggleButton.alpha = 1.0f
                shareToggleButton.invalidate()
                TooltipCompat.setTooltipText(
                    shareToggleButton,
                    "Sharing active. Tap Stop to pause sharing."
                )
            }
            else -> {
                stopSharePulse()
                shareToggleButton.icon = null
                shareToggleButton.iconPadding = 0
                shareToggleButton.setPadding(dp(15), 0, dp(15), 0)
                KokohoLocale.tagCanonicalText(shareToggleButton, "Share")
                shareToggleButton.text = KokohoLocale.t(activity, "Share", "Compartir")
                shareToggleButton.backgroundTintList = ColorStateList.valueOf(0x7712161F)
                shareToggleButton.strokeColor = ColorStateList.valueOf(0x99FFFFFF.toInt())
                shareToggleButton.strokeWidth = dp(1)
                shareToggleButton.setTextColor(Color.WHITE)
                shareToggleButton.alpha = 0.96f
                shareToggleButton.invalidate()
                TooltipCompat.setTooltipText(
                    shareToggleButton,
                    "Sharing off. Tap Share to contribute observations."
                )
            }
        }
        landscapeRail.syncShareState(allowedInSettings, sharingNow)
    }

    fun syncHeaderSubtitle() {
        val pres = org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.subtitleFor(activity)
        if (headerSubtitle.text?.toString() != pres.text) {
            headerSubtitle.text = pres.text
        }
        headerSubtitle.setTextColor(pres.colorArgb)
        landscapeRail.syncSensorSubtitle()
    }

    fun syncRunningState(running: Boolean) {
        runningState = running
        binding.threatBanner.visibility = View.GONE
        binding.bannerClose.visibility = View.GONE
        binding.statusText.visibility = View.GONE
        (binding.startStopButton.parent as? View)?.visibility = View.GONE
        (binding.filterChips.parent as? View)?.visibility = View.GONE
        syncSharePillState()

        val btOn = org.tucsoncommunity.kokoho.util.Permissions.isBluetoothEnabled(activity)
        bluetoothNoticePill.visibility = if (!btOn) View.VISIBLE else View.GONE
        syncVpnNoticeVisibility()
        syncWifiThrottleNoticeVisibility()
        syncHeaderSubtitle()
        applySurfaceThemeColors()
        KokohoLocale.translateViewTree(activity, topHeaderBar)
        KokohoLocale.translateViewTree(activity, tabRow)
        KokohoLocale.translateViewTree(activity, landscapeRail.root)
    }

    fun syncSdrTargets() {
        val targets = KokohoSignatures.watchedTargetsForEnabled(activity)
        SdrRadio.config = SdrRadio.config.copy(targets = targets)
    }

    fun selectTab(tab: Tab) {
        if (tab == Tab.SEARCH && searchView == null) return
        val wasSearch = currentTab == Tab.SEARCH
        val wasCapture = currentTab == Tab.CAPTURE
        currentTab = tab
        (binding.filterChips.parent as? View)?.visibility = View.GONE

        when (tab) {
            Tab.MONITOR -> {
                if (wasSearch) searchView?.onTabUnselected()
                if (wasCapture) captureView?.onTabUnselected()
                searchView?.root?.visibility = View.GONE
                captureView?.root?.visibility = View.GONE
                onSwitchPanes(emptySet())
                binding.mapPane.visibility = View.GONE
                binding.radarPane.visibility = View.GONE
                binding.listFrame.visibility = View.GONE
                monitorContainer.visibility = View.VISIBLE
                latestSnapshot?.let { updatePosture(System.currentTimeMillis(), it) }
            }
            Tab.MAP -> {
                if (wasSearch) searchView?.onTabUnselected()
                if (wasCapture) captureView?.onTabUnselected()
                searchView?.root?.visibility = View.GONE
                captureView?.root?.visibility = View.GONE
                monitorContainer.visibility = View.GONE
                onSwitchPanes(setOf("map"))
            }
            Tab.CAPTURE -> {
                if (wasSearch) searchView?.onTabUnselected()
                searchView?.root?.visibility = View.GONE
                monitorContainer.visibility = View.GONE
                onSwitchPanes(emptySet())
                binding.mapPane.visibility = View.GONE
                binding.radarPane.visibility = View.GONE
                binding.listFrame.visibility = View.GONE
                captureView?.let { cv ->
                    cv.root.visibility = View.VISIBLE
                    cv.onTabSelected()
                }
            }
            Tab.SEARCH -> {
                val sv = searchView ?: return
                if (wasCapture) captureView?.onTabUnselected()
                captureView?.root?.visibility = View.GONE
                monitorContainer.visibility = View.GONE
                onSwitchPanes(emptySet())
                binding.mapPane.visibility = View.GONE
                binding.radarPane.visibility = View.GONE
                binding.listFrame.visibility = View.GONE
                sv.root.visibility = View.VISIBLE
                sv.onTabSelected()
            }
        }
        applySurfaceThemeColors()
        KokohoLocale.translateViewTree(activity, topHeaderBar)
        KokohoLocale.translateViewTree(activity, tabRow)
        KokohoLocale.translateViewTree(activity, landscapeRail.root)
    }

    private var lastAppliedThemeKey = ""

    private fun applySurfaceThemeColors() {
        val snapColor = (latestSnapshot?.color ?: PostureColor.GREEN).colorArgb
        val darkUi = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.isDarkUi(activity)
        val themeKey = "$snapColor|${currentTab.name}|$darkUi"
        if (themeKey == lastAppliedThemeKey) return
        lastAppliedThemeKey = themeKey

        binding.root.setBackgroundColor(snapColor)
        monitorContainer.setBackgroundColor(snapColor)
        binding.listFrame.setBackgroundColor(snapColor)
        org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.applyThemedBrandIcon(activity, headerLogo, radiusDp = 7, padDp = 4)
        headerTitle.setTextColor(Color.WHITE)
        val isStagingHost = KokohoHubClient.hubUrl(activity).contains("kokoho-next", ignoreCase = true)
        stagingChannelPill.visibility = if (isStagingHost || org.tucsoncommunity.kokoho.BuildConfig.DEBUG) View.VISIBLE else View.GONE
        syncHeaderSubtitle()
        captureView?.applyTheme()
        searchView?.applyTheme()

        for ((t, btn) in tabButtons) {
            val selected = t == currentTab
            btn.background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                if (selected) {
                    setColor(Color.WHITE)
                } else {
                    setColor(0x33000000)
                    setStroke(dp(1), 0x44FFFFFF)
                }
            }
            btn.setTextColor(if (selected) snapColor else Color.WHITE)
        }
        landscapeRail.applyTheme(currentTab, snapColor)
    }

    fun syncVpnNoticeVisibility() {
        val nextText = KokohoLocale.t(activity, VpnGeoGate.VPN_NOTICE_TEXT_EN, VpnGeoGate.VPN_NOTICE_TEXT_ES)
        if (vpnNoticePill.text?.toString() != nextText) {
            vpnNoticePill.text = nextText
        }
        val showNotice = VpnGeoGate.shouldShowVpnNotice(activity)
        vpnNoticeWrapper.visibility = if (showNotice) View.VISIBLE else View.GONE
    }

    fun syncWifiThrottleNoticeVisibility() {
        val nextText = KokohoLocale.t(
            activity,
            org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.WIFI_THROTTLE_NOTICE_TEXT_EN,
            org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.WIFI_THROTTLE_NOTICE_TEXT_ES
        )
        if (wifiThrottleNoticePill.text?.toString() != nextText) {
            wifiThrottleNoticePill.text = nextText
        }
        val showNotice = org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.shouldShowWifiThrottleNotice(activity)
        wifiThrottleNoticeWrapper.visibility = if (showNotice) View.VISIBLE else View.GONE
    }

    fun syncHotspotAwareNoticeVisibility() {
        val nextText = KokohoLocale.t(
            activity,
            org.tucsoncommunity.kokoho.service.NanRemoteId.HOTSPOT_AWARE_NOTICE_TEXT_EN,
            org.tucsoncommunity.kokoho.service.NanRemoteId.HOTSPOT_AWARE_NOTICE_TEXT_ES
        )
        if (hotspotAwareNoticePill.text?.toString() != nextText) {
            hotspotAwareNoticePill.text = nextText
        }
        val showNotice = org.tucsoncommunity.kokoho.service.NanRemoteId.shouldShowHotspotAwareNotice(activity)
        hotspotAwareNoticeWrapper.visibility = if (showNotice) View.VISIBLE else View.GONE
    }

    fun updatePosture(nowMs: Long = System.currentTimeMillis(), precomputed: PostureSnapshot? = null) {
        syncVpnNoticeVisibility()
        syncWifiThrottleNoticeVisibility()
        syncHotspotAwareNoticeVisibility()
        syncHeaderSubtitle()
        refreshSearchTabVisibility()
        syncSharePillState()
        val snap = precomputed ?: KokohoPostureEngine.peekImmediateMapSnapshot(activity, nowMs).also {
            KokohoPostureEngine.requestEvaluationAsync(activity)
        }
        latestSnapshot = snap

        // While the Map or Search tab is active, skip hidden Monitor view inflation/layout churn.
        if (currentTab == Tab.MAP || currentTab == Tab.SEARCH) {
            stopPanicPulse()
            applySurfaceThemeColors()
            return
        }

        val myLatLon = PanicAlertManager.currentDeviceLatLon(activity)
        val panicState = PanicAlertManager.evaluateProximity(activity, myLatLon?.first, myLatLon?.second)
        activePanicState = panicState
        if (panicState != null && !panicState.isFalseAlarmNotice) {
            startPanicPulse()
            val distText = KokohoLocale.formatAway(activity, panicState.distanceMeters)
            postureBadge.text = KokohoLocale.t(activity, "PANIC ALARM", "ALARMA DE PANICO")
            postureBadge.visibility = View.VISIBLE
            postureHeadline.text = panicState.panic.upgradedSummary.ifBlank {
                KokohoLocale.t(activity, "PANIC ALARM", "ALARMA DE PANICO")
            }
            postureHeadline.visibility = View.VISIBLE
            postureHeadline.setOnClickListener(null)
            postureDistance.text = "$distText · ${KokohoLocale.t(activity, "Seek safety if applicable.", "Busca resguardo si aplica.")}"
            postureDistance.visibility = View.VISIBLE
            postureDistance.setOnClickListener(null)
            panicKyrButton.text = KokohoLocale.t(activity, "Know your rights!", "Conoce tus derechos!")
            panicKyrButton.visibility = View.VISIBLE
            agencyStackContainer.removeAllViews()
            agencyStackContainer.visibility = View.GONE
            bottomConfidenceBar.visibility = View.GONE
            panicHoldRunnable?.let { panicHoldHandler.removeCallbacks(it) }
            panicHoldRunnable = null
            panicHoldButton.visibility = View.GONE
            panicSubtext.visibility = View.GONE
            panicActionRow.visibility = View.VISIBLE
            val acCount = panicState.panic.allClearCount
            val acReq = panicState.panic.allClearRequired.coerceAtLeast(3)
            panicAllClearButton.text = KokohoLocale.t(
                activity,
                if (panicState.hasVotedAllClear) "All Clear Sent ($acCount/$acReq)" else "All Clear ($acCount/$acReq)",
                if (panicState.hasVotedAllClear) "Despejado ($acCount/$acReq)" else "Todo Despejado ($acCount/$acReq)"
            )
            panicAllClearButton.isEnabled = !panicState.hasVotedAllClear
            panicFalseAlarmButton.visibility = if (panicState.isOriginator) View.VISIBLE else View.GONE
            return
        } else {
            stopPanicPulse()
            panicKyrButton.visibility = View.GONE
            panicActionRow.visibility = View.GONE
            panicHoldButton.visibility = View.VISIBLE
            panicSubtext.visibility = View.VISIBLE
            panicSubtext.text = panicSubtextCopy()
            if (panicHoldRunnable == null) {
                restorePanicHoldIdleUi()
            }
        }

        postureHeadline.text = snap.headline
        val groups = snap.monitorGroups
        val operations = snap.activeOperations

        fun appendOperationHeroCards() {
            for (op in operations) {
                val heroCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(0x44000000)
                        setStroke(dp(2), 0xCCFDE68A.toInt())
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(dp(12), dp(4), dp(12), dp(8))
                    }
                    setOnClickListener {
                        showOperationUnitsDialog(op, snap, nowMs)
                    }
                }
                val line1Tv = TextView(activity).apply {
                    text = op.headline
                    textSize = 20f
                    typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                val line2Tv = TextView(activity).apply {
                    text = op.tallyLine
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(0xFFFDE68A.toInt())
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                }
                heroCard.addView(line1Tv)
                if (op.tallyLine.isNotBlank()) {
                    heroCard.addView(line2Tv)
                }
                agencyStackContainer.addView(heroCard)
            }
        }

        if ((groups.isNotEmpty() && snap.primaryThreat != null) || operations.isNotEmpty()) {
            if (panicState?.isFalseAlarmNotice == true) {
                postureBadge.text = KokohoLocale.t(
                    activity,
                    "Area panic alert was a false alarm. · Dismiss",
                    "La alerta de panico en la zona fue falsa alarma. · Cerrar"
                )
                postureBadge.setOnClickListener {
                    PanicAlertManager.dismissFalseAlarm(activity, panicState.panic.panicId)
                    updatePosture()
                }
            } else {
                postureBadge.text = if (groups.isNotEmpty()) {
                    snap.color.badgeLabel
                } else {
                    KokohoLocale.t(activity, "ACTIVE OPERATION", "OPERACION ACTIVA")
                }
                postureBadge.setOnClickListener(null)
            }
            postureBadge.visibility = View.VISIBLE

            if (groups.isNotEmpty()) {
                // Keep postureHeadline / postureDistance populated for the lead agency and render
                // all active agencies in strict priority rank order (ICE, DHS Air, CBP, HSI, Other Fed, Sheriff/TPD/Drone).
                val leadGroup = groups.first()
                postureHeadline.text = leadGroup.formatMonitorHeadline()
                postureHeadline.visibility = View.VISIBLE
                postureHeadline.setOnClickListener {
                    showDistinctAgentsDialog(leadGroup, nowMs)
                }

                postureDistance.text = leadGroup.formatMonitorSubtext(activity, nowMs)
                postureDistance.visibility = View.VISIBLE
                postureDistance.setOnClickListener {
                    showDistinctAgentsDialog(leadGroup, nowMs)
                }
            } else {
                val leadOp = operations.first()
                postureHeadline.text = leadOp.headline
                postureHeadline.visibility = View.VISIBLE
                postureHeadline.setOnClickListener {
                    showOperationUnitsDialog(leadOp, snap, nowMs)
                }
                postureDistance.text = leadOp.tallyLine
                postureDistance.visibility = if (leadOp.tallyLine.isNotBlank()) View.VISIBLE else View.GONE
                postureDistance.setOnClickListener {
                    showOperationUnitsDialog(leadOp, snap, nowMs)
                }
            }

            agencyStackContainer.removeAllViews()
            appendOperationHeroCards()
            if (groups.size > 1) {
                for (g in groups.drop(1)) {
                    val block = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(16), dp(12), dp(16), dp(8))
                        setOnClickListener {
                            showDistinctAgentsDialog(g, nowMs)
                        }
                    }
                    val titleTv = TextView(activity).apply {
                        text = g.formatMonitorHeadline()
                        textSize = 32f
                        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                    }
                    val subTv = TextView(activity).apply {
                        text = g.formatMonitorSubtext(activity, nowMs)
                        textSize = 15.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(0xEEFFFFFF.toInt())
                        gravity = Gravity.CENTER
                        setPadding(0, dp(2), 0, 0)
                    }
                    block.addView(titleTv)
                    block.addView(subTv)
                    agencyStackContainer.addView(block)
                }
            }
            agencyStackContainer.visibility = if (agencyStackContainer.childCount > 0) View.VISIBLE else View.GONE

            bottomConfidenceBar.text = snap.bottomConfidenceText
            bottomConfidenceBar.visibility = if (snap.bottomConfidenceText.isNotBlank()) View.VISIBLE else View.GONE
        } else {
            if (panicState?.isFalseAlarmNotice == true) {
                postureBadge.text = KokohoLocale.t(
                    activity,
                    "Area panic alert was a false alarm. · Dismiss",
                    "La alerta de panico en la zona fue falsa alarma. · Cerrar"
                )
                postureBadge.setOnClickListener {
                    PanicAlertManager.dismissFalseAlarm(activity, panicState.panic.panicId)
                    updatePosture()
                }
                postureBadge.visibility = View.VISIBLE
            } else {
                postureBadge.text = ""
                postureBadge.setOnClickListener(null)
                postureBadge.visibility = View.GONE
            }
            postureHeadline.text = KokohoLocale.t(activity, "No detections nearby", "Sin detecciones cercanas")
            postureHeadline.visibility = View.VISIBLE
            postureHeadline.setOnClickListener(null)
            postureDistance.text = ""
            postureDistance.visibility = View.GONE
            agencyStackContainer.removeAllViews()
            agencyStackContainer.visibility = View.GONE
            bottomConfidenceBar.text = ""
            bottomConfidenceBar.visibility = View.GONE
        }

        applySurfaceThemeColors()
        KokohoLocale.translateViewTree(activity, topHeaderBar)
        KokohoLocale.translateViewTree(activity, tabRow)
        KokohoLocale.translateViewTree(activity, landscapeRail.root)
    }

    private fun triggerPanicFromMonitor() {
        val loc = PanicAlertManager.currentDeviceLatLon(activity) ?: (32.2226 to -110.9747)
        PanicAlertManager.triggerPanic(activity, loc.first, loc.second) { panic ->
            activity.runOnUiThread {
                updatePosture()
                org.tucsoncommunity.kokoho.ui.KokohoReportWizard.open(
                    activity = activity,
                    mode = org.tucsoncommunity.kokoho.ui.KokohoReportWizard.Mode.NEW_SIGHTING,
                    droppedLat = panic.lat,
                    droppedLon = panic.lon,
                    panicId = panic.panicId
                ) {
                    updatePosture()
                }
            }
        }
    }

    private fun startPanicPulse() {
        if (panicPulseAnimator?.isStarted == true) return
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                val r = (0xD5 + ((0xFF - 0xD5) * f)).toInt()
                val g = (0x00 + (0xEB * f)).toInt()
                val b = (0x00 + (0xEE * f)).toInt()
                val bg = Color.rgb(r, g, b)
                monitorContainer.setBackgroundColor(bg)
                val ink = if (f > 0.55f) 0xFF991B1B.toInt() else Color.WHITE
                postureHeadline.setTextColor(ink)
                postureDistance.setTextColor(ink)
            }
        }
        panicPulseAnimator = anim
        anim.start()
    }

    private fun stopPanicPulse() {
        panicPulseAnimator?.cancel()
        panicPulseAnimator = null
        postureHeadline.setTextColor(Color.WHITE)
        postureDistance.setTextColor(0xEEFFFFFF.toInt())
    }

    fun openDetectionOnMap(unit: EvaluatedThreat) {
        val main = activity as? org.tucsoncommunity.kokoho.MainActivity
        if (main != null) {
            main.focusEntityOnMap(unit.uuid, unit.lat, unit.lon)
        } else {
            selectTab(Tab.MAP)
        }
    }

    /**
     * Opens the Distinct Agents List modal for a tapped [AgencyMonitorGroup] (#25):
     * Shows each distinct agent/unit with its photo or deterministic Gravatar/Identicon avatar,
     * verified Name/Badge/Vehicle or RID/OUI/UAS ID/ICAO Hex, accuracy radius, and staleness time.
     * Tapping an agent opens [DeviceDetailActivity], or tapping "View on Map" jumps directly to the Map.
     */
    fun showDistinctAgentsDialog(group: AgencyMonitorGroup, nowMs: Long = System.currentTimeMillis()) {
        if (group.distinctUnits.size == 1) {
            val single = group.distinctUnits.first()
            activity.startActivity(
                Intent(activity, DeviceDetailActivity::class.java)
                    .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${single.uuid}")
            )
            return
        }
        val dialog = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.cardDrawable(
                activity,
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceBg(activity),
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderStrong(activity),
                18
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, dp(10))
        }
        val headerTv = TextView(activity).apply {
            text = "${group.agency.friendlyLabel}: ${group.totalDistinctCount} Distinct ${if (group.totalDistinctCount == 1) "Detection" else "Detections"}"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = android.widget.ImageButton(activity).apply {
            contentDescription = "Close"
            background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.pillDrawable(
                activity,
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceElevated(activity),
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderSubtle(activity)
            )
            setImageDrawable(
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconKind.CLOSE_X,
                    strokeColor = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity)
                )
            )
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(headerTv)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = ScrollView(activity)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(container)
        outer.addView(scroll)

        for (unit in group.distinctUnits) {
            val witness = KokohoSignatures.getWitnessReport(activity, unit.uuid, approvedOnly = false)

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.cardDrawable(
                    activity,
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceCard(activity),
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderSubtle(activity),
                    10
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    dialog.dismiss()
                    activity.startActivity(
                        Intent(activity, DeviceDetailActivity::class.java)
                            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${unit.uuid}")
                    )
                }
            }

            val avatarView = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginEnd = dp(12)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(
                    renderAgentAvatarBitmap(
                        context = activity,
                        entityUuid = unit.uuid,
                        photoDataUrl = witness?.photoDataUrl,
                        sizePx = dp(44),
                        agency = unit.agency,
                        whatCode = when {
                            unit.isDrone || unit.agency == KokohoAgency.DRONE -> "DRONE"
                            unit.isHelicopter -> "HELICOPTER"
                            unit.isAircraft -> "FIXED_WING"
                            else -> unit.whatCode
                        },
                        bodyOrAirframeHint = listOfNotNull(
                            witness?.vehicleBodyType,
                            witness?.vehicleMake,
                            witness?.vehicleModel,
                            unit.derivedCard?.whatResolution,
                            unit.label
                        ).joinToString(" ").takeIf { it.isNotBlank() }
                    )
                )
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val primaryTitle = KokohoSignatures.formatHighestOrderTitle(unit, witness)
            val hwLine = unit.hardwareIdentifier
                ?: unit.evidenceSources.firstOrNull()?.facetKey
                ?: unit.uuid.take(8)

            val accStr = KokohoPostureEngine.formatAccuracyOrEdge(activity, unit)
            val ageStr = KokohoPostureEngine.formatStalenessAge(nowMs - unit.updatedAtMs)
            val altExtra = if (unit.altitudeFtAgl != null) " · ${unit.altitudeFtAgl} ft AGL" else ""

            val nameTv = TextView(activity).apply {
                text = primaryTitle
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
            }
            val idTv = TextView(activity).apply {
                text = hwLine
                textSize = 13f
                typeface = Typeface.MONOSPACE
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentText(activity))
                setPadding(0, dp(2), 0, 0)
            }
            val metaTv = TextView(activity).apply {
                text = "$accStr$altExtra · $ageStr · ${unit.combinedConfidence}% conf"
                textSize = 13f
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkSecondary(activity))
                setPadding(0, dp(2), 0, 0)
            }

            textCol.addView(nameTv)
            textCol.addView(idTv)
            textCol.addView(metaTv)

            row.addView(avatarView)
            row.addView(textCol)
            if (unit.lat != null && unit.lon != null) {
                val mapBtn = TextView(activity).apply {
                    text = KokohoLocale.t(activity, "View on Map", "Ver Mapa")
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.onAccentFill(activity))
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.pillDrawable(
                        activity,
                        org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentFill(activity),
                        org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderStrong(activity)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8) }
                    setOnClickListener {
                        dialog.dismiss()
                        openDetectionOnMap(unit)
                    }
                }
                row.addView(mapBtn)
            }
            container.addView(row)
        }

        dialog.setContentView(outer)
        dialog.show()
    }

    /**
     * Opens the constituent units modal for a multi-unit [SurfacedOperationInfo] rollup card.
     */
    fun showOperationUnitsDialog(
        op: SurfacedOperationInfo,
        snap: PostureSnapshot,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val idSet = op.entityUuids.map { KokohoSignatures.normalizeEntityId(it).lowercase() }.toSet()
        val allUnits = (snap.activeThreats + snap.mapThreats).distinctBy { it.uuid }
        val members = allUnits.filter { t ->
            t.operationId == op.operationId || t.uuid.lowercase() in idSet
        }
        val leadAgency = op.agencyCodes.mapNotNull { KokohoAgency.fromCode(it) }.firstOrNull()
            ?: members.firstOrNull()?.agency
            ?: KokohoAgency.FEDERAL
        if (members.size == 1) {
            activity.startActivity(
                Intent(activity, DeviceDetailActivity::class.java)
                    .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${members.first().uuid}")
            )
            return
        }
        val dialog = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.cardDrawable(
                activity,
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceBg(activity),
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderStrong(activity),
                18
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, dp(8))
        }
        val headerCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val headerTv = TextView(activity).apply {
            text = op.headline
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
        }
        val tallyTv = TextView(activity).apply {
            text = op.tallyLine
            textSize = 13f
            setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentText(activity))
            setPadding(0, dp(2), 0, 0)
        }
        headerCol.addView(headerTv)
        if (op.tallyLine.isNotBlank()) headerCol.addView(tallyTv)
        val closeBtn = android.widget.ImageButton(activity).apply {
            contentDescription = "Close"
            background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.pillDrawable(
                activity,
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceElevated(activity),
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderSubtle(activity)
            )
            setImageDrawable(
                org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.VectorIconKind.CLOSE_X,
                    strokeColor = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity)
                )
            )
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(headerCol)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(container)
        outer.addView(scroll)

        val unitsToRender = if (members.isNotEmpty()) members else snap.activeThreats.filter { it.agency == leadAgency }
        for (unit in unitsToRender) {
            val witness = KokohoSignatures.getWitnessReport(activity, unit.uuid, approvedOnly = false)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.cardDrawable(
                    activity,
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.surfaceCard(activity),
                    org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderSubtle(activity),
                    12
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    dialog.dismiss()
                    activity.startActivity(
                        Intent(activity, DeviceDetailActivity::class.java)
                            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${unit.uuid}")
                    )
                }
            }
            val avatarView = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(
                    renderAgentAvatarBitmap(
                        context = activity,
                        entityUuid = unit.uuid,
                        photoDataUrl = witness?.photoDataUrl,
                        sizePx = dp(44),
                        agency = unit.agency,
                        whatCode = when {
                            unit.isDrone || unit.agency == KokohoAgency.DRONE -> "DRONE"
                            unit.isHelicopter -> "HELICOPTER"
                            unit.isAircraft -> "FIXED_WING"
                            else -> unit.whatCode
                        },
                        bodyOrAirframeHint = listOfNotNull(
                            witness?.vehicleBodyType,
                            witness?.vehicleMake,
                            witness?.vehicleModel,
                            unit.derivedCard?.whatResolution,
                            unit.label
                        ).joinToString(" ").takeIf { it.isNotBlank() }
                    )
                )
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val dc = unit.derivedCard
            val primaryTitle = KokohoSignatures.formatHighestOrderTitle(unit, witness)
            val subLine = if (dc != null && dc.whatResolution.isNotBlank()) {
                "${dc.whatResolution} · ${dc.whoResolution}"
            } else {
                unit.hardwareIdentifier ?: unit.evidenceSources.firstOrNull()?.facetKey ?: unit.uuid.take(8)
            }
            val accStr = KokohoPostureEngine.formatAccuracyOrEdge(activity, unit)
            val ageStr = KokohoPostureEngine.formatStalenessAge(nowMs - unit.updatedAtMs)
            textCol.addView(TextView(activity).apply {
                text = primaryTitle
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
            })
            textCol.addView(TextView(activity).apply {
                text = subLine
                textSize = 13f
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentText(activity))
                setPadding(0, dp(2), 0, 0)
            })
            textCol.addView(TextView(activity).apply {
                text = "$accStr · $ageStr · ${unit.combinedConfidence}% conf"
                textSize = 13f
                setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkSecondary(activity))
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(avatarView)
            row.addView(textCol)
            if (unit.lat != null && unit.lon != null) {
                val mapBtn = TextView(activity).apply {
                    text = KokohoLocale.t(activity, "View on Map", "Ver Mapa")
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.onAccentFill(activity))
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    background = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.pillDrawable(
                        activity,
                        org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentFill(activity),
                        org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.borderStrong(activity)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8) }
                    setOnClickListener {
                        dialog.dismiss()
                        openDetectionOnMap(unit)
                    }
                }
                row.addView(mapBtn)
            }
            container.addView(row)
        }
        dialog.setContentView(outer)
        dialog.show()
    }

    private fun buildUtilityView(): ScrollView {
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(20))
        }

        fun addCard(title: String, subtitle: String, onClick: () -> Unit) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(0x38000000)
                    setStroke(dp(1), 0x55FFFFFF)
                }
                val outValue = TypedValue()
                activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                setOnClickListener { onClick() }
            }
            val t = TextView(activity).apply {
                text = title
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            }
            val s = TextView(activity).apply {
                text = subtitle
                textSize = 13f
                setTextColor(0xDDFFFFFF.toInt())
                setPadding(0, dp(4), 0, 0)
            }
            card.addView(t)
            card.addView(s)
            list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        val updateCardTitle = TextView(activity).apply {
            text = "Update App"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        val updateCardSubtitle = TextView(activity).apply {
            text = "Download and install the latest Kokoho release"
            textSize = 13f
            setTextColor(0xDDFFFFFF.toInt())
            setPadding(0, dp(4), 0, 0)
        }
        val updateCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0x44000000)
                setStroke(dp(1), Color.WHITE)
            }
            addView(updateCardTitle)
            addView(updateCardSubtitle)
            visibility = View.GONE
            setOnClickListener {
                val rel = UpdateChecker.availableUpdate
                if (rel != null) {
                    UpdateChecker.installNow(activity, rel)
                } else {
                    UpdateChecker.check(activity, silent = false)
                }
            }
        }
        list.addView(updateCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        UpdateChecker.addListener { rel ->
            if (rel != null) {
                updateCardTitle.text = "Update App (v${rel.version})"
                updateCardSubtitle.text = "Kokoho ${rel.version} is available. Tap to install."
                updateCard.visibility = View.VISIBLE
            } else {
                updateCard.visibility = View.GONE
            }
        }

        addCard(
            "Settings",
            "Agencies (DHS, ICE, DHS Air, CBP, HSI, Sheriff, TPD, Drones), ADS-B aircraft, map fade, privacy, crash log export, and units"
        ) { activity.startActivity(Intent(activity, SettingsActivity::class.java)) }

        return ScrollView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
            addView(list)
        }
    }

    private fun buildLogsView(): Pair<ScrollView, TextView> {
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(16))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(activity).apply {
            text = "Chronological Detection & Telemetry Log"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        headerRow.addView(title)
        wrapper.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val logTv = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0x22000000)
                setStroke(dp(1), 0x4490A4AE)
            }
            text = "No events logged in current session."
        }
        wrapper.addView(logTv)

        val scroll = ScrollView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            visibility = View.GONE
            addView(wrapper)
        }
        return scroll to logTv
    }

    companion object {
        fun showHotspotAwareAdvisoryModal(
            activity: AppCompatActivity,
            onUpdated: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                activity = activity,
                title = KokohoLocale.t(
                    activity,
                    "Mobile Hotspot Paused Drone Wi-Fi Aware",
                    "La zona Wi-Fi pauso Wi-Fi Aware de drones"
                ),
                subtitle = KokohoLocale.t(
                    activity,
                    "Wi-Fi radio concurrency notice",
                    "Aviso de concurrencia de radio Wi-Fi"
                )
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val inkMuted = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkSecondary(activity)
                val p1 = TextView(activity).apply {
                    text = KokohoLocale.t(
                        activity,
                        "Your phone's mobile hotspot or Wi-Fi sharing is currently holding the Wi-Fi Aware radio. While active, Wi-Fi Aware Remote ID drone detection is paused (Bluetooth Remote ID and Wi-Fi scanning continue where available). Turn off Mobile Hotspot to resume Wi-Fi Aware drone detection.",
                        "La zona Wi-Fi movil de tu telefono esta ocupando la radio Wi-Fi Aware. Mientras este activa, la deteccion de drones Remote ID por Wi-Fi Aware queda en pausa. Desactiva la zona Wi-Fi para reanudarla."
                    )
                    textSize = 13.5f
                    setTextColor(inkMuted)
                    setLineSpacing(0f, 1.25f)
                    setPadding(0, dp(2), 0, dp(12))
                }
                val settingsBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Open Hotspot / Network Settings", "Abrir ajustes de red / zona Wi-Fi")
                ) {
                    dismiss()
                    runCatching {
                        activity.startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                    }.onFailure {
                        runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    }
                    onUpdated?.invoke()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                val closeBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Dismiss", "Cerrar")
                ) {
                    dismiss()
                    onUpdated?.invoke()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                body.addView(p1)
                body.addView(settingsBtn)
                body.addView(closeBtn)
            }
        }

        fun showWifiThrottleAdvisoryModal(
            activity: AppCompatActivity,
            onUpdated: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            val isThrottled = org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.refreshOsThrottleSettingEnabled(activity)
            val hasExternalWifi = org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.activeUsbWifiCount() > 0

            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                activity = activity,
                title = KokohoLocale.t(
                    activity,
                    "Internal WiFi Scanning Limited",
                    "Escaneo WiFi interno limitado"
                ),
                subtitle = KokohoLocale.t(
                    activity,
                    "Overview: scan throttling and external USB WiFi options",
                    "Resumen: limitacion de escaneo y opciones de WiFi USB externo"
                )
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val inkPrimary = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity)
                val inkMuted = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkSecondary(activity)

                if (isThrottled) {
                    val h1 = TextView(activity).apply {
                        text = KokohoLocale.t(activity, "Scan Throttling", "Limitacion de escaneo")
                        textSize = 15.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(inkPrimary)
                        setPadding(0, dp(2), 0, dp(4))
                    }
                    val p1 = TextView(activity).apply {
                        text = KokohoLocale.t(
                            activity,
                            "Android limits internal WiFi scanning to 4 scans every 2 minutes by default, which can create 30-50 second blind gaps while driving. Turning off Wi-Fi scan throttling in Developer Options unlocks fast 8-second mobile scanning.",
                            "Android limita el escaneo WiFi interno a 4 escaneos cada 2 minutos por defecto, creando pausas de 30-50 segundos al conducir. Desactivar la limitacion de busqueda Wi-Fi en Opciones de desarrollador activa el escaneo movil rapido cada 8 segundos."
                        )
                        textSize = 13.5f
                        setTextColor(inkMuted)
                        setLineSpacing(0f, 1.25f)
                        setPadding(0, 0, 0, dp(10))
                    }
                    val throttleBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(
                        activity,
                        KokohoLocale.t(activity, "How to Turn Off Scan Throttling", "Como desactivar la limitacion")
                    ) {
                        dismiss()
                        showDisableWifiThrottleInstructionsModal(activity, onUpdated)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(14) }
                    }
                    body.addView(h1)
                    body.addView(p1)
                    body.addView(throttleBtn)
                }

                if (!hasExternalWifi) {
                    val h2 = TextView(activity).apply {
                        text = KokohoLocale.t(activity, "External WiFi", "WiFi externo")
                        textSize = 15.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(inkPrimary)
                        setPadding(0, dp(2), 0, dp(4))
                    }
                    val p2 = TextView(activity).apply {
                        text = KokohoLocale.t(
                            activity,
                            "No external USB WiFi monitor adapter is attached. An external adapter bypasses Android's internal WiFi limits completely for unlimited continuous passive scanning of access points and client probe requests.",
                            "No hay ningun adaptador WiFi USB externo conectado. Un adaptador externo evita por completo los limites internos de Android para escanear de forma continua e ilimitada puntos de acceso y solicitudes de clientes."
                        )
                        textSize = 13.5f
                        setTextColor(inkMuted)
                        setLineSpacing(0f, 1.25f)
                        setPadding(0, 0, 0, dp(10))
                    }
                    val extBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(
                        activity,
                        KokohoLocale.t(activity, "External WiFi & Hardware Guide", "Guia de WiFi externo y hardware")
                    ) {
                        dismiss()
                        showExternalWifiHardwareModal(activity, onUpdated)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(14) }
                    }
                    body.addView(h2)
                    body.addView(p2)
                    body.addView(extBtn)
                }

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val closeBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Close", "Cerrar")
                ) {
                    onUpdated?.invoke()
                    dismiss()
                }
                btnRow.addView(closeBtn)
                body.addView(btnRow)
            }
        }

        fun showDisableWifiThrottleInstructionsModal(
            activity: AppCompatActivity,
            onUpdated: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                activity = activity,
                title = KokohoLocale.t(
                    activity,
                    "Turn Off Wi-Fi Scan Throttling",
                    "Desactivar limitacion de escaneo Wi-Fi"
                ),
                subtitle = KokohoLocale.t(
                    activity,
                    "Android Developer Options step-by-step",
                    "Paso a paso en Opciones de desarrollador de Android"
                )
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val stepsTv = TextView(activity).apply {
                    text = KokohoLocale.t(
                        activity,
                        "1. Open Android Settings -> About phone (on Samsung: About phone -> Software information).\n\n" +
                            "2. Tap \"Build number\" 7 times in a row until Android says \"You are now a developer!\" (enter your PIN if prompted).\n\n" +
                            "3. Go back to Settings -> System -> Developer options (on Samsung: Developer options is at the bottom of Settings).\n\n" +
                            "4. Scroll down to the Networking section and turn OFF \"Wi-Fi scan throttling\".\n\n" +
                            "5. Return to Kokoho. Internal mobile WiFi scanning will switch automatically to fast 8-second cruising.",
                        "1. Abre Configuracion de Android -> Acerca del telefono (en Samsung: Acerca del telefono -> Informacion de software).\n\n" +
                            "2. Toca \"Numero de compilacion\" 7 veces seguidas hasta que Android diga \"Ya eres desarrollador\" (ingresa tu PIN si lo pide).\n\n" +
                            "3. Vuelve a Configuracion -> Sistema -> Opciones de desarrollador (en Samsung: aparece al final de Configuracion).\n\n" +
                            "4. Baja hasta la seccion Redes y desactiva \"Limitacion de busqueda de Wi-Fi\".\n\n" +
                            "5. Regresa a Kokoho. El escaneo WiFi movil interno cambiara automaticamente a escaneo rapido cada 8 segundos."
                    )
                    textSize = 13.5f
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
                    setLineSpacing(0f, 1.26f)
                    setPadding(0, dp(2), 0, dp(14))
                }
                body.addView(stepsTv)

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val backBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Back", "Atras")
                ) {
                    dismiss()
                    showWifiThrottleAdvisoryModal(activity, onUpdated)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
                val openSettingsBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Developer Options", "Opciones de desarrollador")
                ) {
                    runCatching {
                        activity.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    }.onFailure {
                        runCatching { activity.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    }
                    onUpdated?.invoke()
                    dismiss()
                }
                btnRow.addView(backBtn)
                btnRow.addView(openSettingsBtn)
                body.addView(btnRow)
            }
        }

        fun showExternalWifiHardwareModal(
            activity: AppCompatActivity,
            onUpdated: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                activity = activity,
                title = KokohoLocale.t(
                    activity,
                    "External USB WiFi & Hub Guide",
                    "Guia de WiFi USB externo y hub"
                ),
                subtitle = KokohoLocale.t(
                    activity,
                    "Unlimited passive monitor-mode scanning",
                    "Escaneo pasivo ilimitado en modo monitor"
                )
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val guideTv = TextView(activity).apply {
                    text = KokohoLocale.t(
                        activity,
                        "WHY EXTERNAL USB WIFI?\n" +
                            "Android's built-in WiFi API is limited by OS throttling, scans only advertised access points, and cannot capture raw client probe requests or 802.11 management frames. A USB monitor-mode adapter bypasses Android's WiFi stack completely for unlimited continuous passive scanning across 2.4 GHz and 5 GHz, catching passing fleet routers, bodycams, and rugged MDTs in real time.\n\n" +
                            "SUPPORTED USB WIFI MODELS\n" +
                            "- ALFA: AWUS036ACH (RTL8812AU), AWUS1900 (RTL8814AU), AWUS036ACM (MT7612U), AWUS036AXML (MT7921AU WiFi 6E), AWUS036ACS (RTL8811AU/8821AU), AWUS036NHA (AR9271)\n" +
                            "- TP-Link: Archer T4U / T4UH (v1-v3), Archer T3U, Archer T9UH, TXE50UH, TL-WN722N v1\n" +
                            "- ASUS: USB-AC53 / AC54 / AC55 / AC58 / AC68\n" +
                            "- Netgear: A6150, A6210, A7000, A7500 / A8000\n" +
                            "- Supported chipsets: RTL8812AU, RTL8814AU, RTL8812BU/8822BU, MT7612U, MT7921AU, AR9271, RT3070/5370 (avoid RTL8811CU/8821CU/8812CU and MT7902)\n\n" +
                            "RECOMMENDED: USB-C HUB (INSTEAD OF SINGLE OTG CABLE)\n" +
                            "Use a compact 3-4 port USB-C OTG hub with a short flexible cable and optional USB-C PD pass-through charging rather than a single OTG adapter. A hub lets you run External USB WiFi + RTL-SDR simultaneously without straining your phone's port.\n\n" +
                            "RTL-SDR ANTENNA TIP\n" +
                            "RTL-SDR Blog V3/V4 receivers have an SMA-Female jack, so always buy SMA-Male (center pin, not RP-SMA) antennas and coax cables.",
                        "POR QUE USAR WIFI USB EXTERNO?\n" +
                            "La API WiFi integrada de Android esta limitada por el sistema, solo ve puntos de acceso anunciados y no captura solicitudes probe de clientes. Un adaptador USB en modo monitor evita por completo las limitaciones de Android y escanea de forma continua e ilimitada en 2.4 GHz y 5 GHz, detectando routers de patrulla, camaras corporales y MDTs en tiempo real.\n\n" +
                            "MODELOS WIFI USB COMPATIBLES\n" +
                            "- ALFA: AWUS036ACH (RTL8812AU), AWUS1900 (RTL8814AU), AWUS036ACM (MT7612U), AWUS036AXML (MT7921AU WiFi 6E), AWUS036ACS (RTL8811AU/8821AU), AWUS036NHA (AR9271)\n" +
                            "- TP-Link: Archer T4U / T4UH (v1-v3), Archer T3U, Archer T9UH, TXE50UH, TL-WN722N v1\n" +
                            "- ASUS: USB-AC53 / AC54 / AC55 / AC58 / AC68\n" +
                            "- Netgear: A6150, A6210, A7000, A7500 / A8000\n" +
                            "- Chips compatibles: RTL8812AU, RTL8814AU, RTL8812BU/8822BU, MT7612U, MT7921AU, AR9271, RT3070/5370 (evitar RTL8811CU/8821CU/8812CU y MT7902)\n\n" +
                            "RECOMENDADO: HUB USB-C (EN LUGAR DE SOLO CABLE OTG)\n" +
                            "Usa un hub USB-C OTG compacto de 3-4 puertos con cable flexible corto y carga PD opcional en vez de un solo cable OTG. Asi puedes conectar WiFi USB externo + RTL-SDR al mismo tiempo sin forzar el puerto del telefono.\n\n" +
                            "CONSEJO PARA ANTENA RTL-SDR\n" +
                            "Los receptores RTL-SDR Blog V3/V4 tienen conector SMA-Hembra (SMA-Female), asi que compra siempre antenas y cables SMA-Macho (SMA-Male con pin central, no RP-SMA)."
                    )
                    textSize = 13.5f
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
                    setLineSpacing(0f, 1.25f)
                    setPadding(0, dp(2), 0, dp(14))
                }
                body.addView(guideTv)

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val backBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Back", "Atras")
                ) {
                    dismiss()
                    showWifiThrottleAdvisoryModal(activity, onUpdated)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
                val closeBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(
                    activity,
                    KokohoLocale.t(activity, "Close", "Cerrar")
                ) {
                    onUpdated?.invoke()
                    dismiss()
                }
                btnRow.addView(backBtn)
                btnRow.addView(closeBtn)
                body.addView(btnRow)
            }
        }

        fun showTucsonVpnAdvisoryModal(
            activity: AppCompatActivity,
            onUpdated: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.showModal(
                activity = activity,
                title = "Elevated Features Require VPN",
                subtitle = "Standard Mode Active · Local Metro IP Detected"
            ) { body, dismiss ->
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val msgTv = TextView(activity).apply {
                    text = "Network resolution detected a direct connection from your current city without an active VPN.\n\n" +
                        "Standard scanning, map sync, app updates, sightings, and sharing continue working normally in Standard Mode, while elevated validation, editing, and intelligence features require a VPN exit outside your current metro.\n\n" +
                        "1. Connect your VPN to an exit outside your current city.\n" +
                        "2. Enable Always-On VPN and Kill-Switch protection in your VPN settings.\n" +
                        "3. Tap Re-Check VPN below to restore full elevated access."
                    textSize = 14f
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.inkPrimary(activity))
                    setLineSpacing(0f, 1.28f)
                    setPadding(0, dp(2), 0, dp(14))
                }
                body.addView(msgTv)

                val statusTv = TextView(activity).apply {
                    textSize = 13f
                    setTextColor(org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.accentText(activity))
                    setPadding(0, 0, 0, dp(10))
                    visibility = View.GONE
                }
                body.addView(statusTv)

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val closeBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.secondaryActionButton(activity, "Close") {
                    dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                }
                lateinit var recheckBtn: MaterialButton
                recheckBtn = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.primaryActionButton(activity, "Re-Check VPN") {
                    recheckBtn.isEnabled = false
                    recheckBtn.text = "Checking..."
                    statusTv.visibility = View.GONE
                    VpnGeoGate.recheckAsync(activity, forceSeatedCheck = true) { verdict ->
                        onUpdated?.invoke()
                        if (verdict == VpnGeoGate.Verdict.ALLOWED) {
                            dismiss()
                            Toast.makeText(activity, "VPN verified outside current city. Full elevated access restored.", Toast.LENGTH_SHORT).show()
                        } else {
                            recheckBtn.isEnabled = true
                            recheckBtn.text = "Re-Check VPN"
                            statusTv.text = "Local metro IP still detected. Connect your VPN to an exit outside your current city."
                            statusTv.visibility = View.VISIBLE
                        }
                    }
                }
                btnRow.addView(closeBtn)
                btnRow.addView(recheckBtn)
                body.addView(btnRow)
            }
        }

        private fun agencyMonogram(agency: KokohoAgency?): String = when (agency) {
            KokohoAgency.DHS_ICE -> "ICE"
            KokohoAgency.DHS_AMO -> "AMO"
            KokohoAgency.DHS_CBP -> "CBP"
            KokohoAgency.DHS_HSI -> "HSI"
            KokohoAgency.DHS_FPS -> "FPS"
            KokohoAgency.FBI -> "FBI"
            KokohoAgency.DEA -> "DEA"
            KokohoAgency.USMS -> "USMS"
            KokohoAgency.DOJ -> "DOJ"
            KokohoAgency.FEDERAL -> "FED"
            KokohoAgency.DHS_INTEROP -> "DHS"
            KokohoAgency.STATE_POLICE -> "DPS"
            KokohoAgency.COUNTY_SHERIFF -> "PCSD"
            KokohoAgency.CITY_POLICE -> "PD"
            KokohoAgency.CAMPUS_POLICE -> "UAPD"
            KokohoAgency.DRONE -> "UAS"
            KokohoAgency.FIRE -> "FIRE"
            KokohoAgency.SAR -> "SAR"
            KokohoAgency.MILITARY -> "MIL"
            KokohoAgency.SUSPICIOUS -> "!"
            KokohoAgency.UNKNOWN, null -> "?"
        }

        private fun blendArgb(baseArgb: Int, tintArgb: Int, tintWeight: Float): Int {
            val w = tintWeight.coerceIn(0f, 1f)
            val inv = 1f - w
            val r = (Color.red(baseArgb) * inv + Color.red(tintArgb) * w).toInt().coerceIn(0, 255)
            val g = (Color.green(baseArgb) * inv + Color.green(tintArgb) * w).toInt().coerceIn(0, 255)
            val b = (Color.blue(baseArgb) * inv + Color.blue(tintArgb) * w).toInt().coerceIn(0, 255)
            return Color.rgb(r, g, b)
        }

        /**
         * Renders a crisp, agency-tinted ontological-specificity icon gravatar when an entity has
         * no photo attached (`HELICOPTER`, `FIXED_WING`/`AIRCRAFT`, `DRONE`/`UAS`, `FACILITY`,
         * `AGENT`/`BODYCAM`/`TACTICAL_RADIO`, `EQUIPPED_VEHICLE`/`VEHICLE`, or agency shield monogram).
         */
        fun renderOntologicalGravatarBitmap(
            context: Context,
            agency: KokohoAgency?,
            whatCode: String?,
            bodyOrAirframeHint: String? = null,
            sizePx: Int = 128
        ): Bitmap {
            val s = sizePx.coerceAtLeast(24)
            val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val w = s.toFloat()
            val cx = w * 0.5f
            val cy = w * 0.5f
            val darkUi = org.tucsoncommunity.kokoho.ui.KokohoJourneyUi.isDarkUi(context)
            val accentColor = agency?.mapColorArgb ?: 0xFF64748B.toInt()
            val bgColor = blendArgb(
                if (darkUi) 0xFF0F172A.toInt() else 0xFFF1F5F9.toInt(),
                accentColor,
                if (darkUi) 0.24f else 0.16f
            )
            val inkColor = if (darkUi) Color.WHITE else 0xFF0F172A.toInt()
            val cutoutColor = bgColor

            val corner = w * 0.22f
            val strokeW = (w * 0.045f).coerceAtLeast(1.8f)
            val halfStroke = strokeW * 0.5f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = bgColor
            }
            c.drawRoundRect(RectF(0f, 0f, w, w), corner, corner, bgPaint)

            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(if (darkUi) 46 else 36, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            }
            c.drawCircle(cx, cy, w * 0.37f, glowPaint)

            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
                color = accentColor
            }
            c.drawRoundRect(
                RectF(halfStroke, halfStroke, w - halfStroke, w - halfStroke),
                corner,
                corner,
                rimPaint
            )

            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = inkColor
            }
            val accentFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = accentColor
            }
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = inkColor
                strokeWidth = (w * 0.055f).coerceAtLeast(1.8f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val accentStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = accentColor
                strokeWidth = (w * 0.052f).coerceAtLeast(1.6f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val cutout = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = cutoutColor
            }

            val whatUp = whatCode?.trim()?.uppercase(Locale.US).orEmpty()
            val hintLo = bodyOrAirframeHint?.trim()?.lowercase(Locale.US).orEmpty()
            val hintHeli = hintLo.contains("heli") || hintLo.contains("rotor") ||
                hintLo.contains("chopper") || hintLo.contains("as350") || hintLo.contains("h125") ||
                hintLo.contains("ec135") || hintLo.contains("uh60") || hintLo.contains("b407") ||
                hintLo.contains("b206") || hintLo.contains("md500")
            val isHeli = whatUp == "HELICOPTER" || whatUp == "ROTORCRAFT" ||
                ((whatUp == "AIRCRAFT" || whatUp.isEmpty()) && hintHeli)
            val isFixedWing = !isHeli && (whatUp == "FIXED_WING" || whatUp == "AIRCRAFT" || whatUp == "PLANE")
            val isDrone = whatUp == "DRONE" || whatUp == "UAS" || whatUp == "QUADCOPTER" ||
                (whatUp.isEmpty() && agency == KokohoAgency.DRONE)
            val isFacility = whatUp == "FACILITY" || whatUp == "LOCATION" || whatUp == "STATION" || whatUp == "OFFICE"
            val isAgent = whatUp == "AGENT" || whatUp == "BODYCAM" || whatUp == "BWC" ||
                whatUp == "TACTICAL_RADIO" || whatUp == "PORTABLE_RADIO" || whatUp == "PERSON"
            val isVehicle = whatUp == "EQUIPPED_VEHICLE" || whatUp == "VEHICLE" ||
                whatUp == "CRUISER" || whatUp == "SUV" || whatUp == "VAN" || whatUp == "TRUCK" || whatUp == "SEDAN" ||
                (whatUp.isEmpty() && (hintLo.contains("suv") || hintLo.contains("van") ||
                    hintLo.contains("truck") || hintLo.contains("sedan") || hintLo.contains("cruiser")))

            when {
                isHeli -> {
                    // Side-profile rotorcraft: overhead main rotor + mast + fuselage cabin + tail boom + skids
                    c.drawLine(w * 0.16f, w * 0.26f, w * 0.72f, w * 0.26f, accentStroke)
                    c.drawLine(w * 0.44f, w * 0.26f, w * 0.44f, w * 0.40f, stroke)
                    // Cabin pod
                    c.drawOval(RectF(w * 0.20f, w * 0.38f, w * 0.62f, w * 0.66f), fill)
                    // Cockpit window cutout
                    val glass = android.graphics.Path().apply {
                        moveTo(w * 0.26f, w * 0.50f)
                        quadTo(w * 0.28f, w * 0.42f, w * 0.42f, w * 0.42f)
                        lineTo(w * 0.42f, w * 0.52f)
                        close()
                    }
                    c.drawPath(glass, cutout)
                    // Tail boom & tail rotor
                    val tail = android.graphics.Path().apply {
                        moveTo(w * 0.58f, w * 0.46f)
                        lineTo(w * 0.84f, w * 0.47f)
                        lineTo(w * 0.84f, w * 0.54f)
                        lineTo(w * 0.58f, w * 0.58f)
                        close()
                    }
                    c.drawPath(tail, fill)
                    c.drawLine(w * 0.84f, w * 0.37f, w * 0.84f, w * 0.61f, accentStroke)
                    c.drawCircle(w * 0.84f, w * 0.50f, w * 0.045f, accentFill)
                    // Landing skids
                    c.drawLine(w * 0.34f, w * 0.64f, w * 0.30f, w * 0.75f, stroke)
                    c.drawLine(w * 0.52f, w * 0.64f, w * 0.54f, w * 0.75f, stroke)
                    c.drawLine(w * 0.21f, w * 0.75f, w * 0.62f, w * 0.75f, stroke)
                }
                isFixedWing -> {
                    // Sleek fixed-wing aircraft silhouette
                    val plane = android.graphics.Path().apply {
                        moveTo(cx, w * 0.16f)
                        lineTo(cx + w * 0.075f, w * 0.41f)
                        lineTo(w * 0.84f, w * 0.55f)
                        lineTo(w * 0.84f, w * 0.63f)
                        lineTo(cx + w * 0.075f, w * 0.56f)
                        lineTo(cx + w * 0.06f, w * 0.74f)
                        lineTo(cx + w * 0.21f, w * 0.81f)
                        lineTo(cx + w * 0.21f, w * 0.86f)
                        lineTo(cx, w * 0.81f)
                        lineTo(cx - w * 0.21f, w * 0.86f)
                        lineTo(cx - w * 0.21f, w * 0.81f)
                        lineTo(cx - w * 0.06f, w * 0.74f)
                        lineTo(cx - w * 0.075f, w * 0.56f)
                        lineTo(w * 0.16f, w * 0.63f)
                        lineTo(w * 0.16f, w * 0.55f)
                        lineTo(cx - w * 0.075f, w * 0.41f)
                        close()
                    }
                    c.drawPath(plane, fill)
                    c.drawCircle(cx, w * 0.35f, w * 0.042f, accentFill)
                }
                isDrone -> {
                    // Quadcopter X-frame with 4 outer rotor rings + central camera gimbal pod
                    val arm = w * 0.23f
                    c.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, stroke)
                    c.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, stroke)
                    val rr = w * 0.115f
                    c.drawCircle(cx - arm, cy - arm, rr, accentStroke)
                    c.drawCircle(cx + arm, cy - arm, rr, accentStroke)
                    c.drawCircle(cx - arm, cy + arm, rr, accentStroke)
                    c.drawCircle(cx + arm, cy + arm, rr, accentStroke)
                    c.drawRoundRect(
                        RectF(cx - w * 0.12f, cy - w * 0.15f, cx + w * 0.12f, cy + w * 0.15f),
                        w * 0.05f,
                        w * 0.05f,
                        fill
                    )
                    c.drawCircle(cx, cy + w * 0.02f, w * 0.048f, accentFill)
                }
                isFacility -> {
                    // Civic building / shield silhouette: gabled roof + columns + steps + agency crest
                    val roof = android.graphics.Path().apply {
                        moveTo(cx, w * 0.18f)
                        lineTo(w * 0.80f, w * 0.38f)
                        lineTo(w * 0.20f, w * 0.38f)
                        close()
                    }
                    c.drawPath(roof, fill)
                    c.drawRect(RectF(w * 0.24f, w * 0.40f, w * 0.76f, w * 0.74f), fill)
                    // Three vertical column/window cutouts
                    val colW = w * 0.09f
                    c.drawRect(RectF(w * 0.30f, w * 0.46f, w * 0.30f + colW, w * 0.68f), cutout)
                    c.drawRect(RectF(cx - colW * 0.5f, w * 0.46f, cx + colW * 0.5f, w * 0.68f), cutout)
                    c.drawRect(RectF(w * 0.70f - colW, w * 0.46f, w * 0.70f, w * 0.68f), cutout)
                    // Base plinth
                    c.drawRoundRect(RectF(w * 0.18f, w * 0.74f, w * 0.82f, w * 0.82f), w * 0.02f, w * 0.02f, accentFill)
                    c.drawCircle(cx, w * 0.30f, w * 0.042f, accentFill)
                }
                isAgent -> {
                    // Tactical agent / bodycam + shoulder radio silhouette
                    c.drawCircle(cx, w * 0.31f, w * 0.135f, fill)
                    val vest = android.graphics.Path().apply {
                        moveTo(w * 0.21f, w * 0.82f)
                        quadTo(w * 0.21f, w * 0.49f, cx, w * 0.49f)
                        quadTo(w * 0.79f, w * 0.49f, w * 0.79f, w * 0.82f)
                        close()
                    }
                    c.drawPath(vest, fill)
                    // Shoulder tactical radio whip on left
                    c.drawLine(w * 0.28f, w * 0.55f, w * 0.22f, w * 0.24f, accentStroke)
                    // Chest bodycam unit + lens on right
                    c.drawRoundRect(
                        RectF(cx + w * 0.04f, w * 0.57f, cx + w * 0.20f, w * 0.72f),
                        w * 0.03f,
                        w * 0.03f,
                        cutout
                    )
                    c.drawCircle(cx + w * 0.12f, w * 0.645f, w * 0.045f, accentFill)
                }
                isVehicle -> {
                    val isTruck = whatUp == "TRUCK" || hintLo.contains("truck") || hintLo.contains("pickup") ||
                        hintLo.contains("f-150") || hintLo.contains("f150") || hintLo.contains("silverado") ||
                        hintLo.contains("ram") || hintLo.contains("tundra")
                    val isSuvOrVan = whatUp == "SUV" || whatUp == "VAN" || hintLo.contains("suv") ||
                        hintLo.contains("van") || hintLo.contains("tahoe") || hintLo.contains("suburban") ||
                        hintLo.contains("explorer") || hintLo.contains("yukon") || hintLo.contains("expedition") ||
                        hintLo.contains("sprinter") || hintLo.contains("transit")
                    when {
                        isTruck -> {
                            // Side-profile pickup truck: cab + open rear bed + wheels
                            val cab = android.graphics.Path().apply {
                                moveTo(w * 0.16f, w * 0.52f)
                                lineTo(w * 0.26f, w * 0.35f)
                                lineTo(w * 0.52f, w * 0.35f)
                                lineTo(w * 0.52f, w * 0.52f)
                                close()
                            }
                            c.drawPath(cab, fill)
                            c.drawRoundRect(RectF(w * 0.14f, w * 0.50f, w * 0.86f, w * 0.69f), w * 0.04f, w * 0.04f, fill)
                            c.drawRect(RectF(w * 0.29f, w * 0.39f, w * 0.48f, w * 0.49f), cutout)
                            c.drawRect(RectF(w * 0.34f, w * 0.30f, w * 0.46f, w * 0.35f), accentFill)
                            c.drawCircle(w * 0.30f, w * 0.71f, w * 0.085f, cutout)
                            c.drawCircle(w * 0.70f, w * 0.71f, w * 0.085f, cutout)
                            c.drawCircle(w * 0.30f, w * 0.71f, w * 0.055f, accentFill)
                            c.drawCircle(w * 0.70f, w * 0.71f, w * 0.055f, accentFill)
                        }
                        isSuvOrVan -> {
                            // Taller boxy SUV / tactical van side profile + roof bar + wheels
                            c.drawRoundRect(RectF(w * 0.15f, w * 0.35f, w * 0.85f, w * 0.68f), w * 0.07f, w * 0.07f, fill)
                            c.drawRect(RectF(w * 0.23f, w * 0.41f, w * 0.45f, w * 0.52f), cutout)
                            c.drawRect(RectF(w * 0.50f, w * 0.41f, w * 0.77f, w * 0.52f), cutout)
                            c.drawRoundRect(RectF(w * 0.38f, w * 0.29f, w * 0.62f, w * 0.35f), w * 0.02f, w * 0.02f, accentFill)
                            c.drawCircle(w * 0.30f, w * 0.70f, w * 0.085f, cutout)
                            c.drawCircle(w * 0.70f, w * 0.70f, w * 0.085f, cutout)
                            c.drawCircle(w * 0.30f, w * 0.70f, w * 0.055f, accentFill)
                            c.drawCircle(w * 0.70f, w * 0.70f, w * 0.055f, accentFill)
                        }
                        else -> {
                            // Front-facing tactical cruiser silhouette + agency lightbar + headlights + tires
                            c.drawRoundRect(RectF(cx - w * 0.14f, w * 0.22f, cx + w * 0.14f, w * 0.29f), w * 0.03f, w * 0.03f, accentFill)
                            val cabin = android.graphics.Path().apply {
                                moveTo(w * 0.24f, w * 0.49f)
                                lineTo(w * 0.32f, w * 0.30f)
                                lineTo(w * 0.68f, w * 0.30f)
                                lineTo(w * 0.76f, w * 0.49f)
                                close()
                            }
                            c.drawPath(cabin, fill)
                            val windshield = android.graphics.Path().apply {
                                moveTo(w * 0.30f, w * 0.46f)
                                lineTo(w * 0.35f, w * 0.34f)
                                lineTo(w * 0.65f, w * 0.34f)
                                lineTo(w * 0.70f, w * 0.46f)
                                close()
                            }
                            c.drawPath(windshield, cutout)
                            c.drawRoundRect(RectF(w * 0.16f, w * 0.48f, w * 0.84f, w * 0.71f), w * 0.07f, w * 0.07f, fill)
                            c.drawCircle(w * 0.28f, w * 0.60f, w * 0.055f, accentFill)
                            c.drawCircle(w * 0.72f, w * 0.60f, w * 0.055f, accentFill)
                            c.drawRoundRect(RectF(w * 0.21f, w * 0.70f, w * 0.35f, w * 0.80f), w * 0.03f, w * 0.03f, fill)
                            c.drawRoundRect(RectF(w * 0.65f, w * 0.70f, w * 0.79f, w * 0.80f), w * 0.03f, w * 0.03f, fill)
                        }
                    }
                }
                else -> {
                    // Fallback: agency shield emblem + short monogram
                    val shield = android.graphics.Path().apply {
                        moveTo(cx, w * 0.16f)
                        lineTo(w * 0.78f, w * 0.27f)
                        lineTo(w * 0.74f, w * 0.58f)
                        quadTo(cx, w * 0.84f, cx, w * 0.84f)
                        quadTo(w * 0.26f, w * 0.58f, w * 0.26f, w * 0.58f)
                        lineTo(w * 0.22f, w * 0.27f)
                        close()
                    }
                    c.drawPath(shield, accentStroke)
                    val mono = agencyMonogram(agency)
                    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = inkColor
                        textAlign = Paint.Align.CENTER
                        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                        textSize = when {
                            mono.length >= 4 -> w * 0.20f
                            mono.length == 3 -> w * 0.24f
                            else -> w * 0.32f
                        }
                    }
                    val fm = textPaint.fontMetrics
                    val textY = cy - (fm.ascent + fm.descent) * 0.5f + w * 0.02f
                    c.drawText(mono, cx, textY, textPaint)
                }
            }
            return bmp
        }

        /**
         * Renders either the Witness Report uploaded photo (if present, strictly `CENTER_CROP` so
         * aspect ratio is never distorted) or a crisp agency-tinted ontological-specificity icon
         * gravatar for `entityUuid`.
         */
        fun renderAgentAvatarBitmap(
            context: Context,
            entityUuid: String,
            photoDataUrl: String?,
            sizePx: Int,
            agency: KokohoAgency? = null,
            whatCode: String? = null,
            bodyOrAirframeHint: String? = null
        ): Bitmap {
            val resolvedDataUrl = KokohoSignatures.resolveWitnessPhotoDataUrl(context, photoDataUrl)
            if (!resolvedDataUrl.isNullOrBlank()) {
                runCatching {
                    val base64 = resolvedDataUrl.substringAfter("base64,", resolvedDataUrl)
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) {
                        val cropped = org.tucsoncommunity.kokoho.ui.CaptureOrientationGeometry.centerCropToFill(
                            decoded,
                            sizePx,
                            sizePx
                        )
                        if (cropped !== decoded && !decoded.isRecycled) decoded.recycle()
                        return cropped
                    }
                }
            }
            val trend = if (agency == null || whatCode == null) {
                runCatching { KokohoHubClient.trendSummaryForEntity(entityUuid) }.getOrNull()
            } else null
            val resolvedAgency = agency
                ?: trend?.category?.let { KokohoAgency.fromCode(it) }
                ?: runCatching { KokohoPostureEngine.findThreatByUuid(context, entityUuid)?.agency }.getOrNull()
                ?: KokohoAgency.UNKNOWN
            val resolvedWhat = whatCode
                ?: trend?.whatCode
                ?: runCatching {
                    val t = KokohoPostureEngine.findThreatByUuid(context, entityUuid)
                    when {
                        t == null -> null
                        t.isDrone || t.agency == KokohoAgency.DRONE -> "DRONE"
                        t.isHelicopter -> "HELICOPTER"
                        t.isAircraft -> "FIXED_WING"
                        else -> t.whatCode
                    }
                }.getOrNull()
            val resolvedHint = bodyOrAirframeHint ?: trend?.label
            return renderOntologicalGravatarBitmap(
                context = context,
                agency = resolvedAgency,
                whatCode = resolvedWhat,
                bodyOrAirframeHint = resolvedHint,
                sizePx = sizePx
            )
        }
    }
}
