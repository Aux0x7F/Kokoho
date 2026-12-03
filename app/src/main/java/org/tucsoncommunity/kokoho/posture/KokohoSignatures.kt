package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.sdr.FreqNames
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.util.Units
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Hierarchical agency taxonomy for Kokoho Ontology v2 (`2.0.0`), ordered by alerting priority:
 *  1. [DHS_ICE] ("ICE")
 *  2. [DHS_AMO] ("DHS Air": AMO & circling unlisted spy planes)
 *  3. [DHS_CBP] ("CBP")
 *  4. [DHS_HSI] ("HSI")
 *  5. Other Federal ([DHS_FPS] opt-in, [FBI], [DEA], [USMS], [DOJ], [FEDERAL], [DHS_INTEROP])
 *  6. State, County & Municipal ([STATE_POLICE], [COUNTY_SHERIFF], [CITY_POLICE], [DRONE])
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
                "OVPD", "MARANA PD", "UAPD", "CSO" -> CITY_POLICE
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

/**
 * Witness Report for a specific agent/unit (`targetKey` or `entityUuid`).
 * Submissions start as `PENDING` manual review and become `APPROVED` after server moderation.
 */
data class WitnessReportRecord(
    val targetKey: String,
    val entityUuid: String? = null,
    val agencyCode: String = "DHS_ICE",
    val department: String = "",
    val badgeNumber: String = "",
    val agentName: String = "",
    val vehicleNumber: String = "",
    val notes: String = "",
    val photoDataUrl: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val status: String = "APPROVED",
    /** Canonical v2: `"SIGHTING"`, `"FALSE_POSITIVE"`, or `"FEEDBACK"` (accepts legacy `"LE"` / `"BUG"`). */
    val reportKind: String = "SIGHTING",
    /** `"AGENT"`, `"VEHICLE"`, `"ACCESSORY"`, `"DEVICE"`, or `"FEEDBACK"` */
    val subjectKind: String = "AGENT",
    val personId: String? = null,
    val titleOrRole: String = "",
    val email: String = "",
    val phone: String = "",
    val suiteOrAddress: String = "",
    val managedBy: String = "",
    val plateNumber: String = "",
    val plateState: String = "AZ",
    val partialPlate: Boolean = false,
    val vehicleColor: String = "",
    val vehicleBodyType: String = "",
    val vehicleMake: String = "",
    val vehicleModel: String = "",
    val vehicleVersion: String = "",
    val vehicleYear: String = "",
    val icaoType: String = "",
    val customTags: List<String>? = null,
    val agencyPills: List<String>? = null,
    val suspicionRating: Double? = null,
    val confidencePct: Int = 85,
    val vehicleDescription: String = "",
    val accessoryKind: String = "",
    val photoDataUrls: List<String>? = null,
    val locationMode: String = "",
    val location: String = "",
    val lat: Double? = null,
    val lon: Double? = null,
    val nearbySignals: List<RecentSignalRingBuffer.NearbySignalDto>? = null,
    val verificationBasis: String? = null,
    val packetSnapshotJson: String? = null
) {
    val isApproved: Boolean
        get() = status.isBlank() || status.equals("APPROVED", ignoreCase = true)

    val isSighting: Boolean
        get() = reportKind.equals("SIGHTING", ignoreCase = true) || reportKind.equals("LE", ignoreCase = true)

    val isFeedback: Boolean
        get() = reportKind.equals("FEEDBACK", ignoreCase = true) || reportKind.equals("BUG", ignoreCase = true)

    fun allPhotos(): List<String> {
        val list = ArrayList<String>()
        photoDataUrls?.filter { it.isNotBlank() }?.let { list.addAll(it) }
        if (!photoDataUrl.isNullOrBlank() && photoDataUrl !in list) {
            list.add(0, photoDataUrl)
        }
        return list
    }
}

object KokohoSignatures {

    private const val PREFS = "kokoho_agency_prefs"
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
    private const val KEY_WHITELISTED_ENTITIES = "whitelisted_entities"
    private const val KEY_WATCHED_ENTITIES = "watched_entities"
    private const val KEY_CUSTOM_ENTITY_PREFIX = "custom_entity_label_"
    private const val KEY_WITNESS_REPORTS_JSON = "witness_reports_json"
    private const val ASSET_FILE = "kokoho_signatures.json"

    /** Monitor and notification active alert window: 3 hours. */
    const val MONITOR_ACTIVE_WINDOW_MS = 3 * 3_600_000L

    /** Maximum detection age at which Monitor/Notification posture can reach RED (30 minutes); 30m..3h is capped at ORANGE. */
    const val MONITOR_RED_MAX_AGE_MS = 30 * 60_000L

    fun capMonitorPostureByAge(posture: PostureColor, ageMs: Long): PostureColor {
        if (ageMs > MONITOR_ACTIVE_WINDOW_MS) return PostureColor.GREEN
        if (ageMs > MONITOR_RED_MAX_AGE_MS && posture == PostureColor.RED) return PostureColor.ORANGE
        return posture
    }

    /** Map view solid opacity window (default 30 min) and linear fade window (+2 hours = 120 min). */
    const val DEFAULT_DECAY_MINUTES = 30
    const val MAP_FADE_SPAN_MS = 120 * 60_000L
    val DECAY_MINUTE_CHOICES = listOf(15, 30, 60, 120)

    data class RfChannelSig(
        val hz: Long = 0L,
        val nac: String? = null,
        val mode: String = "P25",
        val alpha: String = "",
        val description: String = "",
        val agency: String = "DHS_CBP",
        val role: String = "REPEATER"
    ) {
        val agencyEnum: KokohoAgency get() = KokohoAgency.fromCode(agency) ?: KokohoAgency.UNKNOWN
        val friendlyLabel: String get() = agencyEnum.friendlyLabel
        /** Solidly exclude Repeaters and Control Channels from proximity alerting. */
        val isAlertableDirectOrMobile: Boolean
            get() = role != "REPEATER" && role != "CONTROL_CHANNEL"
    }

    data class TalkgroupSig(
        val minTg: Int = 0,
        val maxTg: Int = 0,
        val agency: String = "POLICE",
        val label: String = ""
    ) {
        val agencyEnum: KokohoAgency get() = KokohoAgency.fromCode(agency) ?: KokohoAgency.UNKNOWN
        val friendlyLabel: String get() = agencyEnum.friendlyLabel
    }

    data class FleetOuiSig(
        val prefix: String = "",
        val agency: String = "DHS_CBP",
        val label: String = "",
        val confidence: Int = 75
    ) {
        val agencyEnum: KokohoAgency get() = KokohoAgency.fromCode(agency) ?: KokohoAgency.UNKNOWN
        val friendlyLabel: String get() = agencyEnum.friendlyLabel
    }

    enum class WatchlistTier {
        /** Confirmed high-specificity alerting signatures & corroborated agency TPMS wheel-sets (`learned_tpms_v1`). */
        TIER_A,
        /** Non-alerting investigative candidates: wide candidate MAC blocks, investigative RF ranges, and all non-own TPMS. */
        TIER_B,
        /** Ordinary ambient background signals (including excluded own-vehicle TPMS). */
        AMBIENT
    }

    data class InvestigativeMacPrefix(
        @SerializedName("prefix") val prefix: String = "",
        @SerializedName("vendor") val vendor: String = "",
        @SerializedName("rationale") val rationale: String = ""
    )

    data class InvestigativeRfRange(
        @SerializedName("min_hz") val minHz: Long = 0L,
        @SerializedName("max_hz") val maxHz: Long = 0L,
        @SerializedName("mode") val mode: String = "",
        @SerializedName("rationale") val rationale: String = ""
    )

    data class InvestigativeWatchlists(
        @SerializedName("include_all_tpms") val includeAllTpms: Boolean = true,
        @SerializedName("exclude_own_vehicle_tpms") val excludeOwnVehicleTpms: Boolean = true,
        @SerializedName("facet_prefixes") val facetPrefixes: List<String> = listOf("hw:kit:tpms:", "tpms:"),
        @SerializedName("mac_prefixes") val macPrefixes: List<InvestigativeMacPrefix> = emptyList(),
        @SerializedName("rf_ranges_hz") val rfRangesHz: List<InvestigativeRfRange> = emptyList()
    )

    private data class CatalogJson(
        @SerializedName("schemaVersion") val schemaVersion: Int = 2,
        @SerializedName("rfChannels") val rfChannels: List<RfChannelSig> = emptyList(),
        @SerializedName("p25Talkgroups") val p25Talkgroups: List<TalkgroupSig> = emptyList(),
        @SerializedName("fleetOuis") val fleetOuis: List<FleetOuiSig> = emptyList(),
        @SerializedName("investigative_watchlists") val investigativeWatchlists: InvestigativeWatchlists = InvestigativeWatchlists()
    )

    @Volatile
    private var loaded = false

    @Volatile
    var rfChannels: List<RfChannelSig> = emptyList()
        private set

    @Volatile
    var talkgroups: List<TalkgroupSig> = emptyList()
        private set

    @Volatile
    var fleetOuis: List<FleetOuiSig> = emptyList()
        private set

    @Volatile
    var investigativeWatchlists: InvestigativeWatchlists = InvestigativeWatchlists()
        private set

    @Volatile
    private var witnessCache: MutableMap<String, WitnessReportRecord> = mutableMapOf()

    @Volatile
    private var witnessCacheLoaded = false

    private const val WITNESS_PHOTOS_DIR = "witness_photos"
    private const val WITNESS_PHOTO_FILE_PREFIX = "file:witness_photos/"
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

    private val prefsIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-sig-io").apply { isDaemon = true }
    }
    private val tpmsPersistPending = java.util.concurrent.atomic.AtomicBoolean(false)

    private const val KEY_CONFIRMED_EVIDENCE_FACETS = "confirmed_evidence_facets_v1"
    private val confirmedEvidenceFacets: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val whitelistedEntitiesCache: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val watchedEntitiesCache: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var whitelistedLoaded = false
    @Volatile private var watchedLoaded = false

    private fun isSynchronousTestEnv(): Boolean =
        android.os.Looper.getMainLooper() == null ||
            android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true

    fun isConfirmedHardwareFacet(facetKey: String): Boolean =
        facetKey.trim() in confirmedEvidenceFacets

    fun clearWitnessAndConfirmedCacheInMemory() {
        ontologyThreatLeaningMap = null
        witnessCache.clear()
        witnessCacheLoaded = false
        suspicionFeedbackCache.clear()
        suspicionFeedbackLoaded = false
        confirmedEvidenceFacets.clear()
        whitelistedEntitiesCache.clear()
        watchedEntitiesCache.clear()
        whitelistedLoaded = false
        watchedLoaded = false
        ownTpmsCache.clear()
        learnedTpmsCache.clear()
        tpmsIntelLoaded = false
        invalidateSignatureMemoCaches()
    }

    @Synchronized
    fun ensureLoaded(context: Context) {
        Units.imperial = isImperialUnits(context)
        ensureOntologyThreatLeaningMap(context)
        if (loaded) {
            if (!witnessCacheLoaded) {
                loadWitnessCache(context)
                witnessCacheLoaded = true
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
        loadWitnessCache(context)
        witnessCacheLoaded = true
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
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("retroactive_cleanup_v116_done", false)) return
        prefs.edit { putBoolean("retroactive_cleanup_v116_done", true) }
        val appCtx = context.applicationContext
        runCatching {
            appCtx.getSharedPreferences("map_safety", Context.MODE_PRIVATE).edit { clear() }
            val panes = org.tucsoncommunity.kokoho.util.Prefs.viewPanes(appCtx)
            if ("map" !in panes) org.tucsoncommunity.kokoho.util.Prefs.setViewPanes(appCtx, panes + "map")
        }
        runCatching { org.tucsoncommunity.kokoho.data.AlertLog.purgeErroneousV116(appCtx) }
    }

    fun getEnabledAgencies(context: Context): Set<KokohoAgency> {
        ensureOntologyThreatLeaningMap(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
    data class OrgUnitNode(
        val id: String,
        val genericLabel: String,
        val regionLabels: Map<String, String> = emptyMap(),
        val agencies: Set<KokohoAgency> = emptySet(),
        val isMilitaryBranch: Boolean = false,
        val requiresIntelligence: Boolean = false,
        val children: List<OrgUnitNode> = emptyList()
    ) {
        fun displayLabel(regionCode: String = INSTANCE_REGION_CODE): String =
            regionLabels[regionCode.uppercase()] ?: genericLabel

        fun allAgencies(): Set<KokohoAgency> =
            agencies + children.flatMap { it.allAgencies() }
    }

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
                        OrgUnitNode("DOD_PMC", "Private Military Contractor", agencies = setOf(KokohoAgency.MILITARY), isMilitaryBranch = true, requiresIntelligence = false)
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAP_LOCATIONS_VISIBLE, true)

    fun setMapLocationsVisible(context: Context, visible: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_LOCATIONS_VISIBLE, visible)
        }
    }

    fun isLocationsAlarmEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_LOCATIONS_ALARM_ENABLED, false)

    fun setLocationsAlarmEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_LOCATIONS_ALARM_ENABLED, enabled)
        }
    }

    /** Union of Alarm-enabled and Map-visible agencies so sensors evaluate anything either alerted or drawn on the map. */
    fun getEvaluatedAgencies(context: Context): Set<KokohoAgency> =
        getEnabledAgencies(context) + getMapVisibleAgencies(context)

    // ---- Pro / Enterprise / Military Drone Detection Toggle ----

    fun isDroneDetectionEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DRONE_ENABLED, true) &&
            KokohoAgency.DRONE in getEnabledAgencies(context)

    fun setDroneDetectionEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_DRONE_ENABLED, enabled)
        }
        val current = getEnabledAgencies(context).toMutableSet()
        if (enabled) current.add(KokohoAgency.DRONE) else current.remove(KokohoAgency.DRONE)
        setEnabledAgencies(context, current)
    }

    // ---- Units (Imperial default: ft / mi) ----

    fun isImperialUnits(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_IMPERIAL_UNITS, true)

    fun setImperialUnits(context: Context, imperial: Boolean) {
        Units.imperial = imperial
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putBoolean(KEY_SHARING_ACTIVE_PILL, false)
            }
        }
    }

    /**
     * Master capability toggle in Settings > Privacy: controls whether Contribution is permitted at all.
     * When false, the top-bar Share pill is greyed out and tapping it prompts the user to enable in Settings.
     */
    fun isContributionAllowedInSettings(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CONTRIBUTE_OBSERVATIONS, true)

    fun setContributionAllowedInSettings(context: Context, allowed: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHARING_ACTIVE_PILL, false)

    fun setSharingActive(context: Context, active: Boolean) {
        if (!isContributionAllowedInSettings(context)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PUSH_NOTIFICATIONS, true)

    fun setPushNotificationsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_PUSH_NOTIFICATIONS, enabled)
        }
        if (enabled) {
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.ensureStreamRunning(context)
        } else {
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.stopStream(context)
        }
    }

    fun isAuxnetEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUXNET_ENABLED, true) &&
            (isPushNotificationsEnabled(context) || isContributeObservationsEnabled(context))

    fun setAuxnetEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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

    // ---- Local-Only Entity Overrides & Witness Reports ----

    fun normalizeEntityId(rawId: String): String {
        var cur = rawId.trim()
        var strippedWitness = false
        while (true) {
            when {
                cur.startsWith("kokoho:", ignoreCase = true) -> cur = cur.substring(7).trim()
                cur.startsWith("witness:point:", ignoreCase = true) -> {
                    cur = cur.substring(14).trim()
                    strippedWitness = true
                }
                cur.startsWith("witness:", ignoreCase = true) -> {
                    cur = cur.substring(8).trim()
                    strippedWitness = true
                }
                else -> break
            }
        }
        val isUuidHex = cur.length == 36 && cur.count { it == '-' } == 4 &&
            cur.all { it == '-' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return if (strippedWitness || isUuidHex) cur.lowercase(java.util.Locale.US) else cur
    }

    fun canonicalWitnessFacetKey(rawId: String): String {
        val core = normalizeEntityId(rawId).lowercase(java.util.Locale.US)
        return if (core.isEmpty()) "witness:" else "witness:$core"
    }

    fun spillWitnessPhotoIfInline(context: Context, rawPhoto: String?): String? {
        if (rawPhoto.isNullOrBlank()) return rawPhoto
        val trimmed = rawPhoto.trim()
        if (trimmed.startsWith("file:", ignoreCase = true)) return trimmed
        if (!trimmed.startsWith("data:", ignoreCase = true) && trimmed.length <= 512) {
            return trimmed
        }
        return runCatching {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = trimmed.toByteArray(Charsets.UTF_8)
            val digest = md.digest(bytes)
            val shaHex = buildString(64) {
                for (b in digest) {
                    append("%02x".format(b))
                }
            }
            val dir = java.io.File(context.filesDir, WITNESS_PHOTOS_DIR)
            if (!dir.exists()) dir.mkdirs()
            val outFile = java.io.File(dir, "$shaHex.dat")
            if (!outFile.exists() || outFile.length() == 0L) {
                java.io.FileOutputStream(outFile).use { fos ->
                    fos.write(bytes)
                }
            }
            "$WITNESS_PHOTO_FILE_PREFIX$shaHex.dat"
        }.getOrDefault(trimmed)
    }

    fun resolveWitnessPhotoDataUrl(context: Context, rawRef: String?): String? {
        if (rawRef.isNullOrBlank()) return null
        val trimmed = rawRef.trim()
        if (!trimmed.startsWith("file:", ignoreCase = true)) return trimmed
        return runCatching {
            val relPath = trimmed.substringAfter(':').trim().removePrefix("/").removePrefix("\\")
            val baseDir = java.io.File(context.filesDir, WITNESS_PHOTOS_DIR).canonicalFile
            val target = java.io.File(context.filesDir, relPath).canonicalFile
            if (!target.path.startsWith(baseDir.path) || !target.isFile) return@runCatching null
            target.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    internal fun spillWitnessReportPhotosForV2(context: Context, report: WitnessReportRecord): WitnessReportRecord =
        spillWitnessReportPhotos(context, report)

    internal fun parseWitnessReportsForV2Migration(context: Context, raw: String): List<WitnessReportRecord> =
        runCatching { parseWitnessReportsRaw(context, raw).first }.getOrDefault(emptyList())

    private fun spillWitnessReportPhotos(context: Context, report: WitnessReportRecord): WitnessReportRecord {
        val spilledPrimary = spillWitnessPhotoIfInline(context, report.photoDataUrl)
        val spilledUrls = report.photoDataUrls
            ?.mapNotNull { u -> spillWitnessPhotoIfInline(context, u)?.takeIf { it.isNotBlank() } }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
        return if (spilledPrimary == report.photoDataUrl && spilledUrls == report.photoDataUrls) {
            report
        } else {
            report.copy(
                photoDataUrl = spilledPrimary,
                photoDataUrls = spilledUrls
            )
        }
    }

    private fun streamParseWitnessReportsJson(context: Context, rawJson: String): List<WitnessReportRecord> {
        val out = ArrayList<WitnessReportRecord>()
        val smallGson = Gson()
        com.google.gson.stream.JsonReader(java.io.StringReader(rawJson)).use { reader ->
            reader.strictness = com.google.gson.Strictness.LENIENT
            if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_ARRAY) return emptyList()
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
                    reader.skipValue()
                    continue
                }
                reader.beginObject()
                var targetKey = ""
                var entityUuid: String? = null
                var agencyCode = "DHS_ICE"
                var department = ""
                var badgeNumber = ""
                var agentName = ""
                var vehicleNumber = ""
                var notes = ""
                var photoDataUrl: String? = null
                var updatedAtMs = 0L
                var status = "APPROVED"
                var reportKind = "SIGHTING"
                var subjectKind = "AGENT"
                var personId: String? = null
                var titleOrRole = ""
                var email = ""
                var phone = ""
                var suiteOrAddress = ""
                var managedBy = ""
                var plateNumber = ""
                var plateState = "AZ"
                var partialPlate = false
                var vehicleColor = ""
                var vehicleBodyType = ""
                var vehicleMake = ""
                var vehicleModel = ""
                var confidencePct = 85
                var vehicleDescription = ""
                var accessoryKind = ""
                var photoDataUrls: List<String>? = null
                var lat: Double? = null
                var lon: Double? = null
                var nearbySignals: List<RecentSignalRingBuffer.NearbySignalDto>? = null
                var verificationBasis: String? = null
                var packetSnapshotJson: String? = null

                fun nextNullableString(): String? =
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        reader.nextString()
                    }

                fun nextNullableDouble(): Double? =
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        null
                    } else {
                        runCatching { reader.nextDouble() }.getOrNull()
                    }

                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                        reader.nextNull()
                        continue
                    }
                    when (name) {
                        "targetKey", "target_key" -> targetKey = nextNullableString().orEmpty()
                        "entityUuid", "entity_uuid" -> entityUuid = nextNullableString()
                        "agencyCode", "agency_code" -> agencyCode = nextNullableString().orEmpty().ifBlank { "DHS_ICE" }
                        "department" -> department = nextNullableString().orEmpty()
                        "badgeNumber", "badge_number" -> badgeNumber = nextNullableString().orEmpty()
                        "agentName", "agent_name" -> agentName = nextNullableString().orEmpty()
                        "vehicleNumber", "vehicle_number" -> vehicleNumber = nextNullableString().orEmpty()
                        "notes" -> notes = nextNullableString().orEmpty()
                        "photoDataUrl", "photo_data_url" -> {
                            photoDataUrl = spillWitnessPhotoIfInline(context, nextNullableString())
                        }
                        "photoDataUrls", "photo_data_urls" -> {
                            if (reader.peek() == com.google.gson.stream.JsonToken.BEGIN_ARRAY) {
                                val urls = ArrayList<String>()
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == com.google.gson.stream.JsonToken.NULL) {
                                        reader.nextNull()
                                    } else {
                                        val spilled = spillWitnessPhotoIfInline(context, reader.nextString())
                                        if (!spilled.isNullOrBlank()) urls += spilled
                                    }
                                }
                                reader.endArray()
                                photoDataUrls = urls.distinct().takeIf { it.isNotEmpty() }
                            } else {
                                reader.skipValue()
                            }
                        }
                        "updatedAtMs", "updated_at_ms" -> updatedAtMs = runCatching { reader.nextLong() }.getOrDefault(0L)
                        "status" -> status = nextNullableString().orEmpty().ifBlank { "APPROVED" }
                        "reportKind", "report_kind" -> reportKind = KokohoDatabaseV2.normalizeReportKindV2(nextNullableString())
                        "subjectKind", "subject_kind" -> subjectKind = nextNullableString().orEmpty().ifBlank { "AGENT" }
                        "personId", "person_id" -> personId = nextNullableString()
                        "titleOrRole", "title_or_role" -> titleOrRole = nextNullableString().orEmpty()
                        "email" -> email = nextNullableString().orEmpty()
                        "phone" -> phone = nextNullableString().orEmpty()
                        "suiteOrAddress", "suite_or_address" -> suiteOrAddress = nextNullableString().orEmpty()
                        "managedBy", "managed_by" -> managedBy = nextNullableString().orEmpty()
                        "plateNumber", "plate_number" -> plateNumber = nextNullableString().orEmpty()
                        "plateState", "plate_state" -> plateState = nextNullableString().orEmpty().ifBlank { "AZ" }
                        "partialPlate", "partial_plate" -> partialPlate = runCatching { reader.nextBoolean() }.getOrDefault(false)
                        "vehicleColor", "vehicle_color" -> vehicleColor = nextNullableString().orEmpty()
                        "vehicleBodyType", "vehicle_body_type" -> vehicleBodyType = nextNullableString().orEmpty()
                        "vehicleMake", "vehicle_make" -> vehicleMake = nextNullableString().orEmpty()
                        "vehicleModel", "vehicle_model" -> vehicleModel = nextNullableString().orEmpty()
                        "confidencePct", "confidence_pct" -> confidencePct = runCatching { reader.nextInt() }.getOrDefault(85)
                        "vehicleDescription", "vehicle_description" -> vehicleDescription = nextNullableString().orEmpty()
                        "accessoryKind", "accessory_kind" -> accessoryKind = nextNullableString().orEmpty()
                        "lat" -> lat = nextNullableDouble()
                        "lon" -> lon = nextNullableDouble()
                        "nearbySignals", "nearby_signals" -> {
                            if (reader.peek() == com.google.gson.stream.JsonToken.BEGIN_ARRAY) {
                                val sigs = ArrayList<RecentSignalRingBuffer.NearbySignalDto>()
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    runCatching {
                                        smallGson.fromJson<RecentSignalRingBuffer.NearbySignalDto>(
                                            reader,
                                            RecentSignalRingBuffer.NearbySignalDto::class.java
                                        )
                                    }.getOrNull()?.let { sigs += it }
                                }
                                reader.endArray()
                                nearbySignals = sigs.takeIf { it.isNotEmpty() }
                            } else {
                                reader.skipValue()
                            }
                        }
                        "verificationBasis", "verification_basis" -> verificationBasis = nextNullableString()
                        "packetSnapshotJson", "packet_snapshot_json" -> packetSnapshotJson = nextNullableString()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (targetKey.isNotBlank()) {
                    out += WitnessReportRecord(
                        targetKey = targetKey,
                        entityUuid = entityUuid,
                        agencyCode = agencyCode,
                        department = department,
                        badgeNumber = badgeNumber,
                        agentName = agentName,
                        vehicleNumber = vehicleNumber,
                        notes = notes,
                        photoDataUrl = photoDataUrl ?: photoDataUrls?.firstOrNull(),
                        updatedAtMs = updatedAtMs,
                        status = status,
                        reportKind = reportKind,
                        subjectKind = subjectKind,
                        personId = personId,
                        titleOrRole = titleOrRole,
                        email = email,
                        phone = phone,
                        suiteOrAddress = suiteOrAddress,
                        managedBy = managedBy,
                        plateNumber = plateNumber,
                        plateState = plateState,
                        partialPlate = partialPlate,
                        vehicleColor = vehicleColor,
                        vehicleBodyType = vehicleBodyType,
                        vehicleMake = vehicleMake,
                        vehicleModel = vehicleModel,
                        confidencePct = confidencePct,
                        vehicleDescription = vehicleDescription,
                        accessoryKind = accessoryKind,
                        photoDataUrls = photoDataUrls,
                        lat = lat,
                        lon = lon,
                        nearbySignals = nearbySignals,
                        verificationBasis = verificationBasis,
                        packetSnapshotJson = packetSnapshotJson
                    )
                }
            }
            reader.endArray()
        }
        return out
    }

    private fun parseWitnessReportsRaw(context: Context, raw: String): Pair<List<WitnessReportRecord>, Boolean> {
        val hadInlinePhoto = raw.contains("data:image", ignoreCase = true) ||
            raw.contains("\"data:", ignoreCase = true) ||
            raw.length > 100_000
        val list = streamParseWitnessReportsJson(context, raw)
        return list to hadInlinePhoto
    }

    private fun normalizeWitnessDepartmentAgency(r: WitnessReportRecord): WitnessReportRecord {
        val normKind = KokohoDatabaseV2.normalizeReportKindV2(r.reportKind)
        val normAg = KokohoDatabaseV2.normalizeAgencyCodeV2(r.agencyCode)
        val base = if (normKind != r.reportKind || normAg != r.agencyCode) {
            r.copy(reportKind = normKind, agencyCode = normAg)
        } else {
            r
        }
        if (!base.isSighting) {
            return base
        }
        if (!base.agencyCode.equals("FEDERAL", ignoreCase = true)) return base
        val dept = base.department.trim()
        return when {
            dept.equals("State", ignoreCase = true) || dept.equals("AZDPS", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.STATE_POLICE.id)
            dept.equals("Local", ignoreCase = true) || dept.equals("TPD", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.CITY_POLICE.id)
            dept.equals("County", ignoreCase = true) || dept.equals("PCSD", ignoreCase = true) ->
                base.copy(agencyCode = KokohoAgency.COUNTY_SHERIFF.id)
            else -> base
        }
    }

    private fun loadWitnessCache(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getStringSet(KEY_CONFIRMED_EVIDENCE_FACETS, null)?.forEach { f ->
            if (f.isNotBlank()) confirmedEvidenceFacets.add(f.trim())
        }
        runCatching {
            val rows = KokohoDatabaseV2.loadAllUserReports(context)
            val next = java.util.concurrent.ConcurrentHashMap<String, WitnessReportRecord>()
            for (rawRec in rows) {
                val r = normalizeWitnessDepartmentAgency(rawRec)
                val normTarget = normalizeEntityId(r.targetKey)
                next[normTarget] = r
                r.entityUuid?.let { next[normalizeEntityId(it)] = r }
                if (hasConfirmingReport(r)) {
                    confirmedEvidenceFacets.add("entity:$normTarget")
                    r.entityUuid?.let { confirmedEvidenceFacets.add("entity:${normalizeEntityId(it)}") }
                    confirmedEvidenceFacets.addAll(canonicalConfirmableFacetKeys(listOfNotNull(r.targetKey, r.entityUuid), null))
                }
            }
            witnessCache = next
        }
    }

    private fun persistConfirmedEvidence(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putStringSet(KEY_CONFIRMED_EVIDENCE_FACETS, confirmedEvidenceFacets.toSet())
        }
    }

    /**
     * Extracts canonical unit-specific evidence keys (`hw:mac:*`, `hw:kit:*`, `kitmac:*`, `uas:mac:*`,
     * `adsb:icao:*`, `rf:rid:*`) that uniquely identify hardware/radios across time.
     * Deliberately excludes shared channels (`rf:chan:*`) and shared talkgroups (`p25:tg:*`).
     */
    fun canonicalConfirmableFacetKeys(facets: Collection<String>, hardwareIdentifier: String? = null): Set<String> {
        val out = LinkedHashSet<String>()
        fun absorbToken(raw: String) {
            val t = raw.trim()
            if (t.isEmpty()) return
            when {
                t.startsWith("hw:mac:", ignoreCase = true) -> {
                    val mac = normalizeMac(t.substringAfter("hw:mac:"))
                    if (mac.length == 17) {
                        out += "hw:mac:$mac"
                        out += "hw:mac:${routerRadioGroupKey(mac)}"
                    }
                }
                t.startsWith("hw:kit:tpms:", ignoreCase = true) || t.startsWith("tpms:", ignoreCase = true) -> {
                    // Ambient TPMS wheel sensors must NEVER be stamped into confirmedEvidenceFacets by witness reports.
                }
                t.startsWith("hw:kit:", ignoreCase = true) -> {
                    val afterKit = t.substringAfter("hw:kit:")
                    val kind = afterKit.substringBefore(':').lowercase()
                    val mac = normalizeMac(afterKit.substringAfter(':', ""))
                    if (mac.length == 17) {
                        out += "hw:kit:$kind:$mac"
                        out += "kitmac:$mac"
                        out += "hw:mac:${routerRadioGroupKey(mac)}"
                    }
                }
                t.startsWith("uas:mac:", ignoreCase = true) -> {
                    val mac = normalizeMac(t.substringAfter("uas:mac:"))
                    if (mac.length == 17) out += "uas:mac:$mac"
                }
                t.startsWith("adsb:icao:", ignoreCase = true) -> {
                    val hex = t.substringAfter("adsb:icao:").trim().uppercase()
                    if (hex.length == 6 && hex.all { it.isDigit() || it in 'A'..'F' }) out += "adsb:icao:$hex"
                }
                t.startsWith("rf:rid:", ignoreCase = true) -> {
                    val rid = t.substringAfter("rf:rid:").trim()
                    if (rid.isNotEmpty() && rid.all { it.isDigit() }) out += "rf:rid:$rid"
                }
                else -> {
                    val maybeMac = normalizeMac(t)
                    if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5) {
                        out += "hw:mac:$maybeMac"
                        out += "hw:mac:${routerRadioGroupKey(maybeMac)}"
                        out += "kitmac:$maybeMac"
                    } else if (t.startsWith("RID ", ignoreCase = true)) {
                        val rid = t.removePrefix("RID ").removePrefix("rid ").trim().takeWhile { it.isDigit() }
                        if (rid.isNotEmpty()) out += "rf:rid:$rid"
                    } else if (t.contains("ICAO ", ignoreCase = true)) {
                        val hex = t.substringAfter("ICAO ").trim().takeWhile { it.isLetterOrDigit() }.uppercase()
                        if (hex.length == 6) out += "adsb:icao:$hex"
                    }
                }
            }
        }
        facets.forEach(::absorbToken)
        hardwareIdentifier?.let(::absorbToken)
        return out
    }

    /** Marks one or more exact unit facets/MACs/RIDs as having been confirmed before. */
    fun recordConfirmedEvidence(context: Context?, vararg rawFacetsOrMacs: String) {
        val keys = canonicalConfirmableFacetKeys(rawFacetsOrMacs.toList(), null)
        if (keys.isEmpty()) return
        confirmedEvidenceFacets.addAll(keys)
        if (context != null) persistConfirmedEvidence(context)
    }

    private fun harvestConfirmedEvidenceFromReport(context: Context, report: WitnessReportRecord) {
        val normKey = normalizeEntityId(report.targetKey)
        val normUuid = report.entityUuid?.let { normalizeEntityId(it) }
        if (report.reportKind.equals("FALSE_POSITIVE", ignoreCase = true)) {
            confirmedEvidenceFacets.remove("entity:$normKey")
            normUuid?.let { confirmedEvidenceFacets.remove("entity:$it") }
            revokeTpmsForEntity(context, normKey, normUuid)
            persistConfirmedEvidence(context)
            return
        }
        if (!hasConfirmingReport(report)) return
        confirmedEvidenceFacets.add("entity:$normKey")
        normUuid?.let { confirmedEvidenceFacets.add("entity:$it") }
        val (facets, hwId) = KokohoPostureEngine.peekThreatFacets(context, normKey)
        confirmedEvidenceFacets.addAll(
            canonicalConfirmableFacetKeys(facets + listOfNotNull(report.targetKey, report.entityUuid), hwId)
        )
        val wrAgency = KokohoAgency.fromCode(report.agencyCode) ?: KokohoAgency.UNKNOWN
        val entityId = normUuid ?: normKey
        promoteWitnessTpmsForReport(context, entityId, wrAgency, report)
        persistConfirmedEvidence(context)
    }

    private fun persistWitnessCache(context: Context) {
        val distinct = witnessCache.values.distinctBy { it.targetKey }
        val appCtx = context.applicationContext ?: context
        KokohoDatabaseV2.replaceAllUserReports(appCtx, distinct, synchronous = isSynchronousTestEnv())
    }

    fun getWitnessReport(context: Context, keyOrUuid: String, approvedOnly: Boolean = false): WitnessReportRecord? {
        ensureLoaded(context)
        val norm = normalizeEntityId(keyOrUuid)
        val rec = witnessCache[norm] ?: witnessCache[norm.lowercase(java.util.Locale.US)] ?: return null
        if (approvedOnly && !rec.isApproved) return null
        return rec
    }

    fun getAllWitnessReports(context: Context): List<WitnessReportRecord> {
        ensureLoaded(context)
        return witnessCache.values.distinctBy { it.targetKey }.sortedByDescending { it.updatedAtMs }
    }

    fun saveWitnessReport(context: Context, report: WitnessReportRecord, syncRemote: Boolean = true) {
        ensureLoaded(context)
        val normKey = normalizeEntityId(report.targetKey)
        val newStatus = if (syncRemote) "PENDING" else report.status.ifBlank { "APPROVED" }
        val effectiveUpdatedAtMs = if (!syncRemote && report.updatedAtMs > 0L) {
            report.updatedAtMs
        } else {
            System.currentTimeMillis()
        }
        val cleaned = normalizeWitnessDepartmentAgency(
            spillWitnessReportPhotos(
                context,
                report.copy(
                    targetKey = normKey,
                    reportKind = KokohoDatabaseV2.normalizeReportKindV2(report.reportKind),
                    agencyCode = KokohoDatabaseV2.normalizeAgencyCodeV2(report.agencyCode),
                    updatedAtMs = effectiveUpdatedAtMs,
                    status = newStatus
                )
            )
        )
        witnessCache[normKey] = cleaned
        cleaned.entityUuid?.let { witnessCache[normalizeEntityId(it)] = cleaned }
        if (cleaned.isSighting) {
            org.tucsoncommunity.kokoho.sdr.SdrRadio.requestTpmsHarvest(cleaned.updatedAtMs)
        }
        harvestConfirmedEvidenceFromReport(context, cleaned)
        if (cleaned.isApproved && (cleaned.agentName.isNotBlank() || cleaned.badgeNumber.isNotBlank())) {
            val summary = listOfNotNull(
                cleaned.agentName.takeIf { it.isNotBlank() },
                cleaned.badgeNumber.takeIf { it.isNotBlank() }?.let { "Badge #$it" },
                cleaned.vehicleNumber.takeIf { it.isNotBlank() }?.let { "Veh $it" }
            ).joinToString(" · ")
            if (summary.isNotBlank()) {
                setCustomEntityLabel(context, normKey, summary)
            }
        }
        KokohoDatabaseV2.upsertUserReport(context, cleaned, synchronous = isSynchronousTestEnv())
        if (syncRemote) {
            KokohoHubClient.submitWitnessReport(cleaned, context)
        }
    }

    fun mergeRemoteWitnessReports(context: Context, reports: List<WitnessReportRecord>) {
        if (reports.isEmpty()) return
        ensureLoaded(context)
        var changed = false
        for (r in reports) {
            val norm = normalizeEntityId(r.targetKey)
            val existing = witnessCache[norm]
            val approvedIncoming = normalizeWitnessDepartmentAgency(
                spillWitnessReportPhotos(
                    context,
                    r.copy(
                        targetKey = norm,
                        reportKind = KokohoDatabaseV2.normalizeReportKindV2(r.reportKind),
                        agencyCode = KokohoDatabaseV2.normalizeAgencyCodeV2(r.agencyCode),
                        status = r.status.ifBlank { "APPROVED" }
                    )
                )
            )
            if (existing == null || approvedIncoming.isApproved || approvedIncoming.updatedAtMs >= existing.updatedAtMs) {
                witnessCache[norm] = approvedIncoming
                approvedIncoming.entityUuid?.let { witnessCache[normalizeEntityId(it)] = approvedIncoming }
                harvestConfirmedEvidenceFromReport(context, approvedIncoming)
                changed = true
            }
        }
        if (changed) persistWitnessCache(context)
    }

    fun getCustomEntityLabel(context: Context, entityUuid: String): String? {
        val id = normalizeEntityId(entityUuid)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("$KEY_CUSTOM_ENTITY_PREFIX$id", null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun setCustomEntityLabel(context: Context, entityUuid: String, label: String?) {
        val id = normalizeEntityId(entityUuid)
        val cleaned = label?.trim().orEmpty()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            if (cleaned.isEmpty()) {
                remove("$KEY_CUSTOM_ENTITY_PREFIX$id")
            } else {
                putString("$KEY_CUSTOM_ENTITY_PREFIX$id", cleaned)
            }
        }
    }

    fun resolveEntityLabel(context: Context, entityUuid: String, defaultLabel: String): String =
        getCustomEntityLabel(context, entityUuid) ?: defaultLabel

    private fun ensureWhitelistedLoaded(context: Context) {
        if (whitelistedLoaded) return
        synchronized(whitelistedEntitiesCache) {
            if (whitelistedLoaded) return
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_WHITELISTED_ENTITIES, emptySet())
                .orEmpty()
            whitelistedEntitiesCache.addAll(saved.map { normalizeEntityId(it) })
            whitelistedLoaded = true
        }
    }

    private fun ensureWatchedLoaded(context: Context) {
        if (watchedLoaded) return
        synchronized(watchedEntitiesCache) {
            if (watchedLoaded) return
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_WATCHED_ENTITIES, emptySet())
                .orEmpty()
            watchedEntitiesCache.addAll(saved.map { normalizeEntityId(it) })
            watchedLoaded = true
        }
    }

    fun isEntityWhitelisted(context: Context, entityUuid: String): Boolean {
        ensureWhitelistedLoaded(context)
        return normalizeEntityId(entityUuid) in whitelistedEntitiesCache
    }

    fun setEntityWhitelisted(context: Context, entityUuid: String, whitelisted: Boolean) {
        ensureWhitelistedLoaded(context)
        val id = normalizeEntityId(entityUuid)
        if (whitelisted) whitelistedEntitiesCache.add(id) else whitelistedEntitiesCache.remove(id)
        val snap = whitelistedEntitiesCache.toSet()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putStringSet(KEY_WHITELISTED_ENTITIES, snap)
        }
    }

    fun isEntityWatched(context: Context, entityUuid: String): Boolean {
        ensureWatchedLoaded(context)
        return normalizeEntityId(entityUuid) in watchedEntitiesCache
    }

    fun setEntityWatched(context: Context, entityUuid: String, watched: Boolean) {
        ensureWatchedLoaded(context)
        val id = normalizeEntityId(entityUuid)
        if (watched) watchedEntitiesCache.add(id) else watchedEntitiesCache.remove(id)
        val snap = watchedEntitiesCache.toSet()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putStringSet(KEY_WATCHED_ENTITIES, snap)
        }
    }

    // ---- Map Time Window ("30m", "3h", "24h", "1wk", "1mo", "∞"), Heat Overlay, Confirmation Filter, Gravity Clustering & Color Mixing ----

    enum class MapTimeWindow(val id: String, val label: String, val windowMs: Long) {
        MIN_30("30M", "30m", 30 * 60_000L),
        HOURS_3("3H", "3h", 3 * 60 * 60_000L),
        HOURS_24("24H", "24h", 24 * 60 * 60_000L),
        WEEK_1("1W", "1wk", 7L * 24 * 60 * 60_000L),
        MONTH_1("1M", "1mo", 30L * 24 * 60 * 60_000L),
        HEAT("ALL_TIME", "∞", 36_500L * 24 * 60 * 60_000L);

        companion object {
            val ALL_TIME: MapTimeWindow get() = HEAT

            /** Rolling duration windows exposed in the Map UI (`30m`, `3h`, `24h`, `1wk`, `1mo`, `∞`). */
            val ROLLING_UI_WINDOWS = listOf(MIN_30, HOURS_3, HOURS_24, WEEK_1, MONTH_1, HEAT)

            fun fromId(id: String?): MapTimeWindow {
                if (id.isNullOrBlank()) return MIN_30
                val trimmed = id.trim()
                val up = trimmed.uppercase()
                if (up == "ALL" || up == "ALL_TIME" || up == "HEAT" || up == "INF" || up == "INFINITY" || trimmed == "∞") {
                    return HEAT
                }
                return entries.firstOrNull { it.id.equals(up, ignoreCase = true) || it.label.equals(trimmed, ignoreCase = true) } ?: MIN_30
            }
        }
    }

    enum class MapConfirmationFilter(val id: String, val label: String) {
        CONFIRMED("CONFIRMED", "Confirmed"),
        UNCONFIRMED("UNCONFIRMED", "Unconfirmed"),
        ALL("ALL", "All");

        companion object {
            val UI_OPTIONS = listOf(CONFIRMED, UNCONFIRMED, ALL)

            fun fromId(id: String?): MapConfirmationFilter {
                if (id.isNullOrBlank()) return ALL
                val up = id.trim().uppercase()
                return entries.firstOrNull {
                    it.id.equals(up, ignoreCase = true) || it.label.equals(up, ignoreCase = true)
                } ?: ALL
            }
        }
    }

    /**
     * Zoom-adaptive proximity merge threshold (meters) for collapsing nearby centroids into
     * a single group-gravity bubble. Ungroups more aggressively at street/building breakpoints,
     * and returns `0.0` at `zoom >= 15.5` so zooming way in splits all detections into their
     * respective pucks at each center, regardless of actual precision.
     */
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
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MAP_TIME_WINDOW, MapTimeWindow.MIN_30.id)
        return MapTimeWindow.fromId(raw)
    }

    fun getActiveMapTimeWindow(context: Context): MapTimeWindow = getMapTimeWindow(context)

    fun setMapTimeWindow(context: Context, window: MapTimeWindow) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_MAP_TIME_WINDOW, window.id)
        }
    }

    fun isMapHeatOverlayEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MAP_HEAT_OVERLAY_ENABLED, false)

    fun setMapHeatOverlayEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_HEAT_OVERLAY_ENABLED, enabled)
        }
    }

    private const val KEY_MAP_CONFIRMED_ENABLED = "map_toggle_confirmed_v1"
    private const val KEY_MAP_UNCONFIRMED_ENABLED = "map_toggle_unconfirmed_v1"
    private const val KEY_MAP_DETECTIONS_ENABLED = "map_toggle_detections_v1"
    private const val KEY_MAP_AIRCRAFT_VISIBLE = "map_toggle_aircraft_v1"

    fun isMapConfirmedEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAP_CONFIRMED_ENABLED, true)

    fun setMapConfirmedEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_CONFIRMED_ENABLED, enabled)
        }
    }

    fun isMapUnconfirmedEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAP_UNCONFIRMED_ENABLED, true)

    fun setMapUnconfirmedEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_UNCONFIRMED_ENABLED, enabled)
        }
    }

    fun isMapDetectionsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAP_DETECTIONS_ENABLED, true)

    fun setMapDetectionsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_DETECTIONS_ENABLED, enabled)
        }
    }

    /** Visibility-only quick toggle for manned aircraft on the Map (strictly downstream of Filters; never affects Monitor alerts or Drones). */
    fun isMapAircraftVisible(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAP_AIRCRAFT_VISIBLE, true)

    fun setMapAircraftVisible(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_MAP_AIRCRAFT_VISIBLE, enabled)
        }
    }

    fun getMapConfirmationFilter(context: Context): MapConfirmationFilter {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MAP_CONFIRMATION_FILTER, MapConfirmationFilter.ALL.id)
        return MapConfirmationFilter.fromId(raw)
    }

    fun setMapConfirmationFilter(context: Context, filter: MapConfirmationFilter) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_MAP_MILITARY_ENABLED, false)
    }

    fun setMapMilitaryEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            remove(KEY_MAP_MILITARY_ENABLED)
        }
        setAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
        setAgenciesMapVisible(context, setOf(KokohoAgency.MILITARY), false)
        setAircraftAgenciesEnabled(context, setOf(KokohoAgency.MILITARY), false)
    }

    private val AGENCY_SSID_CONFIRM_REGEX = Regex(
        "(?:\\b(DHS|ICE|CBP|USBP|HSI|AMO|FPS|TPD|PCSD|PCSO|MCSO|AZDPS|DPS|UAPD|SHERIFF|POLICE|BORDER|TROOPER|PATROL|FIRSTNET|FEDGOV)\\b|(?:^|[^A-Z0-9])(CBP_|DHS_|ICE_|HSI_|FPS_|TPD_|PCSD_|PCSD-))",
        RegexOption.IGNORE_CASE
    )

    fun hasApprovedWitnessReportForUuid(context: Context, keyOrUuid: String): Boolean {
        if (keyOrUuid.isBlank()) return false
        val rec = getWitnessReport(context, keyOrUuid, approvedOnly = true) ?: return false
        val rk = rec.reportKind.trim()
        return !rk.equals("FALSE_POSITIVE", ignoreCase = true) && !rk.equals("BUG", ignoreCase = true)
    }

    fun hasApprovedWitnessReport(context: Context, threat: EvaluatedThreat): Boolean {
        if (hasApprovedWitnessReportForUuid(context, threat.uuid)) return true
        if (threat.trackUuid.isNotBlank() && threat.trackUuid != threat.uuid &&
            hasApprovedWitnessReportForUuid(context, threat.trackUuid)
        ) {
            return true
        }
        val hw = threat.hardwareIdentifier?.takeIf { it.isNotBlank() }
        if (hw != null && hasApprovedWitnessReportForUuid(context, hw)) return true
        for (ev in threat.evidenceSources) {
            if (hasApprovedWitnessReportForUuid(context, ev.facetKey)) return true
        }
        return false
    }

    private val CONFIRMED_AIR_TAIL_REGEX = Regex("\\b(?:N[1-9][0-9A-Z]{1,4}|\\d{2}-\\d{4,5})\\b")

    fun hasConfirmedAgencyTailLabelOrFacets(label: String?, facets: Iterable<String>): Boolean {
        val lbl = label.orEmpty()
        if (lbl.contains("Unattributed", ignoreCase = true) || lbl.contains("Verify", ignoreCase = true)) {
            return false
        }
        if (facets.any { it.trim().startsWith("adsb:tail:", ignoreCase = true) && it.substringAfterLast(':').trim().length >= 3 }) {
            return true
        }
        return CONFIRMED_AIR_TAIL_REGEX.containsMatchIn(lbl)
    }

    fun isThreatConfirmedForMap(context: Context, threat: EvaluatedThreat): Boolean {
        if (hasApprovedWitnessReport(context, threat)) return true
        if (threat.isAircraft &&
            threat.agency != KokohoAgency.SUSPICIOUS &&
            threat.agency != KokohoAgency.UNKNOWN &&
            hasConfirmedAgencyTailLabelOrFacets(threat.label, threat.evidenceSources.map { it.facetKey })
        ) {
            return true
        }
        return threat.evidenceSources.any { ev ->
            val fk = ev.facetKey.trim()
            if (fk.startsWith("wifi:ssid:", ignoreCase = true) || fk.startsWith("ssid:", ignoreCase = true)) {
                val ssid = fk.substringAfterLast(':')
                AGENCY_SSID_CONFIRM_REGEX.containsMatchIn(ssid)
            } else {
                false
            }
        }
    }

    fun matchesMapConfirmationFilter(
        context: Context,
        threat: EvaluatedThreat,
        filter: MapConfirmationFilter? = null
    ): Boolean {
        val confirmed = isThreatConfirmedForMap(context, threat)
        val standaloneWitnessPoint = threat.evidenceSources.isNotEmpty() &&
            threat.evidenceSources.all { it.kind.equals("WITNESS_REPORT", ignoreCase = true) }
        if (filter != null) {
            return when (filter) {
                MapConfirmationFilter.ALL -> true
                MapConfirmationFilter.CONFIRMED -> confirmed
                MapConfirmationFilter.UNCONFIRMED -> !confirmed && !standaloneWitnessPoint
            }
        }
        if (!standaloneWitnessPoint && !isMapDetectionsEnabled(context)) return false
        if (isMapConfirmedEnabled(context) && isMapUnconfirmedEnabled(context)) return true
        return if (confirmed) isMapConfirmedEnabled(context) else (!standaloneWitnessPoint && isMapUnconfirmedEnabled(context))
    }

    fun signalDecayMinutes(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_SIGNAL_DECAY_MINUTES, DEFAULT_DECAY_MINUTES)
            .coerceIn(5, 240)

    fun setSignalDecayMinutes(context: Context, minutes: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ADSB_ENABLED, true)

    fun setAdsbEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_ADSB_ENABLED, enabled)
        }
    }

    fun getEnabledAircraftAgencies(context: Context): Set<KokohoAgency> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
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
        if (agency != null && agency != KokohoAgency.SUSPICIOUS && agency != KokohoAgency.UNKNOWN) {
            // Check whether DHS_AMO was assigned purely from unattributed circling without an explicit agency/shell match
            val lblUp = label.orEmpty().uppercase()
            val isUnattributedLabel = lblUp.contains("UNATTRIBUTED") || lblUp.contains("AIRCRAFT CIRCLING OVERHEAD")
            if (!isUnattributedLabel) {
                return if (agency == KokohoAgency.MILITARY) 0.80 else 1.00
            }
        }
        val ref = KokohoReferenceTables.lookupAircraft(hex)
            ?: KokohoReferenceTables.lookupAgencyAircraftByRegistration(registration)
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

    fun matchFrequency(
        hz: Long,
        nacHex: String? = null,
        toleranceHz: Long = 6_250L,
        includeRepeaters: Boolean = false,
        snrDb: Int? = null
    ): RfChannelSig? {
        // Block Davis-Monthan AFB 407.8 - 410.3 MHz military trunked channels from spatial proximity alerts unless explicitly NAC-verified.
        if (!includeRepeaters && isDmAfbTrunkChannel(hz)) {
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
        // Fallback to DHS NIFOG & FCC ULS Arizona reference table (`az_fcc_rf.tsv.gz`, +-1.2 kHz VHF 2.5 kHz splinter half-step)
        val azRef = KokohoReferenceTables.lookupAzRf(hz, minOf(toleranceHz, 1_200L)) ?: return null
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

    /**
     * Matches close-range Federal / Tactical Interop radio transmissions (`DHS_INTEROP`) when not already
     * matched to a specific agency channel in `rfChannels`:
     *  - NTIA Federal VHF (`162.025-173.9875 MHz`, excluding NOAA Weather `162.400-162.550 MHz` and
     *    Southern Arizona VA hospital paging `167.8625 MHz`) or
     *    NTIA Federal UHF (`411.0125-419.9875 MHz`, excluding `407.8-410.3 MHz` DM AFB & `406.1-411.0 MHz` DoD base trunking) with `snrDb >= 36`
     * Never matches known repeaters or control channels in `rfChannels`, and never outranks specific agencies.
     */
    fun matchCloseRangeFederalBand(
        hz: Long,
        snrDb: Int,
        toleranceHz: Long = 6_250L,
        enabledAgencies: Set<KokohoAgency>? = null,
        nacHex: String? = null
    ): RfChannelSig? {
        if (isDmAfbTrunkChannel(hz)) return null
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

    /**
     * Maximum 802.11 Beacon TSF continuous uptime (16 hours) expected for a mobile patrol router or
     * temporary battery/Pelican pole deployment before classifying as fixed building infrastructure.
     */
    const val MAX_MOBILE_BEACON_UPTIME_MS = 16L * 3600_000L

    private val ROOM_OR_BUILDING_SSID_REGEX = Regex(
        "(?i)^\\s*(\\d{1,4}[A-Z]?|room\\s*\\d+.*|apt\\s*\\d+.*|unit\\s*\\d+A|suite\\s*\\d+.*|guest.*|lobby.*|staff.*)\\s*$"
    )

    private val IGNORED_INFRA_MAC_PREFIXES = listOf(
        "00:01:21:",    // WatchGuard Technologies commercial firewall/retail APs (e.g. "CBCAlohaMobile")
        "00:30:44:55:", // City of Tucson "rmat" Regional Metropolitan Arterial Traffic signal cabinets
        "06:30:44:55:", // AMR / GMR ambulance ePCR ("GMREPCR") & arterial traffic cabinet virtual APs
        "10:56:CA:D1:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:D4:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:E5:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:F5:", // GoEnergy commercial gas station fixed Peplink POS routers
        "10:56:CA:F6:", // GoEnergy commercial gas station fixed Peplink POS routers
        "00:0D:67:8B:", // Comcast Xfinity aerial strand-mounted Wi-Fi APs ("OutOfService" / "XFINITY")
        "88:4F:59:8E:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:4F:59:BB:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:9C:AD:B9:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "88:9C:AD:BD:", // City of Tucson fixed municipal building Cisco APs ("cotwifi" / "cotpublic")
        "AC:2A:A1:9D:", // City of Tucson fixed municipal building Cisco APs ("cotpublic" / "cot-iot")
        "04:F0:21:",    // Compex Systems highway light-pole / intersection V2X backhaul modules
        "00:40:29:",    // Compex Systems fixed wireless backhaul modules
        "00:80:48:",    // Compex Incorporated fixed wireless backhaul modules
        "24:B2:B9:"     // Flock Safety / Liteon ALPR cameras (collected in local DB, never shown on maps)
    )

    private val MUNICIPAL_TRAFFIC_OR_TRANSIT_SSID_REGEX = Regex(
        "(?i)^\\s*(rmat|cotwifi|cotpublic|cot-iot|GMREPCR|SunTran.*|SunLink.*|CatTran.*|Veh\\s+\\d{2,4}(?:[-_ ]?(?:2\\.?4|5)g?)?|MimoSeries.*|SUSD-BUS.*|TUSD[-_ ].*|MUSD[-_ ].*|VAIL[-_ ].*|.*-BUS.*)\\s*$"
    )

    /** Fixed indoor branch/failover router SSIDs (NEVER R920/R980/R1900/IBR900/IBR1700, which are ruggedized IN-VEHICLE patrol routers!). */
    private val FIXED_BRANCH_ROUTER_MODEL_SSID_REGEX = Regex(
        "(?i)^\\s*(E10[0-9][A-Z]?-.*|E11[0-9][A-Z]?-.*|E30[0-9][A-Z]?-.*|E3000[A-Z]?-.*|IBR[236][05]0[A-Z]?-.*|CBA[78]50.*|W185[05].*|FX3100.*|FX4100.*|FX4200.*|Verizon-M3100.*|Verizon-MiFi.*|Verizon Jetpack.*|AISMobile.*|MimoSeries.*)\\s*$"
    )

    /** KARR Auto Security (Directed Electronics) aftermarket dealership lot-management/car-alarm BLE modules (`QT <8hex>` / `DR <8hex>`). */
    private val KARR_DEALER_BLE_ALARM_REGEX = Regex("^\\s*(DR|QT)\\s+[0-9A-Fa-f]{8}\\s*$")

    private val IGNORED_INFRA_OR_RETAIL_SSID_REGEX = Regex(
        "(?i)^\\s*(rmat|cotwifi|cotpublic|cot-iot|GMREPCR|CBCAloha.*|SunTran.*|SunLink.*|CatTran.*|Veh\\s+\\d{2,4}(?:[-_ ]?(?:2\\.?4|5)g?)?|MimoSeries.*|Chill N NW|Tap4G.*|RAI-SIGNAGE.*|H&R Block.*|Saladandgo.*|McDonalds.*|McD[-_ ].*|Waystation.*|eBOS|CrystalMT|GoEnergy.*|HCI Mobile.*|MWMBackUp.*|AISMobile.*|Phone|Guys Win|Tucsonmemorials|Club Demonstration.*|TeslaWiFi.*|sscw_Store_WIFI.*|SBXL.*|Aloha_POS.*|Toast_POS.*|sc-RD.*-Maint|TrakkaStream.*|PEPLINK_[0-9A-Fa-f]{4}|E10[0-9][A-Z]?-.*|E11[0-9][A-Z]?-.*|E30[0-9][A-Z]?-.*|E3000[A-Z]?-.*|IBR[236][05]0[A-Z]?-.*|CBA[78]50.*|W185[05].*|FX3100.*|FX4100.*|FX4200.*|Verizon-M3100.*|Verizon-MiFi.*|Verizon Jetpack.*|Young Donut.*|ArmMan WiFi.*|NWAF.*|SUSD-BUS.*|TUSD[-_ ].*|MUSD[-_ ].*|VAIL[-_ ].*|.*-BUS.*|PioneerStore.*|WRANGLERS.*|OutOfService|XFINITY|xfinitywifi|CableWiFi)\\s*$"
    )

    /** Inseego / Novatel 5G FWA & MiFi OUIs widely deployed as Verizon/T-Mobile business broadband gateways. */
    private val INSEEGO_FWA_OR_MIFI_OUIS = setOf(
        "00:15:FF", "18:EE:86", "28:80:A2", "78:0C:71", "E0:86:14"
    )

    /** Peplink / Pepwave OUIs: unmarked HSI/federal fleet deployments hide SSID (`""`), whereas commercial/RV/SOHO units broadcast cleartext SSIDs. */
    private val PEPLINK_OUIS = setOf(
        "D4:13:F8", "10:56:CA", "00:11:6E", "6C:A3:D3", "00:1A:DD", "A8:C0:EA"
    )

    private val FIRE_SSID_REGEX = Regex("(?i)^(TFDCP.*|KNOX|KNOX[-_ ]?(BOX|MED|WIFI|EKEY|KEY).*|\\s*(TFD_|TFD\\d+|TUCSON_?FIRE|NWFD.*|GRFD.*|GVFD.*|AVFD.*|OVFD.*|RMFD.*|PCFD.*|SVFD.*|RVFD.*|MTFD.*|PTFD.*))$")
    private val MOBILE_VEHICLE_ROUTER_SSID_REGEX = Regex("(?i)^\\s*(R1900|R920|R980|IBR900|IBR1700)-[0-9A-Za-z_-]+\\s*$")
    private val DEFAULT_ROUTER_MODEL_SSID_REGEX = Regex("(?i)^\\s*(IBR900|IBR1700|R920|R980|R1900)-[0-9A-Za-z_-]+\\s*$")
    private val FLEET_UNIT_SSID_REGEX = Regex("(?i)^\\s*(Unit|Car|SQD|K9|TAHOE|RAM|SUP)[\\s_-]*\\d+.*$")
    private val MULTI_RADIO_ROUTER_OUIs = setOf(
        "00:30:44", "00:E0:1C",                                     // Cradlepoint / Ericsson Enterprise Wireless
        "D4:13:F8", "10:56:CA", "00:11:6E", "6C:A3:D3", "00:1A:DD", "A8:C0:EA", // Peplink / Pepwave
        "00:14:3E", "00:A0:D5", "28:A3:31", "50:13:9D", "64:CE:6E", // Sierra Wireless AirLink
        "84:DB:2F", "CC:93:4A", "00:16:C0",                         // Sierra Wireless / Semtech
        "00:15:FF", "18:EE:86", "28:80:A2", "78:0C:71", "E0:86:14", // Inseego / Novatel MiFi & Vehicle
        "00:40:9D", "00:1E:42", "00:18:0A", "E4:3E:D7"              // Digi International / Teltonika / Meraki
    )
    private val GENERIC_FLEET_ROUTER_OUIs = MULTI_RADIO_ROUTER_OUIs
    private val EXPLICIT_FEDERAL_SSID_REGEX = Regex("(?i)(?:\\b(CBP|BP[_-]?\\d*|USBP|ICE|ERO|HSI|FPS|DHS|FED)\\b|(?:^|[^A-Z0-9])(CBP_|DHS_|ICE_|HSI_|FPS_))")
    private val EXPLICIT_AGENCY_PREFIX_TOKENS = listOf(
        "CBP_", "DHS_", "ICE_", "HSI_", "FPS_", "TPD_", "PCSD_", "PCSD-"
    )
    private val EXPLICIT_AGENCY_SSID_PREFIX_REGEX = Regex(
        "(?i)(?:^|[^A-Z0-9])(CBP_|DHS_|ICE_|HSI_|FPS_|TPD_|PCSD_|PCSD-)"
    )
    private val FACILITY_SSID_REGEX = Regex(
        "(?i)^\\s*(CBP|DHS|ICE|HSI|FPS|TPD|PCSD|PCSO)[_-]?(HOME|GUEST(?:[_-]?[A-Z0-9]+)?|HQ|FACILITY|OFFICE|STATION|BLDG)\\s*$"
    )

    /** Confidently field-attested fixed agency facility / station / checkpoint NIC sub-blocks. */
    private val ATTESTED_FACILITY_SUBBLOCKS = listOf(
        "E4:55:A8:51:EF",
        "E4:55:A8:52:2C",
        "E6:55:B8:52:2C",
        "F6:55:A8:52:2C",
        "F6:55:B8:52:2C",
        "E4:55:A8:05:D2",
        "E4:55:A8:05:F6",
        "E2:55:A8:05:D2",
        "E2:55:A8:05:F6",
        "9C:05:D6:37:6D",
        "D8:B3:70:69:07",
        "74:90:BC:52:A4",
        "EA:CB:BC:8B:07"
    )

    /** Confidently field-attested NIC sub-blocks (> 24-bit) derived from multi-session Tucson telemetry. */
    private val ATTESTED_AGENCY_SUBBLOCKS = listOf(
        "00:30:44:74:",
        "00:30:44:6B:5F:",
        "9C:05:D6:37:6D:",
        "D8:B3:70:69:07:",
        "8C:1F:64:DF:0",
        "00:30:44:22:8",
        "00:30:44:22:9",
        "00:30:44:A2:E8:",
        "00:30:44:1D:46:",
        "40:ED:98:3",
        "D4:13:F8:61:29:",
        "D4:13:F8:0A:41:",
        "E4:55:A8:05:D2:",
        "E4:55:A8:05:F6:",
        "E2:55:A8:05:D2:",
        "E2:55:A8:05:F6:",
        "E4:55:A8:51:EF:",
        "E4:55:A8:52:2C:",
        "E6:55:B8:52:2C:",
        "F6:55:A8:52:2C:",
        "F6:55:B8:52:2C:",
        "74:90:BC:52:A4:",
        "EA:CB:BC:8B:07:",
        "00:30:44:B3:E7:",
        "00:30:44:9C:36:"
    )

    /** True when coordinates are unknown or lie inside the Pima / Greater Tucson regional bounding box. */
    fun inPimaTucsonRegion(lat: Double?, lon: Double?): Boolean {
        if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite()) return true
        return lat in 31.42..32.68 && lon in -113.35..-110.42
    }

    fun isAttestedFacilitySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (!inPimaTucsonRegion(lat, lon)) return false
        val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
        val canon = canonicalHardwareOuiMac(rawNorm)
        return ATTESTED_FACILITY_SUBBLOCKS.any { pfx ->
            rawNorm.startsWith(pfx) || canon.startsWith(pfx)
        }
    }

    fun isFacilitySsid(ssid: String?): Boolean {
        val clean = ssid?.trim().orEmpty()
        return clean.isNotEmpty() && FACILITY_SSID_REGEX.matches(clean)
    }

    fun isFacilityCandidate(mac: String?, ssid: String?, lat: Double? = null, lon: Double? = null): Boolean {
        if (!mac.isNullOrBlank() && isAttestedFacilitySubblock(mac, lat, lon)) return true
        return isFacilitySsid(ssid)
    }

    fun isAttestedAgencySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (!inPimaTucsonRegion(lat, lon)) return false
        val rawNorm = normalizeMac(mac).removePrefix("HW:MAC:")
        val canon = canonicalHardwareOuiMac(rawNorm)
        return isAttestedFacilitySubblock(rawNorm, lat, lon) ||
            ATTESTED_AGENCY_SUBBLOCKS.any { rawNorm.startsWith(it) || canon.startsWith(it) }
    }

    fun isMobileVehicleRouterModelSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && MOBILE_VEHICLE_ROUTER_SSID_REGEX.matches(ssid.trim())

    /**
     * Maps locally-administered virtual BSSIDs (e.g. `06:30:44:74:AB:83` `PCSD-Vehicle` or
     * `D6:13:F8:7F:C6:48` `Guys Win`) back to their physical hardware OUI (`00:30:44` or `D4:13:F8`)
     * so secondary/5GHz/guest VAPs group with their primary physical router radio.
     */
    fun canonicalHardwareOuiMac(raw: String): String {
        val norm = normalizeMac(raw)
        if (norm.length != 17) return norm
        val tail = norm.substring(2) // ":BB:CC:DD:EE:FF"
        val prefix8 = norm.take(8)
        return when (prefix8) {
            "02:30:44", "06:30:44", "0A:30:44", "0E:30:44" -> "00$tail"
            "D2:13:F8", "D6:13:F8" -> "D4$tail"
            "12:56:CA", "16:56:CA" -> "10$tail"
            "02:11:6E", "06:11:6E" -> "00$tail"
            "6E:A3:D3", "6A:A3:D3" -> "6C$tail"
            "02:14:3E", "06:14:3E" -> "00$tail"
            "02:A0:D5", "06:A0:D5" -> "00$tail"
            "02:18:0A", "06:18:0A" -> "00$tail"
            "02:1E:42", "06:1E:42" -> "00$tail"
            "02:40:9D", "06:40:9D" -> "00$tail"
            "E2:3E:D7", "E6:3E:D7" -> "E4$tail"
            "02:E0:1C", "06:E0:1C" -> "00$tail"
            else -> norm
        }
    }

    /**
     * Returns true when [ssid] explicitly identifies a Law Enforcement, Sheriff, Fire, Federal, or Fleet Unit
     * vehicle/tactical/facility asset (which always overrides generic router suppression).
     */
    fun isExplicitAgencyOrTacticalSsid(ssid: String?): Boolean {
        val clean = ssid?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (EXPLICIT_AGENCY_PREFIX_TOKENS.any { clean.startsWith(it, ignoreCase = true) } ||
            EXPLICIT_AGENCY_SSID_PREFIX_REGEX.containsMatchIn(clean)
        ) {
            return true
        }
        return EXPLICIT_FEDERAL_SSID_REGEX.containsMatchIn(clean) ||
            LAW_ENFORCEMENT_SSID_REGEX.containsMatchIn(clean) ||
            SHERIFF_SSID_REGEX.containsMatchIn(clean) ||
            FIRE_SSID_REGEX.matches(clean) ||
            FLEET_UNIT_SSID_REGEX.matches(clean)
    }

    /**
     * Returns true when 802.11 beacon capabilities advertise an unencrypted Open `[ESS]` network
     * (typical of commercial guest portals like `Guys Win`, municipal `cotwifi`, etc., and never used on tactical vehicle routers).
     */
    fun isOpenPublicWifiCapabilities(capabilities: String?): Boolean {
        val cap = capabilities?.uppercase().orEmpty()
        if (!cap.contains("[ESS]")) return false
        return !cap.contains("WPA") && !cap.contains("RSN") && !cap.contains("WEP") && !cap.contains("SAE") && !cap.contains("OWE")
    }

    fun isMunicipalTrafficCabinetOrTransit(mac: String, ssidOrName: String?): Boolean {
        val normMac = normalizeMac(mac)
        if (IGNORED_INFRA_MAC_PREFIXES.any { normMac.startsWith(it) }) return true
        val ssid = ssidOrName?.trim().orEmpty()
        return ssid.isNotEmpty() && MUNICIPAL_TRAFFIC_OR_TRANSIT_SSID_REGEX.matches(ssid)
    }

    fun isFixedBranchRouterModelSsid(ssidOrName: String?): Boolean {
        val ssid = ssidOrName?.trim().orEmpty()
        return ssid.isNotEmpty() && FIXED_BRANCH_ROUTER_MODEL_SSID_REGEX.matches(ssid)
    }

    /**
     * Principled multi-BSSID hardware-group filter derived from field telemetry (`known_devices` + `device_details`):
     * Evaluates all sibling VAPs belonging to the same physical router (`routerRadioGroupKey(mac)`) together.
     * - If ANY sibling broadcasts an explicit agency/tactical SSID or belongs to an attested agency/facility sub-block,
     *   returns `false` (never suppress).
     * - Otherwise returns `true` (suppress from threats/alerts while still collecting in DB) if ANY sibling exhibits:
     *   1. Municipal traffic cabinet / transit / fixed branch router model / retail SSID (`isIgnoredInfrastructureOrRetail`)
     *   2. Continuous 802.11 Beacon TSF uptime > 16 hours (`MAX_MOBILE_BEACON_UPTIME_MS`)
     *   3. Unencrypted Open `[ESS]` public/guest Wi-Fi VAP (`isOpenPublicWifiCapabilities`)
     *   4. Multi-session stationary router familiarity (`isStaticBaselineRouter`)
     */
    fun isFixedRoomOrBuildingWifiAp(snap: org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot): Boolean {
        val wifi = snap.advert?.wifi ?: return false
        if (wifi.client) return false
        val ssid = snap.name?.trim().orEmpty()
        if (isExplicitAgencyOrTacticalSsid(ssid) || isAttestedAgencySubblock(snap.mac)) return false
        val upSince = snap.upSince ?: wifi.upSince
        if (upSince != null && snap.lastSeen > upSince && (snap.lastSeen - upSince) > MAX_MOBILE_BEACON_UPTIME_MS) {
            return true
        }
        val capUp = wifi.capabilities.uppercase()
        if (capUp.contains("[ESS]")) {
            if (ssid.isNotEmpty() && isOpenPublicWifiCapabilities(capUp)) return true
            if (capUp.contains("TKIP")) return true
            if (ssid.isNotEmpty() && ROOM_OR_BUILDING_SSID_REGEX.matches(ssid)) return true
            val normMac = normalizeMac(snap.mac)
            if (CITATION_PRINTER_OUIs.any { normMac.startsWith(it) } &&
                !ssid.startsWith("DIRECT-", ignoreCase = true) &&
                !ZEBRA_PRINTER_REGEX.containsMatchIn(ssid)
            ) {
                return true
            }
        }
        return false
    }

    fun isStationaryOrCommercialRouterGroup(
        groupSnapshots: List<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        context: Context? = null
    ): Boolean {
        if (groupSnapshots.isEmpty()) return false
        if (groupSnapshots.any { isExplicitAgencyOrTacticalSsid(it.name) || isAttestedAgencySubblock(it.mac) }) {
            return false
        }
        for (s in groupSnapshots) {
            if (isIgnoredInfrastructureOrRetail(s.mac, s.name)) return true
            if (isFixedRoomOrBuildingWifiAp(s)) return true
            val upSince = s.upSince ?: s.advert?.wifi?.upSince
            if (upSince != null && s.lastSeen > upSince && (s.lastSeen - upSince) > MAX_MOBILE_BEACON_UPTIME_MS) {
                return true
            }
            val wifi = s.advert?.wifi
            if (wifi != null && !wifi.client && (
                (!s.name.isNullOrBlank() && isOpenPublicWifiCapabilities(wifi.capabilities)) ||
                    org.tucsoncommunity.kokoho.detect.FixedRouter.isBranchDefaultOrOpenRouter(s.name, wifi.capabilities)
                )
            ) {
                return true
            }
            val pos = s.lastPosition ?: s.place
            if (isStaticBaselineRouter(context, s.mac, pos?.lat, pos?.lon)) {
                return true
            }
        }
        return false
    }

    /**
     * Returns true when [mac] matches a multi-agency cellular router OUI (Cradlepoint/Sierra/Peplink/Digi/Meraki)
     * without an explicit federal/agency SSID or explicit field-attested agency NIC sub-block (e.g. `00:30:44:74` PCSD-Vehicle).
     */
    fun isGenericUnmarkedFleetRouter(mac: String, ssid: String?): Boolean {
        if (isAttestedAgencySubblock(mac)) return false
        val canon = canonicalHardwareOuiMac(mac)
        val prefix = canon.take(8)
        if (prefix !in GENERIC_FLEET_ROUTER_OUIs) return false
        val clean = ssid?.trim().orEmpty()
        if (clean.isEmpty()) return true
        if (isExplicitAgencyOrTacticalSsid(clean)) return false
        return true
    }

    private val HEX_CHARS = "0123456789ABCDEF"

    private fun hexDigitVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    /** Zero-allocation fast path when [raw] is already canonical `AA:BB:CC:DD:EE:FF`. */
    fun normalizeMac(raw: String): String {
        if (raw.length == 17 &&
            raw[2] == ':' && raw[5] == ':' && raw[8] == ':' && raw[11] == ':' && raw[14] == ':'
        ) {
            var alreadyUpper = true
            var validHex = true
            for (i in 0 until 17) {
                if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) continue
                val c = raw[i]
                if (c in '0'..'9' || c in 'A'..'F') continue
                if (c in 'a'..'f') {
                    alreadyUpper = false
                } else {
                    validHex = false
                    break
                }
            }
            if (validHex) {
                if (alreadyUpper) return raw
                val buf = CharArray(17)
                for (i in 0 until 17) {
                    val c = raw[i]
                    buf[i] = if (c in 'a'..'f') (c - 32) else c
                }
                return String(buf)
            }
        }
        val trimmed = raw.trim()
        if (trimmed.length == 17 &&
            trimmed[2] == ':' && trimmed[5] == ':' && trimmed[8] == ':' && trimmed[11] == ':' && trimmed[14] == ':'
        ) {
            val buf = CharArray(17)
            var ok = true
            for (i in 0 until 17) {
                val c = trimmed[i]
                if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) {
                    buf[i] = ':'
                } else if (c in '0'..'9' || c in 'A'..'F') {
                    buf[i] = c
                } else if (c in 'a'..'f') {
                    buf[i] = c - 32
                } else {
                    ok = false
                    break
                }
            }
            if (ok) return String(buf)
        }
        val hexBuf = CharArray(12)
        var count = 0
        for (i in trimmed.indices) {
            val c = trimmed[i]
            val up = when (c) {
                in '0'..'9', in 'A'..'F' -> c
                in 'a'..'f' -> c - 32
                else -> continue
            }
            if (count < 12) hexBuf[count] = up
            count++
        }
        if (count == 12) {
            val out = CharArray(17)
            var src = 0
            var dst = 0
            while (src < 12) {
                if (src > 0) out[dst++] = ':'
                out[dst++] = hexBuf[src++]
                out[dst++] = hexBuf[src++]
            }
            return String(out)
        }
        return trimmed.uppercase(java.util.Locale.US)
    }

    /**
     * Collapses dual-band and locally-administered virtual BSSIDs belonging to the same physical fleet router radio:
     *  - Cradlepoint (`00:30:44:` and `06:30:44:` canonicalized to `00:30:44:`) masks final byte `& 0xF0` (`/44`),
     *    unifying `:36..:39` (`IBR1700-d36`) into `00:30:44:74:AD:30`.
     *  - Other multi-radio fleet router OUIs (`D4:13:F8`, `10:56:CA`, etc.) mask final byte `& 0xF8` (`/45`).
     */
    fun routerRadioGroupKey(mac: String): String {
        val norm = canonicalHardwareOuiMac(mac)
        if (norm.length != 17 || norm[2] != ':' || norm[5] != ':' || norm[8] != ':' || norm[11] != ':' || norm[14] != ':') {
            return norm
        }
        val oui = norm.substring(0, 8)
        if (oui in MULTI_RADIO_ROUTER_OUIs) {
            val hi = hexDigitVal(norm[15])
            val lo = hexDigitVal(norm[16])
            if (hi >= 0 && lo >= 0) {
                val last = (hi shl 4) or lo
                val mask = if (oui == "00:30:44") 0xF0 else 0xF8
                val masked = last and mask
                val mHi = HEX_CHARS[(masked ushr 4) and 0x0F]
                val mLo = HEX_CHARS[masked and 0x0F]
                if (norm[15] == mHi && norm[16] == mLo) return norm
                val buf = norm.toCharArray()
                buf[15] = mHi
                buf[16] = mLo
                return String(buf)
            }
        }
        return norm
    }

    fun isLowConfidenceDefaultRouterSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && DEFAULT_ROUTER_MODEL_SSID_REGEX.matches(ssid.trim())

    fun isHighValueUnitSsid(ssid: String?): Boolean =
        !ssid.isNullOrBlank() && FLEET_UNIT_SSID_REGEX.matches(ssid.trim())

    /**
     * Returns true if a device/entity is a Flock / ALPR camera (which may be collected in the
     * local database to improve third-party services, but must never appear on any map).
     */
    fun isFlockCamera(macOrKey: String?, labelOrName: String?): Boolean {
        val m = macOrKey?.trim()?.uppercase().orEmpty()
        if (m.startsWith("24:B2:B9") || m.contains("24:B2:B9")) return true
        val txt = labelOrName?.trim().orEmpty()
        if (txt.contains("Flock", ignoreCase = true) ||
            txt.contains("ALPR", ignoreCase = true) ||
            txt.contains("LPR Optical", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    private val DJI_ALL_OUIS = setOf(
        "20:1F:55", "60:60:1F", "34:D2:62", "48:1C:B9", "E4:7A:2C", "58:B8:58", "04:A8:5A",
        "8C:58:23", "0C:9A:E6", "88:29:85", "4C:43:F6", "9C:5A:8A", "EC:72:F7", "34:91:F0"
    )

    private val DJI_CONSUMER_NON_ENTERPRISE_24BIT_OUIS = setOf(
        "20:1F:55", "0C:9A:E6", "8C:58:23", "E4:7A:2C", "88:29:85", "58:B8:58", "4C:43:F6"
    )

    private val DJI_CONSUMER_HANDHELD_NAME_REGEX = Regex(
        "(?i)(?:^|\\b)(?:dji[-_ ]?)?(?:osmo(?:[-_ ]?(?:action|pocket|mobile|nano|360|\\d)\\w*|\\b)|om[-_ ]?(?:\\d|se)\\b\\w*|rs[-_ ]?\\d\\w*|ronin\\w*|dji[-_ ]?mic\\w*|mic[-_ ]?(?:mini|[123])\\w*)(?:\\b|$)"
    )

    private val DJI_SHORT_MIC_NAME_REGEX = Regex("(?i)^mic(?:[-_ ]|[0-9]|$)")

    /**
     * Returns true when a MAC / SSID / BLE name belongs to DJI consumer handheld cameras, gimbals,
     * or wireless microphones (`OsmoAction*`, `OsmoPocket*`, `OsmoMobile*`, `OM *`, `RS *`, `Ronin*`,
     * `DJI Mic*`, or DJI Osmo Technology OUI `20:1F:55`).
     */
    fun isDjiConsumerHandheld(mac: String?, ssidOrName: String?, vendor: String? = null): Boolean {
        val rawNorm = mac?.let { normalizeMac(it) }.orEmpty()
        val canonNorm = if (rawNorm.isNotEmpty()) canonicalHardwareOuiMac(rawNorm) else ""
        if (rawNorm.startsWith("20:1F:55") || canonNorm.startsWith("20:1F:55")) return true
        val vend = vendor?.trim().orEmpty()
        if (vend.contains("DJI Osmo", ignoreCase = true)) return true
        val name = ssidOrName?.trim().orEmpty()
        if (name.isEmpty()) return false
        if (DJI_CONSUMER_HANDHELD_NAME_REGEX.containsMatchIn(name)) return true
        val isDjiOui = (rawNorm.length >= 8 && rawNorm.take(8) in DJI_ALL_OUIS) ||
            (canonNorm.length >= 8 && canonNorm.take(8) in DJI_ALL_OUIS) ||
            vend.contains("DJI", ignoreCase = true)
        if (isDjiOui && DJI_SHORT_MIC_NAME_REGEX.containsMatchIn(name)) return true
        return false
    }

    /**
     * Returns true if a MAC / SSID belongs to fixed non-Flock highway/traffic infrastructure,
     * Compex light-pole backhaul (`MimoSeries*`), Axon Networks consumer ISP home routers (`00:58:28`),
     * fixed Cradlepoint/Inseego branch routers (`IBR600C-*`, `E100-*`), DJI consumer handhelds, or known retail POS backup Wi-Fi.
     */
    fun isNonFlockIgnoredInfraOrRetail(mac: String, ssidOrName: String?, vendor: String? = null): Boolean {
        val effectiveName = ssidOrName?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(mac)
        if (isRetailStoreBleOrWifiName(effectiveName)) return true
        if (isDesktopOrRetailZebraPrinter(effectiveName, vendor)) return true
        if (isExplicitAgencyOrTacticalSsid(effectiveName)) return false
        if (isDjiConsumerHandheld(mac, effectiveName, vendor)) return true
        if (isAxonNetworksConsumerRouter(mac, effectiveName, vendor)) return true
        val normMac = normalizeMac(mac)
        if (IGNORED_INFRA_MAC_PREFIXES.any { it != "24:B2:B9:" && normMac.startsWith(it) }) return true
        val ssid = effectiveName?.trim().orEmpty()
        if (isAttestedAgencySubblock(normMac) && ssid.startsWith("PEPLINK_", ignoreCase = true)) {
            return false
        }
        if (ssid.isNotEmpty() && (KARR_DEALER_BLE_ALARM_REGEX.matches(ssid) || IGNORED_INFRA_OR_RETAIL_SSID_REGEX.matches(ssid))) return true
        // Custom-named Inseego 5G FWA business gateways (e.g. "CrystalMT") are commercial internet modems unless explicitly tactical/fleet-named.
        val canonPrefix = canonicalHardwareOuiMac(normMac).take(8)
        if (canonPrefix in INSEEGO_FWA_OR_MIFI_OUIS &&
            ssid.isNotEmpty() &&
            !isMobileVehicleRouterModelSsid(ssid)
        ) {
            return true
        }
        // Commercial/RV/SOHO/utility Peplink routers with cleartext non-tactical SSIDs (e.g. "TrakkaStream", "sc-RD3147-Maint", "PEPLINK_3BE0")
        // are suppressed unless on an attested agency subblock or broadcasting an explicit tactical/mobile-router SSID.
        if (canonPrefix in PEPLINK_OUIS &&
            ssid.isNotEmpty() &&
            !isAttestedAgencySubblock(normMac) &&
            !isMobileVehicleRouterModelSsid(ssid)
        ) {
            return true
        }
        return false
    }

    /**
     * Returns true if a MAC / SSID belongs to a known municipal traffic-signal cabinet (`"rmat"`),
     * intersection V2X bridge, ambulance ePCR, Flock camera, DJI consumer handheld, or fixed commercial/retail POS backup router.
     */
    fun isIgnoredInfrastructureOrRetail(mac: String, ssidOrName: String?): Boolean {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssidOrName?.trim().orEmpty()
        val effKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val memoKey = "$rawNorm|$effKeySsid"
        ignoredInfraMemo[memoKey]?.let { return it }
        val computed = isFlockCamera(rawNorm, ssidOrName) || isNonFlockIgnoredInfraOrRetail(rawNorm, ssidOrName)
        if (ignoredInfraMemo.size > 4096) ignoredInfraMemo.clear()
        ignoredInfraMemo[memoKey] = computed
        return computed
    }

    private val TIER_B_INVESTIGATIVE_24BIT_OUIS = setOf(
        "00:18:0A", "00:1E:42", "E4:3E:D7", "00:0C:42", "74:AC:B9", "B4:FB:E4", "DC:A6:32"
    )

    fun isTierBInvestigativeOuiOnly(mac: String): Boolean {
        val rawNorm = normalizeMac(mac)
        val canonNorm = canonicalHardwareOuiMac(rawNorm)
        if (rawNorm.length >= 8 && rawNorm.take(8) in TIER_B_INVESTIGATIVE_24BIT_OUIS) return true
        if (canonNorm.length >= 8 && canonNorm.take(8) in TIER_B_INVESTIGATIVE_24BIT_OUIS) return true
        return investigativeWatchlists.macPrefixes.any { entry ->
            val pfx = entry.prefix.trim().uppercase()
            pfx.isNotEmpty() && (rawNorm.startsWith(pfx) || canonNorm.startsWith(pfx))
        }
    }

    private val CURATED_ATTESTED_SUBBLOCK_FALLBACKS = listOf(
        FleetOuiSig("00:30:44:74", "COUNTY_SHERIFF", "Pima County Sheriff Fleet Router (IBR1700 / PCSD-Vehicle)", 92),
        FleetOuiSig("00:30:44:6B:5F", "CITY_POLICE", "Patrol Fleet 5G Vehicle Router (Cradlepoint R920)", 86),
        FleetOuiSig("9C:05:D6:37:6D", "CITY_POLICE", "Tucson PD Anti-Gang Tactical AP", 92),
        FleetOuiSig("D8:B3:70:69:07", "CITY_POLICE", "Tucson PD Anti-Gang Tactical AP", 92),
        FleetOuiSig("8C:1F:64:DF:0", "CITY_POLICE", "Cyberkar Patrol Vehicle Integrated MDT/Router", 90),
        FleetOuiSig("00:30:44:22:8", "FIRE", "Tucson Fire Fleet Router / Knox eKey (IBR1700 / TFDCP)", 90),
        FleetOuiSig("00:30:44:22:9", "FIRE", "Tucson Fire Fleet Router / Knox eKey (IBR1700 / TFDCP)", 90),
        FleetOuiSig("00:30:44:A2:E8", "FIRE", "Tucson Fire Fleet Router (TFDCP / KNOX)", 90),
        FleetOuiSig("00:30:44:1D:46", "FIRE", "Avra Valley Fire District Fleet Router (AVFD)", 90),
        FleetOuiSig("40:ED:98:3", "FIRE", "Knox Company Fire Apparatus / MedVault eKey", 88),
        FleetOuiSig("D4:13:F8:61:29", "DHS_HSI", "DHS HSI Unmarked Tactical Peplink Router (Unit 20)", 90),
        FleetOuiSig("D4:13:F8:0A:41", "DHS_HSI", "DHS HSI Unmarked Mobile Peplink Router", 88),
        FleetOuiSig("E4:55:A8:05:D2", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E4:55:A8:05:F6", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E2:55:A8:05:D2", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E2:55:A8:05:F6", "DHS_HSI", "DHS HSI Arizona Tactical / Facility AP", 92),
        FleetOuiSig("E4:55:A8:51:EF", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("E4:55:A8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("E6:55:B8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("F6:55:A8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("F6:55:B8:52:2C", "DHS_CBP", "DHS CBP Tucson Facility / Checkpoint AP", 90),
        FleetOuiSig("74:90:BC:52:A4", "DHS_CBP", "DHS CBP Tucson Facility AP (CBP_Home)", 92),
        FleetOuiSig("EA:CB:BC:8B:07", "DHS_CBP", "DHS CBP Tucson Facility Guest AP (CBP_GUEST_M)", 90),
        FleetOuiSig("00:30:44:B3:E7", "DHS_CBP", "DHS CBP Hidden Fleet Cradlepoint Router (WPA3)", 88),
        FleetOuiSig("00:30:44:9C:36", "DHS_CBP", "DHS CBP Hidden Fleet Cradlepoint Router", 86)
    )

    @Volatile
    private var cachedSpecificCuratedPool: List<FleetOuiSig>? = null
    @Volatile
    private var cachedUpperFleetOuis: List<Pair<String, FleetOuiSig>>? = null

    private val NO_OUI_MATCH = FleetOuiSig("", "UNKNOWN", "", 0)
    private val NO_SSID_MATCH = KokohoAgency.UNKNOWN to ""
    private val ignoredInfraMemo = java.util.concurrent.ConcurrentHashMap<String, Boolean>(1024)
    private val matchOuiMemo = java.util.concurrent.ConcurrentHashMap<String, FleetOuiSig>(1024)
    private val matchOuiOrSsidMemo = java.util.concurrent.ConcurrentHashMap<String, Pair<KokohoAgency, String>>(1024)

    fun invalidateSignatureMemoCaches() {
        cachedSpecificCuratedPool = null
        cachedUpperFleetOuis = null
        ignoredInfraMemo.clear()
        matchOuiMemo.clear()
        matchOuiOrSsidMemo.clear()
    }

    private fun ensureCompiledOuiPools(): Pair<List<FleetOuiSig>, List<Pair<String, FleetOuiSig>>> {
        var spec = cachedSpecificCuratedPool
        var upper = cachedUpperFleetOuis
        if (spec != null && upper != null) return spec to upper
        val combined = (fleetOuis + CURATED_ATTESTED_SUBBLOCK_FALLBACKS)
            .map { it.copy(prefix = it.prefix.uppercase(java.util.Locale.US)) }
            .distinctBy { it.prefix }
        spec = combined.filter { it.prefix.length > 8 }.sortedByDescending { it.prefix.length }
        upper = fleetOuis
            .map { it.prefix.uppercase(java.util.Locale.US) to it }
            .sortedByDescending { it.first.length }
        cachedSpecificCuratedPool = spec
        cachedUpperFleetOuis = upper
        return spec to upper
    }

    /** Matches a Wi-Fi / BLE MAC address against curated fleet router / tactical / drone OUI prefixes & IEEE 28/36-bit sub-blocks. */
    fun matchOui(mac: String, ssidOrName: String? = null): FleetOuiSig? {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssidOrName?.trim().orEmpty()
        val effectiveKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val memoKey = "$rawNorm|$effectiveKeySsid"
        matchOuiMemo[memoKey]?.let { cached ->
            return if (cached === NO_OUI_MATCH) null else cached
        }
        val computed = matchOuiUncached(rawNorm, ssidOrName)
        if (matchOuiMemo.size > 4096) matchOuiMemo.clear()
        matchOuiMemo[memoKey] = computed ?: NO_OUI_MATCH
        return computed
    }

    private fun matchOuiUncached(rawNorm: String, ssidOrName: String?): FleetOuiSig? {
        if (isIgnoredInfrastructureOrRetail(rawNorm, ssidOrName)) return null
        val norm = canonicalHardwareOuiMac(rawNorm)
        val (specificPool, upperFleet) = ensureCompiledOuiPools()
        // Check explicit curated >24-bit sub-blocks first (longest-prefix match, pre-sorted descending by length)
        for (sig in specificPool) {
            if (rawNorm.startsWith(sig.prefix) || norm.startsWith(sig.prefix)) {
                return sig
            }
        }

        // Tier-B investigative OUIs (00:1E:42 Teltonika, E4:3E:D7 Digi, 00:18:0A Meraki, etc.) never match as Tier-A FleetOuiSig on bare OUI
        if (isTierBInvestigativeOuiOnly(rawNorm)) return null

        val sub = KokohoReferenceTables.lookupMacSubblock(norm)
        // Exclude non-tactical IEEE 28/36-bit sub-blocks sharing a 24-bit IEEE root (e.g. 70:B3:D5 / 8C:1F:64 / 00:50:C2)
        if (sub != null && (sub.role == "CIVIL_SUBBLOCK" || sub.role == "CONSUMER_ISP" || sub.role == "INFRA_BACKHAUL" || sub.role == "FLOCK_ALPR")) {
            return null
        }
        for ((pfx, sig) in upperFleet) {
            if (rawNorm.startsWith(pfx) || norm.startsWith(pfx)) {
                return sig
            }
        }
        if (sub != null && sub.agency != null && sub.role != "BODY_CAM" && sub.role != "LMR_RADIO") {
            if (sub.role == "DRONE" && norm.length >= 8 && norm.substring(0, 8) in DJI_CONSUMER_NON_ENTERPRISE_24BIT_OUIS) {
                return null
            }
            val subAgency = if (sub.bitLen <= 24 && sub.role != "DRONE" && norm.length >= 8 && norm.substring(0, 8) in GENERIC_FLEET_ROUTER_OUIs) {
                KokohoAgency.SUSPICIOUS
            } else if (sub.agency == KokohoAgency.DHS_INTEROP) {
                KokohoAgency.SUSPICIOUS
            } else {
                sub.agency
            }
            return FleetOuiSig(
                prefix = sub.prefixHex.chunked(2).joinToString(":"),
                agency = subAgency.id,
                label = sub.vendor,
                confidence = if (subAgency == KokohoAgency.SUSPICIOUS) 58 else if (sub.bitLen >= 28) 88 else 78
            )
        }
        return null
    }

    private val TACTICAL_DRONE_OUIs = setOf(
        "38:1D:14",                                     // Skydio (X2 / X10 Tactical)
        "D8:80:39", "B0:30:C8",                         // Teal Drones / Red Cat (Golden Eagle sUAS)
        "90:03:B7", "A0:14:3D", "00:12:1C", "00:26:7E", "90:3A:E6", // Parrot (Anafi USA / Gov)
        "00:1A:F9", "8C:1F:64:B0:7",                    // AeroVironment (Puma / Raven)
        "14:DD:48",                                     // Shield AI (Nova / V-BAT)
        "E8:B4:70:C",                                   // Anduril Industries (Ghost / Bolt)
        "AC:86:D1:7",                                   // Quantum Systems (Vector / Trinity)
        "34:B5:F3:2",                                   // Inspired Flight (IF800 / IF1200)
        "EC:71:5E",                                     // Freefly Systems (Astro)
        "04:71:4B:1", "54:6F:71",                       // uAvionix (UAS Remote ID / Avionics)
        "EC:5B:73", "18:D7:93",                         // Autel Robotics (EVO II Dual Enterprise)
        "60:60:1F", "48:1C:B9", "34:D2:62", "04:A8:5A", // DJI Enterprise (Matrice / Mavic Enterprise)
        "26:37:12",                                     // DJI DroneID Wi-Fi Beacon OUI
        "FA:0B:BC"                                      // ASTM F3411 Wi-Fi Beacon / NAN Remote ID
    )

    private val TACTICAL_DRONE_TOKEN_REGEX =
        Regex("(?i)\\b(SKYDIO|ANAFI|BRINC|LEMUR|TEAL|AUTEL|MATRICE|MAVIC\\s*3E|MAVIC\\s*3T|AEROVIRONMENT|SHIELD\\s*AI|ANDURIL|FREEFLY|INSPIRED\\s*FLIGHT|REMOTE\\s*ID)\\b")

    /** Returns true if a device is a Pro / Enterprise / Military / Remote ID drone. */
    fun isTacticalOrRemoteIdDrone(
        mac: String,
        ssidOrName: String?,
        vendor: String?,
        hasRemoteId: Boolean
    ): Boolean {
        val effectiveName = ssidOrName?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(mac)
        if (!hasRemoteId && isDjiConsumerHandheld(mac, effectiveName, vendor)) return false
        if (hasRemoteId) return true
        val norm = normalizeMac(mac)
        if (TACTICAL_DRONE_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${effectiveName.orEmpty()} ${vendor.orEmpty()}"
        return TACTICAL_DRONE_TOKEN_REGEX.containsMatchIn(combined)
    }

    private val STATE_POLICE_SSID_REGEX =
        Regex("(?i)\\b(AZDPS|ARIZONA_?DPS|DPS_?PATROL|TROOPER|STATE_?PATROL|STATE_?POLICE|HIGHWAY_?PATROL)\\b")
    private val LAW_ENFORCEMENT_SSID_REGEX =
        Regex("(?i)(?:\\b(TUCSON_?PD|TPD_?[A-Z0-9]*|PHOENIX_?PD|MESA_?PD|TEMPE_?PD|SCOTTSDALE_?PD|FLORENCE_?PD|CASA_?GRANDE_?PD|ANTI_?GANG|SWAT|NARCOTICS|OVPD|ORO_?VALLEY_?PD|MARANA_?PD|SAHUARITA_?PD|UAPD|COMMUNITY\\s+SERVICE(?:\\s+OFFICER)?)\\b|(?:^|[^A-Z0-9])(TPD_|TPD-CSO|CSO[-_]|[_-]CSO(?:$|[^A-Z0-9])))")
    private val SHERIFF_SSID_REGEX =
        Regex("(?i)(?:\\b(PCSO|PCSD|MCSO|PIMA_?SHERIFF|PINAL_?SHERIFF|MARICOPA_?SHERIFF|SHERIFF_?TAC|SHERIFF)\\b|(?:^|[^A-Z0-9])(PCSD_|PCSD-|MCSO_|MCSO-))")
    private val FED_ICE_SSID_REGEX = Regex("(?:\\b(ICE|ERO)\\b|(?:^|[^A-Z0-9])ICE_)")
    private val FED_HSI_SSID_REGEX = Regex("(?:\\bHSI\\b|(?:^|[^A-Z0-9])HSI_)")
    private val FED_CBP_SSID_REGEX = Regex("(?:\\b(CBP|USBP|BP[_-]?\\d*)\\b|(?:^|[^A-Z0-9])CBP_)")
    private val FED_FPS_SSID_REGEX = Regex("(?:\\bFPS\\b|(?:^|[^A-Z0-9])FPS_)")

    /** Matches a Wi-Fi / BLE MAC address or SSID/vendor against curated fleet router / tactical / drone signatures. */
    fun matchOuiOrSsid(
        mac: String,
        ssid: String?,
        vendor: String?,
        hasRemoteId: Boolean = false
    ): Pair<KokohoAgency, String>? {
        val rawNorm = normalizeMac(mac)
        val cleanSsid = ssid?.trim().orEmpty()
        val effKeySsid = cleanSsid.ifEmpty {
            org.tucsoncommunity.kokoho.service.DeviceRegistry.knownNameOf(rawNorm).orEmpty()
        }
        val cleanVendor = vendor?.trim().orEmpty()
        val memoKey = "$rawNorm|$effKeySsid|$cleanVendor|$hasRemoteId"
        matchOuiOrSsidMemo[memoKey]?.let { cached ->
            return if (cached === NO_SSID_MATCH) null else cached
        }
        val computed = matchOuiOrSsidUncached(rawNorm, ssid, vendor, hasRemoteId)
        if (matchOuiOrSsidMemo.size > 4096) matchOuiOrSsidMemo.clear()
        matchOuiOrSsidMemo[memoKey] = computed ?: NO_SSID_MATCH
        return computed
    }

    private fun matchOuiOrSsidUncached(
        mac: String,
        ssid: String?,
        vendor: String?,
        hasRemoteId: Boolean
    ): Pair<KokohoAgency, String>? {
        if (isIgnoredInfrastructureOrRetail(mac, ssid)) return null
        if (isTacticalOrRemoteIdDrone(mac, ssid, vendor, hasRemoteId)) {
            return KokohoAgency.DRONE to KokohoAgency.DRONE.friendlyLabel
        }
        val cleanSsid = ssid?.trim().orEmpty()
        if (cleanSsid.isNotEmpty()) {
            if (FIRE_SSID_REGEX.matches(cleanSsid)) {
                return KokohoAgency.FIRE to KokohoAgency.FIRE.friendlyLabel
            }
            val upSsid = cleanSsid.uppercase()
            when {
                upSsid.startsWith("CBP_") -> return KokohoAgency.DHS_CBP to KokohoAgency.DHS_CBP.friendlyLabel
                upSsid.startsWith("ICE_") -> return KokohoAgency.DHS_ICE to KokohoAgency.DHS_ICE.friendlyLabel
                upSsid.startsWith("HSI_") -> return KokohoAgency.DHS_HSI to KokohoAgency.DHS_HSI.friendlyLabel
                upSsid.startsWith("FPS_") -> return KokohoAgency.DHS_FPS to KokohoAgency.DHS_FPS.friendlyLabel
                upSsid.startsWith("DHS_") -> return KokohoAgency.FEDERAL to KokohoAgency.FEDERAL.friendlyLabel
                upSsid.startsWith("TPD_") || upSsid.startsWith("TPD-") -> return KokohoAgency.CITY_POLICE to KokohoAgency.CITY_POLICE.friendlyLabel
                upSsid.startsWith("PCSD_") || upSsid.startsWith("PCSD-") || upSsid.startsWith("MCSO_") || upSsid.startsWith("MCSO-") ->
                    return KokohoAgency.COUNTY_SHERIFF to KokohoAgency.COUNTY_SHERIFF.friendlyLabel
                upSsid.startsWith("AZDPS") ->
                    return KokohoAgency.STATE_POLICE to KokohoAgency.STATE_POLICE.friendlyLabel
            }
            if (STATE_POLICE_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.STATE_POLICE to KokohoAgency.STATE_POLICE.friendlyLabel
            }
            if (LAW_ENFORCEMENT_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.CITY_POLICE to KokohoAgency.CITY_POLICE.friendlyLabel
            }
            if (SHERIFF_SSID_REGEX.containsMatchIn(cleanSsid)) {
                return KokohoAgency.COUNTY_SHERIFF to KokohoAgency.COUNTY_SHERIFF.friendlyLabel
            }
            if (EXPLICIT_FEDERAL_SSID_REGEX.containsMatchIn(cleanSsid)) {
                val fedAg = when {
                    FED_ICE_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_ICE
                    FED_HSI_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_HSI
                    FED_CBP_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_CBP
                    FED_FPS_SSID_REGEX.containsMatchIn(upSsid) -> KokohoAgency.DHS_FPS
                    else -> KokohoAgency.FEDERAL
                }
                return fedAg to fedAg.friendlyLabel
            }
        }
        matchOui(mac, ssid)?.let { return it.agencyEnum to it.friendlyLabel }
        if (isTierBInvestigativeOuiOnly(mac)) return null
        val combined = "$cleanSsid ${vendor.orEmpty()}"
        if (combined.contains("Cradlepoint", ignoreCase = true) ||
            combined.contains("IBR900", ignoreCase = true) ||
            combined.contains("IBR1700", ignoreCase = true)
        ) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        if (combined.contains("Sierra Wireless", ignoreCase = true) ||
            combined.contains("AirLink", ignoreCase = true)
        ) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        if (combined.contains("Peplink", ignoreCase = true) && cleanSsid.isEmpty()) {
            return KokohoAgency.SUSPICIOUS to KokohoAgency.SUSPICIOUS.friendlyLabel
        }
        return null
    }

    data class LearnedMacIntel(
        val mac: String,
        val ouiPrefix: String,
        val nicU24: Long,
        val agencyId: String,
        val label: String,
        val reputationScore: Double,
        val corroboratedHits: Int,
        val totalHits: Int,
        val distinctDays: Int = 1,
        val distinctH3Res10: Int = 1,
        val associationPattern: String = "TRANSIENT",
        val capabilities: List<String> = emptyList(),
        val ssidHint: String = "",
        val updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val agencyEnum: KokohoAgency get() = KokohoAgency.fromCode(agencyId) ?: KokohoAgency.UNKNOWN
    }

    data class LearnedMacBlock(
        val ouiPrefix: String,
        val startMac: String,
        val endMac: String,
        val minNicU24: Long,
        val maxNicU24: Long,
        val agencyId: String,
        val label: String,
        val confirmedCount: Int,
        val confidenceBoost: Double
    ) {
        val agencyEnum: KokohoAgency get() = KokohoAgency.fromCode(agencyId) ?: KokohoAgency.UNKNOWN
    }

    private const val KEY_LEARNED_MACS_JSON = "learned_macs_v2"
    private const val KEY_LEARNED_BLOCKS_JSON = "learned_blocks_v2"
    private val learnedMacCache = java.util.concurrent.ConcurrentHashMap<String, LearnedMacIntel>()
    @Volatile private var learnedBlockCache: List<LearnedMacBlock> = emptyList()
    @Volatile private var learnedIntelLoaded = false

    fun parseMacOuiAndNic(rawMacOrFacet: String): Triple<String, Long, String>? {
        val cleaned = rawMacOrFacet.trim().removePrefix("hw:mac:").uppercase()
        val hex = cleaned.filter { it in '0'..'9' || it in 'A'..'F' }
        if (hex.length != 12) return null
        val oui = "${hex.substring(0, 2)}:${hex.substring(2, 4)}:${hex.substring(4, 6)}"
        val nic = hex.substring(6, 12).toLongOrNull(16) ?: return null
        val canonical = hex.chunked(2).joinToString(":")
        return Triple(oui, nic, canonical)
    }

    private fun ensureLearnedIntelLoaded(context: Context?) {
        if (learnedIntelLoaded || context == null) return
        synchronized(this) {
            if (learnedIntelLoaded) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains("learned_macs_v1") || prefs.contains("learned_blocks_v1")) {
                prefs.edit {
                    remove("learned_macs_v1")
                    remove("learned_blocks_v1")
                }
            }
            runCatching {
                val mRaw = prefs.getString(KEY_LEARNED_MACS_JSON, null)
                if (!mRaw.isNullOrBlank()) {
                    val mType = object : TypeToken<List<LearnedMacIntel>>() {}.type
                    val list: List<LearnedMacIntel> = Gson().fromJson(mRaw, mType) ?: emptyList()
                    for (m in list) {
                        val upMac = m.mac.uppercase()
                        if (upMac.startsWith("40:84:32:") ||
                            upMac.startsWith("24:79:2A:") ||
                            upMac.startsWith("AC:82:47:") ||
                            upMac.startsWith("C8:B3:73:") ||
                            upMac.startsWith("00:11:AB:") ||
                            upMac.startsWith("D8:12:65:") ||
                            upMac.startsWith("60:E3:27:") ||
                            upMac.startsWith("18:EE:86:41:88:") ||
                            isIgnoredInfrastructureOrRetail(upMac, m.ssidHint) ||
                            KARR_DEALER_BLE_ALARM_REGEX.containsMatchIn(m.label) ||
                            KARR_DEALER_BLE_ALARM_REGEX.matches(m.ssidHint)
                        ) {
                            continue
                        }
                        val fixed = when {
                            (upMac.startsWith("00:30:44:74:") || upMac.startsWith("06:30:44:74:")) &&
                                KokohoDatabaseV2.normalizeAgencyCodeV2(m.agencyId) != "COUNTY_SHERIFF" ->
                                m.copy(agencyId = "COUNTY_SHERIFF", label = "County Sheriff Fleet Router (IBR1700)")
                            upMac.startsWith("00:30:44:22:8") && m.agencyId != "FIRE" ->
                                m.copy(agencyId = "FIRE", label = "Fire")
                            else -> m.copy(agencyId = KokohoDatabaseV2.normalizeAgencyCodeV2(m.agencyId))
                        }
                        learnedMacCache[upMac] = fixed
                    }
                }
                val bRaw = prefs.getString(KEY_LEARNED_BLOCKS_JSON, null)
                if (!bRaw.isNullOrBlank()) {
                    val bType = object : TypeToken<List<LearnedMacBlock>>() {}.type
                    learnedBlockCache = Gson().fromJson(bRaw, bType) ?: emptyList()
                }
            }
            learnedIntelLoaded = true
        }
    }

    private fun persistLearnedIntel(context: Context) {
        val macs = learnedMacCache.values.sortedByDescending { it.updatedAtMs }.take(250)
        val blocks = learnedBlockCache.take(60)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_LEARNED_MACS_JSON, Gson().toJson(macs))
            putString(KEY_LEARNED_BLOCKS_JSON, Gson().toJson(blocks))
        }
    }

    private val NON_BLOCK_LEARNING_OUIs = setOf(
        "9C:05:D6", "D8:B3:70", "00:58:28", "04:F0:21", "00:40:29", "00:80:48", "24:B2:B9", "40:84:32"
    )

    fun mergeRemoteMacIntel(
        context: Context,
        macs: List<LearnedMacIntel>,
        blocks: List<LearnedMacBlock>
    ) {
        ensureLearnedIntelLoaded(context)
        var changed = false
        for (m in macs) {
            val k = normalizeMac(m.mac)
            if (k.take(8) in NON_BLOCK_LEARNING_OUIs ||
                k.startsWith("18:EE:86:41:88:") ||
                isIgnoredInfrastructureOrRetail(k, m.ssidHint)
            ) continue
            val prev = learnedMacCache[k]
            if (prev == null || m.updatedAtMs >= prev.updatedAtMs || m.corroboratedHits >= prev.corroboratedHits) {
                learnedMacCache[k] = m.copy(mac = k)
                changed = true
            }
        }
        val validBlocks = blocks.filter { it.ouiPrefix.uppercase() !in NON_BLOCK_LEARNING_OUIs && it.confirmedCount >= 2 }
        if (validBlocks.isNotEmpty() || blocks.isEmpty()) {
            learnedBlockCache = validBlocks
            changed = true
        }
        if (changed) {
            invalidateSignatureMemoCaches()
            persistLearnedIntel(context)
        }
    }

    fun recordLocalMacCorroboration(
        context: Context?,
        mac: String,
        agency: KokohoAgency,
        label: String,
        isCorroborated: Boolean,
        capabilities: List<String> = emptyList(),
        ssidHint: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureLearnedIntelLoaded(context)
        val (oui, nic, canonical) = parseMacOuiAndNic(mac) ?: return
        if (oui in NON_BLOCK_LEARNING_OUIs ||
            canonical.startsWith("18:EE:86:41:88:") ||
            isIgnoredInfrastructureOrRetail(canonical, ssidHint)
        ) return
        val prev = learnedMacCache[canonical]
        val mergedCaps = ((prev?.capabilities.orEmpty()) + capabilities).distinct()
        val delta = when {
            isCorroborated -> 0.14
            isHighValueUnitSsid(ssidHint) -> 0.08
            else -> 0.02
        }
        val nextScore = if (prev == null) {
            if (isCorroborated) 0.80 else 0.45
        } else {
            (prev.reputationScore + delta).coerceIn(0.15, 0.99)
        }
        val preferNew = prev == null || isCorroborated && (agency.priorityRank < prev.agencyEnum.priorityRank || prev.corroboratedHits == 0)
        val nextDays = if (prev == null) {
            1
        } else if ((nowMs / 86_400_000L) != (prev.updatedAtMs / 86_400_000L)) {
            prev.distinctDays + 1
        } else {
            prev.distinctDays
        }
        learnedMacCache[canonical] = LearnedMacIntel(
            mac = canonical,
            ouiPrefix = oui,
            nicU24 = nic,
            agencyId = if (preferNew) agency.id else prev!!.agencyId,
            label = if (preferNew && label.isNotBlank()) label else prev?.label.orEmpty().ifBlank { agency.friendlyLabel },
            reputationScore = nextScore,
            corroboratedHits = (prev?.corroboratedHits ?: 0) + if (isCorroborated) 1 else 0,
            totalHits = (prev?.totalHits ?: 0) + 1,
            distinctDays = nextDays,
            distinctH3Res10 = prev?.distinctH3Res10 ?: 1,
            associationPattern = prev?.associationPattern ?: "TRANSIENT",
            capabilities = mergedCaps,
            ssidHint = ssidHint.ifBlank { prev?.ssidHint.orEmpty() },
            updatedAtMs = nowMs
        )
        // Recompute local contiguous OUI blocks only when we have >= 2 distinct physical routers (`routerRadioGroupKey`)
        // with multi-day corroborated hits in the same OUI+agency (so dual-band `:08`/`:0C` on 1 router never self-forms a block!)
        val grouped = learnedMacCache.values
            .filter {
                it.ouiPrefix !in NON_BLOCK_LEARNING_OUIs &&
                    it.corroboratedHits >= 3 &&
                    it.distinctDays >= 2 &&
                    it.reputationScore >= 0.88
            }
            .groupBy { it.ouiPrefix to it.agencyId }
        val newBlocks = ArrayList<LearnedMacBlock>()
        for ((key, members) in grouped) {
            val sorted = members.sortedBy { it.nicU24 }
            val cluster = mutableListOf<LearnedMacIntel>()
            fun maybeAddCluster() {
                val distinctRouters = cluster.map { routerRadioGroupKey(it.mac) }.distinct().size
                if (distinctRouters >= 2) {
                    newBlocks.add(buildLocalBlock(key.first, key.second, cluster, distinctRouters))
                }
            }
            for (m in sorted) {
                val last = cluster.lastOrNull()
                if (last != null && m.nicU24 - last.nicU24 > 0x001000L) {
                    maybeAddCluster()
                    cluster.clear()
                }
                cluster.add(m)
            }
            maybeAddCluster()
        }
        if (newBlocks.isNotEmpty()) {
            val merged = (newBlocks + learnedBlockCache).distinctBy { "${it.ouiPrefix}|${it.startMac}|${it.endMac}" }
            learnedBlockCache = merged.sortedByDescending { it.confirmedCount }
        }
        if (context != null) persistLearnedIntel(context)
    }

    private fun buildLocalBlock(oui: String, agencyId: String, cluster: List<LearnedMacIntel>, distinctRouters: Int): LearnedMacBlock {
        val minNic = cluster.first().nicU24
        val maxNic = cluster.last().nicU24
        val mean = cluster.sumOf { it.reputationScore } / cluster.size.toDouble()
        val bonus = (distinctRouters.toDouble() / 6.0).coerceAtMost(0.18)
        return LearnedMacBlock(
            ouiPrefix = oui,
            startMac = cluster.first().mac,
            endMac = cluster.last().mac,
            minNicU24 = minNic,
            maxNicU24 = maxNic,
            agencyId = agencyId,
            label = cluster.first().label,
            confirmedCount = distinctRouters,
            confidenceBoost = (mean + bonus).coerceIn(0.40, 0.99)
        )
    }

    fun lookupMacIntel(context: Context?, mac: String): LearnedMacIntel? {
        ensureLearnedIntelLoaded(context)
        return learnedMacCache[normalizeMac(mac)]
    }

    // ---- TPMS Own-Vehicle Exclusion & Corroborated Agent Chassis Store ----

    data class OwnTpmsEntry(
        val facetKey: String,
        val soloGridCells: Set<String> = emptySet(),
        val pairedEntityIds: Set<String> = emptySet(),
        val isOwnVehicle: Boolean = false,
        val updatedAtMs: Long = 0L
    )

    data class LearnedTpmsIntel(
        val facetKey: String,
        val protocol: String,
        val sensorId: String,
        val boundEntityUuid: String,
        val agencyId: String,
        val label: String,
        val lastPsi: Int? = null,
        val distinctGridCells: Set<String> = emptySet(),
        val encounterCount: Int = 1,
        val colocatedHits: Int = 1,
        val witnessVerified: Boolean = false,
        val updatedAtMs: Long = 0L
    ) {
        val agencyEnum: KokohoAgency
            get() = KokohoAgency.fromCode(agencyId) ?: KokohoAgency.UNKNOWN
    }

    private const val KEY_OWN_TPMS_JSON = "own_tpms_v1"
    private const val KEY_LEARNED_TPMS_JSON = "learned_tpms_v1"
    private const val TPMS_ENCOUNTER_GAP_MS = 15 * 60_000L
    private const val OWN_TPMS_MIN_SOLO_CELLS = 4
    private const val OWN_TPMS_MAX_PAIRED_ENTITIES = 3
    private val ownTpmsCache = java.util.concurrent.ConcurrentHashMap<String, OwnTpmsEntry>()
    private val learnedTpmsCache = java.util.concurrent.ConcurrentHashMap<String, LearnedTpmsIntel>()
    @Volatile private var tpmsIntelLoaded = false

    private val NON_ALNUM_UPPER_REGEX = Regex("[^A-Z0-9]+")

    private val CANONICAL_KIT_SUBKINDS = setOf("printer", "bwc", "radio", "mdt", "acc", "tpms")

    fun canonicalTpmsFacetKey(raw: String): String? {
        var cur = raw.trim()
        if (cur.isEmpty()) return null
        var matchedTpms = false
        while (true) {
            when {
                cur.startsWith("hw:kit:tpms:", ignoreCase = true) -> {
                    cur = cur.substring(12).trim()
                    matchedTpms = true
                }
                cur.startsWith("tpms:", ignoreCase = true) -> {
                    cur = cur.substring(5).trim()
                    matchedTpms = true
                }
                matchedTpms && cur.startsWith("hw:kit:", ignoreCase = true) -> {
                    cur = cur.substring(7).trim()
                }
                else -> break
            }
        }
        if (!matchedTpms) return null
        val parts = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val proto = parts[0].uppercase(java.util.Locale.US).replace(NON_ALNUM_UPPER_REGEX, "_")
        val id = parts[1].uppercase(java.util.Locale.US).filter { it.isLetterOrDigit() }
        if (proto.isEmpty() || id.length < 4) return null
        return "hw:kit:tpms:$proto:$id"
    }

    /**
     * Idempotent canonical facet key normalization (`CONTRACT.md` Section 1):
     * - Kit facets: `hw:kit:<subkind>:<ID>` with `<subkind>` lowercase in `{printer, bwc, radio, mdt, acc, tpms}` and `<ID>` uppercase.
     * - Strips doubled prefixes like `hw:kit:printer:PRINTER:78:B8:...` -> `hw:kit:printer:78:B8:...`
     *   and `tpms:HW:KIT:TPMS:TOYOTA:DA039DF8` -> `hw:kit:tpms:TOYOTA:DA039DF8`.
     */
    fun canonicalFacetKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        canonicalTpmsFacetKey(trimmed)?.let { return it }
        if (trimmed.startsWith("hw:kit:", ignoreCase = true)) {
            var rest = trimmed.substring(7).trim()
            val subRaw = rest.substringBefore(':').trim()
            val subLower = subRaw.lowercase(java.util.Locale.US)
            if (subLower == "tpms") {
                canonicalTpmsFacetKey("hw:kit:$rest")?.let { return it }
            }
            if (subLower in CANONICAL_KIT_SUBKINDS && rest.contains(':')) {
                var idPart = rest.substringAfter(':').trim()
                while (true) {
                    val lowerId = idPart.lowercase(java.util.Locale.US)
                    when {
                        lowerId.startsWith("hw:kit:$subLower:") -> idPart = idPart.substring(7 + subLower.length + 1).trim()
                        lowerId.startsWith("hw:kit:") -> idPart = idPart.substring(7).trim()
                        lowerId.startsWith("$subLower:") -> idPart = idPart.substring(subLower.length + 1).trim()
                        else -> break
                    }
                }
                if (idPart.isEmpty()) return "hw:kit:$subLower"
                val maybeMac = normalizeMac(idPart)
                val cleanId = if (maybeMac.length == 17 && maybeMac.count { it == ':' } == 5 &&
                    maybeMac.all { it == ':' || it in '0'..'9' || it in 'A'..'F' }
                ) {
                    maybeMac
                } else {
                    idPart.uppercase(java.util.Locale.US)
                }
                return "hw:kit:$subLower:$cleanId"
            }
            return trimmed
        }
        if (trimmed.startsWith("hw:mac:", ignoreCase = true)) {
            var rest = trimmed.substring(7).trim()
            while (rest.startsWith("hw:mac:", ignoreCase = true)) {
                rest = rest.substring(7).trim()
            }
            val mac = normalizeMac(rest)
            return if (mac.isNotEmpty()) "hw:mac:$mac" else trimmed
        }
        if (trimmed.startsWith("uas:mac:", ignoreCase = true)) {
            val mac = normalizeMac(trimmed.substring(8).trim())
            return if (mac.isNotEmpty()) "uas:mac:$mac" else trimmed
        }
        if (trimmed.startsWith("witness:", ignoreCase = true)) {
            return canonicalWitnessFacetKey(trimmed)
        }
        if (trimmed.startsWith("adsb:icao:", ignoreCase = true)) {
            val hex = trimmed.substring(10).trim().removePrefix("~").uppercase(java.util.Locale.US)
            return if (hex.isNotEmpty()) "adsb:icao:$hex" else trimmed
        }
        if (trimmed.startsWith("plate:", ignoreCase = true)) {
            return "plate:${trimmed.substring(6).trim().uppercase(java.util.Locale.US)}"
        }
        return trimmed
    }

    private fun ensureTpmsIntelLoaded(context: Context?) {
        if (tpmsIntelLoaded || context == null) return
        synchronized(this) {
            if (tpmsIntelLoaded) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            runCatching {
                prefs.getString(KEY_OWN_TPMS_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                    val t = object : TypeToken<List<OwnTpmsEntry>>() {}.type
                    val list: List<OwnTpmsEntry> = Gson().fromJson(raw, t) ?: emptyList()
                    for (e in list) {
                        canonicalTpmsFacetKey(e.facetKey)?.let { k -> ownTpmsCache[k] = e.copy(facetKey = k) }
                    }
                }
                prefs.getString(KEY_LEARNED_TPMS_JSON, null)?.takeIf { it.isNotBlank() }?.let { raw ->
                    val t = object : TypeToken<List<LearnedTpmsIntel>>() {}.type
                    val list: List<LearnedTpmsIntel> = Gson().fromJson(raw, t) ?: emptyList()
                    for (m in list) {
                        val k = canonicalTpmsFacetKey(m.facetKey) ?: continue
                        if (ownTpmsCache[k]?.isOwnVehicle == true) continue
                        learnedTpmsCache[k] = m.copy(facetKey = k)
                    }
                }
            }
            tpmsIntelLoaded = true
        }
    }

    private fun persistTpmsIntel(context: Context?) {
        if (context == null) return
        val appCtx = context.applicationContext ?: context
        if (isSynchronousTestEnv()) {
            val ownList = ownTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(120)
            val learnedList = learnedTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(250)
            appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putString(KEY_OWN_TPMS_JSON, Gson().toJson(ownList))
                putString(KEY_LEARNED_TPMS_JSON, Gson().toJson(learnedList))
            }
            return
        }
        if (tpmsPersistPending.compareAndSet(false, true)) {
            prefsIoExecutor.execute {
                try {
                    val ownList = ownTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(120)
                    val learnedList = learnedTpmsCache.values.sortedByDescending { it.updatedAtMs }.take(250)
                    appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                        putString(KEY_OWN_TPMS_JSON, Gson().toJson(ownList))
                        putString(KEY_LEARNED_TPMS_JSON, Gson().toJson(learnedList))
                    }
                } finally {
                    tpmsPersistPending.set(false)
                }
            }
        }
    }

    fun clearTpmsStateForTest(context: Context?) {
        ownTpmsCache.clear()
        learnedTpmsCache.clear()
        tpmsIntelLoaded = false
        context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit {
            remove(KEY_OWN_TPMS_JSON)
            remove(KEY_LEARNED_TPMS_JSON)
        }
    }

    private fun tpmsGridCell500m(lat: Double, lon: Double): String =
        "${(lat * 200.0).roundToInt()},${(lon * 200.0).roundToInt()}"

    private fun tpmsGridCell400m(lat: Double, lon: Double): String =
        "${(lat * 250.0).roundToInt()},${(lon * 250.0).roundToInt()}"

    fun isOwnOrAmbientTpms(context: Context?, rawFacetKey: String): Boolean {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return false
        val own = ownTpmsCache[k] ?: return false
        return own.isOwnVehicle ||
            own.soloGridCells.size >= OWN_TPMS_MIN_SOLO_CELLS ||
            own.pairedEntityIds.size > OWN_TPMS_MAX_PAIRED_ENTITIES
    }

    /** Alias for own-vehicle TPMS exclusion (`own_tpms_v1`). */
    fun isOwnVehicleTpms(context: Context?, rawFacetKey: String): Boolean =
        isOwnOrAmbientTpms(context, rawFacetKey)

    fun markOwnVehicleTpms(
        context: Context?,
        rawFacetKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return
        val prev = ownTpmsCache[k]
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = prev?.soloGridCells.orEmpty(),
            pairedEntityIds = prev?.pairedEntityIds.orEmpty(),
            isOwnVehicle = true,
            updatedAtMs = nowMs
        )
        learnedTpmsCache.remove(k)
        confirmedEvidenceFacets.remove(k)
        persistTpmsIntel(context)
    }

    /**
     * Tracks background TPMS observations so the observer's own vehicle wheels (heard across >= 4 distinct ~500m grid
     * cells when no nearby agent is present) are permanently excluded from agent attribution and Hub sharing.
     */
    fun observeTpmsAmbient(
        context: Context?,
        rawFacetKey: String,
        lat: Double?,
        lon: Double?,
        hasNearbyAgent: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return
        if (hasNearbyAgent || lat == null || lon == null) return
        val cell = tpmsGridCell500m(lat, lon)
        val prev = ownTpmsCache[k]
        val nextCells = ((prev?.soloGridCells.orEmpty()) + cell)
        if (prev != null && nextCells.size == prev.soloGridCells.size && prev.isOwnVehicle) return
        val becameOwn = prev?.isOwnVehicle == true ||
            nextCells.size >= OWN_TPMS_MIN_SOLO_CELLS ||
            (prev?.pairedEntityIds?.size ?: 0) > OWN_TPMS_MAX_PAIRED_ENTITIES
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = nextCells,
            pairedEntityIds = prev?.pairedEntityIds.orEmpty(),
            isOwnVehicle = becameOwn,
            updatedAtMs = nowMs
        )
        if (becameOwn) {
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
        }
        persistTpmsIntel(context)
    }

    fun recordTpmsAgentCorroboration(
        context: Context?,
        reading: org.tucsoncommunity.kokoho.sdr.Tpms.Reading,
        entityUuid: String,
        agency: KokohoAgency,
        label: String,
        lat: Double?,
        lon: Double?,
        witnessVerified: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): LearnedTpmsIntel? {
        ensureTpmsIntelLoaded(context)
        val k = reading.canonicalFacetKey
        if (isOwnOrAmbientTpms(context, k)) return null
        val normEntity = normalizeEntityId(entityUuid)

        val prevOwn = ownTpmsCache[k]
        val nextPaired = (prevOwn?.pairedEntityIds.orEmpty()) + normEntity
        if (nextPaired.size > OWN_TPMS_MAX_PAIRED_ENTITIES) {
            ownTpmsCache[k] = OwnTpmsEntry(
                facetKey = k,
                soloGridCells = prevOwn?.soloGridCells.orEmpty(),
                pairedEntityIds = nextPaired,
                isOwnVehicle = true,
                updatedAtMs = nowMs
            )
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
            persistTpmsIntel(context)
            return null
        }
        ownTpmsCache[k] = OwnTpmsEntry(
            facetKey = k,
            soloGridCells = prevOwn?.soloGridCells.orEmpty(),
            pairedEntityIds = nextPaired,
            isOwnVehicle = false,
            updatedAtMs = nowMs
        )

        val prev = learnedTpmsCache[k]
        val cell400 = if (lat != null && lon != null) setOf(tpmsGridCell400m(lat, lon)) else emptySet()
        val sameEntity = prev == null || prev.boundEntityUuid == normEntity || witnessVerified
        val nextCells = if (sameEntity) (prev?.distinctGridCells.orEmpty()) + cell400 else cell400
        val nextEncounters = when {
            prev == null -> 1
            !sameEntity -> 1
            nowMs - prev.updatedAtMs >= TPMS_ENCOUNTER_GAP_MS -> prev.encounterCount + 1
            else -> prev.encounterCount
        }
        val psiInt = reading.psi?.roundToInt() ?: prev?.lastPsi
        val updated = LearnedTpmsIntel(
            facetKey = k,
            protocol = reading.protocol,
            sensorId = reading.id.uppercase(java.util.Locale.US),
            boundEntityUuid = if (sameEntity) (prev?.boundEntityUuid ?: normEntity) else normEntity,
            agencyId = if (witnessVerified || prev == null) agency.id else prev.agencyId,
            label = label.ifBlank { prev?.label.orEmpty().ifBlank { agency.friendlyLabel } },
            lastPsi = psiInt,
            distinctGridCells = nextCells,
            encounterCount = nextEncounters,
            colocatedHits = (prev?.colocatedHits ?: 0) + 1,
            witnessVerified = witnessVerified || prev?.witnessVerified == true || (k in confirmedEvidenceFacets),
            updatedAtMs = nowMs
        )
        learnedTpmsCache[k] = updated
        if (witnessVerified) {
            confirmedEvidenceFacets.add(k)
        }
        persistTpmsIntel(context)
        return updated
    }

    fun isTpmsVerifiedAgentChassis(context: Context?, intel: LearnedTpmsIntel): Boolean {
        if (isOwnOrAmbientTpms(context, intel.facetKey)) return false
        return intel.witnessVerified ||
            intel.encounterCount >= 2 ||
            intel.distinctGridCells.size >= 2 ||
            (intel.facetKey in confirmedEvidenceFacets)
    }

    fun lookupVerifiedAgentTpms(context: Context?, rawFacetKey: String): LearnedTpmsIntel? {
        ensureTpmsIntelLoaded(context)
        val k = canonicalTpmsFacetKey(rawFacetKey) ?: return null
        if (isOwnOrAmbientTpms(context, k)) return null
        val intel = learnedTpmsCache[k] ?: return null
        return intel.takeIf { isTpmsVerifiedAgentChassis(context, it) }
    }

    fun hasVerifiedAgentTpms(context: Context?): Boolean {
        ensureTpmsIntelLoaded(context)
        return learnedTpmsCache.values.any { isTpmsVerifiedAgentChassis(context, it) }
    }

    private val NOV18_POISONED_WITNESS_TPMS_KEYS = setOf(
        "hw:kit:tpms:HYUNDAI:5140D671",
        "hw:kit:tpms:CITROEN:986082C7",
        "hw:kit:tpms:CITROEN:9857C26B",
        "hw:kit:tpms:FORD:3558DFB9",
        "hw:kit:tpms:FORD:122E210D"
    )

    /**
     * Purges poisoned `witnessVerified = true` clamps from `learned_tpms_v1` (such as Nov 18 report `961018ee`'s
     * ambient intersection TPMS captures) and strips any TPMS keys from `confirmedEvidenceFacets`, while preserving
     * all own-vehicle TPMS exclusions (`own_tpms_v1`), auth/trust state, locale, and witness reports/photos.
     */
    fun purgePoisonedWitnessTpmsClamps(context: Context): Int {
        ensureLoaded(context)
        ensureTpmsIntelLoaded(context)
        if (android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) != true) {
            val leakedGranadaTestWitnessPrefixes = setOf(
                "473bc4d8-", "a9c7c4da-", "5a4cf911-", "11fa4b43-",
                "b9c1044c-", "8733522c-", "740b9310-", "74134c11-", "0734754d-",
                "9d35f790-", "0e1f92c8-", "eb4356b1-", "967622eb-",
                "d2bd587e-", "7ac9c194-", "0b6ce580-", "7eb3fe99-", "d9f208c9-"
            )
            fun isLeakedTestWitnessId(raw: String?): Boolean {
                if (raw.isNullOrBlank()) return false
                val low = normalizeEntityId(raw).lowercase(java.util.Locale.US)
                return low.startsWith("pend-point-") ||
                    low.startsWith("fresh-report-uuid-") ||
                    low.endsWith("1111-4222-8333-444455556666") ||
                    low.endsWith("aaaa-4bbb-8ccc-111122223333") ||
                    leakedGranadaTestWitnessPrefixes.any { low.startsWith(it) }
            }
            val badWitnessKeys = witnessCache.entries
                .filter { (k, v) ->
                    isLeakedTestWitnessId(k) || isLeakedTestWitnessId(v.targetKey) || isLeakedTestWitnessId(v.entityUuid)
                }
                .map { it.key }
            if (badWitnessKeys.isNotEmpty()) {
                for (bk in badWitnessKeys) witnessCache.remove(bk)
                persistWitnessCache(context)
            }
        }
        var purged = 0
        val tpmsConfirmedToRemove = confirmedEvidenceFacets.filter {
            it.startsWith("hw:kit:tpms:", ignoreCase = true) || it.startsWith("tpms:", ignoreCase = true)
        }
        if (tpmsConfirmedToRemove.isNotEmpty()) {
            confirmedEvidenceFacets.removeAll(tpmsConfirmedToRemove.toSet())
            persistConfirmedEvidence(context)
        }
        val toPurge = learnedTpmsCache.entries
            .filter { (k, intel) ->
                intel.witnessVerified ||
                    k in NOV18_POISONED_WITNESS_TPMS_KEYS ||
                    intel.boundEntityUuid.startsWith("961018ee", ignoreCase = true)
            }
            .map { it.key }
        for (k in toPurge) {
            if (learnedTpmsCache.remove(k) != null) {
                purged++
            }
        }
        if (purged > 0 || tpmsConfirmedToRemove.isNotEmpty()) {
            persistTpmsIntel(context)
        }
        return purged
    }

    private fun promoteWitnessTpmsForReport(
        context: Context,
        entityId: String,
        agency: KokohoAgency,
        report: WitnessReportRecord
    ) {
        ensureTpmsIntelLoaded(context)
        // De-clamped: NEVER stamp witnessVerified = true or confirmedEvidenceFacets on ambient nearby TPMS sensors!
        // Record soft co-observation weight only; require genuine multi-encounter / co-moving correlation to graduate.
        var changed = false
        for ((k, existing) in learnedTpmsCache) {
            if (existing.boundEntityUuid == entityId && !isOwnOrAmbientTpms(context, k)) {
                learnedTpmsCache[k] = existing.copy(
                    agencyId = agency.id,
                    witnessVerified = false,
                    updatedAtMs = report.updatedAtMs
                )
                changed = true
            }
        }
        val rLat = report.lat
        val rLon = report.lon
        for (entry in org.tucsoncommunity.kokoho.sdr.TpmsLog.current(report.updatedAtMs)) {
            if (report.updatedAtMs - entry.lastSeen > 45_000L) continue
            if (isOwnOrAmbientTpms(context, entry.facetKey)) continue
            val obsLat = entry.lastLat ?: entry.firstLat
            val obsLon = entry.lastLon ?: entry.firstLon
            val closeEnough = if (rLat != null && rLon != null && obsLat != null && obsLon != null) {
                KokohoPostureEngine.haversineMeters(rLat, rLon, obsLat, obsLon) <= 100.0
            } else {
                true
            }
            if (!closeEnough) continue
            recordTpmsAgentCorroboration(
                context = context,
                reading = entry.reading,
                entityUuid = entityId,
                agency = agency,
                label = agency.friendlyLabel,
                lat = rLat ?: obsLat,
                lon = rLon ?: obsLon,
                witnessVerified = false,
                nowMs = report.updatedAtMs
            )
            changed = true
        }
        if (changed) persistTpmsIntel(context)
    }

    private fun revokeTpmsForEntity(context: Context, normKey: String, normUuid: String?) {
        ensureTpmsIntelLoaded(context)
        val targets = setOfNotNull(normKey, normUuid)
        val toRemove = learnedTpmsCache.values
            .filter { it.boundEntityUuid in targets }
            .map { it.facetKey }
        for (k in toRemove) {
            learnedTpmsCache.remove(k)
            confirmedEvidenceFacets.remove(k)
        }
        if (toRemove.isNotEmpty()) persistTpmsIntel(context)
    }

    fun lookupAssignedMacBlock(context: Context?, mac: String): LearnedMacBlock? {
        ensureLearnedIntelLoaded(context)
        val (oui, nic, _) = parseMacOuiAndNic(mac) ?: return null
        return learnedBlockCache.firstOrNull {
            it.ouiPrefix == oui && nic >= (it.minNicU24 - 0x40L).coerceAtLeast(0L) && nic <= it.maxNicU24 + 0x40L
        }
    }

    fun isStaticBaselineRouter(context: Context?, mac: String, lat: Double? = null, lon: Double? = null): Boolean {
        if (org.tucsoncommunity.kokoho.detect.FixedRouter.isFamiliarAt(mac, lat, lon)) return true
        val lm = lookupMacIntel(context, mac) ?: return false
        return lm.associationPattern == "STATIC_LOCALE" && lm.corroboratedHits == 0
    }

    /**
     * Excludes "Axon Networks Inc." (`00:58:28`, `00:C0:D4`, `84:70:03`), a consumer fiber-ISP Wi-Fi 7 home router ODM
     * (Quantum Fiber / CenturyLink residential gateways), which is unrelated to Axon Enterprise (`00:25:DF`).
     */
    fun isAxonNetworksConsumerRouter(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        val norm = normalizeMac(mac)
        if (norm.startsWith("00:58:28") || norm.startsWith("00:C0:D4") || norm.startsWith("84:70:03")) return true
        if ((vendor ?: "").contains("Axon Networks", ignoreCase = true)) return true
        if ((nameOrSsid ?: "").contains("Axon Networks", ignoreCase = true)) return true
        return false
    }

    private val PATROL_MDT_OUIs = setOf("4C:36:4E", "B8:20:8E", "BC:3E:0B", "8C:1F:64:DF:0")
    private val PATROL_MDT_REGEX = Regex("(?i)\\b(TOUGHBOOK|PANASONIC\\s+CONNECT|GETAC|CYBERKAR)\\b")

    fun isPatrolMdtDevice(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        val norm = normalizeMac(mac)
        if (PATROL_MDT_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return PATROL_MDT_REGEX.containsMatchIn(combined)
    }

    private val COMPANION_KIT_REGEX = Regex(
        "(?i)(?:\\b(BWCDEVICE|AXON(?!\\s+NETWORKS)|TASER|VIEVU|WATCHGUARD|BODYWORN|DIGITAL\\s*ALLY|ZEPCAM|ARBITRATOR|MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P|ZEBRA|POCKETJET|PJ-?7|PJ-?8|RJ-?4|WHELEN|CENCOM|HAVIS|GAMBER|TOUGHBOOK)\\b|ZQ[35][0-9]{2}|PJ7[0-9]{2}|PJ8[0-9]{2}|\\bDFN[0-9A-Z]{5,}\\b)"
    )

    private val AXON_OR_APX_ACCESSORY_REGEX = Regex(
        "(?i)\\b(BWCDEVICE|AXON(?!\\s+NETWORKS)|TASER|VIEVU|WATCHGUARD|BODYWORN|DIGITAL\\s*ALLY|ZEPCAM|ARBITRATOR|BODY_?CAM|BODYCAM|MOTOROLA\\s+SOLUTIONS|APX|XL-?200P|XL-?185P|WHELEN|CENCOM|HAVIS|GAMBER|TOUGHBOOK)\\b"
    )

    /** Raw Bluetooth SIG Company IDs & 16-bit Service UUIDs for Axon/TASER, Motorola Solutions APX, and Zebra kits. */
    private const val BLE_COMPANY_TASER_AXON = 0x034D
    private const val BLE_COMPANY_MOTOROLA_SOLUTIONS = 0x04EC
    private const val BLE_COMPANY_ZEBRA = 0x01F1
    private val BLE_AXON_SERVICE_UUID16 = setOf(0xFC81, 0xFE6B, 0xFE6C)
    private val BLE_MOTOROLA_SERVICE_UUID16 = setOf(0xFD8E, 0xFE04)
    private val BLE_ZEBRA_SERVICE_UUID16 = setOf(0xFD66, 0xFE79)
    private const val BLE_ZEBRA_TI_ZQ_UUID16 = 0x544B

    private val CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX = Regex(
        "(?i)^\\s*(?:IDW\\d+[A-Z]?|ID20\\d+[A-Z]?|VERYFIT.*|FITBIT.*|GARMIN.*|AMAZFIT.*|MI\\s*BAND.*|XIAOMI.*|REDMI.*|GALAXY\\s*WATCH.*|APPLE\\s*WATCH.*|AIRPODS.*|HBAND.*|DA\\s*FIT.*|ORAIMO.*|SOUNDCORE.*|JBL\\b.*|BOSE\\b.*|WHOOP.*|OURA.*|TILE\\b.*|CHIPOLO.*)\\s*$"
    )
    private val RETAIL_STORE_DEVICE_NAME_REGEX = Regex("(?i)^\\s*STORE[0-9A-Z_\\-\\s]*$")
    private val DESKTOP_OR_RETAIL_ZEBRA_REGEX = Regex(
        "(?i)\\b(?:ZD[246]\\d{2}[A-Z]?|GK4[12]0[A-Z]?|GX4[23]0[A-Z]?|GT800|ZT[2456]\\d{2}[A-Z]?|LP\\s*28[24]4|TLP\\s*28[24]4|GC420[A-Z]?)\\b"
    )
    private val PLAUSIBLE_TACTICAL_BLE_NAME_REGEX = Regex(
        "(?i)(?:AXON|TASER|BWC|X8[0-9A-Z]|SIGNAL|BODY|VIEVU|WATCHGUARD|MOTOROLA|APX|MOTO|ZEBRA|ZQ\\d|QLN|PJ-?[78]|RJ-?4|DIRECT-|DFN[0-9A-Z]{5,})"
    )

    /** True when the MAC is a BLE Random Static address (`(firstByte & 0xC0) == 0xC0`, e.g. `FC:81:DF:...`). */
    fun isRandomStaticBleMac(mac: String): Boolean {
        val clean = normalizeMac(mac)
        val firstOctet = clean.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstOctet and 0xC0) == 0xC0
    }

    /** True when the device name/vendor identifies a stationary desktop/retail Zebra label printer (e.g. ZD421). */
    fun isDesktopOrRetailZebraPrinter(nameOrSsid: String?, vendor: String? = null): Boolean {
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}".trim()
        return combined.isNotEmpty() && DESKTOP_OR_RETAIL_ZEBRA_REGEX.containsMatchIn(combined)
    }

    fun isRetailStoreBleOrWifiName(nameOrSsid: String?): Boolean {
        val clean = nameOrSsid?.trim().orEmpty()
        return clean.isNotEmpty() && (
            clean.startsWith("STORE", ignoreCase = true) ||
                RETAIL_STORE_DEVICE_NAME_REGEX.matches(clean) ||
                DESKTOP_OR_RETAIL_ZEBRA_REGEX.containsMatchIn(clean)
            )
    }

    /**
     * Suppresses retail Zebra inventory clusters (`STORE*` names or `>= 2` stationary/unpaired `88:BC:AC` devices
     * when no patrol fleet router is co-located) while preserving `DFN*` / `0xFE79` patrol citation printers.
     */
    fun isRetailZebraClusterMember(
        mac: String,
        nameOrSsid: String?,
        localDevices: Collection<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        hasColocatedFleetRouter: Boolean = false
    ): Boolean {
        if (isRetailStoreBleOrWifiName(nameOrSsid)) return true
        val norm = normalizeMac(mac)
        if (!norm.startsWith("88:BC:AC")) return false
        val cleanName = nameOrSsid?.trim().orEmpty()
        if (cleanName.startsWith("DFN", ignoreCase = true)) return false
        if (hasColocatedFleetRouter) return false
        val distinct88BcAc = localDevices
            .map { normalizeMac(it.mac) }
            .distinct()
            .count { it.startsWith("88:BC:AC") }
        return distinct88BcAc >= 2
    }

    enum class BleTacticalKind(val capabilityLabel: String, val facetPrefix: String, val defaultSummary: String) {
        AXON_BODYCAM("Bodycam", "hw:kit:bwc", "Axon Bodycam"),
        MOTOROLA_RADIO("Portable Radio", "hw:kit:radio", "Motorola APX Radio"),
        ZEBRA_PRINTER("Citation Printer", "hw:kit:printer", "Citation Printer")
    }

    fun classifyBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): BleTacticalKind? {
        if (advert == null || !advert.isBle) return null
        val cleanName = advert.name?.trim().orEmpty()
        if (isRetailStoreBleOrWifiName(cleanName) || isDesktopOrRetailZebraPrinter(cleanName, null)) return null
        if (cleanName.isNotEmpty() && (CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX.matches(cleanName) || KARR_DEALER_BLE_ALARM_REGEX.matches(cleanName))) {
            return null
        }
        val shorts = (advert.serviceUuids + advert.serviceData.keys)
            .mapNotNull { org.tucsoncommunity.kokoho.detect.Advert.shortOf(it) }
        val hasAxonUuid = shorts.any { it in BLE_AXON_SERVICE_UUID16 }
        val hasMotoUuid = shorts.any { it in BLE_MOTOROLA_SERVICE_UUID16 }
        val hasZebraUuid = shorts.any { it in BLE_ZEBRA_SERVICE_UUID16 } ||
            (normalizeMac(advert.mac).startsWith("F4:60:77:") && shorts.any { it == BLE_ZEBRA_TI_ZQ_UUID16 })

        val isRandomStaticBle = isRandomStaticBleMac(advert.mac)
        // Guard against cheap consumer wearables (e.g. IDO "IDW26") using BLE random addresses that stuff
        // unregistered model/version bytes into 0xFF Manufacturer Data without matching tactical naming or SIG Service UUIDs.
        val allowMfgOnly = !advert.randomBle || cleanName.isEmpty() || PLAUSIBLE_TACTICAL_BLE_NAME_REGEX.containsMatchIn(cleanName)

        if (hasAxonUuid || (allowMfgOnly && BLE_COMPANY_TASER_AXON in advert.manufacturerData.keys)) {
            return BleTacticalKind.AXON_BODYCAM
        }
        // Never classify random static BLE addresses ((firstByte & 0xC0) == 0xC0, e.g. FC:81:DF:4F:D7:CF) as hw:kit:radio:*
        if (!isRandomStaticBle && (hasMotoUuid || (!advert.randomBle && BLE_COMPANY_MOTOROLA_SOLUTIONS in advert.manufacturerData.keys))) {
            return BleTacticalKind.MOTOROLA_RADIO
        }
        if (hasZebraUuid || (allowMfgOnly && BLE_COMPANY_ZEBRA in advert.manufacturerData.keys)) {
            return BleTacticalKind.ZEBRA_PRINTER
        }
        if (cleanName.startsWith("DFN", ignoreCase = true) && cleanName.length >= 8) {
            return BleTacticalKind.ZEBRA_PRINTER
        }
        return null
    }

    fun matchesBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): Boolean =
        classifyBleTacticalPayload(advert) != null

    private val ZEBRA_PRINTER_REGEX = Regex(
        "(?i)(?:\\b(ZEBRA|POCKETJET|PJ-?7|PJ-?8|RJ-?4)\\b|ZQ[35][0-9]{2}|PJ7[0-9]{2}|PJ8[0-9]{2}|\\bDFN[0-9A-Z]{5,}\\b)"
    )

    /**
     * Curated IEEE MA-L / MA-M / MA-S prefixes for Zebra Technologies (ZQ300/ZQ500/QLn) and
     * Brother Mobile Solutions (PocketJet PJ-7/PJ-8 / RuggedJet RJ-4) mobile citation printers.
     */
    private val CITATION_PRINTER_OUIs = setOf(
        // Zebra Technologies (17 IEEE blocks)
        "00:05:12", "00:07:4D", "00:15:70", "00:23:68", "00:A0:F8", "40:83:DE",
        "48:8E:B7", "60:95:32", "74:93:A4", "78:B8:D6", "84:24:8D", "88:BC:AC",
        "90:75:DE", "94:FB:29", "C4:7D:CC", "C8:1C:FE", "FC:59:7A",
        // Brother Mobile Solutions (7 IEEE blocks)
        "00:1B:A9", "00:80:77", "30:05:5C", "3C:2A:F4", "94:DD:F8", "B0:7C:8E", "B4:22:00"
    )

    /**
     * Curated IEEE MA-L / MA-M / MA-S and field-attributed OUI prefixes for agency-agnostic
     * officer/vehicle accessories (from `all-cameras-are-beacons`, `SignalSweep`, `flock-you`,
     * `oui-spy`, `wardrive-go`, `Fieldwatch`, and IEEE registries):
     *  - Body-Worn & In-Car Video: Axon (`00:25:DF`), field-attributed Axon `BWCDEVICE` block (`D8:1F:65`),
     *    Vievu/Axon (`FC:01:9E`), WatchGuard/Motorola V300/V700 (`00:1D:96`), Digital Ally (`00:23:BD`),
     *    Utility `BodyWorn` (`00:09:BC`, `00:16:ED`), Zepcam (`48:46:8D`), i-PRO/Arbitrator (`D4:2D:C5`),
     *    Pro-Vision (`9C:83:BF`), IPT VisionHawk (`00:1C:3F`), ICOP (`00:1B:BE`), L-3 Mobile-Vision (`00:50:C2:6D:C`, `00:50:C2:A4:B`, `38:73:EA:0`)
     *  - P25 / LMR Tactical Radios: Motorola Solutions APX (`00:1F:92`, `4C:CC:34`, `00:18:85`, `00:04:7D`, `10:74:6F`, `B8:E2:8C`, `9C:86:2B`),
     *    L3Harris XG/XL (`00:00:C3`, `00:02:68`, `00:06:EC`, `00:17:F3`), E.F. Johnson (`00:08:B8`),
     *    Codan/Daniels (`00:14:91`), Thales (`00:26:B3`, `00:50:C2:8A:D`), Tait (`00:0D:CA`, `8C:1F:64:A7:8`)
     *  - Upfit Consoles, Siren Telemetry & Toughbooks: Havis (`00:1F:9C`, `70:B3:D5:98:3`),
     *    Gamber-Johnson (`00:50:C2:84:F`, `00:50:C2:A7:2`, `00:50:C2:D9:C`, `68:DA:73:B`, `70:B3:D5:17:8`, `70:B3:D5:DB:C`, `70:B3:D5:E3:4`, `8C:1F:64:04:C`, `8C:1F:64:42:B`, `8C:1F:64:CB:5`),
     *    Federal Signal (`08:3C:03:0`), Patrol Products (`38:43:69`), Panasonic Toughbook (`4C:36:4E`, `B8:20:8E`, `BC:3E:0B`)
     */
    private val AGENCY_AGNOSTIC_ACCESSORY_OUIs = setOf(
        // Bodycams & In-Car Video
        "00:25:DF", "D8:1F:65", "D8:96:E0", "FC:01:9E", "00:1D:96", "00:23:BD",
        "00:09:BC", "00:16:ED", "48:46:8D", "D4:2D:C5", "9C:83:BF", "00:1C:3F",
        "00:1B:BE", "00:50:C2:6D:C", "00:50:C2:A4:B", "38:73:EA:0",
        // Motorola, L3Harris, EFJohnson, Codan, Thales, Tait P25 Radios
        "00:1F:92", "4C:CC:34", "00:18:85", "00:04:7D", "10:74:6F", "B8:E2:8C", "9C:86:2B",
        "00:00:C3", "00:02:68", "00:06:EC", "00:17:F3", "00:08:B8", "00:14:91",
        "00:26:B3", "00:50:C2:8A:D", "00:0D:CA", "8C:1F:64:A7:8",
        // Vehicle Upfit Consoles, Siren Telemetry & Toughbooks
        "00:1F:9C", "70:B3:D5:98:3", "00:50:C2:84:F", "00:50:C2:A7:2", "00:50:C2:D9:C",
        "68:DA:73:B", "70:B3:D5:17:8", "70:B3:D5:DB:C", "70:B3:D5:E3:4", "8C:1F:64:04:C",
        "8C:1F:64:42:B", "8C:1F:64:CB:5", "08:3C:03:0", "38:43:69",
        "4C:36:4E", "B8:20:8E", "BC:3E:0B"
    )

    fun isZebraCitationPrinter(mac: String, nameOrSsid: String?, vendor: String?): Boolean {
        if (isDesktopOrRetailZebraPrinter(nameOrSsid, vendor)) return false
        val norm = normalizeMac(mac)
        if (CITATION_PRINTER_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return ZEBRA_PRINTER_REGEX.containsMatchIn(combined)
    }

    /**
     * Returns true when a companion accessory is an agency-agnostic officer/vehicle accessory
     * (Axon Body 3/4 camera `00:25:DF`, field-attributed Axon `BWCDEVICE` `D8:1F:65`, Vievu `FC:01:9E`,
     * WatchGuard `00:1D:96`, Digital Ally `00:23:BD`, Utility `BodyWorn` `00:09:BC`/`00:16:ED`,
     * Motorola APX `00:1F:92`/`4C:CC:34`/`00:18:85`/`00:04:7D`, L3Harris XG/XL `00:00:C3`/`00:17:F3`,
     * Havis/Gamber-Johnson vehicle docks, Federal Signal/Whelen siren telemetry, or Panasonic Toughbook).
     * These are deployed across CBP, ICE, HSI, USMS, Police, and Sheriff and must NEVER be
     * conflated as PD (`POLICE`) by default; instead they bias toward the colocated primary agency presence.
     */
    fun isAxonOrAgencyAgnosticAccessory(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        val bleKind = classifyBleTacticalPayload(advert)
        if (bleKind == BleTacticalKind.AXON_BODYCAM || bleKind == BleTacticalKind.MOTOROLA_RADIO) return true
        val norm = normalizeMac(mac)
        if (AGENCY_AGNOSTIC_ACCESSORY_OUIs.any { norm.startsWith(it) }) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return AXON_OR_APX_ACCESSORY_REGEX.containsMatchIn(combined)
    }

    private val EXPLICIT_AXON_BWC_SSID_REGEX = Regex("(?i)(?:AXON(?!\\s+NETWORKS)|BWC|TASER)")

    /**
     * Suppresses hidden-SSID Wi-Fi APs on `00:25:DF` (e.g. `00:25:DF:70:E8:E5` / `E6:97` 5 GHz Wi-Fi 6 infrastructure)
     * when observed only over Wi-Fi with no BLE `0x034D` payload and no `"AXON"`/`"BWC"`/`"TASER"` SSID.
     */
    fun isHiddenWifiAxonOuiInfra(
        mac: String,
        source: org.tucsoncommunity.kokoho.detect.Advert.Source?,
        nameOrSsid: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        sources: Set<org.tucsoncommunity.kokoho.detect.Advert.Source> = emptySet()
    ): Boolean {
        val norm = normalizeMac(mac)
        if (!norm.startsWith("00:25:DF")) return false
        if (classifyBleTacticalPayload(advert) == BleTacticalKind.AXON_BODYCAM) return false
        if (org.tucsoncommunity.kokoho.detect.Advert.Source.BLE in sources && advert?.isBle == true) return false
        val cleanSsid = nameOrSsid?.trim().orEmpty()
        if (cleanSsid.isNotEmpty() && EXPLICIT_AXON_BWC_SSID_REGEX.containsMatchIn(cleanSsid)) return false
        return source == org.tucsoncommunity.kokoho.detect.Advert.Source.WIFI && cleanSsid.isEmpty()
    }

    fun isCompanionKitDevice(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (isIgnoredInfrastructureOrRetail(mac, nameOrSsid)) return false
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        if (advert != null && isHiddenWifiAxonOuiInfra(mac, advert.source, nameOrSsid, advert)) return false
        val cleanName = nameOrSsid?.trim().orEmpty()
        if (cleanName.isNotEmpty() && (CONSUMER_BLE_WEARABLE_OR_AUDIO_REGEX.matches(cleanName) || KARR_DEALER_BLE_ALARM_REGEX.matches(cleanName))) {
            return false
        }
        if (matchesBleTacticalPayload(advert)) return true
        val norm = normalizeMac(mac)
        if (AGENCY_AGNOSTIC_ACCESSORY_OUIs.any { norm.startsWith(it) } ||
            CITATION_PRINTER_OUIs.any { norm.startsWith(it) }
        ) return true
        val combined = "${nameOrSsid.orEmpty()} ${vendor.orEmpty()}"
        return COMPANION_KIT_REGEX.containsMatchIn(combined)
    }

    fun inferCapabilitiesFromEvidence(facets: List<String>, details: List<String>): List<String> {
        val caps = ArrayList<String>()
        val isAircraftEvidence = facets.any { f ->
            val clean = f.trim()
            clean.startsWith("adsb:", ignoreCase = true) ||
                clean.startsWith("OUI:AIR", ignoreCase = true) ||
                clean.contains("MODE_S_AIR", ignoreCase = true) ||
                clean.contains("ADSB_AIR", ignoreCase = true) ||
                clean.startsWith("ICAO:", ignoreCase = true)
        } || details.any { d ->
            d.contains("OUI:AIR", ignoreCase = true) ||
                d.contains("MODE_S_AIR", ignoreCase = true) ||
                d.contains("ADSB_AIR", ignoreCase = true) ||
                d.contains("ADS-B Aircraft", ignoreCase = true) ||
                d.contains("Mode-S Transponder", ignoreCase = true)
        }
        val isDroneAirframe = facets.any { f ->
            f.startsWith("uas:mac:", ignoreCase = true) ||
                f.startsWith("uas:id:", ignoreCase = true) ||
                f.startsWith("uas:alt_", ignoreCase = true) ||
                f.startsWith("drone:", ignoreCase = true)
        } || details.any { d ->
            d.contains("Tactical Drone", ignoreCase = true) ||
                d.contains("Skydio", ignoreCase = true) ||
                d.contains("Remote ID", ignoreCase = true) ||
                d.contains("sUAS", ignoreCase = true)
        }
        if (!isDroneAirframe && facets.any { it.startsWith("uas:op:", ignoreCase = true) }) {
            caps.add("Drone Operator")
        }
        if (!isAircraftEvidence && facets.any { it.startsWith("hw:kit:bwc:", ignoreCase = true) }) {
            caps.add("Bodycam")
        }
        if (facets.any { it.startsWith("hw:kit:printer:", ignoreCase = true) }) {
            caps.add("Citation Printer")
        }
        if (facets.any { it.startsWith("hw:kit:radio:", ignoreCase = true) }) {
            caps.add("Portable Radio")
        }
        if (facets.any { it.startsWith("hw:kit:mdt:", ignoreCase = true) }) {
            caps.add("Patrol MDT")
        }
        if (facets.any { it.startsWith("hw:kit:tpms:", ignoreCase = true) }) {
            caps.add("Vehicle TPMS")
        }
        val hasMobileTpmsDisambig = facets.any { it.equals("tpms:disambig:MOBILE_VEHICLE", ignoreCase = true) } ||
            details.any { it.contains("Mobile Vehicle (Co-Moving TPMS)", ignoreCase = true) || it.contains("MOBILE_VEHICLE", ignoreCase = true) }
        val hasFixedInfraDisambig = facets.any { it.equals("tpms:disambig:FIXED_INFRA", ignoreCase = true) } ||
            details.any { it.contains("Fixed / Pole Infrastructure", ignoreCase = true) || it.contains("FIXED_INFRA", ignoreCase = true) }
        if (hasMobileTpmsDisambig) {
            caps.add("Mobile Vehicle (Co-Moving TPMS)")
        } else if (hasFixedInfraDisambig && "Vehicle TPMS" !in caps) {
            caps.add("Fixed / Pole Infrastructure")
        }
        val combined = (facets + details).joinToString(" ").uppercase()
        val sanitizedBodycam = combined
            .replace("AXON NETWORKS", "")
            .replace("00:58:28", "")
            .replace("00:C0:D4", "")
            .replace("84:70:03", "")
            .replace("HW:KIT:PRINTER:", "")
            .replace("HW:KIT:RADIO:", "")
            .replace("HW:KIT:MDT:", "")
            .replace("HW:KIT:TPMS:", "")
        if (!isAircraftEvidence && "Bodycam" !in caps && ("00:25:DF" in sanitizedBodycam || "D8:1F:65" in sanitizedBodycam || "FC:01:9E" in sanitizedBodycam || "00:1D:96" in sanitizedBodycam || "00:23:BD" in sanitizedBodycam || "BWCDEVICE" in sanitizedBodycam || "BODY_CAM" in sanitizedBodycam || "AXON" in sanitizedBodycam || "TASER" in sanitizedBodycam || "BODYCAM" in sanitizedBodycam || "WATCHGUARD" in sanitizedBodycam || "BODYWORN" in sanitizedBodycam)) {
            caps.add("Bodycam")
        }
        if (facets.any { it.startsWith("rf:chan:", ignoreCase = true) || it.startsWith("rf:rid:", ignoreCase = true) || it.startsWith("rf:tg:", ignoreCase = true) }) {
            caps.add("Tactical RF")
        }
        if ("Citation Printer" !in caps && ("ZEBRA" in combined || "POCKETJET" in combined || "RJ-4" in combined || "PJ-7" in combined || "PJ-8" in combined || "PRINTER" in combined)) {
            caps.add("Citation Printer")
        }
        if ("Portable Radio" !in caps && ("MOTOROLA SOLUTIONS" in combined || "APX" in combined || "XL-200P" in combined)) {
            caps.add("Portable Radio")
        }
        if ("Patrol MDT" !in caps && ("TOUGHBOOK" in combined || "PANASONIC CONNECT" in combined || "B8:20:8E" in combined || "4C:36:4E" in combined || "BC:3E:0B" in combined || "CYBERKAR" in combined)) {
            caps.add("Patrol MDT")
        }
        if (facets.any { it.startsWith("cell:anom:", ignoreCase = true) } || "CELL_ANOMALY" in combined || "00:50:C2:36:0" in combined || "DRTBOX" in combined) {
            caps.add("Cell Anomaly")
        }
        return caps.distinct()
    }

    /** True when a user or peer has submitted a report confirming this sighting (`reportKind` is `SIGHTING` or legacy `LE`). */
    fun hasConfirmingReport(witness: WitnessReportRecord?): Boolean =
        witness != null && witness.isSighting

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
                val subjectText = when {
                    witness.agentName.isNotBlank() && witness.badgeNumber.isNotBlank() -> "${witness.agentName} (#${witness.badgeNumber.removePrefix("#")})"
                    witness.agentName.isNotBlank() -> witness.agentName
                    witness.vehicleNumber.isNotBlank() -> "Veh #${witness.vehicleNumber.removePrefix("#")}"
                    witness.plateNumber.isNotBlank() -> "Plate ${witness.plateNumber}"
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
        val isAgentEntity = threat.whatCode.equals("AGENT", ignoreCase = true) ||
            ("Bodycam" in threat.capabilities && !threat.whatCode.equals("EQUIPPED_VEHICLE", ignoreCase = true) && !threat.whatCode.equals("VEHICLE", ignoreCase = true) && threat.evidenceSources.none { it.facetKey.startsWith("hw:mac:", ignoreCase = true) })
        val isGroundVehicleCandidate = !threat.isAircraft &&
            !threat.isDrone &&
            !isAgentEntity &&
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
        val explicitSsid = isExplicitAgencyOrTacticalSsid(ssidCandidate) || isExplicitAgencyOrTacticalSsid(threat.recurrenceSummary)
        val confirmedEvidence = isExactEvidenceConfirmed(threat, witness)
        val tier = epistemicPrefix(threat.combinedConfidence, witness, explicitSsid, confirmedEvidence)
        val summary = threat.recurrenceSummary.trim()
        val isPmcThreat = threat.agency == KokohoAgency.MILITARY && (
            summary.contains("Private Military Contractor", ignoreCase = true) ||
                threat.label.contains("Private Military Contractor", ignoreCase = true) ||
                threat.derivedCard?.whoResolution?.contains("Private Military Contractor", ignoreCase = true) == true
            )
        val subject = when {
            threat.isDrone -> "Tactical Drone"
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
            "Portable Radio" in threat.capabilities && threat.evidenceSources.size == 1 -> "$regionalAgencyLabel Agent (Radio)"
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
        val missing = capabilities.filter {
            it.isNotBlank() &&
                !it.equals(CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA.label, ignoreCase = true) &&
                !core.contains(it, ignoreCase = true)
        }
        if (missing.isEmpty()) return core
        val closeIdx = core.lastIndexOf(']')
        return if (closeIdx > 0 && core.substring(0, closeIdx).contains('[')) {
            "${core.substring(0, closeIdx)} · ${missing.joinToString(" · ")}]"
        } else {
            "$core [${missing.joinToString(" · ")}]"
        }
    }

    fun isRelevantBleOrWifiCandidate(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        hasRemoteId: Boolean,
        isBleTrackerPayload: Boolean,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean {
        if (hasRemoteId || isBleTrackerPayload) return true
        if (isRetailStoreBleOrWifiName(nameOrSsid)) return false
        if (isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)) return false
        if (matchesBleTacticalPayload(advert)) return true
        val normMac = normalizeMac(mac)
        if (normMac.startsWith("04:F0:21:") || normMac.startsWith("00:40:29:") || normMac.startsWith("00:80:48:")) return false
        if (!nameOrSsid.isNullOrBlank() && nameOrSsid.trim().startsWith("MimoSeries", ignoreCase = true)) return false
        if (isCompanionKitDevice(mac, nameOrSsid, vendor, advert)) return true
        val canonMac = canonicalHardwareOuiMac(mac)
        if (canonMac.take(8) in GENERIC_FLEET_ROUTER_OUIs) return true
        if (isMunicipalTrafficCabinetOrTransit(mac, nameOrSsid) || isFlockCamera(mac, nameOrSsid)) return true
        if (lookupMacIntel(null, mac) != null || lookupAssignedMacBlock(null, mac) != null) return true
        return matchOuiOrSsid(canonMac, nameOrSsid, vendor, hasRemoteId = false) != null
    }

    /**
     * Matches a MAC address against the non-alerting `investigative_watchlists.mac_prefixes`
     * (`00:18:0A` Meraki, `00:1E:42` Teltonika, `E4:3E:D7` Digi, `00:0C:42` MikroTik,
     * `74:AC:B9`/`B4:FB:E4` Ubiquiti, `DC:A6:32` Raspberry Pi).
     */
    fun matchInvestigativeMac(context: Context?, mac: String, ssidOrName: String? = null): InvestigativeMacPrefix? {
        if (context != null) ensureLoaded(context)
        if (isIgnoredInfrastructureOrRetail(mac, ssidOrName)) return null
        val rawNorm = normalizeMac(mac)
        val canonNorm = canonicalHardwareOuiMac(rawNorm)
        return investigativeWatchlists.macPrefixes.firstOrNull { entry ->
            val pfx = entry.prefix.trim().uppercase()
            pfx.isNotEmpty() && (rawNorm.startsWith(pfx) || canonNorm.startsWith(pfx))
        }
    }

    /**
     * Matches an RF frequency (Hz) against `investigative_watchlists.rf_ranges_hz`, excluding
     * DM AFB military trunking, NOAA weather broadcasts, FRS walkie-talkies, and suppressed commercial/repeater licenses.
     */
    fun matchInvestigativeRfRange(context: Context?, hz: Long): InvestigativeRfRange? {
        if (context != null) ensureLoaded(context)
        if (isDmAfbTrunkChannel(hz)) return null
        if (hz in 162_395_000L..162_555_000L) return null
        if (abs(hz - 167_862_500L) <= 6_250L) return null
        if (hz in 462_545_000L..462_730_000L || hz in 467_545_000L..467_730_000L) return null
        val azRef = KokohoReferenceTables.lookupAzRf(hz, 1_200L)
        if (azRef != null && azRef.isSuppressedCommercialOrRepeater) return null
        return investigativeWatchlists.rfRangesHz.firstOrNull { r ->
            hz in r.minHz..r.maxHz
        }
    }

    /**
     * Classifies any Wi-Fi, BLE, RF, ADS-B, Drone, or TPMS signal into the Two-Tier Watchlist:
     *  - [WatchlistTier.TIER_A]: Confirmed alerting signatures + verified agency TPMS (`learned_tpms_v1`).
     *  - [WatchlistTier.TIER_B]: Non-alerting investigative MAC prefixes, investigative RF bands,
     *    and ALL non-own-vehicle TPMS readings (`!isOwnVehicleTpms(...)`).
     *  - [WatchlistTier.AMBIENT]: Own-vehicle TPMS and ordinary unflagged consumer signals.
     */
    fun classifySignalTier(
        context: Context?,
        macOrFacet: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        freqHz: Long? = null,
        snrDb: Int? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        hasRemoteId: Boolean = false
    ): WatchlistTier {
        if (context != null) ensureLoaded(context)
        val trimmed = macOrFacet.trim()
        if (trimmed.isEmpty()) return WatchlistTier.AMBIENT

        // 1. TPMS wheel sensors: exclude own tires (`AMBIENT`), promote verified agent chassis (`TIER_A`),
        //    and classify all other non-own TPMS as `TIER_B` (`Investigative`, non-alerting).
        val tpmsFacet = canonicalTpmsFacetKey(trimmed)
        if (tpmsFacet != null) {
            if (investigativeWatchlists.excludeOwnVehicleTpms && isOwnVehicleTpms(context, tpmsFacet)) {
                return WatchlistTier.AMBIENT
            }
            if (lookupVerifiedAgentTpms(context, tpmsFacet) != null) {
                return WatchlistTier.TIER_A
            }
            return if (investigativeWatchlists.includeAllTpms) WatchlistTier.TIER_B else WatchlistTier.AMBIENT
        }

        // 2. Airborne ADS-B, Remote ID Drones, and P25 Unit RIDs / Talkgroups
        if (hasRemoteId ||
            trimmed.startsWith("adsb:", ignoreCase = true) ||
            trimmed.startsWith("uas:", ignoreCase = true) ||
            trimmed.startsWith("rf:rid:", ignoreCase = true) ||
            trimmed.startsWith("p25:tg:", ignoreCase = true) ||
            trimmed.startsWith("cell:anom:", ignoreCase = true)
        ) {
            return WatchlistTier.TIER_A
        }

        // 3. RF frequencies (`freqHz` or `rf:chan:<hz>:*` / `rf:inv:<hz>:*`)
        val resolvedHz = freqHz ?: when {
            trimmed.startsWith("rf:chan:", ignoreCase = true) ->
                trimmed.substringAfter("rf:chan:").substringBefore(':').toLongOrNull()
            trimmed.startsWith("rf:inv:", ignoreCase = true) ->
                trimmed.substringAfter("rf:inv:").substringBefore(':').toLongOrNull()
            else -> null
        }
        if (resolvedHz != null && resolvedHz > 0L) {
            val nacFromFacet = if (trimmed.startsWith("rf:chan:", ignoreCase = true)) {
                trimmed.substringAfter("rf:chan:").substringAfter(':', "").trim().takeIf {
                    it.isNotEmpty() && !it.equals("ANY", ignoreCase = true)
                }
            } else {
                null
            }
            if (isDmAfbTrunkChannel(resolvedHz) && nacFromFacet == null) {
                return WatchlistTier.AMBIENT
            }
            val allAgencies = KokohoAgency.entries.toSet()
            val directMatch = matchFrequency(resolvedHz, nacHex = nacFromFacet, snrDb = snrDb)
            if (directMatch != null && directMatch.isAlertableDirectOrMobile) return WatchlistTier.TIER_A
            if (snrDb != null) {
                if (matchPublicSafetyMobileUplink(resolvedHz, snrDb, enabledAgencies = allAgencies) != null) {
                    return WatchlistTier.TIER_A
                }
                if (matchCloseRangeFederalBand(resolvedHz, snrDb, enabledAgencies = allAgencies, nacHex = nacFromFacet) != null) {
                    return WatchlistTier.TIER_A
                }
            }
            if (matchInvestigativeRfRange(context, resolvedHz) != null) {
                return WatchlistTier.TIER_B
            }
            return WatchlistTier.AMBIENT
        }

        // 4. Wi-Fi / BLE MACs & Companion Kits
        val cleanMac = when {
            trimmed.startsWith("hw:mac:", ignoreCase = true) -> trimmed.substringAfter("hw:mac:")
            trimmed.startsWith("kitmac:", ignoreCase = true) -> trimmed.substringAfter("kitmac:")
            trimmed.startsWith("hw:kit:", ignoreCase = true) -> trimmed.substringAfter("hw:kit:").substringAfter(':')
            else -> trimmed
        }
        if (isRetailStoreBleOrWifiName(ssidOrName)) return WatchlistTier.AMBIENT
        if (isIgnoredInfrastructureOrRetail(cleanMac, ssidOrName)) return WatchlistTier.AMBIENT
        if (isAxonNetworksConsumerRouter(cleanMac, ssidOrName, vendor)) return WatchlistTier.AMBIENT
        if (isTacticalOrRemoteIdDrone(cleanMac, ssidOrName, vendor, hasRemoteId)) return WatchlistTier.TIER_A
        if (isCompanionKitDevice(cleanMac, ssidOrName, vendor, advert)) return WatchlistTier.TIER_A
        if (isExplicitAgencyOrTacticalSsid(ssidOrName) || isAttestedAgencySubblock(cleanMac)) return WatchlistTier.TIER_A

        val learnedMac = lookupMacIntel(context, cleanMac)
        if (learnedMac != null &&
            learnedMac.corroboratedHits >= 3 &&
            learnedMac.distinctDays >= 2 &&
            learnedMac.reputationScore >= 0.88
        ) {
            return WatchlistTier.TIER_A
        }
        if (lookupAssignedMacBlock(context, cleanMac) != null) {
            return WatchlistTier.TIER_A
        }

        if (matchInvestigativeMac(context, cleanMac, ssidOrName) != null) {
            return WatchlistTier.TIER_B
        }

        val ouiOrSsid = matchOuiOrSsid(canonicalHardwareOuiMac(cleanMac), ssidOrName, vendor, hasRemoteId = false)
        if (ouiOrSsid != null) {
            return WatchlistTier.TIER_A
        }

        val canonPrefix = canonicalHardwareOuiMac(cleanMac).take(8)
        if (canonPrefix in GENERIC_FLEET_ROUTER_OUIs) {
            return WatchlistTier.TIER_B
        }

        return WatchlistTier.AMBIENT
    }

    fun isTierBInvestigativeCandidate(
        context: Context?,
        mac: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = classifySignalTier(
        context = context,
        macOrFacet = mac,
        ssidOrName = ssidOrName,
        vendor = vendor,
        advert = advert
    ) == WatchlistTier.TIER_B

    data class OntologicalEvidenceDescription(
        val facetKey: String,
        val headline: String,
        val subtext: String,
        val modality: String,
        val tier: Int,
        val vendor: String? = null,
        val ssidOrAlpha: String? = null,
        val makeModel: String? = null,
        val agencyHint: String? = null,
        val peakSignalDb: Int? = null,
        val ontologyTags: List<String> = emptyList()
    ) {
        fun toEvidenceDescriptor(weight: Float = 0.75f, lastSeenMs: Long = 0L): KokohoGraphBridge.EvidenceDescriptor =
            KokohoGraphBridge.EvidenceDescriptor(
                facetKey = facetKey,
                headline = headline,
                subtext = subtext,
                modality = modality,
                tier = tier,
                vendor = vendor,
                ssidOrAlpha = ssidOrAlpha,
                makeModel = makeModel,
                agencyHint = agencyHint,
                weight = weight,
                lastSeenMs = lastSeenMs,
                peakSignalDb = peakSignalDb,
                ontologyTags = ontologyTags
            )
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
                "$brand Fleet Router · SSID \"$ssid\""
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
            rfChannels = updated
            FreqNames.importCsv(context, trimmed, sourceName)
        }
        return count
    }

    // ---- Graded User Suspicion Feedback Store (`files/suspicion_feedback_v1.json`) ----

    data class SuspicionFeedbackRecord(
        val targetKey: String,
        val entityUuid: String? = null,
        val aircraftHex: String? = null,
        val facetKeys: List<String> = emptyList(),
        /** Graded additive suspicion weight in `[-1.0, +1.0]` (`-1.0` Clearly Benign .. `+1.0` Confirmed Tactical). */
        val weight: Double = 0.0,
        val reasonTags: List<String> = emptyList(),
        val muteAlerts: Boolean = false,
        val notes: String = "",
        val updatedAtMs: Long = System.currentTimeMillis()
    )

    private const val SUSPICION_FEEDBACK_FILE = "suspicion_feedback_v1.json"
    private val suspicionFeedbackCache = java.util.concurrent.ConcurrentHashMap<String, SuspicionFeedbackRecord>()
    @Volatile private var suspicionFeedbackLoaded = false
    @Volatile private var suspicionFeedbackLoadingAsync = false
    @Volatile var suspicionFeedbackRevision: Int = 0
        private set

    private fun ensureSuspicionFeedbackLoaded(context: Context) {
        if (suspicionFeedbackLoaded) return
        val onMainUi = !isSynchronousTestEnv() && runCatching {
            val main = android.os.Looper.getMainLooper()
            main != null && android.os.Looper.myLooper() == main
        }.getOrDefault(false)
        if (onMainUi) {
            if (!suspicionFeedbackLoadingAsync) {
                suspicionFeedbackLoadingAsync = true
                val appCtx = context.applicationContext ?: context
                prefsIoExecutor.execute {
                    loadSuspicionFeedbackBlocking(appCtx)
                    suspicionFeedbackLoadingAsync = false
                }
            }
            return
        }
        loadSuspicionFeedbackBlocking(context)
    }

    private fun loadSuspicionFeedbackBlocking(context: Context) {
        if (suspicionFeedbackLoaded) return
        synchronized(suspicionFeedbackCache) {
            if (suspicionFeedbackLoaded) return
            val appCtx = context.applicationContext ?: context
            val file = java.io.File(appCtx.filesDir, SUSPICION_FEEDBACK_FILE)
            runCatching {
                if (file.isFile && file.length() > 0L) {
                    val raw = file.readText(Charsets.UTF_8)
                    val type = object : TypeToken<List<SuspicionFeedbackRecord>>() {}.type
                    val parsed: List<SuspicionFeedbackRecord> = Gson().fromJson(raw, type) ?: emptyList()
                    for (rec in parsed) {
                        indexSuspicionFeedbackInMemory(rec)
                    }
                }
            }
            suspicionFeedbackLoaded = true
            suspicionFeedbackRevision++
        }
    }

    private fun indexSuspicionFeedbackInMemory(rec: SuspicionFeedbackRecord) {
        val normTarget = normalizeEntityId(rec.targetKey)
        if (normTarget.isNotEmpty()) suspicionFeedbackCache["id:$normTarget"] = rec
        rec.entityUuid?.takeIf { it.isNotBlank() }?.let {
            suspicionFeedbackCache["id:${normalizeEntityId(it)}"] = rec
        }
        rec.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)
            ?.takeIf { it.length == 6 }
            ?.let { hex ->
                suspicionFeedbackCache["hex:$hex"] = rec
                suspicionFeedbackCache["facet:adsb:icao:$hex"] = rec
            }
        for (fk in canonicalConfirmableFacetKeys(rec.facetKeys, null)) {
            suspicionFeedbackCache["facet:${fk.lowercase(java.util.Locale.US)}"] = rec
        }
    }

    private fun persistSuspicionFeedback(context: Context) {
        val distinct = suspicionFeedbackCache.values
            .distinctBy { normalizeEntityId(it.targetKey) }
            .sortedByDescending { it.updatedAtMs }
        val appCtx = context.applicationContext ?: context
        val writeOp = Runnable {
            runCatching {
                val target = java.io.File(appCtx.filesDir, SUSPICION_FEEDBACK_FILE)
                val tmp = java.io.File(appCtx.filesDir, "$SUSPICION_FEEDBACK_FILE.tmp")
                val json = Gson().toJson(distinct)
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(json, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
        if (isSynchronousTestEnv()) writeOp.run() else prefsIoExecutor.execute(writeOp)
    }

    fun saveSuspicionFeedback(context: Context, record: SuspicionFeedbackRecord) {
        loadSuspicionFeedbackBlocking(context)
        val clamped = record.copy(
            targetKey = normalizeEntityId(record.targetKey),
            entityUuid = record.entityUuid?.let { normalizeEntityId(it) },
            aircraftHex = record.aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() },
            weight = record.weight.coerceIn(-1.0, 1.0),
            updatedAtMs = System.currentTimeMillis()
        )
        indexSuspicionFeedbackInMemory(clamped)
        suspicionFeedbackRevision++
        persistSuspicionFeedback(context)
    }

    fun getSuspicionFeedback(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): SuspicionFeedbackRecord? {
        ensureSuspicionFeedbackLoaded(context)
        if (!keyOrUuid.isNullOrBlank()) {
            val norm = normalizeEntityId(keyOrUuid)
            suspicionFeedbackCache["id:$norm"]?.let { return it }
        }
        val cleanHex = aircraftHex?.trim()?.removePrefix("~")?.uppercase(java.util.Locale.US)
        if (!cleanHex.isNullOrBlank()) {
            suspicionFeedbackCache["hex:$cleanHex"]?.let { return it }
        }
        for (fk in canonicalConfirmableFacetKeys(facets, null)) {
            suspicionFeedbackCache["facet:${fk.lowercase(java.util.Locale.US)}"]?.let { return it }
        }
        return null
    }

    fun suspicionFeedbackWeight(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Double = getSuspicionFeedback(context, keyOrUuid, aircraftHex, facets)?.weight?.coerceIn(-1.0, 1.0) ?: 0.0

    fun isEntityFeedbackMuted(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Boolean = getSuspicionFeedback(context, keyOrUuid, aircraftHex, facets)?.muteAlerts == true
}
