package org.tucsoncommunity.kokoho.posture

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.TooltipCompat
import com.google.android.material.button.MaterialButton
import org.tucsoncommunity.kokoho.BuildConfig
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor

/**
 * Shared animated sharing indicator drawable used by both the portrait top-bar
 * `shareToggleButton` and the landscape left-rail `shareToggleButton`.
 */
internal class SharingIndicatorDrawable(private val density: Float) : Drawable() {
    var mode: KokohoViews.SharingIndicatorMode = KokohoViews.SharingIndicatorMode.PAUSED_BARS
    var pulseFraction: Float = 1.0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private val sizePx = (15f * density).toInt().coerceAtLeast(12)

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val half = minOf(b.width(), b.height()) / 2f
        when (mode) {
            KokohoViews.SharingIndicatorMode.PULSING_RED_DOT -> {
                val f = pulseFraction.coerceIn(0f, 1f)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb((32 + (110 * f).toInt()).coerceIn(0, 255), 0xFF, 0x17, 0x44)
                canvas.drawCircle(cx, cy, half * (0.68f + 0.30f * f), paint)
                paint.color = Color.argb((95 + (160 * f).toInt()).coerceIn(0, 255), 0xFF, 0x2B, 0x4E)
                canvas.drawCircle(cx, cy, half * 0.54f, paint)
            }
            KokohoViews.SharingIndicatorMode.PAUSED_BARS, KokohoViews.SharingIndicatorMode.DISABLED_BARS -> {
                paint.style = Paint.Style.FILL
                paint.color = if (mode == KokohoViews.SharingIndicatorMode.PAUSED_BARS) {
                    0xEEFFFFFF.toInt()
                } else {
                    0x88FFFFFF.toInt()
                }
                val barW = (half * 0.34f).coerceAtLeast(1.8f)
                val barH = half * 1.18f
                val gap = (half * 0.24f).coerceAtLeast(1.5f)
                val r = barW / 2f
                barRect.set(cx - gap - barW, cy - barH / 2f, cx - gap, cy + barH / 2f)
                canvas.drawRoundRect(barRect, r, r, paint)
                barRect.set(cx + gap, cy - barH / 2f, cx + gap + barW, cy + barH / 2f)
                canvas.drawRoundRect(barRect, r, r, paint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Landscape left navigation rail for Kokoho Android:
 * - Replaces the vertical `topHeaderBar` + horizontal `tabRow` in horizontal orientation,
 *   reclaiming full vertical height for Monitor, Map, Capture, and Search.
 * - Scrollable `148 dp` left side pane with a slim `<` / `>` collapse handle (`32 dp` collapsed)
 *   for full-width camera/map viewing.
 * - Houses compact `KOKOHO` + `STAGING` + USB sensor subtitle + single-source `Sharing` toggle,
 *   stacked vertical navigation tabs, and a collapsible inline `Menu v` / `Menu ^` submenu
 *   populated from the single-source [KokohoJourneyUi.buildRootMenuEntries].
 */
class KokohoLandscapeRail(
    private val activity: AppCompatActivity,
    private val onToggleSharing: () -> Unit,
    private val onSelectTab: (KokohoViews.Tab) -> Unit,
    private val onMenuFiltersChanged: () -> Unit
) {

    companion object {
        const val EXPANDED_WIDTH_DP = 148
        const val COLLAPSED_WIDTH_DP = 32
    }

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    internal val sharingIndicatorDrawable = SharingIndicatorDrawable(density)

    val root: LinearLayout
    val railContentScroll: ScrollView
    private val railContentCol: LinearLayout
    val collapsedHandleStrip: FrameLayout
    val brandLogo: ImageView
    val stagingPill: TextView
    val sensorSubtitle: TextView
    val shareToggleButton: MaterialButton
    val collapseButton: TextView
    val expandButton: TextView
    val tabsContainer: LinearLayout
    val navMenuToggleButton: TextView
    val navMenuSubmenuContainer: LinearLayout

    private val tabButtons = LinkedHashMap<KokohoViews.Tab, TextView>()
    private val navMenuItemViews = LinkedHashMap<String, View>()
    private var visibleTabs: List<KokohoViews.Tab> = emptyList()
    private var currentTab: KokohoViews.Tab = KokohoViews.Tab.MONITOR
    private var lastPostureColorArgb: Int = PostureColor.GREEN.colorArgb

    var isCollapsed: Boolean = false
        private set

    var isNavMenuExpanded: Boolean = false
        private set

    var renderedNavMenuLabels: List<String> = emptyList()
        private set

    fun tabButton(tab: KokohoViews.Tab): TextView? = tabButtons[tab]
    fun navMenuItemView(entryId: String): View? = navMenuItemViews[entryId]

    init {
        brandLogo = ImageView(activity).apply {
            contentDescription = activity.getString(R.string.app_name)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginEnd = dp(6)
            }
            KokohoJourneyUi.applyThemedBrandIcon(activity, this, radiusDp = 5, padDp = 3)
        }

        val brandTitle = TextView(activity).apply {
            text = "KOKOHO"
            textSize = 12f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.05f
            setTextColor(Color.WHITE)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        collapseButton = TextView(activity).apply {
            tag = "landscape_rail_collapse_btn"
            text = "<"
            contentDescription = KokohoLocale.t(activity, "Collapse rail", "Ocultar barra")
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = dp(26)
            minHeight = dp(26)
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x44000000)
                setStroke(dp(1), 0x55FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            setOnClickListener { setCollapsed(true) }
        }

        val brandRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
            addView(brandLogo)
            addView(brandTitle)
            addView(collapseButton)
        }

        stagingPill = TextView(activity).apply {
            text = "STAGING"
            textSize = 8.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setTextColor(0xFFFBBF24.toInt())
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x33F59E0B)
                setStroke(dp(1), 0xAAF59E0B.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(3)
            }
        }
        syncStagingPillVisibility()

        sensorSubtitle = TextView(activity).apply {
            val pres = UsbSensorSupervisor.subtitleFor(activity)
            text = pres.text
            setTextColor(pres.colorArgb)
            textSize = 10.5f
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
        }

        shareToggleButton = MaterialButton(activity).apply {
            tag = "landscape_rail_share_btn"
            minHeight = dp(32)
            minimumHeight = dp(32)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(999)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), 0, dp(10), 0)
            icon = null
            iconTint = null
            iconSize = dp(13)
            iconPadding = 0
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { onToggleSharing() }
        }

        tabsContainer = LinearLayout(activity).apply {
            tag = "landscape_rail_tabs"
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val divider = View(activity).apply {
            setBackgroundColor(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }

        navMenuToggleButton = TextView(activity).apply {
            tag = "landscape_rail_menu_toggle"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0x44000000)
                setStroke(dp(1), 0x55FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
            setOnClickListener { toggleNavMenuExpanded() }
        }

        navMenuSubmenuContainer = LinearLayout(activity).apply {
            tag = "landscape_rail_menu_submenu"
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        railContentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(brandRow)
            addView(stagingPill)
            addView(sensorSubtitle)
            addView(shareToggleButton)
            addView(tabsContainer)
            addView(divider)
            addView(navMenuToggleButton)
            addView(navMenuSubmenuContainer)
        }

        railContentScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                dp(EXPANDED_WIDTH_DP),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(railContentCol)
        }

        expandButton = TextView(activity).apply {
            tag = "landscape_rail_expand_btn"
            text = ">"
            contentDescription = KokohoLocale.t(activity, "Expand rail", "Mostrar barra")
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x660B1120)
                setStroke(dp(1), 0x66FFFFFF)
            }
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(52), Gravity.CENTER)
            setOnClickListener { setCollapsed(false) }
        }

        collapsedHandleStrip = FrameLayout(activity).apply {
            tag = "landscape_rail_collapsed_handle"
            setBackgroundColor(0x660B1120)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                dp(COLLAPSED_WIDTH_DP),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(expandButton)
            setOnClickListener { setCollapsed(false) }
        }

        val rightDivider = View(activity).apply {
            setBackgroundColor(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                dp(1).coerceAtLeast(1),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        root = LinearLayout(activity).apply {
            tag = "landscape_left_rail"
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x52000000)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(railContentScroll)
            addView(collapsedHandleStrip)
            addView(rightDivider)
        }

        updateNavMenuToggleText()
        refreshNavMenuItems()
    }

    fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        railContentScroll.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapsedHandleStrip.visibility = if (collapsed) View.VISIBLE else View.GONE
        root.requestLayout()
    }

    fun toggleCollapsed() {
        setCollapsed(!isCollapsed)
    }

    fun setNavMenuExpanded(expanded: Boolean) {
        isNavMenuExpanded = expanded
        if (expanded) {
            refreshNavMenuItems()
        }
        navMenuSubmenuContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        updateNavMenuToggleText()
    }

    fun toggleNavMenuExpanded() {
        setNavMenuExpanded(!isNavMenuExpanded)
    }

    private fun updateNavMenuToggleText() {
        val base = KokohoLocale.t(activity, "Menu", "Menu")
        navMenuToggleButton.text = if (isNavMenuExpanded) "$base ^" else "$base v"
    }

    fun setTabs(tabs: List<KokohoViews.Tab>, activeTab: KokohoViews.Tab, postureColorArgb: Int) {
        currentTab = activeTab
        lastPostureColorArgb = postureColorArgb
        if (tabs != visibleTabs) {
            visibleTabs = tabs
            tabButtons.clear()
            tabsContainer.removeAllViews()
            for (tab in visibleTabs) {
                val tv = TextView(activity).apply {
                    tag = "landscape_tab_${tab.name.lowercase()}"
                    text = KokohoLocale.t(activity, tab.title, tab.esTitle)
                    KokohoLocale.tagCanonicalText(this, tab.title)
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(11), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(5)
                    }
                    setOnClickListener { onSelectTab(tab) }
                }
                tabButtons[tab] = tv
                tabsContainer.addView(tv)
            }
        }
        applyTheme(activeTab, postureColorArgb)
    }

    fun applyTheme(activeTab: KokohoViews.Tab, postureColorArgb: Int) {
        currentTab = activeTab
        lastPostureColorArgb = postureColorArgb
        KokohoJourneyUi.applyThemedBrandIcon(activity, brandLogo, radiusDp = 5, padDp = 3)
        syncStagingPillVisibility()
        syncSensorSubtitle()
        for ((tab, btn) in tabButtons) {
            val selected = tab == activeTab
            btn.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                if (selected) {
                    setColor(Color.WHITE)
                } else {
                    setColor(0x33000000)
                    setStroke(dp(1), 0x44FFFFFF)
                }
            }
            btn.setTextColor(if (selected) postureColorArgb else Color.WHITE)
        }
    }

    fun syncStagingPillVisibility() {
        val isStagingHost = KokohoHubClient.hubUrl(activity).contains("kokoho-next", ignoreCase = true)
        stagingPill.visibility = if (isStagingHost || BuildConfig.DEBUG) View.VISIBLE else View.GONE
    }

    fun syncSensorSubtitle() {
        val pres = UsbSensorSupervisor.subtitleFor(activity)
        if (sensorSubtitle.text?.toString() != pres.text) {
            sensorSubtitle.text = pres.text
        }
        sensorSubtitle.setTextColor(pres.colorArgb)
    }

    fun syncShareState(allowedInSettings: Boolean, sharingNow: Boolean) {
        when {
            !allowedInSettings -> {
                sharingIndicatorDrawable.mode = KokohoViews.SharingIndicatorMode.DISABLED_BARS
                shareToggleButton.icon = null
                shareToggleButton.iconPadding = 0
                shareToggleButton.setPadding(dp(10), 0, dp(10), 0)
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
                sharingIndicatorDrawable.mode = KokohoViews.SharingIndicatorMode.PULSING_RED_DOT
                shareToggleButton.icon = sharingIndicatorDrawable
                shareToggleButton.iconSize = dp(13)
                shareToggleButton.iconPadding = dp(5)
                shareToggleButton.setPadding(dp(8), 0, dp(10), 0)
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
                sharingIndicatorDrawable.mode = KokohoViews.SharingIndicatorMode.PAUSED_BARS
                shareToggleButton.icon = null
                shareToggleButton.iconPadding = 0
                shareToggleButton.setPadding(dp(10), 0, dp(10), 0)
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
    }

    fun updateSharePulseFraction(fraction: Float) {
        sharingIndicatorDrawable.pulseFraction = fraction
        sharingIndicatorDrawable.invalidateSelf()
        shareToggleButton.invalidate()
    }

    fun refreshNavMenuItems() {
        navMenuSubmenuContainer.removeAllViews()
        navMenuItemViews.clear()
        val entries = KokohoJourneyUi.buildRootMenuEntries(
            activity = activity,
            onFiltersChanged = onMenuFiltersChanged
        )
        val labels = ArrayList<String>(entries.size)
        for (entry in entries) {
            labels += entry.label
            val iconView = ImageView(activity).apply {
                setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        activity,
                        entry.iconKind,
                        strokeColor = Color.WHITE
                    )
                )
                layoutParams = LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                    marginEnd = dp(7)
                }
            }
            val labelView = TextView(activity).apply {
                text = entry.label
                KokohoLocale.tagCanonicalText(this, entry.label)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val row = LinearLayout(activity).apply {
                tag = entry.tag ?: "landscape_menu_${entry.id}"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(0x40000000)
                    setStroke(dp(1), 0x38FFFFFF)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(4)
                }
                addView(iconView)
                addView(labelView)
                setOnClickListener { entry.onClick() }
            }
            navMenuItemViews[entry.id] = row
            navMenuSubmenuContainer.addView(row)
        }
        renderedNavMenuLabels = labels
        KokohoLocale.translateViewTree(activity, navMenuSubmenuContainer)
    }

    fun refreshLocalization() {
        for ((tab, tv) in tabButtons) {
            KokohoLocale.tagCanonicalText(tv, tab.title)
            tv.text = KokohoLocale.t(activity, tab.title, tab.esTitle)
        }
        collapseButton.contentDescription = KokohoLocale.t(activity, "Collapse rail", "Ocultar barra")
        expandButton.contentDescription = KokohoLocale.t(activity, "Expand rail", "Mostrar barra")
        updateNavMenuToggleText()
        refreshNavMenuItems()
        syncSensorSubtitle()
        KokohoLocale.translateViewTree(activity, root)
    }
}
