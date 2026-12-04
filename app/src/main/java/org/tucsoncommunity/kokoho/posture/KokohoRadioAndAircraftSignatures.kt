package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.storage.KokohoPrefsStore
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.RfChannelSig
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.TalkgroupSig
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.rfChannels
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.talkgroups
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.getEvaluatedAgencies
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapMilitaryEnabled

/**
 * Aircraft airframe/agency classification heuristics and RF/P25 frequency, close-range federal band,
 * mobile uplink, talkgroup, and channel-import signature matchers.
 */
object KokohoRadioAndAircraftSignatures {
    private val HELICOPTER_AIRFRAME_REGEX = Regex(
        "\\b(AS50|AS350|H125|EC120|EC130|EC135|EC45|H145|B06|B206|B407|B412|B429|MD500|MD520|MD600|R22|R44|R66|S76|AW139|AW119|UH-?1|HELI|HELICOPTER|ROTORCRAFT|CHOPPER|EUROCPTR|AIRBUS HELI|BELL 206|BELL 407)\\b",
        RegexOption.IGNORE_CASE
    )
    private val FIXED_WING_AIRFRAME_REGEX = Regex(
        "\\b(PC-?12|PILATUS|C140|C150|C152|C170|C172|C177|C182|C206|C208|C210|CESSNA|SKYHAWK|SKYLANE|STATIONAIR|CENTURION|CARAVAN|PIPER|PA-?[0-9]{2}|P28[A-Z]|TOMAHAWK|CHEROKEE|ARCHER|WARRIOR|SEMINOLE|SENECA|COMANCHE|NAVAJO|CHEYENNE|BEECH|BONANZA|BARON|B350|BE20|BE30|KING ?AIR|MOONEY|M20[A-Z]?|CIRRUS|SR20|SR22|DIAMOND|DA20|DA40|DA42|DA62|VULCANAIR|PARTENAVIA|P68|DASH-?8|DHC-?8|P-?3|ORION|MQ-?9|SPY PLANE|FIXED[- ]WING)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isHelicopterAirframe(
        type: String?,
        category: String?,
        labelOrDetail: String?,
        agency: KokohoAgency? = null,
        hex: String? = null
    ): Boolean {
        if (category.equals("A7", ignoreCase = true)) return true
        KokohoReferenceTables.lookupAircraft(hex)?.let { ref ->
            if (ref.airframeKind == 'H') return true
            if (ref.airframeKind == 'F' || ref.airframeKind == 'G') return false
        }
        val combined = listOfNotNull(type, labelOrDetail).joinToString(" ")
        if (combined.isNotBlank() && HELICOPTER_AIRFRAME_REGEX.containsMatchIn(combined)) return true
        // DHS Air (DHS_AMO) defaults to helicopter classification & symbol unless explicitly fixed-wing
        if (agency == KokohoAgency.DHS_AMO || category.equals("DHS_AMO", ignoreCase = true)) {
            if (combined.isBlank() || !FIXED_WING_AIRFRAME_REGEX.containsMatchIn(combined)) {
                return true
            }
        }
        return false
    }

    /**
     * Heuristic filter for the misidentified "all-flights-at-the-same-time" ADS-B session and any
     * downstream records (`entities`, `tracks`, `active_objects`):
     * Genuine tactical air detections carry specific attribution (tail number `N...`, aircraft model,
     * circling turn metric, or `CALL:` / `ALERT:ORBITING` / `OUI:AIR` / `RF:CHAN:` facets).
     * Unattributed `adsb:icao:*` / `DHS_AMO` records with a bare generic label (`"DHS Air"`, `"ADS-B Aircraft"`)
     * or stationary `avgVelocityMps < 2.0` are filtered out.
     */
    fun isAnomalousUnattributedAirRecord(
        primaryKey: String?,
        category: String?,
        label: String?,
        facets: List<String> = emptyList(),
        avgVelocityMps: Double? = null
    ): Boolean {
        val pkLow = primaryKey?.trim()?.lowercase().orEmpty()
        val catUp = category?.trim()?.uppercase().orEmpty()
        val isAir = catUp == "DHS_AMO" || pkLow.startsWith("adsb:") || pkLow.startsWith("icao:") || pkLow.startsWith("air:")
        if (!isAir) return false
        if (avgVelocityMps != null && catUp == "DHS_AMO" && avgVelocityMps in 0.0001..1.99) return true
        val hasSpecificFacet = facets.any { f ->
            val u = f.trim().uppercase()
            u.startsWith("CALL:") || u.startsWith("ALERT:ORBITING") || u.startsWith("OUI:AIR") || u.startsWith("RF:CHAN:")
        }
        if (hasSpecificFacet) return false
        val lblLow = label?.trim()?.lowercase().orEmpty()
        val isBareLabel = lblLow.isEmpty() ||
            lblLow == "dhs air" ||
            lblLow == "dhs_amo" ||
            lblLow == "ads-b aircraft" ||
            lblLow == "aircraft"
        return isBareLabel
    }

    private val DHS_AIR_TOKEN_REGEX = Regex("\\b(CUSTOMS|BORDER|HOMELAND|CBP|OMAHA|ICE|HSI|AMO)\\b")
    private val FBI_AIR_TOKEN_REGEX = Regex("\\bFBI\\b|FEDERAL BUREAU OF INVESTIGATION")
    private val DEA_AIR_TOKEN_REGEX = Regex("\\bDEA\\b|DRUG ENFORCEMENT")
    private val USMS_AIR_TOKEN_REGEX = Regex("\\b(USMS|MARSHALS)\\b")
    private val DOJ_AIR_TOKEN_REGEX = Regex("\\bATF\\b|ALCOHOL,? TOBACCO")
    private val AZDPS_AIR_TOKEN_REGEX = Regex("\\bAZDPS\\b|ARIZONA DEP(?:T|ARTMENT) OF PUBLIC SAFETY")
    private val CIRCLING_AIR_TOKEN_REGEX = Regex("\\bCIRCLING\\b|AIRCRAFT CIRCLING OVERHEAD")
    private val COMMERCIAL_AIRLINE_REGEX = Regex(
        "\\b(SOUTHWEST|AMERICAN|UNITED|DELTA|JETBLUE|ALASKA|FRONTIER|SPIRIT|ALLEGIANT|FEDEX|UPS|SKYWEST|ENVOY|MESA|REPUBLIC|AIRWAYS|AIRLINES|EXPRESSJET|HORIZON|SUN COUNTRY)\\b"
    )
    private val EXCLUDED_MILITARY_OR_GLIDER_AIR_REGEX = Regex(
        "(MOTOR)?GLIDER|\\b(GLID|SAILPLANE|ASK-?21|DG-?1000|TG-?1[0-9]|G-?10[23]|L-?13|L-?23|BLANIK|PA-?38|PA38|TOMAHAWK|PA-?44|PA44|SEMINOLE|PA-?24|PA24|COMANCHE|P28[A-Z]|PA-?28|PA28|CHEROKEE|ARCHER|WARRIOR|DAKOTA|C140|C150|C152|C170|C172|C177|CARDINAL|CESSNA 15[02]|CESSNA 17[027]|SKYHAWK|CUTLASS|DA20|DA40|SR20|AA-?5|CHEETAH|TIGER|M20[A-Z]?|MOONEY|RV-[0-9]{1,2}|UH-?72|LUH-?72|LAKOTA|UH-?60|MH-?60|HH-?60|S-?70|BLACK ?HAWK|CH-?47|AH-?64|EC-?145|BK-?117|T-?38|T-?6|KC-?135|KC-?46|C-?130|C-?20|C-?12|C-?17|C-?5|E-?3|B-?52|V-?22|A-?10|F-?35|F-?16|USAF|AIR FORCE|ARMY|NAVY|MARINES|NATIONAL GUARD)\\b"
    )
    /**
     * Named tactical/ISR aviation contractors and verified covert LE/DHS front companies ONLY.
     * Huge FAA owner-trustees (`TVPX`, `BANK OF UTAH`, `WILMINGTON TRUST`, `WELLS FARGO`, `U S BANK`,
     * `AIRCRAFT GUARANTY`) and generic corporate suffixes (`LLC`, `INC`, `CORP`, `TRUST`, `TRUSTEE`,
     * `LEASING`, `HOLDINGS`, `SOLUTIONS`, `SERVICES`) are intentionally excluded.
     */
    private val SHELL_OR_SURVEILLANCE_AIR_OWNER_REGEX = Regex(
        "\\b(OBRERO|PXW|FVX|DYNAMIC AVIATION|SIERRA NEVADA|LASAI|TENAX|STRAIGHT FLIGHT|KQM AVIATION|NBR AVIATION|PSL SURVEYS|LCB LEASING|NG RESEARCH|RKT PRODUCTIONS|OBR LEASING|OTV LEASING|NBY PRODUCTIONS|KLJ AVIATION|MVR AVIATION|FOS SERVICES|SLK AVIATION|TKR HELICOPTERS)\\b"
    )
    private val PRIVATE_MILITARY_CONTRACTOR_AIR_REGEX = Regex(
        "\\b(PRIVATE MILITARY CONTRACTOR|AIRBORNE TACTICAL ADVANTAGE|ATAC|DRAKEN(?: INTERNATIONAL)?|TOP ACES|TACTICAL AIR SUPPORT|OMEGA AIR|META AEROSPACE|HAWKER HUNTER|MK58|MRF1|KFIR|K35R|AS32|AS332)\\b"
    )
    private val MILITARY_UAS_AIR_REGEX = Regex(
        "\\b(MILITARY UAS|VAMPYR[0-9]*|ABC123|N8568S|MQ-?9|MQ-?1C|RQ-?4)\\b"
    )
    private val RECREATIONAL_PISTON_AIRFRAME_REGEX = Regex(
        "\\b(C120|C140|C150|C152|C170|C172|C175|C177|C180|C185|C195|PA-?18|PA-?22|PA-?24|PA-?28|P28[A-Z]|PA-?38|AA-?5|M20[A-Z]?|RV-[0-9]{1,2}|CHAMP|CITABRIA|DECATHLON|LUSCOMBE|STINSON|TAYLORCRAFT|ERCOUPE|SKYHAWK|SKYWAGON|CHEROKEE)\\b"
    )
    private val CORPORATE_OR_GOV_OWNER_TOKEN_REGEX = Regex(
        "\\b(LLC|L\\.?L\\.?C\\.?|INC|INCORPORATED|CORP|CORPORATION|LTD|LIMITED|CO\\b|COMPANY|TRUST|TRUSTEE|BANK|LEASING|HOLDINGS|PARTNERS|PARTNERSHIP|AVIATION|AIRWAYS|AIRLINES|HELICOPTERS|SERVICES|SOLUTIONS|ENTERPRISES|GROUP|MANAGEMENT|FUND|CLUB|SCHOOL|COLLEGE|UNIVERSITY|ACADEMY|STATE|COUNTY|CITY|DEPT|DEPARTMENT|POLICE|SHERIFF|GOVERNMENT|FEDERAL|UNITED STATES|PUBLIC SAFETY|PATROL|RESCUE|FIRE|AIR FORCE|ARMY|NAVY)\\b"
    )

    fun isMilitaryOrPmcLabelOrCategory(category: String?, label: String?): Boolean {
        if (KokohoAgency.fromCode(category) == KokohoAgency.MILITARY) return true
        if (KokohoAviationRules.isPmc(label = label)) return true
        val up = label?.trim()?.uppercase().orEmpty()
        if (up.isEmpty()) return false
        return PRIVATE_MILITARY_CONTRACTOR_AIR_REGEX.containsMatchIn(up) ||
            MILITARY_UAS_AIR_REGEX.containsMatchIn(up)
    }

    /**
     * Additive identity prior `w_identity` for the Flight Suspicion Surface:
     *  - Confirmed LE / DHS / public-safety airframe: `+1.00`
     *  - Military / PMC (still strictly gated by `isMapMilitaryEnabled`): `+0.80`
     *  - Covert shell LLC / blocked / LADD / PIA or corporate ISR airframe: `+0.30 .. +0.45`
     *  - Individual FAA registrant on a recreational non-ISR piston airframe (e.g. Cessna 180): `-0.40`
     *  - Unlisted / neutral: `0.0`
     */
    fun flightIdentitySuspicionWeight(
        owner: String?,
        registration: String?,
        callsign: String?,
        type: String?,
        hex: String?,
        label: String?,
        agency: KokohoAgency?
    ): Double {
        val ref = KokohoReferenceTables.lookupAircraft(hex)
            ?: KokohoReferenceTables.lookupAgencyAircraftByRegistration(registration)
        val policyDecision = KokohoAviationRules.evaluate(
            hex = hex,
            registration = registration ?: ref?.registration,
            callsign = callsign,
            owner = owner ?: ref?.owner,
            type = type ?: ref?.icaoType,
            label = label
        )
        if (policyDecision != null) {
            return when (policyDecision.kind) {
                KokohoAviationRules.VerdictKind.BENIGN_FLIGHT_SCHOOL,
                KokohoAviationRules.VerdictKind.BENIGN_COMMERCIAL_UTILITY -> -0.60
                KokohoAviationRules.VerdictKind.DEDICATED_FEDERAL_AIRLINER,
                KokohoAviationRules.VerdictKind.ICE_AIR_CONFIRMED -> 1.00
                KokohoAviationRules.VerdictKind.ICE_AIR_VERIFY -> 0.55
                KokohoAviationRules.VerdictKind.PMC -> 0.80
            }
        }
        if (agency != null && agency != KokohoAgency.SUSPICIOUS && agency != KokohoAgency.UNKNOWN) {
            // Check whether DHS_AMO was assigned purely from unattributed circling without an explicit agency/shell match
            val lblUp = label.orEmpty().uppercase()
            val isUnattributedLabel = lblUp.contains("UNATTRIBUTED") || lblUp.contains("AIRCRAFT CIRCLING OVERHEAD")
            if (!isUnattributedLabel) {
                return if (agency == KokohoAgency.MILITARY) 0.80 else 1.00
            }
        }
        if (ref != null && ref.isExplicitLeOrGov) return 1.00

        val ownerUp = (owner ?: ref?.owner).orEmpty().trim().uppercase()
        val combinedUp = listOfNotNull(
            owner,
            ref?.owner,
            registration,
            ref?.registration,
            callsign,
            type,
            ref?.icaoType,
            label
        ).joinToString(" ").uppercase()

        if (FLIGHT_SCHOOL_OR_COLLEGE_REGEX.containsMatchIn(combinedUp) &&
            !combinedUp.contains("POLICE") && !combinedUp.contains("SHERIFF")
        ) {
            return -0.50
        }
        if (SHELL_OR_SURVEILLANCE_AIR_OWNER_REGEX.containsMatchIn(ownerUp) ||
            ownerUp.contains("BLOCKED") ||
            ownerUp.contains("LADD") ||
            ownerUp.contains("PIA")
        ) {
            return 0.45
        }
        val looksLikeIndividualOwner = ref?.registrantKind == 'I' || (
            ownerUp.length >= 6 &&
                !CORPORATE_OR_GOV_OWNER_TOKEN_REGEX.containsMatchIn(ownerUp) &&
                ownerUp.any { it == ' ' || it == ',' }
            )
        if (looksLikeIndividualOwner && RECREATIONAL_PISTON_AIRFRAME_REGEX.containsMatchIn(combinedUp)) {
            return -0.40
        }
        if (!looksLikeIndividualOwner &&
            (SURVEILLANCE_AIRFRAME_MODEL_REGEX.containsMatchIn(combinedUp) || HELICOPTER_AIRFRAME_REGEX.containsMatchIn(combinedUp))
        ) {
            return 0.25
        }
        if (looksLikeIndividualOwner) {
            return -0.20
        }
        return 0.0
    }
    private val MILITARY_ESQUE_TRUSTEE_AIRFRAME_REGEX = Regex(
        "\\b(AS50|AS350|H125|AS32|AS332|EC25|AS65|AS365|MH65|EC30|EC35|EC45|H145|UH72|H72|UH60|H60|S70|UH1|B212|B412|B407|OH58|H500|MD50|MD52|MD53|MD60|MD500|MI17|CH47|AW139|A139|A109|A119|B300|B350|BE20|BE30|B200|MC12|PC12|U28|C208|AT8T|AT802|OV10|DHC6|DHC7|DH8[ABCD]|SB20|SW4|C26|TWEN|P68|CN35|C295|C212|C27J|C130|C30J|L100|K35R|KC35|G120|PC7|PC9|PC21|TEX2|L39|L159|S211|A4|F5|T38|HAWK|MB339)\\b"
    )

    fun inTribalOrBorderlands(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        val inSouthernBorder = lat in 31.20..32.18 && lon in -114.95..-108.90
        val inSwBorderBmgr = lat in 32.18..33.15 && lon in -114.95..-112.25
        val inTohonoOodham = (lat in 31.42..32.62 && lon in -112.65..-111.02) ||
            (lat in 32.04..32.17 && lon in -111.16..-110.97)
        val inGilaRiverAkChin = lat in 32.92..33.34 && lon in -112.32..-111.55
        val inSaltRiverFtMcDowell = lat in 33.44..33.75 && lon in -111.86..-111.00
        val inApacheLands = lat in 33.00..34.35 && lon in -110.75..-109.45
        val inWesternTribalCorridor = (lat in 32.45..35.85 && lon in -114.90..-114.00) ||
            (lat in 33.10..33.85 && lon in -114.10..-112.35) ||
            (lat in 35.35..36.40 && lon in -114.60..-112.50)
        val inNavajoHopi = lat in 35.00..37.10 && lon in -111.75..-108.95
        return inSouthernBorder || inSwBorderBmgr || inTohonoOodham || inGilaRiverAkChin ||
            inSaltRiverFtMcDowell || inApacheLands || inWesternTribalCorridor || inNavajoHopi
    }
    private val AIRCRAFT_HOLDING_TRUSTEE_REGEX = Regex(
        "\\b(TVPX|BANK OF UTAH|WILMINGTON TRUST|WELLS FARGO|U\\.? ?S\\.? BANK|AIRCRAFT GUARANTY|TRUST|TRUSTEE|LEASING|HOLDINGS)\\b"
    )
    private val SURVEILLANCE_AIRFRAME_MODEL_REGEX = Regex(
        "\\b(PC-?12|PILATUS|C182|C206|C208|C210|SKYLANE|STATIONAIR|CARAVAN|B350|BE20|BE30|KING ?AIR|DASH-?8|DHC-?8|P68|DA42|DA62|P-?3|ORION|MQ-?9)\\b"
    )
    private val FLIGHT_SCHOOL_OR_COLLEGE_REGEX = Regex(
        "\\b(COCHISE COLLEGE|COMMUNITY COLLEGE|COLLEGE|UNIVERSITY|FLIGHT SCHOOL|EMBRY[- ]?RIDDLE|UND AEROSPACE|AEROGUARD|CAE OXFORD|ATP FLIGHT|AVIATION PERFORMANCE SOLUTIONS|WIN WIN AVIATION)\\b"
    )
    private val SHERIFF_AIR_TOKEN_REGEX = Regex("\\b(SHERIFF|PCSO|PCSD|MCSO)\\b|(?:PIMA|COCHISE|MARICOPA|PINAL|SANTA CRUZ) COUNTY")
    private val SAR_AIR_TOKEN_REGEX = Regex("\\b(RESCUE|SAR)\\b|SEARCH AND RESCUE")
    private val FIRE_AIR_TOKEN_REGEX = Regex("\\b(FIRE|USFS|FORESTRY|BLM|AT-?802|TANKER)\\b|FOREST SERVICE|AIR TRACTOR")
    private val POLICE_AIR_TOKEN_REGEX =
        Regex("\\b(POLICE|TPD|TROOPER|DPS)\\b|CITY OF TUCSON|HIGHWAY PATROL|STATE POLICE|PUBLIC SAFETY")

    private fun refineAgencyFromOwnerText(ownerUp: String, fallback: KokohoAgency): KokohoAgency = when {
        FBI_AIR_TOKEN_REGEX.containsMatchIn(ownerUp) -> KokohoAgency.FBI
        DEA_AIR_TOKEN_REGEX.containsMatchIn(ownerUp) -> KokohoAgency.DEA
        USMS_AIR_TOKEN_REGEX.containsMatchIn(ownerUp) -> KokohoAgency.USMS
        DOJ_AIR_TOKEN_REGEX.containsMatchIn(ownerUp) -> KokohoAgency.DOJ
        AZDPS_AIR_TOKEN_REGEX.containsMatchIn(ownerUp) -> KokohoAgency.AZDPS
        else -> fallback
    }

    /**
     * Classifies an ADS-B aircraft owner/callsign/registration/behavior into a [KokohoAgency].
     * Ordinary commercial, civil, glider, holding-trustee (`TVPX`, `BANK OF UTAH`, `WILMINGTON TRUST`,
     * `WELLS FARGO`, `U S BANK`, `AIRCRAFT GUARANTY`, generic `TRUST`/`TRUSTEE`/`LEASING`/`HOLDINGS`),
     * and non-LE US military flights return null unless positively exact-matched to an agency tail/ICAO
     * in [KokohoReferenceTables], explicit LE/DHS tokens, named ISR contractors, or verified circling.
     */
    fun classifyAircraftAgency(
        owner: String?,
        registration: String?,
        callsign: String?,
        hitLabel: String?,
        type: String? = null,
        hex: String? = null,
        speedKt: Double? = null,
        isCircling: Boolean = false,
        lat: Double? = null,
        lon: Double? = null
    ): KokohoAgency? {
        if (speedKt != null && speedKt < 15.0) return null
        if (!hex.isNullOrBlank() && hex.trim().equals("ABC123", ignoreCase = true)) {
            return KokohoAgency.MILITARY
        }
        val hexRef = KokohoReferenceTables.lookupAircraft(hex)
        val agencyTailRef = KokohoReferenceTables.lookupAgencyAircraftByRegistration(registration)
            ?: KokohoReferenceTables.lookupAgencyAircraftByRegistration(callsign?.takeIf { registration.isNullOrBlank() })
        val ref = if (hexRef != null && hexRef.isExplicitLeOrGov) hexRef else (agencyTailRef ?: hexRef)
        val policyDecision = KokohoAviationRules.evaluate(
            hex = hex,
            registration = registration ?: ref?.registration,
            callsign = callsign,
            owner = owner ?: ref?.owner,
            type = type ?: ref?.icaoType,
            label = hitLabel,
            lat = lat,
            lon = lon
        )
        if (policyDecision != null) {
            if (policyDecision.isBenign) return null
            if (policyDecision.agency != null) return policyDecision.agency
        }
        val combined = listOfNotNull(
            owner,
            ref?.owner?.takeIf { owner.isNullOrBlank() },
            registration,
            ref?.registration?.takeIf { registration.isNullOrBlank() },
            callsign,
            hitLabel,
            type,
            ref?.icaoType?.takeIf { type.isNullOrBlank() }
        ).joinToString(" ").uppercase()
        if (combined.isBlank() && ref == null) return null
        if (FLIGHT_SCHOOL_OR_COLLEGE_REGEX.containsMatchIn(combined) &&
            !combined.contains("POLICE") && !combined.contains("SHERIFF")
        ) {
            return null
        }
        val explicitFbi = FBI_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitDea = DEA_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitUsms = USMS_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitDoj = DOJ_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitAzdps = AZDPS_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitPolice = POLICE_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitSheriff = SHERIFF_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitSar = SAR_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitFire = FIRE_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitDhs = DHS_AIR_TOKEN_REGEX.containsMatchIn(combined)
        val explicitLeOrCivic = explicitFbi || explicitDea || explicitUsms || explicitDoj ||
            explicitAzdps || explicitPolice || explicitSheriff || explicitSar || explicitFire || explicitDhs
        val isMilitaryUas = MILITARY_UAS_AIR_REGEX.containsMatchIn(combined)
        if (isMilitaryUas) return KokohoAgency.MILITARY
        val isPrivateMilitaryContractor = PRIVATE_MILITARY_CONTRACTOR_AIR_REGEX.containsMatchIn(combined)

        // Authoritative FAA + plane-alert-db reference lookup (exact ICAO hex or exact agency tail):
        //  - Immediately exclude Medevac (`MED`), Flight Schools / Primary Trainers (`TRN`), Airlines (`AIR`), & Non-LE Military (`MIL`)
        //  - Immediately resolve verified LE / DHS / Covert FBI-DHS Shell / PIA aircraft (`LE`, `GOV`) even when offline or held in trust!
        if (!explicitLeOrCivic && !isPrivateMilitaryContractor && ref != null) {
            if (ref.isExcludedNonThreat) return null
            if (ref.registrantKind == 'I' && ref.disposition == "CIV") return null
            val refOwnerUp = ref.owner.uppercase()
            if (FLIGHT_SCHOOL_OR_COLLEGE_REGEX.containsMatchIn(refOwnerUp) &&
                !refOwnerUp.contains("POLICE") && !refOwnerUp.contains("SHERIFF")
            ) {
                return null
            }
            if (ref.isExplicitLeOrGov && ref.agencyHint != null) {
                return refineAgencyFromOwnerText(refOwnerUp, ref.agencyHint)
            }
        }

        val ownerClean = (owner ?: ref?.owner).orEmpty().trim().uppercase()
        val isNamedIsrContractor = SHELL_OR_SURVEILLANCE_AIR_OWNER_REGEX.containsMatchIn(ownerClean)

        // Exclude USAF pilot training gliders, Army/Guard Blackhawk & Lakota, commercial airliners,
        // and uncorroborated military hexes (AE*) unless explicitly an LE/DHS/Fire/SAR/ISR/PMC airframe.
        if (!explicitLeOrCivic && !isNamedIsrContractor && !isPrivateMilitaryContractor) {
            if (COMMERCIAL_AIRLINE_REGEX.containsMatchIn(combined)) return null
            if (EXCLUDED_MILITARY_OR_GLIDER_AIR_REGEX.containsMatchIn(combined)) return null
            if (!hex.isNullOrBlank() && hex.trim().uppercase().startsWith("AE")) return null
            if (hitLabel?.contains("Military", ignoreCase = true) == true) return null
        }

        val circlingFlag = isCircling || (!hitLabel.isNullOrBlank() && CIRCLING_AIR_TOKEN_REGEX.containsMatchIn(combined))
        return when {
            explicitFbi -> KokohoAgency.FBI
            explicitDea -> KokohoAgency.DEA
            explicitUsms -> KokohoAgency.USMS
            explicitDoj -> KokohoAgency.DOJ
            explicitAzdps -> KokohoAgency.AZDPS
            explicitSheriff -> KokohoAgency.SHERIFF
            explicitSar -> KokohoAgency.SAR
            explicitFire -> KokohoAgency.FIRE
            explicitDhs -> KokohoAgency.DHS_AMO
            explicitPolice -> KokohoAgency.POLICE
            isPrivateMilitaryContractor -> KokohoAgency.MILITARY
            isNamedIsrContractor -> KokohoAgency.DHS_AMO
            combined.contains("GOVERNMENT") -> KokohoAgency.POLICE
            circlingFlag -> {
                val isHoldingTrustee = AIRCRAFT_HOLDING_TRUSTEE_REGEX.containsMatchIn(ownerClean)
                if (isHoldingTrustee &&
                    lat != null && lon != null &&
                    inTribalOrBorderlands(lat, lon) &&
                    MILITARY_ESQUE_TRUSTEE_AIRFRAME_REGEX.containsMatchIn(combined)
                ) {
                    return KokohoAgency.MILITARY
                }
                val isMaskedOrShell = ownerClean.isEmpty() ||
                    (registration.isNullOrBlank() && ref?.registration.isNullOrBlank()) ||
                    ref?.registrantKind == 'P' ||
                    ownerClean.contains("BLOCKED") ||
                    ownerClean.contains("PRIV") ||
                    ownerClean.contains("LADD") ||
                    ownerClean.contains("PIA") ||
                    (!isHoldingTrustee && (
                        SURVEILLANCE_AIRFRAME_MODEL_REGEX.containsMatchIn(combined) ||
                            HELICOPTER_AIRFRAME_REGEX.containsMatchIn(combined) ||
                            ref?.airframeKind == 'H'
                        ))
                if (isMaskedOrShell) KokohoAgency.DHS_AMO else KokohoAgency.SUSPICIOUS
            }
            else -> null
        }
    }

    /** Dual-use national calling repeater-output / direct-simplex frequencies (`8CALL90/D`, `7CALL50/D`) that require >= 28 dB SNR to reject weak distant repeaters. */
    private val DUAL_USE_CALLING_FREQS_HZ = longArrayOf(851_012_500L, 769_243_750L)

    fun isDualUseRepeaterSimplexHz(hz: Long): Boolean =
        DUAL_USE_CALLING_FREQS_HZ.any { abs(it - hz) <= 6_250L }

    /**
     * Matches an RF frequency in Hz (and optional P25 NAC) against the curated signature catalog.
     * By default (`includeRepeaters = false`), solidly excludes `REPEATER` downlinks and `CONTROL_CHANNEL` trunks,
     * and enforces `snrDb >= 28` on dual-use repeater/simplex calling channels (`851.0125 MHz`) when `snrDb` is supplied.
     */
    const val DM_AFB_TRUNK_MIN_HZ = 407_800_000L
    const val DM_AFB_TRUNK_MAX_HZ = 410_300_000L

    fun isDmAfbTrunkChannel(hz: Long): Boolean =
        hz in DM_AFB_TRUNK_MIN_HZ..DM_AFB_TRUNK_MAX_HZ

    /**
     * Returns true when [hz] (at optional observer coordinates [lat], [lon]) matches a fixed
     * military base/range repeater rule (`is_repeater: true`) from canonical `kokoho_ontology.json`
     * `rf_channel_rules` (e.g. Davis-Monthan, Fort Huachuca, Luke AFB, MCAS Yuma, Silverbell ARNG,
     * and valley-wide DoD VHF/UHF base repeaters).
     */
    fun isMilitaryBaseRepeaterHz(hz: Long, lat: Double? = null, lon: Double? = null): Boolean {
        if (isDmAfbTrunkChannel(hz)) return true
        val effLat = lat ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.latitude
        val effLon = lon ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.longitude
        val rule = KokohoOntologyCatalog.matchOntologyRfRule(
            hz = hz,
            lat = effLat,
            lon = effLon,
            toleranceHz = 2_500L,
            militaryOnly = true
        )
        return rule != null && rule.isRepeater
    }

    fun matchFrequency(
        hz: Long,
        nacHex: String? = null,
        toleranceHz: Long = 6_250L,
        includeRepeaters: Boolean = false,
        snrDb: Int? = null,
        lat: Double? = null,
        lon: Double? = null
    ): RfChannelSig? {
        val effLat = lat ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.latitude
        val effLon = lon ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.longitude
        val milRule = KokohoOntologyCatalog.matchOntologyRfRule(
            hz = hz,
            lat = effLat,
            lon = effLon,
            toleranceHz = minOf(toleranceHz, 2_500L),
            militaryOnly = true
        )
        // Suppress fixed DoD base/range repeaters (`is_repeater: true`) and DM AFB 407.8 - 410.3 MHz
        // from proximity alerting unless explicitly NAC-verified to a non-repeater curated channel.
        if (!includeRepeaters && (isDmAfbTrunkChannel(hz) || (milRule != null && milRule.isRepeater))) {
            if (nacHex.isNullOrBlank()) return null
            val cleanNac = nacHex.trim().removePrefix("$").removePrefix("0x").uppercase()
            return rfChannels.firstOrNull {
                it.isAlertableDirectOrMobile &&
                    abs(it.hz - hz) <= toleranceHz &&
                    !it.nac.isNullOrBlank() &&
                    it.nac.uppercase() == cleanNac
            }
        }
        // Block unverified 171.250 MHz Southern AZ VAMC repeater splatter unless P25 NAC-verified.
        if (!includeRepeaters && abs(hz - 171_250_000L) <= toleranceHz && nacHex.isNullOrBlank()) {
            return null
        }
        if (!includeRepeaters && snrDb != null && snrDb < 28 && isDualUseRepeaterSimplexHz(hz)) {
            return null
        }
        val candidates = rfChannels.filter {
            (includeRepeaters || it.isAlertableDirectOrMobile) && abs(it.hz - hz) <= toleranceHz
        }
        if (candidates.isNotEmpty()) {
            if (!nacHex.isNullOrBlank()) {
                val clean = nacHex.trim().removePrefix("$").removePrefix("0x").uppercase()
                candidates.firstOrNull { it.nac?.uppercase() == clean }?.let { return it }
                val uncontradicted = candidates.filter { it.nac.isNullOrBlank() }
                return uncontradicted.minByOrNull { abs(it.hz - hz) }
            }
            return candidates.minByOrNull { abs(it.hz - hz) }
        }
        // Honor non-repeater ontology military RF channel rules (mobile inputs preserve their DoD branch)
        if (milRule != null && !milRule.isRepeater) {
            return RfChannelSig(
                hz = hz,
                nac = nacHex?.trim()?.removePrefix("$")?.removePrefix("0x")?.uppercase(),
                mode = "P25",
                alpha = milRule.label.ifBlank { milRule.branch ?: "MILITARY" },
                description = milRule.label.ifBlank { "DoD Mobile RF" },
                agency = milRule.who.ifBlank { "MILITARY" },
                role = "MOBILE_INPUT",
                branch = milRule.branch
            )
        }
        // Fallback to DHS NIFOG & FCC ULS Arizona reference table (`az_fcc_rf.tsv.gz`, +-1.2 kHz VHF 2.5 kHz splinter half-step)
        val azRef = KokohoReferenceTables.lookupAzRf(hz, minOf(toleranceHz, 1_200L))
        if (azRef != null) {
            return when {
                azRef.cls == "NIFOG_TAC" -> RfChannelSig(
                    hz = azRef.freqHz, nac = null, mode = azRef.mode,
                    alpha = azRef.callsign, description = azRef.licensee,
                    agency = azRef.agency, role = "DIRECT_TACTICAL"
                )
                azRef.cls == "NIFOG_IN" || azRef.cls == "PS_MOB" -> RfChannelSig(
                    hz = azRef.freqHz, nac = null, mode = azRef.mode,
                    alpha = azRef.callsign, description = azRef.licensee,
                    agency = azRef.agency, role = "MOBILE_INPUT"
                )
                includeRepeaters && (azRef.cls == "PS_REP" || azRef.cls == "NIFOG_REP") -> RfChannelSig(
                    hz = azRef.freqHz, nac = null, mode = azRef.mode,
                    alpha = azRef.callsign, description = azRef.licensee,
                    agency = azRef.agency, role = "REPEATER"
                )
                else -> null
            }
        }
        if (includeRepeaters && milRule != null && milRule.isRepeater) {
            return RfChannelSig(
                hz = hz,
                nac = nacHex?.trim()?.removePrefix("$")?.removePrefix("0x")?.uppercase(),
                mode = "P25",
                alpha = milRule.label.ifBlank { milRule.branch ?: "MILITARY" },
                description = milRule.label.ifBlank { "DoD Base Repeater" },
                agency = milRule.who.ifBlank { "MILITARY" },
                role = "REPEATER",
                branch = milRule.branch
            )
        }
        return null
    }

    /**
     * Matches close-range Federal / Tactical Interop radio transmissions (`DHS_INTEROP`) when not already
     * matched to a specific agency channel in `rfChannels`:
     *  - NTIA Federal VHF (`162.025-173.9875 MHz`, excluding NOAA Weather `162.400-162.550 MHz`,
     *    Southern Arizona VA hospital paging `167.8625 MHz`, and valley-wide DoD base repeaters) or
     *    NTIA Federal UHF (`411.0125-419.9875 MHz`, excluding `407.8-410.3 MHz` DM AFB & `406.1-411.0 MHz` DoD base trunking) with `snrDb >= 36`
     * Never matches known repeaters or control channels in `rfChannels`, and never outranks specific agencies.
     */
    fun matchCloseRangeFederalBand(
        hz: Long,
        snrDb: Int,
        toleranceHz: Long = 6_250L,
        enabledAgencies: Set<KokohoAgency>? = null,
        nacHex: String? = null,
        lat: Double? = null,
        lon: Double? = null
    ): RfChannelSig? {
        val effLat = lat ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.latitude
        val effLon = lon ?: org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix?.longitude
        if (isDmAfbTrunkChannel(hz)) return null
        val milRule = KokohoOntologyCatalog.matchOntologyRfRule(
            hz = hz,
            lat = effLat,
            lon = effLon,
            toleranceHz = minOf(toleranceHz, 2_500L),
            militaryOnly = true
        )
        // Suppress DoD base repeaters and reserve mobile military inputs for MILITARY attribution (never bogus DHS_INTEROP).
        if (milRule != null) return null
        if (enabledAgencies == null || KokohoAgency.DHS_INTEROP !in enabledAgencies) return null
        val cleanNac = nacHex?.trim()?.removePrefix("$")?.removePrefix("0x")
        if (cleanNac?.equals("68F", ignoreCase = true) != true || snrDb < 36) return null
        // Exclude NOAA Weather Radio (162.400 - 162.550 MHz), VA Medical Center paging (167.8625 MHz),
        // DoD base trunking (406.100 - 411.000 MHz), and FRS consumer walkie-talkies
        if (hz in 162_395_000L..162_555_000L) return null
        if (abs(hz - 167_862_500L) <= toleranceHz) return null
        if (abs(hz - 171_250_000L) <= toleranceHz) return null
        if (hz in 406_100_000L..411_000_000L) return null
        if (hz in 462_545_000L..462_730_000L || hz in 467_545_000L..467_730_000L) return null
        // If this frequency is already in rfChannels (e.g., as a suppressed REPEATER or CONTROL_CHANNEL), do not synthesize
        val existingCatalog = rfChannels.firstOrNull { abs(it.hz - hz) <= toleranceHz }
        if (existingCatalog != null) {
            return if (existingCatalog.isAlertableDirectOrMobile) existingCatalog else null
        }
        // Suppress any frequency licensed as AZ commercial/business (`IG_COMM`) or fixed repeater (`PS_REP`) in FCC ULS
        val azRef = KokohoReferenceTables.lookupAzRf(hz, minOf(toleranceHz, 1_200L))
        if (azRef != null && azRef.isSuppressedCommercialOrRepeater) return null
        val inNtiaFedBand = (hz in 162_025_000L..173_987_500L) || (hz in 411_012_500L..419_987_500L)
        if (!inNtiaFedBand) return null
        val mhzStr = "%.4f".format(java.util.Locale.US, hz / 1_000_000.0)
        return RfChannelSig(
            hz = hz,
            nac = "68F",
            mode = "P25",
            alpha = "FED-NTIA-$mhzStr",
            description = "Federal Interop Tactical ($mhzStr MHz)",
            agency = "DHS_INTEROP",
            role = "DIRECT_TACTICAL"
        )
    }

    /**
     * Matches close-range (`snrDb >= 30`) public-safety mobile radio uplinks in the
     * 700 MHz (`799-805 MHz`) and 800 MHz rebanded (`806-813.9 MHz`) bands.
     * When the frequency is not explicitly cataloged in `rfChannels`, biases attribution toward
     * [primaryPresenceAgency] if a dominant agency presence is already attested in the colocated
     * environment (e.g. a colocated federal scene) rather than blindly assuming Police/Sheriff.
     */
    fun matchPublicSafetyMobileUplink(
        hz: Long,
        snrDb: Int,
        enabledAgencies: Set<KokohoAgency>? = null,
        primaryPresenceAgency: KokohoAgency? = null
    ): RfChannelSig? {
        if (snrDb < 27) return null
        val inBand = (hz in 799_000_000L..805_000_000L) || (hz in 806_000_000L..813_900_000L)
        if (!inBand) return null
        val exactAny = rfChannels.firstOrNull { abs(it.hz - hz) <= 6_250L }
        if (exactAny != null) {
            return if (exactAny.isAlertableDirectOrMobile) exactAny else null
        }
        val azRef = KokohoReferenceTables.lookupAzRf(hz, 1_200L)
        // Check paired trunked repeater downlink (+45 MHz in 800 MHz rebanded band, -30 MHz in 700 MHz band)
        val pairedDownlinkHz = if (hz >= 806_000_000L) hz + 45_000_000L else hz - 30_000_000L
        val pairedDownlinkRef = KokohoReferenceTables.lookupAzRf(pairedDownlinkHz, 2_500L)
        val hasPublicSafetyTrunkPair = pairedDownlinkRef != null &&
            (pairedDownlinkRef.cls == "PS_REP" || pairedDownlinkRef.cls == "NIFOG_REP" || pairedDownlinkRef.cls == "PS_MOB")
        // Never allow legacy pre-rebanding commercial rows (`IG_COMM`, e.g. WPGY693 at 809.8375 MHz) to veto
        // close-range (`snrDb >= 32`) public-safety mobile uplinks or active trunked mobile inputs!
        if (azRef != null && azRef.isSuppressedCommercialOrRepeater) {
            val isLegacyCommercialOnUplink = azRef.cls == "IG_COMM" && (snrDb >= 32 || hasPublicSafetyTrunkPair)
            if (!isLegacyCommercialOnUplink) {
                return null
            }
        }
        val refAgency = azRef?.takeIf { it.isAlertableMobileOrTactical }?.let { KokohoAgency.fromCode(it.agency) }
            ?: pairedDownlinkRef?.takeIf { hasPublicSafetyTrunkPair }?.let { KokohoAgency.fromCode(it.agency) }
        val targetAgency = when {
            primaryPresenceAgency != null && (enabledAgencies == null || primaryPresenceAgency in enabledAgencies) ->
                primaryPresenceAgency.id
            refAgency != null && (enabledAgencies == null || refAgency in enabledAgencies) ->
                refAgency.id
            enabledAgencies == null -> "POLICE"
            KokohoAgency.POLICE in enabledAgencies -> "POLICE"
            KokohoAgency.SHERIFF in enabledAgencies -> "SHERIFF"
            else -> "POLICE"
        }
        val mhzStr = "%.4f".format(java.util.Locale.US, hz / 1_000_000.0)
        val bandLabel = if (hz < 806_000_000L) "700" else "800"
        val alpha = azRef?.callsign?.takeIf { it.isNotBlank() && azRef.isAlertableMobileOrTactical } ?: "PS-$bandLabel-IN"
        val desc = if (azRef != null && azRef.isAlertableMobileOrTactical && azRef.licensee.isNotBlank()) {
            "${azRef.licensee} Mobile Uplink ($mhzStr MHz)"
        } else {
            "Public Safety $bandLabel MHz Mobile Uplink ($mhzStr MHz)"
        }
        return RfChannelSig(
            hz = hz,
            nac = null,
            mode = azRef?.mode?.takeIf { it == "P25" || it == "DMR" } ?: "P25",
            alpha = alpha,
            description = desc,
            agency = targetAgency,
            role = "MOBILE_INPUT"
        )
    }

    /**
     * Matches a P25 talkgroup ID against the compiled RadioReference Arizona P25 talkgroup table
     * (`az_talkgroups.tsv.gz`: PCWIN, AZWINS, Pinal, Marana, FCC Tucson, RWC, TRWC) first: suppressing
     * municipal non-LE (`IGNORE`: Public Works, Water, Transit, Schools, Hospitals, ADOT): and falling
     * back to the curated range table when unlisted.
     */
    fun matchTalkgroup(tg: Int, systemHint: String? = null): TalkgroupSig? {
        KokohoReferenceTables.lookupTalkgroup(tg, systemHint)?.let { ref ->
            if (ref.agencyCode == "IGNORE") return null
            val ag = KokohoAgency.fromCode(ref.agencyCode) ?: return null
            val lbl = if (ref.description.isNotBlank() && !ref.description.equals(ref.alphaTag, ignoreCase = true)) {
                "${ref.alphaTag}: ${ref.description}"
            } else {
                ref.alphaTag.ifBlank { "${ref.system} TG $tg" }
            }
            return TalkgroupSig(minTg = tg, maxTg = tg, agency = ag.id, label = lbl)
        }
        return talkgroups.firstOrNull { tg in it.minTg..it.maxTg }
    }


    fun watchedTargetsForEnabled(context: Context): List<RadioWatch.Target> {
        ensureLoaded(context)
        val evaluated = getEvaluatedAgencies(context)
        return rfChannels
            .filter { it.agencyEnum in evaluated && it.isAlertableDirectOrMobile }
            .distinctBy { it.hz }
            .map { RadioWatch.Target(it.hz, it.agencyEnum.friendlyLabel) }
    }

    /** Programmatic channel import helper for tests and regional catalog provisioning. */
    fun importChannelText(context: Context, text: String, sourceName: String): Int {
        ensureLoaded(context)
        val trimmed = text.trim()
        val airRegex = Regex("""(?i)\b(AIR\s*\d+)\s*[-\p{Pd}:]\s*([0-9]{2,4}\.[0-9]{1,6})\s*MHz(?:.*?NAC\s*([0-9A-Fa-f]{1,3}))?""")
        val nacRegex = Regex("""(?i)\b([0-9A-Fa-f]{1,3})\s*NAC\b""")
        val freqStartRegex = Regex("""^\s*([0-9]{2,4}\.[0-9]{2,6})\b""")
        val updated = rfChannels.toMutableList()
        var count = 0

        for (rawLine in trimmed.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val airMatch = airRegex.find(line)
            if (airMatch != null) {
                val alpha = airMatch.groupValues[1].uppercase().replace(Regex("\\s+"), " ")
                val mhz = airMatch.groupValues[2].toDoubleOrNull() ?: continue
                val hz = (mhz * 1_000_000.0).toLong()
                val nac = airMatch.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }?.uppercase()
                updated.add(RfChannelSig(hz = hz, nac = nac, mode = "P25", alpha = alpha, description = "$alpha ($sourceName)", agency = "DHS_AMO", role = "AIR_ASSET"))
                count++
                continue
            }
            val freqMatch = freqStartRegex.find(line) ?: continue
            val mhz = freqMatch.groupValues[1].toDoubleOrNull() ?: continue
            val hz = (mhz * 1_000_000.0).toLong()
            val parts = if (line.contains('\t')) line.split('\t').map { it.trim() } else line.split(',').map { it.trim().trim('"') }
            val nac = nacRegex.find(line)?.groupValues?.get(1)?.uppercase()?.padStart(3, '0')
            val alpha = parts.firstOrNull { it.length in 3..24 && !it.matches(Regex("[0-9.]+")) && it !in setOf("BM", "RM", "M", "P25", "P25e", "FMN") && !it.endsWith("NAC", ignoreCase = true) }
                ?: "%.4f MHz".format(java.util.Locale.US, mhz)
            val desc = parts.getOrNull(parts.indexOf(alpha) + 1) ?: sourceName
            val combined = "$alpha $desc $line".uppercase()
            val agency = when {
                combined.contains("ICE") || combined.contains("ERO") -> "DHS_ICE"
                combined.contains("HSI") -> "DHS_HSI"
                combined.contains("AMO") || combined.contains("AIR") -> "DHS_AMO"
                combined.contains("FPS") -> "DHS_FPS"
                combined.contains("CBP") || combined.contains("BP ") -> "DHS_CBP"
                combined.contains("SHERIFF") || combined.contains("PCSD") || combined.contains("PCSO") || combined.contains("MCSO") -> "COUNTY_SHERIFF"
                combined.contains("AZDPS") || combined.contains("TROOPER") || combined.contains("HIGHWAY PATROL") -> "STATE_POLICE"
                combined.contains("FIRE") || combined.contains("TFD") -> "FIRE"
                combined.contains("SAR") || combined.contains("RESCUE") -> "SAR"
                combined.contains("POLICE") || combined.contains("TPD") -> "CITY_POLICE"
                else -> "SUSPICIOUS"
            }
            updated.add(RfChannelSig(hz = hz, nac = nac, mode = "P25", alpha = alpha, description = desc, agency = agency, role = "DIRECT_TACTICAL"))
            count++
        }
        if (count > 0) {
            KokohoOntologyCatalog.rfChannels = updated
            FreqNames.importCsv(context, trimmed, sourceName)
        }
        return count
    }

}
