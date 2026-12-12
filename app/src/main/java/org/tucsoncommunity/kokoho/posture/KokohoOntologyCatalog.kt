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
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.FleetOuiSig
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.InvestigativeWatchlists
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.CatalogJson
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.OrgUnitNode
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapTimeWindow
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.MapConfirmationFilter
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.DEFAULT_DECAY_MINUTES
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.watchedTargetsForEnabled
import org.tucsoncommunity.kokoho.posture.KokohoSignatures.invalidateSignatureMemoCaches

/**
 * Ontology v3 catalog loading, regional org-unit taxonomy tree, agency/map/aircraft visibility
 * filters, map time window opacity, and rolling decay parameters.
 */
object KokohoOntologyCatalog {
    private const val KEY_ENABLED_AGENCIES = "enabled_agencies_v2"
    private const val KEY_MAP_VISIBLE_AGENCIES = "map_visible_agencies_v1"
    private const val KEY_MAP_LOCATIONS_VISIBLE = "map_locations_visible_v1"
    private const val KEY_LOCATIONS_ALARM_ENABLED = "locations_alarm_enabled_v1"
    private const val KEY_IMPERIAL_UNITS = "imperial_units"
    private const val KEY_AUXNET_ENABLED = "auxnet_enabled"
    private const val KEY_CONTRIBUTE_OBSERVATIONS = "contribute_observations"
    private const val KEY_SHARING_ACTIVE_PILL = "sharing_active_pill"
    private const val KEY_PUSH_NOTIFICATIONS = "push_notifications"
    private const val KEY_SIGNAL_DECAY_MINUTES = "signal_decay_minutes"
    private const val KEY_MAP_TIME_WINDOW = "map_time_window_v2"
    private const val KEY_MAP_HEAT_OVERLAY_ENABLED = "map_heat_overlay_enabled_v1"
    private const val KEY_MAP_CONFIRMATION_FILTER = "map_confirmation_filter_v1"
    private const val KEY_MAP_MILITARY_ENABLED = "map_military_enabled_v1"
    private const val KEY_MIL_EYE_BRANCHES = "mil_eye_branches_v1"
    private const val KEY_MIL_AIR_BRANCHES = "mil_air_branches_v1"
    private const val KEY_MIL_ALARM_BRANCHES = "mil_alarm_branches_v1"
    private const val KEY_ADSB_ENABLED = "adsb_enabled"
    private const val KEY_DRONE_ENABLED = "drone_detection_enabled"
    private const val KEY_ENABLED_AIRCRAFT_AGENCIES = "enabled_aircraft_agencies"
    private const val ASSET_FILE = "kokoho_signatures.json"

    val ALL_MILITARY_BRANCH_IDS: Set<String> = linkedSetOf(
        "DOD_NG", "DOD_ARMY", "DOD_USAF", "DOD_USN", "DOD_PMC"
    )
    val ALERTABLE_MILITARY_BRANCH_IDS: Set<String> = linkedSetOf(
        "DOD_NG", "DOD_ARMY", "DOD_USAF", "DOD_USN"
    )

    data class OntologyRfChannelRule(
        val freqMinHz: Long,
        val freqMaxHz: Long,
        val who: String,
        val branch: String? = null,
        val shortOverride: String? = null,
        val regionBbox: DoubleArray? = null,
        val label: String = "",
        val isRepeater: Boolean = false,
        val isRepeaterCapable: Boolean = false
    ) {
        fun matchesFrequency(hz: Long, toleranceHz: Long = 2_500L): Boolean =
            hz in (freqMinHz - toleranceHz)..(freqMaxHz + toleranceHz)

        fun matchesRegion(lat: Double?, lon: Double?, allowNullForRepeater: Boolean = true): Boolean {
            val bb = regionBbox ?: return true
            if (bb.size < 4) return true
            if (lat != null && lon != null && lat.isFinite() && lon.isFinite()) {
                return lat in bb[0]..bb[2] && lon in bb[1]..bb[3]
            }
            return allowNullForRepeater && isRepeater
        }
    }

    data class FleetMakePlausibility(
        val markedPatrol: Double,
        val unmarkedFederal: Double
    )

    private data class ParsedOntologyBundle(
        val threatLeaning: Map<String, Boolean>,
        val commercialDisconfirmKeywords: Set<String>,
        val rfChannelRules: List<OntologyRfChannelRule>,
        val fleetMakePlausibility: Map<String, FleetMakePlausibility>
    )

    private val FALLBACK_COMMERCIAL_DISCONFIRM_KEYWORDS: Set<String> = setOf(
        "bsro-autel", "maxisys", "maxitpms", "maxicheck", "autel-obd", "firestone",
        "ice cream", "thrifty", "water & ice", "water and ice", "ice house",
        "ice cold", "shaved ice", "snow cone", "firehouse subs"
    )

    private val FALLBACK_FLEET_MAKE_PLAUSIBILITY: Map<String, FleetMakePlausibility> = mapOf(
        "ford" to FleetMakePlausibility(1.0, 1.0),
        "dodge" to FleetMakePlausibility(1.0, 1.0),
        "chevrolet" to FleetMakePlausibility(1.0, 1.0),
        "gmc" to FleetMakePlausibility(0.95, 1.0),
        "ram" to FleetMakePlausibility(0.95, 1.0),
        "jeep" to FleetMakePlausibility(0.75, 0.95),
        "chrysler" to FleetMakePlausibility(0.70, 0.90),
        "toyota" to FleetMakePlausibility(0.10, 0.55),
        "nissan" to FleetMakePlausibility(0.10, 0.50),
        "honda" to FleetMakePlausibility(0.05, 0.45),
        "hyundai" to FleetMakePlausibility(0.05, 0.35),
        "kia" to FleetMakePlausibility(0.05, 0.35),
        "subaru" to FleetMakePlausibility(0.05, 0.35),
        "mazda" to FleetMakePlausibility(0.05, 0.35),
        "citroen" to FleetMakePlausibility(0.02, 0.10),
        "peugeot" to FleetMakePlausibility(0.02, 0.10),
        "volkswagen" to FleetMakePlausibility(0.05, 0.30),
        "mitsubishi" to FleetMakePlausibility(0.05, 0.30),
        "bmw" to FleetMakePlausibility(0.05, 0.25),
        "mercedes" to FleetMakePlausibility(0.05, 0.25),
        "audi" to FleetMakePlausibility(0.05, 0.25),
        "lexus" to FleetMakePlausibility(0.05, 0.25),
        "tesla" to FleetMakePlausibility(0.20, 0.35)
    )

    private val FALLBACK_MILITARY_RF_RULES: List<OntologyRfChannelRule> = listOf(
        OntologyRfChannelRule(407_800_000L, 410_300_000L, "MILITARY", "DOD_USAF", null, null, "Davis-Monthan DoD Trunk", true, true),
        OntologyRfChannelRule(406_150_000L, 407_799_000L, "MILITARY", "DOD_USAF", null, doubleArrayOf(31.8, -111.5, 32.6, -110.3), "Davis-Monthan AFB Base UHF", true, true),
        OntologyRfChannelRule(415_150_000L, 419_300_000L, "MILITARY", "DOD_USAF", null, doubleArrayOf(31.8, -111.5, 32.6, -110.3), "Davis-Monthan DoD Trunk Input", false, true),
        OntologyRfChannelRule(406_150_000L, 412_000_000L, "MILITARY", "DOD_ARMY", null, doubleArrayOf(31.2, -110.7, 32.0, -109.5), "Fort Huachuca / Libby AAF DoD UHF", true, true),
        OntologyRfChannelRule(406_150_000L, 410_500_000L, "MILITARY", "DOD_USAF", null, doubleArrayOf(32.4, -113.6, 33.9, -111.5), "Luke AFB / Goldwater Range DoD UHF", true, true),
        OntologyRfChannelRule(406_150_000L, 410_500_000L, "MILITARY", "DOD_USN", null, doubleArrayOf(32.3, -114.9, 33.5, -113.6), "MCAS Yuma / YPG DoD UHF", true, true),
        OntologyRfChannelRule(163_410_000L, 163_465_000L, "MILITARY", "DOD_ARMY", null, doubleArrayOf(31.2, -110.7, 32.0, -109.5), "Fort Huachuca Range / Base VHF", true, true),
        OntologyRfChannelRule(163_485_000L, 163_515_000L, "MILITARY", "DOD_NG", null, null, "DoD / National Guard Base & Fire VHF", true, true),
        OntologyRfChannelRule(163_535_000L, 163_590_000L, "MILITARY", "DOD_NG", null, doubleArrayOf(32.1, -112.0, 33.1, -110.7), "AZ ARNG Silverbell / Range VHF", true, true),
        OntologyRfChannelRule(165_085_000L, 165_115_000L, "MILITARY", "DOD_ARMY", null, null, "DoD Base / Corps of Engineers VHF", true, true),
        OntologyRfChannelRule(173_585_000L, 173_590_000L, "MILITARY", "DOD_USAF", null, null, "DoD Airfield / Security VHF", true, true)
    )

    @Volatile
    private var loaded = false

    @Volatile
    var rfChannels: List<RfChannelSig> = emptyList()
        internal set

    @Volatile
    var talkgroups: List<TalkgroupSig> = emptyList()
        private set

    @Volatile
    var fleetOuis: List<FleetOuiSig> = emptyList()
        private set

    @Volatile
    var investigativeWatchlists: InvestigativeWatchlists = InvestigativeWatchlists()
        private set


    private const val ONTOLOGY_ASSET_FILE = "kokoho_ontology.json"

    @Volatile
    private var ontologyThreatLeaningMap: Map<String, Boolean>? = null

    @Volatile
    private var ontologyCommercialDisconfirmKeywords: Set<String>? = null

    @Volatile
    private var ontologyRfChannelRules: List<OntologyRfChannelRule>? = null

    @Volatile
    private var ontologyFleetMakePlausibility: Map<String, FleetMakePlausibility>? = null

    private fun parseOntologyBundle(rawJson: String): ParsedOntologyBundle? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val root = org.json.JSONObject(rawJson)
            val whoArr = root.optJSONArray("who_nodes")
            val threatMap = HashMap<String, Boolean>(whoArr?.length() ?: 0)
            if (whoArr != null) {
                for (i in 0 until whoArr.length()) {
                    val node = whoArr.optJSONObject(i) ?: continue
                    val code = node.optString("code", "").trim().uppercase(java.util.Locale.US)
                    if (code.isNotEmpty()) {
                        threatMap[code] = if (code == "DHS_FPS") false else node.optBoolean("threat_leaning", false)
                    }
                }
            }
            val kwArr = root.optJSONArray("commercial_disconfirm_keywords")
            val kwSet = LinkedHashSet<String>((kwArr?.length() ?: 0) + FALLBACK_COMMERCIAL_DISCONFIRM_KEYWORDS.size)
            kwSet.addAll(FALLBACK_COMMERCIAL_DISCONFIRM_KEYWORDS)
            if (kwArr != null) {
                for (i in 0 until kwArr.length()) {
                    val kw = kwArr.optString(i, "").trim().lowercase(java.util.Locale.US)
                    if (kw.isNotEmpty()) kwSet.add(kw)
                }
            }
            val rfArr = root.optJSONArray("rf_channel_rules")
            val rfRules = ArrayList<OntologyRfChannelRule>(rfArr?.length() ?: 0)
            if (rfArr != null) {
                for (i in 0 until rfArr.length()) {
                    val r = rfArr.optJSONObject(i) ?: continue
                    val minMhz = r.optDouble("freq_mhz_min", Double.NaN)
                    val maxMhz = r.optDouble("freq_mhz_max", Double.NaN)
                    if (!minMhz.isFinite() || !maxMhz.isFinite() || minMhz <= 0.0 || maxMhz < minMhz) continue
                    val bbArr = r.optJSONArray("region_bbox")
                    val bbox = if (bbArr != null && bbArr.length() >= 4) {
                        val b0 = bbArr.optDouble(0, Double.NaN)
                        val b1 = bbArr.optDouble(1, Double.NaN)
                        val b2 = bbArr.optDouble(2, Double.NaN)
                        val b3 = bbArr.optDouble(3, Double.NaN)
                        if (b0.isFinite() && b1.isFinite() && b2.isFinite() && b3.isFinite()) {
                            doubleArrayOf(b0, b1, b2, b3)
                        } else null
                    } else null
                    val who = r.optString("who", "").trim().uppercase(java.util.Locale.US)
                    val branch = r.optString("branch", "").trim().uppercase(java.util.Locale.US).takeIf { it.isNotEmpty() }
                    val shortOverride = r.optString("short_override", "").trim().takeIf { it.isNotEmpty() }
                    val label = r.optString("label", "").trim()
                    rfRules += OntologyRfChannelRule(
                        freqMinHz = kotlin.math.round(minMhz * 1_000_000.0).toLong(),
                        freqMaxHz = kotlin.math.round(maxMhz * 1_000_000.0).toLong(),
                        who = who,
                        branch = branch,
                        shortOverride = shortOverride,
                        regionBbox = bbox,
                        label = label,
                        isRepeater = r.optBoolean("is_repeater", false),
                        isRepeaterCapable = r.optBoolean("is_repeater_capable", false)
                    )
                }
            }
            val makeObj = root.optJSONObject("fleet_make_plausibility")
            val makeMap = LinkedHashMap<String, FleetMakePlausibility>(FALLBACK_FLEET_MAKE_PLAUSIBILITY)
            if (makeObj != null) {
                val keys = makeObj.keys()
                while (keys.hasNext()) {
                    val rawKey = keys.next()
                    val mk = rawKey.trim().lowercase(java.util.Locale.US)
                    val entry = makeObj.optJSONObject(rawKey) ?: continue
                    if (mk.isNotEmpty()) {
                        val mp = entry.optDouble("marked_patrol", Double.NaN)
                        val uf = entry.optDouble("unmarked_federal", Double.NaN)
                        if (mp.isFinite() && uf.isFinite()) {
                            makeMap[mk] = FleetMakePlausibility(mp, uf)
                        }
                    }
                }
            }
            ParsedOntologyBundle(threatMap, kwSet, rfRules, makeMap)
        }.getOrNull()
    }

    private fun ensureOntologyBundleLoaded(context: Context? = null) {
        if (ontologyThreatLeaningMap != null &&
            ontologyCommercialDisconfirmKeywords != null &&
            ontologyRfChannelRules != null &&
            ontologyFleetMakePlausibility != null
        ) {
            return
        }
        synchronized(this) {
            if (ontologyThreatLeaningMap != null &&
                ontologyCommercialDisconfirmKeywords != null &&
                ontologyRfChannelRules != null &&
                ontologyFleetMakePlausibility != null
            ) {
                return
            }
            val effectiveCtx = context ?: org.tucsoncommunity.kokoho.KokohoApp.appContext
            var parsed: ParsedOntologyBundle? = null
            if (effectiveCtx != null) {
                parsed = runCatching {
                    effectiveCtx.assets.open(ONTOLOGY_ASSET_FILE).use { stream ->
                        parseOntologyBundle(stream.bufferedReader(Charsets.UTF_8).readText())
                    }
                }.getOrNull()
            }
            if (parsed == null && KokohoGraphNative.ensureLoaded()) {
                parsed = parseOntologyBundle(runCatching { KokohoGraphNative.nativeOntologyJson() }.getOrDefault(""))
            }
            if (parsed != null) {
                if (parsed.threatLeaning.isNotEmpty()) ontologyThreatLeaningMap = parsed.threatLeaning
                if (parsed.commercialDisconfirmKeywords.isNotEmpty()) ontologyCommercialDisconfirmKeywords = parsed.commercialDisconfirmKeywords
                if (parsed.rfChannelRules.isNotEmpty()) ontologyRfChannelRules = parsed.rfChannelRules
                if (parsed.fleetMakePlausibility.isNotEmpty()) ontologyFleetMakePlausibility = parsed.fleetMakePlausibility
            }
        }
    }

    private fun ensureOntologyThreatLeaningMap(context: Context? = null): Map<String, Boolean> {
        ensureOntologyBundleLoaded(context)
        return ontologyThreatLeaningMap ?: emptyMap()
    }

    fun isOntologyThreatLeaning(agencyId: String, fallback: Boolean = false): Boolean {
        val map = ensureOntologyThreatLeaningMap(null)
        return map[agencyId.trim().uppercase(java.util.Locale.US)] ?: fallback
    }

    fun commercialDisconfirmKeywords(context: Context? = null): Set<String> {
        ensureOntologyBundleLoaded(context)
        return ontologyCommercialDisconfirmKeywords ?: FALLBACK_COMMERCIAL_DISCONFIRM_KEYWORDS
    }

    fun matchesCommercialDisconfirmKeyword(text: String?, context: Context? = null): Boolean {
        val low = text?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        if (low.isEmpty()) return false
        return commercialDisconfirmKeywords(context).any { kw -> kw.isNotEmpty() && low.contains(kw) }
    }

    fun ontologyRfChannelRules(context: Context? = null): List<OntologyRfChannelRule> {
        ensureOntologyBundleLoaded(context)
        return ontologyRfChannelRules ?: FALLBACK_MILITARY_RF_RULES
    }

    fun matchOntologyRfRule(
        hz: Long,
        lat: Double? = null,
        lon: Double? = null,
        toleranceHz: Long = 2_500L,
        militaryOnly: Boolean = false,
        context: Context? = null
    ): OntologyRfChannelRule? {
        val rules = ontologyRfChannelRules(context)
        var bestRegional: OntologyRfChannelRule? = null
        var bestGlobal: OntologyRfChannelRule? = null
        for (rule in rules) {
            if (militaryOnly && !rule.who.equals("MILITARY", ignoreCase = true)) continue
            if (!rule.matchesFrequency(hz, toleranceHz)) continue
            if (!rule.matchesRegion(lat, lon, allowNullForRepeater = true)) continue
            if (rule.regionBbox != null) {
                if (bestRegional == null || (!bestRegional.isRepeater && rule.isRepeater)) {
                    bestRegional = rule
                }
            } else {
                if (bestGlobal == null || (!bestGlobal.isRepeater && rule.isRepeater)) {
                    bestGlobal = rule
                }
            }
        }
        return bestRegional ?: bestGlobal
    }

    fun fleetMakePlausibility(context: Context? = null): Map<String, FleetMakePlausibility> {
        ensureOntologyBundleLoaded(context)
        return ontologyFleetMakePlausibility ?: FALLBACK_FLEET_MAKE_PLAUSIBILITY
    }

    fun tpmsMakeAgencyCompatibility(
        context: Context?,
        protocolOrMake: String?,
        agency: KokohoAgency
    ): Double {
        val raw = protocolOrMake?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        if (raw.isEmpty()) return 1.0
        val table = fleetMakePlausibility(context)
        val resolvedMake = when {
            raw.contains("pmv-107j") || raw.contains("pmv_107j") || raw.contains("pmv-c210") || raw.contains("pmv_c210") -> "toyota"
            raw.contains("chevy") -> "chevrolet"
            raw == "vw" || Regex("(?i)(?:^|[^a-z0-9])vw(?:$|[^a-z0-9])").containsMatchIn(raw) -> "volkswagen"
            else -> table.keys.firstOrNull { mk ->
                raw == mk || Regex("(?i)(?:^|[^a-z0-9])${Regex.escape(mk)}(?:$|[^a-z0-9])").containsMatchIn(raw)
            }
        } ?: return 1.0
        val entry = table[resolvedMake] ?: return 1.0
        val isMarkedPatrol = agency == KokohoAgency.CITY_POLICE ||
            agency == KokohoAgency.CAMPUS_POLICE ||
            agency == KokohoAgency.COUNTY_SHERIFF ||
            agency == KokohoAgency.STATE_POLICE
        return if (isMarkedPatrol) entry.markedPatrol else entry.unmarkedFederal
    }

    internal fun clearOntologyCacheInMemory() {
        ontologyThreatLeaningMap = null
        ontologyCommercialDisconfirmKeywords = null
        ontologyRfChannelRules = null
        ontologyFleetMakePlausibility = null
    }

    /**
     * Lock-free fast path after initial load: avoids acquiring a synchronized monitor or reading
     * SharedPreferences on every lookup inside tight evaluation/rendering loops.
     */
    fun ensureLoaded(context: Context) {
        if (loaded && KokohoWitnessStore.witnessCacheLoaded && ontologyThreatLeaningMap != null) {
            return
        }
        ensureLoadedSlow(context)
    }

    @Synchronized
    private fun ensureLoadedSlow(context: Context) {
        Units.imperial = isImperialUnits(context)
        ensureOntologyThreatLeaningMap(context)
        if (loaded) {
            if (!KokohoWitnessStore.witnessCacheLoaded) {
                KokohoWitnessStore.loadWitnessCache(context)
                KokohoWitnessStore.witnessCacheLoaded = true
            }
            return
        }
        runCatching {
            context.assets.open(ASSET_FILE).use { stream ->
                val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
                val parsed = Gson().fromJson(text, CatalogJson::class.java)
                if (parsed != null) {
                    rfChannels = parsed.rfChannels
                    talkgroups = parsed.p25Talkgroups
                    fleetOuis = parsed.fleetOuis
                    investigativeWatchlists = parsed.investigativeWatchlists
                }
            }
        }
        KokohoWitnessStore.loadWitnessCache(context)
        KokohoWitnessStore.witnessCacheLoaded = true
        KokohoReferenceTables.ensureLoaded(context)
        loaded = true
        runRetroactiveCleanupV116IfNeeded(context)
    }

    @Synchronized
    fun applyRemoteSignaturesJson(json: String): Boolean {
        if (json.isBlank()) return false
        return runCatching {
            val parsed = Gson().fromJson(json, CatalogJson::class.java) ?: return false
            if (parsed.rfChannels.isNotEmpty()) rfChannels = parsed.rfChannels
            if (parsed.p25Talkgroups.isNotEmpty()) talkgroups = parsed.p25Talkgroups
            if (parsed.fleetOuis.isNotEmpty()) fleetOuis = parsed.fleetOuis
            if (parsed.investigativeWatchlists.macPrefixes.isNotEmpty() ||
                parsed.investigativeWatchlists.rfRangesHz.isNotEmpty()
            ) {
                investigativeWatchlists = parsed.investigativeWatchlists
            }
            invalidateSignatureMemoCaches()
            true
        }.getOrDefault(false)
    }

    private fun runRetroactiveCleanupV116IfNeeded(context: Context) {
        val prefs = KokohoPrefsStore.settings(context)
        if (prefs.getBoolean("retroactive_cleanup_v116_done", false)) return
        prefs.edit { putBoolean("retroactive_cleanup_v116_done", true) }
        val appCtx = context.applicationContext
        runCatching {
            val sp = KokohoPrefsStore.settings(appCtx)
            val mapSafetyKeys = sp.all.keys.filter { it.startsWith(KokohoPrefsStore.PREFIX_MAP_SAFETY) }
            if (mapSafetyKeys.isNotEmpty()) {
                sp.edit { for (k in mapSafetyKeys) remove(k) }
            }
            val panes = org.tucsoncommunity.kokoho.util.Prefs.viewPanes(appCtx)
            if ("map" !in panes) org.tucsoncommunity.kokoho.util.Prefs.setViewPanes(appCtx, panes + "map")
        }
        runCatching { org.tucsoncommunity.kokoho.data.AlertLog.purgeErroneousV116(appCtx) }
    }

    fun getEnabledAgencies(context: Context): Set<KokohoAgency> {
        ensureOntologyThreatLeaningMap(context)
        val prefs = KokohoPrefsStore.settings(context)
        val saved = prefs.getStringSet(KEY_ENABLED_AGENCIES, null)
        if (saved == null) {
            return KokohoAgency.entries.filter { it.defaultEnabled }.toSet()
        }
        val parsed = saved.mapNotNull { KokohoAgency.fromCode(it) }.toMutableSet()
        if (!prefs.getBoolean("ontology_v2_alert_migrated", false)) {
            if (KokohoAgency.CITY_POLICE in parsed || KokohoAgency.STATE_POLICE in parsed) {
                for (ag in listOf(KokohoAgency.STATE_POLICE, KokohoAgency.COUNTY_SHERIFF, KokohoAgency.CITY_POLICE, KokohoAgency.CAMPUS_POLICE)) {
                    if (ag.defaultEnabled) parsed.add(ag)
                }
            }
            if (parsed.any { it.isDhs }) {
                for (ag in KokohoAgency.DHS_AGENCIES) {
                    if (ag.defaultEnabled) parsed.add(ag)
                }
            }
            if (KokohoAgency.SUSPICIOUS.defaultEnabled) parsed.add(KokohoAgency.SUSPICIOUS)
            prefs.edit {
                putBoolean("ontology_v2_alert_migrated", true)
                putBoolean("campus_police_alert_migrated", true)
                putStringSet(KEY_ENABLED_AGENCIES, parsed.map { it.id }.toSet())
            }
        } else {
            if (!prefs.getBoolean("campus_police_alert_migrated", false)) {
                if (KokohoAgency.CITY_POLICE in parsed && KokohoAgency.CAMPUS_POLICE.defaultEnabled) {
                    parsed.add(KokohoAgency.CAMPUS_POLICE)
                }
                prefs.edit {
                    putBoolean("campus_police_alert_migrated", true)
                    putStringSet(KEY_ENABLED_AGENCIES, parsed.map { it.id }.toSet())
                }
            } else if (saved.any { it == "AZDPS" || it == "SHERIFF" || it == "POLICE" }) {
                prefs.edit { putStringSet(KEY_ENABLED_AGENCIES, parsed.map { it.id }.toSet()) }
            }
        }
        return parsed
    }

    fun setAgenciesEnabled(context: Context, targets: Set<KokohoAgency>, enabled: Boolean): Set<KokohoAgency> {
        val current = getEnabledAgencies(context).toMutableSet()
        if (enabled) current.addAll(targets) else current.removeAll(targets)
        setEnabledAgencies(context, current)
        return current
    }

    fun setAgenciesMapVisible(context: Context, targets: Set<KokohoAgency>, visible: Boolean): Set<KokohoAgency> {
        val current = getMapVisibleAgencies(context).toMutableSet()
        if (visible) current.addAll(targets) else current.removeAll(targets)
        setMapVisibleAgencies(context, current)
        return current
    }

    /** Resolves all organizational unit agencies an entity/aircraft belongs to (supports multi-unit assets like County Sheriff + SAR). */
    fun memberAgenciesForEntity(primary: KokohoAgency, label: String): Set<KokohoAgency> {
        val up = label.uppercase()
        val isCampusLabel = up.contains("UAPD") || up.contains("UA PD") || up.contains("UA POLICE") ||
            up.contains("CAMPUS POLICE") || up.contains("CAMPUS & TRANSIT") ||
            up.contains("UNIV OF AZ") || up.contains("UNIVERSITY OF ARIZONA POLICE")
        val out = linkedSetOf<KokohoAgency>()
        // Keep legacy CITY_POLICE entities carrying explicit UAPD / Campus labels cleanly isolated under Campus Police.
        if (primary == KokohoAgency.CITY_POLICE && isCampusLabel) {
            out.add(KokohoAgency.CAMPUS_POLICE)
        } else {
            out.add(primary)
        }
        if (up.contains("SARA") || up.contains("RESCUE") || up.contains("SAR")) out.add(KokohoAgency.SAR)
        if (up.contains("SHERIFF") || up.contains("PCSD") || up.contains("PCSO") || up.contains("MCSO")) out.add(KokohoAgency.COUNTY_SHERIFF)
        if (up.contains("AZDPS") || up.contains("STATE POLICE") || up.contains("TROOPER") || up.contains("HIGHWAY PATROL")) out.add(KokohoAgency.STATE_POLICE)
        if (isCampusLabel) {
            out.add(KokohoAgency.CAMPUS_POLICE)
        } else if (up.contains("POLICE") || up.contains("TPD") || up.contains("OVPD") || up.contains("SUN ")) {
            out.add(KokohoAgency.CITY_POLICE)
        }
        if (up.contains("FIRE") || up.contains("TFD")) out.add(KokohoAgency.FIRE)
        return out
    }

    fun isEntityAllowedByAgencies(primary: KokohoAgency, label: String, allowed: Set<KokohoAgency>): Boolean {
        val members = memberAgenciesForEntity(primary, label)
        return members.any { ag -> ag in allowed }
    }

    /** Data-driven hierarchical organizational unit tree parameterized by instance region (default AZ). */


    const val INSTANCE_REGION_CODE: String = "AZ"

    val ORG_UNIT_TREE: List<OrgUnitNode> = listOf(
        OrgUnitNode(
            id = "FEDERAL",
            genericLabel = "Federal",
            children = listOf(
                OrgUnitNode(
                    id = "FED_DHS",
                    genericLabel = "DHS",
                    children = listOf(
                        OrgUnitNode("DHS_ICE", "ICE", agencies = setOf(KokohoAgency.DHS_ICE)),
                        OrgUnitNode("DHS_AMO", "DHS Air (AMO)", agencies = setOf(KokohoAgency.DHS_AMO)),
                        OrgUnitNode("DHS_CBP", "CBP / Border Patrol", agencies = setOf(KokohoAgency.DHS_CBP)),
                        OrgUnitNode("DHS_HSI", "HSI", agencies = setOf(KokohoAgency.DHS_HSI)),
                        OrgUnitNode("DHS_FPS", "FPS", agencies = setOf(KokohoAgency.DHS_FPS)),
                        OrgUnitNode("DHS_INTEROP", "Federal Interop", agencies = setOf(KokohoAgency.DHS_INTEROP))
                    )
                ),
                OrgUnitNode(
                    id = "FED_DOJ",
                    genericLabel = "DOJ / Federal LE (FBI, DEA, USMS, ATF)",
                    agencies = setOf(KokohoAgency.FBI, KokohoAgency.DEA, KokohoAgency.USMS, KokohoAgency.DOJ, KokohoAgency.FEDERAL, KokohoAgency.DHS_INTEROP)
                ),
                OrgUnitNode(
                    id = "FED_MIL",
                    genericLabel = "Military",
                    agencies = setOf(KokohoAgency.MILITARY),
                    isMilitaryBranch = true,
                    requiresIntelligence = true,
                    children = listOf(
                        OrgUnitNode("DOD_NG", "National Guard", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = true),
                        OrgUnitNode("DOD_ARMY", "Army", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = true),
                        OrgUnitNode("DOD_USAF", "Air Force", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = true),
                        OrgUnitNode("DOD_USN", "Navy / USMC", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = true),
                        OrgUnitNode("DOD_PMC", "Private Military Contractors", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = true)
                    )
                )
            )
        ),
        OrgUnitNode(
            id = "STATE",
            genericLabel = "State",
            regionLabels = mapOf("AZ" to "State"),
            children = listOf(
                OrgUnitNode(
                    id = "STATE_POLICE",
                    genericLabel = "State Police / Highway Patrol",
                    regionLabels = mapOf("AZ" to "State Police (Highway Patrol / DPS)"),
                    agencies = setOf(KokohoAgency.STATE_POLICE)
                )
            )
        ),
        OrgUnitNode(
            id = "COUNTY",
            genericLabel = "County",
            regionLabels = mapOf("AZ" to "County"),
            children = listOf(
                OrgUnitNode(
                    id = "COUNTY_SHERIFF",
                    genericLabel = "County Sheriff",
                    regionLabels = mapOf("AZ" to "County Sheriff"),
                    agencies = setOf(KokohoAgency.COUNTY_SHERIFF)
                ),
                OrgUnitNode(
                    id = "COUNTY_SAR",
                    genericLabel = "Search & Rescue (County Aux)",
                    regionLabels = mapOf("AZ" to "County Search & Rescue"),
                    agencies = setOf(KokohoAgency.SAR)
                )
            )
        ),
        OrgUnitNode(
            id = "LOCAL",
            genericLabel = "Local",
            regionLabels = mapOf("AZ" to "Local (City / Campus / Transit)"),
            children = listOf(
                OrgUnitNode(
                    id = "CITY_POLICE",
                    genericLabel = "Municipal Police",
                    regionLabels = mapOf("AZ" to "Municipal Police"),
                    agencies = setOf(KokohoAgency.CITY_POLICE)
                ),
                OrgUnitNode(
                    id = "LOCAL_CAMPUS_TRANSIT",
                    genericLabel = "Campus & Transit Police",
                    regionLabels = mapOf("AZ" to "Campus & Transit Police"),
                    agencies = setOf(KokohoAgency.CAMPUS_POLICE)
                ),
                OrgUnitNode(
                    id = "LOCAL_FIRE",
                    genericLabel = "Fire / EMS",
                    regionLabels = mapOf("AZ" to "Fire / EMS"),
                    agencies = setOf(KokohoAgency.FIRE)
                )
            )
        ),
        OrgUnitNode(
            id = "DRONE",
            genericLabel = "Drones / UAS",
            agencies = setOf(KokohoAgency.DRONE)
        )
    )

    fun setEnabledAgencies(context: Context, agencies: Set<KokohoAgency>) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean("campus_police_alert_migrated", true)
            putStringSet(KEY_ENABLED_AGENCIES, agencies.map { it.id }.toSet())
        }
        runCatching {
            if (org.tucsoncommunity.kokoho.sdr.SdrRadio.isRunning()) {
                org.tucsoncommunity.kokoho.sdr.SdrRadio.config =
                    org.tucsoncommunity.kokoho.sdr.SdrRadio.config.copy(targets = watchedTargetsForEnabled(context))
            }
        }
    }

    fun toggleAgency(context: Context, agency: KokohoAgency): Set<KokohoAgency> {
        val current = getEnabledAgencies(context).toMutableSet()
        if (agency in current) current.remove(agency) else current.add(agency)
        setEnabledAgencies(context, current)
        return current
    }

    fun isMasterDhsEnabled(context: Context): Boolean =
        getEnabledAgencies(context).any { it.isDhs }

    fun setMasterDhs(context: Context, enabled: Boolean): Set<KokohoAgency> {
        val current = getEnabledAgencies(context).toMutableSet()
        if (enabled) {
            current.addAll(KokohoAgency.DHS_AGENCIES.filter { it.defaultEnabled })
        } else {
            current.removeAll(KokohoAgency.DHS_AGENCIES.toSet())
        }
        setEnabledAgencies(context, current)
        return current
    }

    // ---- Independent Map Eye (Visibility) vs Monitor Alarm Filters ----

    private fun defaultMapVisibleAgencies(context: Context? = null): Set<KokohoAgency> {
        ensureOntologyThreatLeaningMap(context)
        return KokohoAgency.entries.filter { it.defaultEnabled }.toSet()
    }

    fun getMapVisibleAgencies(context: Context): Set<KokohoAgency> {
        ensureOntologyThreatLeaningMap(context)
        val prefs = KokohoPrefsStore.settings(context)
        val saved = prefs.getStringSet(KEY_MAP_VISIBLE_AGENCIES, null)
        if (saved == null) {
            return (getEnabledAgencies(context) + defaultMapVisibleAgencies(context)).toSet()
        }
        val parsed = saved.mapNotNull { KokohoAgency.fromCode(it) }.toMutableSet()
        if (!prefs.getBoolean("ontology_v2_map_migrated", false)) {
            if (KokohoAgency.CITY_POLICE in parsed || KokohoAgency.STATE_POLICE in parsed) {
                for (ag in listOf(KokohoAgency.STATE_POLICE, KokohoAgency.COUNTY_SHERIFF, KokohoAgency.CITY_POLICE, KokohoAgency.CAMPUS_POLICE)) {
                    if (ag.defaultEnabled) parsed.add(ag)
                }
            }
            if (parsed.any { it.isDhs }) {
                for (ag in KokohoAgency.DHS_AGENCIES) {
                    if (ag.defaultEnabled) parsed.add(ag)
                }
            }
            if (KokohoAgency.SUSPICIOUS.defaultEnabled) parsed.add(KokohoAgency.SUSPICIOUS)
            prefs.edit {
                putStringSet(KEY_MAP_VISIBLE_AGENCIES, parsed.map { it.id }.toSet())
                putBoolean("ontology_v2_map_migrated", true)
                putBoolean("campus_police_map_migrated", true)
            }
        } else {
            if (!prefs.getBoolean("campus_police_map_migrated", false)) {
                if (KokohoAgency.CITY_POLICE in parsed && KokohoAgency.CAMPUS_POLICE.defaultEnabled) {
                    parsed.add(KokohoAgency.CAMPUS_POLICE)
                }
                prefs.edit {
                    putBoolean("campus_police_map_migrated", true)
                    putStringSet(KEY_MAP_VISIBLE_AGENCIES, parsed.map { it.id }.toSet())
                }
            } else if (saved.any { it == "AZDPS" || it == "SHERIFF" || it == "POLICE" }) {
                prefs.edit { putStringSet(KEY_MAP_VISIBLE_AGENCIES, parsed.map { it.id }.toSet()) }
            }
        }
        return parsed
    }

    fun setMapVisibleAgencies(context: Context, agencies: Set<KokohoAgency>) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean("campus_police_map_migrated", true)
            putStringSet(KEY_MAP_VISIBLE_AGENCIES, agencies.map { it.id }.toSet())
        }
        runCatching {
            if (org.tucsoncommunity.kokoho.sdr.SdrRadio.isRunning()) {
                org.tucsoncommunity.kokoho.sdr.SdrRadio.config =
                    org.tucsoncommunity.kokoho.sdr.SdrRadio.config.copy(targets = watchedTargetsForEnabled(context))
            }
        }
    }

    fun toggleAgencyMapVisible(context: Context, agency: KokohoAgency): Set<KokohoAgency> {
        val current = getMapVisibleAgencies(context).toMutableSet()
        if (agency in current) current.remove(agency) else current.add(agency)
        setMapVisibleAgencies(context, current)
        return current
    }

    fun isDhsMasterMapVisible(context: Context): Boolean =
        getMapVisibleAgencies(context).any { it.isDhs }

    fun setDhsMasterMapVisible(context: Context, visible: Boolean): Set<KokohoAgency> {
        val current = getMapVisibleAgencies(context).toMutableSet()
        if (visible) {
            current.addAll(KokohoAgency.DHS_AGENCIES.filter { it.defaultEnabled })
        } else {
            current.removeAll(KokohoAgency.DHS_AGENCIES.toSet())
        }
        setMapVisibleAgencies(context, current)
        return current
    }

    fun isMapLocationsVisible(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_MAP_LOCATIONS_VISIBLE, true)

    fun setMapLocationsVisible(context: Context, visible: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_LOCATIONS_VISIBLE, visible)
        }
    }

    fun isLocationsAlarmEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_LOCATIONS_ALARM_ENABLED, false)

    fun setLocationsAlarmEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_LOCATIONS_ALARM_ENABLED, enabled)
        }
    }

    /** Union of Alarm-enabled and Map-visible agencies so sensors evaluate anything either alerted or drawn on the map. */
    fun getEvaluatedAgencies(context: Context): Set<KokohoAgency> =
        getEnabledAgencies(context) + getMapVisibleAgencies(context)

    // ---- Pro / Enterprise / Military Drone Detection Toggle ----

    fun isDroneDetectionEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_DRONE_ENABLED, true) &&
            KokohoAgency.DRONE in getEnabledAgencies(context)

    fun setDroneDetectionEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_DRONE_ENABLED, enabled)
        }
        val current = getEnabledAgencies(context).toMutableSet()
        if (enabled) current.add(KokohoAgency.DRONE) else current.remove(KokohoAgency.DRONE)
        setEnabledAgencies(context, current)
    }

    // ---- Units (Imperial default: ft / mi) ----

    fun isImperialUnits(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_IMPERIAL_UNITS, true)

    fun setImperialUnits(context: Context, imperial: Boolean) {
        Units.imperial = imperial
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_IMPERIAL_UNITS, imperial)
        }
    }

    // ---- Privacy & Connected Features (Offline-first with automatic room & opt-out privacy) ----

    @Volatile
    private var sessionSharingResetDone = false

    /**
     * Ensures live sharing starts OFF ("Share") whenever the app process starts,
     * requiring an explicit tap on the Share pill to begin sharing during a session.
     */
    fun ensureSharingStartsOff(context: Context) {
        if (!sessionSharingResetDone) {
            sessionSharingResetDone = true
            KokohoPrefsStore.settings(context).edit {
                putBoolean(KEY_SHARING_ACTIVE_PILL, false)
            }
        }
    }

    /**
     * Master capability toggle in Settings > Privacy: controls whether Contribution is permitted at all.
     * When false, the top-bar Share pill is greyed out and tapping it prompts the user to enable in Settings.
     */
    fun isContributionAllowedInSettings(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_CONTRIBUTE_OBSERVATIONS, true)

    fun setContributionAllowedInSettings(context: Context, allowed: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_CONTRIBUTE_OBSERVATIONS, allowed)
            putBoolean(KEY_SHARING_ACTIVE_PILL, false)
        }
        if (!allowed) {
            KokohoHubClient.purgeContributedObservations(context)
        }
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(context)
    }

    /**
     * Quick binary Share pill state (left of Scan button). Starts OFF by default and only becomes
     * active when Contribution is allowed in Settings and the user taps the Share pill.
     */
    fun isSharingActive(context: Context): Boolean =
        isContributionAllowedInSettings(context) &&
            KokohoPrefsStore.settings(context).getBoolean(KEY_SHARING_ACTIVE_PILL, false)

    fun setSharingActive(context: Context, active: Boolean) {
        if (!isContributionAllowedInSettings(context)) return
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_SHARING_ACTIVE_PILL, active)
        }
        if (!active) {
            KokohoHubClient.purgeContributedObservations(context)
        }
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.refreshShareState(context)
    }

    fun isContributeObservationsEnabled(context: Context): Boolean =
        isSharingActive(context)

    fun setContributeObservationsEnabled(context: Context, enabled: Boolean) {
        setContributionAllowedInSettings(context, enabled)
    }

    fun isPushNotificationsEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_PUSH_NOTIFICATIONS, true)

    fun setPushNotificationsEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_PUSH_NOTIFICATIONS, enabled)
        }
        if (enabled) {
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.ensureStreamRunning(context)
        } else {
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.stopStream(context)
        }
    }

    fun isAuxnetEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context)
            .getBoolean(KEY_AUXNET_ENABLED, true) &&
            (isPushNotificationsEnabled(context) || isContributeObservationsEnabled(context))

    fun setAuxnetEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_AUXNET_ENABLED, enabled)
            putBoolean(KEY_CONTRIBUTE_OBSERVATIONS, enabled)
            putBoolean(KEY_PUSH_NOTIFICATIONS, enabled)
        }
        if (enabled) {
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.ensureStreamRunning(context)
        } else {
            KokohoHubClient.purgeContributedObservations(context)
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.stopStream(context)
            KokohoHubClient.clearCachedObjects()
        }
    }


    fun zoomGravityMergeRadiusM(zoom: Double): Double = when {
        zoom < 10.0 -> 650.0
        zoom < 11.0 -> 360.0
        zoom < 12.0 -> 180.0
        zoom < 13.0 -> 85.0
        zoom < 14.0 -> 38.0
        zoom < 15.0 -> 16.0
        zoom < 15.5 -> 6.0
        else -> 0.0
    }

    /**
     * Blends agency map colors weighted by each agency's colocated gravity mass [agencyWeights]
     * relative to a cluster's center of gravity.
     * Note: `DHS_INTEROP` (`Federal Interop`) is never used as the primary attested agency color
     * when any specific agency (`DHS_ICE`, `DHS_CBP`, `DHS_HSI`, `SHERIFF`, `POLICE`, etc.) is present.
     */
    fun mixAgencyColorsArgb(agencyWeights: Map<KokohoAgency, Double>): Int {
        val allPositive = agencyWeights.filter { it.value > 1e-6 }
        if (allPositive.isEmpty()) return KokohoAgency.DHS_CBP.mapColorArgb
        val specificPositive = allPositive.filterKeys { it != KokohoAgency.DHS_INTEROP }
        val positive = if (specificPositive.isNotEmpty()) specificPositive else allPositive
        if (positive.size == 1) return positive.keys.first().mapColorArgb

        var totalWeight = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var maxOrigChannel = 0.0

        for ((agency, w) in positive) {
            val c = agency.mapColorArgb
            val r = ((c ushr 16) and 0xFF).toDouble()
            val g = ((c ushr 8) and 0xFF).toDouble()
            val b = (c and 0xFF).toDouble()
            sumR += r * w
            sumG += g * w
            sumB += b * w
            totalWeight += w
            val peak = maxOf(r, g, b)
            if (peak > maxOrigChannel) maxOrigChannel = peak
        }
        if (totalWeight <= 0.0) return positive.keys.first().mapColorArgb

        var rMix = sumR / totalWeight
        var gMix = sumG / totalWeight
        var bMix = sumB / totalWeight

        // Preserve vibrant brightness so complementary agency blends don't wash out into muddy grey
        val mixPeak = maxOf(rMix, gMix, bMix)
        if (mixPeak in 1.0..(maxOrigChannel - 1.0)) {
            val boost = (0.35 + 0.65 * (maxOrigChannel / mixPeak)).coerceIn(1.0, 1.35)
            rMix = (rMix * boost).coerceIn(0.0, 255.0)
            gMix = (gMix * boost).coerceIn(0.0, 255.0)
            bMix = (bMix * boost).coerceIn(0.0, 255.0)
        }

        val ri = (rMix + 0.5).toInt().coerceIn(0, 255)
        val gi = (gMix + 0.5).toInt().coerceIn(0, 255)
        val bi = (bMix + 0.5).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }

    fun getMapTimeWindow(context: Context): MapTimeWindow {
        val raw = KokohoPrefsStore.settings(context)
            .getString(KEY_MAP_TIME_WINDOW, MapTimeWindow.MIN_30.id)
        return MapTimeWindow.fromId(raw)
    }

    fun getActiveMapTimeWindow(context: Context): MapTimeWindow = getMapTimeWindow(context)

    fun setMapTimeWindow(context: Context, window: MapTimeWindow) {
        KokohoPrefsStore.settings(context).edit {
            putString(KEY_MAP_TIME_WINDOW, window.id)
        }
    }

    fun isMapHeatOverlayEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context)
            .getBoolean(KEY_MAP_HEAT_OVERLAY_ENABLED, false)

    fun setMapHeatOverlayEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_HEAT_OVERLAY_ENABLED, enabled)
        }
    }

    private const val KEY_MAP_CONFIRMED_ENABLED = "map_toggle_confirmed_v1"
    private const val KEY_MAP_UNCONFIRMED_ENABLED = "map_toggle_unconfirmed_v1"
    private const val KEY_MAP_DETECTIONS_ENABLED = "map_toggle_detections_v1"
    private const val KEY_MAP_AIRCRAFT_VISIBLE = "map_toggle_aircraft_v1"
    private const val KEY_MAP_AIRCRAFT_MODE = "map_aircraft_mode_v2"

    enum class MapAircraftMode(val id: String) {
        OFF("OFF"),
        MATCHES("MATCHES"),
        ALL("ALL");

        fun next(): MapAircraftMode = when (this) {
            OFF -> MATCHES
            MATCHES -> ALL
            ALL -> OFF
        }

        companion object {
            fun fromId(raw: String?): MapAircraftMode? = when (raw?.trim()?.uppercase(java.util.Locale.US)) {
                "OFF" -> OFF
                "MATCHES" -> MATCHES
                "ALL" -> ALL
                else -> null
            }
        }
    }

    fun isMapConfirmedEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_MAP_CONFIRMED_ENABLED, true)

    fun setMapConfirmedEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_CONFIRMED_ENABLED, enabled)
        }
    }

    fun isMapUnconfirmedEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_MAP_UNCONFIRMED_ENABLED, true)

    fun setMapUnconfirmedEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_UNCONFIRMED_ENABLED, enabled)
        }
    }

    fun isMapDetectionsEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_MAP_DETECTIONS_ENABLED, true)

    fun setMapDetectionsEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_DETECTIONS_ENABLED, enabled)
        }
    }

    /** 3-state map aircraft visibility mode: OFF -> MATCHES (attributed/tactical only) -> ALL (includes unmarked nearby aircraft). */
    fun getMapAircraftMode(context: Context): MapAircraftMode {
        val sp = KokohoPrefsStore.settings(context)
        MapAircraftMode.fromId(sp.getString(KEY_MAP_AIRCRAFT_MODE, null))?.let { return it }
        return if (sp.getBoolean(KEY_MAP_AIRCRAFT_VISIBLE, true)) MapAircraftMode.MATCHES else MapAircraftMode.OFF
    }

    fun setMapAircraftMode(context: Context, mode: MapAircraftMode) {
        KokohoPrefsStore.settings(context).edit {
            putString(KEY_MAP_AIRCRAFT_MODE, mode.id)
            putBoolean(KEY_MAP_AIRCRAFT_VISIBLE, mode != MapAircraftMode.OFF)
        }
    }

    fun cycleMapAircraftMode(context: Context): MapAircraftMode {
        val next = getMapAircraftMode(context).next()
        setMapAircraftMode(context, next)
        return next
    }

    /** Visibility-only quick toggle for manned aircraft on the Map (strictly downstream of Filters; never affects Monitor alerts or Drones). */
    fun isMapAircraftVisible(context: Context): Boolean =
        getMapAircraftMode(context) != MapAircraftMode.OFF

    fun isMapAllAircraftEnabled(context: Context): Boolean =
        getMapAircraftMode(context) == MapAircraftMode.ALL

    fun setMapAircraftVisible(context: Context, enabled: Boolean) {
        setMapAircraftMode(context, if (enabled) MapAircraftMode.MATCHES else MapAircraftMode.OFF)
    }

    fun getMapConfirmationFilter(context: Context): MapConfirmationFilter {
        val raw = KokohoPrefsStore.settings(context)
            .getString(KEY_MAP_CONFIRMATION_FILTER, MapConfirmationFilter.ALL.id)
        return MapConfirmationFilter.fromId(raw)
    }

    fun setMapConfirmationFilter(context: Context, filter: MapConfirmationFilter) {
        KokohoPrefsStore.settings(context).edit {
            putString(KEY_MAP_CONFIRMATION_FILTER, filter.id)
            when (filter) {
                MapConfirmationFilter.ALL -> {
                    putBoolean(KEY_MAP_CONFIRMED_ENABLED, true)
                    putBoolean(KEY_MAP_UNCONFIRMED_ENABLED, true)
                    putBoolean(KEY_MAP_DETECTIONS_ENABLED, true)
                }
                MapConfirmationFilter.CONFIRMED -> {
                    putBoolean(KEY_MAP_CONFIRMED_ENABLED, true)
                    putBoolean(KEY_MAP_UNCONFIRMED_ENABLED, false)
                    putBoolean(KEY_MAP_DETECTIONS_ENABLED, true)
                }
                MapConfirmationFilter.UNCONFIRMED -> {
                    putBoolean(KEY_MAP_CONFIRMED_ENABLED, false)
                    putBoolean(KEY_MAP_UNCONFIRMED_ENABLED, true)
                    putBoolean(KEY_MAP_DETECTIONS_ENABLED, true)
                }
            }
        }
    }

    private val MIL_NG_REGEX = Regex("\\b(NATIONAL GUARD|ARNG|AZ ANG|AZ ARNG|ANG|SILVERBELL)\\b")
    private val MIL_USN_REGEX = Regex("\\b(NAVY|MARINE|MARINES|USMC|USN|MCAS)\\b")
    private val MIL_ARMY_REGEX = Regex("\\b(ARMY|HUACHUCA|LIBBY AAF|CORPS OF ENGINEERS)\\b")
    private val MIL_USAF_REGEX = Regex("\\b(AIR FORCE|USAF|DAVIS-MONTHAN|LUKE)\\b")

    /**
     * Resolves a military entity/track/RF signal into one of the five canonical DoD branches:
     * `"DOD_PMC"`, `"DOD_NG"`, `"DOD_ARMY"`, `"DOD_USN"`, or `"DOD_USAF"` (default fallback).
     */
    fun resolveMilitaryBranchId(
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): String {
        val exactUp = exactAgency?.trim()?.uppercase(java.util.Locale.US).orEmpty()
        val hexFromFacet = facets.firstNotNullOfOrNull { f ->
            val trimmed = f.trim()
            if (trimmed.startsWith("adsb:icao:", ignoreCase = true) || trimmed.startsWith("icao:", ignoreCase = true)) {
                trimmed.substringAfterLast(':').trim().removePrefix("~").uppercase(java.util.Locale.US).takeIf { it.length == 6 }
            } else {
                null
            }
        }
        val facetTokens = facets.map { it.trim().uppercase(java.util.Locale.US) }
        val combinedUp = buildString {
            append(label.trim().uppercase(java.util.Locale.US))
            if (!owner.isNullOrBlank()) {
                append(' ')
                append(owner.trim().uppercase(java.util.Locale.US))
            }
            if (exactUp.isNotEmpty()) {
                append(' ')
                append(exactUp)
            }
            for (ft in facetTokens) {
                append(' ')
                append(ft)
            }
        }

        if (exactUp == "DOD_PMC" ||
            exactUp == "PRIVATE_MILITARY_CONTRACTOR" ||
            facetTokens.any { it == "WHO:PRIVATE_MILITARY_CONTRACTOR" || it == "WHO:DOD_PMC" || it == "DOD_PMC" || it == "MIL:BRANCH:DOD_PMC" } ||
            combinedUp.contains("PRIVATE MILITARY CONTRACTOR") ||
            combinedUp.contains("DOD_PMC") ||
            KokohoAviationRules.isPmc(owner = owner, hex = hexFromFacet, label = label)
        ) {
            return "DOD_PMC"
        }
        if (exactUp == "DOD_NG" ||
            facetTokens.any { it == "WHO:DOD_NG" || it == "MIL:BRANCH:DOD_NG" || it == "DOD_NG" } ||
            MIL_NG_REGEX.containsMatchIn(combinedUp)
        ) {
            return "DOD_NG"
        }
        if (exactUp == "DOD_USN" ||
            exactUp == "DOD_USN_USMC" ||
            facetTokens.any { it == "WHO:DOD_USN" || it == "MIL:BRANCH:DOD_USN" || it == "DOD_USN" } ||
            MIL_USN_REGEX.containsMatchIn(combinedUp)
        ) {
            return "DOD_USN"
        }
        if (exactUp == "DOD_ARMY" ||
            facetTokens.any { it == "WHO:DOD_ARMY" || it == "MIL:BRANCH:DOD_ARMY" || it == "DOD_ARMY" } ||
            ((MIL_ARMY_REGEX.containsMatchIn(combinedUp) || combinedUp.contains("U.S. ARMY") || combinedUp.contains("USA ")) &&
                !MIL_USAF_REGEX.containsMatchIn(combinedUp) &&
                !MIL_NG_REGEX.containsMatchIn(combinedUp))
        ) {
            return "DOD_ARMY"
        }
        if (exactUp == "DOD_USAF" ||
            facetTokens.any { it == "WHO:DOD_USAF" || it == "MIL:BRANCH:DOD_USAF" || it == "DOD_USAF" } ||
            MIL_USAF_REGEX.containsMatchIn(combinedUp)
        ) {
            return "DOD_USAF"
        }
        return "DOD_USAF"
    }

    private fun readRawMilitaryBranchSet(context: Context, key: String, allowPmc: Boolean = true): MutableSet<String> {
        val prefs = KokohoPrefsStore.settings(context)
        val saved = prefs.getStringSet(key, null)
        if (saved == null) {
            // Backwards-compatible migration if legacy boolean was previously persisted without branch sets
            if (key != KEY_MIL_ALARM_BRANCHES && prefs.getBoolean(KEY_MAP_MILITARY_ENABLED, false)) {
                return ALL_MILITARY_BRANCH_IDS.toMutableSet()
            }
            return linkedSetOf()
        }
        val valid = if (allowPmc) ALL_MILITARY_BRANCH_IDS else ALERTABLE_MILITARY_BRANCH_IDS
        return saved.map { it.trim().uppercase(java.util.Locale.US) }.filterTo(linkedSetOf()) { it in valid }
    }

    private fun persistMilitaryBranchSets(
        context: Context,
        eye: Set<String>,
        air: Set<String>,
        alarm: Set<String>
    ) {
        val cleanEye = eye.filterTo(linkedSetOf()) { it in ALL_MILITARY_BRANCH_IDS }
        val cleanAir = air.filterTo(linkedSetOf()) { it in ALL_MILITARY_BRANCH_IDS }
        val cleanAlarm = alarm.filterTo(linkedSetOf()) { it in ALERTABLE_MILITARY_BRANCH_IDS }
        val anyVisual = cleanEye.isNotEmpty() || cleanAir.isNotEmpty()
        KokohoPrefsStore.settings(context).edit {
            putStringSet(KEY_MIL_EYE_BRANCHES, cleanEye)
            putStringSet(KEY_MIL_AIR_BRANCHES, cleanAir)
            putStringSet(KEY_MIL_ALARM_BRANCHES, cleanAlarm)
            putBoolean(KEY_MAP_MILITARY_ENABLED, anyVisual)
        }
        setAgenciesMapVisible(context, setOf(KokohoAgency.MILITARY), cleanEye.isNotEmpty())
        setAircraftAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), cleanAir.isNotEmpty())
        setAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), cleanAlarm.isNotEmpty())
        if (!anyVisual) {
            KokohoHubClient.purgeCachedMilitary()
            KokohoPostureEngine.purgeCachedMilitary(context)
            org.tucsoncommunity.kokoho.online.PoliceAircraft.purgeMilitaryTrails()
        }
    }

    fun getMilitaryEyeBranches(context: Context): Set<String> {
        if (!DeviceTrustManager.hasIntelligenceAccess(context)) return emptySet()
        return readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
    }

    fun getMilitaryAirBranches(context: Context): Set<String> {
        if (!DeviceTrustManager.hasIntelligenceAccess(context)) return emptySet()
        return readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
    }

    fun getMilitaryAlarmBranches(context: Context): Set<String> {
        if (!DeviceTrustManager.hasIntelligenceAccess(context)) return emptySet()
        return readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
    }

    fun setMilitaryBranchEye(context: Context, branchId: String, enabled: Boolean): Set<String> {
        val norm = branchId.trim().uppercase(java.util.Locale.US)
        val eye = readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
        val air = readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
        val alarm = readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
        if (norm in ALL_MILITARY_BRANCH_IDS) {
            if (enabled) eye.add(norm) else eye.remove(norm)
        }
        val nextAlarm = if (eye.isEmpty() && air.isEmpty()) emptySet() else alarm
        persistMilitaryBranchSets(context, eye, air, nextAlarm)
        return getMilitaryEyeBranches(context)
    }

    fun setMilitaryBranchAir(context: Context, branchId: String, enabled: Boolean): Set<String> {
        val norm = branchId.trim().uppercase(java.util.Locale.US)
        val eye = readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
        val air = readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
        val alarm = readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
        if (norm in ALL_MILITARY_BRANCH_IDS) {
            if (enabled) air.add(norm) else air.remove(norm)
        }
        val nextAlarm = if (eye.isEmpty() && air.isEmpty()) emptySet() else alarm
        persistMilitaryBranchSets(context, eye, air, nextAlarm)
        return getMilitaryAirBranches(context)
    }

    fun setMilitaryBranchAlarm(context: Context, branchId: String, enabled: Boolean): Set<String> {
        val norm = branchId.trim().uppercase(java.util.Locale.US)
        val eye = readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
        val air = readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
        val alarm = readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
        // DOD_PMC is never allowed in alarm branches because PMC alerts are suppressed.
        if (norm in ALERTABLE_MILITARY_BRANCH_IDS) {
            if (enabled) alarm.add(norm) else alarm.remove(norm)
        }
        persistMilitaryBranchSets(context, eye, air, alarm)
        return getMilitaryAlarmBranches(context)
    }

    fun setAllMilitaryEye(context: Context, enabled: Boolean): Set<String> {
        val eye = if (enabled) ALL_MILITARY_BRANCH_IDS else emptySet()
        val air = readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
        val alarm = if (eye.isEmpty() && air.isEmpty()) emptySet() else readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
        persistMilitaryBranchSets(context, eye, air, alarm)
        return getMilitaryEyeBranches(context)
    }

    fun setAllMilitaryAir(context: Context, enabled: Boolean): Set<String> {
        val eye = readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
        val air = if (enabled) ALL_MILITARY_BRANCH_IDS else emptySet()
        val alarm = if (eye.isEmpty() && air.isEmpty()) emptySet() else readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false)
        persistMilitaryBranchSets(context, eye, air, alarm)
        return getMilitaryAirBranches(context)
    }

    fun setAllMilitaryAlarm(context: Context, enabled: Boolean): Set<String> {
        val eye = readRawMilitaryBranchSet(context, KEY_MIL_EYE_BRANCHES, allowPmc = true)
        val air = readRawMilitaryBranchSet(context, KEY_MIL_AIR_BRANCHES, allowPmc = true)
        val alarm = if (enabled) ALERTABLE_MILITARY_BRANCH_IDS else emptySet()
        persistMilitaryBranchSets(context, eye, air, alarm)
        return getMilitaryAlarmBranches(context)
    }

    fun isMilitaryEntityVisible(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean {
        val branches = getMilitaryEyeBranches(context)
        if (branches.isEmpty()) return false
        return resolveMilitaryBranchId(label, facets, owner, exactAgency) in branches
    }

    fun isMilitaryAircraftVisible(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean {
        val branches = getMilitaryAirBranches(context)
        if (branches.isEmpty()) return false
        return resolveMilitaryBranchId(label, facets, owner, exactAgency) in branches
    }

    fun isMilitaryAlertEnabled(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean {
        val branches = getMilitaryAlarmBranches(context)
        if (branches.isEmpty()) return false
        val branch = resolveMilitaryBranchId(label, facets, owner, exactAgency)
        return branch != "DOD_PMC" && branch in branches
    }

    /**
     * Discreet Military airspace/corridor filter (`include_military=1`), strictly gated on
     * `DeviceTrustManager.hasIntelligenceAccess(context)` (`INTELLIGENCE` or `OWNER`).
     * True whenever ANY Military branch eye OR aircraft toggle is enabled.
     */
    fun isMapMilitaryEnabled(context: Context): Boolean =
        DeviceTrustManager.hasIntelligenceAccess(context) &&
            (getMilitaryEyeBranches(context).isNotEmpty() || getMilitaryAirBranches(context).isNotEmpty())

    fun setMapMilitaryEnabled(context: Context, enabled: Boolean) {
        val branches = if (enabled) ALL_MILITARY_BRANCH_IDS else emptySet()
        val alarm = if (enabled) readRawMilitaryBranchSet(context, KEY_MIL_ALARM_BRANCHES, allowPmc = false) else emptySet()
        persistMilitaryBranchSets(context, branches, branches, alarm)
    }

    fun clearMilitaryOnRevocation(context: Context) {
        KokohoPrefsStore.settings(context).edit {
            remove(KEY_MAP_MILITARY_ENABLED)
            remove(KEY_MIL_EYE_BRANCHES)
            remove(KEY_MIL_AIR_BRANCHES)
            remove(KEY_MIL_ALARM_BRANCHES)
        }
        setAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
        setAgenciesMapVisible(context, setOf(KokohoAgency.MILITARY), false)
        setAircraftAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
        KokohoHubClient.purgeCachedMilitary()
        KokohoPostureEngine.purgeCachedMilitary(context)
        org.tucsoncommunity.kokoho.online.PoliceAircraft.purgeMilitaryTrails()
    }


    fun signalDecayMinutes(context: Context): Int =
        KokohoPrefsStore.settings(context)
            .getInt(KEY_SIGNAL_DECAY_MINUTES, DEFAULT_DECAY_MINUTES)
            .coerceIn(5, 240)

    fun setSignalDecayMinutes(context: Context, minutes: Int) {
        KokohoPrefsStore.settings(context).edit {
            putInt(KEY_SIGNAL_DECAY_MINUTES, minutes.coerceIn(5, 240))
        }
    }

    /** Duration (ms) a signal stays at 100% solid opacity on the map (default 30 min). */
    fun signalDecayMs(context: Context): Long =
        signalDecayMinutes(context) * 60_000L

    /** Total map visibility lifetime governed by the active rolling MapTimeWindow (`30m`, `3h`, or `24h`). */
    fun mapMaxVisibilityMs(context: Context): Long =
        getMapTimeWindow(context).windowMs

    /**
     * Returns the honest spatial uncertainty radius without artificially expanding rings over time.
     * Aging toward the end of the selected map window is communicated via opacity fade (`mapWindowOpacity`)
     * rather than growing the circle outward.
     */
    fun projectRollingRadiusM(
        window: MapTimeWindow,
        ageMs: Long,
        baseRadiusM: Int,
        isPinpointed: Boolean = false
    ): Int {
        if (isPinpointed) return baseRadiusM.coerceAtLeast(15)
        return baseRadiusM.coerceAtLeast(20)
    }

    /**
     * Window-specific rolling opacity curve (`30m` | `3h` | `24h` | `1wk` | `1mo` | `Heat`):
     *  - `30m`: fades continuously across `0..30m` (`1.00 -> 0.16`).
     *  - `3h`: stays full (`1.00`) across `0..150m` (`2h 30m`), fading over `-30m` (`150m..180m`).
     *  - `24h`: stays full (`1.00`) across `0..23h`, fading over `-1h` (`23h..24h`).
     *  - `1wk`: stays full (`1.00`) across `0..6d`, fading at `-1d` (`6d..7d`).
     *  - `1mo`: stays full (`1.00`) across `0..23d`, fading at `-1wk` (`23d..30d`).
     *  - `Heat`: `N/A` fade (`1.00` across all-time; rendered as 50% opacity smooth non-hexagonal heatmap).
     */
    fun mapWindowOpacity(window: MapTimeWindow, ageMs: Long): Float {
        val age = ageMs.coerceAtLeast(0L)
        if (age > window.windowMs) return 0f
        val floor = 0.16f
        return when (window) {
            MapTimeWindow.MIN_30 -> {
                val frac = (age.toFloat() / (30 * 60_000f)).coerceIn(0f, 1f)
                (1.0f - (1.0f - floor) * frac).coerceIn(floor, 1.0f)
            }
            MapTimeWindow.HOURS_3 -> {
                val fadeStart = 150 * 60_000L
                val fadeSpan = 30 * 60_000f
                if (age <= fadeStart) 1.0f
                else {
                    val frac = ((age - fadeStart).toFloat() / fadeSpan).coerceIn(0f, 1f)
                    (1.0f - (1.0f - floor) * frac).coerceIn(floor, 1.0f)
                }
            }
            MapTimeWindow.HOURS_24 -> {
                val fadeStart = 23L * 60 * 60_000L
                val fadeSpan = 60 * 60_000f
                if (age <= fadeStart) 1.0f
                else {
                    val frac = ((age - fadeStart).toFloat() / fadeSpan).coerceIn(0f, 1f)
                    (1.0f - (1.0f - floor) * frac).coerceIn(floor, 1.0f)
                }
            }
            MapTimeWindow.WEEK_1 -> {
                val dayMs = 24L * 60 * 60_000L
                val fadeStart = 6L * dayMs
                val fadeSpan = dayMs.toFloat()
                if (age <= fadeStart) 1.0f
                else {
                    val frac = ((age - fadeStart).toFloat() / fadeSpan).coerceIn(0f, 1f)
                    (1.0f - (1.0f - floor) * frac).coerceIn(floor, 1.0f)
                }
            }
            MapTimeWindow.MONTH_1 -> {
                val dayMs = 24L * 60 * 60_000L
                val fadeStart = 23L * dayMs
                val fadeSpan = (7L * dayMs).toFloat()
                if (age <= fadeStart) 1.0f
                else {
                    val frac = ((age - fadeStart).toFloat() / fadeSpan).coerceIn(0f, 1f)
                    (1.0f - (1.0f - floor) * frac).coerceIn(floor, 1.0f)
                }
            }
            MapTimeWindow.HEAT -> 1.0f
        }
    }

    /** Computes opacity multiplier [0.16 .. 1.0] for a map detection of age [ageMs] in the active rolling window. */
    fun mapStalenessOpacity(context: Context, ageMs: Long): Float =
        mapWindowOpacity(getMapTimeWindow(context), ageMs)

    /**
     * Computes map opacity combining temporal staleness with multi-detection corroboration (1 -> 3+ detections)
     * and radius tightness:
     *  - Single isolated detection (`totalSightings == 1` and `distinctSignals == 1`) with wide radius is
     *    heavily underweighted (`~0.20 - 0.28`) so floor noise is subtle without dominating the map.
     *  - 2 detections step up (`~0.55`).
     *  - 3+ detections or multi-signal clusters (`distinctSignals >= 2`) with tighter derived radii (`<= 250m`)
     *    reach full vibrant opacity (`1.0`).
     */
    fun mapCorroborationOpacity(
        context: Context,
        ageMs: Long,
        totalSightings: Int,
        distinctSignals: Int,
        radiusM: Int
    ): Float {
        val staleness = mapStalenessOpacity(context, ageMs)
        val effectiveHits = if (distinctSignals >= 2) maxOf(totalSightings, distinctSignals + 1) else totalSightings
        val hitFactor = when {
            effectiveHits <= 1 -> 0.24f
            effectiveHits == 2 -> 0.56f
            effectiveHits == 3 -> 0.85f
            else -> 1.0f
        }
        val radiusFactor = when {
            radiusM <= 120 -> 1.18f
            radiusM <= 260 -> 1.05f
            radiusM <= 550 -> 0.90f
            radiusM <= 1000 -> 0.72f
            else -> 0.55f
        }
        return (staleness * hitFactor * radiusFactor).coerceIn(0.14f, 1.0f)
    }

    // ---- ADS-B Aircraft Options (DHS & Circling Spy Planes ON by default) ----

    fun isAdsbEnabled(context: Context): Boolean =
        KokohoPrefsStore.settings(context).getBoolean(KEY_ADSB_ENABLED, true)

    fun setAdsbEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_ADSB_ENABLED, enabled)
        }
    }

    fun getEnabledAircraftAgencies(context: Context): Set<KokohoAgency> {
        val prefs = KokohoPrefsStore.settings(context)
        val saved = prefs.getStringSet(KEY_ENABLED_AIRCRAFT_AGENCIES, null)
        if (saved == null) {
            if (!prefs.getBoolean("police_default_air_v1318_migrated", false)) {
                prefs.edit { putBoolean("police_default_air_v1318_migrated", true) }
            }
            return setOf(
                KokohoAgency.DHS_AMO,
                KokohoAgency.DHS_CBP,
                KokohoAgency.DHS_ICE,
                KokohoAgency.FBI,
                KokohoAgency.DEA,
                KokohoAgency.USMS,
                KokohoAgency.DOJ,
                KokohoAgency.FEDERAL,
                KokohoAgency.AZDPS,
                KokohoAgency.POLICE,
                KokohoAgency.SUSPICIOUS
            )
        }
        val parsed = saved.mapNotNull { KokohoAgency.fromCode(it) }.toMutableSet()
        if (!prefs.getBoolean("police_default_air_v1318_migrated", false)) {
            parsed.add(KokohoAgency.POLICE)
            prefs.edit {
                putStringSet(KEY_ENABLED_AIRCRAFT_AGENCIES, parsed.map { it.id }.toSet())
                putBoolean("police_default_air_v1318_migrated", true)
            }
        }
        if (!prefs.getBoolean("taxonomy_v140_air_migrated", false)) {
            if (KokohoAgency.DHS_INTEROP in parsed || parsed.any { it.isDhs }) {
                parsed.addAll(listOf(KokohoAgency.FBI, KokohoAgency.DEA, KokohoAgency.USMS, KokohoAgency.DOJ, KokohoAgency.FEDERAL))
            }
            if (KokohoAgency.POLICE in parsed) {
                parsed.add(KokohoAgency.AZDPS)
            }
            parsed.add(KokohoAgency.SUSPICIOUS)
            prefs.edit {
                putStringSet(KEY_ENABLED_AIRCRAFT_AGENCIES, parsed.map { it.id }.toSet())
                putBoolean("taxonomy_v140_air_migrated", true)
            }
        }
        return parsed
    }

    fun setEnabledAircraftAgencies(context: Context, agencies: Set<KokohoAgency>) {
        KokohoPrefsStore.settings(context).edit {
            putStringSet(KEY_ENABLED_AIRCRAFT_AGENCIES, agencies.map { it.id }.toSet())
        }
    }

    fun setAircraftAgenciesEnabled(context: Context, agencies: Set<KokohoAgency>, enabled: Boolean): Set<KokohoAgency> {
        val current = getEnabledAircraftAgencies(context).toMutableSet()
        if (enabled) current.addAll(agencies) else current.removeAll(agencies)
        setEnabledAircraftAgencies(context, current)
        return current
    }

    fun isDhsAircraftEnabled(context: Context): Boolean =
        getEnabledAircraftAgencies(context).any { it.isDhs }

    fun setDhsAircraftEnabled(context: Context, enabled: Boolean): Set<KokohoAgency> {
        val current = getEnabledAircraftAgencies(context).toMutableSet()
        if (enabled) {
            current.add(KokohoAgency.DHS_AMO)
            current.add(KokohoAgency.DHS_CBP)
            current.add(KokohoAgency.DHS_ICE)
        } else {
            current.removeAll { it.isDhs }
        }
        setEnabledAircraftAgencies(context, current)
        return current
    }

    fun toggleAircraftAgency(context: Context, agency: KokohoAgency): Set<KokohoAgency> {
        val current = getEnabledAircraftAgencies(context).toMutableSet()
        if (agency in current) current.remove(agency) else current.add(agency)
        setEnabledAircraftAgencies(context, current)
        return current
    }
}
