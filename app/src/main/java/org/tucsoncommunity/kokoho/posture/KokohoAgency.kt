package org.tucsoncommunity.kokoho.posture

/**
 * Hierarchical agency taxonomy for Kokoho Ontology v2 (`2.0.0`), ordered by alerting priority:
 *  1. [DHS_ICE] ("ICE")
 *  2. [DHS_AMO] ("DHS Air": AMO & circling unlisted spy planes)
 *  3. [DHS_CBP] ("CBP")
 *  4. [DHS_HSI] ("HSI")
 *  5. Other Federal ([DHS_FPS] opt-in, [FBI], [DEA], [USMS], [DOJ], [FEDERAL], [DHS_INTEROP])
 *  6. State, County & Municipal ([STATE_POLICE], [COUNTY_SHERIFF], [CITY_POLICE], [CAMPUS_POLICE], [DRONE])
 *  7. Emergency ([FIRE], [SAR])
 *
 * Detection, alert, map, and aircraft defaults derive strictly from `kokoho_ontology.json`
 * (`who_nodes[].threat_leaning`), never hardcoded per-agency booleans.
 */
enum class KokohoAgency(
    val id: String,
    val shortName: String,
    val friendlyLabel: String,
    val fullName: String,
    val isDhs: Boolean,
    private val fallbackThreatLeaning: Boolean,
    val priorityRank: Int,
    val mapColorArgb: Int,
    val mapColorHex: String
) {
    DHS_ICE("DHS_ICE", "ICE", "ICE", "ICE (ERO Tactical)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 1, mapColorArgb = 0xFFEF4444.toInt(), mapColorHex = "#EF4444"),
    DHS_AMO("DHS_AMO", "DHS Air", "DHS Air", "DHS Air (AMO & Spy Planes)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 2, mapColorArgb = 0xFFEC4899.toInt(), mapColorHex = "#EC4899"),
    DHS_CBP("DHS_CBP", "CBP", "CBP", "CBP (Border Patrol)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 3, mapColorArgb = 0xFFF97316.toInt(), mapColorHex = "#F97316"),
    DHS_HSI("DHS_HSI", "HSI", "HSI", "HSI (Investigations)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 4, mapColorArgb = 0xFFEAB308.toInt(), mapColorHex = "#EAB308"),
    DHS_FPS("DHS_FPS", "FPS", "FPS", "FPS (Federal Protective)", isDhs = true, fallbackThreatLeaning = false, priorityRank = 5, mapColorArgb = 0xFFA855F7.toInt(), mapColorHex = "#A855F7"),
    FBI("FBI", "FBI", "FBI", "FBI (Federal Bureau of Investigation)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 5, mapColorArgb = 0xFFF43F5E.toInt(), mapColorHex = "#F43F5E"),
    DEA("DEA", "DEA", "DEA", "DEA (Drug Enforcement)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 5, mapColorArgb = 0xFFFB923C.toInt(), mapColorHex = "#FB923C"),
    USMS("USMS", "USMS", "U.S. Marshals", "U.S. Marshals Service", isDhs = true, fallbackThreatLeaning = true, priorityRank = 5, mapColorArgb = 0xFFF59E0B.toInt(), mapColorHex = "#F59E0B"),
    DOJ("DOJ", "DOJ", "DOJ", "DOJ / ATF", isDhs = true, fallbackThreatLeaning = true, priorityRank = 5, mapColorArgb = 0xFFE879F9.toInt(), mapColorHex = "#E879F9"),
    FEDERAL("FEDERAL", "Federal", "Federal", "Federal (Other)", isDhs = true, fallbackThreatLeaning = true, priorityRank = 5, mapColorArgb = 0xFFFF7043.toInt(), mapColorHex = "#FF7043"),
    DHS_INTEROP("DHS_INTEROP", "Federal Interop", "Federal Interop", "Federal Interop", isDhs = true, fallbackThreatLeaning = true, priorityRank = 8, mapColorArgb = 0xFFFF7043.toInt(), mapColorHex = "#FF7043"),

    STATE_POLICE("STATE_POLICE", "State Police", "State Police", "State Police / Highway Patrol", isDhs = false, fallbackThreatLeaning = true, priorityRank = 6, mapColorArgb = 0xFF60A5FA.toInt(), mapColorHex = "#60A5FA"),
    COUNTY_SHERIFF("COUNTY_SHERIFF", "Sheriff", "Sheriff", "Sheriff (County)", isDhs = false, fallbackThreatLeaning = true, priorityRank = 6, mapColorArgb = 0xFF38BDF8.toInt(), mapColorHex = "#38BDF8"),
    CITY_POLICE("CITY_POLICE", "Police", "Police", "Police (Municipal)", isDhs = false, fallbackThreatLeaning = true, priorityRank = 6, mapColorArgb = 0xFF38BDF8.toInt(), mapColorHex = "#38BDF8"),
    CAMPUS_POLICE("CAMPUS_POLICE", "Campus Police", "Campus Police", "Campus & Transit Police", isDhs = false, fallbackThreatLeaning = true, priorityRank = 6, mapColorArgb = 0xFF38BDF8.toInt(), mapColorHex = "#38BDF8"),
    DRONE("DRONE", "Drone", "Tactical Drone", "Agency Tactical Drone Accessory", isDhs = false, fallbackThreatLeaning = true, priorityRank = 6, mapColorArgb = 0xFF06B6D4.toInt(), mapColorHex = "#06B6D4"),
    FIRE("FIRE", "Fire", "Fire", "Fire / EMS", isDhs = false, fallbackThreatLeaning = false, priorityRank = 7, mapColorArgb = 0xFF10B981.toInt(), mapColorHex = "#10B981"),
    SAR("SAR", "SAR", "SAR", "SAR (Search & Rescue)", isDhs = false, fallbackThreatLeaning = false, priorityRank = 7, mapColorArgb = 0xFF10B981.toInt(), mapColorHex = "#10B981"),
    MILITARY("MILITARY", "Military", "Military", "U.S. Military (DoD)", isDhs = false, fallbackThreatLeaning = false, priorityRank = 8, mapColorArgb = 0xFF94A3B8.toInt(), mapColorHex = "#94A3B8"),
    SUSPICIOUS("SUSPICIOUS", "Suspicious", "Suspicious", "Suspicious / Unattributed Activity", isDhs = false, fallbackThreatLeaning = true, priorityRank = 9, mapColorArgb = 0xFFFACC15.toInt(), mapColorHex = "#FACC15"),
    UNKNOWN("UNKNOWN", "Unknown", "Unknown", "Unknown / Unclassified", isDhs = false, fallbackThreatLeaning = false, priorityRank = 10, mapColorArgb = 0xFFCBD5E1.toInt(), mapColorHex = "#CBD5E1");

    /** Driven directly by `kokoho_ontology.json` `who_nodes[].threat_leaning`. */
    val defaultEnabled: Boolean
        get() = KokohoSignatures.isOntologyThreatLeaning(id, fallbackThreatLeaning)

    companion object {
        /** Compatibility property aliases resolving to Ontology v2 canonical enum entries. */
        val AZDPS: KokohoAgency get() = STATE_POLICE
        val SHERIFF: KokohoAgency get() = COUNTY_SHERIFF
        val POLICE: KokohoAgency get() = CITY_POLICE

        val DHS_AGENCIES = entries.filter { it.isDhs }
        val OPTIONAL_AGENCIES = entries.filter { !it.isDhs }

        /**
         * Single canonical normalizer matching Hub `domain.rs::AgencyCategory::from_code` and Ontology v2 1:1.
         * Never coerces military or unrecognized codes into `DHS_INTEROP` or `CITY_POLICE`.
         */
        fun fromCode(code: String?): KokohoAgency? {
            if (code.isNullOrBlank()) return null
            val norm = code.trim().uppercase()
            return when (norm) {
                "ICE", "DHS_ICE", "ERO" -> DHS_ICE
                "AMO", "DHS_AMO", "DHS AIR", "DHS_AIR", "SPY_PLANE", "CONTRACTOR_ISR" -> DHS_AMO
                "CBP", "DHS_CBP", "BP", "USBP" -> DHS_CBP
                "HSI", "DHS_HSI" -> DHS_HSI
                "FPS", "DHS_FPS" -> DHS_FPS
                "FBI" -> FBI
                "DEA" -> DEA
                "USMS", "U.S. MARSHALS", "US MARSHALS" -> USMS
                "DOJ", "ATF", "FED_DOJ" -> DOJ
                "FEDERAL", "OCCUPYING FORCE" -> FEDERAL
                "DHS", "DHS_INTEROP", "FED_DHS", "FEDERAL INTEROP", "OTHER_GOV" -> DHS_INTEROP
                "STATE_POLICE", "STATE POLICE", "HIGHWAY PATROL", "TROOPER", "STATE TROOPER",
                "AZDPS", "ARIZONA DPS", "ARIZONA DEPT OF PUBLIC SAFETY", "ARIZONA DEPARTMENT OF PUBLIC SAFETY" -> STATE_POLICE
                "COUNTY_SHERIFF", "COUNTY SHERIFF", "SHERIFF", "PCSO", "PCSD", "MCSO", "SHERRIF",
                "PIMA COUNTY SHERIFF", "PINAL COUNTY SHERIFF", "MARICOPA COUNTY SHERIFF" -> COUNTY_SHERIFF
                "CITY_POLICE", "CITY POLICE", "POLICE", "TPD", "TPD-CSO", "MUNICIPAL_POLICE", "MUNICIPAL POLICE",
                "TUCSON POLICE", "PHOENIX POLICE", "FLORENCE POLICE", "CASA GRANDE POLICE",
                "OVPD", "MARANA PD", "CSO" -> CITY_POLICE
                "CAMPUS_POLICE", "CAMPUS POLICE", "CAMPUS", "UAPD", "UA PD", "UA POLICE",
                "UNIVERSITY OF ARIZONA POLICE", "U OF A POLICE", "LOCAL_CAMPUS", "LOCAL_CAMPUS_TRANSIT",
                "TRANSIT_POLICE", "TRANSIT POLICE" -> CAMPUS_POLICE
                "DRONE", "UAS", "TACTICAL_DRONE", "TACTICAL DRONE" -> DRONE
                "FIRE", "TFD" -> FIRE
                "SAR", "CIVIL_AIR_PATROL" -> SAR
                "MILITARY", "FED_MIL", "DOD_USAF", "DOD_ARMY_NG", "DOD_USN_USMC", "DOD_OTHER", "DOD_PMC",
                "PRIVATE_MILITARY_CONTRACTOR", "PMC", "ATAC",
                "USAF", "USN", "USMC", "US NAVY", "US MARINES", "US ARMY" -> MILITARY
                "SUSPICIOUS", "OTHER_LE" -> SUSPICIOUS
                "UNKNOWN" -> UNKNOWN
                else -> entries.firstOrNull {
                    it.id == norm || it.shortName.uppercase() == norm || it.friendlyLabel.uppercase() == norm
                }
            }
        }

        fun fromId(code: String?): KokohoAgency? = fromCode(code)
    }
}

