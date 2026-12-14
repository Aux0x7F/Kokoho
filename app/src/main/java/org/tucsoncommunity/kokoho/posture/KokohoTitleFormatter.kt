package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.confirmedEvidenceFacets
import org.tucsoncommunity.kokoho.posture.KokohoWitnessStore.witnessCache
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.PEPLINK_OUIS
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.INSEEGO_FWA_OR_MIFI_OUIS
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.MULTI_RADIO_ROUTER_OUIs
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.BLE_AXON_SERVICE_UUID16
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.BLE_MOTOROLA_SERVICE_UUID16
import org.tucsoncommunity.kokoho.posture.KokohoHardwareSignatures.BLE_ZEBRA_SERVICE_UUID16
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.BleTacticalKind
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.OntologicalEvidenceDescription
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeEntityId
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalWitnessFacetKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalConfirmableFacetKeys
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.inPimaTucsonRegion
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalHardwareOuiMac
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isExplicitAgencyOrTacticalSsid
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.routerRadioGroupKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchOui
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchOuiOrSsid
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isPatrolMdtDevice
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isRandomStaticBleMac
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifyBleTacticalPayload
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isZebraCitationPrinter
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.canonicalTpmsFacetKey
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.lookupVerifiedAgentTpms

/**
 * Highest-order entity title formatting, regional agency short-label resolution, epistemic
 * prefixing, capability badges, and ontological evidence descriptions.
 */
object KokohoTitleFormatter {
    /** True when an APPROVED sighting report confirms this sighting (`reportKind` is `SIGHTING` or legacy `LE`). */
    fun hasConfirmingReport(witness: WitnessReportRecord?): Boolean =
        witness != null && witness.isSighting && witness.isApproved

    /**
     * True when either:
     *  1. Someone submitted a report confirming this particular sighting (`hasConfirmingReport(witness)` or `WITNESS_REPORT` badge), OR
     *  2. Any exact unit-level evidence on [threat] (`hw:mac:*`, `hw:kit:*`, `uas:mac:*`, `adsb:icao:*`, `rf:rid:*`)
     *     has been confirmed in a report before.
     */
    fun isExactEvidenceConfirmed(
        threat: EvaluatedThreat,
        witness: WitnessReportRecord? = null
    ): Boolean {
        if (hasConfirmingReport(witness)) return true
        if (witness != null && witness.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) return false
        if (threat.evidenceSources.any { it.kind == "WITNESS_REPORT" }) return true
        val normUuid = normalizeEntityId(threat.uuid)
        if ("entity:$normUuid" in confirmedEvidenceFacets) return true
        if (hasConfirmingReport(witnessCache[normUuid])) return true
        val exactKeys = canonicalConfirmableFacetKeys(
            threat.evidenceSources.map { it.facetKey },
            threat.hardwareIdentifier
        )
        for (key in exactKeys) {
            if (key in confirmedEvidenceFacets) return true
            if (hasConfirmingReport(witnessCache[key])) return true
            val derivedUuid = KokohoPostureEngine.deterministicUuidV5(key)
            if ("entity:$derivedUuid" in confirmedEvidenceFacets || hasConfirmingReport(witnessCache[derivedUuid])) {
                return true
            }
        }
        return false
    }

    /**
     * Epistemic prefix policy:
     *  - `"Confirmed"` is strictly reserved for sightings with a confirming report OR exact unit evidence confirmed before.
     *  - Unconfirmed high-confidence / explicit-SSID sightings cap at `"Likely"`.
     *  - Lower-confidence sightings render as `"Suspected"`.
     */
    fun epistemicPrefix(
        confidence: Int,
        witness: WitnessReportRecord? = null,
        hasExplicitAgencySsid: Boolean = false,
        evidenceConfirmedBefore: Boolean = false
    ): String {
        val isFalsePos = witness != null && witness.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)
        val confirmed = !isFalsePos && (hasConfirmingReport(witness) || evidenceConfirmedBefore)
        return when {
            confirmed -> "Confirmed"
            hasExplicitAgencySsid || confidence >= 65 -> "Likely"
            else -> "Suspected"
        }
    }

    fun tacticalAgencyShortLabel(agency: KokohoAgency): String = when (agency) {
        KokohoAgency.DHS_CBP -> "CBP"
        KokohoAgency.DHS_ICE -> "ICE"
        KokohoAgency.DHS_HSI -> "HSI"
        KokohoAgency.DHS_FPS -> "FPS"
        KokohoAgency.DHS_AMO -> "DHS Air"
        KokohoAgency.STATE_POLICE -> "State Police"
        KokohoAgency.COUNTY_SHERIFF -> "Sheriff"
        KokohoAgency.CITY_POLICE -> "Police"
        KokohoAgency.CAMPUS_POLICE -> "Campus Police"
        KokohoAgency.FIRE -> "Fire"
        KokohoAgency.DHS_INTEROP -> "DHS"
        else -> agency.shortName
    }

    /**
     * Resolves a regional/department short label ONLY when explicit evidence text or regional bounds
     * reinforce a specific department; otherwise returns the generic ontology label (`State Police`,
     * `Sheriff`, `Police`, `Fire`).
     */
    fun resolveRegionalAgencyShortLabel(
        agency: KokohoAgency,
        evidenceText: String = "",
        lat: Double? = null,
        lon: Double? = null
    ): String {
        val up = evidenceText.uppercase(java.util.Locale.US)
        return when (agency) {
            KokohoAgency.STATE_POLICE -> when {
                up.contains("AZDPS") || up.contains("ARIZONA DPS") || up.contains("ARIZONA DEPT") -> "AZDPS"
                else -> "State Police"
            }
            KokohoAgency.COUNTY_SHERIFF -> when {
                up.contains("PINAL") -> "Pinal Sheriff"
                up.contains("MCSO") || up.contains("MARICOPA") -> "MCSO"
                up.contains("COCHISE") -> "Cochise Sheriff"
                up.contains("SANTA CRUZ") -> "Santa Cruz Sheriff"
                up.contains("PCSD") || up.contains("PCSO") || up.contains("PIMA") ||
                    ((up.contains("00:30:44:74") || up.contains("06:30:44:74")) && inPimaTucsonRegion(lat, lon)) -> "PCSD"
                else -> "Sheriff"
            }
            KokohoAgency.CITY_POLICE -> when {
                up.contains("PHOENIX") -> "Phoenix PD"
                up.contains("MESA PD") || up.contains("MESA POLICE") -> "Mesa PD"
                up.contains("TEMPE PD") || up.contains("TEMPE POLICE") -> "Tempe PD"
                up.contains("SCOTTSDALE") -> "Scottsdale PD"
                up.contains("FLORENCE") -> "Florence PD"
                up.contains("CASA GRANDE") -> "Casa Grande PD"
                up.contains("OVPD") || up.contains("ORO VALLEY") -> "OVPD"
                up.contains("MARANA") -> "Marana PD"
                up.contains("SAHUARITA") -> "Sahuarita PD"
                up.contains("UAPD") || up.contains("UNIV OF AZ") -> "UAPD"
                up.contains("TPD") || up.contains("TUCSON PD") || up.contains("TUCSON POLICE") -> "TPD"
                else -> "Police"
            }
            KokohoAgency.CAMPUS_POLICE -> when {
                up.contains("UAPD") || up.contains("UA PD") || up.contains("UNIV OF AZ") || up.contains("UNIVERSITY OF ARIZONA") -> "UAPD"
                else -> "Campus Police"
            }
            KokohoAgency.FIRE -> when {
                up.contains("TFD") || up.contains("TUCSON FIRE") -> "TFD"
                up.contains("NWFD") -> "NWFD"
                up.contains("GVFD") -> "GVFD"
                up.contains("OVFD") -> "OVFD"
                else -> "Fire"
            }
            else -> tacticalAgencyShortLabel(agency)
        }
    }

    private val VEHICLE_MAKE_PATTERNS: List<Pair<String, Regex>> = listOf(
        "Ford" to Regex("(?i)(?:^|[^A-Z0-9])FORD(?:$|[^A-Z0-9])"),
        "Hyundai" to Regex("(?i)(?:^|[^A-Z0-9])HYUNDAI(?:$|[^A-Z0-9])"),
        "Chevrolet" to Regex("(?i)(?:^|[^A-Z0-9])(CHEVROLET|CHEVY)(?:$|[^A-Z0-9])"),
        "GMC" to Regex("(?i)(?:^|[^A-Z0-9])GMC(?:$|[^A-Z0-9])"),
        "Dodge" to Regex("(?i)(?:^|[^A-Z0-9])DODGE(?:$|[^A-Z0-9])"),
        "Ram" to Regex("(?i)(?:^|[^A-Z0-9])RAM(?:$|[^A-Z0-9])"),
        "Jeep" to Regex("(?i)(?:^|[^A-Z0-9])JEEP(?:$|[^A-Z0-9])"),
        "Toyota" to Regex("(?i)(?:^|[^A-Z0-9])(TOYOTA|PMV_C210|PMV_107J)(?:$|[^A-Z0-9])"),
        "Nissan" to Regex("(?i)(?:^|[^A-Z0-9])NISSAN(?:$|[^A-Z0-9])"),
        "Honda" to Regex("(?i)(?:^|[^A-Z0-9])HONDA(?:$|[^A-Z0-9])"),
        "Subaru" to Regex("(?i)(?:^|[^A-Z0-9])SUBARU(?:$|[^A-Z0-9])"),
        "Kia" to Regex("(?i)(?:^|[^A-Z0-9])KIA(?:$|[^A-Z0-9])"),
        "Chrysler" to Regex("(?i)(?:^|[^A-Z0-9])CHRYSLER(?:$|[^A-Z0-9])"),
        "Volkswagen" to Regex("(?i)(?:^|[^A-Z0-9])(VOLKSWAGEN|VW)(?:$|[^A-Z0-9])"),
        "Tesla" to Regex("(?i)(?:^|[^A-Z0-9])TESLA(?:$|[^A-Z0-9])"),
        "Mazda" to Regex("(?i)(?:^|[^A-Z0-9])MAZDA(?:$|[^A-Z0-9])")
    )

    fun extractVehicleMakeFromFacets(
        facets: Iterable<String>,
        details: Iterable<String> = emptyList(),
        derivedMake: String? = null
    ): String? {
        if (!derivedMake.isNullOrBlank()) {
            val cleanMake = derivedMake.trim()
            VEHICLE_MAKE_PATTERNS.firstOrNull { (_, rx) -> rx.containsMatchIn(cleanMake) }?.let { return it.first }
        }
        for (raw in facets) {
            if (raw.isBlank()) continue
            VEHICLE_MAKE_PATTERNS.firstOrNull { (_, rx) -> rx.containsMatchIn(raw) }?.let { return it.first }
        }
        for (raw in details) {
            if (raw.isBlank()) continue
            VEHICLE_MAKE_PATTERNS.firstOrNull { (_, rx) -> rx.containsMatchIn(raw) }?.let { return it.first }
        }
        return null
    }

    fun formatHighestOrderTitle(
        threat: EvaluatedThreat,
        witness: WitnessReportRecord? = null
    ): String {
        if (hasConfirmingReport(witness) && witness != null) {
            val witnessAg = KokohoAgency.fromCode(witness.agencyCode)
            val isLegacyMisfiledDroneWitness = threat.isDrone && (
                witnessAg == null ||
                    witnessAg == KokohoAgency.UNKNOWN ||
                    witnessAg == KokohoAgency.SUSPICIOUS ||
                    witnessAg == KokohoAgency.DRONE ||
                    witness.subjectKind.equals("ACCESSORY", ignoreCase = true) ||
                    witness.subjectKind.equals("VEHICLE", ignoreCase = true)
                )
            if (threat.isDrone) {
                val droneModelText = listOfNotNull(
                    witness.vehicleMake.trim().takeIf { it.isNotEmpty() },
                    witness.vehicleModel.trim().takeIf { it.isNotEmpty() }
                ).joinToString(" ").ifBlank {
                    listOfNotNull(
                        threat.derivedCard?.derivedMake?.trim()?.takeIf { it.isNotEmpty() },
                        threat.derivedCard?.derivedModel?.trim()?.takeIf { it.isNotEmpty() }
                    ).joinToString(" ")
                }
                if (!isLegacyMisfiledDroneWitness && witnessAg != null) {
                    val modelSuffix = droneModelText.ifBlank { threat.label.trim() }
                    if (modelSuffix.isNotBlank()) {
                        return "Confirmed ${witnessAg.friendlyLabel}: $modelSuffix"
                    }
                } else if (threat.label.isNotBlank()) {
                    return threat.label.trim()
                }
            } else {
                val ag = (witnessAg ?: threat.agency).friendlyLabel
                val treatAsAircraft = threat.isAircraft || KokohoEntityLedger.isAircraftWitnessRecord(witness)
                val subjectText = when {
                    witness.agentName.isNotBlank() && witness.badgeNumber.isNotBlank() -> "${witness.agentName} (#${witness.badgeNumber.removePrefix("#")})"
                    witness.agentName.isNotBlank() -> witness.agentName
                    witness.vehicleNumber.isNotBlank() -> if (treatAsAircraft) witness.vehicleNumber.removePrefix("#") else "Veh #${witness.vehicleNumber.removePrefix("#")}"
                    witness.plateNumber.isNotBlank() -> if (treatAsAircraft) witness.plateNumber else "Plate ${witness.plateNumber}"
                    witness.accessoryKind.isNotBlank() -> witness.accessoryKind
                    witness.badgeNumber.isNotBlank() -> "Badge #${witness.badgeNumber.removePrefix("#")}"
                    else -> ""
                }
                if (subjectText.isNotBlank()) {
                    return "Confirmed $ag: $subjectText"
                }
            }
        }
        val evidenceBlob = buildString {
            append(threat.label).append(' ')
            append(threat.recurrenceSummary).append(' ')
            threat.hardwareIdentifier?.let { append(it).append(' ') }
            witness?.department?.let { append(it).append(' ') }
            for (b in threat.evidenceSources) {
                append(b.facetKey).append(' ').append(b.detail).append(' ')
            }
        }
        val regionalAgencyLabel = resolveRegionalAgencyShortLabel(threat.agency, evidenceBlob, threat.lat, threat.lon)
        val plateSuffix = threat.activePlate?.trim()?.takeIf { it.isNotEmpty() }
        if (threat.whatCode.equals("FACILITY", ignoreCase = true)) {
            return if (threat.agency == KokohoAgency.SUSPICIOUS || threat.agency == KokohoAgency.UNKNOWN) {
                "Suspicious Facility"
            } else {
                "$regionalAgencyLabel Facility"
            }
        }
        val isStandaloneBleRadio = isStandaloneBluetoothTacticalRadio(threat)
        if (isStandaloneBleRadio) {
            return if (threat.agency == KokohoAgency.SUSPICIOUS || threat.agency == KokohoAgency.UNKNOWN) {
                "Tactical Radio (Bluetooth)"
            } else {
                "$regionalAgencyLabel Tactical Radio (Bluetooth)"
            }
        }
        val isAgentEntity = threat.whatCode.equals("AGENT", ignoreCase = true) ||
            ("Bodycam" in threat.capabilities && !threat.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) && !threat.whatCode.equals("VEHICLE", ignoreCase = true) && threat.evidenceSources.none { it.facetKey.startsWith("hw:mac:", ignoreCase = true) })
        val isGroundVehicleCandidate = !threat.isAircraft &&
            !threat.isDrone &&
            !isAgentEntity &&
            !isStandaloneBleRadio &&
            !threat.whatCode.equals("TACTICAL_RADIO", ignoreCase = true)
        if (isGroundVehicleCandidate) {
            val vehicleMake = extractVehicleMakeFromFacets(
                facets = threat.evidenceSources.map { it.facetKey },
                details = threat.evidenceSources.map { it.detail },
                derivedMake = witness?.vehicleMake?.takeIf { it.isNotBlank() } ?: threat.derivedCard?.derivedMake
            )
            if (vehicleMake != null) {
                val baseEquipped = if (threat.agency == KokohoAgency.SUSPICIOUS || threat.agency == KokohoAgency.UNKNOWN) {
                    "Equipped $vehicleMake Vehicle"
                } else {
                    "$regionalAgencyLabel: Equipped $vehicleMake Vehicle"
                }
                return if (plateSuffix != null && !baseEquipped.contains(plateSuffix, ignoreCase = true)) {
                    "$baseEquipped · $plateSuffix"
                } else {
                    baseEquipped
                }
            }
        }
        if (threat.agency == KokohoAgency.SUSPICIOUS || threat.agency == KokohoAgency.UNKNOWN) {
            val curLbl = threat.label.trim()
            val baseUnattributed = when {
                isAgentEntity -> "Suspicious Unknown Agent"
                curLbl.startsWith("Suspicious Unknown ", ignoreCase = true) ||
                    curLbl.endsWith("Desconocido Sospechoso", ignoreCase = true) -> curLbl
                threat.isAircraft && threat.isHelicopter ->
                    threat.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { "Helicopter · $it" }
                        ?: "Suspicious Unknown Helicopter"
                threat.isAircraft ->
                    threat.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { "Aircraft · $it" }
                        ?: "Suspicious Unknown Aircraft"
                else -> "Suspicious Unknown Vehicle"
            }
            return if (plateSuffix != null && !baseUnattributed.contains(plateSuffix, ignoreCase = true)) {
                "Vehicle · $plateSuffix"
            } else {
                baseUnattributed
            }
        }
        val ssidCandidate = threat.evidenceSources.firstOrNull()?.detail
        val explicitSsid = isExplicitAgencyOrTacticalSsid(ssidCandidate, threat.hardwareIdentifier) ||
            isExplicitAgencyOrTacticalSsid(threat.recurrenceSummary, threat.hardwareIdentifier)
        val confirmedEvidence = isExactEvidenceConfirmed(threat, witness)
        val tier = epistemicPrefix(threat.combinedConfidence, witness, explicitSsid, confirmedEvidence)
        val summary = threat.recurrenceSummary.trim()
        val isPmcThreat = threat.agency == KokohoAgency.MILITARY && (
            summary.contains("Private Military Contractor", ignoreCase = true) ||
                threat.label.contains("Private Military Contractor", ignoreCase = true) ||
                threat.derivedCard?.whoResolution?.contains("Private Military Contractor", ignoreCase = true) == true
            )
        if (threat.isDrone) {
            return formatDroneTitle(threat, regionalAgencyLabel)
        }
        val subject = when {
            threat.isAircraft && threat.agency == KokohoAgency.MILITARY && threat.whatCode.equals("UAS", ignoreCase = true) ->
                "Military UAS${threat.aircraftHex?.let { " ($it)" } ?: ""}"
            threat.isAircraft && isPmcThreat && threat.isHelicopter ->
                "Private Military Contractor Helicopter${threat.aircraftHex?.let { " ($it)" } ?: ""}"
            threat.isAircraft && isPmcThreat ->
                "Private Military Contractor Aircraft${threat.aircraftHex?.let { " ($it)" } ?: ""}"
            threat.isAircraft && threat.isHelicopter -> "$regionalAgencyLabel Helicopter${threat.aircraftHex?.let { " ($it)" } ?: ""}"
            threat.isAircraft -> "$regionalAgencyLabel Aircraft${threat.aircraftHex?.let { " ($it)" } ?: ""}"
            isAgentEntity -> "$regionalAgencyLabel Agent"
            "Citation Printer" in threat.capabilities && threat.evidenceSources.size == 1 -> "$regionalAgencyLabel Agent (Citation Printer)"
            ("Portable Radio" in threat.capabilities || "Tactical Radio (Bluetooth)" in threat.capabilities) && threat.evidenceSources.size == 1 ->
                "$regionalAgencyLabel Tactical Radio (Bluetooth)"
            "Patrol MDT" in threat.capabilities -> "$regionalAgencyLabel Equipped Vehicle"
            summary.contains("Fleet Router", ignoreCase = true) || summary.contains("IBR", ignoreCase = true) || summary.contains("R920", ignoreCase = true) || summary.contains("R1900", ignoreCase = true) || summary.contains("Cradlepoint", ignoreCase = true) || summary.contains("Sierra", ignoreCase = true) || summary.contains("Peplink", ignoreCase = true) ->
                "$regionalAgencyLabel Equipped Vehicle"
            threat.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) -> "$regionalAgencyLabel Equipped Vehicle"
            threat.whatCode.equals("VEHICLE", ignoreCase = true) -> "$regionalAgencyLabel Vehicle"
            threat.evidenceSources.all { it.kind.startsWith("RF_") || it.kind == "P25_UNIT" } ->
                "$regionalAgencyLabel Tactical RF"
            else -> "$regionalAgencyLabel Vehicle"
        }
        val prefixed = if (subject.startsWith("Confirmed ") || subject.startsWith("Likely ") || subject.startsWith("Suspected ")) {
            subject
        } else {
            "$tier $subject"
        }
        return if (plateSuffix != null && !prefixed.contains(plateSuffix, ignoreCase = true)) {
            "$prefixed · $plateSuffix"
        } else {
            prefixed
        }
    }

    /**
     * Returns true when [threat] represents a standalone Bluetooth tactical radio (e.g. Motorola APX
     * `hw:kit:radio:*` / SIG UUID `0xFD8E`/`0xFE04`), not fused into a ground vehicle, aircraft, drone,
     * facility, or body-worn camera agent entity.
     */
    fun isStandaloneBluetoothTacticalRadio(threat: EvaluatedThreat): Boolean {
        if (threat.isAircraft || threat.isDrone || threat.whatCode.equals("FACILITY", ignoreCase = true)) {
            return false
        }
        val hasVehicleOrBodycam = threat.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) ||
            threat.whatCode.equals("VEHICLE", ignoreCase = true) ||
            threat.evidenceSources.any { b ->
                b.facetKey.startsWith("hw:mac:", ignoreCase = true) ||
                    b.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true) ||
                    b.facetKey.startsWith("rf:chan:", ignoreCase = true) ||
                    b.facetKey.startsWith("rf:rid:", ignoreCase = true) ||
                    b.facetKey.startsWith("rf:tg:", ignoreCase = true)
            }
        if (hasVehicleOrBodycam) return false
        return threat.whatCode.equals("TACTICAL_RADIO", ignoreCase = true) ||
            threat.evidenceSources.any { it.facetKey.startsWith("hw:kit:radio:", ignoreCase = true) } ||
            threat.derivedCard?.constituentEmitterKeys?.any { it.startsWith("hw:kit:radio:", ignoreCase = true) } == true
    }

    private val ENTERPRISE_DRONE_MODEL_REGEX = Regex(
        "(?i)(?:matrice|\\bm3[05]0\\b|\\bm30t?\\b|skydio\\s*x(?:2|10)|brinc|lemur|teledyne|flir|anafi\\s*usa|freefly|alta\\s*x|shield\\s*ai|v-?bat|aeryon|evo\\s*max|dragonfish|inspire\\s*3|tactical\\s*drone)"
    )

    private val CONSUMER_DRONE_MODEL_REGEX = Regex(
        "(?i)(?:dji\\s*(?:air\\s*3s?|air\\s*2s?|mini\\s*[234]?\\s*(?:pro)?|mavic\\s*[23]?\\s*(?:pro|classic|cine)?|avata\\s*2?|neo|flip|fpv|spark|phantom)|autel\\s*(?:nano|evo\\s*lite)|holy\\s*stone|potensic|hubsan|fimi|tello|skydio\\s*2|consumer\\s*drone)"
    )

    private fun extractCleanDroneModel(threat: EvaluatedThreat): String? {
        val dc = threat.derivedCard
        val makeModel = listOfNotNull(
            dc?.derivedMake?.trim()?.takeIf { it.isNotEmpty() },
            dc?.derivedModel?.trim()?.takeIf { it.isNotEmpty() }
        ).joinToString(" ").trim()
        if (makeModel.isNotEmpty() &&
            !makeModel.equals("Tactical Drone", ignoreCase = true) &&
            !makeModel.equals("Drone", ignoreCase = true)
        ) {
            return makeModel
        }
        val candidates = listOfNotNull(
            threat.label.trim().takeIf { it.isNotEmpty() },
            threat.recurrenceSummary.trim().takeIf { it.isNotEmpty() }
        ) + threat.evidenceSources.map { it.detail.trim() }
        for (raw in candidates) {
            val cleaned = raw
                .replace(Regex("(?i)^(?:confirmed|likely|suspected)\\s+"), "")
                .replace(Regex("(?i)^(?:consumer|enterprise|tactical)\\s+drone\\s*(?:[·:]\\s*)?"), "")
                .replace(Regex("(?i)^remote\\s+id\\s+(?:tactical\\s+)?drone\\s*(?:[·:]\\s*)?"), "")
                .replace(Regex("\\s*\\([^)]*\\)\\s*$"), "")
                .trim()
            if (cleaned.isNotEmpty() &&
                !cleaned.equals("Drone", ignoreCase = true) &&
                !cleaned.equals("Tactical Drone", ignoreCase = true) &&
                !cleaned.equals("Consumer Drone", ignoreCase = true) &&
                !cleaned.equals("Enterprise Drone", ignoreCase = true) &&
                !cleaned.equals("sUAS", ignoreCase = true) &&
                !cleaned.startsWith("uas:", ignoreCase = true)
            ) {
                return cleaned
            }
        }
        return null
    }

    private fun formatDroneTitle(threat: EvaluatedThreat, regionalAgencyLabel: String): String {
        val model = extractCleanDroneModel(threat)
        val blob = buildString {
            if (model != null) append(model).append(' ')
            append(threat.label).append(' ')
            append(threat.recurrenceSummary).append(' ')
            threat.derivedCard?.whatResolution?.let { append(it).append(' ') }
            for (b in threat.evidenceSources) {
                append(b.facetKey).append(' ').append(b.detail).append(' ')
            }
        }
        val isExplicitAgencyDrone = threat.agency != KokohoAgency.DRONE &&
            threat.agency != KokohoAgency.SUSPICIOUS &&
            threat.agency != KokohoAgency.UNKNOWN
        val isEnterprise = ENTERPRISE_DRONE_MODEL_REGEX.containsMatchIn(blob) &&
            !CONSUMER_DRONE_MODEL_REGEX.containsMatchIn(blob)
        val isConsumer = CONSUMER_DRONE_MODEL_REGEX.containsMatchIn(blob) ||
            (!isEnterprise && !isExplicitAgencyDrone && threat.threatLevel <= 2)
        val prefix = when {
            isExplicitAgencyDrone -> "$regionalAgencyLabel Drone"
            isConsumer -> "Consumer Drone"
            isEnterprise -> "Enterprise Drone"
            else -> "Drone"
        }
        return if (!model.isNullOrBlank() && !prefix.contains(model, ignoreCase = true)) {
            "$prefix · $model"
        } else {
            prefix
        }
    }

    private val INTERNAL_TITLE_NOISE_CAPABILITIES = setOf(
        "mobile vehicle (co-moving tpms)",
        "fixed / pole infrastructure",
        "vehicle tpms",
        "tactical rf",
        "portable radio",
        "tactical radio (bluetooth)"
    )

    fun formatIdentityWithCapabilities(
        baseLabel: String,
        witness: WitnessReportRecord?,
        capabilities: List<String>
    ): String {
        val agentName = witness?.agentName?.trim().orEmpty()
        val badge = witness?.badgeNumber?.trim()?.removePrefix("#").orEmpty()
        val veh = witness?.vehicleNumber?.trim().orEmpty()
        var core = when {
            agentName.isNotEmpty() && badge.isNotEmpty() -> "$agentName #$badge"
            agentName.isNotEmpty() -> agentName
            badge.isNotEmpty() -> "Badge #$badge"
            else -> baseLabel.trim()
        }
        if (veh.isNotEmpty() && (agentName.isNotEmpty() || badge.isNotEmpty()) && !core.contains(veh)) {
            core = "$core · Veh $veh"
        }
        val missing = capabilities.filter { cap ->
            val clean = cap.trim()
            val lower = clean.lowercase(java.util.Locale.US)
            clean.isNotBlank() &&
                lower !in INTERNAL_TITLE_NOISE_CAPABILITIES &&
                !clean.equals(CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA.label, ignoreCase = true) &&
                !core.contains(clean, ignoreCase = true)
        }.take(2)
        if (missing.isEmpty()) return core
        val closeIdx = core.lastIndexOf(']')
        return if (closeIdx > 0 && core.substring(0, closeIdx).contains('[')) {
            "${core.substring(0, closeIdx)} · ${missing.joinToString(" · ")}]"
        } else {
            "$core [${missing.joinToString(" · ")}]"
        }
    }


    private fun prettyTpmsMakeName(rawProto: String): String = when (rawProto.trim().uppercase(java.util.Locale.US)) {
        "FORD" -> "Ford"
        "HYUNDAI" -> "Hyundai"
        "TOYOTA" -> "Toyota"
        "CHEVROLET", "CHEVY" -> "Chevrolet"
        "GMC" -> "GMC"
        "GM" -> "GM"
        "DODGE" -> "Dodge"
        "RAM" -> "Ram"
        "JEEP" -> "Jeep"
        "CHRYSLER" -> "Chrysler"
        "HONDA" -> "Honda"
        "NISSAN" -> "Nissan"
        "SUBARU" -> "Subaru"
        "KIA" -> "Kia"
        "CITROEN", "PSA" -> "Citroen"
        "RENAULT" -> "Renault"
        "VOLKSWAGEN", "VW" -> "Volkswagen"
        "TESLA", "BLE" -> "BLE"
        "SCHRADER" -> "Schrader"
        else -> rawProto.trim().lowercase(java.util.Locale.US).replaceFirstChar { it.titlecase(java.util.Locale.US) }
    }

    private fun resolveRouterBrandName(canonMac: String, vendorHint: String?): String {
        val pfx = canonMac.take(8)
        return when {
            pfx == "00:30:44" || pfx == "00:E0:1C" || vendorHint?.contains("Cradlepoint", true) == true -> "Cradlepoint"
            pfx in PEPLINK_OUIS || vendorHint?.contains("Peplink", true) == true || vendorHint?.contains("Pepwave", true) == true -> "Peplink"
            pfx in setOf("00:14:3E", "00:A0:D5", "28:A3:31", "50:13:9D", "64:CE:6E", "84:DB:2F", "CC:93:4A", "00:16:C0") ||
                vendorHint?.contains("Sierra", true) == true -> "Sierra Wireless"
            pfx in INSEEGO_FWA_OR_MIFI_OUIS || vendorHint?.contains("Inseego", true) == true -> "Inseego"
            pfx == "00:40:9D" || pfx == "E4:3E:D7" || vendorHint?.contains("Digi", true) == true -> "Digi"
            pfx == "00:18:0A" || vendorHint?.contains("Meraki", true) == true -> "Meraki"
            pfx == "00:1E:42" || vendorHint?.contains("Teltonika", true) == true -> "Teltonika"
            else -> vendorHint?.takeIf { it.isNotBlank() } ?: "Cellular"
        }
    }

    private val MOTOROLA_RADIO_TOKEN_REGEX =
        Regex("(?i)\\b(MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P)\\b")
    private val AXON_BODYCAM_TOKEN_REGEX =
        Regex("(?i)\\b(AXON(?!\\s+NETWORKS)|TASER|BWCDEVICE|BODYWORN)\\b")

    /**
     * Produces rich, deterministic ontological `(headline, subtext, ontologyTags)` descriptors for
     * Entity Contributing Evidence, Constituent Device Details, `KokohoSightingsStore`, and `KokohoSearchView`.
     */
    fun describeEvidenceOntologically(
        context: Context?,
        facetKey: String,
        badgeOrSnap: Any? = null,
        rfEntry: org.tucsoncommunity.kokoho.sdr.RadioLog.Entry? = null
    ): OntologicalEvidenceDescription {
        if (context != null) ensureLoaded(context)
        val badge = badgeOrSnap as? EvidenceBadge
        val directSnap = badgeOrSnap as? org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot
        val rawTrim = facetKey.trim()
        val detailText = badge?.detail.orEmpty()

        // 1. TPMS Wheel Sensors (`hw:kit:tpms:<PROTO>:<ID>`)
        val canonTpms = canonicalTpmsFacetKey(rawTrim)
        if (canonTpms != null) {
            val after = canonTpms.removePrefix("hw:kit:tpms:")
            val proto = after.substringBefore(':')
            val sensorId = after.substringAfter(':', after)
            val makeName = prettyTpmsMakeName(proto)
            val freqBand = when {
                proto.equals("BLE", ignoreCase = true) -> "BLE 2.4 GHz"
                proto.uppercase(java.util.Locale.US) in setOf("CITROEN", "RENAULT", "PSA", "VW", "VOLKSWAGEN") ||
                    detailText.contains("433", ignoreCase = true) -> "433.92 MHz"
                else -> "315 MHz"
            }
            val verifiedIntel = lookupVerifiedAgentTpms(context, canonTpms)
            val tags = buildList {
                add("TPMS")
                add("Vehicle TPMS")
                add(makeName)
                if (makeName != "BLE" && makeName != "Schrader") {
                    add("Equipped $makeName")
                }
                add(sensorId)
                verifiedIntel?.agencyEnum?.friendlyLabel?.let { add(it) }
            }.distinct()
            return OntologicalEvidenceDescription(
                facetKey = canonTpms,
                headline = "$makeName (TPMS)",
                subtext = "Sensor $sensorId · $freqBand",
                modality = "TPMS",
                tier = 2,
                vendor = makeName,
                ssidOrAlpha = sensorId,
                makeModel = makeName.takeIf { it != "BLE" && it != "Schrader" },
                agencyHint = verifiedIntel?.agencyId,
                ontologyTags = tags
            )
        }

        // 2. RF Tactical Channels (`rf:freq:<hz>`, `rf:chan:<hz>:<nac>`, or `RADIO <mhz> MHz`)
        val rfHz = when {
            rawTrim.startsWith("rf:freq:", ignoreCase = true) ->
                rawTrim.substring(8).substringBefore(':').toLongOrNull()
            rawTrim.startsWith("rf:chan:", ignoreCase = true) ->
                rawTrim.substring(8).substringBefore(':').toLongOrNull()
            rawTrim.startsWith("RADIO ", ignoreCase = true) ->
                rawTrim.removePrefix("RADIO ").removePrefix("radio ").substringBefore(' ').toDoubleOrNull()?.let { kotlin.math.round(it * 1_000_000.0).toLong() }
            rfEntry != null -> rfEntry.freqHz
            else -> null
        }
        if (rfHz != null && rfHz > 0L) {
            val nacToken = if (rawTrim.startsWith("rf:chan:", ignoreCase = true)) {
                rawTrim.substring(8).substringAfter(':', "").takeIf { it.isNotBlank() && !it.equals("ANY", ignoreCase = true) }
            } else {
                rfEntry?.p25Nac?.let { "%03X".format(java.util.Locale.US, it) }
            }
            val liveRf = rfEntry ?: org.tucsoncommunity.kokoho.sdr.RadioLog.peekEntries().firstOrNull { kotlin.math.abs(it.freqHz - rfHz) <= 6_250L }
            val parsedSnr = liveRf?.peakSnrDb
                ?: Regex("(-?\\d+)\\s*dB", RegexOption.IGNORE_CASE).find(detailText)?.groupValues?.get(1)?.toIntOrNull()
            val sig = matchFrequency(rfHz, nacHex = nacToken, includeRepeaters = true)
            val alpha = sig?.alpha ?: liveRf?.name?.substringBefore(" (")?.takeIf { it.isNotBlank() } ?: "Tactical RF"
            val mhzStr = String.format(java.util.Locale.US, "%.4f MHz", rfHz / 1_000_000.0)
            val bandLabel = when {
                rfHz in 136_000_000L..174_999_999L -> "VHF"
                rfHz in 225_000_000L..399_999_999L -> "UHF Air"
                rfHz in 400_000_000L..512_000_000L -> "UHF"
                rfHz in 760_000_000L..805_999_999L -> "700 MHz"
                rfHz >= 806_000_000L -> "800 MHz"
                else -> "RF"
            }
            val subParts = ArrayList<String>(2)
            if (parsedSnr != null) subParts += "Peak $parsedSnr dB SNR"
            subParts += bandLabel
            val canonRfFacet = "rf:chan:$rfHz:${nacToken ?: "ANY"}"
            val agEnum = sig?.agencyEnum
            val tags = buildList {
                add("Tactical Radio")
                add("Tactical RF")
                add(alpha)
                add(String.format(java.util.Locale.US, "%.4f", rfHz / 1_000_000.0))
                add(bandLabel)
                if (!nacToken.isNullOrBlank() && !nacToken.equals("P25", ignoreCase = true)) {
                    add("NAC $nacToken")
                }
                agEnum?.friendlyLabel?.let { add(it) }
                agEnum?.shortName?.let { add(it) }
            }.distinct()
            return OntologicalEvidenceDescription(
                facetKey = canonRfFacet,
                headline = "$alpha Tactical Channel · $mhzStr",
                subtext = subParts.joinToString(" · "),
                modality = "SDR_RF",
                tier = 1,
                vendor = sig?.mode ?: "P25",
                ssidOrAlpha = alpha,
                agencyHint = sig?.agency,
                peakSignalDb = parsedSnr,
                ontologyTags = tags
            )
        }

        // 3. P25 Unit RID / LRRP GPS (`rf:rid:*` or `p25:unit:*`)
        if (rawTrim.startsWith("rf:rid:", ignoreCase = true) || rawTrim.startsWith("p25:unit:", ignoreCase = true)) {
            val rid = rawTrim.substringAfterLast(':').trim()
            return OntologicalEvidenceDescription(
                facetKey = "rf:rid:$rid",
                headline = "P25 Tactical Radio · Unit $rid",
                subtext = if (badge?.kind == "P25_LRRP_GPS") detailText.ifBlank { "LRRP GPS · Radio ID $rid" } else "Radio ID $rid · P25 Phase 1",
                modality = "P25_UNIT",
                tier = 1,
                vendor = "Motorola",
                ssidOrAlpha = "RID $rid",
                ontologyTags = listOf("Motorola", "Tactical Radio", "Portable Radio", "P25", "RID $rid")
            )
        }

        // 4. License Plate (`plate:*`)
        if (rawTrim.startsWith("plate:", ignoreCase = true)) {
            val plateVal = rawTrim.substring(6).trim().uppercase(java.util.Locale.US)
            return OntologicalEvidenceDescription(
                facetKey = "plate:$plateVal",
                headline = "License Plate · $plateVal",
                subtext = "Visual / Fleet Plate Attestation",
                modality = "PLATE",
                tier = 1,
                ssidOrAlpha = plateVal,
                ontologyTags = listOf("Plate", "Vehicle", plateVal)
            )
        }

        // 5. Witness Report (`witness:*`)
        if (rawTrim.startsWith("witness:", ignoreCase = true)) {
            val canonW = canonicalWitnessFacetKey(rawTrim)
            return OntologicalEvidenceDescription(
                facetKey = canonW,
                headline = "Confirmed Witness Report",
                subtext = detailText.ifBlank { "Field Observer Attestation" },
                modality = "WITNESS",
                tier = 1,
                ontologyTags = listOf("Witness Report", "Confirmed")
            )
        }

        // 6. Remote ID / Tactical Drone (`uas:mac:*` or `uas:op:*`)
        if (rawTrim.startsWith("uas:op:", ignoreCase = true)) {
            val coords = rawTrim.substringAfter("uas:op:")
            return OntologicalEvidenceDescription(
                facetKey = rawTrim,
                headline = "Remote ID Pilot Position",
                subtext = "Controller GPS $coords · Remote ID",
                modality = "REMOTE_ID",
                tier = 1,
                ontologyTags = listOf("Remote ID", "Drone Operator", "Tactical Drone")
            )
        }
        if (rawTrim.startsWith("uas:mac:", ignoreCase = true)) {
            val dMac = normalizeMac(rawTrim.substring(8))
            val dSnap = directSnap ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.get(dMac)
            val uasId = dSnap?.remoteId?.uasId?.takeIf { it.isNotBlank() }
            return OntologicalEvidenceDescription(
                facetKey = "uas:mac:$dMac",
                headline = if (uasId != null) "Remote ID Tactical Drone · $uasId" else "Remote ID Tactical Drone",
                subtext = "$dMac · Remote ID",
                modality = "REMOTE_ID",
                tier = 1,
                vendor = dSnap?.vendor,
                ssidOrAlpha = uasId ?: dSnap?.name,
                peakSignalDb = dSnap?.rssi,
                ontologyTags = listOfNotNull("Remote ID", "Tactical Drone", "Drone", dSnap?.vendor, uasId, dMac).distinct()
            )
        }

        // 7. Wi-Fi / BLE Hardware MACs (`hw:mac:*`, `hw:kit:*`, or bare MAC)
        val cleanMac = rawTrim
            .removePrefix("hw:mac:")
            .removePrefix("HW:MAC:")
            .removePrefix("hw:kit:bwc:")
            .removePrefix("hw:kit:printer:")
            .removePrefix("hw:kit:radio:")
            .removePrefix("hw:kit:mdt:")
            .removePrefix("hw:kit:acc:")
            .removePrefix("hw:kit:")
            .removePrefix("device:")
            .let { normalizeMac(it) }

        val groupKey = if (cleanMac.length == 17 && cleanMac.count { it == ':' } == 5) routerRadioGroupKey(cleanMac) else cleanMac
        val snap = directSnap
            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(cleanMac)
            ?: (if (groupKey != cleanMac) org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(groupKey) else null)

        val bleKind = classifyBleTacticalPayload(snap?.advert)
        val BleShortUuids = (snap?.advert?.serviceUuids.orEmpty() + snap?.advert?.serviceData?.keys.orEmpty())
            .mapNotNull { org.tucsoncommunity.kokoho.detect.Advert.shortOf(it) }

        val extractedName = snap?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: run {
                // Extract SSID or device token from badge detail like `PCSD-Vehicle (00:30:44:...)` or ` · PCSD-Vehicle (`
                val beforeParen = detailText.substringBefore(" (").trim()
                val afterDot = beforeParen.substringAfterLast(" · ", "").trim()
                when {
                    afterDot.isNotEmpty() && !afterDot.contains("Fleet", true) && !afterDot.contains("Router", true) -> afterDot
                    beforeParen.startsWith("DFN", ignoreCase = true) -> beforeParen
                    else -> null
                }
            }

        val isPrinter = rawTrim.startsWith("hw:kit:printer:", ignoreCase = true) ||
            badge?.kind == "COMPANION_PRINTER" ||
            bleKind == BleTacticalKind.ZEBRA_PRINTER ||
            isZebraCitationPrinter(cleanMac, extractedName, snap?.vendor)
        if (isPrinter) {
            val isBrother = setOf("00:1B:A9", "00:80:77", "30:05:5C", "3C:2A:F4", "94:DD:F8", "B0:7C:8E", "B4:22:00")
                .any { cleanMac.startsWith(it) } || snap?.vendor?.contains("Brother", true) == true
            val brand = if (isBrother) "Brother" else "Zebra"
            val namePart = extractedName?.takeIf { !it.equals("Citation Printer", true) && !it.equals(brand, true) }
            val uuidHex = BleShortUuids.firstOrNull { it in BLE_ZEBRA_SERVICE_UUID16 }?.let { String.format("0x%04X", it) }
                ?: if (snap?.advert?.isBle != false) "0xFE79" else null
            val protoNote = if (uuidHex != null) "BLE $uuidHex" else "Wi-Fi Direct"
            val tags = listOfNotNull(brand, "Citation Printer", "Printer", namePart, cleanMac).distinct()
            return OntologicalEvidenceDescription(
                facetKey = "hw:kit:printer:$cleanMac",
                headline = if (namePart != null) "$brand Citation Printer · $namePart" else "$brand Citation Printer",
                subtext = "$cleanMac · $protoNote",
                modality = "BLE_KIT",
                tier = 1,
                vendor = brand,
                ssidOrAlpha = namePart,
                peakSignalDb = snap?.rssi,
                ontologyTags = tags
            )
        }

        val isBlockedRandomStaticRadio = isRandomStaticBleMac(cleanMac) && (snap == null || snap.advert?.isBle == true)
        val isRadioKit = !isBlockedRandomStaticRadio && (
            rawTrim.startsWith("hw:kit:radio:", ignoreCase = true) ||
                badge?.kind == "COMPANION_RADIO" ||
                bleKind == BleTacticalKind.MOTOROLA_RADIO ||
                setOf("00:1F:92", "4C:CC:34", "00:18:85", "00:04:7D", "10:74:6F", "B8:E2:8C", "9C:86:2B").any { cleanMac.startsWith(it) } ||
                MOTOROLA_RADIO_TOKEN_REGEX.containsMatchIn("${extractedName.orEmpty()} ${snap?.vendor.orEmpty()} $detailText")
            )
        if (isRadioKit) {
            val isL3 = setOf("00:00:C3", "00:02:68", "00:06:EC", "00:17:F3").any { cleanMac.startsWith(it) }
            val brand = if (isL3) "L3Harris" else "Motorola"
            val uuidHex = BleShortUuids.firstOrNull { it in BLE_MOTOROLA_SERVICE_UUID16 }?.let { String.format("0x%04X", it) } ?: "0xFD8E"
            val namePart = extractedName?.takeIf {
                !it.equals("Motorola", true) && !it.equals("Motorola Solutions", true) && !it.equals("Portable Radio", true)
            }
            val headline = if (namePart != null) "$brand Tactical Radio BLE · $namePart" else "$brand Tactical Radio BLE"
            val tags = listOfNotNull(brand, "Tactical Radio", "Portable Radio", "APX", namePart, cleanMac).distinct()
            return OntologicalEvidenceDescription(
                facetKey = "hw:kit:radio:$cleanMac",
                headline = headline,
                subtext = "$cleanMac · BLE $uuidHex",
                modality = "BLE_KIT",
                tier = 1,
                vendor = brand,
                ssidOrAlpha = namePart,
                peakSignalDb = snap?.rssi,
                ontologyTags = tags
            )
        }

        val isBodycam = rawTrim.startsWith("hw:kit:bwc:", ignoreCase = true) ||
            badge?.kind == "COMPANION_BODY_CAM" ||
            bleKind == BleTacticalKind.AXON_BODYCAM ||
            setOf("00:25:DF", "D8:1F:65", "D8:96:E0", "FC:01:9E", "00:1D:96", "00:23:BD").any { cleanMac.startsWith(it) } ||
            AXON_BODYCAM_TOKEN_REGEX.containsMatchIn("${extractedName.orEmpty()} ${snap?.vendor.orEmpty()} $detailText")
        if (isBodycam) {
            val uuidHex = BleShortUuids.firstOrNull { it in BLE_AXON_SERVICE_UUID16 }?.let { String.format("0x%04X", it) }
            val protoNote = if (uuidHex != null) "BLE $uuidHex" else if (snap?.source == org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI) "Wi-Fi" else "BLE 0x034D"
            val namePart = extractedName?.takeIf { !it.equals("Axon Bodycam", true) && !it.equals("Bodycam", true) }
            val tags = listOfNotNull("Axon", "Bodycam", "TASER", namePart, cleanMac).distinct()
            return OntologicalEvidenceDescription(
                facetKey = "hw:kit:bwc:$cleanMac",
                headline = if (namePart != null) "Axon Bodycam · $namePart" else "Axon Bodycam",
                subtext = "$cleanMac · $protoNote",
                modality = "BLE_KIT",
                tier = 1,
                vendor = "Axon",
                ssidOrAlpha = namePart,
                peakSignalDb = snap?.rssi,
                ontologyTags = tags
            )
        }

        val isMdt = rawTrim.startsWith("hw:kit:mdt:", ignoreCase = true) ||
            badge?.kind == "COMPANION_MDT" ||
            isPatrolMdtDevice(cleanMac, extractedName, snap?.vendor)
        if (isMdt) {
            val tags = listOfNotNull("Patrol MDT", "Toughbook", "Panasonic", extractedName, cleanMac).distinct()
            return OntologicalEvidenceDescription(
                facetKey = "hw:kit:mdt:$cleanMac",
                headline = if (extractedName != null) "Patrol MDT · $extractedName" else "Patrol MDT",
                subtext = "$cleanMac · Wi-Fi / BLE",
                modality = "WIFI_BLE_KIT",
                tier = 1,
                vendor = snap?.vendor ?: "Panasonic",
                ssidOrAlpha = extractedName,
                peakSignalDb = snap?.rssi,
                ontologyTags = tags
            )
        }

        // Fleet Router (`hw:mac:*` or Cradlepoint / Peplink / Sierra / Inseego / Digi / Meraki)
        val canonMac = canonicalHardwareOuiMac(cleanMac)
        val isRouterGroup = canonMac.take(8) in MULTI_RADIO_ROUTER_OUIs ||
            badge?.kind == "WIFI_BLE_OUI" ||
            rawTrim.startsWith("hw:mac:", ignoreCase = true) ||
            matchOui(canonMac, extractedName) != null
        if (isRouterGroup && cleanMac.length == 17) {
            val brand = resolveRouterBrandName(canonMac, snap?.vendor)
            val ssid = extractedName?.takeIf {
                !it.contains("Fleet", true) && !it.contains("Cradlepoint", true) && !it.contains("Peplink", true) && !it.contains("radios]", true)
            }
            val groupMaskNote = when {
                canonMac.startsWith("00:30:44") -> "$groupKey (/44 group)"
                canonMac.take(8) in MULTI_RADIO_ROUTER_OUIs -> "$groupKey (/45 group)"
                else -> cleanMac
            }
            val wifiFreq = snap?.advert?.wifi?.frequencyMhz ?: 0
            val bandPart = when {
                wifiFreq >= 5925 -> "6 GHz"
                wifiFreq >= 5000 -> "5 GHz"
                wifiFreq in 2400..2500 -> "2.4 GHz"
                else -> "Wi-Fi"
            }
            val matchedBySsid = matchOuiOrSsid(canonMac, ssid, snap?.vendor, hasRemoteId = false)
            val matchedOui = matchOui(canonMac, ssid)
            val agEnum = matchedBySsid?.first ?: matchedOui?.agencyEnum
            val headline = if (!ssid.isNullOrBlank()) {
                "$brand Fleet Router · Wi-Fi name: $ssid"
            } else {
                "$brand Fleet Router"
            }
            val tags = buildList {
                add(brand)
                add("Fleet Router")
                add("Equipped Vehicle")
                if (!ssid.isNullOrBlank()) add(ssid)
                add(groupKey)
                if (cleanMac != groupKey) add(cleanMac)
                agEnum?.friendlyLabel?.let { add(it) }
                agEnum?.shortName?.let { add(it) }
            }.distinct()
            return OntologicalEvidenceDescription(
                facetKey = "hw:mac:$groupKey",
                headline = headline,
                subtext = "$groupMaskNote · $bandPart",
                modality = "WIFI_FLEET_ROUTER",
                tier = 1,
                vendor = brand,
                ssidOrAlpha = ssid,
                agencyHint = agEnum?.id,
                peakSignalDb = snap?.rssi,
                ontologyTags = tags
            )
        }

        // Generic fallback
        val fallbackHeadline = extractedName ?: snap?.vendor ?: detailText.ifBlank { rawTrim }
        val fallbackSub = if (cleanMac.length == 17) {
            listOfNotNull(cleanMac, snap?.source?.name).joinToString(" · ")
        } else {
            rawTrim
        }
        return OntologicalEvidenceDescription(
            facetKey = rawTrim,
            headline = fallbackHeadline,
            subtext = fallbackSub,
            modality = snap?.source?.name ?: badge?.kind ?: "SIGNAL",
            tier = 1,
            vendor = snap?.vendor,
            ssidOrAlpha = extractedName,
            peakSignalDb = snap?.rssi,
            ontologyTags = listOfNotNull(extractedName, snap?.vendor, cleanMac.takeIf { it.isNotEmpty() }).distinct()
        )
    }

    private val WIFI_NAME_DETAIL_REGEX = Regex(
        "(?i)(?:Wi-Fi\\s+name|Nombre\\s+Wi-Fi|SSID)\\s*[:=]\\s*\"?([^\")·\\]]+?)\"?(?:\\s*(?:·|\\(|\\)|\\]|$))"
    )
    private val WIFI_NAME_QUOTED_SSID_REGEX = Regex(
        "(?i)SSID\\s+\"([^\"]+)\""
    )
    private val BARE_MAC_REGEX = Regex("(?i)^(?:[0-9A-F]{2}:){5}[0-9A-F]{2}$")
    private val HIDDEN_WIFI_SENTINELS = setOf(
        "hidden",
        "hidden / not broadcast",
        "hidden ssid",
        "<hidden>",
        "oculta",
        "oculta / sin transmision",
        "unknown",
        "none"
    )
    private val GENERIC_WIFI_ROUTER_TOKENS = setOf(
        "fleet router",
        "cradlepoint",
        "cradlepoint fleet router",
        "peplink",
        "peplink fleet router",
        "sierra wireless",
        "sierra wireless fleet router",
        "inseego",
        "digi",
        "meraki",
        "teltonika",
        "cellular",
        "in-vehicle wi-fi router",
        "router wi-fi vehicular",
        "wi-fi",
        "wifi"
    )

    private fun cleanWifiNameCandidate(raw: String?): String? {
        val trimmed = raw?.trim()?.trim('"', '\'')?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(java.util.Locale.US)
        if (lower in HIDDEN_WIFI_SENTINELS) return null
        if (lower in GENERIC_WIFI_ROUTER_TOKENS) return null
        if (BARE_MAC_REGEX.matches(trimmed)) return null
        if (lower.endsWith(" router") ||
            lower.contains("dbm") ||
            lower.contains("radios]") ||
            lower.contains("fleet router") ||
            lower.contains("sighting") ||
            lower.contains("signal") ||
            lower.contains("witness") ||
            lower.contains("transponder") ||
            lower.contains("bodycam") ||
            lower.contains("tactical radio")
        ) {
            return null
        }
        return trimmed
    }

    /**
     * Extracts the plain broadcast Wi-Fi name for a Wi-Fi router / AP entity:
     * - returns the broadcast name (e.g. `"PCSD-Vehicle"`, `"GMREPCR"`),
     * - returns `"Hidden"` (Spanish: `"Oculta"`) for Wi-Fi routers with a blank/hidden name,
     * - returns `null` for non-Wi-Fi entities (BLE bodycams, tactical radios, aircraft, drones, RF-only, TPMS-only).
     */
    fun extractPrimaryWifiName(
        threat: EvaluatedThreat,
        isSpanish: Boolean = false
    ): String? {
        if (threat.isAircraft || threat.isDrone) return null
        if (isStandaloneBluetoothTacticalRadio(threat)) return null
        return extractPrimaryWifiNameFromParts(
            evidenceRefs = threat.derivedCard?.evidenceRefs.orEmpty(),
            descriptors = threat.derivedCard?.evidenceDescriptors.orEmpty(),
            evidenceSources = threat.evidenceSources,
            hardwareIdentifier = threat.hardwareIdentifier,
            recurrenceSummary = threat.recurrenceSummary,
            isSpanish = isSpanish
        )
    }

    fun extractPrimaryWifiNameFromParts(
        evidenceRefs: List<EvidenceRefRecord>,
        descriptors: List<KokohoGraphBridge.EvidenceDescriptor> = emptyList(),
        evidenceSources: List<EvidenceBadge> = emptyList(),
        extraFacets: List<String> = emptyList(),
        hardwareIdentifier: String? = null,
        recurrenceSummary: String? = null,
        isSpanish: Boolean = false
    ): String? {
        var hasWifiRouterEvidence = false

        // 1. Canonical derivedCard evidenceRefs (`evid:wifi_fleet_router` / `ssid` slot)
        for (ref in evidenceRefs) {
            val isWifiRef = ref.refId.equals("evid:wifi_fleet_router", ignoreCase = true) ||
                ref.slots.containsKey("ssid")
            if (isWifiRef) {
                hasWifiRouterEvidence = true
                cleanWifiNameCandidate(ref.slots["ssid"])?.let { return it }
            }
        }

        // 2. Derived evidence descriptors
        for (desc in descriptors) {
            val isWifiDesc = desc.modality.equals("WIFI_FLEET_ROUTER", ignoreCase = true) ||
                desc.modality.equals("WIFI", ignoreCase = true) ||
                desc.facetKey.startsWith("hw:mac:", ignoreCase = true) ||
                desc.facetKey.startsWith("ssid:", ignoreCase = true) ||
                desc.facetKey.startsWith("wifi:ssid:", ignoreCase = true)
            if (isWifiDesc) {
                hasWifiRouterEvidence = true
                cleanWifiNameCandidate(desc.ssidOrAlpha)?.let { return it }
                WIFI_NAME_DETAIL_REGEX.find(desc.headline)?.groupValues?.getOrNull(1)?.let { cand ->
                    cleanWifiNameCandidate(cand)?.let { return it }
                }
                WIFI_NAME_QUOTED_SSID_REGEX.find(desc.headline)?.groupValues?.getOrNull(1)?.let { cand ->
                    cleanWifiNameCandidate(cand)?.let { return it }
                }
            }
        }

        // 3. Explicit `ssid:` / `wifi:ssid:` facets across evidenceSources and extraFacets
        val allFacets = evidenceSources.map { it.facetKey } + extraFacets
        for (rawFacet in allFacets) {
            val fk = rawFacet.trim()
            val fkLow = fk.lowercase(java.util.Locale.US)
            val ssidVal = when {
                fkLow.startsWith("wifi:ssid:") -> fk.substring("wifi:ssid:".length)
                fkLow.startsWith("ssid:") -> fk.substring("ssid:".length)
                else -> null
            }
            if (ssidVal != null) {
                hasWifiRouterEvidence = true
                cleanWifiNameCandidate(ssidVal)?.let { return it }
            }
        }

        // 4. Wi-Fi router badges (`WIFI_BLE_OUI`, `WIFI_AP`, or non-companion `hw:mac:*`)
        for (b in evidenceSources) {
            val kindUp = b.kind.trim().uppercase(java.util.Locale.US)
            val fkLow = b.facetKey.trim().lowercase(java.util.Locale.US)
            val isNonCompanionMac = fkLow.startsWith("hw:mac:") && !kindUp.startsWith("COMPANION_")
            val isWifiBadge = kindUp == "WIFI_BLE_OUI" || kindUp == "WIFI_AP" || isNonCompanionMac
            if (!isWifiBadge) continue
            hasWifiRouterEvidence = true

            WIFI_NAME_DETAIL_REGEX.find(b.detail)?.groupValues?.getOrNull(1)?.let { cand ->
                cleanWifiNameCandidate(cand)?.let { return it }
            }
            WIFI_NAME_QUOTED_SSID_REGEX.find(b.detail)?.groupValues?.getOrNull(1)?.let { cand ->
                cleanWifiNameCandidate(cand)?.let { return it }
            }

            if (fkLow.startsWith("hw:mac:")) {
                val rawMac = normalizeMac(b.facetKey.substring("hw:mac:".length))
                if (rawMac.length == 17) {
                    val snap = org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(rawMac)
                        ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(routerRadioGroupKey(rawMac))
                    cleanWifiNameCandidate(snap?.name)?.let { return it }
                }
            }

            val beforeParen = b.detail.substringBefore(" (").trim()
            val afterDot = beforeParen.substringAfterLast(" · ", "").trim()
            cleanWifiNameCandidate(afterDot)?.let { return it }
            if (!beforeParen.contains(" · ")) {
                cleanWifiNameCandidate(beforeParen)?.let { return it }
            }
        }

        if (!hasWifiRouterEvidence) {
            for (rawFacet in extraFacets) {
                val fkLow = rawFacet.trim().lowercase(java.util.Locale.US)
                if (fkLow.startsWith("hw:mac:")) {
                    hasWifiRouterEvidence = true
                    val rawMac = normalizeMac(rawFacet.trim().substring("hw:mac:".length))
                    if (rawMac.length == 17) {
                        val snap = org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(rawMac)
                            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.findLightByMacOrRouterGroup(routerRadioGroupKey(rawMac))
                        cleanWifiNameCandidate(snap?.name)?.let { return it }
                    }
                }
            }
        }

        if (!hasWifiRouterEvidence) return null

        if (!recurrenceSummary.isNullOrBlank()) {
            WIFI_NAME_DETAIL_REGEX.find(recurrenceSummary)?.groupValues?.getOrNull(1)?.let { cand ->
                cleanWifiNameCandidate(cand)?.let { return it }
            }
            WIFI_NAME_QUOTED_SSID_REGEX.find(recurrenceSummary)?.groupValues?.getOrNull(1)?.let { cand ->
                cleanWifiNameCandidate(cand)?.let { return it }
            }
        }
        cleanWifiNameCandidate(hardwareIdentifier)?.let { return it }

        return if (isSpanish) "Oculta" else "Hidden"
    }

    fun formatPrimaryWifiNameLabel(
        threat: EvaluatedThreat,
        isSpanish: Boolean = false
    ): String? {
        val wifiName = extractPrimaryWifiName(threat, isSpanish = isSpanish) ?: return null
        return formatWifiNameLabel(wifiName, isSpanish = isSpanish)
    }

    fun formatWifiNameLabel(
        wifiName: String,
        isSpanish: Boolean = false
    ): String = if (isSpanish) "Nombre Wi-Fi: $wifiName" else "Wi-Fi name: $wifiName"

}
