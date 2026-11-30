package org.tucsoncommunity.kokoho.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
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
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDirectory
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord
import java.util.UUID

/**
 * Contextual Report Wizard Modal (`v1.3.x`):
 *  - Dropped Point: `"Law Enforcement"` | `"Bug Report"`
 *  - Selected Detection: `"Confirm/Refine"` | `"False Positive"` | `"Bug Report"`
 *
 * All paths save structured local/Auxnet report state and route to the Entity Details screen,
 * from which Back returns cleanly to the Map with selection & root footer intact.
 */
object KokohoReportWizard {

    enum class Mode(val headerTitle: String) {
        CONFIRM_REFINE("Confirm / Refine Detection"),
        LAW_ENFORCEMENT("Report Law Enforcement Sighting"),
        FALSE_POSITIVE("Report False Positive"),
        BUG_REPORT("Submit Bug Report")
    }

    enum class SubjectKind(val id: String, val label: String, val esLabel: String) {
        VEHICLE("VEHICLE", "Vehicle", "Vehiculo"),
        AIRCRAFT("AIRCRAFT", "Aircraft", "Aeronave"),
        AGENT("AGENT", "Agent", "Agente"),
        FACILITY("FACILITY", "Facility", "Instalacion"),
        ACCESSORY("ACCESSORY", "Accessory", "Equipo")
    }

    enum class VerificationBasis(val code: String, val enLabel: String, val esLabel: String) {
        VISUAL_ID("VISUAL_ID", "Visual ID", "Identificacion visual"),
        COWITNESSED_FLIGHT_TRACK("COWITNESSED_FLIGHT_TRACK", "Co-witnessed Flight Track", "Ruta de vuelo co-observada"),
        FIXED_BUILDING_OR_REPEATER("FIXED_BUILDING_OR_REPEATER", "Fixed Building / Repeater", "Edificio fijo / Repetidor"),
        MISSED_VISUAL_SIGHTING("MISSED_VISUAL_SIGHTING", "Missed Visual Sighting", "Sin avistamiento visual")
    }

    internal fun buildPacketSnapshotJson(
        context: android.content.Context,
        targetUuid: String,
        threat: org.tucsoncommunity.kokoho.posture.EvaluatedThreat?,
        derivedCard: org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo?,
        nowMs: Long = System.currentTimeMillis(),
        suspicionWeight: Double? = null,
        suspicionReasonTags: List<String> = emptyList()
    ): String {
        val normUuid = KokohoSignatures.normalizeEntityId(targetUuid)
        val graphEntity = org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.findEntity(normUuid)
        val allRfByHz = org.tucsoncommunity.kokoho.sdr.RadioLog.peekEntries()
            .associateBy { it.freqHz }

        val facetKeys = LinkedHashSet<String>()
        threat?.evidenceSources?.forEach { if (it.facetKey.isNotBlank()) facetKeys += it.facetKey.trim() }
        derivedCard?.constituentEmitterKeys?.forEach { if (it.isNotBlank()) facetKeys += it.trim() }
        graphEntity?.derivedCard?.constituentEmitterKeys?.forEach { if (it.isNotBlank()) facetKeys += it.trim() }
        threat?.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { hw ->
            if (hw.length == 17 && hw.count { c -> c == ':' } == 5) facetKeys += "hw:mac:$hw"
        }

        val facetsArr = org.json.JSONArray()
        for (fk in facetKeys.take(24)) {
            val badge = threat?.evidenceSources?.firstOrNull { it.facetKey.equals(fk, ignoreCase = true) }
            val macCandidate = fk.substringAfterLast("mac:", "").substringAfterLast("kit:bwc:", "")
                .substringAfterLast("kit:printer:", "").substringAfterLast("kit:radio:", "")
                .substringAfterLast("kit:mdt:", "").trim()
                .takeIf { it.length == 17 && it.count { c -> c == ':' } == 5 }
                ?.let { KokohoSignatures.normalizeMac(it) }
            val devSnap = macCandidate?.let {
                org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(it)
            }
            val rfHz = if (fk.startsWith("rf:chan:", ignoreCase = true)) {
                fk.removePrefix("rf:chan:").removePrefix("RF:CHAN:").substringBefore(':').toLongOrNull()
            } else {
                null
            }
            val rfSnap = rfHz?.let { allRfByHz[it] }

            val item = org.json.JSONObject()
            item.put("facet_key", fk)
            badge?.kind?.takeIf { it.isNotBlank() }?.let { item.put("kind", it) }
            when {
                devSnap != null -> {
                    item.put("rssi_dbm", devSnap.rssi)
                    item.put("best_rssi_dbm", devSnap.bestRssi)
                    item.put("first_seen_ms", devSnap.firstSeen)
                    item.put("last_seen_ms", devSnap.lastSeen)
                    devSnap.name?.takeIf { it.isNotBlank() }?.let { item.put("ssid", it) }
                }
                rfSnap != null -> {
                    item.put("snr_db", rfSnap.peakSnrDb)
                    item.put("p25_verified", rfSnap.p25 || rfSnap.p25Nac != null)
                    rfSnap.p25Nac?.let { item.put("p25_nac", "%03X".format(java.util.Locale.US, it)) }
                    item.put("repeat_flag", rfSnap.repeat)
                    item.put("span_m", kotlin.math.round(rfSnap.travelSpanM * 10.0) / 10.0)
                    item.put("first_seen_ms", rfSnap.firstSeen)
                    item.put("last_seen_ms", rfSnap.lastSeen)
                }
                badge != null -> {
                    item.put("last_seen_ms", badge.lastSeenMs)
                }
            }
            facetsArr.put(item)
        }

        val slicesArr = org.json.JSONArray()
        for (sl in graphEntity?.recentSlices.orEmpty().takeLast(8)) {
            slicesArr.put(
                org.json.JSONObject()
                    .put("start_ms", sl.sliceStartMs)
                    .put("end_ms", sl.sliceEndMs)
                    .put("lat", sl.lat)
                    .put("lon", sl.lon)
                    .put("radius_m", kotlin.math.round(sl.plausibilityRadiusM))
                    .put("peak_db", sl.peakSignalDb)
                    .put("samples", sl.sampleCount)
            )
        }

        val root = org.json.JSONObject()
        root.put("entity_uuid", normUuid)
        root.put("captured_at_ms", nowMs)
        (threat?.updatedAtMs ?: graphEntity?.lastSeenMs)?.takeIf { it > 0L }?.let { root.put("entity_updated_at_ms", it) }
        (threat?.agency?.id ?: graphEntity?.agencyCode)?.let { root.put("agency_code", it) }
        (threat?.whatCode ?: graphEntity?.whatCode ?: derivedCard?.whatResolution)?.let { root.put("what_code", it) }
        (threat?.uncertaintyRadiusM ?: graphEntity?.uncertaintyRadiusM?.toInt())?.let { root.put("uncertainty_radius_m", it) }
        (threat?.overallConfidence)?.let { root.put("overall_confidence_pct", it) }
        (threat?.lat ?: graphEntity?.lat)?.let { root.put("lat", it) }
        (threat?.lon ?: graphEntity?.lon)?.let { root.put("lon", it) }
        root.put("facets", facetsArr)
        if (slicesArr.length() > 0) {
            root.put("recent_slices", slicesArr)
        }
        if (suspicionWeight != null && suspicionWeight.isFinite()) {
            root.put("suspicion_weight", suspicionWeight.coerceIn(-1.0, 1.0))
        }
        if (suspicionReasonTags.isNotEmpty()) {
            val tagsArr = org.json.JSONArray()
            suspicionReasonTags.forEach { tagsArr.put(it) }
            root.put("suspicion_reason_tags", tagsArr)
        }
        return root.toString()
    }

    data class SuspicionWeightChoice(
        val weight: Double,
        val enLabel: String,
        val esLabel: String
    )

    val SUSPICION_WEIGHT_CHOICES = listOf(
        SuspicionWeightChoice(1.0, "Confirmed Tactical (+1.0)", "Táctico Confirmado (+1.0)"),
        SuspicionWeightChoice(0.5, "Likely Suspicious (+0.5)", "Probable Sospechoso (+0.5)"),
        SuspicionWeightChoice(0.0, "Unsure (0.0)", "Incierto (0.0)"),
        SuspicionWeightChoice(-0.5, "Likely Benign (-0.5)", "Probable Benigno (-0.5)"),
        SuspicionWeightChoice(-1.0, "Clearly Benign (-1.0)", "Claramente Benigno (-1.0)")
    )

    private val AIRBORNE_SURVEY_TAGS = listOf(
        "Flight Training",
        "Grid / Survey",
        "Private / Charter",
        "Medevac / News",
        "Sustained Orbit / ISR"
    )

    private val GROUND_SURVEY_TAGS = listOf(
        "Retail / POS",
        "Home / Business Wi-Fi",
        "Static Utility / Repeater",
        "Commercial Fleet",
        "Unmarked / Tactical"
    )

    internal class SuspicionSurveyController(
        val container: LinearLayout,
        val getSelectedWeight: () -> Double?,
        val getSelectedTags: () -> List<String>,
        val isMuteAlertsChecked: () -> Boolean
    )

    /**
     * Reusable Suspicion Feedback Survey widget shared between the standalone `(thumbs-up / thumbs-down)`
     * modal on Entity Details and the False Positive report modal.
     * Starts with NOTHING pre-selected (`selectedWeight == null`, `selectedTags == empty`) unless [existingFeedback] is supplied.
     */
    internal fun buildSuspicionSurveyWidget(
        activity: AppCompatActivity,
        isAirborne: Boolean,
        existingFeedback: KokohoSignatures.SuspicionFeedbackRecord? = null
    ): SuspicionSurveyController {
        var selectedWeight: Double? = existingFeedback?.weight
        val selectedTags = LinkedHashSet<String>().apply {
            existingFeedback?.reasonTags?.let { addAll(it) }
        }

        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(activity, 4), 0, dp(activity, 6))
        }

        val ratingHeader = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Suspicion Rating (select to weight classification)",
                "Nivel de Sospecha (selecciona para ajustar peso)"
            )
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
            setPadding(dp(activity, 2), dp(activity, 4), 0, dp(activity, 6))
        }
        wrap.addView(ratingHeader)

        val weightListCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val weightButtons = LinkedHashMap<Double, TextView>()
        fun syncWeightButtons() {
            val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
            for ((wVal, tv) in weightButtons) {
                val active = selectedWeight != null && kotlin.math.abs(selectedWeight!! - wVal) < 0.05
                tv.background = KokohoJourneyUi.pillDrawable(
                    activity,
                    if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                    if (active) activeStroke else KokohoJourneyUi.borderSubtle(activity),
                    radiusDp = 12
                )
                tv.setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
            }
        }
        for (choice in SUSPICION_WEIGHT_CHOICES) {
            val btn = TextView(activity).apply {
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, choice.enLabel, choice.esLabel)
                tag = "suspicion_weight:${choice.weight}"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(activity, 6)
                }
                setOnClickListener {
                    selectedWeight = if (selectedWeight != null && kotlin.math.abs(selectedWeight!! - choice.weight) < 0.05) {
                        null
                    } else {
                        choice.weight
                    }
                    syncWeightButtons()
                }
            }
            weightButtons[choice.weight] = btn
            weightListCol.addView(btn)
        }
        syncWeightButtons()
        wrap.addView(weightListCol)

        val contextHeader = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Observed Context (optional)",
                "Contexto Observado (opcional)"
            )
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
            setPadding(dp(activity, 2), dp(activity, 8), 0, dp(activity, 6))
        }
        wrap.addView(contextHeader)

        val chipPool = if (isAirborne) AIRBORNE_SURVEY_TAGS else GROUND_SURVEY_TAGS
        val chipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(activity, 2), 0, dp(activity, 4))
        }
        val chipsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipsRow)
        }
        val chipViews = LinkedHashMap<String, TextView>()
        fun syncChipViews() {
            val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
            for ((lbl, tv) in chipViews) {
                val active = lbl in selectedTags
                tv.background = KokohoJourneyUi.pillDrawable(
                    activity,
                    if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                    if (active) activeStroke else KokohoJourneyUi.borderSubtle(activity),
                    radiusDp = 999
                )
                tv.setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
            }
        }
        for (lbl in chipPool) {
            val chip = TextView(activity).apply {
                text = lbl
                tag = "suspicion_tag:$lbl"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(activity, 12), dp(activity, 7), dp(activity, 12), dp(activity, 7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(activity, 6) }
                setOnClickListener {
                    if (!selectedTags.remove(lbl)) selectedTags.add(lbl)
                    syncChipViews()
                }
            }
            chipViews[lbl] = chip
            chipsRow.addView(chip)
        }
        syncChipViews()
        wrap.addView(chipsScroll)

        val muteCheck = CheckBox(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Mute alerts for this specific entity",
                "Silenciar alertas para esta entidad específica"
            )
            textSize = 13.5f
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            isChecked = existingFeedback?.muteAlerts == true
            setPadding(dp(activity, 6), dp(activity, 6), 0, dp(activity, 2))
        }
        wrap.addView(muteCheck)

        return SuspicionSurveyController(
            container = wrap,
            getSelectedWeight = { selectedWeight },
            getSelectedTags = { selectedTags.toList() },
            isMuteAlertsChecked = { muteCheck.isChecked }
        )
    }

    /**
     * Opens the standalone Suspicion Feedback Survey modal from the single `(thumbs-up / thumbs-down)`
     * pill button next to Affiliation on Entity Details. Nothing is pre-selected unless already rated.
     * Dismisses on completion or via the top-right `X` button.
     */
    fun openSuspicionSurveyModal(
        activity: AppCompatActivity,
        entityUuid: String,
        initialAgency: KokohoAgency = KokohoAgency.SUSPICIOUS,
        lat: Double? = null,
        lon: Double? = null,
        isAirborneHint: Boolean = false,
        onSaved: () -> Unit = {}
    ): android.app.Dialog {
        val targetUuid = KokohoSignatures.normalizeEntityId(entityUuid)
        val threat = KokohoPostureEngine.findThreatByUuid(activity, targetUuid)
        val derivedCard = threat?.derivedCard
            ?: org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.findEntity(targetUuid)?.derivedCard
        val facets = buildList {
            threat?.evidenceSources?.forEach { if (it.facetKey.isNotBlank()) add(it.facetKey) }
            derivedCard?.constituentEmitterKeys?.forEach { if (it.isNotBlank()) add(it) }
            threat?.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()
        val airHex = threat?.aircraftHex ?: facets.firstNotNullOfOrNull { fk ->
            if (fk.startsWith("adsb:icao:", ignoreCase = true) || fk.startsWith("ICAO:", ignoreCase = true)) {
                fk.substringAfterLast(':').trim().removePrefix("~").uppercase(java.util.Locale.US).takeIf { it.length == 6 }
            } else null
        }
        val isAirborne = isAirborneHint || threat?.isAircraft == true || threat?.isDrone == true || airHex != null
        val existingFb = KokohoSignatures.getSuspicionFeedback(activity, targetUuid, airHex, facets)

        val modalW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = modalW
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceBg(activity), KokohoJourneyUi.borderStrong(activity), 18)
            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val titleTv = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Suspicion Feedback",
                "Evaluación de Sospecha"
            )
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Close"
            background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceElevated(activity), KokohoJourneyUi.borderSubtle(activity))
            setImageDrawable(KokohoJourneyUi.VectorIconDrawable(activity, KokohoJourneyUi.VectorIconKind.CLOSE_X, strokeColor = KokohoJourneyUi.inkPrimary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val survey = buildSuspicionSurveyWidget(activity, isAirborne = isAirborne, existingFeedback = existingFb)
        body.addView(survey.container)

        val noteInput = EditText(activity).apply {
            hint = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Optional note (what you observed)...",
                "Nota opcional (lo que observaste)..."
            )
            setText(existingFb?.notes.orEmpty())
            textSize = 14f
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            setHintTextColor(KokohoJourneyUi.inkMuted(activity))
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceCard(activity), KokohoJourneyUi.borderSubtle(activity), 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 6)
            }
        }
        body.addView(noteInput)
        scroll.addView(body)
        outer.addView(scroll)

        val saveBtn = KokohoJourneyUi.primaryActionButton(
            activity,
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, "Save Feedback", "Guardar Evaluación")
        ) {
            val chosenWeight = survey.getSelectedWeight()
            val chosenTags = survey.getSelectedTags()
            val noteText = noteInput.text?.toString()?.trim().orEmpty()
            if (chosenWeight == null && chosenTags.isEmpty() && !survey.isMuteAlertsChecked()) {
                Toast.makeText(activity, "Select a suspicion rating or context tag first", Toast.LENGTH_SHORT).show()
                return@primaryActionButton
            }
            val effWeight = chosenWeight ?: when {
                chosenTags.any { it.contains("Tactical", true) || it.contains("Orbit", true) } -> 0.5
                chosenTags.isNotEmpty() -> -0.5
                else -> 0.0
            }
            val nowMs = System.currentTimeMillis()
            KokohoSignatures.saveSuspicionFeedback(
                activity,
                KokohoSignatures.SuspicionFeedbackRecord(
                    targetKey = targetUuid,
                    entityUuid = targetUuid,
                    aircraftHex = airHex,
                    facetKeys = facets,
                    weight = effWeight,
                    reasonTags = chosenTags,
                    muteAlerts = survey.isMuteAlertsChecked(),
                    notes = noteText,
                    updatedAtMs = nowMs
                )
            )
            val summaryNotes = buildList {
                add(String.format(java.util.Locale.US, "Suspicion weight %+.1f", effWeight))
                if (chosenTags.isNotEmpty()) add(chosenTags.joinToString(", "))
                if (noteText.isNotEmpty()) add(noteText)
            }.joinToString(" · ")
            val packetJson = buildPacketSnapshotJson(
                context = activity,
                targetUuid = targetUuid,
                threat = threat,
                derivedCard = derivedCard,
                nowMs = nowMs,
                suspicionWeight = effWeight,
                suspicionReasonTags = chosenTags
            )
            val rec = WitnessReportRecord(
                targetKey = targetUuid,
                entityUuid = targetUuid,
                agencyCode = if (effWeight < 0.0) "Civilian" else initialAgency.id,
                notes = summaryNotes,
                reportKind = if (effWeight <= -0.5) "FALSE_POSITIVE" else "SUSPICION_FEEDBACK",
                subjectKind = if (isAirborne) "AIRCRAFT" else "DEVICE",
                confidencePct = ((kotlin.math.abs(effWeight) * 50.0) + 50.0).toInt().coerceIn(50, 100),
                lat = lat ?: threat?.lat,
                lon = lon ?: threat?.lon,
                verificationBasis = if (isAirborne) VerificationBasis.COWITNESSED_FLIGHT_TRACK.code else VerificationBasis.VISUAL_ID.code,
                packetSnapshotJson = packetJson
            )
            KokohoSignatures.saveWitnessReport(activity, rec, syncRemote = true)
            org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordUserInteraction(
                context = activity,
                action = "SUSPICION_SURVEY",
                targetKey = targetUuid,
                detail = "w=$effWeight;tags=${chosenTags.joinToString("|")}"
            )
            dialog.dismiss()
            onSaved()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 12)
            }
        }
        outer.addView(saveBtn)

        dialog.setContentView(outer, ViewGroup.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalW, ViewGroup.LayoutParams.WRAP_CONTENT)
        KokohoJourneyUi.attachKeyboardScrollPadding(dialog, outer)
        return dialog
    }

    private data class CraftSpec(val make: String, val model: String, val bodyOrAirframe: String)

    private val WHEELED_CATALOG = listOf(
        CraftSpec("Chevrolet", "Tahoe", "SUV"),
        CraftSpec("Chevrolet", "Suburban", "SUV"),
        CraftSpec("Chevrolet", "Silverado", "Pickup"),
        CraftSpec("Chevrolet", "Colorado", "Pickup"),
        CraftSpec("Chevrolet", "Express", "Van"),
        CraftSpec("Chevrolet", "Malibu", "Sedan"),
        CraftSpec("Ford", "Explorer", "SUV"),
        CraftSpec("Ford", "Expedition", "SUV"),
        CraftSpec("Ford", "F-150", "Pickup"),
        CraftSpec("Ford", "F-250", "Pickup"),
        CraftSpec("Ford", "Transit", "Van"),
        CraftSpec("Ford", "Taurus", "Sedan"),
        CraftSpec("Dodge", "Charger", "Sedan"),
        CraftSpec("Dodge", "Durango", "SUV"),
        CraftSpec("Ram", "1500", "Pickup"),
        CraftSpec("Ram", "2500", "Pickup"),
        CraftSpec("Ram", "ProMaster", "Van"),
        CraftSpec("GMC", "Yukon", "SUV"),
        CraftSpec("GMC", "Sierra", "Pickup"),
        CraftSpec("Toyota", "Tacoma", "Pickup"),
        CraftSpec("Toyota", "4Runner", "SUV"),
        CraftSpec("Toyota", "Tundra", "Pickup"),
        CraftSpec("Jeep", "Grand Cherokee", "SUV"),
        CraftSpec("Nissan", "Frontier", "Pickup"),
        CraftSpec("Nissan", "Pathfinder", "SUV")
    )

    private val FLOWN_CATALOG = listOf(
        CraftSpec("Airbus", "AS350 / H125", "Helicopter"),
        CraftSpec("Airbus", "H145", "Helicopter"),
        CraftSpec("Bell", "407", "Helicopter"),
        CraftSpec("Bell", "412", "Helicopter"),
        CraftSpec("Bell", "206", "Helicopter"),
        CraftSpec("Sikorsky", "UH-60 Black Hawk", "Helicopter"),
        CraftSpec("MD Helicopters", "MD500", "Helicopter"),
        CraftSpec("Robinson", "R44", "Helicopter"),
        CraftSpec("Cessna", "182 Skylane", "Fixed-Wing Single"),
        CraftSpec("Cessna", "206 Stationair", "Fixed-Wing Single"),
        CraftSpec("Cessna", "208 Caravan", "Turboprop"),
        CraftSpec("Beechcraft", "King Air 350", "Turboprop"),
        CraftSpec("Pilatus", "PC-12", "Turboprop"),
        CraftSpec("De Havilland", "Dash 8", "Turboprop"),
        CraftSpec("Cessna", "Citation", "Jet"),
        CraftSpec("Gulfstream", "G550", "Jet")
    )

    private val LE_ACCESSORY_TYPES = listOf(
        "Fleet Router",
        "Tactical Drone",
        "Bodycam",
        "Pole Cam / Pelican Battery",
        "Citation Printer",
        "Portable Radio",
        "Other Tactical Kit"
    )

    private val CIVILIAN_ACCESSORY_TYPES = listOf(
        "Router",
        "Consumer Drone",
        "Personal Device",
        "Other"
    )

    private val ACCESSORY_TYPES = LE_ACCESSORY_TYPES

    private val AGENCY_HIERARCHY: LinkedHashMap<String, List<String>> = linkedMapOf(
        "Occupying Force" to listOf("Federal", "State", "Local"),
        "DHS" to listOf("ICE", "CBP", "HSI", "AMO", "FPS", "USBP", "ERO"),
        "DOJ" to listOf("FBI", "DEA", "ATF", "USMS"),
        "Local LE" to listOf("TPD", "PCSD", "AZDPS", "OVPD", "MPD", "SPPD", "UAPD", "SAR"),
        "Military" to listOf("Army", "Air Force", "Navy / USMC", "National Guard", "Private Military Contractor"),
        "Civilian" to emptyList(),
        "Commercial" to emptyList(),
        "Firefighter/EMS" to emptyList()
    )
    private val FP_AGENCIES = setOf("Civilian", "Commercial", "Firefighter/EMS")
    private val CHILD_TO_PARENT: Map<String, Pair<String, String>> = buildMap {
        for ((parent, kids) in AGENCY_HIERARCHY) {
            for (k in kids) put(k.lowercase(), parent to k)
        }
    }

    fun normalizePlateState(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z ]"), "").replace(Regex("\\s+"), " ").uppercase()
        if (cleaned.isEmpty()) return "AZ"
        return when (cleaned) {
            "US GOV", "USGOV", "US GOVERNMENT", "FED", "FEDERAL", "GOV", "GSA" -> "Fed"
            "SONORA", "SON", "SO" -> "SO"
            "ARIZONA" -> "AZ"
            "CALIFORNIA" -> "CA"
            "NEW MEXICO" -> "NM"
            "TEXAS" -> "TX"
            "BAJA CALIFORNIA" -> "BC"
            "CHIHUAHUA" -> "CH"
            "SINALOA" -> "SI"
            "MEXICO" -> "MX"
            else -> cleaned.replace(" ", "").take(3)
        }
    }

    private fun dp(act: AppCompatActivity, v: Int): Int =
        (v * act.resources.displayMetrics.density).toInt()

    fun open(
        activity: AppCompatActivity,
        mode: Mode,
        existingEntityUuid: String? = null,
        initialAgency: KokohoAgency? = null,
        droppedLat: Double? = null,
        droppedLon: Double? = null,
        requestPickPhoto: (((String) -> Unit) -> Unit)? = null,
        panicId: String? = null,
        onSubmitted: (entityKey: String) -> Unit
    ) {
        val targetUuid = existingEntityUuid?.let { KokohoSignatures.normalizeEntityId(it) }
            ?: KokohoPostureEngine.deterministicUuidV5(
                "dropped:${droppedLat ?: 0.0}:${droppedLon ?: 0.0}:${System.currentTimeMillis()}"
            )
        val existing = existingEntityUuid?.let { KokohoSignatures.getWitnessReport(activity, it, approvedOnly = false) }
        val threat = existingEntityUuid?.let { KokohoPostureEngine.findThreatByUuid(activity, it) }
        val derivedCard = threat?.derivedCard
            ?: existingEntityUuid?.let { org.tucsoncommunity.kokoho.posture.KokohoGraphBridge.findEntity(it)?.derivedCard }
        var selectedAgency = existing?.agencyCode?.let { KokohoAgency.fromCode(it) }
            ?: initialAgency
            ?: threat?.agency
            ?: KokohoAgency.UNKNOWN
        var selectedSubject = SubjectKind.entries.firstOrNull { it.id.equals(existing?.subjectKind, ignoreCase = true) }
            ?: derivedCard?.subjectKindHint?.let { hint ->
                SubjectKind.entries.firstOrNull { it.id.equals(hint, ignoreCase = true) }
            }
            ?: when {
                threat?.isAircraft == true || threat?.isDrone == true -> SubjectKind.AIRCRAFT
                !existing?.vehicleNumber.isNullOrBlank() || !existing?.plateNumber.isNullOrBlank() || threat != null -> SubjectKind.VEHICLE
                !existing?.accessoryKind.isNullOrBlank() -> SubjectKind.ACCESSORY
                else -> SubjectKind.AGENT
            }
        var selectedVerificationBasis = VerificationBasis.entries.firstOrNull {
            it.code.equals(existing?.verificationBasis, ignoreCase = true)
        } ?: when {
            mode == Mode.FALSE_POSITIVE -> VerificationBasis.FIXED_BUILDING_OR_REPEATER
            selectedSubject == SubjectKind.AIRCRAFT -> VerificationBasis.COWITNESSED_FLIGHT_TRACK
            else -> VerificationBasis.VISUAL_ID
        }
        var selectedPersonId: String? = existing?.personId
        var selectedAccessoryType = existing?.accessoryKind?.takeIf { it.isNotBlank() } ?: ACCESSORY_TYPES.first()
        val attachedPhotos = ArrayList<String>().apply {
            existing?.allPhotos()?.let { addAll(it) }
        }

        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceBg(activity), KokohoJourneyUi.borderStrong(activity), 18)
            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
        }

        // Modal Header
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 10))
        }
        val titleTv = TextView(activity).apply {
            text = mode.headerTitle
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Cancel"
            background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceElevated(activity), KokohoJourneyUi.borderSubtle(activity))
            setImageDrawable(KokohoJourneyUi.VectorIconDrawable(activity, KokohoJourneyUi.VectorIconKind.CLOSE_X, strokeColor = KokohoJourneyUi.inkPrimary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(form)
        outer.addView(scroll)

        fun styledInput(hintText: String, initialValue: String = "", multiLine: Boolean = false): EditText =
            EditText(activity).apply {
                hint = hintText
                setText(initialValue)
                textSize = 14.5f
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
                setHintTextColor(KokohoJourneyUi.inkMuted(activity))
                setSingleLine(!multiLine)
                if (multiLine) {
                    minLines = 3
                    gravity = Gravity.TOP or Gravity.START
                }
                setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11))
                background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceCard(activity), KokohoJourneyUi.borderSubtle(activity), 10)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(activity, 8)
                }
            }

        fun sectionCaption(textStr: String): TextView = TextView(activity).apply {
            text = textStr
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.accentText(activity))
            setPadding(dp(activity, 2), dp(activity, 10), 0, dp(activity, 4))
        }

        fun buildNearbySignalsOptInSection(): Pair<LinearLayout, CheckBox> {
            val windowMin = RecentSignalRingBuffer.observedSpanMinutes(System.currentTimeMillis())
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(activity, 8), 0, dp(activity, 2))
            }
            val shareAllCheck = CheckBox(activity).apply {
                text = "Share all nearby signals from the last $windowMin min"
                textSize = 13.5f
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
                buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
                isChecked = false
                setPadding(dp(activity, 6), dp(activity, 4), 0, dp(activity, 2))
            }
            val disclosureTv = TextView(activity).apply {
                text = "Flagged and candidate vehicle signals from the last 10 min are attached automatically. Checking this box also includes ordinary nearby Wi-Fi and Bluetooth signals heard along your path over the last $windowMin min, which may reveal the blocks you traveled."
                textSize = 12f
                setTextColor(KokohoJourneyUi.inkMuted(activity))
                setPadding(dp(activity, 8), 0, dp(activity, 4), dp(activity, 4))
            }
            wrap.addView(shareAllCheck)
            wrap.addView(disclosureTv)
            return wrap to shareAllCheck
        }

        fun buildVerificationBasisSection(): LinearLayout {
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            wrap.addView(
                sectionCaption(
                    org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                        activity,
                        "Verification Basis",
                        "Base de Verificacion"
                    )
                )
            )
            val chipsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(activity, 2), 0, dp(activity, 4))
            }
            val chipsScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipsRow)
            }
            val basisViews = LinkedHashMap<VerificationBasis, TextView>()
            fun syncBasisChips() {
                val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
                for ((basis, tv) in basisViews) {
                    val active = basis == selectedVerificationBasis
                    tv.background = KokohoJourneyUi.pillDrawable(
                        activity,
                        if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                        if (active) activeStroke else KokohoJourneyUi.borderSubtle(activity),
                        radiusDp = 999
                    )
                    tv.setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
                }
            }
            for (basis in VerificationBasis.entries) {
                val chipTv = TextView(activity).apply {
                    text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, basis.enLabel, basis.esLabel)
                    tag = "verification_basis:${basis.code}"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(activity, 11), dp(activity, 7), dp(activity, 11), dp(activity, 7))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (basis != VerificationBasis.entries.last()) marginEnd = dp(activity, 6)
                    }
                    setOnClickListener {
                        selectedVerificationBasis = basis
                        syncBasisChips()
                    }
                }
                basisViews[basis] = chipTv
                chipsRow.addView(chipTv)
            }
            syncBasisChips()
            wrap.addView(chipsScroll)
            return wrap
        }

        // ---- Mode-Specific Form Construction ----
        if (mode == Mode.FALSE_POSITIVE) {
            val fpFacets = buildList {
                threat?.evidenceSources?.forEach { if (it.facetKey.isNotBlank()) add(it.facetKey) }
                derivedCard?.constituentEmitterKeys?.forEach { if (it.isNotBlank()) add(it) }
                threat?.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { add(it) }
            }.distinct()
            val fpHex = threat?.aircraftHex
            val existingFb = KokohoSignatures.getSuspicionFeedback(activity, targetUuid, fpHex, fpFacets)
            val isAirborneFp = selectedSubject == SubjectKind.AIRCRAFT || threat?.isAircraft == true || threat?.isDrone == true
            val infoTv = TextView(activity).apply {
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                    activity,
                    "Rate suspicion weight and select context (or describe the verified source) to refine classification:",
                    "Califica el peso de sospecha y selecciona el contexto (o describe la fuente) para refinar firmas:"
                )
                textSize = 13.5f
                setTextColor(KokohoJourneyUi.inkSecondary(activity))
            }
            val fpSurvey = buildSuspicionSurveyWidget(
                activity = activity,
                isAirborne = isAirborneFp,
                existingFeedback = existingFb
            )
            val fpBasisSection = buildVerificationBasisSection()
            val verifiedDetailsInput = styledInput(
                "Optional details (e.g. flight training plane, retail POS router, apartment AP)...",
                existing?.takeIf { it.reportKind == "FALSE_POSITIVE" }?.notes.orEmpty(),
                multiLine = true
            )
            val suppressCheckbox = CheckBox(activity).apply {
                text = "Suppress / hide this detection on my map & monitor"
                textSize = 14f
                setTextColor(KokohoJourneyUi.inkPrimary(activity))
                buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
                isChecked = false
                setPadding(dp(activity, 6), dp(activity, 8), 0, dp(activity, 6))
            }
            val (fpSignalsWrap, fpShareAllCheck) = buildNearbySignalsOptInSection()
            form.addView(infoTv)
            form.addView(fpSurvey.container)
            form.addView(fpBasisSection)
            form.addView(verifiedDetailsInput)
            form.addView(suppressCheckbox)
            form.addView(fpSignalsWrap)

            val submitBtn = KokohoJourneyUi.primaryActionButton(activity, "Submit False Positive") {
                val chosenWeight = fpSurvey.getSelectedWeight()
                val chosenTags = fpSurvey.getSelectedTags()
                val rawDetail = verifiedDetailsInput.text?.toString()?.trim().orEmpty()
                if (chosenWeight == null && chosenTags.isEmpty() && rawDetail.isEmpty()) {
                    Toast.makeText(activity, "Select a suspicion rating, context tag, or enter details", Toast.LENGTH_SHORT).show()
                    return@primaryActionButton
                }
                val effWeight = chosenWeight ?: -1.0
                val detail = buildList {
                    if (chosenTags.isNotEmpty()) add(chosenTags.joinToString(", "))
                    if (rawDetail.isNotEmpty()) add(rawDetail)
                    if (isEmpty()) add(String.format(java.util.Locale.US, "False positive (weight %+.1f)", effWeight))
                }.joinToString(" · ")
                val submitNowMs = System.currentTimeMillis()
                KokohoSignatures.saveSuspicionFeedback(
                    activity,
                    KokohoSignatures.SuspicionFeedbackRecord(
                        targetKey = targetUuid,
                        entityUuid = targetUuid,
                        aircraftHex = fpHex,
                        facetKeys = fpFacets,
                        weight = effWeight,
                        reasonTags = chosenTags,
                        muteAlerts = fpSurvey.isMuteAlertsChecked() || suppressCheckbox.isChecked,
                        notes = rawDetail,
                        updatedAtMs = submitNowMs
                    )
                )
                val attachedSignals = RecentSignalRingBuffer.snapshotDtosForReport(
                    context = activity,
                    nowMs = submitNowMs,
                    includeAmbient = fpShareAllCheck.isChecked
                )
                val packetJson = buildPacketSnapshotJson(
                    context = activity,
                    targetUuid = targetUuid,
                    threat = threat,
                    derivedCard = derivedCard,
                    nowMs = submitNowMs,
                    suspicionWeight = effWeight,
                    suspicionReasonTags = chosenTags
                )
                val rec = WitnessReportRecord(
                    targetKey = targetUuid,
                    entityUuid = targetUuid,
                    agencyCode = selectedAgency.id,
                    notes = detail,
                    reportKind = "FALSE_POSITIVE",
                    subjectKind = if (isAirborneFp) "AIRCRAFT" else "DEVICE",
                    lat = droppedLat ?: threat?.lat,
                    lon = droppedLon ?: threat?.lon,
                    nearbySignals = attachedSignals,
                    verificationBasis = selectedVerificationBasis.code,
                    packetSnapshotJson = packetJson
                )
                KokohoSignatures.saveWitnessReport(activity, rec, syncRemote = true)
                if (suppressCheckbox.isChecked) {
                    KokohoSignatures.setEntityWhitelisted(activity, targetUuid, true)
                }
                org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordUserInteraction(
                    context = activity,
                    action = "REPORT_FALSE_POSITIVE",
                    targetKey = targetUuid,
                    detail = "w=$effWeight;$detail"
                )
                dialog.dismiss()
                onSubmitted("kokoho:$targetUuid")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 14) }
            }
                outer.addView(submitBtn)
                val modalW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
                outer.minimumWidth = modalW
                dialog.setContentView(outer, ViewGroup.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT))
                dialog.show()
                dialog.window?.setLayout(modalW, ViewGroup.LayoutParams.WRAP_CONTENT)
                return
            }

            if (mode == Mode.BUG_REPORT) {
                val infoTv = TextView(activity).apply {
                    text = "Describe what happened or behaved unexpectedly (local telemetry context is attached automatically):"
                    textSize = 13.5f
                    setTextColor(KokohoJourneyUi.inkSecondary(activity))
                }
                val bugInput = styledInput("Bug report details…", multiLine = true)
                form.addView(infoTv)
                form.addView(bugInput)

                val submitBtn = KokohoJourneyUi.primaryActionButton(activity, "Submit Bug Report") {
                    val detail = bugInput.text?.toString()?.trim().orEmpty()
                    if (detail.isEmpty()) {
                        Toast.makeText(activity, "Please enter bug report details", Toast.LENGTH_SHORT).show()
                        return@primaryActionButton
                    }
                    org.tucsoncommunity.kokoho.posture.KokohoHubClient.submitBugReport(
                        context = activity,
                        category = "Map / Detection",
                        summary = detail,
                        targetKey = targetUuid,
                        lat = droppedLat,
                        lon = droppedLon,
                        includeDiagnostics = true
                    )
                    org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordUserInteraction(
                        context = activity,
                        action = "REPORT_BUG",
                        targetKey = targetUuid,
                        detail = detail
                    )
                    dialog.dismiss()
                    onSubmitted("kokoho:$targetUuid")
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(activity, 14) }
                }
                outer.addView(submitBtn)
                val modalW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
                outer.minimumWidth = modalW
                dialog.setContentView(outer, ViewGroup.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT))
                dialog.show()
                dialog.window?.setLayout(modalW, ViewGroup.LayoutParams.WRAP_CONTENT)
                return
            }

        // ---- LAW_ENFORCEMENT / CONFIRM_REFINE Adaptive Wizard ----
        fun pillsForAttributedAgency(ag: KokohoAgency, hints: List<String>): List<String> {
            if (ag == KokohoAgency.UNKNOWN || ag == KokohoAgency.SUSPICIOUS || ag == KokohoAgency.DRONE) {
                return emptyList()
            }
            val hintUpper = hints.map { it.trim().uppercase() }
            if ("DOD_PMC" in hintUpper || "PRIVATE_MILITARY_CONTRACTOR" in hintUpper) {
                return listOf("Military", "Private Military Contractor")
            }
            return when (ag) {
                KokohoAgency.DHS_ICE -> listOf("DHS", "ICE")
                KokohoAgency.DHS_CBP -> listOf("DHS", "CBP")
                KokohoAgency.DHS_HSI -> listOf("DHS", "HSI")
                KokohoAgency.DHS_AMO -> listOf("DHS", "AMO")
                KokohoAgency.DHS_FPS -> listOf("DHS", "FPS")
                KokohoAgency.DHS_INTEROP -> listOf("DHS")
                KokohoAgency.FBI -> listOf("DOJ", "FBI")
                KokohoAgency.DEA -> listOf("DOJ", "DEA")
                KokohoAgency.USMS -> listOf("DOJ", "USMS")
                KokohoAgency.DOJ -> listOf("DOJ")
                KokohoAgency.FEDERAL -> listOf("Occupying Force", "Federal")
                KokohoAgency.STATE_POLICE -> listOf("Local LE", "State Police")
                KokohoAgency.COUNTY_SHERIFF -> listOf("Local LE", "Sheriff")
                KokohoAgency.CITY_POLICE -> listOf("Local LE", "Police")
                KokohoAgency.SAR -> listOf("Local LE", "SAR")
                KokohoAgency.MILITARY -> listOf("Military")
                KokohoAgency.FIRE -> listOf("Firefighter/EMS")
                KokohoAgency.DRONE, KokohoAgency.SUSPICIOUS, KokohoAgency.UNKNOWN -> emptyList()
            }
        }
        val selectedAgencyPills = ArrayList<String>().apply {
            if (mode == Mode.FALSE_POSITIVE) {
                add("Civilian")
            } else {
                addAll(pillsForAttributedAgency(selectedAgency, derivedCard?.agencyPillsHint.orEmpty()))
            }
        }
        form.addView(sectionCaption(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, "1. Agency / Affiliation Pills", "1. Agencia / Afiliacion")))
        val selectedPillsWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        }
        val selectedPillsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(selectedPillsWrap)
        }
        val agencySearchInput = styledInput(
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, "Type DHS, HSI, Occupying Force, Civilian...", "Escribe DHS, HSI, Fuerza Ocupante, Civil..."),
            ""
        )
        val agencySugWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        }
        val agencySugScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(agencySugWrap)
        }
        val fpNoticeBanner = TextView(activity).apply {
            text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Non-LE affiliation selected: saves as False Positive report.",
                "Afiliacion no policial: se guardara como Falso Positivo."
            )
            textSize = 12f
            setTextColor(if (KokohoJourneyUi.isDarkUi(activity)) 0xFFBBF7D0.toInt() else 0xFF166534.toInt())
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
            background = KokohoJourneyUi.pillDrawable(activity, 0x3322C55E, 0x8822C55E.toInt(), radiusDp = 8)
            visibility = View.GONE
        }
        fun resolvePrimaryAgency(): KokohoAgency {
            val joined = selectedAgencyPills.joinToString(" ").uppercase()
            return when {
                "ICE" in joined || "ERO" in joined -> KokohoAgency.DHS_ICE
                "CBP" in joined || "USBP" in joined -> KokohoAgency.DHS_CBP
                "HSI" in joined -> KokohoAgency.DHS_HSI
                "AMO" in joined -> KokohoAgency.DHS_AMO
                "FPS" in joined -> KokohoAgency.DHS_FPS
                "FBI" in joined -> KokohoAgency.FBI
                "DEA" in joined -> KokohoAgency.DEA
                "USMS" in joined -> KokohoAgency.USMS
                "ATF" in joined || "DOJ" in joined -> KokohoAgency.DOJ
                "MILITARY" in joined || "ARMY" in joined || "AIR FORCE" in joined || "NAVY" in joined || "NATIONAL GUARD" in joined -> KokohoAgency.MILITARY
                "AZDPS" in joined || "STATE" in joined || "HIGHWAY PATROL" in joined -> KokohoAgency.STATE_POLICE
                "PCSD" in joined || "PCSO" in joined || "MCSO" in joined || "SHERIFF" in joined -> KokohoAgency.COUNTY_SHERIFF
                "SAR" in joined -> KokohoAgency.SAR
                "TPD" in joined || "POLICE" in joined || "OVPD" in joined || "MPD" in joined || "SPPD" in joined || "UAPD" in joined || "LOCAL" in joined -> KokohoAgency.CITY_POLICE
                "FIRE" in joined || "EMS" in joined -> KokohoAgency.FIRE
                "DHS" in joined -> KokohoAgency.DHS_INTEROP
                "FEDERAL" in joined || "OCCUPYING FORCE" in joined -> KokohoAgency.FEDERAL
                else -> selectedAgency
            }
        }
        fun renderAgencyPills() {
            selectedPillsWrap.removeAllViews()
            val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
            for (pill in selectedAgencyPills.toList()) {
                val tv = TextView(activity).apply {
                    text = "$pill  ×"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.onAccentFill(activity))
                    setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
                    background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.accentFill(activity), activeStroke, radiusDp = 999)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    }
                    setOnClickListener {
                        selectedAgencyPills.remove(pill)
                        AGENCY_HIERARCHY[pill]?.let { kids -> selectedAgencyPills.removeAll(kids.toSet()) }
                        renderAgencyPills()
                    }
                }
                selectedPillsWrap.addView(tv)
            }
            val q = agencySearchInput.text?.toString()?.trim()?.lowercase().orEmpty()
            val selParents = selectedAgencyPills.filter { (AGENCY_HIERARCHY[it]?.isNotEmpty() == true) }
            val candidates = LinkedHashSet<String>()
            if (selParents.isNotEmpty()) {
                for (p in selParents) {
                    AGENCY_HIERARCHY[p].orEmpty().forEach { if (it !in selectedAgencyPills) candidates.add(it) }
                }
            } else {
                for ((p, kids) in AGENCY_HIERARCHY) {
                    if (p !in selectedAgencyPills) candidates.add(p)
                    if (q.isNotEmpty()) {
                        kids.forEach { if (it !in selectedAgencyPills && it.lowercase().contains(q)) candidates.add(it) }
                    }
                }
            }
            val filtered = if (q.isEmpty()) candidates.toList() else candidates.filter { it.lowercase().contains(q) }
            agencySugWrap.removeAllViews()
            for (cand in filtered.take(10)) {
                val btn = TextView(activity).apply {
                    text = "+ $cand"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.inkPrimary(activity))
                    setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
                    background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceCard(activity), KokohoJourneyUi.borderSubtle(activity), radiusDp = 999)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 6)
                    }
                    setOnClickListener {
                        val hit = CHILD_TO_PARENT[cand.lowercase()]
                        if (hit != null) {
                            if (hit.first !in selectedAgencyPills) selectedAgencyPills.add(hit.first)
                            if (hit.second !in selectedAgencyPills) selectedAgencyPills.add(hit.second)
                        } else if (cand !in selectedAgencyPills) {
                            selectedAgencyPills.add(cand)
                        }
                        agencySearchInput.setText("")
                        selectedAgency = resolvePrimaryAgency()
                        renderAgencyPills()
                    }
                }
                agencySugWrap.addView(btn)
            }
            val isFpNow = selectedAgencyPills.any { it in FP_AGENCIES }
            fpNoticeBanner.visibility = if (isFpNow) View.VISIBLE else View.GONE
        }
        agencySearchInput.doAfterTextChanged { renderAgencyPills() }
        form.addView(selectedPillsScroll)
        form.addView(agencySearchInput)
        form.addView(agencySugScroll)
        form.addView(fpNoticeBanner)
        renderAgencyPills()

        var confidencePctVal = (existing?.confidencePct ?: 85).coerceIn(0, 100)
        val confCaption = sectionCaption("Confidence: $confidencePctVal%")
        val confSeekBar = SeekBar(activity).apply {
            max = 100
            progress = confidencePctVal
            progressTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            thumbTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            progressBackgroundTintList = ColorStateList.valueOf(KokohoJourneyUi.borderSubtle(activity))
            setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    confidencePctVal = progress.coerceIn(0, 100)
                    confCaption.text = "Confidence: $confidencePctVal%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        form.addView(confCaption)
        form.addView(confSeekBar)
        form.addView(buildVerificationBasisSection())

        form.addView(sectionCaption(org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, "2. Parent Entity Type", "2. Tipo de Entidad")))
        val subjectTabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val subjectTabsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(subjectTabsRow)
        }

        val agentSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val vehicleSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val aircraftSection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val facilitySection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val accessorySection = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        val subjectButtons = LinkedHashMap<SubjectKind, TextView>()
        fun syncSubjectTabs() {
            val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
            for ((kind, tv) in subjectButtons) {
                val active = kind == selectedSubject
                tv.background = KokohoJourneyUi.pillDrawable(
                    activity,
                    if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                    if (active) activeStroke else KokohoJourneyUi.borderSubtle(activity),
                    radiusDp = 10
                )
                tv.setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
            }
            agentSection.visibility = if (selectedSubject == SubjectKind.AGENT) View.VISIBLE else View.GONE
            vehicleSection.visibility = if (selectedSubject == SubjectKind.VEHICLE) View.VISIBLE else View.GONE
            aircraftSection.visibility = if (selectedSubject == SubjectKind.AIRCRAFT) View.VISIBLE else View.GONE
            facilitySection.visibility = if (selectedSubject == SubjectKind.FACILITY) View.VISIBLE else View.GONE
            accessorySection.visibility = if (selectedSubject == SubjectKind.ACCESSORY) View.VISIBLE else View.GONE
        }

        for (kind in SubjectKind.entries) {
            val tab = TextView(activity).apply {
                text = org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, kind.label, kind.esLabel)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = if (kind != SubjectKind.entries.last()) dp(activity, 6) else 0
                }
                setOnClickListener {
                    selectedSubject = kind
                    syncSubjectTabs()
                }
            }
            subjectButtons[kind] = tab
            subjectTabsRow.addView(tab)
        }
        form.addView(subjectTabsScroll)

        // -- A. Agent / Individual Fields + Offline AZ Directory Autocomplete + "More details" Popup --
        val agentNameInput = styledInput("Full Name (e.g. John Doe)", existing?.agentName.orEmpty())
        val suggestionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(activity, 4), 0, 0)
        }
        val agentTitleInput = styledInput("Title / Role (e.g. Deportation Officer, Special Agent)", existing?.titleOrRole.orEmpty())
        val agentBadgeInput = styledInput("Badge # (leave blank if unobserved)", existing?.badgeNumber.orEmpty())

        // Extraneous Person fields hidden by default under Google-Contacts-style "+ More details" button
        val extraEmailInput = styledInput("Work / Contact Email", existing?.email.orEmpty()).apply {
            visibility = if (existing?.email.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        val extraPhoneInput = styledInput("Phone / Mobile Number", existing?.phone.orEmpty()).apply {
            visibility = if (existing?.phone.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        val extraSuiteInput = styledInput("Station / Suite / Street Address", existing?.suiteOrAddress.orEmpty()).apply {
            visibility = if (existing?.suiteOrAddress.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        val extraManagedByInput = styledInput("Managed By (Supervisor)", existing?.managedBy.orEmpty()).apply {
            visibility = if (existing?.managedBy.isNullOrBlank()) View.GONE else View.VISIBLE
        }

        val moreDetailsBtn = KokohoJourneyUi.secondaryActionButton(activity, "+ More details") {
            val hiddenOptions = ArrayList<KokohoJourneyUi.SubjourneyMenuItem>()
            if (extraEmailInput.visibility != View.VISIBLE) {
                hiddenOptions += KokohoJourneyUi.SubjourneyMenuItem("Email") {
                    extraEmailInput.visibility = View.VISIBLE
                    extraEmailInput.requestFocus()
                }
            }
            if (extraPhoneInput.visibility != View.VISIBLE) {
                hiddenOptions += KokohoJourneyUi.SubjourneyMenuItem("Phone / Mobile") {
                    extraPhoneInput.visibility = View.VISIBLE
                    extraPhoneInput.requestFocus()
                }
            }
            if (extraSuiteInput.visibility != View.VISIBLE) {
                hiddenOptions += KokohoJourneyUi.SubjourneyMenuItem("Suite / Street Address") {
                    extraSuiteInput.visibility = View.VISIBLE
                    extraSuiteInput.requestFocus()
                }
            }
            if (extraManagedByInput.visibility != View.VISIBLE) {
                hiddenOptions += KokohoJourneyUi.SubjourneyMenuItem("Managed By") {
                    extraManagedByInput.visibility = View.VISIBLE
                    extraManagedByInput.requestFocus()
                }
            }
            if (hiddenOptions.isEmpty()) {
                Toast.makeText(activity, "All additional person fields are already shown", Toast.LENGTH_SHORT).show()
            } else {
                KokohoJourneyUi.showActionSheetModal(activity, "Add Person Detail Field", hiddenOptions)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(activity, 8) }
        }

        var suppressAutocomplete = false
        agentNameInput.doAfterTextChanged { ed ->
            if (suppressAutocomplete) return@doAfterTextChanged
            val q = ed?.toString()?.trim().orEmpty()
            suggestionsBox.removeAllViews()
            if (q.length < 2 || !DeviceTrustManager.hasIntelligenceAccess(activity)) {
                suggestionsBox.visibility = View.GONE
                return@doAfterTextChanged
            }
            val matches = KokohoDirectory.searchPersons(activity, q, agencyHint = selectedAgency, limit = 5)
            if (matches.isEmpty()) {
                suggestionsBox.visibility = View.GONE
                return@doAfterTextChanged
            }
            suggestionsBox.visibility = View.VISIBLE
            for (person in matches) {
                val chip = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceElevated(activity), KokohoJourneyUi.accentFill(activity), 8)
                    setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(activity, 4) }
                    setOnClickListener {
                        suppressAutocomplete = true
                        selectedPersonId = person.personId
                        agentNameInput.setText(person.fullName)
                        agentNameInput.setSelection(person.fullName.length)
                        if (person.title.isNotBlank()) agentTitleInput.setText(person.title)
                        selectedAgency = person.agency
                        selectedAgencyPills.clear()
                        val hit = CHILD_TO_PARENT[selectedAgency.friendlyLabel.lowercase()]
                        if (hit != null) {
                            selectedAgencyPills.add(hit.first)
                            selectedAgencyPills.add(hit.second)
                        } else {
                            selectedAgencyPills.add(selectedAgency.friendlyLabel)
                        }
                        renderAgencyPills()
                        if (person.email.isNotBlank()) {
                            extraEmailInput.setText(person.email)
                            extraEmailInput.visibility = View.VISIBLE
                        }
                        val ph = person.mobilePhone.ifBlank { person.primaryPhone }
                        if (ph.isNotBlank()) {
                            extraPhoneInput.setText(ph)
                            extraPhoneInput.visibility = View.VISIBLE
                        }
                        if (person.suite.isNotBlank() || person.streetAddress.isNotBlank()) {
                            extraSuiteInput.setText(listOf(person.suite, person.streetAddress).filter { it.isNotBlank() }.joinToString(" · "))
                            extraSuiteInput.visibility = View.VISIBLE
                        }
                        suggestionsBox.removeAllViews()
                        suggestionsBox.visibility = View.GONE
                        suppressAutocomplete = false
                    }
                }
                val line1 = TextView(activity).apply {
                    text = "${person.fullName} (${person.resolvedAgencyDisplay})"
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.inkPrimary(activity))
                }
                val line2 = TextView(activity).apply {
                    text = listOf(person.title, person.suite).filter { it.isNotBlank() }.joinToString(" · ")
                    textSize = 12f
                    setTextColor(KokohoJourneyUi.inkSecondary(activity))
                    visibility = if (text.isBlank()) View.GONE else View.VISIBLE
                }
                chip.addView(line1)
                chip.addView(line2)
                suggestionsBox.addView(chip)
            }
        }

        agentSection.addView(agentNameInput)
        agentSection.addView(suggestionsBox)
        agentSection.addView(agentTitleInput)
        agentSection.addView(agentBadgeInput)
        agentSection.addView(extraEmailInput)
        agentSection.addView(extraPhoneInput)
        agentSection.addView(extraSuiteInput)
        agentSection.addView(extraManagedByInput)
        agentSection.addView(moreDetailsBtn)
        form.addView(agentSection)

        // -- B. Vehicle Fields (Separated Plate/State/Partial + Color/Body Type/Make/Model + Fleet #) --
        fun sideBySideRow(left: EditText, right: EditText, leftWeight: Float = 1f, rightWeight: Float = 1f): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 8) }
                left.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, leftWeight).apply {
                    marginEnd = dp(activity, 6)
                }
                right.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, rightWeight)
                addView(left)
                addView(right)
            }

        val T = { en: String, es: String -> org.tucsoncommunity.kokoho.posture.KokohoLocale.t(activity, en, es) }

        fun attachMutuallyFilteringPills(
            parentLayout: LinearLayout,
            catalog: List<CraftSpec>,
            makeInput: EditText,
            modelInput: EditText,
            bodyInput: EditText
        ) {
            val sugWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(activity, 4), 0, dp(activity, 4))
            }
            val sugScroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(sugWrap)
            }
            parentLayout.addView(sugScroll)
            var suppress = false
            fun refreshSuggestions() {
                if (suppress) return
                val mkQ = makeInput.text?.toString()?.trim().orEmpty()
                val mdQ = modelInput.text?.toString()?.trim().orEmpty()
                val bdQ = bodyInput.text?.toString()?.trim().orEmpty()
                val matches = catalog.filter { s ->
                    (mkQ.isEmpty() || s.make.contains(mkQ, ignoreCase = true)) &&
                        (mdQ.isEmpty() || s.model.contains(mdQ, ignoreCase = true)) &&
                        (bdQ.isEmpty() || s.bodyOrAirframe.contains(bdQ, ignoreCase = true))
                }
                sugWrap.removeAllViews()
                for (spec in matches.take(8)) {
                    val pill = TextView(activity).apply {
                        text = "${spec.make} ${spec.model} (${spec.bodyOrAirframe})"
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(activity))
                        setPadding(dp(activity, 9), dp(activity, 5), dp(activity, 9), dp(activity, 5))
                        background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceCard(activity), KokohoJourneyUi.borderSubtle(activity), radiusDp = 999)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(activity, 6)
                        }
                        setOnClickListener {
                            suppress = true
                            makeInput.setText(spec.make)
                            modelInput.setText(spec.model)
                            bodyInput.setText(spec.bodyOrAirframe)
                            suppress = false
                            refreshSuggestions()
                        }
                    }
                    sugWrap.addView(pill)
                }
            }
            makeInput.doAfterTextChanged { refreshSuggestions() }
            modelInput.doAfterTextChanged { refreshSuggestions() }
            bodyInput.doAfterTextChanged { refreshSuggestions() }
            refreshSuggestions()
        }

        // -- B1. Vehicle Fields (Wheeled) --
        val derivedPlateRaw = threat?.activePlate?.takeIf { it.isNotBlank() }
            ?: (if (selectedSubject == SubjectKind.VEHICLE) {
                derivedCard?.derivedIdentifier?.takeIf {
                    it.isNotBlank() && !it.contains(':') && !it.startsWith("ICAO ", ignoreCase = true)
                }
            } else null)
        val (prefillStateFromDerived, prefillPlateFromDerived) = run {
            val raw = derivedPlateRaw?.trim().orEmpty()
            val parts = raw.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[0].length in 2..3 && parts[0].all { it.isLetter() }) {
                parts[0] to parts[1]
            } else {
                "" to raw
            }
        }
        val initialVehPlate = existing?.plateNumber?.takeIf { it.isNotBlank() } ?: prefillPlateFromDerived
        val initialVehState = existing?.plateState?.takeIf { it.isNotBlank() } ?: prefillStateFromDerived
        val initialMake = existing?.vehicleMake?.takeIf { it.isNotBlank() } ?: derivedCard?.derivedMake.orEmpty()
        val initialModel = existing?.vehicleModel?.takeIf { it.isNotBlank() } ?: derivedCard?.derivedModel.orEmpty()
        val initialAirTail = existing?.vehicleNumber?.takeIf { it.isNotBlank() }
            ?: (if (selectedSubject == SubjectKind.AIRCRAFT) derivedCard?.derivedIdentifier.orEmpty() else "")

        val vehiclePlateInput = styledInput(T("License Plate #", "Placa #"), initialVehPlate)
        val vehicleStateInput = styledInput(T("State (AZ, SO, Fed)", "Estado (AZ, SO, Fed)"), normalizePlateState(initialVehState))
        val vehicleNumInput = styledInput(T("Fleet / Unit # (optional)", "Unidad / Flotilla # (opcional)"), existing?.vehicleNumber.orEmpty())
        val partialPlateCheck = CheckBox(activity).apply {
            text = T("Partial plate", "Placa parcial")
            textSize = 13.5f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            isChecked = existing?.partialPlate == true
            setPadding(dp(activity, 4), dp(activity, 4), 0, dp(activity, 2))
        }
        val vehicleYearInput = styledInput(T("Year (e.g. 2023)", "Ano (ej. 2023)"), "")
        val vehicleColorInput = styledInput(T("Color (e.g. White)", "Color (ej. Blanco)"), existing?.vehicleColor.orEmpty())
        val vehicleMakeInput = styledInput(T("Make (e.g. Chevrolet)", "Marca (ej. Chevrolet)"), if (selectedSubject == SubjectKind.VEHICLE) initialMake else existing?.vehicleMake.orEmpty())
        val vehicleModelInput = styledInput(T("Model (e.g. Tahoe)", "Modelo (ej. Tahoe)"), if (selectedSubject == SubjectKind.VEHICLE) initialModel else existing?.vehicleModel.orEmpty())
        val vehicleBodyInput = styledInput(T("Body Type (SUV, Pickup, Van)", "Carroceria (SUV, Pickup, Van)"), existing?.vehicleBodyType.orEmpty())

        vehicleSection.addView(sideBySideRow(vehiclePlateInput, vehicleStateInput, 2.2f, 1f))
        vehicleSection.addView(vehicleNumInput)
        vehicleSection.addView(partialPlateCheck)
        vehicleSection.addView(sideBySideRow(vehicleYearInput, vehicleColorInput, 1f, 1.4f))
        vehicleSection.addView(sideBySideRow(vehicleMakeInput, vehicleModelInput))
        vehicleSection.addView(vehicleBodyInput)
        attachMutuallyFilteringPills(vehicleSection, WHEELED_CATALOG, vehicleMakeInput, vehicleModelInput, vehicleBodyInput)
        form.addView(vehicleSection)

        // -- B2. Aircraft Fields (Flown) --
        val aircraftTailInput = styledInput(T("Tail / N-Number (e.g. N12345)", "Matricula / Cola (ej. N12345)"), initialAirTail)
        val aircraftCallsignInput = styledInput(T("Callsign (optional)", "Indicativo (opcional)"), "")
        val aircraftYearInput = styledInput(T("Year (optional)", "Ano (opcional)"), "")
        val aircraftColorInput = styledInput(T("Color / Livery", "Color / Pintura"), existing?.vehicleColor.orEmpty())
        val aircraftMakeInput = styledInput(T("Manufacturer (Bell, Airbus, Cessna)", "Fabricante (Bell, Airbus, Cessna)"), if (selectedSubject == SubjectKind.AIRCRAFT) initialMake else existing?.vehicleMake.orEmpty())
        val aircraftModelInput = styledInput(T("Aircraft Model (407, H125, C208)", "Modelo (407, H125, C208)"), if (selectedSubject == SubjectKind.AIRCRAFT) initialModel else existing?.vehicleModel.orEmpty())
        val aircraftAirframeInput = styledInput(T("Airframe (Helicopter, Turboprop)", "Tipo (Helicoptero, Turboprop)"), existing?.vehicleBodyType.orEmpty())

        aircraftSection.addView(sideBySideRow(aircraftTailInput, aircraftCallsignInput, 1.3f, 1f))
        aircraftSection.addView(sideBySideRow(aircraftYearInput, aircraftColorInput, 1f, 1.4f))
        aircraftSection.addView(sideBySideRow(aircraftMakeInput, aircraftModelInput))
        aircraftSection.addView(aircraftAirframeInput)
        attachMutuallyFilteringPills(aircraftSection, FLOWN_CATALOG, aircraftMakeInput, aircraftModelInput, aircraftAirframeInput)
        form.addView(aircraftSection)

        // -- C. Accessory Fields (LE: Fleet Router, Tactical Drone, etc. | Civilian/Commercial: Router, etc.) --
        val accessoryPickerBtn = KokohoJourneyUi.secondaryActionButton(activity, "${T("Accessory", "Equipo")}: $selectedAccessoryType  ▾") {}
        accessoryPickerBtn.setOnClickListener {
            val isCivOrComm = selectedAgencyPills.any { it == "Civilian" || it == "Commercial" }
            val choices = if (isCivOrComm) CIVILIAN_ACCESSORY_TYPES else LE_ACCESSORY_TYPES
            KokohoJourneyUi.showActionSheetModal(
                activity,
                T("Select Accessory / Kit Type", "Seleccionar Tipo de Equipo"),
                choices.map { kind ->
                    KokohoJourneyUi.SubjourneyMenuItem(kind) {
                        selectedAccessoryType = kind
                        accessoryPickerBtn.text = "${T("Accessory", "Equipo")}: $selectedAccessoryType  ▾"
                    }
                }
            )
        }
        accessoryPickerBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(activity, 8) }
        accessorySection.addView(accessoryPickerBtn)
        form.addView(accessorySection)

        // -- D. Facility Fields (Street address separate from GPS point) --
        val facilityAddressInput = styledInput(
            org.tucsoncommunity.kokoho.posture.KokohoLocale.t(
                activity,
                "Facility Street Address (separate from GPS pin)",
                "Direccion de la Instalacion (aparte del pin GPS)"
            ),
            existing?.suiteOrAddress.orEmpty()
        )
        facilitySection.addView(facilityAddressInput)
        form.addView(facilitySection)

        // Unified Details unstructured input box + Photos
        val notesInput = styledInput("Details…", existing?.notes.orEmpty(), multiLine = true)
        form.addView(notesInput)

        val photosRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 8), 0, 0)
        }
        val photosScroll = HorizontalScrollView(activity).apply {
            addView(photosRow)
        }

        fun rebuildPhotosRow() {
            photosRow.removeAllViews()
            for ((idx, url) in attachedPhotos.withIndex()) {
                val bmp = KokohoJourneyUi.decodeDataUrlBitmap(url, maxSidePx = 256, context = activity) ?: continue
                val cell = FrameLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(activity, 64), dp(activity, 64)).apply {
                        marginEnd = dp(activity, 8)
                    }
                }
                val iv = ImageView(activity).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setOnClickListener {
                        KokohoJourneyUi.showPhotoCarouselModal(activity, attachedPhotos, idx)
                    }
                }
                val del = TextView(activity).apply {
                    text = "✕"
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = KokohoJourneyUi.pillDrawable(activity, 0xCC000000.toInt(), Color.WHITE)
                    layoutParams = FrameLayout.LayoutParams(dp(activity, 22), dp(activity, 22), Gravity.TOP or Gravity.END)
                    setOnClickListener {
                        attachedPhotos.removeAt(idx)
                        rebuildPhotosRow()
                    }
                }
                cell.addView(iv)
                cell.addView(del)
                photosRow.addView(cell)
            }
        }
        rebuildPhotosRow()

        if (requestPickPhoto != null) {
            val addPhotoBtn = KokohoJourneyUi.secondaryActionButton(activity, "+ Attach Photo") {
                requestPickPhoto { encoded ->
                    attachedPhotos += encoded
                    rebuildPhotosRow()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(activity, 8) }
            }
            form.addView(addPhotoBtn)
            form.addView(photosScroll)
        }

        val (nearbySignalsWrap, shareAllNearbyCheck) = buildNearbySignalsOptInSection()
        form.addView(nearbySignalsWrap)

        syncSubjectTabs()

        // Action Footer
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(activity, 14), 0, 0)
        }
        val cancelBtn = KokohoJourneyUi.secondaryActionButton(activity, "Cancel") {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val saveBtn = KokohoJourneyUi.primaryActionButton(activity, "Save Report") {
            val nameVal = if (selectedSubject == SubjectKind.AGENT) agentNameInput.text?.toString()?.trim().orEmpty() else ""
            val titleVal = if (selectedSubject == SubjectKind.AGENT) agentTitleInput.text?.toString()?.trim().orEmpty() else ""
            val badgeVal = if (selectedSubject == SubjectKind.AGENT) agentBadgeInput.text?.toString()?.trim().orEmpty() else ""
            val emailVal = if (selectedSubject == SubjectKind.AGENT) extraEmailInput.text?.toString()?.trim().orEmpty() else ""
            val phoneVal = if (selectedSubject == SubjectKind.AGENT) extraPhoneInput.text?.toString()?.trim().orEmpty() else ""
            val suiteVal = when (selectedSubject) {
                SubjectKind.AGENT -> extraSuiteInput.text?.toString()?.trim().orEmpty()
                SubjectKind.FACILITY -> facilityAddressInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val mgrVal = if (selectedSubject == SubjectKind.AGENT) extraManagedByInput.text?.toString()?.trim().orEmpty() else ""

            val vehVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleNumInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> listOf(
                    aircraftTailInput.text?.toString()?.trim()?.uppercase().orEmpty(),
                    aircraftCallsignInput.text?.toString()?.trim()?.uppercase().orEmpty()
                ).filter { it.isNotEmpty() }.joinToString(" / ")
                else -> ""
            }
            val plateVal = if (selectedSubject == SubjectKind.VEHICLE) vehiclePlateInput.text?.toString()?.trim()?.uppercase().orEmpty() else ""
            val plateStateVal = if (selectedSubject == SubjectKind.VEHICLE) normalizePlateState(vehicleStateInput.text?.toString().orEmpty()) else "AZ"
            val partialVal = selectedSubject == SubjectKind.VEHICLE && partialPlateCheck.isChecked
            val yearVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleYearInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> aircraftYearInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val colorVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleColorInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> aircraftColorInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val bodyVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleBodyInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> aircraftAirframeInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val makeVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleMakeInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> aircraftMakeInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val modelVal = when (selectedSubject) {
                SubjectKind.VEHICLE -> vehicleModelInput.text?.toString()?.trim().orEmpty()
                SubjectKind.AIRCRAFT -> aircraftModelInput.text?.toString()?.trim().orEmpty()
                else -> ""
            }
            val vehDescVal = listOf(yearVal, colorVal, makeVal, modelVal, bodyVal).filter { it.isNotEmpty() }.joinToString(" ")
            val accVal = if (selectedSubject == SubjectKind.ACCESSORY) selectedAccessoryType else ""
            val notesVal = notesInput.text?.toString()?.trim().orEmpty()
            val isFpSubmission = selectedAgencyPills.any { it in FP_AGENCIES }
            val agencySummary = selectedAgencyPills.joinToString(" / ").ifBlank { selectedAgency.friendlyLabel }

            var resolvedPid: String? = null
            if (selectedSubject == SubjectKind.AGENT && nameVal.isNotEmpty() && DeviceTrustManager.hasIntelligenceAccess(activity)) {
                val pid = selectedPersonId ?: "user-${UUID.randomUUID().toString().take(8)}"
                resolvedPid = pid
                val existingPerson = KokohoDirectory.personById(activity, pid)
                KokohoDirectory.saveUserPerson(
                    activity,
                    KokohoDirectory.PersonRecord(
                        personId = pid,
                        fullName = nameVal,
                        title = titleVal.ifBlank { existingPerson?.title.orEmpty() },
                        agencyCode = selectedAgency.id,
                        agencyDisplay = selectedAgency.friendlyLabel,
                        locationId = existingPerson?.locationId.orEmpty(),
                        streetAddress = existingPerson?.streetAddress.orEmpty(),
                        suite = suiteVal.ifBlank { existingPerson?.suite.orEmpty() },
                        email = emailVal.ifBlank { existingPerson?.email.orEmpty() },
                        secondEmail = existingPerson?.secondEmail.orEmpty(),
                        primaryPhone = existingPerson?.primaryPhone.orEmpty(),
                        mobilePhone = phoneVal.ifBlank { existingPerson?.mobilePhone.orEmpty() },
                        badgeNumber = badgeVal.ifBlank { existingPerson?.badgeNumber.orEmpty() },
                        managedByNameOrId = mgrVal.ifBlank { existingPerson?.managedByNameOrId.orEmpty() }
                    )
                )
            }

            val submitNowMs = System.currentTimeMillis()
            val packetJson = buildPacketSnapshotJson(activity, targetUuid, threat, derivedCard, submitNowMs)
            val rec = WitnessReportRecord(
                targetKey = targetUuid,
                entityUuid = targetUuid,
                agencyCode = if (isFpSubmission) selectedAgencyPills.firstOrNull().orEmpty().ifBlank { "Civilian" } else selectedAgency.id,
                department = titleVal.ifBlank { selectedAgencyPills.drop(1).joinToString(", ") },
                badgeNumber = badgeVal,
                agentName = nameVal,
                vehicleNumber = vehVal,
                notes = notesVal,
                photoDataUrl = attachedPhotos.firstOrNull(),
                status = "PENDING",
                reportKind = if (isFpSubmission) "FALSE_POSITIVE" else "SIGHTING",
                subjectKind = selectedSubject.id,
                personId = resolvedPid,
                titleOrRole = titleVal,
                email = emailVal,
                phone = phoneVal,
                suiteOrAddress = suiteVal,
                managedBy = mgrVal,
                plateNumber = plateVal,
                plateState = plateStateVal,
                partialPlate = partialVal,
                vehicleColor = colorVal,
                vehicleBodyType = bodyVal,
                vehicleMake = makeVal,
                vehicleModel = modelVal,
                confidencePct = confidencePctVal,
                vehicleDescription = vehDescVal,
                accessoryKind = accVal,
                photoDataUrls = attachedPhotos.toList(),
                lat = droppedLat ?: existing?.lat,
                lon = droppedLon ?: existing?.lon,
                nearbySignals = RecentSignalRingBuffer.snapshotDtosForReport(
                    context = activity,
                    nowMs = submitNowMs,
                    includeAmbient = shareAllNearbyCheck.isChecked
                ),
                verificationBasis = selectedVerificationBasis.code,
                packetSnapshotJson = packetJson
            )
            KokohoSignatures.saveWitnessReport(activity, rec, syncRemote = true)
            if (!panicId.isNullOrBlank()) {
                org.tucsoncommunity.kokoho.posture.PanicAlertManager.upgradePanic(
                    context = activity,
                    panicId = panicId,
                    agency = agencySummary,
                    entityType = selectedSubject.label,
                    summary = "$agencySummary · ${selectedSubject.label}",
                    details = notesVal.ifBlank { suiteVal }
                )
            }
            org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordUserInteraction(
                context = activity,
                action = "SUBMIT_REPORT_${mode.name}",
                targetKey = targetUuid,
                detail = "${selectedAgency.id}:${selectedSubject.id}"
            )
            dialog.dismiss()
            onSubmitted("kokoho:$targetUuid")
        }
        footerRow.addView(cancelBtn)
        footerRow.addView(saveBtn)
        outer.addView(footerRow)

        val modalW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        outer.minimumWidth = modalW
        org.tucsoncommunity.kokoho.posture.KokohoLocale.translateViewTree(activity, outer)
        dialog.setContentView(outer, ViewGroup.LayoutParams(modalW, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalW, ViewGroup.LayoutParams.WRAP_CONTENT)
        KokohoJourneyUi.attachKeyboardScrollPadding(dialog, outer)
    }

    private val BUG_CATEGORIES = listOf(
        "App / UI",
        "Map",
        "Detection",
        "RTL-SDR",
        "Crash / Freeze",
        "Other"
    )

    /**
     * Opens a standalone generic Bug Report modal from the root Hamburger Menu (`☰`),
     * queuing reports durably and uploading to `/v1/bugs` on `kokoho-hub` for batch review.
     */
    fun openGenericBugReportModal(activity: AppCompatActivity): android.app.Dialog {
        val modalWidthPx = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        val dialog = KokohoJourneyUi.createCustomModal(activity)
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = modalWidthPx
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceBg(activity), KokohoJourneyUi.borderStrong(activity), 18)
            setPadding(dp(activity, 18), dp(activity, 16), dp(activity, 18), dp(activity, 16))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val titleTv = TextView(activity).apply {
            text = "Submit Bug Report"
            textSize = 17.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(activity).apply {
            contentDescription = "Cancel"
            background = KokohoJourneyUi.pillDrawable(activity, KokohoJourneyUi.surfaceElevated(activity), KokohoJourneyUi.borderSubtle(activity))
            setImageDrawable(KokohoJourneyUi.VectorIconDrawable(activity, KokohoJourneyUi.VectorIconKind.CLOSE_X, strokeColor = KokohoJourneyUi.inkPrimary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(activity, 36), dp(activity, 36))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeBtn)
        outer.addView(headerRow)

        val subtitleTv = TextView(activity).apply {
            text = "Pick an area and describe what happened so we can review and fix it:"
            textSize = 13.5f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            setPadding(0, 0, 0, dp(activity, 8))
        }
        outer.addView(subtitleTv)

        var selectedCategory = BUG_CATEGORIES.first()
        val catButtons = LinkedHashMap<String, TextView>()
        val catRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val catScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(activity, 8) }
            addView(catRow)
        }

        fun syncCategoryPills() {
            val activeStroke = if (KokohoJourneyUi.isDarkUi(activity)) KokohoJourneyUi.INK_PRIMARY else 0xFFB45309.toInt()
            for ((cat, tv) in catButtons) {
                val active = cat == selectedCategory
                tv.background = KokohoJourneyUi.pillDrawable(
                    activity,
                    if (active) KokohoJourneyUi.accentFill(activity) else KokohoJourneyUi.surfaceCard(activity),
                    if (active) activeStroke else KokohoJourneyUi.borderSubtle(activity),
                    radiusDp = 999
                )
                tv.setTextColor(if (active) KokohoJourneyUi.onAccentFill(activity) else KokohoJourneyUi.inkPrimary(activity))
            }
        }

        for (cat in BUG_CATEGORIES) {
            val pill = TextView(activity).apply {
                text = cat
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(activity, 6) }
                setOnClickListener {
                    selectedCategory = cat
                    syncCategoryPills()
                }
            }
            catButtons[cat] = pill
            catRow.addView(pill)
        }
        syncCategoryPills()
        outer.addView(catScroll)

        val detailsInput = EditText(activity).apply {
            hint = "What happened? (e.g. screen you were on, what you tapped, or what looked wrong)…"
            textSize = 14.5f
            setTextColor(KokohoJourneyUi.inkPrimary(activity))
            setHintTextColor(KokohoJourneyUi.inkMuted(activity))
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(activity, 14), dp(activity, 11), dp(activity, 14), dp(activity, 11))
            background = KokohoJourneyUi.cardDrawable(activity, KokohoJourneyUi.surfaceCard(activity), KokohoJourneyUi.borderSubtle(activity), 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        outer.addView(detailsInput)

        val diagCheck = CheckBox(activity).apply {
            text = "Include app version, sensor status & crash log (no GPS location)"
            textSize = 13f
            setTextColor(KokohoJourneyUi.inkSecondary(activity))
            buttonTintList = ColorStateList.valueOf(KokohoJourneyUi.accentFill(activity))
            isChecked = true
            setPadding(dp(activity, 4), dp(activity, 8), 0, dp(activity, 4))
        }
        outer.addView(diagCheck)

        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(activity, 10), 0, 0)
        }
        val cancelBtn = KokohoJourneyUi.secondaryActionButton(activity, "Cancel") {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(activity, 8) }
        }
        val submitBtn = KokohoJourneyUi.primaryActionButton(activity, "Submit Bug Report") {
            val summary = detailsInput.text?.toString()?.trim().orEmpty()
            if (summary.isEmpty()) {
                Toast.makeText(activity, "Please enter bug report details", Toast.LENGTH_SHORT).show()
                return@primaryActionButton
            }
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.submitBugReport(
                context = activity,
                category = selectedCategory,
                summary = summary,
                targetKey = null,
                includeDiagnostics = diagCheck.isChecked
            ) { uploadedNow ->
                val msg = if (uploadedNow) {
                    "Bug report submitted. Thank you!"
                } else {
                    "Bug report saved. It will send automatically when connected."
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
            dialog.dismiss()
        }
        footerRow.addView(cancelBtn)
        footerRow.addView(submitBtn)
        outer.addView(footerRow)

        dialog.setContentView(outer, ViewGroup.LayoutParams(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        dialog.show()
        dialog.window?.setLayout(modalWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }
}
