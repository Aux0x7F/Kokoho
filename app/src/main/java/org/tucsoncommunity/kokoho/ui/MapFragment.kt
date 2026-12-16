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
import org.tucsoncommunity.kokoho.databinding.ActivityMapBinding
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.util.Exporter
import org.tucsoncommunity.kokoho.util.Permissions
import org.tucsoncommunity.kokoho.util.Prefs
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
 * The compass button tracks the live map bearing and resets the map camera smoothly to flat
 * North-Up (`bearing = 0`, `pitch = 0`).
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
        /** Open the map centred here, without following your position. */
        const val EXTRA_CENTER_LAT = "center_lat"
        const val EXTRA_CENTER_LON = "center_lon"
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
        /** Initial host-tab visibility when embedded inside the main shell (`false` keeps GL & GPS paused until Map tab is active). */
        const val ARG_HOST_VISIBLE = "host_visible"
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

        /** Formats the Map selection footer subtitle, surfacing plain "Wi-Fi name: <name>" upfront for Wi-Fi detections. */
        internal fun formatDetectionSelectionSubtitle(
            threat: org.tucsoncommunity.kokoho.posture.EvaluatedThreat?,
            fallbackSubtitle: String,
            isSpanish: Boolean = false
        ): String {
            val wifiLabel = threat?.let {
                org.tucsoncommunity.kokoho.posture.KokohoTitleFormatter.formatPrimaryWifiNameLabel(it, isSpanish = isSpanish)
            }
            val dc = threat?.derivedCard
            val derivedPrefix = if (dc != null && dc.whatResolution.isNotBlank() && dc.whoResolution.isNotBlank()) {
                "${dc.whatResolution} · ${dc.whoResolution}"
            } else {
                ""
            }
            val baseSub = when {
                derivedPrefix.isNotEmpty() && fallbackSubtitle.isNotBlank() && !fallbackSubtitle.startsWith(derivedPrefix) ->
                    "$derivedPrefix · $fallbackSubtitle"
                derivedPrefix.isNotEmpty() -> derivedPrefix
                else -> fallbackSubtitle
            }
            return when {
                !wifiLabel.isNullOrBlank() && baseSub.isNotBlank() && !baseSub.contains(wifiLabel, ignoreCase = true) ->
                    "$wifiLabel · $baseSub"
                !wifiLabel.isNullOrBlank() -> wifiLabel
                else -> baseSub
            }
        }

        fun create(args: Bundle) = MapFragment().apply { arguments = args }

        /**
         * Compact inline Caution Level cycling pill (`Casual -> Attentive -> Paranoid -> Casual`)
         * without verbose description text. Persists to [Prefs] and updates label immediately.
         */
        internal fun bindInlineCautionPill(
            context: android.content.Context,
            pillView: android.widget.TextView,
            onCycled: (Prefs.FlightCautionLevel) -> Unit = {}
        ): () -> Unit {
            val refresh: () -> Unit = {
                val level = Prefs.cautionLevel(context)
                org.tucsoncommunity.kokoho.posture.KokohoLocale.tagCanonicalText(pillView, level.label)
                pillView.text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(context, level.label, level.esLabel)
                val desc = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    context,
                    "Caution Level: ${level.label} (tap to cycle)",
                    "Nivel de Precaucion: ${level.esLabel} (toca para cambiar)"
                )
                pillView.contentDescription = desc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(pillView, desc)
            }
            refresh()
            pillView.setOnClickListener {
                val next = Prefs.cycleCautionLevel(context)
                refresh()
                onCycled(next)
            }
            return refresh
        }

        internal data class ConsolidatedOptionsBar(
            val row: android.widget.LinearLayout,
            val primaryPill: android.widget.LinearLayout,
            val satToggleBtn: android.widget.ImageView,
            val heatToggleTv: android.widget.TextView,
            val aircraftToggleBtn: android.widget.ImageView,
            val detectionsToggleBtn: android.widget.ImageView,
            val bldg3dToggleTv: android.widget.TextView,
            val boundariesToggleBtn: android.widget.ImageView,
            val refreshStyles: () -> Unit
        )

        /** Default street-level zoom when focusing a searched Property on the map (shows z=16 parcel outlines immediately). */
        internal const val PROPERTY_ZOOM_LEVEL = 17.2

        internal data class AdminZoneCell(
            val tierLabel: String,
            val value: String,
            val subtext: String?,
            val colorHex: String,
            val tierKey: String = tierLabel
        )

        /**
         * Builds the ordered granular administrative zone cells shown in the strictly 2-column
         * compact table inside the Press-and-Hold (`DroppedPoint`) bottom card.
         * Parcel details render separately in a summary block above this table when `zoom >= 14.5`.
         */
        internal fun buildDroppedPointAdminCells(
            res: org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.AdminResolution,
            zoom: Double = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.MIN_ZOOM_PARCEL,
            context: android.content.Context? = null
        ): List<AdminZoneCell> {
            val filtered = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.filterResolutionForZoom(res, zoom)
            val cells = ArrayList<AdminZoneCell>(6)
            filtered.county?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "county"),
                    value = it.name,
                    subtext = null,
                    colorHex = it.color,
                    tierKey = "COUNTY"
                )
            }
            filtered.tribal?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "tribal"),
                    value = it.name,
                    subtext = null,
                    colorHex = it.color,
                    tierKey = "TRIBAL"
                )
            }
            filtered.city?.let { c ->
                if (filtered.tribal == null || c.incorporated == true) {
                    cells += AdminZoneCell(
                        tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "city"),
                        value = c.name,
                        subtext = null,
                        colorHex = c.color,
                        tierKey = "CITY"
                    )
                }
            }
            filtered.supervisor?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "supervisor"),
                    value = it.displayName,
                    subtext = it.official,
                    colorHex = it.color,
                    tierKey = "SUPERVISOR DIST."
                )
            }
            filtered.ward?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "ward"),
                    value = it.displayName,
                    subtext = it.official,
                    colorHex = it.color,
                    tierKey = "COUNCIL WARD"
                )
            }
            filtered.division?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "division"),
                    value = it.displayName,
                    subtext = null,
                    colorHex = it.color,
                    tierKey = "POLICE DIVISION"
                )
            }
            filtered.beat?.let {
                cells += AdminZoneCell(
                    tierLabel = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.localizeAdminTierLabel(context, "beat"),
                    value = it.name,
                    subtext = null,
                    colorHex = it.color,
                    tierKey = "PATROL BEAT"
                )
            }
            return cells
        }

        /**
         * Builds the compact Press-and-Hold (`DroppedPoint`) admin & parcel content block:
         * - Zero section header.
         * - Zoom-progressive tier visibility via [org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.filterResolutionForZoom].
         * - When `zoom >= 14.5` and a parcel is resolved: clean Parcel summary block ABOVE the table
         *   (bold address, property type / zone / acres / APN metadata, and `Owner:` line).
         * - Below that: strictly 2-column compact Admin Zones table (non-interactive clean rows).
         * Returns null when neither parcel nor admin zones match.
         */
        internal fun buildDroppedPointAdminZonesSection(
            context: android.content.Context,
            res: org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.AdminResolution,
            zoom: Double
        ): android.widget.LinearLayout? {
            val filtered = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.filterResolutionForZoom(res, zoom)
            val showParcel = filtered.parcel != null
            val cells = buildDroppedPointAdminCells(filtered, zoom, context)
            if (!showParcel && cells.isEmpty()) return null
            val density = context.resources.displayMetrics.density
            val section = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                tag = "dropped_point_admin_zones"
            }

            if (showParcel) {
                val p = filtered.parcel!!
                val primaryLine = p.formatCardPrimaryLine(context)
                val metaLine = p.formatCardMetaLine(context)
                val ownerLine = p.formatCardOwnerLine(context)
                if (primaryLine.isNotBlank() || !metaLine.isNullOrBlank() || !ownerLine.isNullOrBlank()) {
                    val parcelBox = android.widget.LinearLayout(context).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        tag = "dropped_point_parcel_summary"
                        val hp = (8 * density).toInt()
                        val vp = (6 * density).toInt()
                        setPadding(hp, vp, hp, vp)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                            cornerRadius = 8f * density
                            setColor(KokohoJourneyUi.surfaceElevated(context))
                            setStroke((1 * density).toInt().coerceAtLeast(1), KokohoJourneyUi.borderSubtle(context))
                        }
                    }
                    if (primaryLine.isNotBlank()) {
                        parcelBox.addView(android.widget.TextView(context).apply {
                            text = primaryLine
                            textSize = 12.5f
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setTextColor(KokohoJourneyUi.inkPrimary(context))
                        })
                    }
                    if (!metaLine.isNullOrBlank()) {
                        parcelBox.addView(android.widget.TextView(context).apply {
                            text = metaLine
                            textSize = 11f
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setTextColor(KokohoJourneyUi.inkSecondary(context))
                        }, android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = (2 * density).toInt() })
                    }
                    if (!ownerLine.isNullOrBlank()) {
                        parcelBox.addView(android.widget.TextView(context).apply {
                            text = ownerLine
                            textSize = 11f
                            maxLines = 2
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setTextColor(KokohoJourneyUi.inkSecondary(context))
                        }, android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = (1 * density).toInt() })
                    }
                    section.addView(parcelBox, android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (cells.isNotEmpty()) bottomMargin = (6 * density).toInt()
                    })
                }
            }

            fun buildCellView(cell: AdminZoneCell): android.widget.LinearLayout {
                val box = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    tag = "admin_zone_cell_${cell.tierKey}"
                    val hp = (6 * density).toInt()
                    val vp = (4 * density).toInt()
                    setPadding(hp, vp, hp, vp)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = 7f * density
                        setColor(KokohoJourneyUi.surfaceElevated(context))
                        setStroke((1 * density).toInt().coerceAtLeast(1), KokohoJourneyUi.borderSubtle(context))
                    }
                }
                val swatchColor = runCatching { android.graphics.Color.parseColor(cell.colorHex) }.getOrDefault(0xFF64748B.toInt())
                val swatch = View(context).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = 2.5f * density
                        setColor(swatchColor)
                    }
                }
                val textCol = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                }
                textCol.addView(android.widget.TextView(context).apply {
                    text = cell.tierLabel
                    textSize = 8f
                    isSingleLine = true
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    letterSpacing = 0.05f
                    setTextColor(KokohoJourneyUi.inkSecondary(context))
                })
                textCol.addView(android.widget.TextView(context).apply {
                    text = cell.value
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.inkPrimary(context))
                })
                val sub = cell.subtext?.takeIf { it.isNotBlank() }
                if (sub != null) {
                    textCol.addView(android.widget.TextView(context).apply {
                        text = sub
                        textSize = 10f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(KokohoJourneyUi.inkSecondary(context))
                    })
                }
                box.addView(swatch, android.widget.LinearLayout.LayoutParams(
                    (3.5f * density).toInt().coerceAtLeast(3),
                    (20 * density).toInt()
                ))
                box.addView(textCol, android.widget.LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply { marginStart = (5 * density).toInt() })
                return box
            }

            val gapPx = (5 * density).toInt()
            var idx = 0
            var rowCount = 0
            while (idx < cells.size) {
                val first = cells[idx]
                val row = android.widget.LinearLayout(context).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                }
                row.addView(
                    buildCellView(first),
                    android.widget.LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        1f
                    )
                )
                if (idx + 1 < cells.size) {
                    val second = cells[idx + 1]
                    row.addView(
                        buildCellView(second),
                        android.widget.LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply { marginStart = gapPx }
                    )
                } else {
                    row.addView(
                        View(context),
                        android.widget.LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            1f
                        ).apply { marginStart = gapPx }
                    )
                }
                idx += 2
                section.addView(row, android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowCount > 0) topMargin = gapPx
                })
                rowCount++
            }
            return section
        }

        /**
         * Computes the bottom-left vertical clearance (px) so `osmCredit` and `scaleBar` always sit
         * cleanly above visible full-width bottom panels (`navCard`, `navBar`, `controls`, `selectionCard`),
         * `compactControls`, and the system navigation bar inset without floating above right-hand `sideButtons`.
         */
        internal fun computeBottomLeftClearancePx(
            visibleBottomPanelChildrenHeightPx: Int,
            bottomPanelPaddingBottomPx: Int,
            compactControlsHeightPx: Int,
            compactControlsVisible: Boolean,
            compactControlsMarginBottomPx: Int,
            compactControlsTranslationY: Float,
            systemBottomInsetPx: Int,
            embedded: Boolean
        ): Int {
            val panelH = if (visibleBottomPanelChildrenHeightPx > 0) {
                visibleBottomPanelChildrenHeightPx + bottomPanelPaddingBottomPx
            } else {
                0
            }
            val compactH = if (compactControlsVisible && compactControlsHeightPx > 0) {
                (compactControlsHeightPx + compactControlsMarginBottomPx - compactControlsTranslationY).toInt().coerceAtLeast(0)
            } else {
                0
            }
            val insetFloor = if (!embedded && panelH == 0) systemBottomInsetPx else 0
            return maxOf(panelH, compactH, insetFloor).coerceAtLeast(0)
        }

        /**
         * Builds the consolidated secondary map options row:
         * `[ Heat | Airplane | Wi-Fi | 3D | Boundaries | Sat ]` (zero Caution or Confirmed/Unconfirmed second pill).
         */
        internal fun buildConsolidatedMapOptionsRow(
            context: android.content.Context,
            capsuleBackground: () -> android.graphics.drawable.GradientDrawable,
            pillHighlightDrawable: (Boolean) -> android.graphics.drawable.GradientDrawable?,
            pillTextColor: (Boolean) -> Int,
            onRefreshParent: () -> Unit = {},
            onToggleSatellite: (Boolean) -> Unit = {},
            onToggleHeat: (Boolean) -> Unit = {},
            onToggleAircraft: (Boolean) -> Unit = {},
            onToggleDetections: (Boolean) -> Unit = {},
            onToggle3d: (Boolean) -> Unit = {},
            onToggleBoundaries: (Boolean) -> Unit = {}
        ): ConsolidatedOptionsBar {
            val density = context.resources.displayMetrics.density
            fun rs(resId: Int): String = org.tucsoncommunity.kokoho.posture.KokohoLocale.resString(context, resId)
            val secondaryRow = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                tag = "map_secondary_options_row"
            }

            val primaryPill = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                tag = "map_primary_options_pill"
                val hPad = (4 * density).toInt()
                val vPad = (3 * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                background = capsuleBackground()
                elevation = 6f * density
            }

            val satToggleBtn = android.widget.ImageView(context).apply {
                tag = "map_opt_sat"
                val desc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_sat_cd)
                contentDescription = desc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, desc)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val ph = (8 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            val heatToggleTv = android.widget.TextView(context).apply {
                tag = "map_opt_heat"
                org.tucsoncommunity.kokoho.posture.KokohoLocale.tagCanonicalText(this, "Heat")
                text = rs(org.tucsoncommunity.kokoho.R.string.map_opt_heat)
                textSize = 11.5f
                isSingleLine = true
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                contentDescription = rs(org.tucsoncommunity.kokoho.R.string.map_opt_heat_cd)
                val ph = (10 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            val aircraftBtn = android.widget.ImageView(context).apply {
                tag = "map_opt_aircraft"
                val desc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_aircraft_cd)
                contentDescription = desc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, desc)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val ph = (9 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            val detBtn = android.widget.ImageView(context).apply {
                tag = "map_opt_detections"
                val desc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_detections_cd)
                contentDescription = desc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, desc)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val ph = (9 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            val bldg3dToggleTv = android.widget.TextView(context).apply {
                tag = "map_opt_3d"
                text = "3D"
                textSize = 11.5f
                isSingleLine = true
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                contentDescription = rs(org.tucsoncommunity.kokoho.R.string.map_opt_3d_cd)
                val ph = (9 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            val boundariesBtn = android.widget.ImageView(context).apply {
                tag = "map_opt_boundaries"
                val desc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_boundaries_cd)
                contentDescription = desc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, desc)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                val ph = (8 * density).toInt()
                val pv = (4 * density).toInt()
                setPadding(ph, pv, ph, pv)
            }

            fun refreshStyles() {
                val satOn = Prefs.mapSatellite(context)
                val heatOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(context)
                val airMode = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapAircraftMode(context)
                val airOn = airMode != org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.OFF
                val detOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapDetectionsEnabled(context)
                val b3dOn = Prefs.mapBuildings3d(context) && !heatOn
                val boundariesOn = Prefs.mapAdminBoundariesEnabled(context)
                val darkUi = KokohoJourneyUi.isDarkUi(context)
                primaryPill.background = capsuleBackground()
                onRefreshParent()

                satToggleBtn.isSelected = satOn
                satToggleBtn.background = pillHighlightDrawable(satOn)
                val satIconStroke = when {
                    satOn -> 0xFFFFFFFF.toInt()
                    darkUi -> 0xFFE2E8F0.toInt()
                    else -> 0xFF1E293B.toInt()
                }
                satToggleBtn.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        context,
                        if (satOn) KokohoJourneyUi.VectorIconKind.MAP_SATELLITE else KokohoJourneyUi.VectorIconKind.MAP_VECTOR,
                        strokeColor = satIconStroke
                    )
                )
                val satDesc = if (satOn) {
                    rs(org.tucsoncommunity.kokoho.R.string.map_opt_sat_active_cd)
                } else {
                    rs(org.tucsoncommunity.kokoho.R.string.map_opt_sat_inactive_cd)
                }
                satToggleBtn.contentDescription = satDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(satToggleBtn, satDesc)

                heatToggleTv.isSelected = heatOn
                heatToggleTv.text = rs(org.tucsoncommunity.kokoho.R.string.map_opt_heat)
                val heatDesc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_heat_cd)
                heatToggleTv.contentDescription = heatDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(heatToggleTv, heatDesc)
                heatToggleTv.setTextColor(pillTextColor(heatOn))
                heatToggleTv.background = pillHighlightDrawable(heatOn)

                aircraftBtn.isSelected = airOn
                aircraftBtn.background = pillHighlightDrawable(airOn)
                aircraftBtn.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        context,
                        if (airMode == org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.ALL) {
                            KokohoJourneyUi.VectorIconKind.AIRCRAFT_ALL
                        } else {
                            KokohoJourneyUi.VectorIconKind.AIRCRAFT
                        },
                        strokeColor = when {
                            airOn -> 0xFFFFFFFF.toInt()
                            darkUi -> 0xFF94A3B8.toInt()
                            else -> 0xFF475569.toInt()
                        }
                    )
                )
                val airDesc = when (airMode) {
                    org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.OFF ->
                        rs(org.tucsoncommunity.kokoho.R.string.map_opt_aircraft_off_cd)
                    org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.MATCHES ->
                        rs(org.tucsoncommunity.kokoho.R.string.map_opt_aircraft_matches_cd)
                    org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.ALL ->
                        rs(org.tucsoncommunity.kokoho.R.string.map_opt_aircraft_all_cd)
                }
                aircraftBtn.contentDescription = airDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(aircraftBtn, airDesc)

                detBtn.isSelected = detOn
                detBtn.background = pillHighlightDrawable(detOn)
                val detDesc = rs(org.tucsoncommunity.kokoho.R.string.map_opt_detections_cd)
                detBtn.contentDescription = detDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(detBtn, detDesc)
                detBtn.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        context,
                        KokohoJourneyUi.VectorIconKind.WIFI_SIGNAL,
                        strokeColor = when {
                            detOn -> 0xFFFFFFFF.toInt()
                            darkUi -> 0xFF94A3B8.toInt()
                            else -> 0xFF475569.toInt()
                        }
                    )
                )

                bldg3dToggleTv.isSelected = b3dOn
                bldg3dToggleTv.isEnabled = !heatOn
                bldg3dToggleTv.alpha = if (heatOn) 0.40f else 1.0f
                bldg3dToggleTv.setTextColor(pillTextColor(b3dOn))
                bldg3dToggleTv.background = pillHighlightDrawable(b3dOn)
                val b3dDesc = when {
                    heatOn -> rs(org.tucsoncommunity.kokoho.R.string.map_opt_3d_disabled_heat_cd)
                    b3dOn -> rs(org.tucsoncommunity.kokoho.R.string.map_opt_3d_enabled_cd)
                    else -> rs(org.tucsoncommunity.kokoho.R.string.map_opt_3d_cd)
                }
                bldg3dToggleTv.contentDescription = b3dDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(bldg3dToggleTv, b3dDesc)

                boundariesBtn.isSelected = boundariesOn
                boundariesBtn.background = pillHighlightDrawable(boundariesOn)
                boundariesBtn.setImageDrawable(
                    KokohoJourneyUi.VectorIconDrawable(
                        context,
                        KokohoJourneyUi.VectorIconKind.MAP_BOUNDARIES,
                        strokeColor = when {
                            boundariesOn -> 0xFFFFFFFF.toInt()
                            darkUi -> 0xFF94A3B8.toInt()
                            else -> 0xFF475569.toInt()
                        }
                    )
                )
                val bndDesc = if (boundariesOn) {
                    rs(org.tucsoncommunity.kokoho.R.string.map_opt_boundaries_active_cd)
                } else {
                    rs(org.tucsoncommunity.kokoho.R.string.map_opt_boundaries_inactive_cd)
                }
                boundariesBtn.contentDescription = bndDesc
                androidx.appcompat.widget.TooltipCompat.setTooltipText(boundariesBtn, bndDesc)
            }

            satToggleBtn.setOnClickListener {
                val next = !Prefs.mapSatellite(context)
                Prefs.setMapSatellite(context, next)
                refreshStyles()
                onToggleSatellite(next)
            }
            heatToggleTv.setOnClickListener {
                val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(context)
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapHeatOverlayEnabled(context, next)
                refreshStyles()
                onToggleHeat(next)
            }
            aircraftBtn.setOnClickListener {
                val nextMode = org.tucsoncommunity.kokoho.posture.KokohoSignatures.cycleMapAircraftMode(context)
                refreshStyles()
                onToggleAircraft(nextMode != org.tucsoncommunity.kokoho.posture.KokohoOntologyCatalog.MapAircraftMode.OFF)
            }
            detBtn.setOnClickListener {
                val next = !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapDetectionsEnabled(context)
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.setMapDetectionsEnabled(context, next)
                refreshStyles()
                onToggleDetections(next)
            }
            bldg3dToggleTv.setOnClickListener {
                val heatOn = org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapHeatOverlayEnabled(context)
                if (heatOn) return@setOnClickListener
                val next = !Prefs.mapBuildings3d(context)
                Prefs.setMapBuildings3d(context, next)
                refreshStyles()
                onToggle3d(next)
            }
            boundariesBtn.setOnClickListener {
                val next = !Prefs.mapAdminBoundariesEnabled(context)
                Prefs.setMapAdminBoundariesEnabled(context, next)
                refreshStyles()
                onToggleBoundaries(next)
            }

            primaryPill.addView(heatToggleTv, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            primaryPill.addView(aircraftBtn, android.widget.LinearLayout.LayoutParams(
                (34 * density).toInt(),
                (26 * density).toInt()
            ).apply { marginStart = (2 * density).toInt() })
            primaryPill.addView(detBtn, android.widget.LinearLayout.LayoutParams(
                (34 * density).toInt(),
                (26 * density).toInt()
            ).apply { marginStart = (2 * density).toInt() })
            primaryPill.addView(bldg3dToggleTv, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = (2 * density).toInt() })
            primaryPill.addView(boundariesBtn, android.widget.LinearLayout.LayoutParams(
                (33 * density).toInt(),
                (26 * density).toInt()
            ).apply { marginStart = (2 * density).toInt() })
            primaryPill.addView(satToggleBtn, android.widget.LinearLayout.LayoutParams(
                (33 * density).toInt(),
                (26 * density).toInt()
            ).apply { marginStart = (2 * density).toInt() })

            secondaryRow.addView(primaryPill, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))

            refreshStyles()
            return ConsolidatedOptionsBar(
                row = secondaryRow,
                primaryPill = primaryPill,
                satToggleBtn = satToggleBtn,
                heatToggleTv = heatToggleTv,
                aircraftToggleBtn = aircraftBtn,
                detectionsToggleBtn = detBtn,
                bldg3dToggleTv = bldg3dToggleTv,
                boundariesToggleBtn = boundariesBtn,
                refreshStyles = ::refreshStyles
            )
        }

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
    /** Which devices the map shows. */
    private var filter = DeviceFilter.ALL
    private val filterChips = HashMap<DeviceFilter, com.google.android.material.chip.Chip>()
    private var centeredOnce = false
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
    private var hostTabVisible: Boolean = true
    private var mapShownNotified: Boolean = false
    internal val isHostTabVisibleForTest: Boolean get() = hostTabVisible
    internal fun engineForTest(): MapEngine? = engine
    internal fun isGpsListeningForTest(): Boolean = listening
    private var alertCards: AlertCardController? = null
    private var stopAlertCards: (() -> Unit)? = null
    private var stopLiveRead: (() -> Unit)? = null
    private var rf: RfMap? = null
    private var airborneOverlayView: Airborne3dOverlayView? = null
    private val map: MapEngine? get() = rf?.map
    private var lastFix: Location? = null
    private var smoothKmh = -1f
    private var stopTrustStateListener: (() -> Unit)? = null
    private var stopThemeListener: (() -> Unit)? = null
    private var syncMilPillState: (() -> Unit)? = null
    private var syncModeCapsuleUi: (() -> Unit)? = null
    private var appliedStyleSig: String = ""
    private val dateFmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)

    // Contextual map selection & bottom footer popup state
    internal var currentSelection: RfMap.MapSelection? = null
    internal var selectionSubmenuOpen: Boolean = false
    private var selectionCard: android.widget.LinearLayout? = null
    private var selectionBackCallback: androidx.activity.OnBackPressedCallback? = null
    private var pendingWizardPhotoCb: ((String) -> Unit)? = null
    private var lastDroppedParcelLookupKey: String = ""
    private var pendingParcelSyncRunnable: Runnable? = null
    internal var droppedPointZoomOverrideForTest: Double? = null

    private fun syncSelectionBackCallback() {
        selectionBackCallback?.isEnabled = currentSelection != null || selectionSubmenuOpen
    }

    /**
     * Handles Back press when a map selection or its Submit Report submenu is active:
     * closes the submenu first, otherwise dismisses the selection, map highlight, ambient trail, and bottom card.
     */
    internal fun handleBackPressForSelection(): Boolean {
        if (selectionSubmenuOpen) {
            selectionSubmenuOpen = false
            renderSelectionFooter()
            return true
        }
        if (currentSelection != null) {
            selectOnMap(null)
            return true
        }
        syncSelectionBackCallback()
        return false
    }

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

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        hostTabVisible = args.getBoolean(ARG_HOST_VISIBLE, true)
        _binding = ActivityMapBinding.inflate(inflater, container, false)
        return binding.root
    }

    private fun rs(resId: Int, vararg args: Any): String =
        org.tucsoncommunity.kokoho.posture.KokohoLocale.resString(act, resId, *args)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        if (!embedded) act.title = rs(org.tucsoncommunity.kokoho.R.string.map_title)

        val backCb = object : androidx.activity.OnBackPressedCallback(
            currentSelection != null || selectionSubmenuOpen
        ) {
            override fun handleOnBackPressed() {
                if (!handleBackPressForSelection()) {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                }
            }
        }
        selectionBackCallback = backCb
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCb)

        // Full screen, edge-to-edge: keep the bottom-most panel above the navigation bar.
        if (!embedded) {
            basePad = listOf(binding.navCard, binding.navBar, binding.mapFilterScroll, binding.controls).map { it.paddingBottom }
            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                bottomInset = bars.bottom
                layoutBottomInset()
                binding.statusBox.translationY = bars.top.toFloat()
                placeScaleBar()
                insets
            }
        }

        setupFilterChips()
        styleFollowButton()
        // Long-press names an icon-only button; the ones whose meaning changes update it with their description.
        for (v in listOf(binding.searchButton, binding.fullscreenButton, binding.mapSettingsButton,
            binding.themeButton, binding.orientationButton, binding.centerButton,
            binding.buildings3dButton)) v.tooltipText = v.contentDescription
        binding.centerButton.setOnClickListener { setFollow(true) }
        binding.tracesButton.visibility = View.GONE
        setupMapControlStack()
        setupThemeButton()
        setupSettingsButton()
        setupOrientationButton()
        setupBuildings3dButton()
        setupMenu()
        setupMapTimeWindowPills()
        setupSelectionFooter()
        hideLegacyMapChrome()
        val placeBottomCreditListener = View.OnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) placeScaleBar()
        }
        binding.bottomPanel.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) {
                placeScaleBar()
                fitSideButtonsSoon()
            }
        }
        binding.compactControls.addOnLayoutChangeListener(placeBottomCreditListener)
        binding.osmCredit.addOnLayoutChangeListener(placeBottomCreditListener)
        binding.scaleBar.addOnLayoutChangeListener(placeBottomCreditListener)
        // Top status card layout changes still re-fit side buttons in embedded mode.
        binding.statusBox.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob ->
            if (l != ol || t != ot || r != or || bt != ob) {
                placeScaleBar()
                if (embedded) fitSideButtonsSoon()
            }
        }
        binding.root.addOnLayoutChangeListener { _, l, t, r, bt, ol, ot, or, ob -> if (r - l != or - ol || bt - t != ob - ot) { placeScaleBar(); fitSideButtonsSoon() } }

        createEngine(savedInstanceState, null)
        if (!embedded) {
            val cards = AlertCardController(act, binding, { lastFix ?: knownFix() }) { lat, lon ->
                if (following) setFollow(false, quiet = true)
                rf?.map?.easeTo(lat, lon, ms = 500)
            }
            alertCards = cards
            stopAlertCards = AlertCards.addListener { cards.show(it) }
            AlertCards.latest?.takeIf { System.currentTimeMillis() - it.atMs < 6_000L }?.let { cards.show(it) }
            val live = LiveReadCard(binding.liveRead)
            stopLiveRead = LiveRead.addListener { live.show(it) }
        }
        binding.map.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyMode(animate = false)
        }

        org.tucsoncommunity.kokoho.posture.KokohoDirectory.preloadAsync(act)
        org.tucsoncommunity.kokoho.posture.KokohoEntityLedger.preloadAsync(act)
        binding.recordButton.visibility = View.GONE
        org.tucsoncommunity.kokoho.posture.KokohoLocale.getLocaleCode(act)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                org.tucsoncommunity.kokoho.posture.KokohoLocale.localeFlow.collect {
                    if (!alive) return@collect
                    if (!embedded) act.title = rs(org.tucsoncommunity.kokoho.R.string.map_title)
                    syncModeCapsuleUi?.invoke()
                    styleThemeButton()
                    styleOrientationButton()
                    styleFollowButton()
                    org.tucsoncommunity.kokoho.posture.KokohoLocale.translateViewTree(act, binding.root)
                    renderSelectionFooter()
                }
            }
        }
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.ensureInitialized(act.applicationContext)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                renderLive()
                rf?.safe("static") { rf?.maybeRedrawStatic() }
                launch {
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.postureFlow.collect { snap ->
                        if (!alive || _binding == null || !hostTabVisible) return@collect
                        if (snap.evaluatedAtMs > 0L) {
                            lastEvaluatedMapSnap = snap
                            needsImmediateCachedRender = false
                            val (cands, selTrk, selEnt) = rf?.trackProjectionInputs() ?: Triple(emptyList(), null, null)
                            val appCtx = act.applicationContext
                            val (devices, projected) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                DeviceRegistry.snapshot() to org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
                                    context = appCtx,
                                    snap = snap,
                                    cachedTracks = cands,
                                    selectedTrackUuid = selTrk,
                                    selectedEntityId = selEnt,
                                    nowMs = snap.evaluatedAtMs
                                )
                            }
                            if (!alive || _binding == null || !hostTabVisible) return@collect
                            applyLiveSnapshotOnMain(devices, snap, projected)
                        }
                    }
                }
                launch {
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.flightsFlow.collect {
                        if (!alive || _binding == null || !hostTabVisible) return@collect
                        val snap = lastEvaluatedMapSnap
                            ?: org.tucsoncommunity.kokoho.runtime.KokohoRuntime.postureFlow.value.takeIf { it.evaluatedAtMs > 0L }
                            ?: return@collect
                        val (cands, selTrk, selEnt) = rf?.trackProjectionInputs() ?: Triple(emptyList(), null, null)
                        val appCtx = act.applicationContext
                        val (devices, projected) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            DeviceRegistry.snapshot() to org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
                                context = appCtx,
                                snap = snap,
                                cachedTracks = cands,
                                selectedTrackUuid = selTrk,
                                selectedEntityId = selEnt,
                                nowMs = snap.evaluatedAtMs
                            )
                        }
                        if (!alive || _binding == null || !hostTabVisible) return@collect
                        applyLiveSnapshotOnMain(devices, snap, projected)
                    }
                }
                launch {
                    org.tucsoncommunity.kokoho.runtime.KokohoRuntime.panicsFlow.collect {
                        if (!alive || _binding == null || !hostTabVisible) return@collect
                        val snap = lastEvaluatedMapSnap
                            ?: org.tucsoncommunity.kokoho.runtime.KokohoRuntime.postureFlow.value.takeIf { it.evaluatedAtMs > 0L }
                            ?: return@collect
                        applyLiveSnapshotOnMain(
                            DeviceRegistry.snapshot(),
                            snap,
                            org.tucsoncommunity.kokoho.posture.MapTrackProjector.latestProjectedTracks
                        )
                    }
                }
                launch {
                    while (alive) {
                        if (hostTabVisible && org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAllAircraftEnabled(act)) {
                            maybeRefreshAmbientAircraft(force = false)
                        }
                        kotlinx.coroutines.delay(15_000L)
                    }
                }
            }
        }
        if (embedded) compactControls()
        hideLegacyMapChrome()
        binding.statusDismiss.setOnClickListener {
            if (downloadShown) downloadsHidden = true
            renderLive()
        }
    }

    /** The main screen's filter chip, for the embedded map. */
    fun setFilter(f: DeviceFilter) {
        if (f == filter || _binding == null) { filter = f; rf?.filter = f; return }
        filter = f
        rf?.filter = f
        renderLive()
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
            binding.statusText.text = rs(org.tucsoncommunity.kokoho.R.string.map_start_error, t.javaClass.simpleName)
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
        r.attachAirborneOverlay(airborneOverlayView)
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
                syncViewportParcels(fetchParcels = true)
                val curZoom = m.camera.zoom
                val curLat = m.camera.lat
                val curLon = m.camera.lon
                val zoomMoved = kotlin.math.abs(curZoom - lastIdleZoom) >= 0.35
                val panMoved = kotlin.math.abs(curLat - lastIdleLat) >= 0.025 ||
                    kotlin.math.abs(curLon - lastIdleLon) >= 0.025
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
        m.onClick = { x, y -> r.safe("tap") { r.onTap(x, y, myPosition()) } }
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
            r.setAdminBoundariesEnabled(Prefs.mapAdminBoundariesEnabled(act))
            syncViewportParcels(fetchParcels = true)
            r.safe("location") { startLocation() }
            needsImmediateCachedRender = true
            renderLive()
            r.drawSelection(currentSelection)
            pendingFocusTarget?.let { (uuid, hLat, hLon) ->
                pendingFocusTarget = null
                focusDetectionOnMap(uuid, hLat, hLon)
            }
            pendingPropertyFocus?.let { (pLat, pLon) ->
                pendingPropertyFocus = null
                focusPropertyOnMap(pLat, pLon)
            }
            val trendsWindowMs = org.tucsoncommunity.kokoho.posture.KokohoHubClient.activeMapTrendsWindowMs(act)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = trendsWindowMs) {
                if (alive) renderLive()
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(act, explicitWindowMs = trendsWindowMs) {
                if (alive) renderLive()
            }
            r.safe("static") { r.maybeRedrawStatic(force = true) }
        }
    }

    /**
     * Where the map first looks: a place it was opened on (an aircraft or center coordinate), else
     * where you are or were (never open sea at street zoom), else a world view.
     */
    private fun placeCameraAtStart(m: MapEngine) {
        val planeHex = args.getString(EXTRA_AIRCRAFT)
        val focusPlane = planeHex?.let { org.tucsoncommunity.kokoho.online.PoliceAircraft.current(it) }
        val focus = focusPlane?.let { it.plane.lat to it.plane.lon }
            ?: if (args.containsKey(EXTRA_CENTER_LAT)) args.getDouble(EXTRA_CENTER_LAT) to args.getDouble(EXTRA_CENTER_LON) else null
        if (focus != null) {
            m.jumpTo(focus.first, focus.second, (if (planeHex != null) 12.0 else 15.0) - ZOOM_SHIFT)
            centeredOnce = true
            binding.map.post {
                if (!alive) return@post
                when {
                    focusPlane != null -> rf?.showAircraft(focusPlane, myPosition())
                    planeHex != null -> Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_aircraft_out_of_range), Toast.LENGTH_LONG).show()
                }
            }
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
        if (Permissions.granted(act, android.Manifest.permission.ACCESS_FINE_LOCATION)) following = true
        styleFollowButton()
    }

    private fun liveMap() =
        !args.containsKey(EXTRA_CENTER_LAT) && !args.containsKey(EXTRA_AIRCRAFT) && !args.containsKey(EXTRA_WAZE)

    /** Your position (lat, lon) for distances in the details, when known. */
    private fun myPosition(): Pair<Double, Double>? =
        (lastFix ?: ScanForegroundService.lastFix)?.let { it.latitude to it.longitude }

    // ---- Light / dark map -----------------------------------------------------------------------------

    private fun setupThemeButton() {
        binding.themeButton.setOnClickListener {
            val dark = !darkTiles()
            Prefs.setMapDark(act, dark)
            loadStyle()
            Toast.makeText(
                act,
                rs(if (dark) org.tucsoncommunity.kokoho.R.string.map_dark_toast else org.tucsoncommunity.kokoho.R.string.map_light_toast),
                Toast.LENGTH_SHORT
            ).show()
        }
        styleThemeButton()
    }

    /**
     * Floating top Map controls:
     *  - Row 1: Rolling time window pills (`30m` | `3h` | `24h` | `1wk` | `1mo` | `∞`)
     *  - Row 2 (immediately below): `Heat` overlay toggle + `Confirmed` | `Unconfirmed` | `All` 3-way filter
     */
    private fun setupMapTimeWindowPills() {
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
                    val trendsWindowMs = org.tucsoncommunity.kokoho.posture.KokohoHubClient.activeMapTrendsWindowMs(act)
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchFlightTracks(act, target = null, windowMs = trendsWindowMs) {
                        if (alive) renderLive()
                    }
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.syncHistoricalEntities(act, explicitWindowMs = trendsWindowMs) {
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

        // Secondary compact bar immediately below time window: [Sat | Heat | Airplane | Wi-Fi | 3D]
        val optionsBar = buildConsolidatedMapOptionsRow(
            context = act,
            capsuleBackground = ::capsuleBackground,
            pillHighlightDrawable = ::pillHighlightDrawable,
            pillTextColor = ::pillTextColor,
            onRefreshParent = {
                stylePills(org.tucsoncommunity.kokoho.posture.KokohoSignatures.getMapTimeWindow(act))
            },
            onToggleSatellite = {
                loadStyle()
            },
            onToggleHeat = { next ->
                map?.setBuildings3d(Prefs.mapBuildings3d(act) && !next)
                styleBuildings3dButton()
                needsImmediateCachedRender = true
                renderLive()
            },
            onToggleAircraft = { next ->
                if (!next) {
                    val cur = currentSelection
                    val isDroneSel = cur is RfMap.MapSelection.Detection && (
                        cur.agencyCode.equals("DRONE", ignoreCase = true) ||
                            cur.title.contains("Drone", ignoreCase = true)
                        )
                    if (cur is RfMap.MapSelection.Detection && !isDroneSel && rf?.isSelectedAircraftEntity(cur.entityUuid) == true) {
                        selectOnMap(null)
                    } else if (!isDroneSel && rf?.hasSelectedNonDroneFlightTrack() == true) {
                        rf?.clearNonDroneFlightTrackSelection()
                    }
                } else if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAllAircraftEnabled(act)) {
                    val cLat = lastFix?.latitude ?: map?.camera?.lat?.takeIf { kotlin.math.abs(it) > 1e-4 } ?: 32.2226
                    val cLon = lastFix?.longitude ?: map?.camera?.lon?.takeIf { kotlin.math.abs(it) > 1e-4 } ?: -110.9747
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchAmbientAircraft(
                        context = act,
                        lat = cLat,
                        lon = cLon,
                        force = true
                    ) {
                        if (alive) {
                            needsImmediateCachedRender = true
                            renderLive()
                        }
                    }
                }
                needsImmediateCachedRender = true
                renderLive()
            },
            onToggleDetections = {
                needsImmediateCachedRender = true
                renderLive()
            },
            onToggle3d = { next ->
                // Strict rule: never force-change camera orbit/tilt angle; only toggle 3D rendering when user orbits.
                map?.setBuildings3d(next)
                styleBuildings3dButton()
            },
            onToggleBoundaries = { enabled ->
                rf?.setAdminBoundariesEnabled(enabled)
                syncViewportParcels(fetchParcels = enabled)
            }
        )
        syncModeCapsuleUi = optionsBar.refreshStyles
        val milPillWrap = android.widget.LinearLayout(act).apply {
            visibility = View.GONE
            addView(android.widget.TextView(act).apply { text = "Mil" })
        }
        syncMilPillState = { milPillWrap.visibility = View.GONE }
        stopTrustStateListener?.invoke()
        stopTrustStateListener = org.tucsoncommunity.kokoho.posture.DeviceTrustManager.addTrustStateListener {
            if (alive) syncMilPillState?.invoke()
        }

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
        val secondaryRow = optionsBar.row
        secondaryRow.addView(milPillWrap)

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

    // ---- Viewport Parcel Tile Sync (strictly when Boundaries layer is ON and zoom >= 16.0) -------

    private fun syncViewportParcels(fetchParcels: Boolean) {
        val b = _binding ?: return
        pendingParcelSyncRunnable?.let { b.root.removeCallbacks(it) }
        pendingParcelSyncRunnable = null
        if (!alive || !Prefs.mapAdminBoundariesEnabled(act)) {
            rf?.syncParcelLayers()
            return
        }
        val m = map ?: return
        val cam = m.camera
        if (cam.zoom < org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.PARCEL_MIN_ZOOM) {
            rf?.syncParcelLayers()
            return
        }
        val task = Runnable {
            pendingParcelSyncRunnable = null
            val activeMap = map ?: return@Runnable
            if (!alive || !Prefs.mapAdminBoundariesEnabled(act)) return@Runnable
            val activeCam = activeMap.camera
            if (activeCam.zoom < org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.PARCEL_MIN_ZOOM) {
                rf?.syncParcelLayers()
                return@Runnable
            }
            rf?.syncParcelLayers()
            if (fetchParcels) {
                val box = activeMap.visibleBox()
                if (box != null) {
                    org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.requestParcelTilesForViewport(
                        context = act,
                        north = box.north,
                        east = box.east,
                        south = box.south,
                        west = box.west,
                        zoom = activeCam.zoom
                    ) {
                        if (alive) rf?.syncParcelLayers()
                    }
                }
            }
        }
        pendingParcelSyncRunnable = task
        b.root.postDelayed(task, if (fetchParcels) 120L else 40L)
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
        b.controls.visibility = View.GONE
        b.compactControls.visibility = View.GONE
        b.recordFab.visibility = View.GONE
        b.tracesFab.visibility = View.GONE
    }

    private fun setupSelectionFooter() {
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
    private var pendingPropertyFocus: Pair<Double, Double>? = null

    /**
     * Switches the map to a searched Property at `(lat, lon)`:
     * enables the Boundaries/Parcels layer, zooms to [PROPERTY_ZOOM_LEVEL] (`17.2`) so `z=16`
     * parcel outlines render immediately, and opens the `DroppedPoint` inspection card.
     */
    fun focusPropertyOnMap(lat: Double, lon: Double) {
        if (!lat.isFinite() || !lon.isFinite()) return
        if (alive) {
            Prefs.setMapAdminBoundariesEnabled(act, true)
            syncModeCapsuleUi?.invoke()
        }
        val m = map
        val r = rf
        if (!alive || m == null || r == null) {
            pendingPropertyFocus = lat to lon
            return
        }
        if (following) {
            following = false
            styleFollowButton()
        }
        r.setAdminBoundariesEnabled(true)
        m.jumpTo(lat, lon, PROPERTY_ZOOM_LEVEL)
        centeredOnce = true
        lastDroppedParcelLookupKey = ""
        selectOnMap(RfMap.MapSelection.DroppedPoint(lat, lon), openSubmenu = false)
        syncViewportParcels(fetchParcels = true)
    }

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
                val facLoc = org.tucsoncommunity.kokoho.posture.KokohoDirectory.locationById(act, entityUuid)
                    ?: org.tucsoncommunity.kokoho.posture.KokohoDirectory.locationById(act, normUuid)
                if (facLoc != null) {
                    RfMap.MapSelection.Facility(facLoc)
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
            }
            selectOnMap(sel, openSubmenu = false)
            renderLive()
        }
    }

    internal fun selectOnMap(sel: RfMap.MapSelection?, openSubmenu: Boolean = false) {
        currentSelection = sel
        selectionSubmenuOpen = openSubmenu && sel != null
        rf?.drawSelection(sel)
        renderSelectionFooter()
        syncSelectionBackCallback()
        fitSideButtonsSoon()
    }

    private var lastEvaluatedMapSnap: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null
    private var liveRenderJob: kotlinx.coroutines.Job? = null
    private var liveRenderPending = false
    private var needsImmediateCachedRender = true
    private var lastAmbientRefreshAtMs = 0L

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
                    Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_bug_report_submitted), Toast.LENGTH_SHORT).show()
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
                        subtitle = rs(org.tucsoncommunity.kokoho.R.string.map_just_reported, threat.agency.friendlyLabel),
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
                        ?: rs(org.tucsoncommunity.kokoho.R.string.map_field_sighting)
                    currentSelection = RfMap.MapSelection.Detection(
                        entityUuid = normUuid,
                        title = rs(org.tucsoncommunity.kokoho.R.string.map_confirmed_prefix, ag.friendlyLabel, detailTail),
                        subtitle = rs(org.tucsoncommunity.kokoho.R.string.map_reported_sighting, ag.friendlyLabel),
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
        syncSelectionBackCallback()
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
                val isSpanish = org.tucsoncommunity.kokoho.posture.KokohoLocale.isSpanish(act)
                val combinedSub = formatDetectionSelectionSubtitle(
                    threat = hit,
                    fallbackSubtitle = sel.subtitle,
                    isSpanish = isSpanish
                )
                sel.title to combinedSub
            }
            is RfMap.MapSelection.Facility -> sel.location.title to rs(org.tucsoncommunity.kokoho.R.string.map_location_subtitle, sel.location.address)
            is RfMap.MapSelection.DroppedPoint -> rs(org.tucsoncommunity.kokoho.R.string.map_dropped_point) to String.format(Locale.US, "%.5f, %.5f", sel.lat, sel.lon)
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
                contentDescription = rs(org.tucsoncommunity.kokoho.R.string.map_selection_back_cd)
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
            text = if (selectionSubmenuOpen) rs(org.tucsoncommunity.kokoho.R.string.action_submit_report) else rootTitle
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
            contentDescription = rs(org.tucsoncommunity.kokoho.R.string.map_selection_dismiss_cd)
            setOnClickListener { selectOnMap(null) }
        }
        headerRow.addView(closeBtn)
        card.addView(headerRow)

        if (sel is RfMap.MapSelection.DroppedPoint && !selectionSubmenuOpen) {
            val curZoom = droppedPointZoomOverrideForTest ?: map?.camera?.zoom ?: 0.0
            val allowParcel = curZoom >= org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.PARCEL_CARD_MIN_ZOOM
            val adminRes = org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.resolveAt(
                context = act,
                lat = sel.lat,
                lon = sel.lon,
                includeParcel = allowParcel
            )
            buildDroppedPointAdminZonesSection(act, adminRes, curZoom)?.let { section ->
                card.addView(
                    section,
                    android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (8 * density).toInt()
                    }
                )
            }
            val lookupKey = String.format(Locale.US, "%.5f,%.5f", sel.lat, sel.lon)
            if (allowParcel && adminRes.parcel == null && lastDroppedParcelLookupKey != lookupKey) {
                lastDroppedParcelLookupKey = lookupKey
                org.tucsoncommunity.kokoho.map.KokohoAdminBoundaries.requestParcelForPoint(act, sel.lat, sel.lon) { parcel ->
                    if (alive && parcel != null && currentSelection == sel && !selectionSubmenuOpen) {
                        renderSelectionFooter()
                        fitSideButtonsSoon()
                    }
                }
            }
        } else if (sel !is RfMap.MapSelection.DroppedPoint) {
            lastDroppedParcelLookupKey = ""
        }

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
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_view_details), primary = true) {
                        DeviceActions.openDetails(act, "kokoho:${sel.entityUuid}")
                    })
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_submit_report)) {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
                is RfMap.MapSelection.Facility -> {
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_view_details), primary = true) {
                        DeviceDetailActivity.openLocation(act, sel.location.id)
                    })
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_submit_report)) {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
                is RfMap.MapSelection.DroppedPoint -> {
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_submit_report), primary = true) {
                        selectionSubmenuOpen = true
                        renderSelectionFooter()
                    })
                }
            }
        } else {
            when (sel) {
                is RfMap.MapSelection.Detection -> {
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_confirm_adjust), primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.CONFIRM_ADJUST,
                            sel.entityUuid,
                            sel.agencyCode,
                            sel.lat,
                            sel.lon
                        )
                    })
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_bug_report)) {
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
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_new_sighting), primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.NEW_SIGHTING,
                            null,
                            null,
                            sel.lat,
                            sel.lon
                        )
                    })
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_bug_report)) {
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
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_new_sighting), primary = true) {
                        launchWizardFromFooter(
                            KokohoReportWizard.Mode.NEW_SIGHTING,
                            null,
                            sel.location.agencyCode,
                            sel.location.lat,
                            sel.location.lon
                        )
                    })
                    addWeighted(makeFooterButton(rs(org.tucsoncommunity.kokoho.R.string.action_bug_report)) {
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
        binding.themeButton.contentDescription = rs(
            if (dark) org.tucsoncommunity.kokoho.R.string.map_theme_dark_cd else org.tucsoncommunity.kokoho.R.string.map_theme_light_cd
        )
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
        val d = resources.displayMetrics.density
        val gap = (8 * d).toInt()
        val stackGap = (4 * d).toInt()

        // Measure only visible full-width bottom controls inside bottomPanel (excluding right-aligned sideButtons).
        var panelChildrenH = 0
        for (i in 0 until b.bottomPanel.childCount) {
            val child = b.bottomPanel.getChildAt(i)
            if (child === b.sideButtons || child.visibility != View.VISIBLE) continue
            val mlp = child.layoutParams as? ViewGroup.MarginLayoutParams
            panelChildrenH += child.height + (mlp?.topMargin ?: 0) + (mlp?.bottomMargin ?: 0)
        }
        val compactLp = b.compactControls.layoutParams as? ViewGroup.MarginLayoutParams
        val bottomClearPx = computeBottomLeftClearancePx(
            visibleBottomPanelChildrenHeightPx = panelChildrenH,
            bottomPanelPaddingBottomPx = b.bottomPanel.paddingBottom,
            compactControlsHeightPx = b.compactControls.height,
            compactControlsVisible = b.compactControls.visibility == View.VISIBLE,
            compactControlsMarginBottomPx = compactLp?.bottomMargin ?: 0,
            compactControlsTranslationY = b.compactControls.translationY,
            systemBottomInsetPx = bottomInset,
            embedded = embedded
        )

        // Keep osmCredit and scaleBar cleanly pinned at bottom-left, never colliding with top pills or bottom panels.
        val (brandW, brandH) = engine?.brandingDp ?: (0f to 0f)
        if (brandW > 0f) {
            val rowH = (brandH * d).toInt()
            engine?.placeBranding(bottomClearPx + gap, atEnd = false, bottom = true)
            if (b.root.width > 0) {
                applyOsmCreditMaxWidth(b, (b.root.width - 84 * d - brandW * d).toInt().coerceAtLeast((100 * d).toInt()))
            }
            b.osmCredit.translationX = brandW * d - b.osmCredit.left
            b.osmCredit.translationY = -(bottomClearPx + ((rowH - b.osmCredit.height) / 2).coerceAtLeast(0)).toFloat()
            b.scaleBar.translationY = -(bottomClearPx + maxOf(rowH, b.osmCredit.height) + stackGap).toFloat()
            return
        }
        if (b.root.width > 0) {
            applyOsmCreditMaxWidth(b, (b.root.width - 84 * d).toInt().coerceAtLeast((140 * d).toInt()))
        }
        b.osmCredit.translationX = 0f
        b.osmCredit.translationY = -bottomClearPx.toFloat()
        val creditH = if (b.osmCredit.visibility == View.GONE) 0 else b.osmCredit.height
        val scaleH = if (b.scaleBar.visibility == View.GONE) 0 else b.scaleBar.height
        b.scaleBar.translationY = -(bottomClearPx + creditH + stackGap).toFloat()
        engine?.placeBranding(bottomClearPx + creditH + scaleH + gap, atEnd = false, bottom = true)
    }

    private fun updateScale() {
        val m = map ?: return
        val b = _binding ?: return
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
        b.root.post { sidePending = false; if (_binding != null) { arrangeForShape(); fitCompactRow(); liftSideButtons(); fitSideButtons(); placeScaleBar(); placeGauge(); refollowForPanels() } }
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

    private fun updateGauge() = Unit

    private fun placeGauge() = Unit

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
            if (on) Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_bars_hidden_toast), Toast.LENGTH_LONG).show()
        }
        applyImmersive()
    }

    /**
     * Full screen map hiding even more: the toolbar, the status and navigation bars, the filter chips, the Record bar and the
     * status line go; the map, its round buttons, and the alert cards stay (the credit line too - it is the map's licence).
     */
    private fun applyImmersive() {
        val b = _binding ?: return
        if (embedded) return
        val on = Prefs.mapImmersive(act)
        b.fullscreenButton.setImageResource(if (on) org.tucsoncommunity.kokoho.R.drawable.ic_fullscreen_exit else org.tucsoncommunity.kokoho.R.drawable.ic_fullscreen)
        b.fullscreenButton.contentDescription = rs(
            if (on) org.tucsoncommunity.kokoho.R.string.map_show_toolbars_cd else org.tucsoncommunity.kokoho.R.string.map_hide_toolbars_cd
        )
        b.fullscreenButton.tooltipText = b.fullscreenButton.contentDescription
        act.supportActionBar?.let { if (on) it.hide() else it.show() }
        val bars = androidx.core.view.WindowCompat.getInsetsController(act.window, b.root)
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (on || Prefs.fullscreen(act)) bars.hide(WindowInsetsCompat.Type.systemBars()) else bars.show(WindowInsetsCompat.Type.systemBars())
        b.mapFilterScroll.visibility = View.GONE
        b.controls.visibility = if (on) View.GONE else View.VISIBLE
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
        (lastFix ?: knownFix())?.let { m.pushFix(steady(it)) }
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
        if (shouldRecenter(Prefs.mapAutoRecenter(act), following, true, false, if (bestFix.hasSpeed()) bestFix.speed else 0f,
                false, android.os.SystemClock.elapsedRealtime() - touchedAt, Prefs.mapRecenterSec(act) * 1000L)) setFollow(true, quiet = true)
        val m = map?.takeIf { it.puckOn } ?: return
        m.pushFix(steady(bestFix))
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
        val drives = is3d() || Prefs.mapHeadingUp(act)
        val target = if (drives) zoomFor(smoothKmh, base) else base
        val moved = kotlin.math.abs(target - lastZoomTarget) > 0.1
        if ((drives && before < 0f) || (moved && drives)) { lastZoomTarget = target; applyMode(animate = true) }
    }

    private fun onRoute(fix: Location): Location = fix

    private fun turnBoost(): Double = 0.0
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

    private fun is3d() = Prefs.map3d(act) && Prefs.mapHeadingUp(act)

    /**
     * Points the camera for the mode: following you while preserving manual pinch rotation & pitch
     * (or turning with your heading if enabled in Prefs); not following, it stays where you left it.
     */
    private fun applyMode(animate: Boolean) {
        val m = map?.takeIf { it.puckOn } ?: return
        val ms = if (animate) 1_000L else 0L
        if (!following) {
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
        if (!embedded || !following || b.map.height == 0) return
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
                if (following && m.puckOn) {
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
            b.orientationButton.contentDescription = rs(
                if (offNorthOrTilted) org.tucsoncommunity.kokoho.R.string.map_compass_rotated_cd
                else org.tucsoncommunity.kokoho.R.string.map_compass_north_cd
            )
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
            val freshest = MapGps.best(listOf(lastFix, ScanForegroundService.lastFix, systemLastKnown()))
                ?: lastFix
                ?: knownFix()
            if (freshest != null) {
                lastFix = freshest
                gpsFix = freshest
                map?.takeIf { it.puckOn }?.pushFix(steady(freshest))
            }
            if (map?.puckOn != true && !quiet) Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_waiting_gps), Toast.LENGTH_SHORT).show()
            else if (freshest == null && !quiet) Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_waiting_gps), Toast.LENGTH_SHORT).show()
        }
        applyMode(animate = true)
        styleFollowButton()
    }

    /** Amber circular highlight inside the control stack while actively locked/following, crisp slate otherwise. */
    private fun styleFollowButton() {
        val b = _binding ?: return
        val on = following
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
        b.centerButton.contentDescription = rs(
            if (on) org.tucsoncommunity.kokoho.R.string.map_follow_active_cd else org.tucsoncommunity.kokoho.R.string.map_follow_inactive_cd
        )
        b.centerButton.tooltipText = b.centerButton.contentDescription
    }

    /** The best position known before this screen's own GPS answers: the freshest precise fix from any source (see [MapGps.best]). */
    private fun knownFix(): Location? = MapGps.best(listOf(ScanForegroundService.lastFix, systemLastKnown()))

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
        if (args.containsKey(EXTRA_CENTER_LAT) || args.containsKey(EXTRA_AIRCRAFT) || args.containsKey(EXTRA_WAZE)) return
        val cam = map?.camera ?: return
        if (kotlin.math.abs(cam.lat) < 1e-4 && kotlin.math.abs(cam.lon) < 1e-4) return // it never looked anywhere
        if (startedOnWorld) return
        Prefs.saveMapView(act, cam.lat, cam.lon, MapStart.savedZoom(cam.zoom))
    }

    // ---- Lifecycle (the map engine needs every step) ------------------------------------------------

    /**
     * Pauses GL rendering and map GPS when the host switches away from `Tab.MAP`, and resumes
     * cleanly when switching back, eliminating hidden-tab GPU burn and RSS bloat while keeping
     * tab switching instantaneous.
     */
    fun setHostTabVisible(visible: Boolean) {
        if (hostTabVisible == visible) return
        hostTabVisible = visible
        if (!alive) return
        if (visible) {
            if (isResumed) {
                resumeMapActiveState()
            }
        } else {
            pauseMapActiveState()
        }
    }

    private fun resumeMapActiveState() {
        runCatching { engine?.onResume() }
        swapEngineIfChanged()
        applyMarker() // back from Settings > Map: a new marker shows at once
        startGps()
        // Precise GPS while the map is on screen, so devices land where they were heard.
        if (!mapShownNotified) {
            mapShownNotified = true
            ScanForegroundService.mapShown(act)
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
        // Returning from Details or switching to the Map tab: render cached pins immediately (< 50ms) before background evaluate()!
        selectionSubmenuOpen = false
        refreshSelectionMetadata()
        rf?.drawSelection(currentSelection)
        renderSelectionFooter()
        needsImmediateCachedRender = true
        renderLive()
    }

    private fun pauseMapActiveState() {
        saveView()
        stopGps()
        if (mapShownNotified) {
            mapShownNotified = false
            ScanForegroundService.mapHidden(act)
        }
        runCatching { engine?.onPause() }
    }

    override fun onStart() { super.onStart(); runCatching { engine?.onStart() } }

    override fun onResume() {
        super.onResume()
        if (hostTabVisible) {
            resumeMapActiveState()
        } else {
            stopGps()
            if (mapShownNotified) {
                mapShownNotified = false
                ScanForegroundService.mapHidden(act)
            }
            runCatching { engine?.onPause() }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        setHostTabVisible(!hidden)
    }

    override fun onPause() {
        if (safetyArmed) { safetyArmed = false; MapSafety.disarm(act) } // paused normally: not a crash
        pauseMapActiveState()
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
        stopTrustStateListener?.invoke(); stopTrustStateListener = null
        stopThemeListener?.invoke(); stopThemeListener = null
        pendingParcelSyncRunnable?.let { _binding?.root?.removeCallbacks(it) }
        pendingParcelSyncRunnable = null
        syncMilPillState = null
        syncModeCapsuleUi = null
        selectionBackCallback = null
        lastDroppedParcelLookupKey = ""
        stopGps()
        if (mapShownNotified) {
            mapShownNotified = false
            runCatching { ScanForegroundService.mapHidden(act) }
        }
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
            Toast.makeText(act, rs(org.tucsoncommunity.kokoho.R.string.map_no_aircraft_in_range), Toast.LENGTH_SHORT).show()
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
                DeviceFilter.CELLS -> 0
                DeviceFilter.AIRCRAFT -> org.tucsoncommunity.kokoho.online.PoliceAircraft.all().size
                DeviceFilter.RADIO, DeviceFilter.TALKGROUPS -> 0
                else -> placed.count { f.matches(it) }
            }
            chip.text = if (f == DeviceFilter.ALL || n > 0) "${f.label} $n" else f.label
        }
    }

    // ---- Live mode ----------------------------------------------------------------

    internal fun renderImmediateCachedPass(): Boolean {
        if (!alive || _binding == null) return false
        val r = rf ?: return false
        if (!r.map.styleLoaded) return false
        val fastSnap = lastEvaluatedMapSnap
            ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(act)
            ?: return false
        applyLiveSnapshotOnMain(
            DeviceRegistry.snapshot(),
            fastSnap,
            org.tucsoncommunity.kokoho.posture.MapTrackProjector.latestProjectedTracks
        )
        return true
    }

    private fun maybeRefreshAmbientAircraft(force: Boolean = false) {
        if (!alive || _binding == null) return
        if (!org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAllAircraftEnabled(act)) return
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastAmbientRefreshAtMs < 15_000L) return
        lastAmbientRefreshAtMs = nowMs
        val cLat = lastFix?.latitude ?: map?.camera?.lat?.takeIf { kotlin.math.abs(it) > 1e-4 } ?: 32.2226
        val cLon = lastFix?.longitude ?: map?.camera?.lon?.takeIf { kotlin.math.abs(it) > 1e-4 } ?: -110.9747
        org.tucsoncommunity.kokoho.posture.KokohoHubClient.fetchAmbientAircraft(
            context = act,
            lat = cLat,
            lon = cLon,
            force = force
        ) { records ->
            if (alive && records.isNotEmpty()) {
                needsImmediateCachedRender = true
                renderLive()
            }
        }
    }

    private fun renderLive() {
        if (!alive) return
        maybeRefreshAmbientAircraft(force = false)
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
                if (!alive) return@launch
                val appCtx = act.applicationContext
                val (cands, selTrk, selEnt) = rf?.trackProjectionInputs() ?: Triple(emptyList(), null, null)
                val (devices, snap, projected) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    org.tucsoncommunity.kokoho.posture.KokohoDirectory.ensureLoaded(appCtx)
                    val devs = DeviceRegistry.snapshot()
                    val s = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(appCtx)
                    val proj = org.tucsoncommunity.kokoho.posture.MapTrackProjector.projectTracks(
                        context = appCtx,
                        snap = s,
                        cachedTracks = cands,
                        selectedTrackUuid = selTrk,
                        selectedEntityId = selEnt,
                        nowMs = s.evaluatedAtMs
                    )
                    Triple(devs, s, proj)
                }
                if (!alive || _binding == null) return@launch
                lastEvaluatedMapSnap = snap
                needsImmediateCachedRender = false
                applyLiveSnapshotOnMain(devices, snap, projected)
            } while (liveRenderPending && alive)
        }
    }

    private fun applyLiveSnapshotOnMain(
        devices: List<DeviceRegistry.Snapshot>,
        snap: org.tucsoncommunity.kokoho.posture.PostureSnapshot,
        projectedTracks: org.tucsoncommunity.kokoho.posture.MapTrackProjector.ProjectedMapTracks? = null
    ) {
        if (!alive || _binding == null) return
        var drawn = emptyList<MapPin>()
        rf?.let { r -> r.safe("live") { drawn = r.drawLive(devices, snap, projectedTracks) } }
        updateFilterCounts(devices)

        val positioned = devices.count { it.place != null }
        val status = when {
            !ScanForegroundService.isRunning -> null
            positioned == 0 -> rs(org.tucsoncommunity.kokoho.R.string.map_scanning_waiting_gps)
            embedded -> null
            else -> rs(org.tucsoncommunity.kokoho.R.string.map_scanning_on_map, drawn.size) +
                if (filter != DeviceFilter.ALL) " " + rs(org.tucsoncommunity.kokoho.R.string.map_scanning_filter_only, filter.label) else ""
        }
        val lines = listOfNotNull(status)
        val text = lines.joinToString("\n")
        binding.statusText.text = text
        binding.statusText.maxLines = if (embedded) lines.size.coerceAtLeast(1) else Int.MAX_VALUE
        binding.statusText.ellipsize = if (embedded) android.text.TextUtils.TruncateAt.END else null
        val noRoom = embedded && rowCrowdsStatus(lines.size)
        binding.statusText.visibility = if (text.isEmpty() || noRoom || immersive) View.GONE else View.VISIBLE
        downloadShown = false
        binding.statusDismiss.visibility = View.GONE
        binding.statusText.setPaddingRelative(binding.statusText.paddingStart, binding.statusText.paddingTop,
            (12 * resources.displayMetrics.density).toInt(), binding.statusText.paddingBottom)
        binding.statusText.background.mutate().setTint(0xCC0B5C63.toInt())
    }

    /** Tells the running service to refresh its location updates. */
    private fun refreshServiceLocation() {
        if (!ScanForegroundService.isRunning) return
        runCatching {
            act.startService(Intent(act, ScanForegroundService::class.java).setAction(ScanForegroundService.ACTION_REFRESH_LOCATION))
        }
    }

    // ---- Menu ---------------------------------------------------------------------------

    /** Full screen: the action bar's menu. */
    private fun setupMenu() {
        if (embedded) return
        act.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) = addMenuItems(menu)
            override fun onMenuItemSelected(menuItem: MenuItem) = onMenuItem(menuItem.itemId)
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    private fun addMenuItems(menu: Menu) {
        // The map's options live in Settings > Map.
        menu.add(0, 12, 0, rs(org.tucsoncommunity.kokoho.R.string.map_settings_menu)).apply {
            setIcon(org.tucsoncommunity.kokoho.R.drawable.ic_settings)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
    }

    private fun onMenuItem(itemId: Int): Boolean {
        return when (itemId) {
            12 -> { openMapSettings(); true }
            else -> false
        }
    }
}

/** "1 device" / "3 devices". */
internal fun devicesLabel(n: Int) = if (n == 1) "1 device" else "$n devices"
