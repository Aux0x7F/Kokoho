package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.tucsoncommunity.kokoho.KokohoApp
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lock-free cached loader and single-source evaluator for `assets/kokoho_aviation_rules.json`.
 *
 * Governs:
 *  - `ice_air_policy`: dedicated federal airliners (T4) and dual-use ICE Air charter airframes
 *    (T4 on confirmed mission callsign or ICE Air hub proximity vs T3 verify charter).
 *  - `benign_commercial_and_utility`: commercial airlines, fractional jets, freight, medevac,
 *    utilities, survey, and blocked false-ISR airframes suppressed from threat/suspicious alerts.
 *  - `benign_flight_schools`: flight schools, university aviation, and UPRT/aerobatic airframes
 *    suppressed from circling/suspicious alerts.
 *  - `pmc_policy`: Private Military Contractor (DOD_PMC) operators, callsigns, and ex-military
 *    civil type codes classified as [KokohoAgency.MILITARY], gated behind Intelligence access,
 *    with circling and suspicious alerts suppressed (visual only).
 */
object KokohoAviationRules {

    private const val ASSET_PATH = "kokoho_aviation_rules.json"

    enum class VerdictKind {
        DEDICATED_FEDERAL_AIRLINER,
        ICE_AIR_CONFIRMED,
        ICE_AIR_VERIFY,
        PMC,
        BENIGN_FLIGHT_SCHOOL,
        BENIGN_COMMERCIAL_UTILITY
    }

    data class AviationPolicyDecision(
        val kind: VerdictKind,
        val agency: KokohoAgency?,
        val threatLevel: Int,
        val agencyPill: String? = null,
        val labelPrefix: String? = null,
        val carrier: String? = null,
        val requiresIntelligence: Boolean = false,
        val suppressCirclingAndSuspicious: Boolean = false
    ) {
        val isBenign: Boolean
            get() = kind == VerdictKind.BENIGN_FLIGHT_SCHOOL || kind == VerdictKind.BENIGN_COMMERCIAL_UTILITY

        val isPmc: Boolean
            get() = kind == VerdictKind.PMC

        fun formattedLabel(): String? {
            val prefix = labelPrefix?.takeIf { it.isNotBlank() } ?: return null
            val c = carrier?.takeIf { it.isNotBlank() }
            return if (c != null) "$prefix ($c)" else prefix
        }
    }

    data class PmcPolicy(
        val category: String,
        val agencyPill: String,
        val displayPrefix: String,
        val requiresIntelligence: Boolean,
        val suppressCirclingAndSuspicious: Boolean,
        val operatorKeywords: List<String>,
        val callsignPrefixes: List<String>,
        val exMilitaryCivilTypeCodes: Set<String>
    )

    data class BenignFlightSchoolsPolicy(
        val suppressCirclingAndSuspicious: Boolean,
        val operatorKeywords: List<String>,
        val aerobaticTypeCodes: Set<String>
    )

    data class BenignCommercialPolicy(
        val operatorKeywords: List<String>,
        val callsignPrefixes: List<String>,
        val blockedFalseIsrTails: Set<String>,
        val blockedFalseIsrHexes: Set<String>
    )

    data class DedicatedFederalAirliner(
        val icaoHex: String,
        val tail: String,
        val category: String,
        val threatLevel: Int,
        val labelPrefix: String
    )

    data class DualUseCharterOperator(
        val keyword: String,
        val carrier: String
    )

    data class DualUseCharterTail(
        val icaoHex: String,
        val tail: String,
        val carrier: String
    )

    data class IceAirHub(
        val icao: String,
        val name: String,
        val lat: Double,
        val lon: Double,
        val radiusKm: Double
    )

    data class IceAirPolicy(
        val dedicatedByHex: Map<String, DedicatedFederalAirliner>,
        val dedicatedByTail: Map<String, DedicatedFederalAirliner>,
        val dualUseOperators: List<DualUseCharterOperator>,
        val dualUseByHex: Map<String, DualUseCharterTail>,
        val dualUseByTail: Map<String, DualUseCharterTail>,
        val confirmedMissionCallsignPrefixes: List<String>,
        val confirmedLabelPrefix: String,
        val dualUseVerifyLabelPrefix: String,
        val iceAirHubs: List<IceAirHub>
    )

    data class Policy(
        val schemaVersion: String,
        val pmc: PmcPolicy,
        val benignFlightSchools: BenignFlightSchoolsPolicy,
        val benignCommercial: BenignCommercialPolicy,
        val iceAir: IceAirPolicy
    )

    @Volatile
    private var cachedPolicy: Policy? = null

    private val EXPLICIT_LE_OR_DHS_GUARD_REGEX = Regex(
        "\\b(POLICE|SHERIFF|PCSD|PCSO|MCSO|TPD|AZDPS|CUSTOMS|BORDER PATROL|HOMELAND|CBP|HSI|AMO|FBI|DEA|USMS|MARSHALS|ATF|HIGHWAY PATROL|STATE POLICE)\\b"
    )

    private val NON_ALNUM_REGEX = Regex("[^A-Z0-9]+")

    fun ensureLoaded(context: Context): Policy {
        cachedPolicy?.let { return it }
        val app = context.applicationContext ?: context
        val loaded = runCatching {
            app.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { parsePolicyJson(it.readText()) }
        }.getOrNull() ?: DEFAULT_POLICY
        cachedPolicy = loaded
        return loaded
    }

    fun current(): Policy {
        cachedPolicy?.let { return it }
        val app = KokohoApp.appContext
        if (app != null) {
            return ensureLoaded(app)
        }
        return DEFAULT_POLICY
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        cachedPolicy = null
    }

    fun isPmc(
        owner: String? = null,
        registration: String? = null,
        callsign: String? = null,
        type: String? = null,
        hex: String? = null,
        label: String? = null
    ): Boolean {
        val lblUp = label?.trim()?.uppercase(Locale.US).orEmpty()
        if (lblUp.contains("PRIVATE MILITARY CONTRACTOR") || lblUp.contains("DOD_PMC")) return true
        return evaluate(
            hex = hex,
            registration = registration,
            callsign = callsign,
            owner = owner,
            type = type,
            label = label
        )?.isPmc == true
    }

    fun isBenign(
        hex: String? = null,
        registration: String? = null,
        callsign: String? = null,
        owner: String? = null,
        type: String? = null,
        label: String? = null
    ): Boolean = evaluate(
        hex = hex,
        registration = registration,
        callsign = callsign,
        owner = owner,
        type = type,
        label = label
    )?.isBenign == true

    fun evaluate(
        hex: String? = null,
        registration: String? = null,
        callsign: String? = null,
        owner: String? = null,
        type: String? = null,
        label: String? = null,
        lat: Double? = null,
        lon: Double? = null
    ): AviationPolicyDecision? {
        val policy = current()
        val hexNorm = hex?.trim()?.removePrefix("~")?.uppercase(Locale.US).orEmpty()
        val tailNorm = registration?.trim()?.uppercase(Locale.US)?.filter { it.isLetterOrDigit() }.orEmpty()
        val csNorm = callsign?.trim()?.uppercase(Locale.US)?.filter { it.isLetterOrDigit() }.orEmpty()
        val ownerUp = owner?.trim()?.uppercase(Locale.US).orEmpty()
        val labelUp = label?.trim()?.uppercase(Locale.US).orEmpty()
        val haystack = when {
            ownerUp.isNotEmpty() && labelUp.isNotEmpty() -> "$ownerUp $labelUp"
            ownerUp.isNotEmpty() -> ownerUp
            else -> labelUp
        }
        val typeTokens = extractTypeTokens(type)

        // 1. Dedicated federal detainee / government airliners (T4)
        val dedicated = (hexNorm.takeIf { it.isNotEmpty() }?.let { policy.iceAir.dedicatedByHex[it] })
            ?: (tailNorm.takeIf { it.isNotEmpty() }?.let { policy.iceAir.dedicatedByTail[it] })
        if (dedicated != null) {
            return AviationPolicyDecision(
                kind = VerdictKind.DEDICATED_FEDERAL_AIRLINER,
                agency = KokohoAgency.fromCode(dedicated.category) ?: KokohoAgency.DHS_ICE,
                threatLevel = dedicated.threatLevel.coerceIn(2, 5),
                labelPrefix = dedicated.labelPrefix
            )
        }

        // 2. Dual-use ICE Air charter fleet (T4 on confirmed mission callsign/hub vs T3 verify charter)
        val dualUseCarrier = resolveDualUseCharterCarrier(policy.iceAir, hexNorm, tailNorm, haystack)
        if (dualUseCarrier != null) {
            val confirmedByCallsign = csNorm.isNotEmpty() &&
                policy.iceAir.confirmedMissionCallsignPrefixes.any { csNorm.startsWith(it) }
            val confirmedByHub = lat != null && lon != null && lat.isFinite() && lon.isFinite() &&
                policy.iceAir.iceAirHubs.any { hub ->
                    haversineMeters(lat, lon, hub.lat, hub.lon) <= hub.radiusKm * 1000.0
                }
            val confirmed = confirmedByCallsign || confirmedByHub
            return AviationPolicyDecision(
                kind = if (confirmed) VerdictKind.ICE_AIR_CONFIRMED else VerdictKind.ICE_AIR_VERIFY,
                agency = KokohoAgency.DHS_ICE,
                threatLevel = if (confirmed) CautionPolicy.THREAT_HIGH else CautionPolicy.THREAT_MEDIUM,
                labelPrefix = if (confirmed) policy.iceAir.confirmedLabelPrefix else policy.iceAir.dualUseVerifyLabelPrefix,
                carrier = dualUseCarrier
            )
        }

        // 3. Explicit blocked false-ISR airframes (always benign)
        if ((hexNorm.isNotEmpty() && hexNorm in policy.benignCommercial.blockedFalseIsrHexes) ||
            (tailNorm.isNotEmpty() && tailNorm in policy.benignCommercial.blockedFalseIsrTails)
        ) {
            return AviationPolicyDecision(
                kind = VerdictKind.BENIGN_COMMERCIAL_UTILITY,
                agency = null,
                threatLevel = CautionPolicy.THREAT_LOW,
                suppressCirclingAndSuspicious = true
            )
        }

        val hasExplicitLeOrDhs = haystack.isNotEmpty() && EXPLICIT_LE_OR_DHS_GUARD_REGEX.containsMatchIn(haystack)

        // 4. Benign commercial, fractional, freight, medevac, utility, and survey operators
        if (!hasExplicitLeOrDhs) {
            val benignCallsign = csNorm.isNotEmpty() &&
                policy.benignCommercial.callsignPrefixes.any { csNorm.startsWith(it) }
            val benignOwner = haystack.isNotEmpty() &&
                policy.benignCommercial.operatorKeywords.any { haystack.contains(it) }
            if (benignCallsign || benignOwner) {
                return AviationPolicyDecision(
                    kind = VerdictKind.BENIGN_COMMERCIAL_UTILITY,
                    agency = null,
                    threatLevel = CautionPolicy.THREAT_LOW,
                    suppressCirclingAndSuspicious = true
                )
            }
        }

        // 5. Benign flight schools, university aviation, UPRT, and sport aerobatic airframes
        if (!hasExplicitLeOrDhs) {
            val schoolOwner = haystack.isNotEmpty() &&
                policy.benignFlightSchools.operatorKeywords.any { haystack.contains(it) }
            val aerobaticType = typeTokens.isNotEmpty() &&
                typeTokens.any { it in policy.benignFlightSchools.aerobaticTypeCodes }
            if (schoolOwner || aerobaticType) {
                return AviationPolicyDecision(
                    kind = VerdictKind.BENIGN_FLIGHT_SCHOOL,
                    agency = null,
                    threatLevel = CautionPolicy.THREAT_LOW,
                    suppressCirclingAndSuspicious = policy.benignFlightSchools.suppressCirclingAndSuspicious
                )
            }
        }

        // 6. Private Military Contractors (DOD_PMC -> MILITARY, Intelligence-gated, circling/sus suppressed)
        val pmcOwner = haystack.isNotEmpty() &&
            policy.pmc.operatorKeywords.any { haystack.contains(it) }
        val pmcCallsign = csNorm.isNotEmpty() &&
            policy.pmc.callsignPrefixes.any { csNorm.startsWith(it) }
        val pmcType = typeTokens.isNotEmpty() &&
            typeTokens.any { it in policy.pmc.exMilitaryCivilTypeCodes }
        if (pmcOwner || pmcCallsign || pmcType) {
            return AviationPolicyDecision(
                kind = VerdictKind.PMC,
                agency = KokohoAgency.fromCode(policy.pmc.category) ?: KokohoAgency.MILITARY,
                threatLevel = CautionPolicy.THREAT_LOW,
                agencyPill = policy.pmc.agencyPill,
                labelPrefix = policy.pmc.displayPrefix,
                requiresIntelligence = policy.pmc.requiresIntelligence,
                suppressCirclingAndSuspicious = policy.pmc.suppressCirclingAndSuspicious
            )
        }

        return null
    }

    private fun resolveDualUseCharterCarrier(
        iceAir: IceAirPolicy,
        hexNorm: String,
        tailNorm: String,
        haystack: String
    ): String? {
        if (hexNorm.isNotEmpty()) {
            iceAir.dualUseByHex[hexNorm]?.let { return it.carrier }
        }
        if (tailNorm.isNotEmpty()) {
            iceAir.dualUseByTail[tailNorm]?.let { return it.carrier }
        }
        if (haystack.isNotEmpty()) {
            iceAir.dualUseOperators.firstOrNull { haystack.contains(it.keyword) }?.let { return it.carrier }
        }
        return null
    }

    private fun extractTypeTokens(type: String?): Set<String> {
        val raw = type?.trim()?.uppercase(Locale.US).orEmpty()
        if (raw.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>(4)
        out += raw
        for (tok in NON_ALNUM_REGEX.split(raw)) {
            if (tok.isNotEmpty()) out += tok
        }
        return out
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        return 2.0 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    internal fun parsePolicyJson(jsonText: String): Policy {
        val root = JSONObject(jsonText)
        val schemaVersion = root.optString("schema_version", "1.0.0")

        val pmcObj = root.optJSONObject("pmc_policy") ?: JSONObject()
        val pmc = PmcPolicy(
            category = pmcObj.optString("category", "MILITARY").uppercase(Locale.US),
            agencyPill = pmcObj.optString("agency_pill", "DOD_PMC").uppercase(Locale.US),
            displayPrefix = pmcObj.optString("display_prefix", "Private Military Contractor"),
            requiresIntelligence = pmcObj.optBoolean("requires_intelligence", true),
            suppressCirclingAndSuspicious = pmcObj.optBoolean("suppress_circling_and_suspicious", true),
            operatorKeywords = readUpperList(pmcObj.optJSONArray("operator_keywords")),
            callsignPrefixes = readUpperList(pmcObj.optJSONArray("callsign_prefixes")),
            exMilitaryCivilTypeCodes = readUpperList(pmcObj.optJSONArray("ex_military_civil_type_codes")).toSet()
        )

        val schoolObj = root.optJSONObject("benign_flight_schools") ?: JSONObject()
        val benignFlightSchools = BenignFlightSchoolsPolicy(
            suppressCirclingAndSuspicious = schoolObj.optBoolean("suppress_circling_and_suspicious", true),
            operatorKeywords = readUpperList(schoolObj.optJSONArray("operator_keywords")),
            aerobaticTypeCodes = readUpperList(schoolObj.optJSONArray("aerobatic_type_codes")).toSet()
        )

        val commObj = root.optJSONObject("benign_commercial_and_utility") ?: JSONObject()
        val benignCommercial = BenignCommercialPolicy(
            operatorKeywords = readUpperList(commObj.optJSONArray("operator_keywords")),
            callsignPrefixes = readUpperList(commObj.optJSONArray("callsign_prefixes")),
            blockedFalseIsrTails = readUpperList(commObj.optJSONArray("blocked_false_isr_tails")).toSet(),
            blockedFalseIsrHexes = readUpperList(commObj.optJSONArray("blocked_false_isr_hexes")).toSet()
        )

        val iceObj = root.optJSONObject("ice_air_policy") ?: JSONObject()
        val dedicatedByHex = LinkedHashMap<String, DedicatedFederalAirliner>()
        val dedicatedByTail = LinkedHashMap<String, DedicatedFederalAirliner>()
        val dedArr = iceObj.optJSONArray("dedicated_federal_airliners")
        if (dedArr != null) {
            for (i in 0 until dedArr.length()) {
                val o = dedArr.optJSONObject(i) ?: continue
                val hex = o.optString("icao_hex", "").trim().uppercase(Locale.US)
                val tail = o.optString("tail", "").trim().uppercase(Locale.US)
                val entry = DedicatedFederalAirliner(
                    icaoHex = hex,
                    tail = tail,
                    category = o.optString("category", "DHS_ICE").trim().uppercase(Locale.US),
                    threatLevel = o.optInt("threat_level", CautionPolicy.THREAT_HIGH),
                    labelPrefix = o.optString("label_prefix", "ICE Air Operations (DHS Dedicated)").trim()
                )
                if (hex.isNotEmpty()) dedicatedByHex[hex] = entry
                if (tail.isNotEmpty()) dedicatedByTail[tail] = entry
            }
        }

        val dualOps = ArrayList<DualUseCharterOperator>()
        val opsArr = iceObj.optJSONArray("dual_use_charter_operators")
        if (opsArr != null) {
            for (i in 0 until opsArr.length()) {
                val o = opsArr.optJSONObject(i) ?: continue
                val kw = o.optString("keyword", "").trim().uppercase(Locale.US)
                val carrier = o.optString("carrier", "").trim()
                if (kw.isNotEmpty() && carrier.isNotEmpty()) {
                    dualOps += DualUseCharterOperator(kw, carrier)
                }
            }
        }

        val dualByHex = LinkedHashMap<String, DualUseCharterTail>()
        val dualByTail = LinkedHashMap<String, DualUseCharterTail>()
        val tailsArr = iceObj.optJSONArray("dual_use_charter_tails")
        if (tailsArr != null) {
            for (i in 0 until tailsArr.length()) {
                val o = tailsArr.optJSONObject(i) ?: continue
                val hex = o.optString("icao_hex", "").trim().uppercase(Locale.US)
                val tail = o.optString("tail", "").trim().uppercase(Locale.US)
                val carrier = o.optString("carrier", "").trim()
                val entry = DualUseCharterTail(hex, tail, carrier)
                if (hex.isNotEmpty()) dualByHex[hex] = entry
                if (tail.isNotEmpty()) dualByTail[tail] = entry
            }
        }

        val hubs = ArrayList<IceAirHub>()
        val hubsArr = iceObj.optJSONArray("ice_air_hubs")
        if (hubsArr != null) {
            for (i in 0 until hubsArr.length()) {
                val o = hubsArr.optJSONObject(i) ?: continue
                val lat = o.optDouble("lat", Double.NaN)
                val lon = o.optDouble("lon", Double.NaN)
                if (!lat.isFinite() || !lon.isFinite()) continue
                hubs += IceAirHub(
                    icao = o.optString("icao", "").trim().uppercase(Locale.US),
                    name = o.optString("name", "").trim(),
                    lat = lat,
                    lon = lon,
                    radiusKm = o.optDouble("radius_km", 9.0).coerceAtLeast(1.0)
                )
            }
        }

        val iceAir = IceAirPolicy(
            dedicatedByHex = dedicatedByHex,
            dedicatedByTail = dedicatedByTail,
            dualUseOperators = dualOps,
            dualUseByHex = dualByHex,
            dualUseByTail = dualByTail,
            confirmedMissionCallsignPrefixes = readUpperList(iceObj.optJSONArray("confirmed_mission_callsign_prefixes")),
            confirmedLabelPrefix = iceObj.optString("confirmed_label_prefix", "ICE Air Charter - Confirmed Mission"),
            dualUseVerifyLabelPrefix = iceObj.optString("dual_use_verify_label_prefix", "ICE Air Contract Fleet - Verify Charter"),
            iceAirHubs = hubs
        )

        return Policy(
            schemaVersion = schemaVersion,
            pmc = pmc,
            benignFlightSchools = benignFlightSchools,
            benignCommercial = benignCommercial,
            iceAir = iceAir
        )
    }

    private fun readUpperList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim().uppercase(Locale.US)
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    /** Safe in-memory fallback defaults matching `assets/kokoho_aviation_rules.json` for unit tests before assets load. */
    private val DEFAULT_POLICY: Policy by lazy {
        val dedicated = listOf(
            DedicatedFederalAirliner("A5D937", "N476US", "DHS_ICE", 4, "ICE Air Operations (DHS Dedicated)"),
            DedicatedFederalAirliner("A5E0A5", "N478US", "DHS_ICE", 4, "ICE Air Operations (DHS Dedicated)"),
            DedicatedFederalAirliner("A9E8C3", "N738A", "USMS", 4, "U.S. Marshals JPATS (Detainee Transport)"),
            DedicatedFederalAirliner("A04ECF", "N119NA", "FBI", 4, "FBI Aviation (JENA)")
        )
        val dualTails = listOf(
            DualUseCharterTail("A83F98", "N630VA", "GlobalX"),
            DualUseCharterTail("A2D25E", "N281GX", "GlobalX"),
            DualUseCharterTail("A835D1", "N628VA", "GlobalX"),
            DualUseCharterTail("A86E85", "N642VA", "GlobalX"),
            DualUseCharterTail("A2D615", "N282GX", "GlobalX"),
            DualUseCharterTail("AB7437", "N837VA", "GlobalX"),
            DualUseCharterTail("A2C129", "N277GX", "GlobalX"),
            DualUseCharterTail("A2F016", "N289GX", "GlobalX"),
            DualUseCharterTail("A2BD72", "N276GX", "GlobalX"),
            DualUseCharterTail("A82A75", "N625SW", "Eastern Air Express"),
            DualUseCharterTail("ACB2BA", "N917XA", "Eastern Air Express"),
            DualUseCharterTail("A1F3AA", "N225AX", "Omni Air")
        )
        Policy(
            schemaVersion = "1.0.0",
            pmc = PmcPolicy(
                category = "MILITARY",
                agencyPill = "DOD_PMC",
                displayPrefix = "Private Military Contractor",
                requiresIntelligence = true,
                suppressCirclingAndSuspicious = true,
                operatorKeywords = listOf(
                    "PRIVATE MILITARY CONTRACTOR", "TOP ACES", "AIRBORNE TACTICAL ADVANTAGE",
                    "DRAKEN INTERNATIONAL", "TACTICAL AIR SUPPORT", "BLUE AIR TRAINING",
                    "METREA", "META AEROSPACE", "OMEGA AIR", "OMEGA AERIAL REFUELING",
                    "AIR USA", "RAVN AERO", "DISCOVERY AIR DEFENCE", "RAYTHEON",
                    "NORTHROP GRUMMAN", "GENERAL ATOMICS", "PERATON", "L3HARRIS",
                    "L3 TECHNOLOGIES", "SIERRA NEVADA CORP", "AMENTUM", "PAE AVIATION",
                    "LEIDOS", "LOCKHEED MARTIN", "BOEING DEFENSE", "ANDURIL INDUSTRIES",
                    "TENAX AEROSPACE"
                ),
                callsignPrefixes = listOf("ATAC", "DRKN", "TOPA", "TOPAZ", "TACT", "OMGA", "META", "METR", "SWB"),
                exMilitaryCivilTypeCodes = setOf(
                    "MRF1", "MK58", "KFIR", "L159", "L39", "L59", "F5", "F16",
                    "A4", "ALPH", "K35R", "AS32", "AS332", "Q9", "MQ9"
                )
            ),
            benignFlightSchools = BenignFlightSchoolsPolicy(
                suppressCirclingAndSuspicious = true,
                operatorKeywords = listOf(
                    "CAE PHOENIX", "CAE OXFORD", "CAE AVIATION", "OXFORD AVIATION ACADEMY",
                    "AEROGUARD", "TRANSPAC AVIATION", "UNITED AVIATE", "LUFTHANSA AVIATION TRAINING",
                    "AIRLINE TRAINING CENTER ARIZONA", "UND AEROSPACE", "UNIVERSITY OF NORTH DAKOTA",
                    "ATP FLIGHT", "ATP USA", "EMBRY-RIDDLE", "EMBRY RIDDLE", "SIERRA CHARLIE",
                    "SOUTHWEST FLIGHT CENTER", "WESTWIND SCHOOL OF AERONAUTICS", "CHANDLER AIR SERVICE",
                    "CLASSIC AIR AVIATION", "LEOPARD AVIATION", "FLY GOODYEAR", "LUX AIR",
                    "QUANTUM HELICOPTERS", "GUIDANCE AVIATION", "ALBA AVIATION", "ALBA LEASING",
                    "FRESH AIRCRAFT", "ANGEL AVIATION", "DOUBLE EAGLE AVIATION", "TUCSON AEROSERVICE",
                    "PIMA AVIATION", "PIMA COMMUNITY COLLEGE", "SONORAN WINGS",
                    "AVIATION PERFORMANCE SOLUTIONS", "APS ASSET MANAGEMENT",
                    "FIGHTER COMBAT INTERNATIONAL", "FIGHTER COMBAT", "ARIZONA STATE UNIVERSITY",
                    "ASU POLYTECHNIC", "COCHISE COLLEGE", "SAWYER AVIATION",
                    "SCOTTSDALE EXECUTIVE FLIGHT", "RED ROCK FLIGHT", "DEER VALLEY FLIGHT",
                    "FALCON EXECUTIVE AVIATION", "PHOENIX EAST AVIATION", "WINGS OVER THE ROCKIES",
                    "TECNAM US", "505 SALES & LEASING", "RYANS ROTORS", "JETS TO HELIS",
                    "L&M STEARMAN", "AEROPSRING LEASING", "D M S LEASING", "BB AVIATION",
                    "TJ AVIATION", "OAX AIRBORNE", "RANGER RICK AVIATION", "DARK SKY ENTERPRISES"
                ),
                aerobaticTypeCodes = setOf(
                    "E300", "EXNG", "EA30", "AKRO", "GB1", "BL8", "RV4", "RV6", "RV7", "RV8",
                    "CJ6", "T6", "LACO", "ST75", "S211", "SF26", "PTS1", "PTS2", "Z50",
                    "G2T1", "TL20", "TL30", "TWEN", "SSTL", "RS21"
                )
            ),
            benignCommercial = BenignCommercialPolicy(
                operatorKeywords = listOf(
                    "NETJETS", "FLEXJET", "SAMMY FLEX", "447 LLC", "BERKSHIRE HATHAWAY",
                    "AMERIFLIGHT", "UAS TRANSERVICES", "MESA AIRLINES", "SKYWEST",
                    "SOUTHWEST AIRLINES", "AMERICAN AIRLINES", "DELTA AIR LINES", "UNITED AIRLINES",
                    "FRONTIER AIRLINES", "ALASKA AIRLINES", "SPIRIT AIRLINES", "ALLEGIANT AIR",
                    "SUN COUNTRY", "EMBRAER S.A.", "HONEYWELL AEROSPACE", "AIRBUS HELICOPTERS",
                    "EUROTEC VERTICAL FLIGHT", "AXON ENTERPRISE", "HANGAR ONE AVIONICS",
                    "DODSON INTERNATIONAL", "PERLAN AVIATION", "ROGUE AVIATION", "WIN WIN AVIATION",
                    "COFFEY FX DELIVERY", "HALES GUTTER GUYS", "MILES MEDIA", "KCSI AERIAL PATROL",
                    "CIVIL AIR SUPPORT", "MEDICAL CENTER", "FLAGSTAFF MEDICAL", "AIR METHODS",
                    "PHI AIR MEDICAL", "NATIVE AIR", "GUARDIAN AIR", "LIFENET", "MEDEVAC",
                    "JET ICU", "BANNER HEALTH", "HONORHEALTH", "SALT RIVER PROJECT",
                    "WESTERN AREA POWER", "ARIZONA PUBLIC SERVICE", "TUCSON ELECTRIC",
                    "SURVEYING AND MAPPING", "NORTH AMERICAN AERIAL SURVEYS", "AEROGRAPHICS",
                    "GEOTECH AVIATION", "PICTOMETRY", "EAGLEVIEW", "DEPT OF THE INTERIOR",
                    "BUREAU OF LAND MANAGEMENT", "FOREST SERVICE"
                ),
                callsignPrefixes = listOf(
                    "EJA", "LXJ", "BHE", "AMF", "ASH", "SKW", "SWA", "AAL", "DAL",
                    "UAL", "FFT", "ASA", "NKS", "AAY", "SCX", "UPS", "FDX"
                ),
                blockedFalseIsrTails = setOf("N267QS", "N447JW", "N744JW", "N193SU", "N277J", "N7194C", "N616DE"),
                blockedFalseIsrHexes = setOf("A29A6D", "A5657B", "AA0243", "A174F3", "A2C145", "A9A063", "A80558", "E40090")
            ),
            iceAir = IceAirPolicy(
                dedicatedByHex = dedicated.associateBy { it.icaoHex },
                dedicatedByTail = dedicated.associateBy { it.tail },
                dualUseOperators = listOf(
                    DualUseCharterOperator("GLOBAL CROSSING AIRLINES", "GlobalX"),
                    DualUseCharterOperator("GLOBALX", "GlobalX"),
                    DualUseCharterOperator("EASTERN AIR EXPRESS", "Eastern Air Express"),
                    DualUseCharterOperator("EASTERN 737 ASSET HOLDINGS", "Eastern Air Express"),
                    DualUseCharterOperator("OMNI AIR INTERNATIONAL", "Omni Air"),
                    DualUseCharterOperator("OMNI PLANES", "Omni Air"),
                    DualUseCharterOperator("WORLD ATLANTIC", "World Atlantic"),
                    DualUseCharterOperator("CARIBBEAN SUN", "World Atlantic")
                ),
                dualUseByHex = dualTails.associateBy { it.icaoHex },
                dualUseByTail = dualTails.associateBy { it.tail },
                confirmedMissionCallsignPrefixes = listOf(
                    "NASH", "RPN", "TYSON", "GXA16", "GXA46", "GXA62", "BBQ97", "BBQ98", "BBQ35"
                ),
                confirmedLabelPrefix = "ICE Air Charter - Confirmed Mission",
                dualUseVerifyLabelPrefix = "ICE Air Contract Fleet - Verify Charter",
                iceAirHubs = listOf(
                    IceAirHub("KIWA", "Phoenix-Mesa Gateway", 33.3078, -111.6555, 9.0),
                    IceAirHub("KELP", "El Paso International", 31.8072, -106.3776, 9.0),
                    IceAirHub("KAEX", "Alexandria International", 31.3274, -92.5498, 9.0),
                    IceAirHub("KBRO", "Brownsville South Padre", 25.9068, -97.4259, 9.0),
                    IceAirHub("KHRL", "Valley International Harlingen", 26.2285, -97.6544, 9.0),
                    IceAirHub("KLRD", "Laredo International", 27.5438, -99.4616, 9.0),
                    IceAirHub("KSAT", "San Antonio International", 29.5337, -98.4698, 9.0),
                    IceAirHub("KMIA", "Miami International", 25.7959, -80.2870, 9.0),
                    IceAirHub("KBFI", "Boeing Field Seattle", 47.5300, -122.3019, 9.0)
                )
            )
        )
    }
}
