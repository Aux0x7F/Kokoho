package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.EvidenceRefRecord
import org.tucsoncommunity.kokoho.posture.KokohoGraphBridge
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Generic definition-driven Android renderer for By-Reference Ontology v3 (`kokoho_ontology.json`).
 *
 * Loads `evidence_nodes` directly from `assets/kokoho_ontology.json` (with fallback to the embedded
 * `kokoho-graph` JNI JSON for pure JVM unit tests) and renders every [EvidenceRefRecord] strictly by
 * its declarative bilingual labels, field meaning, ordered primary slots (including explicit missing
 * slot honesty), and collapsible secondary technical details.
 */
object OntologyEvidenceRenderer {

    data class PrimarySlotSpecDto(
        @SerializedName("key") val key: String = "",
        @SerializedName("label_en") val labelEn: String = "",
        @SerializedName("label_es") val labelEs: String = "",
        @SerializedName("missing_en") val missingEn: String? = null,
        @SerializedName("missing_es") val missingEs: String? = null
    )

    data class TechnicalSlotSpecDto(
        @SerializedName("key") val key: String = "",
        @SerializedName("label_en") val labelEn: String = "",
        @SerializedName("label_es") val labelEs: String = ""
    )

    data class EvidenceNodeSpecDto(
        @SerializedName("ref_id") val refId: String = "",
        @SerializedName("label_en") val labelEn: String = "",
        @SerializedName("label_es") val labelEs: String = "",
        @SerializedName("field_meaning_en") val fieldMeaningEn: String = "",
        @SerializedName("field_meaning_es") val fieldMeaningEs: String = "",
        @SerializedName("primary_slots") val primarySlots: List<PrimarySlotSpecDto> = emptyList(),
        @SerializedName("technical_slots") val technicalSlots: List<TechnicalSlotSpecDto> = emptyList()
    )

    data class OntologySpecDto(
        @SerializedName("schema_version") val schemaVersion: String = "",
        @SerializedName("evidence_nodes") val evidenceNodes: List<EvidenceNodeSpecDto> = emptyList()
    )

    data class RenderedSlot(
        val key: String,
        val label: String,
        val value: String,
        val isMissing: Boolean = false
    )

    data class RenderedEvidenceModel(
        val refId: String,
        val facetKey: String,
        val tier: Int,
        val label: String,
        val fieldMeaning: String,
        val primarySlots: List<RenderedSlot>,
        val technicalSlots: List<RenderedSlot>
    )

    private val gson = Gson()
    @Volatile
    private var cachedIndex: Map<String, EvidenceNodeSpecDto>? = null

    fun ensureLoaded(context: Context? = null): Map<String, EvidenceNodeSpecDto> {
        cachedIndex?.let { if (it.isNotEmpty()) return it }
        synchronized(this) {
            cachedIndex?.let { if (it.isNotEmpty()) return it }
            val rawJson = readOntologyJson(context)
            val parsed = parseEvidenceNodes(rawJson)
            if (parsed.isNotEmpty()) {
                cachedIndex = parsed
            }
            return parsed
        }
    }

    fun loadFromJson(rawJson: String): Map<String, EvidenceNodeSpecDto> {
        val parsed = parseEvidenceNodes(rawJson)
        synchronized(this) {
            cachedIndex = parsed
        }
        return parsed
    }

    fun getEvidenceNode(refId: String, context: Context? = null): EvidenceNodeSpecDto? {
        val clean = refId.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return null
        return ensureLoaded(context)[clean]
    }

    fun resolveViewModel(
        evRef: EvidenceRefRecord,
        isSpanish: Boolean = false,
        context: Context? = null
    ): RenderedEvidenceModel {
        val norm = evRef.normalized()
        val node = getEvidenceNode(norm.refId, context)
        val isNonFleetWifiAp = if (norm.refId.equals("evid:wifi_fleet_router", ignoreCase = true)) {
            val rawMac = norm.slots["mac"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: norm.facetKey.removePrefix("hw:mac:").removePrefix("HW:MAC:").trim()
            val normMac = org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.normalizeMac(rawMac)
            normMac.length == 17 && normMac.count { it == ':' } == 5 &&
                !org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.isFleetRouterOui(normMac)
        } else {
            false
        }
        val label = if (isNonFleetWifiAp) {
            val vend = norm.slots["vendor"]?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals("unknown", ignoreCase = true)
            }
            if (isSpanish) {
                if (vend != null) "Punto de Acceso Wi-Fi ($vend)" else "Punto de Acceso Wi-Fi"
            } else {
                if (vend != null) "Wireless Access Point ($vend)" else "Wireless Access Point"
            }
        } else if (node != null) {
            if (isSpanish) node.labelEs.ifBlank { node.labelEn } else node.labelEn.ifBlank { node.labelEs }
        } else {
            norm.refId.ifBlank { norm.facetKey.ifBlank { if (isSpanish) "Evidencia" else "Evidence" } }
        }
        val fieldMeaning = if (isNonFleetWifiAp) {
            if (isSpanish) {
                "Punto de acceso Wi-Fi estandar (OUI no perteneciente a enrutadores de flotilla)."
            } else {
                "Standard Wi-Fi access point (non-fleet router OUI)."
            }
        } else if (node != null) {
            if (isSpanish) node.fieldMeaningEs.ifBlank { node.fieldMeaningEn }
            else node.fieldMeaningEn.ifBlank { node.fieldMeaningEs }
        } else {
            ""
        }

        val primaryOut = ArrayList<RenderedSlot>()
        val technicalOut = ArrayList<RenderedSlot>()
        val usedKeys = HashSet<String>()

        if (node != null) {
            for (ps in node.primarySlots.orEmpty()) {
                val key = ps.key.trim()
                if (key.isEmpty()) continue
                usedKeys += key
                val slotLabel = if (isSpanish) ps.labelEs.ifBlank { ps.labelEn.ifBlank { key } }
                else ps.labelEn.ifBlank { ps.labelEs.ifBlank { key } }
                val observed = norm.slots[key]?.trim().orEmpty()
                if (observed.isNotEmpty()) {
                    primaryOut += RenderedSlot(key = key, label = slotLabel, value = observed, isMissing = false)
                } else {
                    val miss = if (isSpanish) {
                        ps.missingEs?.trim().orEmpty().ifBlank { ps.missingEn?.trim().orEmpty() }
                    } else {
                        ps.missingEn?.trim().orEmpty().ifBlank { ps.missingEs?.trim().orEmpty() }
                    }
                    if (miss.isNotEmpty()) {
                        primaryOut += RenderedSlot(key = key, label = slotLabel, value = miss, isMissing = true)
                    }
                }
            }

            for (ts in node.technicalSlots.orEmpty()) {
                val key = ts.key.trim()
                if (key.isEmpty()) continue
                usedKeys += key
                val observed = norm.slots[key]?.trim().orEmpty()
                if (observed.isNotEmpty()) {
                    val slotLabel = if (isSpanish) ts.labelEs.ifBlank { ts.labelEn.ifBlank { key } }
                    else ts.labelEn.ifBlank { ts.labelEs.ifBlank { key } }
                    technicalOut += RenderedSlot(key = key, label = slotLabel, value = observed, isMissing = false)
                }
            }
        }

        for ((rawKey, rawVal) in norm.slots) {
            val key = rawKey.trim()
            val value = rawVal.trim()
            if (key.isNotEmpty() && value.isNotEmpty() && key !in usedKeys) {
                technicalOut += RenderedSlot(key = key, label = key, value = value, isMissing = false)
            }
        }

        return RenderedEvidenceModel(
            refId = norm.refId,
            facetKey = norm.facetKey,
            tier = norm.tierInt,
            label = label,
            fieldMeaning = fieldMeaning,
            primarySlots = primaryOut,
            technicalSlots = technicalOut
        )
    }

    /**
     * Renders an [EvidenceRefRecord] as a native Android card strictly from `kokoho_ontology.json`.
     * Primary slots and plain-language field meaning appear upfront; technical slots live inside
     * a collapsible secondary details block.
     */
    fun renderEvidenceCardView(
        context: Context,
        evRef: EvidenceRefRecord,
        isSpanish: Boolean = KokohoLocale.isSpanish(context),
        lastSeenMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
        accentColor: Int = KokohoJourneyUi.accentText(context),
        onInspectClick: (() -> Unit)? = null
    ): LinearLayout {
        val vm = resolveViewModel(evRef, isSpanish = isSpanish, context = context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).roundToInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            tag = "onto_card:${vm.refId}"
            background = KokohoJourneyUi.cardDrawable(
                context,
                KokohoJourneyUi.surfaceElevated(context),
                KokohoJourneyUi.borderSubtle(context),
                10
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            if (onInspectClick != null) {
                setOnClickListener { onInspectClick() }
            }
        }
        val titleTv = TextView(context).apply {
            text = vm.label
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(KokohoJourneyUi.inkPrimary(context))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(titleTv)
        if (lastSeenMs != null && lastSeenMs > 0L) {
            val ageTv = TextView(context).apply {
                text = KokohoPostureEngine.formatStalenessAge((nowMs - lastSeenMs).coerceAtLeast(0L))
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(accentColor)
                setPadding(dp(6), 0, 0, 0)
            }
            headerRow.addView(ageTv)
        }
        if (onInspectClick != null) {
            val chev = TextView(context).apply {
                text = "▸"
                textSize = 17f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
                setPadding(dp(8), 0, 0, 0)
            }
            headerRow.addView(chev)
        }
        card.addView(headerRow)

        if (vm.primarySlots.isNotEmpty()) {
            val primaryWrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                tag = "onto_primary:${vm.refId}"
                setPadding(0, dp(6), 0, 0)
            }
            for (slot in vm.primarySlots) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    tag = "onto_slot:${slot.key}"
                    setPadding(0, dp(2), 0, dp(2))
                }
                val kTv = TextView(context).apply {
                    text = "${slot.label}: "
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(KokohoJourneyUi.inkSecondary(context))
                }
                val vTv = TextView(context).apply {
                    text = slot.value
                    textSize = 13.5f
                    if (slot.isMissing) {
                        setTypeface(Typeface.DEFAULT, Typeface.ITALIC)
                        setTextColor(KokohoJourneyUi.inkSecondary(context))
                    } else {
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(KokohoJourneyUi.inkPrimary(context))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(kTv)
                row.addView(vTv)
                primaryWrap.addView(row)
            }
            card.addView(primaryWrap)
        }

        if (vm.fieldMeaning.isNotBlank()) {
            val meaningTv = TextView(context).apply {
                text = vm.fieldMeaning
                textSize = 12.2f
                setTextColor(KokohoJourneyUi.inkSecondary(context))
                setPadding(0, dp(6), 0, 0)
            }
            card.addView(meaningTv)
        }

        if (vm.technicalSlots.isNotEmpty()) {
            val techLabel = if (isSpanish) "Detalles Tecnicos" else "Technical Details"
            val techContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                tag = "onto_tech_body:${vm.refId}"
                visibility = View.GONE
                setPadding(dp(8), dp(4), dp(4), dp(2))
            }
            for (slot in vm.technicalSlots) {
                val tRow = TextView(context).apply {
                    tag = "onto_tech_slot:${slot.key}"
                    text = "${slot.label}: ${slot.value}"
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextColor(KokohoJourneyUi.inkSecondary(context))
                    setPadding(0, dp(2), 0, dp(2))
                }
                techContainer.addView(tRow)
            }
            val toggleTv = TextView(context).apply {
                tag = "onto_tech_toggle:${vm.refId}"
                text = "$techLabel (${vm.technicalSlots.size}) ▾"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
                setPadding(0, dp(6), 0, dp(2))
                setOnClickListener {
                    val expanded = techContainer.visibility == View.VISIBLE
                    techContainer.visibility = if (expanded) View.GONE else View.VISIBLE
                    text = if (expanded) {
                        "$techLabel (${vm.technicalSlots.size}) ▾"
                    } else {
                        "$techLabel (${vm.technicalSlots.size}) ▴"
                    }
                }
            }
            card.addView(toggleTv)
            card.addView(techContainer)
        }

        return card
    }

    /**
     * Synthesizes [EvidenceRefRecord]s for legacy cached entities whose `derivedCard.evidenceRefs`
     * is empty, or enriches `evid:adsb_transponder` with live [EvaluatedThreat] flight behavior.
     */
    fun resolveOrSynthesizeEvidenceRefs(
        existingRefs: List<EvidenceRefRecord>,
        descriptors: List<KokohoGraphBridge.EvidenceDescriptor>,
        badges: List<EvidenceBadge>,
        threat: EvaluatedThreat? = null,
        isSpanish: Boolean = false
    ): List<EvidenceRefRecord> {
        val base = if (existingRefs.isNotEmpty()) {
            existingRefs.map { it.normalized() }
        } else if (descriptors.isNotEmpty()) {
            descriptors.map { synthesizeFromDescriptor(it, threat, isSpanish) }
        } else {
            badges.map { synthesizeFromBadge(it, threat, isSpanish) }
        }
        if (threat == null || !threat.isAircraft) return base
        return base.map { ref ->
            if (!ref.refId.equals("evid:adsb_transponder", ignoreCase = true)) {
                ref
            } else {
                val merged = LinkedHashMap<String, String>(ref.slots)
                if (merged["flight_behavior"].isNullOrBlank()) {
                    val beh = formatFlightBehaviorSlot(threat, isSpanish)
                    if (beh.isNotBlank()) merged["flight_behavior"] = beh
                }
                if (merged["altitude_agl"].isNullOrBlank()) {
                    val agl = threat.altAglFt?.roundToInt() ?: threat.altitudeFtAgl
                    if (agl != null && agl >= 0) merged["altitude_agl"] = "$agl ft"
                }
                if (merged["speed_kt"].isNullOrBlank()) {
                    val spdMps = threat.aircraftSpeedMps ?: threat.closingVelocityMps
                    if (spdMps != null && spdMps.isFinite() && spdMps >= 0.0) {
                        merged["speed_kt"] = "${(spdMps * 1.94384449).roundToInt()} kt"
                    }
                }
                val facetCandidates = (threat.evidenceSources.map { it.facetKey } +
                    (threat.derivedCard?.constituentEmitterKeys ?: emptyList()))
                for (rawFacet in facetCandidates) {
                    val ft = rawFacet.trim()
                    val fl = ft.lowercase(Locale.US)
                    if (merged["registered_owner"].isNullOrBlank() && fl.startsWith("air:owner:")) {
                        ft.substring("air:owner:".length).trim().takeIf { it.isNotEmpty() }?.let { merged["registered_owner"] = it }
                    } else if (merged["callsign"].isNullOrBlank() && fl.startsWith("air:callsign:")) {
                        ft.substring("air:callsign:".length).trim().takeIf { it.isNotEmpty() }?.let { merged["callsign"] = it }
                    } else if (merged["match_source"].isNullOrBlank() && fl.startsWith("air:match_source:")) {
                        ft.substring("air:match_source:".length).trim().takeIf { it.isNotEmpty() }?.let { merged["match_source"] = it }
                    } else if (merged["make_model"].isNullOrBlank() && fl.startsWith("air:model:")) {
                        ft.substring("air:model:".length).trim().takeIf { it.isNotEmpty() }?.let { merged["make_model"] = it }
                    }
                }
                if (merged["registered_owner"].isNullOrBlank()) {
                    descriptors.firstOrNull { it.modality.equals("ADSB", ignoreCase = true) }?.vendor
                        ?.trim()?.takeIf { it.isNotEmpty() }?.let { merged["registered_owner"] = it }
                }
                ref.copy(slots = merged)
            }
        }
    }

    private fun formatFlightBehaviorSlot(threat: EvaluatedThreat, isSpanish: Boolean): String {
        val base = threat.behaviorSummary?.trim()?.takeIf { it.isNotEmpty() }
            ?: when (threat.flightPhase?.trim()?.uppercase(Locale.US)) {
                "HOVERING" -> if (isSpanish) "Vuelo estacionario en zona" else "Hovering overhead"
                "ORBITING" -> if (isSpanish) "Orbitando en zona" else "Orbiting overhead"
                "COMB_GRID" -> if (isSpanish) "Barrido en cuadricula" else "Comb/grid survey"
                "LOW_PASS" -> if (isSpanish) "Vuelo a baja altura" else "Low-altitude pass"
                "GROUNDED" -> if (isSpanish) "En tierra" else "On ground"
                else -> if (threat.isCircling) {
                    if (isSpanish) "Orbitando en zona" else "Orbiting overhead"
                } else {
                    ""
                }
            }
        val agl = threat.altAglFt?.roundToInt() ?: threat.altitudeFtAgl
        return if (base.isNotEmpty() && threat.flightPhase.equals("HOVERING", ignoreCase = true) && agl != null && agl > 0) {
            if (isSpanish) "Vuelo estacionario (~$agl ft AGL)" else "Hovering (~$agl ft AGL)"
        } else {
            base
        }
    }

    private fun synthesizeFromDescriptor(
        desc: KokohoGraphBridge.EvidenceDescriptor,
        threat: EvaluatedThreat?,
        isSpanish: Boolean
    ): EvidenceRefRecord {
        val fk = desc.facetKey.trim()
        val fkLow = fk.lowercase(Locale.US)
        val modUp = desc.modality.trim().uppercase(Locale.US)
        val hlLow = desc.headline.lowercase(Locale.US)
        val slots = LinkedHashMap<String, String>()
        val refId = when {
            modUp == "WIFI" || fkLow.startsWith("hw:mac:") -> {
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["ssid"] = it }
                desc.vendor?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["vendor"] = it }
                fk.removePrefix("hw:mac:").removePrefix("HW:MAC:").trim().takeIf { it.isNotEmpty() }?.let { slots["mac"] = it }
                slots["band"] = if (desc.subtext.contains("/44")) "2.4 / 5 GHz" else "Wi-Fi"
                desc.peakSignalDb?.let { slots["rssi_dbm"] = "$it dBm" }
                "evid:wifi_fleet_router"
            }
            fkLow.startsWith("hw:kit:bwc:") || (modUp == "BLE" && (hlLow.contains("body") || hlLow.contains("axon"))) -> {
                slots["manufacturer"] = desc.vendor?.trim()?.ifEmpty { null } ?: "Axon Enterprise"
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["device_name"] = it }
                fk.removePrefix("hw:kit:bwc:").removePrefix("HW:KIT:BWC:").trim().takeIf { it.isNotEmpty() }?.let { slots["mac"] = it }
                desc.peakSignalDb?.let { slots["rssi_dbm"] = "$it dBm" }
                "evid:ble_bodycam"
            }
            fkLow.startsWith("hw:kit:radio:") -> {
                slots["manufacturer"] = desc.vendor?.trim()?.ifEmpty { null } ?: "Motorola Solutions"
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["device_name"] = it }
                fk.removePrefix("hw:kit:radio:").removePrefix("HW:KIT:RADIO:").trim().takeIf { it.isNotEmpty() }?.let { slots["mac"] = it }
                desc.peakSignalDb?.let { slots["rssi_dbm"] = "$it dBm" }
                "evid:portable_radio"
            }
            fkLow.startsWith("hw:kit:printer:") || fkLow.startsWith("hw:kit:mdt:") -> {
                slots["equipment_role"] = if (fkLow.startsWith("hw:kit:printer:")) {
                    if (isSpanish) "Impresora de Infracciones" else "Citation Printer"
                } else {
                    if (isSpanish) "Terminal MDT Vehicular" else "Patrol MDT Terminal"
                }
                desc.vendor?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["manufacturer"] = it }
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["device_name"] = it }
                fk.substringAfterLast("printer:").substringAfterLast("mdt:").trim().takeIf { it.isNotEmpty() }?.let { slots["mac"] = it }
                desc.peakSignalDb?.let { slots["rssi_dbm"] = "$it dBm" }
                "evid:mdt_printer"
            }
            modUp == "REMOTE_ID" || fkLow.startsWith("uas:") -> {
                desc.makeModel?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["make_model"] = it }
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["serial_id"] = it }
                threat?.altitudeFtAgl?.let { slots["altitude_agl"] = "$it ft" }
                if (fkLow.startsWith("uas:mac:")) slots["mac"] = fk.substring(8).trim()
                desc.peakSignalDb?.let { slots["rssi_dbm"] = "$it dBm" }
                "evid:uas_remote_id"
            }
            modUp == "ADSB" || fkLow.startsWith("adsb:") || fkLow.startsWith("icao:") -> {
                val hex = fk.substringAfterLast(':').trim().uppercase(Locale.US)
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() && !it.equals(hex, ignoreCase = true) }?.let {
                    slots["tail_registration"] = it
                }
                desc.makeModel?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["make_model"] = it }
                if (hex.isNotEmpty()) slots["icao_hex"] = hex
                "evid:adsb_transponder"
            }
            modUp == "RF" || fkLow.startsWith("rf:") || fkLow.startsWith("p25:") -> {
                desc.ssidOrAlpha?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["channel_label"] = it }
                desc.peakSignalDb?.takeIf { it > 0 }?.let { slots["snr_db"] = "$it dB" }
                "evid:rf_p25_channel"
            }
            modUp == "TPMS" || fkLow.startsWith("hw:kit:tpms:") || fkLow.startsWith("tpms:") -> {
                (desc.makeModel ?: desc.vendor)?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["vehicle_make"] = it }
                slots["corroboration_note"] = if (isSpanish) {
                    "Apoya la marca del vehiculo; nunca alerta solo"
                } else {
                    "Supports vehicle make; never alerts alone"
                }
                fk.substringAfterLast(':').trim().takeIf { it.isNotEmpty() }?.let { slots["sensor_id"] = it }
                "evid:tpms_chassis"
            }
            modUp == "WITNESS" || modUp == "PLATE" || fkLow.startsWith("witness:") || fkLow.startsWith("plate:") -> {
                desc.agencyHint?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["confirmed_agency"] = it }
                (desc.makeModel ?: desc.headline).trim().takeIf { it.isNotEmpty() }?.let { slots["subject_summary"] = it }
                if (fk.isNotEmpty()) slots["report_id"] = fk
                "evid:witness_report"
            }
            else -> {
                desc.vendor?.trim()?.takeIf { it.isNotEmpty() }?.let { slots["vendor"] = it }
                if (fk.isNotEmpty()) slots["mac"] = fk
                "evid:wifi_fleet_router"
            }
        }
        return EvidenceRefRecord(
            refId = refId,
            facetKey = fk,
            tier = desc.tier.coerceAtLeast(1).toString(),
            slots = slots
        )
    }

    private fun synthesizeFromBadge(
        badge: EvidenceBadge,
        threat: EvaluatedThreat?,
        isSpanish: Boolean
    ): EvidenceRefRecord {
        val fk = badge.facetKey.trim()
        val kindUp = badge.kind.trim().uppercase(Locale.US)
        val tier = if (fk.contains("tpms", ignoreCase = true) || kindUp.contains("TPMS")) 2 else 1
        return synthesizeFromDescriptor(
            KokohoGraphBridge.EvidenceDescriptor(
                facetKey = fk,
                headline = badge.detail,
                subtext = fk,
                modality = when {
                    kindUp.contains("ADSB") || kindUp.contains("MODE_S") || kindUp.contains("TISB") -> "ADSB"
                    kindUp.contains("UAS") || kindUp.contains("REMOTE") -> "REMOTE_ID"
                    kindUp.contains("TPMS") -> "TPMS"
                    kindUp.contains("RF") || kindUp.contains("P25") -> "RF"
                    kindUp.contains("WITNESS") -> "WITNESS"
                    kindUp.contains("BLE") -> "BLE"
                    else -> "WIFI"
                },
                tier = tier
            ),
            threat = threat,
            isSpanish = isSpanish
        )
    }

    private fun readOntologyJson(context: Context?): String {
        if (context != null) {
            runCatching {
                context.assets.open("kokoho_ontology.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return KokohoGraphBridge.ontologyJson()
    }

    private fun parseEvidenceNodes(rawJson: String): Map<String, EvidenceNodeSpecDto> {
        if (rawJson.isBlank()) return emptyMap()
        val spec = runCatching { gson.fromJson(rawJson, OntologySpecDto::class.java) }.getOrNull()
            ?: return emptyMap()
        val out = LinkedHashMap<String, EvidenceNodeSpecDto>()
        for (node in spec.evidenceNodes.orEmpty()) {
            val key = node.refId.trim().lowercase(Locale.US)
            if (key.isNotEmpty()) {
                out[key] = node
            }
        }
        return out
    }
}
