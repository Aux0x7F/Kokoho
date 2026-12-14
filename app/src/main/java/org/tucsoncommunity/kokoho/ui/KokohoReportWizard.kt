package org.tucsoncommunity.kokoho.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer
import org.tucsoncommunity.kokoho.posture.CaptureCvPolicy
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.PanicAlertManager
import org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Converged Report Wizard Modal (Parity across Hub /dashboard, /app, and Android APK).
 * Backed by the single-source `assets/kokoho_report_catalog.json`.
 *
 * Modes:
 *  - `CONFIRM_ADJUST`: Confirm or adjust an existing detection/entity (Civilian/benign absorbs False Positive)
 *  - `NEW_SIGHTING`: New sighting from dropped map pin or top-level Submit Report
 *  - `BUG_REPORT`: App / map / detection bug report
 */
object KokohoReportWizard {

    enum class Mode(val headerTitleEn: String, val headerTitleEs: String) {
        CONFIRM_ADJUST("Confirm / Adjust", "Confirmar / Ajustar"),
        NEW_SIGHTING("New Sighting", "Nuevo Avistamiento"),
        BUG_REPORT("Bug Report", "Reporte de Error")
    }

    private enum class LocationTab(val id: String, val en: String, val es: String) {
        COORDS("COORDS", "Coords", "Coords"),
        CROSS_STREETS("CROSS_STREETS", "Cross-streets", "Cruce"),
        ADDRESS("ADDRESS", "Address", "Direccion")
    }

    private val QUICK_STATES = listOf("AZ", "NM", "CA", "TX", "US", "SO", "MX")
    private val BUG_CATEGORIES = listOf(
        "MAP" to "Map",
        "DETECTION" to "Detection",
        "MISSED_DETECTION" to "Missed Detection",
        "FALSE_POSITIVE" to "False Positive",
        "UI" to "App / UI",
        "OTHER" to "Other"
    )
    internal const val MAX_PHOTOS = 6

    fun normalizePlateState(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9]"), "").uppercase(Locale.US)
        if (cleaned.isEmpty()) return "AZ"
        return when (cleaned) {
            "FED", "FEDERAL", "GOV", "GSA", "USGOV", "US" -> "US"
            "SON", "SONORA", "SO" -> "SO"
            "MEX", "MEXICO", "MX" -> "MX"
            else -> cleaned.take(2)
        }
    }

    private fun dp(act: AppCompatActivity, v: Int): Int =
        (v * act.resources.displayMetrics.density).toInt()

    private fun t(act: AppCompatActivity, en: String, es: String): String =
        KokohoLocale.t(act, en, es)

    private fun formatCoords(lat: Double?, lon: Double?): String {
        if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite()) return ""
        return String.format(Locale.US, "%.5f, %.5f", lat, lon)
    }

    private fun makeSectionLabel(act: AppCompatActivity, text: String): TextView = TextView(act).apply {
        this.text = text.uppercase(Locale.US)
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.04f
        setTextColor(KokohoJourneyUi.accentFill(act))
        setPadding(0, dp(act, 10), 0, dp(act, 4))
    }

    private fun makeSubLabel(act: AppCompatActivity, text: String): TextView = TextView(act).apply {
        this.text = text
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(KokohoJourneyUi.inkPrimary(act))
        setPadding(0, dp(act, 6), 0, dp(act, 2))
    }

    private fun makeInput(act: AppCompatActivity, hint: String, initial: String, singleLine: Boolean = true): EditText =
        EditText(act).apply {
            this.hint = hint
            setText(initial)
            textSize = 14f
            isSingleLine = singleLine
            setTextColor(KokohoJourneyUi.inkPrimary(act))
            setHintTextColor(KokohoJourneyUi.inkMuted(act))
            setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10))
            background = KokohoJourneyUi.cardDrawable(
                act,
                KokohoJourneyUi.surfaceCard(act),
                KokohoJourneyUi.borderSubtle(act),
                10
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(act, 6) }
        }

    private fun makePill(
        act: AppCompatActivity,
        label: String,
        selected: Boolean = false,
        custom: Boolean = false,
        onClick: () -> Unit
    ): TextView = TextView(act).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(act, 11), dp(act, 6), dp(act, 11), dp(act, 6))
        val fill = when {
            custom -> 0xFF0284C7.toInt()
            selected -> KokohoJourneyUi.accentFill(act)
            else -> KokohoJourneyUi.surfaceCard(act)
        }
        val stroke = when {
            custom -> 0xFF7DD3FC.toInt()
            selected -> if (KokohoJourneyUi.isDarkUi(act)) 0xFFFDE68A.toInt() else 0xFFB45309.toInt()
            else -> KokohoJourneyUi.borderSubtle(act)
        }
        val ink = when {
            custom -> Color.WHITE
            selected -> KokohoJourneyUi.onAccentFill(act)
            else -> KokohoJourneyUi.inkPrimary(act)
        }
        background = KokohoJourneyUi.pillDrawable(act, fill, stroke, radiusDp = 999)
        setTextColor(ink)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(act, 6)
            bottomMargin = dp(act, 6)
        }
        setOnClickListener { onClick() }
    }

    private fun populateWrapRows(act: AppCompatActivity, container: LinearLayout, views: List<View>) {
        container.removeAllViews()
        if (views.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val maxRowWidth = (act.resources.displayMetrics.widthPixels * 0.82f).toInt().coerceAtLeast(dp(act, 240))
        var curRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        var rowW = 0
        container.addView(curRow)
        for (v in views) {
            v.measure(
                View.MeasureSpec.makeMeasureSpec(maxRowWidth, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val vw = v.measuredWidth + dp(act, 6)
            if (rowW > 0 && rowW + vw > maxRowWidth) {
                curRow = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                container.addView(curRow)
                rowW = 0
            }
            curRow.addView(v)
            rowW += vw
        }
    }

    internal data class EntityPrefill(
        val subjectKind: String,
        val catalogMake: String,
        val catalogModel: String,
        val catalogVersion: String,
        val catalogAirframe: String,
        val catalogIcao: String,
        val plateNumber: String,
        val plateState: String,
        val partialPlate: Boolean,
        val vehicleNumber: String,
        val vehicleYear: String,
        val vehicleColor: String,
        val ownerName: String,
        val aircraftTail: String,
        val aircraftCallsign: String,
        val droneSerial: String,
        val agentName: String,
        val agentRole: String,
        val badgeNumber: String,
        val addressText: String,
        val lat: Double?,
        val lon: Double?
    )

    internal fun resolveEntityPrefill(
        validSubjIds: Set<String>,
        existing: WitnessReportRecord?,
        threat: org.tucsoncommunity.kokoho.posture.EvaluatedThreat?,
        derivedCard: org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo?,
        ambientAir: org.tucsoncommunity.kokoho.posture.KokohoHubClient.AmbientAircraftRecord? = null,
        extraFacets: List<String> = emptyList(),
        trendSummary: org.tucsoncommunity.kokoho.posture.KokohoHubClient.CachedTrendSummary? = null,
        isAirborneHint: Boolean = false,
        isDroneHint: Boolean = false,
        isFacilityHint: Boolean = false,
        droppedLat: Double? = null,
        droppedLon: Double? = null
    ): EntityPrefill {
        val allFacets = ArrayList<String>().apply {
            threat?.evidenceSources?.forEach { add(it.facetKey) }
            addAll(extraFacets)
            trendSummary?.primaryFacetKey?.takeIf { it.isNotBlank() }?.let { add(it) }
            derivedCard?.constituentEmitterKeys?.let { addAll(it) }
            derivedCard?.evidenceDescriptors?.forEach { add(it.facetKey) }
        }
        fun facetValue(vararg prefixes: String): String {
            for (f in allFacets) {
                val ft = f.trim()
                val fl = ft.lowercase(Locale.US)
                for (p in prefixes) {
                    if (fl.startsWith(p)) {
                        val v = ft.substring(p.length).trim()
                        if (v.isNotEmpty()) return v
                    }
                }
            }
            return ""
        }

        val whatUp = (threat?.whatCode ?: trendSummary?.whatCode)?.trim()?.uppercase(Locale.US).orEmpty()
        val hasUasFacet = allFacets.any { it.startsWith("uas:", ignoreCase = true) }
        val hasAdsbFacet = allFacets.any {
            it.startsWith("adsb:", ignoreCase = true) ||
                it.startsWith("icao:", ignoreCase = true) ||
                it.startsWith("air:", ignoreCase = true)
        }
        val isDrone = isDroneHint ||
            threat?.isDrone == true ||
            whatUp == "DRONE" ||
            hasUasFacet ||
            derivedCard?.subjectKindHint.equals("DRONE", ignoreCase = true)
        val isAirborne = !isDrone && (
            isAirborneHint ||
                threat?.isAircraft == true ||
                ambientAir != null ||
                whatUp in setOf("AIRCRAFT", "HELICOPTER", "FIXED_WING", "UAS") ||
                hasAdsbFacet ||
                derivedCard?.subjectKindHint.equals("AIRCRAFT", ignoreCase = true) ||
                !derivedCard?.derivedIcaoType.isNullOrBlank() ||
                !derivedCard?.derivedCallsign.isNullOrBlank()
            )
        val isFacility = !isDrone && !isAirborne && (
            isFacilityHint ||
                whatUp == "FACILITY" ||
                derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true)
            )

        val exSubj = existing?.subjectKind?.trim()?.uppercase(Locale.US)?.takeIf { it in validSubjIds }
        val cardSubj = derivedCard?.subjectKindHint?.trim()?.uppercase(Locale.US)?.takeIf { it in validSubjIds }
        val subjectKind = when {
            exSubj != null && !(exSubj == "VEHICLE" && (isAirborne || isDrone || isFacility)) -> exSubj
            isFacility -> "FACILITY"
            isDrone -> "DRONE"
            isAirborne -> "AIRCRAFT"
            cardSubj != null -> cardSubj
            !existing?.accessoryKind.isNullOrBlank() -> "ACCESSORY"
            else -> "VEHICLE"
        }

        val activePlateRaw = threat?.activePlate?.trim().orEmpty()
        var parsedPlateState = ""
        var parsedPlateNum = ""
        if (activePlateRaw.isNotEmpty()) {
            val parts = activePlateRaw.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[0].length in 2..3 && parts[0].all { it.isLetter() }) {
                parsedPlateState = normalizePlateState(parts[0])
                parsedPlateNum = parts[1].trim().uppercase(Locale.US)
            } else {
                parsedPlateNum = activePlateRaw.uppercase(Locale.US)
            }
        }

        val catalogMake = listOf(
            existing?.vehicleMake,
            derivedCard?.derivedMake,
            ambientAir?.make
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        val catalogModel = listOf(
            existing?.vehicleModel,
            derivedCard?.derivedModel,
            ambientAir?.model
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        val catalogVersion = existing?.vehicleVersion?.trim().orEmpty()
        val catalogAirframe = existing?.vehicleBodyType?.trim().orEmpty()
        val catalogIcao = listOf(
            existing?.icaoType,
            derivedCard?.derivedIcaoType,
            ambientAir?.icaoType,
            facetValue("air:model:", "air:type:").takeIf { it.length <= 8 && it.all(Char::isLetterOrDigit) }
        ).firstOrNull { !it.isNullOrBlank() }?.trim()?.uppercase(Locale.US).orEmpty()

        val ownerName = listOf(
            existing?.ownerName,
            derivedCard?.derivedOwner,
            ambientAir?.owner,
            facetValue("air:owner:")
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

        val rawIdent = listOf(
            derivedCard?.derivedIdentifier,
            ambientAir?.tail,
            facetValue("adsb:tail:")
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
        val aircraftTail = listOf(
            if (subjectKind == "AIRCRAFT") existing?.vehicleNumber else null,
            ambientAir?.tail,
            facetValue("adsb:tail:"),
            rawIdent.takeIf { subjectKind == "AIRCRAFT" && !it.startsWith("ICAO ", ignoreCase = true) }
        ).firstOrNull { !it.isNullOrBlank() }?.trim()?.uppercase(Locale.US).orEmpty()

        val aircraftCallsign = listOf(
            existing?.callsign,
            derivedCard?.derivedCallsign,
            ambientAir?.callsign,
            facetValue("air:callsign:", "adsb:callsign:", "call:")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()?.uppercase(Locale.US).orEmpty()

        val droneSerial = listOf(
            if (subjectKind == "DRONE") existing?.vehicleNumber else null,
            facetValue("uas:id:", "uas:rid:"),
            derivedCard?.derivedIdentifier?.takeIf { subjectKind == "DRONE" }
        ).firstOrNull { !it.isNullOrBlank() }?.trim()?.uppercase(Locale.US).orEmpty()

        val plateNumber = existing?.plateNumber?.trim()?.takeIf { it.isNotEmpty() } ?: parsedPlateNum
        val plateState = existing?.plateState?.trim()?.takeIf { it.isNotEmpty() }
            ?: parsedPlateState.ifBlank { "AZ" }
        val vehicleNumber = if (subjectKind == "VEHICLE") existing?.vehicleNumber?.trim().orEmpty() else ""

        val addressText = if (existing?.locationMode.equals("ADDRESS", true)) {
            existing?.location.orEmpty()
        } else {
            existing?.suiteOrAddress.orEmpty()
        }

        return EntityPrefill(
            subjectKind = subjectKind,
            catalogMake = catalogMake,
            catalogModel = catalogModel,
            catalogVersion = catalogVersion,
            catalogAirframe = catalogAirframe,
            catalogIcao = catalogIcao,
            plateNumber = plateNumber,
            plateState = plateState,
            partialPlate = existing?.partialPlate ?: false,
            vehicleNumber = vehicleNumber,
            vehicleYear = existing?.vehicleYear?.trim().orEmpty(),
            vehicleColor = existing?.vehicleColor?.trim().orEmpty(),
            ownerName = ownerName,
            aircraftTail = aircraftTail,
            aircraftCallsign = aircraftCallsign,
            droneSerial = droneSerial,
            agentName = existing?.agentName?.trim().orEmpty(),
            agentRole = existing?.titleOrRole?.trim().orEmpty(),
            badgeNumber = existing?.badgeNumber?.trim().orEmpty(),
            addressText = addressText,
            lat = droppedLat ?: existing?.lat ?: threat?.lat ?: trendSummary?.estimatedLat?.takeIf { it.isFinite() } ?: ambientAir?.lat?.takeIf { it.isFinite() },
            lon = droppedLon ?: existing?.lon ?: threat?.lon ?: trendSummary?.estimatedLon?.takeIf { it.isFinite() } ?: ambientAir?.lon?.takeIf { it.isFinite() }
        )
    }

    /** Redirects legacy suspicion survey bubble clicks cleanly into unified `Confirm / Adjust`. */
    fun openSuspicionSurveyModal(
        activity: AppCompatActivity,
        entityUuid: String,
        initialAgency: KokohoAgency?,
        lat: Double?,
        lon: Double?,
        isAirborneHint: Boolean = false,
        isDroneHint: Boolean = false,
        initialDerivedCard: org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo? = null,
        initialObservedAtMs: Long? = null,
        onSaved: () -> Unit = {}
    ) {
        open(
            activity = activity,
            mode = Mode.CONFIRM_ADJUST,
            existingEntityUuid = entityUuid,
            initialAgency = initialAgency,
            droppedLat = lat,
            droppedLon = lon,
            isAirborneHint = isAirborneHint,
            isDroneHint = isDroneHint,
            initialDerivedCard = initialDerivedCard,
            initialObservedAtMs = initialObservedAtMs,
            onSubmitted = { onSaved() }
        )
    }

    fun openGenericBugReportModal(activity: AppCompatActivity): android.app.Dialog {
        return open(
            activity = activity,
            mode = Mode.BUG_REPORT,
            existingEntityUuid = null,
            initialAgency = null,
            droppedLat = null,
            droppedLon = null,
            onSubmitted = {}
        )
    }

    fun open(
        activity: AppCompatActivity,
        mode: Mode,
        existingEntityUuid: String? = null,
        initialAgency: KokohoAgency? = null,
        droppedLat: Double? = null,
        droppedLon: Double? = null,
        requestPickPhoto: (((String) -> Unit) -> Unit)? = null,
        panicId: String? = null,
        isAirborneHint: Boolean = false,
        isDroneHint: Boolean = false,
        isFacilityHint: Boolean = false,
        initialDerivedCard: org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo? = null,
        initialPhotos: List<String> = emptyList(),
        initialPhotoThumbUrls: List<String> = emptyList(),
        initialCaptureCv: org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer.CaptureCvResult? = null,
        initialCaptureLos: org.tucsoncommunity.kokoho.posture.CaptureLosMatcher.LosCandidate? = null,
        initialCaptureMetadataJson: String? = null,
        initialObservedAtMs: Long? = null,
        allowFastSkipSubmit: Boolean = false,
        onSubmitted: (entityKey: String) -> Unit
    ): android.app.Dialog {
        val cat = KokohoReportCatalog.load(activity)
        val modalWidthPx = (activity.resources.displayMetrics.widthPixels * 0.93f).toInt()
        val dialog = KokohoJourneyUi.createCustomModal(activity)

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = modalWidthPx
            background = KokohoJourneyUi.cardDrawable(
                activity,
                KokohoJourneyUi.surfaceBg(activity),
                KokohoJourneyUi.borderStrong(activity),
                18
            )
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
        }

        // Header
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val titleTv = TextView(activity).apply {
            text = t(activity, mode.headerTitleEn, mode.headerTitleEs)
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Cancel"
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

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(activity, 2), 0, dp(activity, 8))
        }
        scroll.addView(body)
        outer.addView(scroll)

        if (mode == Mode.BUG_REPORT) {
            populateBugReportModal(activity, dialog, outer, body, existingEntityUuid, droppedLat, droppedLon, onSubmitted)
            dialog.setContentView(outer, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
            dialog.show()
            dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            return dialog
        }

        // === INITIALIZE UNIFIED STATE ===
        val targetUuid = existingEntityUuid?.let { KokohoSignatures.normalizeEntityId(it) }
            ?: KokohoPostureEngine.deterministicUuidV5(
                "sighting:${droppedLat ?: 0.0}:${droppedLon ?: 0.0}:${System.currentTimeMillis()}"
            )
        val existing = existingEntityUuid?.let { KokohoSignatures.getWitnessReport(activity, it, approvedOnly = false) }
        val threat = existingEntityUuid?.let { KokohoPostureEngine.findThreatByUuid(activity, it) }
        val trendSummary = existingEntityUuid?.let { org.tucsoncommunity.kokoho.posture.KokohoHubClient.trendSummaryForEntity(it) }
        val trendFacets = existingEntityUuid?.let { org.tucsoncommunity.kokoho.posture.KokohoHubClient.facetsForEntity(it) }.orEmpty()
        val derivedCard = initialDerivedCard
            ?: threat?.derivedCard
            ?: existingEntityUuid?.let { org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.findEntity(it)?.derivedCard }
            ?: existingEntityUuid?.let { org.tucsoncommunity.kokoho.posture.KokohoHubClient.derivedCardForEntity(it) }

        val initAgencyCode = existing?.agencyCode?.takeIf { it.isNotBlank() }
            ?: initialAgency?.id
            ?: threat?.agency?.id
            ?: trendSummary?.category
            ?: ""
        val agUp = initAgencyCode.trim().uppercase(Locale.US)
        val selectedPills = ArrayList<String>()
        fun normalizeRawToken(raw: String): String = when (raw.trim().uppercase(Locale.US)) {
            "FED_DHS", "DHS_INTEROP" -> "DHS"
            "DHS_ICE" -> "ICE"
            "DHS_CBP" -> "CBP"
            "DHS_HSI" -> "HSI"
            "DHS_AMO" -> "AMO"
            "DHS_FPS" -> "FPS"
            "FED_DOJ" -> "DOJ"
            "LOCAL_LE" -> "Local LE"
            "STATE_POLICE" -> "State Police"
            "COUNTY_SHERIFF", "SHERIFF" -> "Sheriff"
            "PCSO" -> "PCSD"
            "CITY_POLICE", "POLICE" -> "Police"
            "CAMPUS_POLICE", "UAPD" -> "UAPD"
            "OCCUPYING_FORCE" -> "Occupying Force"
            "FEDERAL" -> "Federal"
            "FIRE", "SAR", "FIRE/EMS", "EMS" -> "Firefighter/EMS"
            "MILITARY" -> "Military"
            "CIVILIAN" -> "Civilian"
            "COMMERCIAL" -> "Commercial"
            else -> raw.trim()
        }
        fun addNormalizedPills(rawList: List<String>) {
            for (raw in rawList) {
                val up = raw.trim().uppercase(Locale.US)
                if (up.isEmpty() || up == "UNKNOWN" || up == "SUSPICIOUS" || up == "UNATTRIBUTED") continue
                val clean = normalizeRawToken(raw)
                val hit = cat.childToParent[clean.lowercase(Locale.US)]
                if (hit != null) {
                    if (hit.first !in selectedPills) selectedPills += hit.first
                    if (hit.second !in selectedPills) selectedPills += hit.second
                } else if (clean !in selectedPills) {
                    selectedPills += clean
                }
            }
        }
        if (agUp != "SUSPICIOUS" && agUp != "UNKNOWN" && agUp != "DRONE") {
            val fromExisting = existing?.agencyPills?.takeIf { it.isNotEmpty() }
                ?: derivedCard?.agencyPillsHint?.takeIf { it.isNotEmpty() }
                ?: KokohoReportCatalog.pillsForAgencyCode(initAgencyCode)
            addNormalizedPills(fromExisting)
        }

        var suspicionRating = existing?.suspicionRating?.let { KokohoReportCatalog.snapSuspicionRating(it) }
            ?: KokohoReportCatalog.defaultSuspicionForPills(cat, selectedPills)
        var confidencePct = existing?.confidencePct ?: 85

        val validSubjIds = cat.subjectKinds.map { it.id }.toSet()
        val matchedAmbientAir = run {
            val hexCand = threat?.aircraftHex?.trim()?.uppercase(Locale.US)
                ?: derivedCard?.constituentEmitterKeys?.firstNotNullOfOrNull { k ->
                    val u = k.trim().uppercase(Locale.US)
                    when {
                        u.startsWith("ADSB:ICAO:") -> u.removePrefix("ADSB:ICAO:")
                        u.startsWith("ICAO:") -> u.removePrefix("ICAO:")
                        else -> null
                    }
                }
            val tailCand = derivedCard?.derivedIdentifier?.trim()?.uppercase(Locale.US)
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.cachedAmbientAircraft().firstOrNull { ac ->
                (!hexCand.isNullOrBlank() && ac.hex.equals(hexCand, ignoreCase = true)) ||
                    (!tailCand.isNullOrBlank() && ac.tail.equals(tailCand, ignoreCase = true))
            }
        }
        val prefill = resolveEntityPrefill(
            validSubjIds = validSubjIds,
            existing = existing,
            threat = threat,
            derivedCard = derivedCard,
            ambientAir = matchedAmbientAir,
            extraFacets = trendFacets,
            trendSummary = trendSummary,
            isAirborneHint = isAirborneHint,
            isDroneHint = isDroneHint,
            isFacilityHint = isFacilityHint,
            droppedLat = droppedLat,
            droppedLon = droppedLon
        )

        var subjectKind = prefill.subjectKind
        var catalogMake = prefill.catalogMake.ifBlank {
            initialCaptureLos?.aircraftMake?.takeIf { it.isNotBlank() }
                ?: initialCaptureCv?.vehicleMake.orEmpty()
        }
        var catalogModel = prefill.catalogModel.ifBlank {
            initialCaptureLos?.aircraftModel?.takeIf { it.isNotBlank() }
                ?: initialCaptureCv?.vehicleModel.orEmpty()
        }
        var catalogVersion = prefill.catalogVersion
        var catalogAirframe = prefill.catalogAirframe.ifBlank {
            initialCaptureCv?.vehicleBodyType?.takeIf { it.isNotBlank() && !it.equals("Vehicle", ignoreCase = true) }.orEmpty()
        }
        var catalogIcao = prefill.catalogIcao.ifBlank { initialCaptureLos?.aircraftIcaoType.orEmpty() }
        val customTags = ArrayList<String>().apply { existing?.customTags?.let { addAll(it) } }
        var catalogQuery = ""

        var plateNumber = prefill.plateNumber.ifBlank { initialCaptureCv?.plateText.orEmpty() }
        var plateState = prefill.plateState
        var partialPlate = prefill.partialPlate
        var vehicleNumber = prefill.vehicleNumber
        var vehicleYear = prefill.vehicleYear.ifBlank { initialCaptureCv?.vehicleYear.orEmpty() }
        var vehicleColor = prefill.vehicleColor.ifBlank { initialCaptureCv?.dominantColor.orEmpty() }
        var ownerName = prefill.ownerName.ifBlank { initialCaptureLos?.aircraftOwner.orEmpty() }
        var aircraftTail = prefill.aircraftTail.ifBlank { initialCaptureLos?.aircraftTail.orEmpty() }
        var aircraftCallsign = prefill.aircraftCallsign.ifBlank { initialCaptureLos?.aircraftCallsign.orEmpty() }
        var droneSerial = prefill.droneSerial
        var agentName = prefill.agentName
        var agentRole = prefill.agentRole
        var badgeNumber = prefill.badgeNumber
        var accessoryKind = existing?.accessoryKind?.takeIf { it.isNotBlank() }
            ?: KokohoReportCatalog.accessoryTypesForPills(cat, selectedPills).firstOrNull().orEmpty()

        val initLat = prefill.lat
        val initLon = prefill.lon
        var coordsText = formatCoords(initLat, initLon)
        var crossStreetsText = if (existing?.locationMode.equals("CROSS_STREETS", true)) existing?.location.orEmpty() else ""
        var addressText = prefill.addressText
        var includeAmbientContext = true
        var locationTab = when {
            coordsText.isNotBlank() -> LocationTab.COORDS
            addressText.isNotBlank() -> LocationTab.ADDRESS
            crossStreetsText.isNotBlank() -> LocationTab.CROSS_STREETS
            else -> LocationTab.COORDS
        }

        var notesText = existing?.notes.orEmpty()
        val attachedPhotos = ArrayList<String>()
        val attachedPhotoThumbs = ArrayList<String>()
        existing?.allPhotos()?.forEach { p ->
            if (p.isNotBlank() && p !in attachedPhotos && attachedPhotos.size < MAX_PHOTOS) {
                attachedPhotos += p
                attachedPhotoThumbs += ""
            }
        }
        initialPhotos.forEachIndexed { idx, p ->
            if (p.isNotBlank() && p !in attachedPhotos && attachedPhotos.size < MAX_PHOTOS) {
                attachedPhotos += p
                attachedPhotoThumbs += initialPhotoThumbUrls.getOrNull(idx).orEmpty()
            }
        }

        // Plate-DB reconciliation state (populated on wizard open and live when user edits plate)
        var activePlateReconcile: CaptureCvPolicy.PlateDbReconcileResult? = null
        var lastAppliedReconcileKey: String? = null
        var activePlateDbBanner: TextView? = null
        var activeVehNumInp: EditText? = null
        var activeColorInp: EditText? = null
        var activeStateInp: EditText? = null
        var activeRefreshCatalogPills: (() -> Unit)? = null
        var suppressPlateReconcileWatchers = false

        fun styleAndRenderPlateDbBanner(banner: TextView, res: CaptureCvPolicy.PlateDbReconcileResult?) {
            when (res?.status) {
                CaptureCvPolicy.PlateDbReconcileStatus.MATCH_CONSISTENT -> {
                    val vehPart = if (res.resolvedVehicleNumber.isNotBlank()) " · Veh #${res.resolvedVehicleNumber}" else ""
                    val agencyLbl = res.resolvedAgencyLabel.ifBlank { "Matched" }
                    banner.text = t(
                        activity,
                        "Plate DB match: $agencyLbl$vehPart",
                        "Coincidencia de placa: $agencyLbl$vehPart"
                    )
                    val agColor = KokohoAgency.fromCode(res.resolvedAgencyCode)?.mapColorArgb ?: 0xFF10B981.toInt()
                    val bgFill = (0x24 shl 24) or (agColor and 0x00FFFFFF)
                    banner.background = KokohoJourneyUi.cardDrawable(activity, bgFill, agColor, 10)
                    banner.setTextColor(if (KokohoJourneyUi.isDarkUi(activity)) 0xFFECFDF5.toInt() else 0xFF065F46.toInt())
                    banner.visibility = View.VISIBLE
                }
                CaptureCvPolicy.PlateDbReconcileStatus.MATCH_VEHICLE_CONFLICT -> {
                    val dbDesc = res.dbVehicleSummary.ifBlank { res.resolvedAgencyLabel.ifBlank { "DB vehicle" } }
                    val obsDesc = res.observedVehicleSummary.ifBlank { "different vehicle" }
                    banner.text = t(
                        activity,
                        "Plate matches DB ($dbDesc), but camera observed $obsDesc. Keeping observed details.",
                        "La placa coincide con BD ($dbDesc), pero la camara observo $obsDesc. Se mantienen los datos observados."
                    )
                    banner.background = KokohoJourneyUi.cardDrawable(activity, 0x29F97316, 0xFFF97316.toInt(), 10)
                    banner.setTextColor(if (KokohoJourneyUi.isDarkUi(activity)) 0xFFFED7AA.toInt() else 0xFF9A3412.toInt())
                    banner.visibility = View.VISIBLE
                }
                else -> {
                    banner.visibility = View.GONE
                }
            }
        }

        // ============================================================
        // SECTION 1: AFFILIATION (Pills + Suspicion Slider + Confidence)
        // ============================================================
        val hasIntel = DeviceTrustManager.hasIntelligenceAccess(activity)
        body.addView(makeSectionLabel(activity, t(activity, "1. Affiliation", "1. Afiliacion")))

        val selectedAffContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(selectedAffContainer)

        val affFilterInput = makeInput(
            activity,
            if (hasIntel) {
                t(activity, "Filter affiliation (Civilian, DHS, ICE, CBP, Sheriff, Police, Military...)", "Filtrar afiliacion (Civilian, DHS, ICE, CBP, Sheriff, Policia, Militar...)")
            } else {
                t(activity, "Filter affiliation (Civilian, DHS, ICE, CBP, Sheriff, Police...)", "Filtrar afiliacion (Civilian, DHS, ICE, CBP, Sheriff, Policia...)")
            },
            ""
        )
        body.addView(affFilterInput)

        val candidateAffContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(candidateAffContainer)

        val affHintBanner = TextView(activity).apply {
            textSize = 12f
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 6) }
            visibility = View.GONE
        }
        body.addView(affHintBanner)

        // Snapping Suspicion Rating Slider
        val suspHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 4), 0, dp(activity, 2))
        }
        val suspTitleTv = TextView(activity).apply {
            text = t(activity, "Suspicion Rating:", "Nivel de Sospecha:")
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val suspValueTv = TextView(activity).apply {
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        suspHeaderRow.addView(suspTitleTv)
        suspHeaderRow.addView(suspValueTv)
        body.addView(suspHeaderRow)

        val suspSeek = SeekBar(activity).apply {
            max = (cat.suspicionLevels.size - 1).coerceAtLeast(1)
            progress = KokohoReportCatalog.suspicionIndexFromValue(cat, suspicionRating)
            thumbTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            progressTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
        }
        body.addView(suspSeek)

        val ticksRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 4) }
        }
        listOf("-1.0", "-0.5", "0.0", "+0.5", "+1.0").forEachIndexed { i, lbl ->
            ticksRow.addView(TextView(activity).apply {
                text = lbl
                textSize = 10.5f
                setTextColor(KokohoJourneyUi.inkMuted(activity))
                gravity = when (i) {
                    0 -> Gravity.START
                    4 -> Gravity.END
                    else -> Gravity.CENTER_HORIZONTAL
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        body.addView(ticksRow)

        fun updateSuspicionDisplay() {
            val idx = KokohoReportCatalog.suspicionIndexFromValue(cat, suspicionRating)
            val lvl = cat.suspicionLevels.getOrElse(idx) { cat.suspicionLevels[2] }
            val sign = if (lvl.value > 0.0) "+" else ""
            suspValueTv.text = String.format(Locale.US, "%s (%s%.1f)", t(activity, lvl.en, lvl.es), sign, lvl.value)
            suspValueTv.setTextColor(
                when {
                    lvl.value <= -0.5 -> 0xFF10B981.toInt()
                    lvl.value >= 0.5 -> 0xFFEF4444.toInt()
                    else -> KokohoJourneyUi.accentFill(activity)
                }
            )
            if (suspSeek.progress != idx) {
                suspSeek.progress = idx
            }
        }
        updateSuspicionDisplay()
        suspSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val lvl = cat.suspicionLevels.getOrElse(progress) { cat.suspicionLevels[2] }
                    suspicionRating = lvl.value
                    updateSuspicionDisplay()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Confidence Slider
        val confLbl = makeSubLabel(activity, "${t(activity, "Confidence:", "Confianza:")} $confidencePct%")
        body.addView(confLbl)
        val confSeek = SeekBar(activity).apply {
            max = 100
            progress = confidencePct.coerceIn(0, 100)
            thumbTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            progressTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    confidencePct = progress
                    confLbl.text = "${t(activity, "Confidence:", "Confianza:")} $confidencePct%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        body.addView(confSeek)

        // ============================================================
        // SECTION 2: ENTITY TYPE + CONTEXTUAL FIELDS + AUTOCOMPLETE
        // ============================================================
        body.addView(makeSectionLabel(activity, t(activity, "2. Entity Type", "2. Tipo de Entidad")))
        val subjectTabsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val subjectTabsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 6) }
            addView(subjectTabsRow)
        }
        body.addView(subjectTabsScroll)

        val entityFieldsHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(entityFieldsHost)

        // ============================================================
        // SECTION 3: LOCATION (Coords | Cross-streets | Address)
        // ============================================================
        body.addView(makeSectionLabel(activity, t(activity, "3. Location", "3. Ubicacion")))
        val locTabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 6) }
        }
        body.addView(locTabsRow)

        val locInputHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(locInputHost)

        fun renderLocationSection() {
            locTabsRow.removeAllViews()
            LocationTab.entries.forEachIndexed { idx, tab ->
                val active = tab == locationTab
                val tv = TextView(activity).apply {
                    text = t(activity, tab.en, tab.es)
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
                    background = KokohoJourneyUi.pillDrawable(
                        activity,
                        if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                        if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.borderSubtle(activity),
                        radiusDp = 10
                    )
                    setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 6)
                    }
                    setOnClickListener {
                        locationTab = tab
                        renderLocationSection()
                    }
                }
                locTabsRow.addView(tv)
            }

            locInputHost.removeAllViews()
            when (locationTab) {
                LocationTab.COORDS -> {
                    val gpsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val coordsInp = makeInput(
                        activity,
                        t(activity, "Latitude, Longitude (e.g. 32.22260, -110.97470)", "Latitud, Longitud"),
                        coordsText
                    )
                    fun syncGpsButton() {
                        gpsRow.removeAllViews()
                        // Show Use My GPS ONLY on Coords tab AND ONLY when coords are empty
                        if (coordsText.trim().isEmpty()) {
                            gpsRow.visibility = View.VISIBLE
                            gpsRow.addView(
                                KokohoJourneyUi.secondaryActionButton(activity, t(activity, "Use My GPS", "Usar Mi GPS")) {
                                    val loc = PanicAlertManager.currentDeviceLatLon(activity)
                                    if (loc == null) {
                                        Toast.makeText(activity, t(activity, "GPS unavailable.", "GPS no disponible."), Toast.LENGTH_SHORT).show()
                                    } else {
                                        coordsText = formatCoords(loc.first, loc.second)
                                        coordsInp.setText(coordsText)
                                        syncGpsButton()
                                    }
                                }
                            )
                        } else {
                            gpsRow.visibility = View.GONE
                        }
                    }
                    coordsInp.doAfterTextChanged {
                        coordsText = it?.toString().orEmpty()
                        syncGpsButton()
                    }
                    locInputHost.addView(coordsInp)
                    locInputHost.addView(gpsRow)
                    syncGpsButton()
                }
                LocationTab.CROSS_STREETS -> {
                    val csInp = makeInput(
                        activity,
                        t(activity, "Cross-streets (e.g. Speedway & Campbell)", "Cruce de calles (ej. Speedway y Campbell)"),
                        crossStreetsText
                    )
                    csInp.doAfterTextChanged { crossStreetsText = it?.toString().orEmpty() }
                    locInputHost.addView(csInp)
                }
                LocationTab.ADDRESS -> {
                    val addrInp = makeInput(
                        activity,
                        t(activity, "Street address (e.g. 4400 E Broadway Blvd, Tucson, AZ)", "Direccion"),
                        addressText
                    )
                    addrInp.doAfterTextChanged { addressText = it?.toString().orEmpty() }
                    locInputHost.addView(addrInp)
                }
            }
        }

        // Dynamic renderers for Section 1 & Section 2
        lateinit var renderEntityFields: () -> Unit
        lateinit var renderAffiliationSection: () -> Unit

        fun reconcileCurrentPlate(rawPlate: String, updateUi: Boolean) {
            if (subjectKind != "VEHICLE") {
                activePlateReconcile = null
                activePlateDbBanner?.let { styleAndRenderPlateDbBanner(it, null) }
                return
            }
            val synced = runCatching { KokohoHubClient.syncedPlates(activity) }.getOrDefault(emptyList())
            val obsMmrConf = if (initialCaptureCv != null) initialCaptureCv.mmrConfidence else 1.0f
            val obsMakeConf = if (initialCaptureCv != null) initialCaptureCv.makeConfidence else 1.0f
            val res = CaptureCvPolicy.reconcilePlateWithDb(
                observedPlate = rawPlate,
                syncedPlates = synced,
                observedMake = catalogMake,
                observedModel = catalogModel,
                observedColor = vehicleColor,
                observedBodyType = catalogAirframe,
                observedMmrConfidence = obsMmrConf,
                observedMakeConfidence = obsMakeConf
            )
            activePlateReconcile = res
            when (res.status) {
                CaptureCvPolicy.PlateDbReconcileStatus.MATCH_CONSISTENT -> {
                    if (lastAppliedReconcileKey != res.normalizedPlate) {
                        lastAppliedReconcileKey = res.normalizedPlate
                        val pillsBefore = selectedPills.size
                        if (res.resolvedAgencyCode.isNotBlank()) {
                            val dbPills = KokohoReportCatalog.pillsForAgencyCode(res.resolvedAgencyCode)
                            if (dbPills.isNotEmpty()) {
                                addNormalizedPills(dbPills)
                            }
                        }
                        if (pillsBefore == 0 && selectedPills.isNotEmpty()) {
                            suspicionRating = KokohoReportCatalog.defaultSuspicionForPills(cat, selectedPills)
                            updateSuspicionDisplay()
                        }
                        if (vehicleNumber.isBlank() && res.resolvedVehicleNumber.isNotBlank()) {
                            vehicleNumber = res.resolvedVehicleNumber
                        }
                        if (res.resolvedPlateState.isNotBlank() && (plateState.isBlank() || plateState.equals("AZ", ignoreCase = true))) {
                            plateState = res.resolvedPlateState
                        }
                        if (res.resolvedMake.isNotBlank()) catalogMake = res.resolvedMake
                        if (res.resolvedModel.isNotBlank()) catalogModel = res.resolvedModel
                        if (res.resolvedColor.isNotBlank()) vehicleColor = res.resolvedColor
                        if (res.resolvedBodyType.isNotBlank() && catalogAirframe.isBlank()) {
                            catalogAirframe = res.resolvedBodyType
                        }
                        if (updateUi) {
                            suppressPlateReconcileWatchers = true
                            try {
                                activeVehNumInp?.let { inp ->
                                    if (inp.text?.toString() != vehicleNumber) inp.setText(vehicleNumber)
                                }
                                activeColorInp?.let { inp ->
                                    if (inp.text?.toString() != vehicleColor) inp.setText(vehicleColor)
                                }
                                activeStateInp?.let { inp ->
                                    if (inp.text?.toString() != plateState) inp.setText(plateState)
                                }
                                activeRefreshCatalogPills?.invoke()
                                renderAffiliationSection()
                            } finally {
                                suppressPlateReconcileWatchers = false
                            }
                        }
                    }
                }
                CaptureCvPolicy.PlateDbReconcileStatus.MATCH_VEHICLE_CONFLICT -> {
                    // Keep directly observed CV/user vehicle fields; never overwrite with DB vehicle.
                    lastAppliedReconcileKey = res.normalizedPlate
                }
                CaptureCvPolicy.PlateDbReconcileStatus.NO_MATCH -> {
                    lastAppliedReconcileKey = null
                }
            }
            activePlateDbBanner?.let { styleAndRenderPlateDbBanner(it, res) }
        }

        renderAffiliationSection = {
            val selViews = selectedPills.map { pill ->
                makePill(activity, "$pill x", selected = true) {
                    selectedPills.remove(pill)
                    cat.affiliationHierarchy[pill]?.let { kids -> selectedPills.removeAll(kids.toSet()) }
                    suspicionRating = KokohoReportCatalog.defaultSuspicionForPills(cat, selectedPills)
                    updateSuspicionDisplay()
                    val pool = KokohoReportCatalog.accessoryTypesForPills(cat, selectedPills)
                    if (accessoryKind !in pool && pool.isNotEmpty()) accessoryKind = pool.first()
                    renderAffiliationSection()
                    renderEntityFields()
                }
            }
            populateWrapRows(activity, selectedAffContainer, selViews)

            val q = affFilterInput.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val selectedParents = selectedPills.filter { (cat.affiliationHierarchy[it]?.isNotEmpty()) == true }
            val candidates = ArrayList<String>()
            fun isMilitaryPill(v: String): Boolean =
                v.trim().equals("Military", ignoreCase = true) ||
                    KokohoReportCatalog.isMilitarySelected(cat, listOf(v))
            fun pushCand(v: String) {
                if (!hasIntel && isMilitaryPill(v)) return
                if (v !in selectedPills && v !in candidates) candidates += v
            }
            if (selectedParents.isNotEmpty()) {
                selectedParents.forEach { p ->
                    if (!hasIntel && isMilitaryPill(p)) return@forEach
                    cat.affiliationHierarchy[p].orEmpty().forEach(::pushCand)
                }
            } else {
                for ((parent, kids) in cat.affiliationHierarchy) {
                    if (!hasIntel && isMilitaryPill(parent)) continue
                    pushCand(parent)
                    if (q.isNotEmpty()) {
                        kids.filter { KokohoReportCatalog.matchesAffiliationQuery(it, q) }.forEach(::pushCand)
                    }
                }
            }
            val filtered = (if (q.isEmpty()) candidates else candidates.filter { KokohoReportCatalog.matchesAffiliationQuery(it, q) }).take(12)
            populateWrapRows(
                activity,
                candidateAffContainer,
                filtered.map { cand ->
                    makePill(activity, "+ $cand") {
                        val hit = cat.childToParent[cand.lowercase(Locale.US)]
                        if (hit != null) {
                            if (hit.first !in selectedPills) selectedPills += hit.first
                            if (hit.second !in selectedPills) selectedPills += hit.second
                        } else if (cand !in selectedPills) {
                            selectedPills += cand
                        }
                        affFilterInput.setText("")
                        suspicionRating = KokohoReportCatalog.defaultSuspicionForPills(cat, selectedPills)
                        updateSuspicionDisplay()
                        val pool = KokohoReportCatalog.accessoryTypesForPills(cat, selectedPills)
                        if (accessoryKind !in pool && pool.isNotEmpty()) accessoryKind = pool.first()
                        renderAffiliationSection()
                        renderEntityFields()
                    }
                }
            )

            when {
                KokohoReportCatalog.isBenignSelected(cat, selectedPills) -> {
                    affHintBanner.visibility = View.VISIBLE
                    affHintBanner.text = t(
                        activity,
                        "Benign affiliation selected. This will log as benign / false positive.",
                        "Afiliacion civil seleccionada. Se registrara como benigno / falso positivo."
                    )
                    affHintBanner.background = KokohoJourneyUi.cardDrawable(activity, 0x2210B981, 0xFF10B981.toInt(), 10)
                    affHintBanner.setTextColor(if (KokohoJourneyUi.isDarkUi(activity)) 0xFFA7F3D0.toInt() else 0xFF065F46.toInt())
                }
                KokohoReportCatalog.isMilitarySelected(cat, selectedPills) -> {
                    affHintBanner.visibility = View.VISIBLE
                    affHintBanner.text = t(
                        activity,
                        "Military selected: rated +1.0 suspicious and hidden by default unless Military filter is enabled.",
                        "Militar seleccionado: +1.0 sospechoso y oculto por defecto salvo filtro Militar."
                    )
                    affHintBanner.background = KokohoJourneyUi.cardDrawable(activity, 0x22F59E0B, 0xFFF59E0B.toInt(), 10)
                    affHintBanner.setTextColor(if (KokohoJourneyUi.isDarkUi(activity)) 0xFFFDE68A.toInt() else 0xFF92400E.toInt())
                }
                else -> affHintBanner.visibility = View.GONE
            }
        }
        affFilterInput.doAfterTextChanged { renderAffiliationSection() }

        fun addCatalogAutocompleteBlock(host: LinearLayout) {
            val selWrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val sugWrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

            fun renderSelectedCatalogPills() {
                val chips = ArrayList<View>()
                if (catalogMake.isNotBlank()) {
                    chips += makePill(activity, "$catalogMake x", selected = true) {
                        catalogMake = ""
                        catalogModel = ""
                        catalogVersion = ""
                        catalogIcao = ""
                        catalogAirframe = ""
                        renderSelectedCatalogPills()
                    }
                }
                if (catalogModel.isNotBlank()) {
                    chips += makePill(activity, "$catalogModel x", selected = true) {
                        catalogModel = ""
                        catalogVersion = ""
                        catalogIcao = ""
                        renderSelectedCatalogPills()
                    }
                }
                if (catalogVersion.isNotBlank() && !catalogVersion.equals(catalogModel, true)) {
                    val vLbl = if (catalogIcao.isNotBlank()) "$catalogVersion [$catalogIcao] x" else "$catalogVersion x"
                    chips += makePill(activity, vLbl, selected = true) {
                        catalogVersion = ""
                        catalogIcao = ""
                        renderSelectedCatalogPills()
                    }
                } else if (catalogIcao.isNotBlank()) {
                    chips += makePill(activity, "ICAO $catalogIcao x", selected = true) {
                        catalogIcao = ""
                        renderSelectedCatalogPills()
                    }
                }
                customTags.forEach { tag ->
                    chips += makePill(activity, "$tag x", custom = true) {
                        customTags.remove(tag)
                        renderSelectedCatalogPills()
                    }
                }
                populateWrapRows(activity, selWrap, chips)
            }

            val hintTxt = when (subjectKind) {
                "AIRCRAFT" -> t(activity, "Type aircraft make, model, version, or ICAO (e.g. AS350, B407, C208)...", "Escribe marca, modelo, version o ICAO...")
                "DRONE" -> t(activity, "Type drone make, model, or variant (e.g. M30T, Skydio X10)...", "Escribe marca, modelo o variante...")
                else -> t(activity, "Type vehicle make, model, or body (e.g. Tahoe, Explorer, F-150)...", "Escribe marca, modelo o carroceria...")
            }
            val searchBox = makeInput(activity, hintTxt, catalogQuery).apply {
                imeOptions = EditorInfo.IME_ACTION_DONE
            }

            fun syncCatalogSuggestions() {
                val q = catalogQuery.trim()
                if (q.isEmpty()) {
                    // Empty by default until typing starts!
                    sugWrap.removeAllViews()
                    sugWrap.visibility = View.GONE
                    return
                }
                val matches = KokohoReportCatalog.searchCatalog(cat, subjectKind, q, catalogMake, catalogModel)
                val views = ArrayList<View>()
                for (m in matches) {
                    views += makePill(activity, "+ ${m.label}") {
                        if (m.make.isNotBlank()) catalogMake = m.make
                        if (m.model.isNotBlank()) catalogModel = m.model
                        if (m.version.isNotBlank()) catalogVersion = m.version
                        if (m.icao.isNotBlank()) catalogIcao = m.icao
                        if (m.airframe.isNotBlank()) catalogAirframe = m.airframe
                        catalogQuery = ""
                        searchBox.setText("")
                        renderSelectedCatalogPills()
                        syncCatalogSuggestions()
                    }
                }
                if (matches.isEmpty()) {
                    views += makePill(activity, "+ Add \"$q\"", custom = true) {
                        if (q !in customTags && customTags.size < 8) customTags += q
                        catalogQuery = ""
                        searchBox.setText("")
                        renderSelectedCatalogPills()
                        syncCatalogSuggestions()
                    }
                }
                populateWrapRows(activity, sugWrap, views)
            }

            searchBox.doAfterTextChanged {
                catalogQuery = it?.toString().orEmpty()
                syncCatalogSuggestions()
            }
            searchBox.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                    val q = catalogQuery.trim()
                    if (q.isNotEmpty()) {
                        val matches = KokohoReportCatalog.searchCatalog(cat, subjectKind, q, catalogMake, catalogModel)
                        if (matches.size == 1) {
                            val m = matches.first()
                            if (m.make.isNotBlank()) catalogMake = m.make
                            if (m.model.isNotBlank()) catalogModel = m.model
                            if (m.version.isNotBlank()) catalogVersion = m.version
                            if (m.icao.isNotBlank()) catalogIcao = m.icao
                            if (m.airframe.isNotBlank()) catalogAirframe = m.airframe
                        } else if (q !in customTags && customTags.size < 8) {
                            customTags += q
                        }
                        catalogQuery = ""
                        searchBox.setText("")
                        renderSelectedCatalogPills()
                        syncCatalogSuggestions()
                    }
                    true
                } else false
            }

            renderSelectedCatalogPills()
            activeRefreshCatalogPills = { renderSelectedCatalogPills() }
            host.addView(selWrap)
            host.addView(searchBox)
            host.addView(sugWrap)
            syncCatalogSuggestions()
        }

        renderEntityFields = {
            subjectTabsRow.removeAllViews()
            for (sk in cat.subjectKinds) {
                subjectTabsRow.addView(
                    makePill(activity, t(activity, sk.en, sk.es), selected = subjectKind == sk.id) {
                        if (subjectKind != sk.id) {
                            subjectKind = sk.id
                            catalogQuery = ""
                            if (sk.id == prefill.subjectKind) {
                                catalogMake = prefill.catalogMake
                                catalogModel = prefill.catalogModel
                                catalogVersion = prefill.catalogVersion
                                catalogAirframe = prefill.catalogAirframe
                                catalogIcao = prefill.catalogIcao
                            } else {
                                catalogMake = ""
                                catalogModel = ""
                                catalogVersion = ""
                                catalogAirframe = ""
                                catalogIcao = ""
                            }
                            if (sk.id == "FACILITY" && coordsText.isBlank() && locationTab == LocationTab.COORDS) {
                                locationTab = LocationTab.ADDRESS
                                renderLocationSection()
                            }
                            renderEntityFields()
                        }
                    }
                )
            }

            entityFieldsHost.removeAllViews()
            activePlateDbBanner = null
            activeVehNumInp = null
            activeColorInp = null
            activeStateInp = null
            activeRefreshCatalogPills = null
            when (subjectKind) {
                "VEHICLE" -> {
                    val plateDbBanner = TextView(activity).apply {
                        tag = "plate_db_banner"
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(activity, 6) }
                        visibility = View.GONE
                    }
                    activePlateDbBanner = plateDbBanner
                    styleAndRenderPlateDbBanner(plateDbBanner, activePlateReconcile)

                    val plateRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val plateInp = makeInput(activity, t(activity, "License Plate #", "Placa #"), plateNumber).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f).apply {
                            marginEnd = dp(activity, 6)
                            bottomMargin = dp(activity, 6)
                        }
                        doAfterTextChanged {
                            plateNumber = it?.toString().orEmpty()
                            if (!suppressPlateReconcileWatchers) {
                                reconcileCurrentPlate(plateNumber, updateUi = true)
                            }
                        }
                    }
                    val stateInp = makeInput(activity, "AZ", plateState).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            bottomMargin = dp(activity, 6)
                        }
                        doAfterTextChanged { plateState = it?.toString().orEmpty() }
                    }
                    activeStateInp = stateInp
                    plateRow.addView(plateInp)
                    plateRow.addView(stateInp)
                    entityFieldsHost.addView(plateRow)
                    entityFieldsHost.addView(plateDbBanner)

                    val stateQuick = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    populateWrapRows(activity, stateQuick, QUICK_STATES.map { code ->
                        makePill(activity, code, selected = normalizePlateState(plateState) == code) {
                            plateState = code
                            stateInp.setText(code)
                            renderEntityFields()
                        }
                    })
                    entityFieldsHost.addView(stateQuick)

                    val partialChk = CheckBox(activity).apply {
                        text = t(activity, "Partial plate", "Placa parcial")
                        textSize = 13f
                        setTextColor(KokohoJourneyUi.inkSecondary(activity))
                        buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
                        isChecked = partialPlate
                        setOnCheckedChangeListener { _, checked -> partialPlate = checked }
                    }
                    entityFieldsHost.addView(partialChk)

                    val vehNumInp = makeInput(activity, t(activity, "Fleet / Unit # (optional)", "Unidad / Flotilla # (opcional)"), vehicleNumber).apply {
                        doAfterTextChanged { vehicleNumber = it?.toString().orEmpty() }
                    }
                    activeVehNumInp = vehNumInp
                    entityFieldsHost.addView(vehNumInp)
                    val ycRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    ycRow.addView(
                        makeInput(activity, t(activity, "Year (e.g. 2023)", "Ano"), vehicleYear).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(activity, 6)
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { vehicleYear = it?.toString().orEmpty() }
                        }
                    )
                    val colorInp = makeInput(activity, t(activity, "Color (e.g. White)", "Color"), vehicleColor).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            bottomMargin = dp(activity, 6)
                        }
                        doAfterTextChanged { vehicleColor = it?.toString().orEmpty() }
                    }
                    activeColorInp = colorInp
                    ycRow.addView(colorInp)
                    entityFieldsHost.addView(ycRow)
                    entityFieldsHost.addView(
                        makeInput(activity, t(activity, "Owner / Operator (optional)", "Propietario / Operador (opcional)"), ownerName).apply {
                            doAfterTextChanged { ownerName = it?.toString().orEmpty() }
                        }
                    )
                    addCatalogAutocompleteBlock(entityFieldsHost)
                }
                "AIRCRAFT" -> {
                    val tcRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    tcRow.addView(
                        makeInput(activity, t(activity, "Tail / N-Number (e.g. N12345)", "Matricula / Cola"), aircraftTail).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(activity, 6)
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { aircraftTail = it?.toString().orEmpty() }
                        }
                    )
                    tcRow.addView(
                        makeInput(activity, t(activity, "Callsign (optional)", "Indicativo"), aircraftCallsign).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { aircraftCallsign = it?.toString().orEmpty() }
                        }
                    )
                    entityFieldsHost.addView(tcRow)

                    entityFieldsHost.addView(
                        makeInput(activity, t(activity, "Owner / Registered Operator (optional)", "Propietario / Operador Registrado (opcional)"), ownerName).apply {
                            doAfterTextChanged { ownerName = it?.toString().orEmpty() }
                        }
                    )

                    val aycRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    aycRow.addView(
                        makeInput(activity, t(activity, "Year (optional)", "Ano"), vehicleYear).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(activity, 6)
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { vehicleYear = it?.toString().orEmpty() }
                        }
                    )
                    aycRow.addView(
                        makeInput(activity, t(activity, "Color / Livery", "Color / Pintura"), vehicleColor).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { vehicleColor = it?.toString().orEmpty() }
                        }
                    )
                    entityFieldsHost.addView(aycRow)
                    addCatalogAutocompleteBlock(entityFieldsHost)
                }
                "DRONE" -> {
                    entityFieldsHost.addView(
                        makeInput(activity, t(activity, "FAA Remote ID / Serial (optional)", "Remote ID / Serie"), droneSerial).apply {
                            doAfterTextChanged { droneSerial = it?.toString().orEmpty() }
                        }
                    )
                    entityFieldsHost.addView(
                        makeInput(activity, t(activity, "Owner / Operator (optional)", "Propietario / Operador (opcional)"), ownerName).apply {
                            doAfterTextChanged { ownerName = it?.toString().orEmpty() }
                        }
                    )
                    addCatalogAutocompleteBlock(entityFieldsHost)
                }
                "AGENT" -> {
                    entityFieldsHost.addView(
                        makeInput(activity, t(activity, "Agent Name (optional)", "Nombre del Agente"), agentName).apply {
                            doAfterTextChanged { agentName = it?.toString().orEmpty() }
                        }
                    )
                    val rbRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    rbRow.addView(
                        makeInput(activity, t(activity, "Title / Role (optional)", "Cargo / Rol"), agentRole).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(activity, 6)
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { agentRole = it?.toString().orEmpty() }
                        }
                    )
                    rbRow.addView(
                        makeInput(activity, t(activity, "Badge # (optional)", "Placa #"), badgeNumber).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                bottomMargin = dp(activity, 6)
                            }
                            doAfterTextChanged { badgeNumber = it?.toString().orEmpty() }
                        }
                    )
                    entityFieldsHost.addView(rbRow)
                }
                "ACCESSORY" -> {
                    val pool = KokohoReportCatalog.accessoryTypesForPills(cat, selectedPills)
                    if (accessoryKind !in pool && pool.isNotEmpty()) accessoryKind = pool.first()
                    val accWrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                    populateWrapRows(activity, accWrap, pool.map { kind ->
                        makePill(activity, kind, selected = accessoryKind == kind) {
                            accessoryKind = kind
                            renderEntityFields()
                        }
                    })
                    entityFieldsHost.addView(accWrap)
                }
                else -> {
                    // FACILITY uses Section 3 Location (Coords | Cross-streets | Address)
                }
            }
        }

        if (plateNumber.isNotBlank()) {
            reconcileCurrentPlate(plateNumber, updateUi = false)
        }
        renderAffiliationSection()
        renderEntityFields()
        renderLocationSection()

        // ============================================================
        // SECTION 4: TIME (Defaults to detection time when adjusting; datetime picker on tap + Now button)
        // ============================================================
        val minValidReportTsMs = 1_577_836_800_000L // 2020-01-01T00:00:00Z
        val detectionDefaultTsMs: Long? = listOfNotNull<Long>(
            initialObservedAtMs?.takeIf { it >= minValidReportTsMs },
            threat?.updatedAtMs?.takeIf { it >= minValidReportTsMs },
            trendSummary?.lastSeenMs?.takeIf { it >= minValidReportTsMs },
            matchedAmbientAir?.updatedAtMs?.takeIf { it >= minValidReportTsMs },
            existing?.updatedAtMs?.takeIf { it >= minValidReportTsMs }
        ).firstOrNull()
        val defaultedToDetectionTime = (existingEntityUuid != null || !panicId.isNullOrBlank()) && detectionDefaultTsMs != null
        var selectedObservedAtMs = detectionDefaultTsMs ?: System.currentTimeMillis()
        var timeManuallyChanged = false

        body.addView(makeSectionLabel(activity, t(activity, "4. Time", "4. Hora")))
        val timeFmt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.getDefault())
        val timeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 4) }
        }
        lateinit var timeDisplayTv: TextView
        lateinit var timeHintTv: TextView
        fun refreshTimeUi() {
            timeDisplayTv.text = timeFmt.format(Date(selectedObservedAtMs))
            timeHintTv.text = if (defaultedToDetectionTime && !timeManuallyChanged) {
                t(
                    activity,
                    "Defaulted to detection time (tap to adjust, or tap Now for current time).",
                    "Hora original de deteccion (toca para ajustar, o toca Ahora para hora actual)."
                )
            } else {
                t(
                    activity,
                    "Tap field to pick date and time, or tap Now for current time.",
                    "Toca el campo para elegir fecha y hora, o toca Ahora para la hora actual."
                )
            }
        }
        timeDisplayTv = TextView(activity).apply {
            tag = "wizard_time_display"
            textSize = 14f
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            background = KokohoJourneyUi.pillDrawable(
                activity,
                KokohoJourneyUi.surfaceElevated(activity),
                KokohoJourneyUi.borderStrong(activity),
                radiusDp = 10
            )
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 8)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val cal = Calendar.getInstance().apply { timeInMillis = selectedObservedAtMs }
                DatePickerDialog(
                    activity,
                    { _, year, month, dayOfMonth ->
                        val pickedCal = Calendar.getInstance().apply {
                            timeInMillis = selectedObservedAtMs
                            set(Calendar.YEAR, year)
                            set(Calendar.MONTH, month)
                            set(Calendar.DAY_OF_MONTH, dayOfMonth)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }
                        TimePickerDialog(
                            activity,
                            { _, hourOfDay, minute ->
                                pickedCal.set(Calendar.HOUR_OF_DAY, hourOfDay)
                                pickedCal.set(Calendar.MINUTE, minute)
                                selectedObservedAtMs = pickedCal.timeInMillis
                                timeManuallyChanged = true
                                refreshTimeUi()
                            },
                            pickedCal.get(Calendar.HOUR_OF_DAY),
                            pickedCal.get(Calendar.MINUTE),
                            android.text.format.DateFormat.is24HourFormat(activity)
                        ).show()
                    },
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH),
                    cal.get(Calendar.DAY_OF_MONTH)
                ).show()
            }
        }
        val nowTimeBtn = KokohoJourneyUi.secondaryActionButton(
            activity,
            t(activity, "Now", "Ahora")
        ) {
            selectedObservedAtMs = System.currentTimeMillis()
            timeManuallyChanged = true
            refreshTimeUi()
        }.apply {
            tag = "wizard_time_now_btn"
        }
        timeRow.addView(timeDisplayTv)
        timeRow.addView(nowTimeBtn)
        body.addView(timeRow)

        timeHintTv = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 6))
        }
        body.addView(timeHintTv)
        refreshTimeUi()

        // ============================================================
        // SECTION 5: ADDITIONAL DETAILS + PHOTOS
        // ============================================================
        body.addView(makeSectionLabel(activity, t(activity, "5. Additional Details", "5. Detalles Adicionales")))
        val notesInp = makeInput(
            activity,
            t(activity, "Details (direction of travel, markings, activity...)", "Detalles..."),
            notesText,
            singleLine = false
        ).apply {
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            doAfterTextChanged { notesText = it?.toString().orEmpty() }
        }
        body.addView(notesInp)

        val photoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        }
        body.addView(photoRow)

        fun renderPhotosRow() {
            photoRow.removeAllViews()
            if (requestPickPhoto != null) {
                val addBtn = KokohoJourneyUi.secondaryActionButton(
                    activity,
                    "${t(activity, "+ Add Photo", "+ Agregar Foto")} (${attachedPhotos.size}/$MAX_PHOTOS)"
                ) {
                    if (attachedPhotos.size >= MAX_PHOTOS) {
                        Toast.makeText(activity, t(activity, "Up to $MAX_PHOTOS photos allowed.", "Maximo $MAX_PHOTOS fotos."), Toast.LENGTH_SHORT).show()
                    } else {
                        requestPickPhoto { dataUrl ->
                            if (dataUrl.isNotBlank() && attachedPhotos.size < MAX_PHOTOS) {
                                attachedPhotos += dataUrl
                                attachedPhotoThumbs += CaptureCvAnalyzer.compressDetailThumbnailDataUrl(dataUrl).orEmpty()
                                renderPhotosRow()
                            }
                        }
                    }
                }
                addBtn.isEnabled = attachedPhotos.size < MAX_PHOTOS
                photoRow.addView(addBtn)
            }
            attachedPhotos.forEachIndexed { idx, _ ->
                photoRow.addView(
                    makePill(activity, "${t(activity, "Photo", "Foto")} ${idx + 1} x", selected = true) {
                        attachedPhotos.removeAt(idx)
                        if (idx in attachedPhotoThumbs.indices) attachedPhotoThumbs.removeAt(idx)
                        renderPhotosRow()
                    }.apply {
                        (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(activity, 6)
                    }
                )
            }
        }
        renderPhotosRow()

        val ambientChk = CheckBox(activity).apply {
            text = t(
                activity,
                "Include nearby wireless context (ambient MACs masked to vendor only)",
                "Incluir contexto inalambrico cercano (MACs ambientales solo por fabricante)"
            )
            textSize = 12.5f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            isChecked = includeAmbientContext
            setPadding(0, dp(activity, 6), 0, dp(activity, 4))
            setOnCheckedChangeListener { _, checked -> includeAmbientContext = checked }
        }
        body.addView(ambientChk)

        // Footer Actions
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(activity, 10), 0, 0)
        }
        val cancelBtn = KokohoJourneyUi.secondaryActionButton(activity, t(activity, "Cancel", "Cancelar")) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(activity, 8) }
        }
        val submitBtn = KokohoJourneyUi.primaryActionButton(activity, t(activity, "Submit Report", "Enviar Reporte")) {
            val pendingCustom = catalogQuery.trim()
            if (pendingCustom.isNotEmpty() && pendingCustom !in customTags && customTags.size < 8) {
                customTags += pendingCustom
            }

            val parsedCoords = if (locationTab == LocationTab.COORDS && coordsText.isNotBlank()) {
                KokohoReportCatalog.parseCoordsText(coordsText)
            } else null
            if (locationTab == LocationTab.COORDS && coordsText.isNotBlank() && parsedCoords == null) {
                Toast.makeText(
                    activity,
                    t(activity, "Enter valid lat, lon coordinates (e.g. 32.22260, -110.97470).", "Coordenadas invalidas."),
                    Toast.LENGTH_SHORT
                ).show()
                return@primaryActionButton
            }

            val finalLocationText = when (locationTab) {
                LocationTab.COORDS -> ""
                LocationTab.CROSS_STREETS -> crossStreetsText.trim()
                LocationTab.ADDRESS -> addressText.trim()
            }

            val isBenign = KokohoReportCatalog.isBenignSelected(cat, selectedPills)
            val isMil = KokohoReportCatalog.isMilitarySelected(cat, selectedPills)
            val snappedSusp = KokohoReportCatalog.snapSuspicionRating(suspicionRating)
            val isFp = (isBenign && snappedSusp <= 0.0) || (!isMil && snappedSusp <= -0.5)
            val agencyCode = KokohoReportCatalog.resolveAgencyCode(selectedPills)
            val department = selectedPills.filter { it !in cat.affiliationHierarchy.keys }.joinToString(", ")

            val notesParts = ArrayList<String>()
            if (subjectKind == "AIRCRAFT" && aircraftCallsign.isNotBlank()) notesParts += "Callsign: ${aircraftCallsign.trim()}"
            if (subjectKind == "AGENT" && agentRole.isNotBlank()) notesParts += "Role: ${agentRole.trim()}"
            val plateRec = activePlateReconcile
            if (subjectKind == "VEHICLE" &&
                plateRec != null &&
                plateRec.status == CaptureCvPolicy.PlateDbReconcileStatus.MATCH_VEHICLE_CONFLICT
            ) {
                val dbDesc = plateRec.dbVehicleSummary.ifBlank { plateRec.resolvedAgencyLabel.ifBlank { "prior DB vehicle" } }
                val auditLine = "[Plate-DB Swap Audit] Plate ${plateRec.normalizedPlate} previously linked to ${plateRec.resolvedAgencyLabel.ifBlank { "DB" }} ($dbDesc)."
                if (!notesText.contains("[Plate-DB Swap Audit]", ignoreCase = true)) {
                    notesParts += auditLine
                }
            }
            if (notesText.isNotBlank()) notesParts += notesText.trim()
            val finalNotes = notesParts.joinToString("\n")

            val resolvedVehNum = when (subjectKind) {
                "AIRCRAFT" -> aircraftTail.trim().uppercase(Locale.US)
                "DRONE" -> droneSerial.trim().uppercase(Locale.US)
                "VEHICLE" -> vehicleNumber.trim()
                else -> ""
            }
            val resolvedMake = if (subjectKind in setOf("VEHICLE", "AIRCRAFT", "DRONE")) catalogMake.trim() else ""
            var resolvedModel = if (subjectKind in setOf("VEHICLE", "AIRCRAFT", "DRONE")) catalogModel.trim() else ""
            val resolvedVersion = if (subjectKind in setOf("VEHICLE", "AIRCRAFT", "DRONE")) catalogVersion.trim() else ""
            val resolvedBody = if (subjectKind in setOf("VEHICLE", "AIRCRAFT", "DRONE")) {
                catalogAirframe.trim().ifBlank { if (subjectKind == "VEHICLE") resolvedVersion else "" }
            } else ""
            if (resolvedMake.isBlank() && resolvedModel.isBlank() && customTags.isNotEmpty() && subjectKind in setOf("VEHICLE", "AIRCRAFT", "DRONE")) {
                resolvedModel = customTags.first()
            }

            val hasSignal = finalNotes.isNotBlank() ||
                plateNumber.isNotBlank() ||
                ownerName.isNotBlank() ||
                aircraftCallsign.isNotBlank() ||
                resolvedVehNum.isNotBlank() ||
                resolvedMake.isNotBlank() ||
                resolvedModel.isNotBlank() ||
                resolvedVersion.isNotBlank() ||
                customTags.isNotEmpty() ||
                finalLocationText.isNotBlank() ||
                selectedPills.isNotEmpty() ||
                attachedPhotos.isNotEmpty() ||
                parsedCoords != null

            if (!hasSignal) {
                Toast.makeText(
                    activity,
                    t(activity, "Select an affiliation, add details/location, or attach a photo.", "Agrega detalles antes de enviar."),
                    Toast.LENGTH_SHORT
                ).show()
                return@primaryActionButton
            }

            val autoApproveOptionB = existingEntityUuid != null &&
                (DeviceTrustManager.isValidator(activity) || DeviceTrustManager.isResponder(activity))
            val record = WitnessReportRecord(
                targetKey = targetUuid,
                entityUuid = existingEntityUuid?.let { KokohoSignatures.normalizeEntityId(it) },
                agencyCode = agencyCode,
                department = department,
                badgeNumber = if (subjectKind == "AGENT") badgeNumber.trim() else "",
                agentName = if (subjectKind == "AGENT") agentName.trim() else "",
                vehicleNumber = resolvedVehNum,
                notes = finalNotes,
                photoDataUrl = attachedPhotos.firstOrNull(),
                photoDataUrls = attachedPhotos.toList().takeIf { it.isNotEmpty() },
                updatedAtMs = selectedObservedAtMs,
                status = if (autoApproveOptionB) "APPROVED" else "PENDING",
                reportKind = if (isFp) "FALSE_POSITIVE" else "SIGHTING",
                subjectKind = subjectKind,
                titleOrRole = if (subjectKind == "AGENT") agentRole.trim() else "",
                suiteOrAddress = if (subjectKind == "FACILITY" && locationTab == LocationTab.ADDRESS) finalLocationText else "",
                plateNumber = if (subjectKind == "VEHICLE") plateNumber.trim().uppercase(Locale.US) else "",
                plateState = if (subjectKind == "VEHICLE") normalizePlateState(plateState) else "AZ",
                partialPlate = if (subjectKind == "VEHICLE") partialPlate else false,
                vehicleYear = if (subjectKind in setOf("VEHICLE", "AIRCRAFT")) vehicleYear.trim() else "",
                vehicleColor = if (subjectKind in setOf("VEHICLE", "AIRCRAFT")) vehicleColor.trim() else "",
                vehicleBodyType = resolvedBody,
                vehicleMake = resolvedMake,
                vehicleModel = resolvedModel,
                vehicleVersion = resolvedVersion,
                icaoType = if (subjectKind == "AIRCRAFT") catalogIcao.trim().uppercase(Locale.US) else "",
                ownerName = if (subjectKind in setOf("AIRCRAFT", "DRONE", "VEHICLE")) ownerName.trim() else "",
                callsign = if (subjectKind == "AIRCRAFT") aircraftCallsign.trim().uppercase(Locale.US) else "",
                customTags = customTags.toList().takeIf { it.isNotEmpty() },
                agencyPills = selectedPills.toList().takeIf { it.isNotEmpty() },
                suspicionRating = snappedSusp,
                confidencePct = confidencePct.coerceIn(0, 100),
                accessoryKind = when (subjectKind) {
                    "ACCESSORY" -> accessoryKind
                    "DRONE" -> "Tactical Drone"
                    else -> ""
                },
                locationMode = locationTab.id,
                location = finalLocationText,
                lat = parsedCoords?.first,
                lon = parsedCoords?.second,
                nearbySignals = RecentSignalRingBuffer.snapshotDtosForReport(context = activity, includeAmbient = false).takeIf { it.isNotEmpty() },
                packetSnapshotJson = run {
                    val baseSnap = RecentSignalRingBuffer.buildWitnessContextSnapshotJson(
                        context = activity,
                        includeAmbient = includeAmbientContext
                    )
                    val resolvedThumbs = attachedPhotos.mapIndexed { idx, photo ->
                        attachedPhotoThumbs.getOrNull(idx)?.takeIf { it.isNotBlank() }
                            ?: CaptureCvAnalyzer.compressDetailThumbnailDataUrl(photo).orEmpty()
                    }.filter { it.isNotBlank() }
                    val rec = activePlateReconcile?.takeIf {
                        subjectKind == "VEHICLE" && it.status != CaptureCvPolicy.PlateDbReconcileStatus.NO_MATCH
                    }
                    if (initialCaptureMetadataJson.isNullOrBlank() && resolvedThumbs.isEmpty() && rec == null) {
                        baseSnap
                    } else {
                        runCatching {
                            val obj = if (baseSnap.isNullOrBlank()) org.json.JSONObject() else org.json.JSONObject(baseSnap)
                            if (!initialCaptureMetadataJson.isNullOrBlank()) {
                                val capObj = org.json.JSONObject(initialCaptureMetadataJson)
                                if (resolvedThumbs.isNotEmpty()) {
                                    capObj.put("photo_thumb_urls", org.json.JSONArray(resolvedThumbs))
                                }
                                obj.put("capture_metadata", capObj)
                            }
                            if (resolvedThumbs.isNotEmpty()) {
                                obj.put("photo_thumb_urls", org.json.JSONArray(resolvedThumbs))
                            }
                            if (rec != null) {
                                obj.put(
                                    "plate_db_reconciliation",
                                    org.json.JSONObject().apply {
                                        put("status", rec.status.name)
                                        put("normalized_plate", rec.normalizedPlate)
                                        put("plate_swap_warning", rec.plateSwapWarning)
                                        put("db_plate_id", rec.matchedRecord?.plateId.orEmpty())
                                        put("db_agency_code", rec.resolvedAgencyCode)
                                        put("db_agency_label", rec.resolvedAgencyLabel)
                                        put("db_vehicle_number", rec.resolvedVehicleNumber)
                                        put("db_make", rec.matchedRecord?.make.orEmpty())
                                        put("db_model", rec.matchedRecord?.model.orEmpty())
                                        put("db_color", rec.matchedRecord?.color.orEmpty())
                                        put("db_body_type", rec.matchedRecord?.bodyType.orEmpty())
                                        put("db_vehicle_summary", rec.dbVehicleSummary)
                                        put("observed_vehicle_summary", rec.observedVehicleSummary)
                                        if (rec.conflictReasons.isNotEmpty()) {
                                            put("conflict_reasons", org.json.JSONArray(rec.conflictReasons))
                                        }
                                    }
                                )
                            }
                            obj.toString()
                        }.getOrDefault(baseSnap ?: initialCaptureMetadataJson)
                    }
                }
            )

            KokohoSignatures.saveWitnessReport(activity, record, syncRemote = true)
            if (existingEntityUuid != null) {
                KokohoSignatures.saveSuspicionFeedback(
                    context = activity,
                    record = KokohoSignatures.SuspicionFeedbackRecord(
                        targetKey = targetUuid,
                        entityUuid = targetUuid,
                        aircraftHex = threat?.aircraftHex,
                        facetKeys = threat?.evidenceSources?.map { it.facetKey }.orEmpty(),
                        weight = snappedSusp,
                        reasonTags = emptyList(),
                        muteAlerts = snappedSusp <= -1.0,
                        notes = finalNotes
                    )
                )
            }
            if (!panicId.isNullOrBlank()) {
                PanicAlertManager.upgradePanic(
                    context = activity,
                    panicId = panicId,
                    agency = selectedPills.joinToString(" / ").ifBlank { agencyCode },
                    entityType = subjectKind,
                    summary = listOf(selectedPills.joinToString(" "), subjectKind).filter { it.isNotBlank() }.joinToString(" "),
                    details = finalNotes
                )
            }
            Toast.makeText(
                activity,
                t(activity, "Report submitted for community review. Thank you!", "Reporte enviado. Gracias!"),
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
            onSubmitted(targetUuid)
        }
        if (allowFastSkipSubmit && attachedPhotos.isNotEmpty()) {
            val fastBtn = KokohoJourneyUi.secondaryActionButton(
                activity,
                t(activity, "Skip details & submit", "Omitir detalles y enviar")
            ) {
                submitBtn.performClick()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(activity, 8) }
            }
            body.addView(fastBtn, 0)
        }
        val submitStatusHelper = TextView(activity).apply {
            tag = "submit_status_helper"
            text = t(
                activity,
                "Submitted reports start as Suspected until reviewer approval.",
                "Los reportes comienzan como Sospechosos hasta aprobacion de revisor."
            )
            textSize = 11.5f
            setTextColor(KokohoJourneyUi.inkMuted(activity))
            gravity = Gravity.END
            setPadding(0, dp(activity, 6), 0, dp(activity, 2))
        }
        footerRow.addView(cancelBtn)
        footerRow.addView(submitBtn)
        outer.addView(submitStatusHelper)
        outer.addView(footerRow)

        dialog.setContentView(outer, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    private fun populateBugReportModal(
        activity: AppCompatActivity,
        dialog: android.app.Dialog,
        outer: LinearLayout,
        body: LinearLayout,
        targetKey: String?,
        droppedLat: Double?,
        droppedLon: Double?,
        onSubmitted: (String) -> Unit
    ) {
        body.addView(makeSectionLabel(activity, t(activity, "1. Category", "1. Categoria")))
        var selectedCategory = BUG_CATEGORIES.first().first
        val catWrap = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun renderCats() {
            populateWrapRows(activity, catWrap, BUG_CATEGORIES.map { (id, lbl) ->
                makePill(activity, lbl, selected = selectedCategory == id) {
                    selectedCategory = id
                    renderCats()
                }
            })
        }
        renderCats()
        body.addView(catWrap)

        body.addView(makeSectionLabel(activity, t(activity, "2. What Happened?", "2. Que Sucedio?")))
        val detailsInp = makeInput(
            activity,
            t(activity, "Describe what happened or behaved unexpectedly...", "Describe lo que ocurrio..."),
            "",
            singleLine = false
        ).apply {
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
        }
        body.addView(detailsInp)

        var coordsText = formatCoords(droppedLat, droppedLon)
        val coordsInp = makeInput(activity, t(activity, "Coordinates (optional)", "Coordenadas (opcional)"), coordsText)
        val gpsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        fun syncBugGps() {
            gpsRow.removeAllViews()
            if (coordsText.trim().isEmpty()) {
                gpsRow.visibility = View.VISIBLE
                gpsRow.addView(
                    KokohoJourneyUi.secondaryActionButton(activity, t(activity, "Use My GPS", "Usar Mi GPS")) {
                        val loc = PanicAlertManager.currentDeviceLatLon(activity)
                        if (loc != null) {
                            coordsText = formatCoords(loc.first, loc.second)
                            coordsInp.setText(coordsText)
                            syncBugGps()
                        } else {
                            Toast.makeText(activity, t(activity, "GPS unavailable.", "GPS no disponible."), Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            } else {
                gpsRow.visibility = View.GONE
            }
        }
        coordsInp.doAfterTextChanged {
            coordsText = it?.toString().orEmpty()
            syncBugGps()
        }
        body.addView(coordsInp)
        body.addView(gpsRow)
        syncBugGps()

        val diagCheck = CheckBox(activity).apply {
            text = t(activity, "Include app version, sensor status & crash log", "Incluir version y diagnosticos")
            textSize = 13f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            isChecked = true
        }
        body.addView(diagCheck)

        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(activity, 10), 0, 0)
        }
        footerRow.addView(
            KokohoJourneyUi.secondaryActionButton(activity, t(activity, "Cancel", "Cancelar")) {
                dialog.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(activity, 8) }
            }
        )
        footerRow.addView(
            KokohoJourneyUi.primaryActionButton(activity, t(activity, "Submit Bug Report", "Enviar Reporte")) {
                val summary = detailsInp.text?.toString()?.trim().orEmpty()
                if (summary.replace(Regex("\\s+"), "").length < 8) {
                    Toast.makeText(activity, t(activity, "Please enter a brief bug description.", "Describe el problema."), Toast.LENGTH_SHORT).show()
                    return@primaryActionButton
                }
                val parsedBugCoords = KokohoReportCatalog.parseCoordsText(coordsText)
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.submitBugReport(
                    context = activity,
                    category = selectedCategory,
                    summary = summary,
                    targetKey = targetKey,
                    lat = parsedBugCoords?.first ?: droppedLat,
                    lon = parsedBugCoords?.second ?: droppedLon,
                    includeDiagnostics = diagCheck.isChecked
                ) { uploadedNow ->
                    val msg = if (uploadedNow) {
                        t(activity, "Bug report submitted. Thank you!", "Reporte de error enviado. Gracias!")
                    } else {
                        t(activity, "Bug report saved. It will send when connected.", "Guardado para envio.")
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
                onSubmitted(targetKey.orEmpty())
            }
        )
        outer.addView(footerRow)
    }
}
