package org.tucsoncommunity.kokoho.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButton
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.util.UpdateChecker

/**
 * Unified Kokoho `v1.3.x` Journey & Accessibility UI Kit.
 *
 * Enforces WCAG AAA color-deficiency-safe contrast across all screens, modals, menus, and subjourneys:
 *  - Zero blue text on dark surfaces (`#0F172A` / `#182234` surfaces with crisp `#FFFFFF` primary ink,
 *    `#E2E8F0` secondary ink, and `#FDE68A` high-luminance amber active highlights + explicit borders/icons).
 *  - Unified Subjourney Top Bar (`[ ← Back ]  [ Title ]  [ ⋯ Menu ]  [ ✕ Dismiss All ]`) replacing stock
 *    Android ActionBars so fullscreen subjourneys share one consistent navigation grammar.
 */
object KokohoJourneyUi {

    const val SURFACE_DARK = 0xFF0F172A.toInt()
    const val SURFACE_CARD = 0xFF1B263B.toInt()
    const val SURFACE_ELEVATED = 0xFF24324B.toInt()
    const val BORDER_SUBTLE = 0x55FFFFFF
    const val BORDER_STRONG = 0xAAFFFFFF.toInt()
    const val INK_PRIMARY = 0xFFFFFFFF.toInt()
    const val INK_SECONDARY = 0xFFE2E8F0.toInt()
    const val INK_MUTED = 0xFFCBD5E1.toInt()
    const val HIGHLIGHT_AMBER = 0xFFFDE68A.toInt()
    const val HIGHLIGHT_AMBER_BG = 0xFF423310.toInt()
    const val DANGER_RED_BG = 0xFF7F1D1D.toInt()

    // Semantic aliases used across Map footer & group modals
    const val COLOR_SURFACE = SURFACE_DARK
    const val COLOR_SURFACE_ELEVATED = SURFACE_ELEVATED
    const val COLOR_BORDER_STRONG = BORDER_STRONG
    const val COLOR_TEXT_PRIMARY = INK_PRIMARY
    const val COLOR_TEXT_SECONDARY = INK_SECONDARY
    const val COLOR_ACCENT_AMBER = 0xFFF59E0B.toInt()

    data class SubjourneyMenuItem(
        val label: String,
        val onClick: () -> Unit
    )

    class SubjourneyHeaderHandle(
        val root: LinearLayout,
        val titleView: TextView,
        val closeAllButton: ImageButton,
        val moreButton: ImageButton
    )

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    /**
     * Hides the legacy Android ActionBar and returns a unified Kokoho Subjourney Header view:
     * `[ ← ]  [ Subjourney Title ]  [ ⋯ ]  [ ✕ ]`
     */
    fun createSubjourneyHeader(
        activity: AppCompatActivity,
        initialTitle: String,
        showCloseAll: Boolean = false,
        onBack: () -> Unit = { activity.onBackPressedDispatcher.onBackPressed() },
        onCloseAll: (() -> Unit)? = null,
        menuItemsProvider: (() -> List<SubjourneyMenuItem>)? = null
    ): SubjourneyHeaderHandle {
        activity.supportActionBar?.hide()

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            background = GradientDrawable().apply {
                setColor(0x44000000)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val backBtn = ImageButton(activity).apply {
            contentDescription = "Back"
            background = pillDrawable(activity, 0x33000000, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.BACK_ARROW))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply {
                marginEnd = dp(activity, 10)
            }
            setOnClickListener { onBack() }
        }

        val titleTv = TextView(activity).apply {
            text = initialTitle
            textSize = 18f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(INK_PRIMARY)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val moreBtn = ImageButton(activity).apply {
            contentDescription = "More options"
            background = pillDrawable(activity, 0x33000000, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.MORE_DOTS))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply {
                marginStart = dp(activity, 6)
            }
            visibility = if (menuItemsProvider != null) View.VISIBLE else View.GONE
            setOnClickListener {
                val items = menuItemsProvider?.invoke().orEmpty()
                if (items.isNotEmpty()) {
                    showActionSheetModal(activity, titleTv.text.toString(), items)
                }
            }
        }

        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Dismiss to Map"
            background = pillDrawable(activity, 0x33000000, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 42)).apply {
                marginStart = dp(activity, 6)
            }
            visibility = if (showCloseAll && onCloseAll != null) View.VISIBLE else View.GONE
            setOnClickListener { onCloseAll?.invoke() }
        }

        bar.addView(backBtn)
        bar.addView(titleTv)
        bar.addView(moreBtn)
        bar.addView(closeBtn)

        return SubjourneyHeaderHandle(bar, titleTv, closeBtn, moreBtn)
    }

    /**
     * Wraps an existing XML-inflated Activity content view in a vertical shell with the unified
     * Kokoho Subjourney Header on top (used for Waterfall, P25, Logs, Antenna Check, etc.).
     */
    fun wrapActivityWithSubjourneyHeader(
        activity: AppCompatActivity,
        contentView: View,
        title: String,
        bgColorArgb: Int,
        menuItemsProvider: (() -> List<SubjourneyMenuItem>)? = null
    ): SubjourneyHeaderHandle {
        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColorArgb)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val handle = createSubjourneyHeader(
            activity = activity,
            initialTitle = title,
            showCloseAll = false,
            menuItemsProvider = menuItemsProvider
        )
        shell.addView(handle.root)
        (contentView.parent as? ViewGroup)?.removeView(contentView)
        shell.addView(
            contentView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return handle
    }

    fun pillDrawable(context: Context, fillArgb: Int, strokeArgb: Int, radiusDp: Int = 999, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fillArgb)
            if (strokeDp > 0) setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeArgb)
        }

    fun cardDrawable(context: Context, fillArgb: Int = SURFACE_CARD, strokeArgb: Int = BORDER_SUBTLE, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fillArgb)
            setStroke(dp(context, 1).coerceAtLeast(1), strokeArgb)
        }

    fun primaryActionButton(context: Context, textLabel: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(context).apply {
            text = textLabel
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(context, 44)
            minimumHeight = dp(context, 44)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(context, 12)
            backgroundTintList = ColorStateList.valueOf(HIGHLIGHT_AMBER)
            setTextColor(SURFACE_DARK)
            strokeColor = ColorStateList.valueOf(INK_PRIMARY)
            strokeWidth = dp(context, 1)
            setPadding(dp(context, 16), 0, dp(context, 16), 0)
            setOnClickListener { onClick() }
        }

    fun secondaryActionButton(context: Context, textLabel: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(context).apply {
            text = textLabel
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(context, 44)
            minimumHeight = dp(context, 44)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(context, 12)
            backgroundTintList = ColorStateList.valueOf(SURFACE_ELEVATED)
            setTextColor(INK_PRIMARY)
            strokeColor = ColorStateList.valueOf(BORDER_STRONG)
            strokeWidth = dp(context, 1)
            setPadding(dp(context, 16), 0, dp(context, 16), 0)
            setOnClickListener { onClick() }
        }

    /**
     * Creates a custom WCAG AAA Kokoho modal dialog (zero SDK blue button text).
     */
    fun createCustomModal(
        context: Context,
        fullscreen: Boolean = false
    ): Dialog = Dialog(context).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.let { w ->
            val dm = context.resources.displayMetrics
            w.setLayout(
                if (fullscreen) ViewGroup.LayoutParams.MATCH_PARENT else (dm.widthPixels * 0.94f).toInt(),
                if (fullscreen) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            )
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    /**
     * Ensures any [ScrollView] inside a modal dialog adds extra bottom scroll padding equal to
     * the live soft-keyboard (IME) height so lower inputs & buttons remain reachable when typing.
     */
    fun attachKeyboardScrollPadding(dialog: Dialog, root: View) {
        val density = root.resources.displayMetrics.density
        val baseExtraPx = (24f * density).toInt()
        fun findScrollViews(v: View, out: MutableList<ScrollView>) {
            if (v is ScrollView) out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) findScrollViews(v.getChildAt(i), out)
            }
        }
        val scrolls = mutableListOf<ScrollView>()
        findScrollViews(root, scrolls)
        scrolls.forEach { sv ->
            sv.clipToPadding = false
            sv.isSmoothScrollingEnabled = true
        }
        val decor = dialog.window?.decorView ?: root
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(decor) { view, insets ->
            val imeBottom = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime()).bottom
            val padBottom = if (imeBottom > 0) imeBottom + baseExtraPx else baseExtraPx
            scrolls.forEach { sv ->
                sv.setPadding(sv.paddingLeft, sv.paddingTop, sv.paddingRight, padBottom)
            }
            androidx.core.view.ViewCompat.onApplyWindowInsets(view, insets)
        }
        androidx.core.view.ViewCompat.requestApplyInsets(decor)
    }

    fun showActionSheetModal(
        activity: AppCompatActivity,
        title: String,
        items: List<SubjourneyMenuItem>
    ) {
        val dialog = createCustomModal(activity)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(activity, SURFACE_DARK, BORDER_STRONG, 18)
            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }
        val titleTv = TextView(activity).apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close"
            background = pillDrawable(activity, SURFACE_ELEVATED, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeBtn)
        box.addView(headerRow)

        for (item in items) {
            val btn = secondaryActionButton(activity, item.label) {
                dialog.dismiss()
                item.onClick()
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(activity, 8)
                }
            }
            box.addView(btn)
        }
        val modalWidthPx = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        box.minimumWidth = modalWidthPx
        org.tucsoncommunity.kokoho.posture.KokohoLocale.translateViewTree(activity, box)
        dialog.setContentView(box, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /**
     * Opens the Root Sandwich Menu (`☰`) with 3 top-level entries:
     *  1. `Filters` (with filter icon: default collapsed; expands inline with per-row Alarm `🔔` & Eye `👁` buttons)
     *  2. `Utilities` (default collapsed; expands inline submenu of utilities)
     *  3. `Settings` (navigates directly to `SettingsActivity`)
     */
    fun showRootSandwichMenu(
        activity: AppCompatActivity,
        onFiltersChanged: () -> Unit
    ): Dialog {
        val dm = activity.resources.displayMetrics
        val menuWidthPx = (dm.widthPixels * 0.90f).toInt()
        val maxScrollHeightPx = (dm.heightPixels * 0.72f).toInt()
        val dialog = createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = menuWidthPx
            layoutParams = ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            background = cardDrawable(activity, SURFACE_DARK, BORDER_STRONG, 18)
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 16))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), 0, 0, dp(activity, 10))
        }
        val menuTitle = TextView(activity).apply {
            text = "KOKOHO MENU"
            textSize = 16f
            letterSpacing = 0.06f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(INK_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close menu"
            background = pillDrawable(activity, SURFACE_ELEVATED, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 38))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(menuTitle)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxScrollHeightPx, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(body)
        outer.addView(scroll)

        fun buildMenuSectionButton(
            iconKind: VectorIconKind,
            titleText: String,
            chevronView: TextView?
        ): LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(activity, SURFACE_CARD, BORDER_SUBTLE, 14)
            setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 8)
            }
            val icon = ImageView(activity).apply {
                setImageDrawable(VectorIconDrawable(activity, iconKind))
                layoutParams = LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply {
                    marginEnd = dp(activity, 12)
                }
            }
            val label = TextView(activity).apply {
                text = titleText
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(INK_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(icon)
            addView(label)
            if (chevronView != null) addView(chevronView)
        }

        // ---- Entry 1: FILTERS (Default Collapsed, Alarm + Eye Toggles) ----
        val filtersChevron = TextView(activity).apply {
            text = "▸"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HIGHLIGHT_AMBER)
        }
        val filtersHeader = buildMenuSectionButton(VectorIconKind.FILTER_FUNNEL, "Filters", filtersChevron)
        val filtersSubmenu = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(activity, 0xFF131D2E.toInt(), BORDER_SUBTLE, 12)
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 10)
            }
        }

        val legendRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 8))
        }
        val legendText = TextView(activity).apply {
            text = "Category"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_MUTED)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val legendRight = TextView(activity).apply {
            text = "Alert  ·  Map"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HIGHLIGHT_AMBER)
        }
        legendRow.addView(legendText)
        legendRow.addView(legendRight)
        filtersSubmenu.addView(legendRow)

        val refreshCallbacks = ArrayList<() -> Unit>()
        fun notifyAllFilterRows() {
            refreshCallbacks.forEach { it.invoke() }
            onFiltersChanged()
        }

        fun addFilterToggleRow(
            parent: LinearLayout,
            label: String,
            indentDp: Int = 0,
            isBold: Boolean = indentDp == 0,
            chevronView: TextView? = null,
            onLabelClick: (() -> Unit)? = null,
            showAlarmAndEye: Boolean = true,
            isAlarmOn: () -> Boolean,
            isEyeOn: () -> Boolean,
            isAirOn: (() -> Boolean)? = null,
            onToggleAlarm: () -> Unit,
            onToggleEye: () -> Unit,
            onToggleAir: (() -> Unit)? = null
        ) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, indentDp), dp(activity, 4), 0, dp(activity, 4))
            }
            if (chevronView != null) {
                row.addView(chevronView)
            }
            val tv = TextView(activity).apply {
                text = label
                textSize = if (isBold) 14f else 13f
                typeface = if (isBold) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(INK_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                if (onLabelClick != null) {
                    setOnClickListener { onLabelClick() }
                }
            }
            val alarmBtn = if (showAlarmAndEye) {
                ImageButton(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 34)).apply {
                        marginEnd = dp(activity, 6)
                    }
                }
            } else null
            val eyeBtn = if (showAlarmAndEye) {
                ImageButton(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 34)).apply {
                        if (isAirOn != null && onToggleAir != null) marginEnd = dp(activity, 6)
                    }
                }
            } else null
            val airBtn = if (isAirOn != null && onToggleAir != null) {
                ImageButton(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 34))
                }
            } else null

            fun styleFilterBtn(btn: ImageButton, kind: VectorIconKind, active: Boolean, desc: String) {
                btn.contentDescription = desc
                btn.background = pillDrawable(
                    activity,
                    if (active) HIGHLIGHT_AMBER else SURFACE_ELEVATED,
                    if (active) INK_PRIMARY else 0x44FFFFFF,
                    radiusDp = 10
                )
                btn.setImageDrawable(
                    VectorIconDrawable(
                        activity,
                        kind,
                        strokeColor = if (active) SURFACE_DARK else INK_MUTED
                    )
                )
            }

            val syncRow = {
                if (alarmBtn != null) {
                    val aOn = isAlarmOn()
                    styleFilterBtn(alarmBtn, VectorIconKind.BELL_ALARM, aOn, "$label monitor alert ${if (aOn) "on" else "off"}")
                }
                if (eyeBtn != null) {
                    val eOn = isEyeOn()
                    styleFilterBtn(eyeBtn, VectorIconKind.EYE_VISIBILITY, eOn, "$label map visibility ${if (eOn) "on" else "off"}")
                }
                if (airBtn != null && isAirOn != null) {
                    val airActive = isAirOn()
                    styleFilterBtn(airBtn, VectorIconKind.AIRCRAFT, airActive, "$label aircraft ${if (airActive) "on" else "off"}")
                }
            }
            alarmBtn?.setOnClickListener {
                onToggleAlarm()
                notifyAllFilterRows()
            }
            eyeBtn?.setOnClickListener {
                onToggleEye()
                notifyAllFilterRows()
            }
            airBtn?.setOnClickListener {
                onToggleAir?.invoke()
                notifyAllFilterRows()
            }
            syncRow()
            refreshCallbacks += syncRow

            row.addView(tv)
            if (alarmBtn != null) row.addView(alarmBtn)
            if (eyeBtn != null) row.addView(eyeBtn)
            if (airBtn != null) row.addView(airBtn)
            parent.addView(row)
        }

        val hasIntel = org.tucsoncommunity.kokoho.posture.DeviceTrustManager.hasIntelligenceAccess(activity)

        fun toggleMilitaryFromFilters() {
            val next = !KokohoSignatures.isMapMilitaryEnabled(activity)
            KokohoSignatures.setMapMilitaryEnabled(activity, next)
            val curWin = KokohoSignatures.getMapTimeWindow(activity)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(activity, target = null, windowMs = curWin.windowMs) {
                onFiltersChanged()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(activity) {
                onFiltersChanged()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchStateSnapshot(activity) {
                onFiltersChanged()
            }
        }

        fun addOrgUnitNodes(parent: LinearLayout, nodes: List<KokohoSignatures.OrgUnitNode>, depth: Int) {
            for (node in nodes) {
                if (node.requiresIntelligence && !hasIntel) continue
                val visibleChildren = node.children.filter { !it.requiresIntelligence || hasIntel }
                val indentDp = depth * 14
                val isGroup = visibleChildren.isNotEmpty()
                val childContainer = if (isGroup) {
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = View.GONE
                    }
                } else null
                val chevron = if (isGroup) {
                    TextView(activity).apply {
                        text = "▸"
                        textSize = 15f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(HIGHLIGHT_AMBER)
                        setPadding(0, 0, dp(activity, 6), 0)
                    }
                } else null
                val toggleExpand: (() -> Unit)? = if (childContainer != null && chevron != null) {
                    {
                        val expand = childContainer.visibility != View.VISIBLE
                        childContainer.visibility = if (expand) View.VISIBLE else View.GONE
                        chevron.text = if (expand) "▾" else "▸"
                    }
                } else null
                chevron?.setOnClickListener { toggleExpand?.invoke() }

                val nodeAgencies = node.allAgencies()
                val supportsAircraft = node.isMilitaryBranch || nodeAgencies.any { it != KokohoAgency.DRONE }
                addFilterToggleRow(
                    parent = parent,
                    label = node.displayLabel(),
                    indentDp = indentDp,
                    isBold = depth == 0,
                    chevronView = chevron,
                    onLabelClick = toggleExpand,
                    showAlarmAndEye = true,
                    isAlarmOn = {
                        val enabled = KokohoSignatures.getEnabledAgencies(activity)
                        if (node.isMilitaryBranch) {
                            KokohoAgency.MILITARY in enabled
                        } else {
                            nodeAgencies.any { it in enabled }
                        }
                    },
                    isEyeOn = {
                        if (node.isMilitaryBranch) {
                            KokohoSignatures.isMapMilitaryEnabled(activity)
                        } else {
                            val vis = KokohoSignatures.getMapVisibleAgencies(activity)
                            nodeAgencies.any { it in vis }
                        }
                    },
                    isAirOn = if (supportsAircraft) {
                        {
                            if (node.isMilitaryBranch) {
                                KokohoSignatures.isMapMilitaryEnabled(activity)
                            } else {
                                val air = KokohoSignatures.getEnabledAircraftAgencies(activity)
                                nodeAgencies.any { it in air }
                            }
                        }
                    } else null,
                    onToggleAlarm = {
                        if (node.isMilitaryBranch) {
                            val enabled = KokohoSignatures.getEnabledAgencies(activity)
                            val turnOn = KokohoAgency.MILITARY !in enabled
                            KokohoSignatures.setAgenciesEnabled(activity, setOf(KokohoAgency.MILITARY), turnOn)
                            if (turnOn && !KokohoSignatures.isMapMilitaryEnabled(activity)) {
                                toggleMilitaryFromFilters()
                            } else {
                                onFiltersChanged()
                            }
                        } else {
                            val enabled = KokohoSignatures.getEnabledAgencies(activity)
                            val turnOn = !nodeAgencies.any { it in enabled }
                            KokohoSignatures.setAgenciesEnabled(activity, nodeAgencies, turnOn)
                        }
                    },
                    onToggleEye = {
                        if (node.isMilitaryBranch) {
                            toggleMilitaryFromFilters()
                        } else {
                            val vis = KokohoSignatures.getMapVisibleAgencies(activity)
                            val turnOn = !nodeAgencies.any { it in vis }
                            KokohoSignatures.setAgenciesMapVisible(activity, nodeAgencies, turnOn)
                        }
                    },
                    onToggleAir = if (supportsAircraft) {
                        {
                            if (node.isMilitaryBranch) {
                                toggleMilitaryFromFilters()
                            } else {
                                val air = KokohoSignatures.getEnabledAircraftAgencies(activity)
                                val turnOn = !nodeAgencies.any { it in air }
                                KokohoSignatures.setAircraftAgenciesEnabled(activity, nodeAgencies, turnOn)
                            }
                        }
                    } else null
                )
                if (childContainer != null) {
                    addOrgUnitNodes(childContainer, visibleChildren, depth + 1)
                    parent.addView(childContainer)
                }
            }
        }

        addOrgUnitNodes(filtersSubmenu, KokohoSignatures.ORG_UNIT_TREE, 0)

        // Facility / Station Locations filter row
        addFilterToggleRow(
            parent = filtersSubmenu,
            label = "Locations (Stations & Facilities)",
            indentDp = 0,
            isBold = true,
            isAlarmOn = { KokohoSignatures.isLocationsAlarmEnabled(activity) },
            isEyeOn = { KokohoSignatures.isMapLocationsVisible(activity) },
            onToggleAlarm = { KokohoSignatures.setLocationsAlarmEnabled(activity, !KokohoSignatures.isLocationsAlarmEnabled(activity)) },
            onToggleEye = { KokohoSignatures.setMapLocationsVisible(activity, !KokohoSignatures.isMapLocationsVisible(activity)) }
        )

        // ---- Aircraft Alert Distance Slider (inside Filters expandable, at bottom: 1-25 mi, default 3 mi) ----
        filtersSubmenu.addView(View(activity).apply {
            setBackgroundColor(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 1)
            ).apply {
                topMargin = dp(activity, 8)
                bottomMargin = dp(activity, 10)
            }
        })
        val airAlertCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 4), dp(activity, 2), dp(activity, 4), dp(activity, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val useMetric = org.tucsoncommunity.kokoho.posture.KokohoLocale.isMetric(activity)
        fun formatAirAlertMiles(miles: Int): String = if (useMetric) {
            val km = miles * 1.609344
            if (km < 10.0) String.format(java.util.Locale.US, "%.1f km", km)
            else "${kotlin.math.round(km).toInt()} km"
        } else {
            "$miles mi"
        }
        val currentAirMiles = org.tucsoncommunity.kokoho.util.Prefs.aircraftAlertMiles(activity)
        val airHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val airIcon = ImageView(activity).apply {
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.AIRCRAFT, strokeColor = HIGHLIGHT_AMBER))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18)).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val airTitle = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Aircraft Alert Distance",
                "Distancia de Alerta Aerea"
            )
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airValueBadge = TextView(activity).apply {
            text = formatAirAlertMiles(currentAirMiles)
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HIGHLIGHT_AMBER)
        }
        airHeaderRow.addView(airIcon)
        airHeaderRow.addView(airTitle)
        airHeaderRow.addView(airValueBadge)
        airAlertCard.addView(airHeaderRow)

        val airSeek = SeekBar(activity).apply {
            max = org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MAX_MI -
                org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MIN_MI
            progress = (currentAirMiles - org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MIN_MI)
                .coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(HIGHLIGHT_AMBER)
            thumbTintList = ColorStateList.valueOf(HIGHLIGHT_AMBER)
            progressBackgroundTintList = ColorStateList.valueOf(BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val miles = p + org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MIN_MI
                    airValueBadge.text = formatAirAlertMiles(miles)
                    if (fromUser) {
                        org.tucsoncommunity.kokoho.util.Prefs.setAircraftAlertMiles(activity, miles)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    onFiltersChanged()
                }
            })
        }
        airAlertCard.addView(airSeek)

        val airScaleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        airScaleRow.addView(TextView(activity).apply {
            text = formatAirAlertMiles(org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MIN_MI)
            textSize = 11f
            setTextColor(INK_MUTED)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        airScaleRow.addView(TextView(activity).apply {
            text = formatAirAlertMiles(org.tucsoncommunity.kokoho.util.Prefs.AIRCRAFT_ALERT_MAX_MI)
            textSize = 11f
            setTextColor(INK_MUTED)
            gravity = Gravity.END
        })
        airAlertCard.addView(airScaleRow)
        filtersSubmenu.addView(airAlertCard)

        filtersHeader.setOnClickListener {
            val expand = filtersSubmenu.visibility != View.VISIBLE
            filtersSubmenu.visibility = if (expand) View.VISIBLE else View.GONE
            filtersChevron.text = if (expand) "▾" else "▸"
        }
        body.addView(filtersHeader)
        body.addView(filtersSubmenu)

        // ---- Entry 2: UTILITIES (Default Collapsed Submenu) ----
        val utilsChevron = TextView(activity).apply {
            text = "▸"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(HIGHLIGHT_AMBER)
        }
        val utilsHeader = buildMenuSectionButton(VectorIconKind.TOOLBOX, "Utilities", utilsChevron)
        val utilsSubmenu = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(activity, 0xFF131D2E.toInt(), BORDER_SUBTLE, 12)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 10)
            }
        }

        fun addUtilEntry(title: String, subtitle: String, highlight: Boolean = false, onOpen: () -> Unit) {
            val itemCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = cardDrawable(
                    activity,
                    if (highlight) HIGHLIGHT_AMBER_BG else SURFACE_CARD,
                    if (highlight) HIGHLIGHT_AMBER else 0x44FFFFFF,
                    10
                )
                setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(activity, 6)
                }
                setOnClickListener {
                    dialog.dismiss()
                    onOpen()
                }
            }
            val t = TextView(activity).apply {
                text = title
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (highlight) HIGHLIGHT_AMBER else INK_PRIMARY)
            }
            val s = TextView(activity).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(INK_SECONDARY)
                setPadding(0, dp(activity, 2), 0, 0)
            }
            itemCard.addView(t)
            itemCard.addView(s)
            utilsSubmenu.addView(itemCard)
        }

        UpdateChecker.availableUpdate?.let { rel ->
            addUtilEntry(
                title = "Update App (v${rel.version})",
                subtitle = "New release ready on Kokoho Hub. Tap to install.",
                highlight = true
            ) { UpdateChecker.installNow(activity, rel) }
        }
        addUtilEntry("P25 Talkgroups & Trunking", "Live P25 control channel decode, talkgroups, & mobile inputs") {
            activity.startActivity(Intent(activity, P25Activity::class.java))
        }
        addUtilEntry("Radio Waterfall", "Live RTL-SDR spectrum waterfall & narrowband hold") {
            activity.startActivity(Intent(activity, WaterfallActivity::class.java))
        }
        addUtilEntry("Antenna & NOAA Check", "Verify RTL-SDR receive gain on 162.400-162.550 MHz") {
            activity.startActivity(Intent(activity, AntennaCheckActivity::class.java))
        }
        addUtilEntry("Aircraft Monitor", "Active ADS-B & orbiting aircraft feed") {
            activity.startActivity(Intent(activity, AircraftActivity::class.java))
        }
        addUtilEntry("Cell Towers", "Observed LTE/NR serving & neighbor cells") {
            activity.startActivity(Intent(activity, CellTowersActivity::class.java))
        }
        addUtilEntry("Wi-Fi Spectrum", "2.4 / 5 / 6 GHz channel occupancy") {
            activity.startActivity(Intent(activity, WifiAnalyzerActivity::class.java))
        }
        addUtilEntry("Satellites (GNSS)", "Constellation skyplot & fix quality") {
            activity.startActivity(Intent(activity, GnssActivity::class.java))
        }
        addUtilEntry("Logs & Archive", "Chronological detection & telemetry log") {
            activity.startActivity(Intent(activity, DetectionLogActivity::class.java))
        }

        utilsHeader.setOnClickListener {
            val expand = utilsSubmenu.visibility != View.VISIBLE
            utilsSubmenu.visibility = if (expand) View.VISIBLE else View.GONE
            utilsChevron.text = if (expand) "▾" else "▸"
        }
        body.addView(utilsHeader)
        body.addView(utilsSubmenu)

        // ---- Entry 3: AUTHORIZE WEB SESSION (Unified build supports both invite enrollment & browser QR grants) ----
        val webAuthHeader = buildMenuSectionButton(VectorIconKind.QR_SCAN, "Authorize Web Session", null).apply {
            setOnClickListener {
                dialog.dismiss()
                WebAuthQrDialog.openScannerOrRequestPermission(activity)
            }
        }
        body.addView(webAuthHeader)

        // ---- Entry 4: SETTINGS ----
        val settingsHeader = buildMenuSectionButton(VectorIconKind.GEAR_SETTINGS, "Settings", null).apply {
            setOnClickListener {
                dialog.dismiss()
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            }
        }
        body.addView(settingsHeader)

        // ---- Entry 4: BUG REPORT ----
        val bugReportHeader = buildMenuSectionButton(VectorIconKind.BUG_REPORT, "Bug Report", null).apply {
            setOnClickListener {
                dialog.dismiss()
                KokohoReportWizard.openGenericBugReportModal(activity)
            }
        }
        body.addView(bugReportHeader)

        org.tucsoncommunity.kokoho.posture.KokohoLocale.translateViewTree(activity, outer)
        dialog.setContentView(outer, ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    /**
     * Expands one or more base64 `data:image/...` photos in a sleek thin-frame fullscreen modal,
     * with a horizontal swipeable `ViewPager2` carousel + `1 / N` counter when multiple photos exist.
     */
    fun showPhotoCarouselModal(
        context: Context,
        photoDataUrls: List<String>,
        initialIndex: Int = 0
    ) {
        val decodedBitmaps = photoDataUrls.mapNotNull { decodeDataUrlBitmap(it) }
        if (decodedBitmaps.isEmpty()) return

        val dialog = createCustomModal(context, fullscreen = true)
        val root = FrameLayout(context).apply {
            setBackgroundColor(0xEE070B12.toInt())
            setPadding(dp(context, 8), dp(context, 14), dp(context, 8), dp(context, 14))
        }

        val frame = FrameLayout(context).apply {
            background = cardDrawable(context, 0xFF0B111E.toInt(), BORDER_STRONG, 14)
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val pager = ViewPager2(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val iv = ImageView(parent.context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(context, 6), dp(context, 36), dp(context, 6), dp(context, 36))
                    }
                    return object : RecyclerView.ViewHolder(iv) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    (holder.itemView as ImageView).setImageBitmap(decodedBitmaps[position])
                }

                override fun getItemCount(): Int = decodedBitmaps.size
            }
        }
        frame.addView(pager)

        val counterPill = TextView(context).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_PRIMARY)
            background = pillDrawable(context, 0xCC0F172A.toInt(), BORDER_SUBTLE)
            setPadding(dp(context, 14), dp(context, 6), dp(context, 14), dp(context, 6))
            visibility = if (decodedBitmaps.size > 1) View.VISIBLE else View.GONE
            text = "${initialIndex + 1} / ${decodedBitmaps.size}"
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(context, 14)
            }
        }
        frame.addView(counterPill)

        if (decodedBitmaps.size > 1) {
            pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    counterPill.text = "${position + 1} / ${decodedBitmaps.size}"
                }
            })
            pager.setCurrentItem(initialIndex.coerceIn(0, decodedBitmaps.lastIndex), false)
        }

        val closeBtn = ImageButton(context).apply {
            contentDescription = "Close photo"
            background = pillDrawable(context, 0xDD0F172A.toInt(), BORDER_STRONG)
            setImageDrawable(VectorIconDrawable(context, VectorIconKind.CLOSE_X))
            layoutParams = FrameLayout.LayoutParams(dp(context, 42), dp(context, 42), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(context, 10)
                marginEnd = dp(context, 10)
            }
            setOnClickListener { dialog.dismiss() }
        }
        frame.addView(closeBtn)

        root.addView(frame)
        dialog.setContentView(root)
        dialog.show()
    }

    fun decodeDataUrlBitmap(dataUrl: String?, maxSidePx: Int = 2048): Bitmap? {
        if (dataUrl.isNullOrBlank()) return null
        return runCatching {
            val b64 = dataUrl.substringAfter("base64,", dataUrl)
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            if (maxSidePx <= 0) {
                return@runCatching BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > maxSidePx) {
                sample *= 2
            }
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        }.getOrNull()
    }

    enum class VectorIconKind {
        SANDWICH_MENU,
        BACK_ARROW,
        CLOSE_X,
        MORE_DOTS,
        FILTER_FUNNEL,
        BELL_ALARM,
        EYE_VISIBILITY,
        AIRCRAFT,
        WIFI_SIGNAL,
        TOOLBOX,
        GEAR_SETTINGS,
        BUG_REPORT,
        QR_SCAN
    }

    class VectorIconDrawable(
        context: Context,
        private val kind: VectorIconKind,
        private val strokeColor: Int = INK_PRIMARY
    ) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = strokeColor
            style = Paint.Style.STROKE
            strokeWidth = 2.2f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = strokeColor
            style = Paint.Style.FILL
        }

        override fun getIntrinsicWidth(): Int = (22 * density).toInt()
        override fun getIntrinsicHeight(): Int = (22 * density).toInt()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val l = b.left.toFloat()
            val t = b.top.toFloat()
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()

            when (kind) {
                VectorIconKind.SANDWICH_MENU -> {
                    val x1 = l + w * 0.22f
                    val x2 = l + w * 0.78f
                    canvas.drawLine(x1, t + h * 0.31f, x2, t + h * 0.31f, paint)
                    canvas.drawLine(x1, cy, x2, cy, paint)
                    canvas.drawLine(x1, t + h * 0.69f, x2, t + h * 0.69f, paint)
                }
                VectorIconKind.BACK_ARROW -> {
                    val p = Path().apply {
                        moveTo(l + w * 0.58f, t + h * 0.26f)
                        lineTo(l + w * 0.32f, cy)
                        lineTo(l + w * 0.58f, t + h * 0.74f)
                    }
                    canvas.drawPath(p, paint)
                    canvas.drawLine(l + w * 0.34f, cy, l + w * 0.74f, cy, paint)
                }
                VectorIconKind.CLOSE_X -> {
                    canvas.drawLine(l + w * 0.30f, t + h * 0.30f, l + w * 0.70f, t + h * 0.70f, paint)
                    canvas.drawLine(l + w * 0.70f, t + h * 0.30f, l + w * 0.30f, t + h * 0.70f, paint)
                }
                VectorIconKind.MORE_DOTS -> {
                    val r = w * 0.065f
                    canvas.drawCircle(l + w * 0.30f, cy, r, fillPaint)
                    canvas.drawCircle(cx, cy, r, fillPaint)
                    canvas.drawCircle(l + w * 0.70f, cy, r, fillPaint)
                }
                VectorIconKind.FILTER_FUNNEL -> {
                    val p = Path().apply {
                        moveTo(l + w * 0.16f, t + h * 0.22f)
                        lineTo(l + w * 0.84f, t + h * 0.22f)
                        lineTo(l + w * 0.58f, t + h * 0.52f)
                        lineTo(l + w * 0.58f, t + h * 0.78f)
                        lineTo(l + w * 0.42f, t + h * 0.72f)
                        lineTo(l + w * 0.42f, t + h * 0.52f)
                        close()
                    }
                    canvas.drawPath(p, paint)
                }
                VectorIconKind.BELL_ALARM -> {
                    val p = Path().apply {
                        moveTo(cx, t + h * 0.20f)
                        quadTo(l + w * 0.72f, t + h * 0.24f, l + w * 0.72f, t + h * 0.58f)
                        lineTo(l + w * 0.78f, t + h * 0.68f)
                        lineTo(l + w * 0.22f, t + h * 0.68f)
                        lineTo(l + w * 0.28f, t + h * 0.58f)
                        quadTo(l + w * 0.28f, t + h * 0.24f, cx, t + h * 0.20f)
                    }
                    canvas.drawPath(p, paint)
                    canvas.drawArc(RectF(cx - w * 0.10f, t + h * 0.68f, cx + w * 0.10f, t + h * 0.82f), 0f, 180f, false, paint)
                }
                VectorIconKind.EYE_VISIBILITY -> {
                    val p = Path().apply {
                        moveTo(l + w * 0.16f, cy)
                        quadTo(cx, t + h * 0.22f, l + w * 0.84f, cy)
                        quadTo(cx, t + h * 0.78f, l + w * 0.16f, cy)
                    }
                    canvas.drawPath(p, paint)
                    canvas.drawCircle(cx, cy, w * 0.11f, fillPaint)
                }
                VectorIconKind.AIRCRAFT -> {
                    val p = Path().apply {
                        moveTo(cx, t + h * 0.14f)
                        lineTo(cx + w * 0.08f, t + h * 0.40f)
                        lineTo(l + w * 0.84f, t + h * 0.56f)
                        lineTo(l + w * 0.84f, t + h * 0.64f)
                        lineTo(cx + w * 0.08f, t + h * 0.55f)
                        lineTo(cx + w * 0.07f, t + h * 0.74f)
                        lineTo(cx + w * 0.22f, t + h * 0.82f)
                        lineTo(cx + w * 0.22f, t + h * 0.87f)
                        lineTo(cx, t + h * 0.82f)
                        lineTo(cx - w * 0.22f, t + h * 0.87f)
                        lineTo(cx - w * 0.22f, t + h * 0.82f)
                        lineTo(cx - w * 0.07f, t + h * 0.74f)
                        lineTo(cx - w * 0.08f, t + h * 0.55f)
                        lineTo(l + w * 0.16f, t + h * 0.64f)
                        lineTo(l + w * 0.16f, t + h * 0.56f)
                        lineTo(cx - w * 0.08f, t + h * 0.40f)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                VectorIconKind.WIFI_SIGNAL -> {
                    canvas.drawArc(RectF(cx - w * 0.38f, cy - h * 0.28f, cx + w * 0.38f, cy + h * 0.48f), 225f, 90f, false, paint)
                    canvas.drawArc(RectF(cx - w * 0.24f, cy - h * 0.12f, cx + w * 0.24f, cy + h * 0.36f), 225f, 90f, false, paint)
                    canvas.drawCircle(cx, t + h * 0.74f, w * 0.07f, fillPaint)
                }
                VectorIconKind.TOOLBOX -> {
                    canvas.drawRoundRect(RectF(l + w * 0.18f, t + h * 0.34f, l + w * 0.82f, t + h * 0.78f), 3f * density, 3f * density, paint)
                    canvas.drawRect(RectF(l + w * 0.36f, t + h * 0.22f, l + w * 0.64f, t + h * 0.34f), paint)
                    canvas.drawLine(l + w * 0.18f, t + h * 0.54f, l + w * 0.82f, t + h * 0.54f, paint)
                }
                VectorIconKind.GEAR_SETTINGS -> {
                    canvas.drawCircle(cx, cy, w * 0.15f, paint)
                    canvas.drawCircle(cx, cy, w * 0.30f, paint)
                }
                VectorIconKind.BUG_REPORT -> {
                    // Oval carapace + head arc + center split + 3 leg pairs
                    canvas.drawOval(RectF(cx - w * 0.21f, t + h * 0.34f, cx + w * 0.21f, t + h * 0.80f), paint)
                    canvas.drawArc(RectF(cx - w * 0.13f, t + h * 0.20f, cx + w * 0.13f, t + h * 0.42f), 180f, 180f, false, paint)
                    canvas.drawLine(cx, t + h * 0.36f, cx, t + h * 0.78f, paint)
                    canvas.drawLine(cx - w * 0.36f, t + h * 0.38f, cx - w * 0.20f, t + h * 0.46f, paint)
                    canvas.drawLine(cx + w * 0.36f, t + h * 0.38f, cx + w * 0.20f, t + h * 0.46f, paint)
                    canvas.drawLine(cx - w * 0.38f, t + h * 0.56f, cx - w * 0.21f, t + h * 0.56f, paint)
                    canvas.drawLine(cx + w * 0.38f, t + h * 0.56f, cx + w * 0.21f, t + h * 0.56f, paint)
                    canvas.drawLine(cx - w * 0.36f, t + h * 0.74f, cx - w * 0.20f, t + h * 0.66f, paint)
                    canvas.drawLine(cx + w * 0.36f, t + h * 0.74f, cx + w * 0.20f, t + h * 0.66f, paint)
                }
                VectorIconKind.QR_SCAN -> {
                    canvas.drawRect(RectF(l + w * 0.18f, t + h * 0.18f, l + w * 0.44f, t + h * 0.44f), paint)
                    canvas.drawRect(RectF(l + w * 0.56f, t + h * 0.18f, l + w * 0.82f, t + h * 0.44f), paint)
                    canvas.drawRect(RectF(l + w * 0.18f, t + h * 0.56f, l + w * 0.44f, t + h * 0.82f), paint)
                    canvas.drawCircle(l + w * 0.62f, t + h * 0.62f, w * 0.05f, fillPaint)
                    canvas.drawCircle(l + w * 0.78f, t + h * 0.78f, w * 0.05f, fillPaint)
                    canvas.drawCircle(l + w * 0.78f, t + h * 0.62f, w * 0.05f, fillPaint)
                    canvas.drawCircle(l + w * 0.62f, t + h * 0.78f, w * 0.05f, fillPaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Bridges an Activity's legacy `onCreateOptionsMenu` / `onOptionsItemSelected` into
     * high-contrast `SubjourneyMenuItem`s for the `[ ⋯ ]` Subjourney Header button.
     */
    fun optionsMenuBridge(activity: AppCompatActivity): (() -> List<SubjourneyMenuItem>) = {
        val popup = android.widget.PopupMenu(activity, View(activity))
        val menu = popup.menu
        runCatching { activity.onCreateOptionsMenu(menu) }
        val items = ArrayList<SubjourneyMenuItem>()
        for (i in 0 until menu.size()) {
            val mi = menu.getItem(i)
            if (mi.isVisible && mi.isEnabled && !mi.title.isNullOrBlank()) {
                items += SubjourneyMenuItem(mi.title.toString()) {
                    activity.onOptionsItemSelected(mi)
                }
            }
        }
        items
    }

    /**
     * Scrollable WCAG AAA custom modal dialog with title, optional subtitle, `✕` close button,
     * and caller-populated body container.
     */
    fun showModal(
        activity: AppCompatActivity,
        title: String,
        subtitle: String? = null,
        populate: (body: LinearLayout, dismiss: () -> Unit) -> Unit
    ) {
        val dialog = createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(activity, SURFACE_DARK, BORDER_STRONG, 18)
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 16))
        }
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_PRIMARY)
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(activity).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(INK_SECONDARY)
            })
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close"
            background = pillDrawable(activity, SURFACE_ELEVATED, BORDER_SUBTLE)
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleCol)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        populate(body) { dialog.dismiss() }
        scroll.addView(body)
        outer.addView(scroll)
        val modalWidthPx = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        outer.minimumWidth = modalWidthPx
        dialog.setContentView(outer, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** High-contrast tappable row card for custom modals & lists. */
    fun buildActionRow(
        ctx: Context,
        title: String,
        subtitle: String? = null,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = cardDrawable(ctx, SURFACE_CARD, BORDER_SUBTLE, 12)
        setPadding(dp(ctx, 14), dp(ctx, 11), dp(ctx, 14), dp(ctx, 11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(ctx, 8)
        }
        addView(TextView(ctx).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK_PRIMARY)
        })
        if (!subtitle.isNullOrBlank()) {
            addView(TextView(ctx).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(INK_SECONDARY)
                setPadding(0, dp(ctx, 2), 0, 0)
            })
        }
        setOnClickListener { onClick() }
    }
}
