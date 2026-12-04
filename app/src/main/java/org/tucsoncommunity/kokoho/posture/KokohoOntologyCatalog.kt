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
    private const val KEY_ADSB_ENABLED = "adsb_enabled"
    private const val KEY_DRONE_ENABLED = "drone_detection_enabled"
    private const val KEY_ENABLED_AIRCRAFT_AGENCIES = "enabled_aircraft_agencies"
    private const val ASSET_FILE = "kokoho_signatures.json"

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

    private fun parseOntologyThreatLeaning(rawJson: String): Map<String, Boolean> {
        if (rawJson.isBlank()) return emptyMap()
        return runCatching {
            val root = org.json.JSONObject(rawJson)
            val arr = root.optJSONArray("who_nodes") ?: return emptyMap()
            val out = HashMap<String, Boolean>(arr.length())
            for (i in 0 until arr.length()) {
                val node = arr.optJSONObject(i) ?: continue
                val code = node.optString("code", "").trim().uppercase()
                if (code.isNotEmpty()) {
                    out[code] = if (code == "DHS_FPS") false else node.optBoolean("threat_leaning", false)
                }
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun ensureOntologyThreatLeaningMap(context: Context? = null): Map<String, Boolean> {
        ontologyThreatLeaningMap?.takeIf { it.isNotEmpty() }?.let { return it }
        synchronized(this) {
            ontologyThreatLeaningMap?.takeIf { it.isNotEmpty() }?.let { return it }
            var parsed: Map<String, Boolean> = emptyMap()
            if (context != null) {
                parsed = runCatching {
                    context.assets.open(ONTOLOGY_ASSET_FILE).use { stream ->
                        parseOntologyThreatLeaning(stream.bufferedReader(Charsets.UTF_8).readText())
                    }
                }.getOrDefault(emptyMap())
            }
            if (parsed.isEmpty() && KokohoGraphNative.ensureLoaded()) {
                parsed = parseOntologyThreatLeaning(runCatching { KokohoGraphNative.nativeOntologyJson() }.getOrDefault(""))
            }
            if (parsed.isNotEmpty()) {
                ontologyThreatLeaningMap = parsed
            }
            return parsed
        }
    }

    fun isOntologyThreatLeaning(agencyId: String, fallback: Boolean = false): Boolean {
        val map = ensureOntologyThreatLeaningMap(null)
        return map[agencyId.trim().uppercase()] ?: fallback
    }


    internal fun clearOntologyCacheInMemory() {
        ontologyThreatLeaningMap = null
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
                for (ag in listOf(KokohoAgency.STATE_POLICE, KokohoAgency.COUNTY_SHERIFF, KokohoAgency.CITY_POLICE)) {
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
                putStringSet(KEY_ENABLED_AGENCIES, parsed.map { it.id }.toSet())
            }
        } else if (saved.any { it == "AZDPS" || it == "SHERIFF" || it == "POLICE" }) {
            prefs.edit { putStringSet(KEY_ENABLED_AGENCIES, parsed.map { it.id }.toSet()) }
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
        val out = linkedSetOf(primary)
        val up = label.uppercase()
        if (up.contains("SARA") || up.contains("RESCUE") || up.contains("SAR")) out.add(KokohoAgency.SAR)
        if (up.contains("SHERIFF") || up.contains("PCSD") || up.contains("PCSO") || up.contains("MCSO")) out.add(KokohoAgency.COUNTY_SHERIFF)
        if (up.contains("AZDPS") || up.contains("STATE POLICE") || up.contains("TROOPER") || up.contains("HIGHWAY PATROL")) out.add(KokohoAgency.STATE_POLICE)
        if (up.contains("POLICE") || up.contains("TPD") || up.contains("UAPD") || up.contains("OVPD") || up.contains("SUN ")) out.add(KokohoAgency.CITY_POLICE)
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
                    genericLabel = "Military (Aircraft)",
                    agencies = setOf(KokohoAgency.MILITARY),
                    isMilitaryBranch = true,
                    requiresIntelligence = false,
                    children = listOf(
                        OrgUnitNode("DOD_NG", "National Guard", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = false),
                        OrgUnitNode("DOD_ARMY", "Army", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = false),
                        OrgUnitNode("DOD_USAF", "Air Force", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = false),
                        OrgUnitNode("DOD_USN", "Navy / USMC", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = false),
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
                    agencies = setOf(KokohoAgency.CITY_POLICE)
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
                for (ag in listOf(KokohoAgency.STATE_POLICE, KokohoAgency.COUNTY_SHERIFF, KokohoAgency.CITY_POLICE)) {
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
            }
        } else if (saved.any { it == "AZDPS" || it == "SHERIFF" || it == "POLICE" }) {
            prefs.edit { putStringSet(KEY_MAP_VISIBLE_AGENCIES, parsed.map { it.id }.toSet()) }
        }
        return parsed
    }

    fun setMapVisibleAgencies(context: Context, agencies: Set<KokohoAgency>) {
        KokohoPrefsStore.settings(context).edit {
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

    /**
     * Discreet Military airspace/corridor filter (`include_military=1`), strictly gated on
     * `DeviceTrustManager.hasIntelligenceAccess(context)` (`INTELLIGENCE` or `OWNER`).
     */
    fun isMapMilitaryEnabled(context: Context): Boolean {
        return KokohoPrefsStore.settings(context)
            .getBoolean(KEY_MAP_MILITARY_ENABLED, false)
    }

    fun setMapMilitaryEnabled(context: Context, enabled: Boolean) {
        KokohoPrefsStore.settings(context).edit {
            putBoolean(KEY_MAP_MILITARY_ENABLED, enabled)
        }
        setAgenciesMapVisible(context, setOf(KokohoAgency.MILITARY), enabled)
        setAircraftAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), enabled)
        if (!enabled) {
            setAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
            KokohoHubClient.purgeCachedMilitary()
            KokohoPostureEngine.purgeCachedMilitary(context)
            org.tucsoncommunity.kokoho.online.PoliceAircraft.purgeMilitaryTrails()
        }
    }

    fun clearMilitaryOnRevocation(context: Context) {
        KokohoPrefsStore.settings(context).edit {
            remove(KEY_MAP_MILITARY_ENABLED)
        }
        setAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
        setAgenciesMapVisible(context, setOf(KokohoAgency.MILITARY), false)
        setAircraftAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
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
     * Rolling confidence-centroid radius projection across `30m`, `3h`, and `24h`:
     *  - Expands linearly from `1.00x` to `1.25x` (`+25%`) over the first `30m` without observation.
     *  - Holds that `1.25x` expanded centroid radius across `3h` and `24h`.
     */
    fun projectRollingRadiusM(
        window: MapTimeWindow,
        ageMs: Long,
        baseRadiusM: Int,
        isPinpointed: Boolean = false
    ): Int {
        if (isPinpointed) return baseRadiusM.coerceAtLeast(15)
        val clampedBase = baseRadiusM.coerceAtLeast(20)
        val thirtyMinMs = 30 * 60_000.0
        val expandFrac = (ageMs.coerceAtLeast(0L).toDouble() / thirtyMinMs).coerceIn(0.0, 1.0)
        return kotlin.math.round(clampedBase * (1.0 + 0.25 * expandFrac)).toInt().coerceAtLeast(20)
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
