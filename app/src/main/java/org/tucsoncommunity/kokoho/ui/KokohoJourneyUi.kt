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

    // Theme-aware surface & ink helpers (Monitor background & top header stay posture status color)
    fun isDarkUi(context: Context): Boolean = org.tucsoncommunity.kokoho.util.Prefs.resolveEffectiveDark(context)
    fun surfaceBg(context: Context): Int = if (isDarkUi(context)) SURFACE_DARK else 0xFFF8FAFC.toInt()
    fun surfaceCard(context: Context): Int = if (isDarkUi(context)) SURFACE_CARD else 0xFFFFFFFF.toInt()
    fun surfaceElevated(context: Context): Int = if (isDarkUi(context)) SURFACE_ELEVATED else 0xFFE2E8F0.toInt()
    fun submenuBg(context: Context): Int = if (isDarkUi(context)) 0xFF131D2E.toInt() else 0xFFF1F5F9.toInt()
    fun borderSubtle(context: Context): Int = if (isDarkUi(context)) BORDER_SUBTLE else 0x2E0F172A
    fun borderStrong(context: Context): Int = if (isDarkUi(context)) BORDER_STRONG else 0x4D0F172A
    fun inkPrimary(context: Context): Int = if (isDarkUi(context)) INK_PRIMARY else 0xFF0F172A.toInt()
    fun inkSecondary(context: Context): Int = if (isDarkUi(context)) INK_SECONDARY else 0xFF334155.toInt()
    fun inkMuted(context: Context): Int = if (isDarkUi(context)) INK_MUTED else 0xFF64748B.toInt()
    fun accentText(context: Context): Int = if (isDarkUi(context)) HIGHLIGHT_AMBER else 0xFFB45309.toInt()
    fun accentFill(context: Context): Int = if (isDarkUi(context)) HIGHLIGHT_AMBER else 0xFFF59E0B.toInt()
    fun onAccentFill(context: Context): Int = if (isDarkUi(context)) SURFACE_DARK else 0xFFFFFFFF.toInt()
    fun accentCardBg(context: Context): Int = if (isDarkUi(context)) HIGHLIGHT_AMBER_BG else 0xFFFEF3C7.toInt()

    /** Styles an ImageView as the rounded Kokoho light/dark brand icon badge. */
    fun applyThemedBrandIcon(context: Context, imageView: ImageView, radiusDp: Int = 7, padDp: Int = 4) {
        val dark = isDarkUi(context)
        imageView.setImageResource(org.tucsoncommunity.kokoho.R.drawable.ic_kokoho_logo)
        imageView.scaleType = ImageView.ScaleType.FIT_CENTER
        val p = dp(context, padDp)
        imageView.setPadding(p, p, p, p)
        imageView.background = GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(if (dark) 0xFF0B0F14.toInt() else 0xFFFFFFFF.toInt())
            setStroke(dp(context, 1).coerceAtLeast(1), if (dark) 0x55FFFFFF else 0x330F172A)
        }
        imageView.imageTintList = ColorStateList.valueOf(if (dark) 0xFFFFFFFF.toInt() else 0xFF0F172A.toInt())
    }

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
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.BACK_ARROW, strokeColor = INK_PRIMARY))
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
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.MORE_DOTS, strokeColor = INK_PRIMARY))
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
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X, strokeColor = INK_PRIMARY))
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

    fun cardDrawable(context: Context, fillArgb: Int = surfaceCard(context), strokeArgb: Int = borderSubtle(context), radiusDp: Int = 14): GradientDrawable =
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
            backgroundTintList = ColorStateList.valueOf(accentFill(context))
            setTextColor(onAccentFill(context))
            strokeColor = ColorStateList.valueOf(if (isDarkUi(context)) INK_PRIMARY else 0xFFB45309.toInt())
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
            backgroundTintList = ColorStateList.valueOf(surfaceElevated(context))
            setTextColor(inkPrimary(context))
            strokeColor = ColorStateList.valueOf(borderStrong(context))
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
            @Suppress("DEPRECATION")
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
            background = cardDrawable(activity, surfaceBg(activity), borderStrong(activity), 18)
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
            setTextColor(inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close"
            background = pillDrawable(activity, surfaceElevated(activity), borderSubtle(activity))
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X, strokeColor = inkPrimary(activity)))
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
        val themeRestyleHooks = ArrayList<() -> Unit>()
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = menuWidthPx
            layoutParams = ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            background = cardDrawable(activity, surfaceBg(activity), borderStrong(activity), 18)
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 16))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), 0, 0, dp(activity, 10))
        }
        val menuLogo = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(activity, 26), dp(activity, 26)).apply {
                marginEnd = dp(activity, 10)
            }
            applyThemedBrandIcon(activity, this, radiusDp = 7, padDp = 4)
        }
        val menuTitle = TextView(activity).apply {
            text = "KOKOHO MENU"
            textSize = 16f
            letterSpacing = 0.06f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close menu"
            background = pillDrawable(activity, surfaceElevated(activity), borderSubtle(activity))
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X, strokeColor = inkPrimary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 38))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(menuLogo)
        headerRow.addView(menuTitle)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)
        themeRestyleHooks += {
            applyThemedBrandIcon(activity, menuLogo, radiusDp = 7, padDp = 4)
            closeBtn.background = pillDrawable(activity, surfaceElevated(activity), borderSubtle(activity))
            closeBtn.setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X, strokeColor = inkPrimary(activity)))
        }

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
        ): LinearLayout {
            val icon = ImageView(activity).apply {
                setImageDrawable(VectorIconDrawable(activity, iconKind, strokeColor = inkPrimary(activity)))
                layoutParams = LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply {
                    marginEnd = dp(activity, 12)
                }
            }
            val label = TextView(activity).apply {
                text = titleText
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkPrimary(activity))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(activity, surfaceCard(activity), borderSubtle(activity), 14)
                setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(activity, 8)
                }
                addView(icon)
                addView(label)
                if (chevronView != null) addView(chevronView)
            }
            themeRestyleHooks += {
                card.background = cardDrawable(activity, surfaceCard(activity), borderSubtle(activity), 14)
                icon.setImageDrawable(VectorIconDrawable(activity, iconKind, strokeColor = inkPrimary(activity)))
                label.setTextColor(inkPrimary(activity))
                chevronView?.setTextColor(accentText(activity))
            }
            return card
        }

        // ---- Entry 1: FILTERS (Default Collapsed, Alarm + Eye Toggles) ----
        val filtersChevron = TextView(activity).apply {
            text = "▸"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accentText(activity))
        }
        val filtersHeader = buildMenuSectionButton(VectorIconKind.FILTER_FUNNEL, "Filters", filtersChevron)
        val filtersSubmenu = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(activity, submenuBg(activity), borderSubtle(activity), 12)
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
            setTextColor(inkMuted(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val legendRight = TextView(activity).apply {
            text = "Alert  ·  Map"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accentText(activity))
        }
        legendRow.addView(legendText)
        legendRow.addView(legendRight)
        filtersSubmenu.addView(legendRow)
        themeRestyleHooks += {
            filtersSubmenu.background = cardDrawable(activity, submenuBg(activity), borderSubtle(activity), 12)
            legendText.setTextColor(inkMuted(activity))
            legendRight.setTextColor(accentText(activity))
        }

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
            alarmDisabled: Boolean = false,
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
                setTextColor(inkPrimary(activity))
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
                val darkNow = isDarkUi(activity)
                btn.contentDescription = desc
                btn.background = pillDrawable(
                    activity,
                    if (active) accentFill(activity) else surfaceElevated(activity),
                    if (active) (if (darkNow) INK_PRIMARY else 0xFFB45309.toInt()) else borderSubtle(activity),
                    radiusDp = 10
                )
                btn.setImageDrawable(
                    VectorIconDrawable(
                        activity,
                        kind,
                        strokeColor = if (active) onAccentFill(activity) else inkMuted(activity)
                    )
                )
            }

            val syncRow = {
                tv.setTextColor(inkPrimary(activity))
                chevronView?.setTextColor(accentText(activity))
                if (alarmBtn != null) {
                    val aOn = !alarmDisabled && isAlarmOn()
                    styleFilterBtn(
                        alarmBtn,
                        VectorIconKind.BELL_ALARM,
                        aOn,
                        if (alarmDisabled) "$label monitor alert disabled" else "$label monitor alert ${if (aOn) "on" else "off"}"
                    )
                    alarmBtn.isEnabled = !alarmDisabled
                    alarmBtn.alpha = if (alarmDisabled) 0.28f else 1.0f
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
            themeRestyleHooks += syncRow

            row.addView(tv)
            if (alarmBtn != null) row.addView(alarmBtn)
            if (eyeBtn != null) row.addView(eyeBtn)
            if (airBtn != null) row.addView(airBtn)
            parent.addView(row)
        }

        val hasIntel = org.tucsoncommunity.kokoho.posture.DeviceTrustManager.hasIntelligenceAccess(activity)

        fun triggerMilitaryResyncAfterToggle(wasEnabled: Boolean) {
            val isEnabledNow = KokohoSignatures.isMapMilitaryEnabled(activity)
            if (isEnabledNow || wasEnabled) {
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.clearFlightTracksForFilterChange()
                val trendsWindowMs = org.tucsoncommunity.kokoho.posture.KokohoHubClient.activeMapTrendsWindowMs(activity)
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(activity, target = null, windowMs = trendsWindowMs) {
                    onFiltersChanged()
                }
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(activity, explicitWindowMs = trendsWindowMs) {
                    onFiltersChanged()
                }
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchStateSnapshot(activity) {
                    onFiltersChanged()
                }
            }
            onFiltersChanged()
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
                val isMilParent = node.id == "FED_MIL"
                val isMilChild = node.isMilitaryBranch && !isMilParent
                val isPmcBranch = node.id == "DOD_PMC"
                addFilterToggleRow(
                    parent = parent,
                    label = node.displayLabel(),
                    indentDp = indentDp,
                    isBold = depth == 0,
                    chevronView = chevron,
                    onLabelClick = toggleExpand,
                    showAlarmAndEye = true,
                    alarmDisabled = isPmcBranch,
                    isAlarmOn = {
                        when {
                            isMilParent -> KokohoSignatures.getMilitaryAlarmBranches(activity).isNotEmpty()
                            isMilChild -> !isPmcBranch && node.id in KokohoSignatures.getMilitaryAlarmBranches(activity)
                            else -> {
                                val enabled = KokohoSignatures.getEnabledAgencies(activity)
                                nodeAgencies.any { it in enabled }
                            }
                        }
                    },
                    isEyeOn = {
                        when {
                            isMilParent -> KokohoSignatures.getMilitaryEyeBranches(activity).isNotEmpty()
                            isMilChild -> node.id in KokohoSignatures.getMilitaryEyeBranches(activity)
                            else -> {
                                val vis = KokohoSignatures.getMapVisibleAgencies(activity)
                                nodeAgencies.any { it in vis }
                            }
                        }
                    },
                    isAirOn = if (supportsAircraft) {
                        {
                            when {
                                isMilParent -> KokohoSignatures.getMilitaryAirBranches(activity).isNotEmpty()
                                isMilChild -> node.id in KokohoSignatures.getMilitaryAirBranches(activity)
                                else -> {
                                    val air = KokohoSignatures.getEnabledAircraftAgencies(activity)
                                    nodeAgencies.any { it in air }
                                }
                            }
                        }
                    } else null,
                    onToggleAlarm = {
                        when {
                            isMilParent -> {
                                val turnOn = KokohoSignatures.getMilitaryAlarmBranches(activity).isEmpty()
                                KokohoSignatures.setAllMilitaryAlarm(activity, turnOn)
                                onFiltersChanged()
                            }
                            isMilChild -> {
                                if (!isPmcBranch) {
                                    val turnOn = node.id !in KokohoSignatures.getMilitaryAlarmBranches(activity)
                                    KokohoSignatures.setMilitaryBranchAlarm(activity, node.id, turnOn)
                                    onFiltersChanged()
                                }
                            }
                            else -> {
                                val enabled = KokohoSignatures.getEnabledAgencies(activity)
                                val turnOn = !nodeAgencies.any { it in enabled }
                                KokohoSignatures.setAgenciesEnabled(activity, nodeAgencies, turnOn)
                            }
                        }
                    },
                    onToggleEye = {
                        when {
                            isMilParent -> {
                                val wasEnabled = KokohoSignatures.isMapMilitaryEnabled(activity)
                                val turnOn = KokohoSignatures.getMilitaryEyeBranches(activity).isEmpty()
                                KokohoSignatures.setAllMilitaryEye(activity, turnOn)
                                triggerMilitaryResyncAfterToggle(wasEnabled)
                            }
                            isMilChild -> {
                                val wasEnabled = KokohoSignatures.isMapMilitaryEnabled(activity)
                                val turnOn = node.id !in KokohoSignatures.getMilitaryEyeBranches(activity)
                                KokohoSignatures.setMilitaryBranchEye(activity, node.id, turnOn)
                                triggerMilitaryResyncAfterToggle(wasEnabled)
                            }
                            else -> {
                                val vis = KokohoSignatures.getMapVisibleAgencies(activity)
                                val turnOn = !nodeAgencies.any { it in vis }
                                KokohoSignatures.setAgenciesMapVisible(activity, nodeAgencies, turnOn)
                            }
                        }
                    },
                    onToggleAir = if (supportsAircraft) {
                        {
                            when {
                                isMilParent -> {
                                    val wasEnabled = KokohoSignatures.isMapMilitaryEnabled(activity)
                                    val turnOn = KokohoSignatures.getMilitaryAirBranches(activity).isEmpty()
                                    KokohoSignatures.setAllMilitaryAir(activity, turnOn)
                                    triggerMilitaryResyncAfterToggle(wasEnabled)
                                }
                                isMilChild -> {
                                    val wasEnabled = KokohoSignatures.isMapMilitaryEnabled(activity)
                                    val turnOn = node.id !in KokohoSignatures.getMilitaryAirBranches(activity)
                                    KokohoSignatures.setMilitaryBranchAir(activity, node.id, turnOn)
                                    triggerMilitaryResyncAfterToggle(wasEnabled)
                                }
                                else -> {
                                    val air = KokohoSignatures.getEnabledAircraftAgencies(activity)
                                    val turnOn = !nodeAgencies.any { it in air }
                                    KokohoSignatures.setAircraftAgenciesEnabled(activity, nodeAgencies, turnOn)
                                }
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

        // ---- Global Caution Level Toggle + Configurable Observer Radius Slider ----
        val airDivider = View(activity).apply {
            setBackgroundColor(borderSubtle(activity))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 1)
            ).apply {
                topMargin = dp(activity, 8)
                bottomMargin = dp(activity, 10)
            }
        }
        filtersSubmenu.addView(airDivider)
        val airAlertCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 4), dp(activity, 2), dp(activity, 4), dp(activity, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun cautionName(level: org.tucsoncommunity.kokoho.util.Prefs.FlightCautionLevel): String =
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, level.label, level.esLabel)

        val cautionRow = LinearLayout(activity).apply {
            tag = "filters_caution_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(activity, surfaceCard(activity), borderSubtle(activity), 10)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 10)
            }
        }
        val cautionLabelTv = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Caution Level",
                "Nivel de Precaucion"
            )
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val curCautionInit = org.tucsoncommunity.kokoho.util.Prefs.cautionLevel(activity)
        val cautionPillTv = TextView(activity).apply {
            tag = "filters_caution_pill"
            text = cautionName(curCautionInit)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onAccentFill(activity))
            background = pillDrawable(activity, accentFill(activity), borderStrong(activity), radiusDp = 999)
            setPadding(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5))
        }
        cautionRow.addView(cautionLabelTv)
        cautionRow.addView(cautionPillTv)
        cautionRow.setOnClickListener {
            val nextLevel = org.tucsoncommunity.kokoho.util.Prefs.cycleCautionLevel(activity)
            cautionPillTv.text = cautionName(nextLevel)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.clearFlightTracksForFilterChange()
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(activity, urgent = true)
            val trendsWindowMs = org.tucsoncommunity.kokoho.posture.KokohoHubClient.activeMapTrendsWindowMs(activity)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchStateSnapshot(activity) {
                onFiltersChanged()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(activity, explicitWindowMs = trendsWindowMs) {
                onFiltersChanged()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(activity, target = null, windowMs = trendsWindowMs) {
                onFiltersChanged()
            }
            onFiltersChanged()
        }
        airAlertCard.addView(cautionRow)

        val useMetric = org.tucsoncommunity.kokoho.posture.KokohoLocale.isMetric(activity)
        fun formatAirAlertMiles(miles: Float): String = if (useMetric) {
            val km = miles * 1.609344f
            if (km < 10f) String.format(java.util.Locale.US, "%.1f km", km)
            else "${kotlin.math.round(km).toInt()} km"
        } else {
            val roundedHalf = kotlin.math.round(miles * 2f) / 2f
            if (kotlin.math.abs(roundedHalf - kotlin.math.round(roundedHalf)) < 0.01f) {
                "${kotlin.math.round(roundedHalf).toInt()} mi"
            } else {
                String.format(java.util.Locale.US, "%.1f mi", roundedHalf)
            }
        }
        val currentAirMiles = org.tucsoncommunity.kokoho.util.Prefs.cautionRadiusMilesFloat(activity)
        val airHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val airIcon = ImageView(activity).apply {
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CAUTION, strokeColor = accentText(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18)).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val airTitle = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Alert Radius",
                "Radio de alerta"
            )
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val snapMiles = org.tucsoncommunity.kokoho.util.Prefs.ALERT_RADIUS_SNAP_MILES
        val initialSnapIdx = org.tucsoncommunity.kokoho.util.Prefs.nearestAlertRadiusSnapIndex(currentAirMiles)
        val airValueBadge = TextView(activity).apply {
            text = formatAirAlertMiles(snapMiles[initialSnapIdx])
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accentText(activity))
        }
        airHeaderRow.addView(airIcon)
        airHeaderRow.addView(airTitle)
        airHeaderRow.addView(airValueBadge)
        airAlertCard.addView(airHeaderRow)

        val airSeek = SeekBar(activity).apply {
            max = snapMiles.lastIndex
            progress = initialSnapIdx.coerceIn(0, snapMiles.lastIndex)
            progressTintList = ColorStateList.valueOf(accentFill(activity))
            thumbTintList = ColorStateList.valueOf(accentFill(activity))
            progressBackgroundTintList = ColorStateList.valueOf(borderSubtle(activity))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 6)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val miles = snapMiles[p.coerceIn(0, snapMiles.lastIndex)]
                    airValueBadge.text = formatAirAlertMiles(miles)
                    if (fromUser) {
                        org.tucsoncommunity.kokoho.util.Prefs.setAircraftAlertMilesFloat(activity, miles)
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
        val airMinTv = TextView(activity).apply {
            text = formatAirAlertMiles(snapMiles.first())
            textSize = 11f
            setTextColor(inkMuted(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMid1Tv = TextView(activity).apply {
            text = formatAirAlertMiles(3.0f)
            textSize = 11f
            setTextColor(inkMuted(activity))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMid2Tv = TextView(activity).apply {
            text = formatAirAlertMiles(10.0f)
            textSize = 11f
            setTextColor(inkMuted(activity))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMaxTv = TextView(activity).apply {
            text = formatAirAlertMiles(snapMiles.last())
            textSize = 11f
            setTextColor(inkMuted(activity))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        airScaleRow.addView(airMinTv)
        airScaleRow.addView(airMid1Tv)
        airScaleRow.addView(airMid2Tv)
        airScaleRow.addView(airMaxTv)
        airAlertCard.addView(airScaleRow)
        filtersSubmenu.addView(airAlertCard)
        themeRestyleHooks += {
            airDivider.setBackgroundColor(borderSubtle(activity))
            airIcon.setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CAUTION, strokeColor = accentText(activity)))
            airTitle.setTextColor(inkPrimary(activity))
            airValueBadge.setTextColor(accentText(activity))
            airSeek.progressTintList = ColorStateList.valueOf(accentFill(activity))
            airSeek.thumbTintList = ColorStateList.valueOf(accentFill(activity))
            airSeek.progressBackgroundTintList = ColorStateList.valueOf(borderSubtle(activity))
            airMinTv.setTextColor(inkMuted(activity))
            airMid1Tv.setTextColor(inkMuted(activity))
            airMid2Tv.setTextColor(inkMuted(activity))
            airMaxTv.setTextColor(inkMuted(activity))
        }

        filtersHeader.setOnClickListener {
            val expand = filtersSubmenu.visibility != View.VISIBLE
            filtersSubmenu.visibility = if (expand) View.VISIBLE else View.GONE
            filtersChevron.text = if (expand) "▾" else "▸"
        }
        body.addView(filtersHeader)
        body.addView(filtersSubmenu)

        // ---- Optional OTA Update banner in root menu (zero Utilities submenu) ----
        UpdateChecker.availableUpdate?.let { rel ->
            val updateCard = buildMenuSectionButton(VectorIconKind.BACK_SYNC, "Update App (v${rel.version})", null).apply {
                setOnClickListener {
                    dialog.dismiss()
                    UpdateChecker.installNow(activity, rel)
                }
            }
            body.addView(updateCard)
        }

        // ---- Entry 2: AUTHORIZE WEB SESSION (Unified build supports both invite enrollment & browser QR grants) ----
        val webAuthHeader = buildMenuSectionButton(VectorIconKind.QR_SCAN, "Authorize Web Session", null).apply {
            setOnClickListener {
                dialog.dismiss()
                WebAuthQrDialog.openScannerOrRequestPermission(activity)
            }
        }
        body.addView(webAuthHeader)

        // ---- Entry 3b: BACK-SYNC (available to both seated and unseated users even when live sharing is OFF) ----
        val backSyncHeader = buildMenuSectionButton(VectorIconKind.BACK_SYNC, "Back-sync", null).apply {
            tag = "nav_menu_back_sync"
            setOnClickListener {
                dialog.dismiss()
                showBackSyncModal(activity)
            }
        }
        body.addView(backSyncHeader)

        // ---- Entry 4: SETTINGS ----
        val settingsHeader = buildMenuSectionButton(VectorIconKind.GEAR_SETTINGS, "Settings", null).apply {
            setOnClickListener {
                dialog.dismiss()
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            }
        }
        body.addView(settingsHeader)

        // ---- Entry 5: BUG REPORT ----
        val bugReportHeader = buildMenuSectionButton(VectorIconKind.BUG_REPORT, "Bug Report", null).apply {
            setOnClickListener {
                dialog.dismiss()
                KokohoReportWizard.openGenericBugReportModal(activity)
            }
        }
        body.addView(bugReportHeader)
        themeRestyleHooks.forEach { it.invoke() }

        org.tucsoncommunity.kokoho.posture.KokohoLocale.translateViewTree(activity, outer)
        dialog.setContentView(outer, ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    /**
     * Minimal localized Back-sync modal (`30m | 1h | 3h | 6h`) for seated users,
     * allowing manual upload of recent local detections even when live sharing is OFF.
     */
    fun showBackSyncModal(activity: AppCompatActivity) {
        val T: (String, String) -> String = { en, es ->
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, en, es)
        }
        showModal(
            activity = activity,
            title = T("Back-sync", "Sincronizar historial"),
            subtitle = T(
                "Share recent local detections from this device",
                "Compartir detecciones locales recientes de este dispositivo"
            )
        ) { body, dismiss ->
            body.tag = "back_sync_modal_body"
            val buttonsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                tag = "back_sync_windows_row"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(activity, 12)
                }
            }

            val statusTv = TextView(activity).apply {
                text = ""
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkPrimary(activity))
                tag = "back_sync_status_text"
                visibility = View.GONE
                setPadding(0, dp(activity, 2), 0, dp(activity, 8))
            }

            val windowButtons = ArrayList<TextView>()
            val windows = listOf(
                "30m" to (30L * 60_000L),
                "1h" to (60L * 60_000L),
                "3h" to (3L * 60L * 60_000L),
                "6h" to (6L * 60L * 60_000L)
            )
            for ((idx, pair) in windows.withIndex()) {
                val (label, windowMs) = pair
                val btn = TextView(activity).apply {
                    text = label
                    tag = "back_sync_btn_$label"
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(inkPrimary(activity))
                    background = cardDrawable(activity, surfaceElevated(activity), borderStrong(activity), 10)
                    setPadding(dp(activity, 8), dp(activity, 10), dp(activity, 8), dp(activity, 10))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 6)
                    }
                    setOnClickListener {
                        windowButtons.forEach { b ->
                            b.isEnabled = false
                            b.alpha = 0.55f
                        }
                        statusTv.visibility = View.VISIBLE
                        statusTv.setTextColor(inkSecondary(activity))
                        statusTv.text = T("Uploading...", "Subiendo...")
                        org.tucsoncommunity.kokoho.posture.KokohoHubClient.backSyncRecentObservations(
                            context = activity,
                            windowMs = windowMs
                        ) { result ->
                            if (activity.isFinishing || activity.isDestroyed) return@backSyncRecentObservations
                            windowButtons.forEach { b ->
                                b.isEnabled = true
                                b.alpha = 1.0f
                            }
                            statusTv.setTextColor(inkPrimary(activity))
                            statusTv.text = if (result.totalCandidates == 0) {
                                T("Uploaded 0, already shared 0", "Subidos 0, ya compartidos 0")
                            } else if (result.failed > 0) {
                                T(
                                    "Uploaded ${result.uploaded}, already shared ${result.alreadyShared}, failed ${result.failed}",
                                    "Subidos ${result.uploaded}, ya compartidos ${result.alreadyShared}, fallidos ${result.failed}"
                                )
                            } else {
                                T(
                                    "Uploaded ${result.uploaded}, already shared ${result.alreadyShared}",
                                    "Subidos ${result.uploaded}, ya compartidos ${result.alreadyShared}"
                                )
                            }
                        }
                    }
                }
                windowButtons += btn
                buttonsRow.addView(btn)
            }

            body.addView(buttonsRow)
            body.addView(statusTv)
            val closeAction = TextView(activity).apply {
                text = T("Close", "Cerrar")
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(inkSecondary(activity))
                background = cardDrawable(activity, surfaceCard(activity), borderSubtle(activity), 10)
                setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                setOnClickListener { dismiss() }
            }
            body.addView(closeAction, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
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
        val decodedBitmaps = photoDataUrls.mapNotNull { decodeDataUrlBitmap(it, context = context) }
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
            setImageDrawable(VectorIconDrawable(context, VectorIconKind.CLOSE_X, strokeColor = INK_PRIMARY))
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

    fun decodeDataUrlBitmap(dataUrl: String?, maxSidePx: Int = 2048, context: Context? = null): Bitmap? {
        val effectiveContext = context ?: org.tucsoncommunity.kokoho.KokohoApp.appContext
        val resolved = if (effectiveContext != null) {
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.resolveWitnessPhotoDataUrl(effectiveContext, dataUrl)
        } else {
            dataUrl
        }
        if (resolved.isNullOrBlank()) return null
        return runCatching {
            val b64 = resolved.substringAfter("base64,", resolved)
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
        AIRCRAFT_ALL,
        CAUTION,
        WIFI_SIGNAL,
        TOOLBOX,
        GEAR_SETTINGS,
        BUG_REPORT,
        QR_SCAN,
        BACK_SYNC,
        MAP_VECTOR,
        MAP_SATELLITE,
        THUMB_UP,
        THUMB_DOWN
    }

    /**
     * Single unified `(thumbs-up / thumbs-down)` rounded pill button placed next to unconfirmed
     * Affiliation labels. Opens the Suspicion Survey modal without pre-selecting either polarity.
     */
    fun buildThumbsSurveyBubbleButton(
        context: Context,
        hasSavedFeedback: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val iconTint = if (hasSavedFeedback) accentText(context) else inkPrimary(context)
        val fill = if (hasSavedFeedback) accentCardBg(context) else surfaceElevated(context)
        val stroke = if (hasSavedFeedback) accentFill(context) else borderStrong(context)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            contentDescription = "Rate suspicion"
            background = pillDrawable(context, fill, stroke, radiusDp = 999, strokeDp = 1)
            setPadding(dp(context, 10), dp(context, 5), dp(context, 10), dp(context, 5))
            addView(ImageView(context).apply {
                setImageDrawable(VectorIconDrawable(context, VectorIconKind.THUMB_UP, strokeColor = iconTint))
                layoutParams = LinearLayout.LayoutParams(dp(context, 15), dp(context, 15))
            })
            addView(TextView(context).apply {
                text = " / "
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(inkMuted(context))
            })
            addView(ImageView(context).apply {
                setImageDrawable(VectorIconDrawable(context, VectorIconKind.THUMB_DOWN, strokeColor = iconTint))
                layoutParams = LinearLayout.LayoutParams(dp(context, 15), dp(context, 15))
            })
            setOnClickListener { onClick() }
        }
    }

    class VectorIconDrawable(
        context: Context,
        private val kind: VectorIconKind,
        private val strokeColor: Int = inkPrimary(context)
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
                    fun drawPlane(px: Float, py: Float, pw: Float, ph: Float) {
                        val pcx = px + pw * 0.5f
                        val p = Path().apply {
                            moveTo(pcx, py + ph * 0.14f)
                            lineTo(pcx + pw * 0.08f, py + ph * 0.40f)
                            lineTo(px + pw * 0.84f, py + ph * 0.56f)
                            lineTo(px + pw * 0.84f, py + ph * 0.64f)
                            lineTo(pcx + pw * 0.08f, py + ph * 0.55f)
                            lineTo(pcx + pw * 0.07f, py + ph * 0.74f)
                            lineTo(pcx + pw * 0.22f, py + ph * 0.82f)
                            lineTo(pcx + pw * 0.22f, py + ph * 0.87f)
                            lineTo(pcx, py + ph * 0.82f)
                            lineTo(pcx - pw * 0.22f, py + ph * 0.87f)
                            lineTo(pcx - pw * 0.22f, py + ph * 0.82f)
                            lineTo(pcx - pw * 0.07f, py + ph * 0.74f)
                            lineTo(pcx - pw * 0.08f, py + ph * 0.55f)
                            lineTo(px + pw * 0.16f, py + ph * 0.64f)
                            lineTo(px + pw * 0.16f, py + ph * 0.56f)
                            lineTo(pcx - pw * 0.08f, py + ph * 0.40f)
                            close()
                        }
                        canvas.drawPath(p, fillPaint)
                    }
                    drawPlane(l, t, w, h)
                }
                VectorIconKind.CAUTION -> {
                    val p = Path().apply {
                        moveTo(cx, t + h * 0.14f)
                        lineTo(l + w * 0.88f, t + h * 0.84f)
                        lineTo(l + w * 0.12f, t + h * 0.84f)
                        close()
                    }
                    canvas.drawPath(p, paint)
                    canvas.drawLine(cx, t + h * 0.40f, cx, t + h * 0.62f, paint)
                    canvas.drawCircle(cx, t + h * 0.73f, (w * 0.055f).coerceAtLeast(1.4f), fillPaint)
                }
                VectorIconKind.AIRCRAFT_ALL -> {
                    // 4 quarter-sized airplane silhouettes arranged 2x2 inside the same icon bounds ("All Aircraft")
                    val qw = w * 0.48f
                    val qh = h * 0.48f
                    val offsets = arrayOf(
                        0.02f to 0.02f,
                        0.50f to 0.02f,
                        0.02f to 0.50f,
                        0.50f to 0.50f
                    )
                    for ((ox, oy) in offsets) {
                        val px = l + w * ox
                        val py = t + h * oy
                        val pcx = px + qw * 0.5f
                        val p = Path().apply {
                            moveTo(pcx, py + qh * 0.10f)
                            lineTo(pcx + qw * 0.10f, py + qh * 0.39f)
                            lineTo(px + qw * 0.88f, py + qh * 0.56f)
                            lineTo(px + qw * 0.88f, py + qh * 0.66f)
                            lineTo(pcx + qw * 0.10f, py + qh * 0.56f)
                            lineTo(pcx + qw * 0.09f, py + qh * 0.76f)
                            lineTo(pcx + qw * 0.25f, py + qh * 0.85f)
                            lineTo(pcx + qw * 0.25f, py + qh * 0.91f)
                            lineTo(pcx, py + qh * 0.85f)
                            lineTo(pcx - qw * 0.25f, py + qh * 0.91f)
                            lineTo(pcx - qw * 0.25f, py + qh * 0.85f)
                            lineTo(pcx - qw * 0.09f, py + qh * 0.76f)
                            lineTo(pcx - qw * 0.10f, py + qh * 0.56f)
                            lineTo(px + qw * 0.12f, py + qh * 0.66f)
                            lineTo(px + qw * 0.12f, py + qh * 0.56f)
                            lineTo(pcx - qw * 0.10f, py + qh * 0.39f)
                            close()
                        }
                        canvas.drawPath(p, fillPaint)
                    }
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
                VectorIconKind.BACK_SYNC -> {
                    // Upward upload arrow inside a clock-arc representing historical back-sync
                    canvas.drawArc(RectF(l + w * 0.16f, t + h * 0.18f, l + w * 0.84f, t + h * 0.86f), -35f, 250f, false, paint)
                    canvas.drawLine(cx, t + h * 0.74f, cx, t + h * 0.28f, paint)
                    canvas.drawLine(cx, t + h * 0.28f, cx - w * 0.16f, t + h * 0.44f, paint)
                    canvas.drawLine(cx, t + h * 0.28f, cx + w * 0.16f, t + h * 0.44f, paint)
                }
                VectorIconKind.MAP_VECTOR,
                VectorIconKind.MAP_SATELLITE -> {
                    val x0 = l + w * 0.10f
                    val x1 = l + w * 0.36f
                    val x2 = l + w * 0.64f
                    val x3 = l + w * 0.90f
                    val yTopLow = t + h * 0.27f
                    val yTopHigh = t + h * 0.15f
                    val yBotLow = t + h * 0.85f
                    val yBotHigh = t + h * 0.73f

                    if (kind == VectorIconKind.MAP_SATELLITE) {
                        val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = strokeColor
                            style = Paint.Style.FILL
                        }
                        shadePaint.alpha = 88
                        canvas.drawPath(Path().apply {
                            moveTo(x0, yTopLow); lineTo(x1, yTopHigh); lineTo(x1, yBotHigh); lineTo(x0, yBotLow); close()
                        }, shadePaint)
                        shadePaint.alpha = 42
                        canvas.drawPath(Path().apply {
                            moveTo(x1, yTopHigh); lineTo(x2, yTopLow); lineTo(x2, yBotLow); lineTo(x1, yBotHigh); close()
                        }, shadePaint)
                        shadePaint.alpha = 110
                        canvas.drawPath(Path().apply {
                            moveTo(x2, yTopLow); lineTo(x3, yTopHigh); lineTo(x3, yBotHigh); lineTo(x2, yBotLow); close()
                        }, shadePaint)
                        val swathPaint = Paint(paint).apply { strokeWidth = 1.4f * density }
                        canvas.drawPath(Path().apply {
                            moveTo(x0, t + h * 0.57f)
                            lineTo(x1, t + h * 0.45f)
                            lineTo(x2, t + h * 0.57f)
                            lineTo(x3, t + h * 0.45f)
                        }, swathPaint)
                        canvas.drawCircle(l + w * 0.77f, t + h * 0.35f, w * 0.055f, fillPaint)
                    }

                    val outline = Path().apply {
                        moveTo(x0, yTopLow)
                        lineTo(x1, yTopHigh)
                        lineTo(x2, yTopLow)
                        lineTo(x3, yTopHigh)
                        lineTo(x3, yBotHigh)
                        lineTo(x2, yBotLow)
                        lineTo(x1, yBotHigh)
                        lineTo(x0, yBotLow)
                        close()
                    }
                    canvas.drawPath(outline, paint)
                    canvas.drawLine(x1, yTopHigh, x1, yBotHigh, paint)
                    canvas.drawLine(x2, yTopLow, x2, yBotLow, paint)
                }
                VectorIconKind.THUMB_UP -> {
                    val thin = Paint(paint).apply { strokeWidth = 1.9f * density }
                    canvas.drawRoundRect(RectF(l + w * 0.16f, t + h * 0.44f, l + w * 0.34f, t + h * 0.82f), 2f * density, 2f * density, thin)
                    val p = Path().apply {
                        moveTo(l + w * 0.34f, t + h * 0.46f)
                        lineTo(l + w * 0.52f, t + h * 0.18f)
                        quadTo(l + w * 0.62f, t + h * 0.18f, l + w * 0.60f, t + h * 0.38f)
                        lineTo(l + w * 0.82f, t + h * 0.38f)
                        quadTo(l + w * 0.88f, t + h * 0.56f, l + w * 0.78f, t + h * 0.82f)
                        lineTo(l + w * 0.34f, t + h * 0.82f)
                        close()
                    }
                    canvas.drawPath(p, thin)
                }
                VectorIconKind.THUMB_DOWN -> {
                    val thin = Paint(paint).apply { strokeWidth = 1.9f * density }
                    canvas.drawRoundRect(RectF(l + w * 0.16f, t + h * 0.18f, l + w * 0.34f, t + h * 0.56f), 2f * density, 2f * density, thin)
                    val p = Path().apply {
                        moveTo(l + w * 0.34f, t + h * 0.54f)
                        lineTo(l + w * 0.52f, t + h * 0.82f)
                        quadTo(l + w * 0.62f, t + h * 0.82f, l + w * 0.60f, t + h * 0.62f)
                        lineTo(l + w * 0.82f, t + h * 0.62f)
                        quadTo(l + w * 0.88f, t + h * 0.44f, l + w * 0.78f, t + h * 0.18f)
                        lineTo(l + w * 0.34f, t + h * 0.18f)
                        close()
                    }
                    canvas.drawPath(p, thin)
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
            background = cardDrawable(activity, surfaceBg(activity), borderStrong(activity), 18)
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
            setTextColor(inkPrimary(activity))
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(activity).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(inkSecondary(activity))
            })
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close"
            background = pillDrawable(activity, surfaceElevated(activity), borderSubtle(activity))
            setImageDrawable(VectorIconDrawable(activity, VectorIconKind.CLOSE_X, strokeColor = inkPrimary(activity)))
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
        background = cardDrawable(ctx, surfaceCard(ctx), borderSubtle(ctx), 12)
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
            setTextColor(inkPrimary(ctx))
        })
        if (!subtitle.isNullOrBlank()) {
            addView(TextView(ctx).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(inkSecondary(ctx))
                setPadding(0, dp(ctx, 2), 0, 0)
            })
        }
        setOnClickListener { onClick() }
    }
}
