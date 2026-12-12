package org.tucsoncommunity.kokoho.ui

import android.content.Context
import com.google.gson.JsonParser
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Single-source report catalog loader backed by `assets/kokoho_report_catalog.json`
 * (shared verbatim with Kokoho Hub `/static/kokoho_report_catalog.json`).
 */
object KokohoReportCatalog {

    data class SuspicionLevel(
        val value: Double,
        val id: String,
        val en: String,
        val es: String
    )

    data class SubjectKindItem(
        val id: String,
        val en: String,
        val es: String
    )

    data class CatalogEntry(
        val make: String,
        val model: String,
        val version: String,
        val icao: String = "",
        val airframe: String = "",
        val aliases: List<String> = emptyList()
    )

    data class AutocompleteMatch(
        val key: String,
        val label: String,
        val make: String,
        val model: String,
        val version: String,
        val icao: String,
        val airframe: String
    )

    data class LoadedCatalog(
        val suspicionLevels: List<SuspicionLevel>,
        val affiliationHierarchy: LinkedHashMap<String, List<String>>,
        val childToParent: Map<String, Pair<String, String>>,
        val benignAffiliations: Set<String>,
        val militaryAffiliations: Set<String>,
        val defaultSuspicion: Map<String, Double>,
        val subjectKinds: List<SubjectKindItem>,
        val accessoryTypes: Map<String, List<String>>,
        val vehicleCatalog: List<CatalogEntry>,
        val droneCatalog: List<CatalogEntry>,
        val aircraftCatalog: List<CatalogEntry>
    )

    @Volatile
    private var cached: LoadedCatalog? = null

    fun load(context: Context?): LoadedCatalog {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val parsed = runCatching {
                context?.assets?.open("kokoho_report_catalog.json")?.bufferedReader()?.use { it.readText() }
                    ?.let { parseJson(it) }
            }.getOrNull() ?: fallbackCatalog()
            cached = parsed
            return parsed
        }
    }

    internal fun parseJson(raw: String): LoadedCatalog {
        val root = JsonParser.parseString(raw).asJsonObject
        val suspArr = root.getAsJsonArray("suspicion_levels")
        val suspLevels = ArrayList<SuspicionLevel>(suspArr.size())
        for (el in suspArr) {
            val o = el.asJsonObject
            suspLevels += SuspicionLevel(
                value = o.get("value").asDouble,
                id = o.get("id").asString,
                en = o.get("en").asString,
                es = o.get("es").asString
            )
        }

        val hierObj = root.getAsJsonObject("affiliation_hierarchy")
        val hierarchy = LinkedHashMap<String, List<String>>()
        val childToParent = LinkedHashMap<String, Pair<String, String>>()
        for ((parent, valueEl) in hierObj.entrySet()) {
            val arr = valueEl.asJsonArray
            val kids = ArrayList<String>(arr.size())
            for (cEl in arr) {
                val child = cEl.asString
                kids += child
                val k = child.lowercase(Locale.US)
                if (!childToParent.containsKey(k) || parent != "Occupying Force") {
                    childToParent[k] = parent to child
                }
            }
            hierarchy[parent] = kids
        }

        val semObj = root.getAsJsonObject("affiliation_semantics")
        val benign = LinkedHashSet<String>()
        for (el in semObj.getAsJsonArray("benign")) benign += el.asString.lowercase(Locale.US)
        val military = LinkedHashSet<String>()
        for (el in semObj.getAsJsonArray("military")) military += el.asString.lowercase(Locale.US)
        val defSusp = LinkedHashMap<String, Double>()
        for ((k, v) in semObj.getAsJsonObject("default_suspicion").entrySet()) {
            defSusp[k] = v.asDouble
        }

        val subjArr = root.getAsJsonArray("subject_kinds")
        val subjects = ArrayList<SubjectKindItem>(subjArr.size())
        for (el in subjArr) {
            val o = el.asJsonObject
            subjects += SubjectKindItem(o.get("id").asString, o.get("en").asString, o.get("es").asString)
        }

        val accObj = root.getAsJsonObject("accessory_types")
        val accMap = LinkedHashMap<String, List<String>>()
        for ((k, v) in accObj.entrySet()) {
            accMap[k] = v.asJsonArray.map { it.asString }
        }

        fun parseEntries(key: String): List<CatalogEntry> {
            val arr = root.getAsJsonArray(key)
            val out = ArrayList<CatalogEntry>(arr.size())
            for (el in arr) {
                val o = el.asJsonObject
                val aliases = o.getAsJsonArray("aliases")?.map { it.asString }.orEmpty()
                out += CatalogEntry(
                    make = o.get("make")?.asString.orEmpty(),
                    model = o.get("model")?.asString.orEmpty(),
                    version = o.get("version")?.asString.orEmpty(),
                    icao = o.get("icao")?.asString.orEmpty(),
                    airframe = o.get("airframe")?.asString.orEmpty(),
                    aliases = aliases
                )
            }
            return out
        }

        return LoadedCatalog(
            suspicionLevels = suspLevels,
            affiliationHierarchy = hierarchy,
            childToParent = childToParent,
            benignAffiliations = benign,
            militaryAffiliations = military,
            defaultSuspicion = defSusp,
            subjectKinds = subjects,
            accessoryTypes = accMap,
            vehicleCatalog = parseEntries("vehicle_catalog"),
            droneCatalog = parseEntries("drone_catalog"),
            aircraftCatalog = parseEntries("aircraft_catalog")
        )
    }

    fun snapSuspicionRating(raw: Double): Double {
        if (!raw.isFinite()) return 0.0
        val clamped = raw.coerceIn(-1.0, 1.0)
        val snapped = round(clamped * 2.0) / 2.0
        return if (snapped == -0.0) 0.0 else snapped
    }

    fun suspicionIndexFromValue(cat: LoadedCatalog, value: Double): Int {
        val s = snapSuspicionRating(value)
        cat.suspicionLevels.forEachIndexed { idx, lvl ->
            if (abs(lvl.value - s) < 0.01) return idx
        }
        return 2
    }

    fun defaultSuspicionForPills(cat: LoadedCatalog, pills: List<String>): Double {
        if (pills.isEmpty()) return 0.0
        for (p in pills.asReversed()) {
            if (p.lowercase(Locale.US) in cat.benignAffiliations) return -1.0
        }
        for (p in pills.asReversed()) {
            if (p.lowercase(Locale.US) in cat.militaryAffiliations) return 1.0
        }
        var best: Double? = null
        for (p in pills) {
            val v = cat.defaultSuspicion[p] ?: continue
            if (best == null || v > best) best = v
        }
        return best?.let { snapSuspicionRating(it) } ?: 0.0
    }

    fun isBenignSelected(cat: LoadedCatalog, pills: List<String>): Boolean =
        pills.any { it.lowercase(Locale.US) in cat.benignAffiliations }

    fun isMilitarySelected(cat: LoadedCatalog, pills: List<String>): Boolean =
        pills.any { it.lowercase(Locale.US) in cat.militaryAffiliations }

    fun accessoryTypesForPills(cat: LoadedCatalog, pills: List<String>): List<String> {
        val lower = pills.map { it.lowercase(Locale.US) }.toSet()
        val key = when {
            "civilian" in lower || "commercial" in lower -> "civilian"
            "firefighter/ems" in lower -> "fire_ems"
            "military" in lower -> "military"
            else -> "le"
        }
        return cat.accessoryTypes[key] ?: cat.accessoryTypes["le"].orEmpty()
    }

    fun resolveAgencyCode(pills: List<String>): String {
        if (pills.isEmpty()) return "UNKNOWN"
        val has = pills.map { it.lowercase(Locale.US) }.toSet()
        return when {
            "civilian" in has -> "Civilian"
            "commercial" in has -> "Commercial"
            "firefighter/ems" in has -> "Firefighter/EMS"
            "military" in has -> "MILITARY"
            "ice" in has -> "DHS_ICE"
            "cbp" in has -> "DHS_CBP"
            "hsi" in has -> "DHS_HSI"
            "amo" in has -> "DHS_AMO"
            "fps" in has -> "DHS_FPS"
            "fbi" in has -> "FBI"
            "dea" in has -> "DEA"
            "usms" in has -> "USMS"
            "atf" in has || "doj" in has -> "DOJ"
            "dhs" in has -> "DHS_INTEROP"
            "azdps" in has || "state police" in has -> "STATE_POLICE"
            "pcsd" in has || "pcso" in has || "mcso" in has || "sheriff" in has ||
                "santa cruz sheriff" in has || "cochise sheriff" in has || "pinal sheriff" in has || "yavapai sheriff" in has ||
                "sccso" in has || "ccso" in has || "ycso" in has -> "COUNTY_SHERIFF"
            "uapd" in has || "campus police" in has || "campus" in has -> "CAMPUS_POLICE"
            "tpd" in has || "police" in has || "local le" in has ||
                "marana pd" in has || "oro valley pd" in has || "sahuarita pd" in has ||
                "south tucson pd" in has || "nogales pd" in has || "sierra vista pd" in has ||
                "benson pd" in has || "casa grande pd" in has || "phoenix pd" in has || "mesa pd" in has -> "CITY_POLICE"
            "federal" in has || "occupying force" in has -> "FEDERAL"
            else -> pills.last()
        }
    }

    /** Spelled-out agency names and regional synonyms so affiliation autofill matches both acronyms and full names. */
    private val AFFILIATION_ALIASES: Map<String, List<String>> = mapOf(
        "Occupying Force" to listOf("federal law enforcement", "federal agent", "feds"),
        "Federal" to listOf("federal law enforcement", "federal agency", "us government"),
        "DHS" to listOf("department of homeland security", "homeland security"),
        "ICE" to listOf("immigration and customs enforcement", "immigration", "ero", "enforcement and removal operations"),
        "CBP" to listOf("customs and border protection", "border patrol", "usbp", "u.s. border patrol"),
        "HSI" to listOf("homeland security investigations"),
        "AMO" to listOf("air and marine operations", "cbp air", "dhs air"),
        "FPS" to listOf("federal protective service"),
        "DOJ" to listOf("department of justice", "justice department"),
        "FBI" to listOf("federal bureau of investigation"),
        "DEA" to listOf("drug enforcement administration"),
        "ATF" to listOf("bureau of alcohol tobacco firearms", "alcohol tobacco firearms"),
        "USMS" to listOf("u.s. marshals", "us marshals", "united states marshals", "marshals service"),
        "Local LE" to listOf("local law enforcement", "local police", "county sheriff", "municipal police"),
        "State Police" to listOf("highway patrol", "state trooper", "department of public safety"),
        "AZDPS" to listOf("arizona department of public safety", "arizona dps", "highway patrol", "dps", "state trooper"),
        "Sheriff" to listOf("county sheriff", "sheriff department", "sheriff's office", "sherrif"),
        "PCSD" to listOf("pima county sheriff", "pima county sheriff's department", "pima sheriff", "pcso"),
        "MCSO" to listOf("maricopa county sheriff", "maricopa county sheriff's office", "maricopa sheriff"),
        "Santa Cruz Sheriff" to listOf("santa cruz county sheriff", "santa cruz county sherrif", "sccso", "nogales sheriff"),
        "Cochise Sheriff" to listOf("cochise county sheriff", "cochise county sherrif", "ccso", "bisbee sheriff"),
        "Pinal Sheriff" to listOf("pinal county sheriff", "pinal county sherrif", "florence sheriff"),
        "Yavapai Sheriff" to listOf("yavapai county sheriff", "ycso"),
        "Police" to listOf("city police", "police department", "municipal police", "pd"),
        "TPD" to listOf("tucson police", "tucson police department", "tucson pd"),
        "UAPD" to listOf("university of arizona police", "u of a police", "ua police"),
        "Marana PD" to listOf("marana police", "marana police department", "mpd"),
        "Oro Valley PD" to listOf("oro valley police", "oro valley police department", "ovpd"),
        "Sahuarita PD" to listOf("sahuarita police", "sahuarita police department", "sppd"),
        "South Tucson PD" to listOf("south tucson police", "south tucson police department", "stpd"),
        "Nogales PD" to listOf("nogales police", "nogales police department", "npd"),
        "Sierra Vista PD" to listOf("sierra vista police", "sierra vista police department", "svpd"),
        "Benson PD" to listOf("benson police", "benson police department"),
        "Casa Grande PD" to listOf("casa grande police", "casa grande police department"),
        "Phoenix PD" to listOf("phoenix police", "phoenix police department"),
        "Mesa PD" to listOf("mesa police", "mesa police department"),
        "Firefighter/EMS" to listOf("fire department", "tucson fire", "ambulance", "paramedic", "emt", "search and rescue", "sar"),
        "Military" to listOf("air force", "usaf", "army", "marines", "usmc", "navy", "national guard", "davis-monthan", "dmafb")
    )

    fun matchesAffiliationQuery(pill: String, rawQuery: String): Boolean {
        val q = rawQuery.trim().lowercase(Locale.US)
        if (q.isEmpty()) return true
        val normPill = pill.lowercase(Locale.US)
        if (normPill.contains(q)) return true
        val aliases = AFFILIATION_ALIASES[pill].orEmpty()
        if (aliases.any { it.contains(q) }) return true
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size <= 1) return false
        val hay = buildString {
            append(normPill)
            aliases.forEach { append(' ').append(it) }
        }
        return tokens.all { hay.contains(it) }
    }

    fun pillsForAgencyCode(rawCode: String?): List<String> {
        return when (rawCode?.trim()?.uppercase(Locale.US)) {
            "DHS_ICE" -> listOf("DHS", "ICE")
            "DHS_CBP" -> listOf("DHS", "CBP")
            "DHS_HSI" -> listOf("DHS", "HSI")
            "DHS_AMO" -> listOf("DHS", "AMO")
            "DHS_FPS" -> listOf("DHS", "FPS")
            "DHS_INTEROP" -> listOf("DHS")
            "FBI" -> listOf("DOJ", "FBI")
            "DEA" -> listOf("DOJ", "DEA")
            "USMS" -> listOf("DOJ", "USMS")
            "DOJ" -> listOf("DOJ")
            "FEDERAL" -> listOf("Occupying Force", "Federal")
            "STATE_POLICE" -> listOf("Local LE", "State Police")
            "AZDPS" -> listOf("Local LE", "AZDPS")
            "COUNTY_SHERIFF", "SHERIFF" -> listOf("Local LE", "Sheriff")
            "PCSD", "PCSO" -> listOf("Local LE", "PCSD")
            "MCSO" -> listOf("Local LE", "MCSO")
            "CITY_POLICE", "POLICE" -> listOf("Local LE", "Police")
            "CAMPUS_POLICE", "UAPD" -> listOf("Local LE", "UAPD")
            "TPD" -> listOf("Local LE", "TPD")
            "FIRE", "SAR", "FIREFIGHTER/EMS" -> listOf("Firefighter/EMS")
            "MILITARY" -> listOf("Military")
            "CIVILIAN" -> listOf("Civilian")
            "COMMERCIAL" -> listOf("Commercial")
            else -> emptyList()
        }
    }

    /**
     * Empty-by-default autocomplete: returns `emptyList()` whenever `query` is blank.
     * Once typing begins, returns hierarchical `Make > Model > Version [ICAO]` matches
     * with parent auto-inclusion metadata.
     */
    fun searchCatalog(
        cat: LoadedCatalog,
        subjectKind: String,
        query: String,
        selectedMake: String,
        selectedModel: String
    ): List<AutocompleteMatch> {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return emptyList()
        val list = when (subjectKind.uppercase(Locale.US)) {
            "AIRCRAFT" -> cat.aircraftCatalog
            "DRONE" -> cat.droneCatalog
            else -> cat.vehicleCatalog
        }
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val scoped = list.filter { spec ->
            (selectedMake.isBlank() || spec.make.equals(selectedMake, ignoreCase = true)) &&
                (selectedModel.isBlank() || spec.model.equals(selectedModel, ignoreCase = true))
        }.ifEmpty { list }

        val seen = LinkedHashSet<String>()
        val out = ArrayList<AutocompleteMatch>(10)

        fun push(m: AutocompleteMatch) {
            if (out.size >= 10 || !seen.add(m.key)) return
            out += m
        }

        for (spec in scoped) {
            val hay = buildString {
                append(spec.make).append(' ')
                append(spec.model).append(' ')
                append(spec.version).append(' ')
                append(spec.icao).append(' ')
                append(spec.airframe).append(' ')
                spec.aliases.forEach { append(it).append(' ') }
            }.lowercase(Locale.US)
            if (tokens.all { hay.contains(it) }) {
                val baseLbl = if (spec.version.isNotBlank() && !spec.version.equals(spec.model, ignoreCase = true)) {
                    "${spec.make} > ${spec.model} > ${spec.version}"
                } else {
                    "${spec.make} > ${spec.model}"
                }
                val lbl = if (spec.icao.isNotBlank()) "$baseLbl [${spec.icao}]" else baseLbl
                push(
                    AutocompleteMatch(
                        key = "V|${spec.make}|${spec.model}|${spec.version}",
                        label = lbl,
                        make = spec.make,
                        model = spec.model,
                        version = spec.version,
                        icao = spec.icao,
                        airframe = spec.airframe.ifBlank { if (subjectKind.equals("VEHICLE", true)) spec.version else "" }
                    )
                )
            }
        }

        if (selectedMake.isBlank()) {
            for (spec in list) {
                if (spec.make.lowercase(Locale.US).contains(q)) {
                    push(
                        AutocompleteMatch(
                            key = "M|${spec.make}",
                            label = spec.make,
                            make = spec.make,
                            model = "",
                            version = "",
                            icao = "",
                            airframe = ""
                        )
                    )
                }
            }
        }
        return out
    }

    fun parseCoordsText(raw: String?): Pair<Double, Double>? {
        val cleaned = raw?.trim()?.replace('(', ' ')?.replace(')', ' ')?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val parts = if (cleaned.contains(',')) {
            cleaned.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            cleaned.split(Regex("\\s+")).filter { it.isNotEmpty() }
        }
        if (parts.size != 2) return null
        val lat = parts[0].toDoubleOrNull() ?: return null
        val lon = parts[1].toDoubleOrNull() ?: return null
        if (!lat.isFinite() || !lon.isFinite()) return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    private fun fallbackCatalog(): LoadedCatalog {
        val hier = linkedMapOf(
            "Occupying Force" to listOf("Federal", "DHS", "DOJ", "ICE", "CBP", "HSI", "AMO", "FPS", "FBI", "DEA", "ATF", "USMS"),
            "DHS" to listOf("ICE", "CBP", "HSI", "AMO", "FPS"),
            "DOJ" to listOf("FBI", "DEA", "ATF", "USMS"),
            "Local LE" to listOf(
                "State Police", "AZDPS",
                "Sheriff", "PCSD", "Santa Cruz Sheriff", "Cochise Sheriff", "Pinal Sheriff", "MCSO", "Yavapai Sheriff",
                "Police", "TPD", "UAPD", "Marana PD", "Oro Valley PD", "Sahuarita PD", "South Tucson PD",
                "Nogales PD", "Sierra Vista PD", "Benson PD", "Casa Grande PD", "Phoenix PD", "Mesa PD"
            ),
            "Civilian" to emptyList(),
            "Commercial" to emptyList(),
            "Firefighter/EMS" to emptyList(),
            "Military" to emptyList()
        )
        val c2p = LinkedHashMap<String, Pair<String, String>>()
        for ((p, kids) in hier) {
            for (c in kids) {
                val k = c.lowercase(Locale.US)
                if (!c2p.containsKey(k) || p != "Occupying Force") c2p[k] = p to c
            }
        }
        return LoadedCatalog(
            suspicionLevels = listOf(
                SuspicionLevel(-1.0, "CLEARLY_BENIGN", "Clearly Benign", "Claramente Civil"),
                SuspicionLevel(-0.5, "LIKELY_BENIGN", "Likely Benign", "Probablemente Civil"),
                SuspicionLevel(0.0, "UNSURE", "Unsure / Neutral", "Incierto / Neutral"),
                SuspicionLevel(0.5, "LIKELY_SUSPICIOUS", "Likely Tactical", "Probablemente Tactico"),
                SuspicionLevel(1.0, "CONFIRMED_SUSPICIOUS", "Confirmed Tactical", "Tactico Confirmado")
            ),
            affiliationHierarchy = hier,
            childToParent = c2p,
            benignAffiliations = setOf("civilian", "commercial", "firefighter/ems"),
            militaryAffiliations = setOf("military"),
            defaultSuspicion = mapOf(
                "Civilian" to -1.0,
                "Commercial" to -1.0,
                "Firefighter/EMS" to -1.0,
                "Military" to 1.0,
                "Occupying Force" to 0.5,
                "Federal" to 0.5,
                "DHS" to 1.0,
                "ICE" to 1.0,
                "CBP" to 1.0,
                "HSI" to 1.0,
                "AMO" to 1.0,
                "FPS" to 1.0,
                "DOJ" to 1.0,
                "FBI" to 1.0,
                "DEA" to 1.0,
                "ATF" to 1.0,
                "USMS" to 1.0,
                "Local LE" to 0.5,
                "State Police" to 1.0,
                "AZDPS" to 1.0,
                "Sheriff" to 1.0,
                "PCSD" to 1.0,
                "Santa Cruz Sheriff" to 1.0,
                "Cochise Sheriff" to 1.0,
                "Pinal Sheriff" to 1.0,
                "MCSO" to 1.0,
                "Yavapai Sheriff" to 1.0,
                "Police" to 1.0,
                "TPD" to 1.0,
                "UAPD" to 1.0,
                "Marana PD" to 1.0,
                "Oro Valley PD" to 1.0,
                "Sahuarita PD" to 1.0,
                "South Tucson PD" to 1.0,
                "Nogales PD" to 1.0,
                "Sierra Vista PD" to 1.0,
                "Benson PD" to 1.0,
                "Casa Grande PD" to 1.0,
                "Phoenix PD" to 1.0,
                "Mesa PD" to 1.0
            ),
            subjectKinds = listOf(
                SubjectKindItem("VEHICLE", "Vehicle", "Vehiculo"),
                SubjectKindItem("AIRCRAFT", "Aircraft", "Aeronave"),
                SubjectKindItem("DRONE", "Drone", "Dron"),
                SubjectKindItem("AGENT", "Agent", "Agente"),
                SubjectKindItem("FACILITY", "Facility", "Instalacion"),
                SubjectKindItem("ACCESSORY", "Accessory", "Equipo")
            ),
            accessoryTypes = mapOf(
                "le" to listOf("Fleet Router", "Tactical Drone", "ALPR Camera", "Surveillance Trailer", "Body Cam", "P25 Radio"),
                "civilian" to listOf("Civilian Home Router", "Personal Phone / Hotspot", "Consumer Drone", "Delivery / Commercial Vehicle"),
                "fire_ems" to listOf("Fire / EMS Apparatus", "Medical Helicopter", "Emergency Radio"),
                "military" to listOf("Military Tactical Vehicle", "Military Aircraft / UAS", "Military Comms / Radar")
            ),
            vehicleCatalog = listOf(
                CatalogEntry("Chevrolet", "Tahoe", "SUV", aliases = listOf("Chevy", "PPV")),
                CatalogEntry("Ford", "Explorer", "SUV", aliases = listOf("PIU"))
            ),
            droneCatalog = listOf(
                CatalogEntry("DJI", "Matrice 30", "M30T", airframe = "Enterprise Quadcopter")
            ),
            aircraftCatalog = listOf(
                CatalogEntry("Airbus Helicopters", "H125 / AS350", "AS350 B3e", "AS50", "Helicopter", listOf("H125", "AS350")),
                CatalogEntry("Cessna", "208 Caravan", "208B Grand Caravan EX", "C208", "Turboprop"),
                CatalogEntry("Bell", "407", "407GXi", "B407", "Helicopter")
            )
        )
    }
}
