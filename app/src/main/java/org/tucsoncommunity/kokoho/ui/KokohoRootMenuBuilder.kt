package org.tucsoncommunity.kokoho.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.settings.SettingsActivity
import org.tucsoncommunity.kokoho.util.Prefs
import org.tucsoncommunity.kokoho.util.UpdateChecker
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Single-source builder for Kokoho's Root Navigation Menu and Filters subtree.
 *
 * Shared by:
 *  - Portrait Sandwich Menu modal ([KokohoJourneyUi.showRootSandwichMenu])
 *  - Landscape Left Side Pane inline collapsible `Menu` submenu ([org.tucsoncommunity.kokoho.posture.KokohoLandscapeRail])
 *
 * Keeping entry definitions and filter controls in one module prevents portrait and
 * landscape navigation menus from drifting.
 */
object KokohoRootMenuBuilder {

    const val ENTRY_FILTERS = "filters"
    const val ENTRY_UPDATE_APP = "update_app"
    const val ENTRY_WEB_AUTH = "web_auth"
    const val ENTRY_BACK_SYNC = "back_sync"
    const val ENTRY_SETTINGS = "settings"
    const val ENTRY_GUIDE = "guide"
    const val ENTRY_BUG_REPORT = "bug_report"

    data class RootMenuEntry(
        val id: String,
        val iconKind: KokohoJourneyUi.VectorIconKind,
        val label: String,
        val tag: String? = null,
        val isFiltersGroup: Boolean = false,
        val onClick: () -> Unit
    )

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    /**
     * Single-source list of top-level Root Menu entries in canonical display order.
     *
     * When [onOpenFilters] is provided (e.g. portrait sandwich dialog expands filters inline),
     * tapping the `Filters` entry invokes it; otherwise tapping `Filters` opens the shared
     * [showFiltersModal] dialog so narrow landscape rails never clip filter toggles.
     */
    fun buildRootMenuEntries(
        activity: AppCompatActivity,
        onFiltersChanged: () -> Unit,
        onBeforeNavigate: (() -> Unit)? = null,
        onOpenFilters: (() -> Unit)? = null
    ): List<RootMenuEntry> {
        val entries = ArrayList<RootMenuEntry>(6)
        entries += RootMenuEntry(
            id = ENTRY_FILTERS,
            iconKind = KokohoJourneyUi.VectorIconKind.FILTER_FUNNEL,
            label = "Filters",
            tag = "nav_menu_filters",
            isFiltersGroup = true,
            onClick = {
                if (onOpenFilters != null) {
                    onOpenFilters()
                } else {
                    onBeforeNavigate?.invoke()
                    showFiltersModal(activity, onFiltersChanged)
                }
            }
        )

        UpdateChecker.availableUpdate?.let { rel ->
            entries += RootMenuEntry(
                id = ENTRY_UPDATE_APP,
                iconKind = KokohoJourneyUi.VectorIconKind.BACK_SYNC,
                label = "Update App (v${rel.version})",
                tag = "nav_menu_update_app",
                onClick = {
                    onBeforeNavigate?.invoke()
                    UpdateChecker.installNow(activity, rel)
                }
            )
        }

        entries += RootMenuEntry(
            id = ENTRY_WEB_AUTH,
            iconKind = KokohoJourneyUi.VectorIconKind.QR_SCAN,
            label = "Authorize Web Session",
            tag = "nav_menu_web_auth",
            onClick = {
                onBeforeNavigate?.invoke()
                WebAuthQrDialog.openScannerOrRequestPermission(activity)
            }
        )

        entries += RootMenuEntry(
            id = ENTRY_BACK_SYNC,
            iconKind = KokohoJourneyUi.VectorIconKind.BACK_SYNC,
            label = "Back-sync",
            tag = "nav_menu_back_sync",
            onClick = {
                onBeforeNavigate?.invoke()
                KokohoJourneyUi.showBackSyncModal(activity)
            }
        )

        entries += RootMenuEntry(
            id = ENTRY_SETTINGS,
            iconKind = KokohoJourneyUi.VectorIconKind.GEAR_SETTINGS,
            label = "Settings",
            tag = "nav_menu_settings",
            onClick = {
                onBeforeNavigate?.invoke()
                activity.startActivity(Intent(activity, SettingsActivity::class.java))
            }
        )

        entries += RootMenuEntry(
            id = ENTRY_GUIDE,
            iconKind = KokohoJourneyUi.VectorIconKind.GUIDE_BOOK,
            label = "Guide",
            tag = "nav_menu_guide",
            onClick = {
                onBeforeNavigate?.invoke()
                DeviceTrustManager.openAuthenticatedWebPage(activity, "/guide")
            }
        )

        entries += RootMenuEntry(
            id = ENTRY_BUG_REPORT,
            iconKind = KokohoJourneyUi.VectorIconKind.BUG_REPORT,
            label = "Bug Report",
            tag = "nav_menu_bug_report",
            onClick = {
                onBeforeNavigate?.invoke()
                KokohoReportWizard.openGenericBugReportModal(activity)
            }
        )
        return entries
    }

    /**
     * Opens the Root Sandwich Menu modal populated strictly from [buildRootMenuEntries]
     * with an inline expandable `Filters` subtree.
     */
    fun showRootSandwichMenu(
        activity: AppCompatActivity,
        onFiltersChanged: () -> Unit
    ): Dialog {
        val dm = activity.resources.displayMetrics
        val menuWidthPx = (dm.widthPixels * 0.90f).toInt()
        val maxScrollHeightPx = (dm.heightPixels * 0.72f).toInt()
        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val themeRestyleHooks = ArrayList<() -> Unit>()
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = menuWidthPx
            layoutParams = ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.surfaceBg(activity),
                KokohoJourneyUi.borderStrong(activity),
                18
            )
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
            KokohoJourneyUi.applyThemedBrandIcon(activity, this, radiusDp = 7, padDp = 4)
        }
        val menuTitle = TextView(activity).apply {
            text = "KOKOHO MENU"
            textSize = 16f
            letterSpacing = 0.06f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close menu"
            background = KokohoJourneyUi.pillDrawable(
                activity,
                KokohoJourneyUi.surfaceElevated(activity),
                KokohoJourneyUi.borderSubtle(activity)
            )
            setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    KokohoJourneyUi.VectorIconKind.CLOSE_X,
                    strokeColor = KokohoJourneyUi.inkPrimary(activity)
                )
            )
            layoutParams = LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 38))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(menuLogo)
        headerRow.addView(menuTitle)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)
        themeRestyleHooks += {
            KokohoJourneyUi.applyThemedBrandIcon(activity, menuLogo, radiusDp = 7, padDp = 4)
            closeBtn.background = KokohoJourneyUi.pillDrawable(
                activity,
                KokohoJourneyUi.surfaceElevated(activity),
                KokohoJourneyUi.borderSubtle(activity)
            )
            closeBtn.setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    KokohoJourneyUi.VectorIconKind.CLOSE_X,
                    strokeColor = KokohoJourneyUi.inkPrimary(activity)
                )
            )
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
            iconKind: KokohoJourneyUi.VectorIconKind,
            titleText: String,
            chevronView: TextView?
        ): LinearLayout {
            val icon = ImageView(activity).apply {
                setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        activity,
                        iconKind,
                        strokeColor = KokohoJourneyUi.inkPrimary(activity)
                    )
                )
                layoutParams = LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22)).apply {
                    marginEnd = dp(activity, 12)
                }
            }
            val label = TextView(activity).apply {
                text = titleText
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = KokohoJourneyUi.cardDrawable(
                    activity,
                    KokohoJourneyUi.surfaceCard(activity),
                    KokohoJourneyUi.borderSubtle(activity),
                    14
                )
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
                card.background = KokohoJourneyUi.cardDrawable(
                    activity,
                    KokohoJourneyUi.surfaceCard(activity),
                    KokohoJourneyUi.borderSubtle(activity),
                    14
                )
                icon.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        activity,
                        iconKind,
                        strokeColor = KokohoJourneyUi.inkPrimary(activity)
                    )
                )
                label.setTextColor(KokohoJourneyUi.inkPrimary(activity))
                chevronView?.setTextColor(KokohoJourneyUi.accentText(activity))
            }
            return card
        }

        val filtersChevron = TextView(activity).apply {
            text = "▸"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
        }
        val filtersSubmenu = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.submenuBg(activity),
                KokohoJourneyUi.borderSubtle(activity),
                12
            )
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 10)
            }
        }
        populateFiltersSubmenu(activity, filtersSubmenu, onFiltersChanged, themeRestyleHooks)

        val entries = buildRootMenuEntries(
            activity = activity,
            onFiltersChanged = onFiltersChanged,
            onBeforeNavigate = { dialog.dismiss() },
            onOpenFilters = {
                val expand = filtersSubmenu.visibility != View.VISIBLE
                filtersSubmenu.visibility = if (expand) View.VISIBLE else View.GONE
                filtersChevron.text = if (expand) "▾" else "▸"
            }
        )

        for (entry in entries) {
            val chevron = if (entry.isFiltersGroup) filtersChevron else null
            val card = buildMenuSectionButton(entry.iconKind, entry.label, chevron).apply {
                if (!entry.tag.isNullOrBlank()) tag = entry.tag
                setOnClickListener { entry.onClick() }
            }
            body.addView(card)
            if (entry.isFiltersGroup) {
                body.addView(filtersSubmenu)
            }
        }

        themeRestyleHooks.forEach { it.invoke() }

        KokohoLocale.translateViewTree(activity, outer)
        dialog.setContentView(outer, ViewGroup.LayoutParams(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(menuWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    /**
     * Opens the Filters dialog directly (used by the compact landscape left navigation rail
     * so all Alert/Map/Aircraft toggles, org tree, Caution Level, and Alert Radius slider
     * remain spacious and unobstructed).
     */
    fun showFiltersModal(
        activity: AppCompatActivity,
        onFiltersChanged: () -> Unit
    ): Dialog {
        val dm = activity.resources.displayMetrics
        val modalWidthPx = (dm.widthPixels * if (dm.widthPixels > dm.heightPixels) 0.72f else 0.90f).toInt()
        val maxScrollHeightPx = (dm.heightPixels * 0.76f).toInt()
        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val themeRestyleHooks = ArrayList<() -> Unit>()

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = modalWidthPx
            layoutParams = ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.surfaceBg(activity),
                KokohoJourneyUi.borderStrong(activity),
                18
            )
            setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 14))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), 0, 0, dp(activity, 8))
        }
        val titleTv = TextView(activity).apply {
            text = KokohoLocale.t(activity, "Filters", "Filtros")
            textSize = 16.5f
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close filters"
            background = KokohoJourneyUi.pillDrawable(
                activity,
                KokohoJourneyUi.surfaceElevated(activity),
                KokohoJourneyUi.borderSubtle(activity)
            )
            setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    KokohoJourneyUi.VectorIconKind.CLOSE_X,
                    strokeColor = KokohoJourneyUi.inkPrimary(activity)
                )
            )
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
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
        val filtersContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.submenuBg(activity),
                KokohoJourneyUi.borderSubtle(activity),
                12
            )
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        }
        populateFiltersSubmenu(activity, filtersContainer, onFiltersChanged, themeRestyleHooks)
        themeRestyleHooks.forEach { it.invoke() }
        scroll.addView(filtersContainer)
        outer.addView(scroll)

        KokohoLocale.translateViewTree(activity, outer)
        dialog.setContentView(outer, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    /**
     * Populates a container with the full single-source Filters tree (org units, Locations,
     * Caution Level toggle, and Alert Radius slider).
     */
    fun populateFiltersSubmenu(
        activity: AppCompatActivity,
        filtersSubmenu: LinearLayout,
        onFiltersChanged: () -> Unit,
        themeRestyleHooks: MutableList<() -> Unit>
    ) {
        val legendRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 8))
        }
        val legendText = TextView(activity).apply {
            text = "Category"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkMuted(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val legendRight = TextView(activity).apply {
            text = "Alert  ·  Map"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
        }
        legendRow.addView(legendText)
        legendRow.addView(legendRight)
        filtersSubmenu.addView(legendRow)
        themeRestyleHooks += {
            filtersSubmenu.background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.submenuBg(activity),
                KokohoJourneyUi.borderSubtle(activity),
                12
            )
            legendText.setTextColor(KokohoJourneyUi.inkMuted(activity))
            legendRight.setTextColor(KokohoJourneyUi.accentText(activity))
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
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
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

            fun styleFilterBtn(btn: ImageButton, kind: KokohoJourneyUi.VectorIconKind, active: Boolean, desc: String) {
                val darkNow = KokohoJourneyUi.isDarkUi(activity)
                btn.contentDescription = desc
                btn.background = KokohoJourneyUi.pillDrawable(
                    activity,
                    if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceElevated(activity),
                    if (active) (if (darkNow) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()) else KokohoJourneyUi.borderSubtle(activity),
                    radiusDp = 10
                )
                btn.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        activity,
                        kind,
                        strokeColor = if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkMuted(activity)
                    )
                )
            }

            val syncRow = {
                tv.setTextColor(KokohoJourneyUi.inkPrimary(activity))
                chevronView?.setTextColor(KokohoJourneyUi.accentText(activity))
                if (alarmBtn != null) {
                    val aOn = !alarmDisabled && isAlarmOn()
                    styleFilterBtn(
                        alarmBtn,
                        KokohoJourneyUi.VectorIconKind.BELL_ALARM,
                        aOn,
                        if (alarmDisabled) "$label monitor alert disabled" else "$label monitor alert ${if (aOn) "on" else "off"}"
                    )
                    alarmBtn.isEnabled = !alarmDisabled
                    alarmBtn.alpha = if (alarmDisabled) 0.28f else 1.0f
                }
                if (eyeBtn != null) {
                    val eOn = isEyeOn()
                    styleFilterBtn(eyeBtn, KokohoJourneyUi.VectorIconKind.EYE_VISIBILITY, eOn, "$label map visibility ${if (eOn) "on" else "off"}")
                }
                if (airBtn != null && isAirOn != null) {
                    val airActive = isAirOn()
                    styleFilterBtn(airBtn, KokohoJourneyUi.VectorIconKind.AIRCRAFT, airActive, "$label aircraft ${if (airActive) "on" else "off"}")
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

        val hasIntel = DeviceTrustManager.hasIntelligenceAccess(activity)

        fun triggerMilitaryResyncAfterToggle(wasEnabled: Boolean) {
            val isEnabledNow = KokohoSignatures.isMapMilitaryEnabled(activity)
            if (isEnabledNow || wasEnabled) {
                KokohoHubClient.clearFlightTracksForFilterChange()
                val trendsWindowMs = KokohoHubClient.activeMapTrendsWindowMs(activity)
                KokohoHubClient.fetchFlightTracks(activity, target = null, windowMs = trendsWindowMs) {
                    onFiltersChanged()
                }
                KokohoHubClient.syncHistoricalEntities(activity, explicitWindowMs = trendsWindowMs) {
                    onFiltersChanged()
                }
                KokohoHubClient.fetchStateSnapshot(activity) {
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
                        setTextColor(KokohoJourneyUi.HIGHLIGHT_AMBER)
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

        val airDivider = View(activity).apply {
            setBackgroundColor(KokohoJourneyUi.borderSubtle(activity))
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

        fun cautionName(level: Prefs.FlightCautionLevel): String =
            KokohoLocale.t(activity, level.label, level.esLabel)

        val cautionRow = LinearLayout(activity).apply {
            tag = "filters_caution_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.surfaceCard(activity),
                KokohoJourneyUi.borderSubtle(activity),
                10
            )
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(activity, 10)
            }
        }
        val cautionLabelTv = TextView(activity).apply {
            text = KokohoLocale.t(activity, "Caution Level", "Nivel de Precaucion")
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val curCautionInit = Prefs.cautionLevel(activity)
        val cautionPillTv = TextView(activity).apply {
            tag = "filters_caution_pill"
            text = cautionName(curCautionInit)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.onAccentFill(activity))
            background = KokohoJourneyUi.pillDrawable(
                activity,
                KokohoJourneyUi.accentFill(activity),
                KokohoJourneyUi.borderStrong(activity),
                radiusDp = 999
            )
            setPadding(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5))
        }
        cautionRow.addView(cautionLabelTv)
        cautionRow.addView(cautionPillTv)
        cautionRow.setOnClickListener {
            val nextLevel = Prefs.cycleCautionLevel(activity)
            cautionPillTv.text = cautionName(nextLevel)
            KokohoHubClient.clearFlightTracksForFilterChange()
            KokohoPostureEngine.requestEvaluationAsync(activity, urgent = true)
            val trendsWindowMs = KokohoHubClient.activeMapTrendsWindowMs(activity)
            KokohoHubClient.fetchStateSnapshot(activity) { onFiltersChanged() }
            KokohoHubClient.syncHistoricalEntities(activity, explicitWindowMs = trendsWindowMs) { onFiltersChanged() }
            KokohoHubClient.fetchFlightTracks(activity, target = null, windowMs = trendsWindowMs) { onFiltersChanged() }
            onFiltersChanged()
        }
        airAlertCard.addView(cautionRow)

        val useMetric = KokohoLocale.isMetric(activity)
        fun formatAirAlertMiles(miles: Float): String = if (useMetric) {
            val km = miles * 1.609344f
            if (km < 10f) String.format(Locale.US, "%.1f km", km)
            else "${round(km).toInt()} km"
        } else {
            val roundedHalf = round(miles * 2f) / 2f
            if (abs(roundedHalf - round(roundedHalf)) < 0.01f) {
                "${round(roundedHalf).toInt()} mi"
            } else {
                String.format(Locale.US, "%.1f mi", roundedHalf)
            }
        }
        val currentAirMiles = Prefs.cautionRadiusMilesFloat(activity)
        val airHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val airIcon = ImageView(activity).apply {
            setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    KokohoJourneyUi.VectorIconKind.CAUTION,
                    strokeColor = KokohoJourneyUi.accentText(activity)
                )
            )
            layoutParams = LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18)).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val airTitle = TextView(activity).apply {
            text = KokohoLocale.t(activity, "Alert Radius", "Radio de alerta")
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val snapMiles = Prefs.ALERT_RADIUS_SNAP_MILES
        val initialSnapIdx = Prefs.nearestAlertRadiusSnapIndex(currentAirMiles)
        val airValueBadge = TextView(activity).apply {
            text = formatAirAlertMiles(snapMiles[initialSnapIdx])
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
        }
        airHeaderRow.addView(airIcon)
        airHeaderRow.addView(airTitle)
        airHeaderRow.addView(airValueBadge)
        airAlertCard.addView(airHeaderRow)

        val airSeek = SeekBar(activity).apply {
            max = snapMiles.lastIndex
            progress = initialSnapIdx.coerceIn(0, snapMiles.lastIndex)
            progressTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            thumbTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            progressBackgroundTintList = ColorStateList.valueOf(KokohoJourneyUi.borderSubtle(activity))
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
                        Prefs.setAircraftAlertMilesFloat(activity, miles)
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
            setTextColor(KokohoJourneyUi.inkMuted(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMid1Tv = TextView(activity).apply {
            text = formatAirAlertMiles(3.0f)
            textSize = 11f
            setTextColor(KokohoJourneyUi.inkMuted(activity))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMid2Tv = TextView(activity).apply {
            text = formatAirAlertMiles(10.0f)
            textSize = 11f
            setTextColor(KokohoJourneyUi.inkMuted(activity))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val airMaxTv = TextView(activity).apply {
            text = formatAirAlertMiles(snapMiles.last())
            textSize = 11f
            setTextColor(KokohoJourneyUi.inkMuted(activity))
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
            airDivider.setBackgroundColor(KokohoJourneyUi.borderSubtle(activity))
            airIcon.setImageDrawable(
                KokohoJourneyUi.VectorIconDrawable(
                    activity,
                    KokohoJourneyUi.VectorIconKind.CAUTION,
                    strokeColor = KokohoJourneyUi.accentText(activity)
                )
            )
            airTitle.setTextColor(KokohoJourneyUi.inkPrimary(activity))
            airValueBadge.setTextColor(KokohoJourneyUi.accentText(activity))
            airSeek.progressTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            airSeek.thumbTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            airSeek.progressBackgroundTintList = ColorStateList.valueOf(KokohoJourneyUi.borderSubtle(activity))
            airMinTv.setTextColor(KokohoJourneyUi.inkMuted(activity))
            airMid1Tv.setTextColor(KokohoJourneyUi.inkMuted(activity))
            airMid2Tv.setTextColor(KokohoJourneyUi.inkMuted(activity))
            airMaxTv.setTextColor(KokohoJourneyUi.inkMuted(activity))
        }
    }
}
