package org.tucsoncommunity.kokoho.posture

import android.content.Context
import com.google.gson.annotations.SerializedName
import org.tucsoncommunity.kokoho.sdr.RadioWatch

/**
 * Facade and stable Gson DTO container for Kokoho's signature, taxonomy, witness, hardware,
 * radio, TPMS, and title-formatting subsystems.
 */
object KokohoSignatures {

    const val MONITOR_ACTIVE_WINDOW_MS = 3 * 3_600_000L
    const val MONITOR_RED_MAX_AGE_MS = 30 * 60_000L
    /** Manual mobile witness sightings expire off Monitor & Notification alerts after 60 minutes (still visible on Map). */
    const val MONITOR_WITNESS_MAX_AGE_MS = 60 * 60_000L

    fun capMonitorPostureByAge(posture: PostureColor, ageMs: Long): PostureColor {
        if (ageMs > MONITOR_ACTIVE_WINDOW_MS) return PostureColor.GREEN
        if (ageMs > MONITOR_RED_MAX_AGE_MS && posture == PostureColor.RED) return PostureColor.ORANGE
        return posture
    }

    const val DEFAULT_DECAY_MINUTES = 30
    const val MAP_FADE_SPAN_MS = 120 * 60_000L
    val DECAY_MINUTE_CHOICES = listOf(15, 30, 60, 120)

    const val INSTANCE_REGION_CODE: String = "AZ"
    const val DM_AFB_TRUNK_MIN_HZ = 407_800_000L
    const val DM_AFB_TRUNK_MAX_HZ = 410_300_000L
    const val MAX_MOBILE_BEACON_UPTIME_MS = 48L * 3600_000L

    internal val prefsIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kokoho-sig-io").apply { isDaemon = true }
    }

    internal fun isSynchronousTestEnv(): Boolean =
        android.os.Looper.getMainLooper() == null ||
            android.os.Build.FINGERPRINT?.contains("robolectric", ignoreCase = true) == true

    // ---- Stable Nested DTOs & Enums (referenced by callers and ProGuard rules) ----

    data class RfChannelSig(
        val hz: Long = 0L,
        val nac: String? = null,
        val mode: String = "P25",
        val alpha: String = "",
        val description: String = "",
        val agency: String = "DHS_CBP",
        val role: String = "REPEATER",
        val branch: String? = null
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

    internal data class CatalogJson(
        @SerializedName("schemaVersion") val schemaVersion: Int = 2,
        @SerializedName("rfChannels") val rfChannels: List<RfChannelSig> = emptyList(),
        @SerializedName("p25Talkgroups") val p25Talkgroups: List<TalkgroupSig> = emptyList(),
        @SerializedName("fleetOuis") val fleetOuis: List<FleetOuiSig> = emptyList(),
        @SerializedName("investigative_watchlists") val investigativeWatchlists: InvestigativeWatchlists = InvestigativeWatchlists()
    )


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


    enum class BleTacticalKind(val capabilityLabel: String, val facetPrefix: String, val defaultSummary: String) {
        AXON_BODYCAM("Bodycam", "hw:kit:bwc", "Axon Bodycam"),
        MOTOROLA_RADIO("Portable Radio", "hw:kit:radio", "Motorola APX Radio"),
        ZEBRA_PRINTER("Citation Printer", "hw:kit:printer", "Citation Printer")
    }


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


    // ---- Delegated Properties ----

    val rfChannels: List<RfChannelSig> get() = KokohoOntologyCatalog.rfChannels
    val talkgroups: List<TalkgroupSig> get() = KokohoOntologyCatalog.talkgroups
    val fleetOuis: List<FleetOuiSig> get() = KokohoOntologyCatalog.fleetOuis
    val investigativeWatchlists: InvestigativeWatchlists get() = KokohoOntologyCatalog.investigativeWatchlists
    val ORG_UNIT_TREE: List<OrgUnitNode> get() = KokohoOntologyCatalog.ORG_UNIT_TREE
    val suspicionFeedbackRevision: Int get() = KokohoWitnessStore.suspicionFeedbackRevision

    fun clearWitnessAndConfirmedCacheInMemory() {
        KokohoOntologyCatalog.clearOntologyCacheInMemory()
        KokohoWitnessStore.clearInMemoryCaches()
        KokohoTpmsRegistry.clearInMemoryCaches()
        KokohoHardwareSignatures.invalidateSignatureMemoCaches()
    }

    // ---- Facade Delegates -> KokohoOntologyCatalog ----

    fun isOntologyThreatLeaning(agencyId: String, fallback: Boolean = false): Boolean = KokohoOntologyCatalog.isOntologyThreatLeaning(agencyId, fallback)
    fun matchesCommercialDisconfirmKeyword(text: String?, context: Context? = null): Boolean = KokohoOntologyCatalog.matchesCommercialDisconfirmKeyword(text, context)
    fun fleetMakePlausibility(context: Context? = null): Map<String, KokohoOntologyCatalog.FleetMakePlausibility> = KokohoOntologyCatalog.fleetMakePlausibility(context)
    fun tpmsMakeAgencyCompatibility(context: Context?, protocolOrMake: String?, agency: KokohoAgency): Double = KokohoOntologyCatalog.tpmsMakeAgencyCompatibility(context, protocolOrMake, agency)
    fun matchOntologyRfRule(
        hz: Long,
        lat: Double? = null,
        lon: Double? = null,
        toleranceHz: Long = 2_500L,
        militaryOnly: Boolean = false,
        context: Context? = null
    ): KokohoOntologyCatalog.OntologyRfChannelRule? = KokohoOntologyCatalog.matchOntologyRfRule(hz, lat, lon, toleranceHz, militaryOnly, context)
    fun ensureLoaded(context: Context) = KokohoOntologyCatalog.ensureLoaded(context)
    fun applyRemoteSignaturesJson(json: String): Boolean = KokohoOntologyCatalog.applyRemoteSignaturesJson(json)
    fun getEnabledAgencies(context: Context): Set<KokohoAgency> = KokohoOntologyCatalog.getEnabledAgencies(context)
    fun setAgenciesEnabled(context: Context, targets: Set<KokohoAgency>, enabled: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setAgenciesEnabled(context, targets, enabled)
    fun setAgenciesMapVisible(context: Context, targets: Set<KokohoAgency>, visible: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setAgenciesMapVisible(context, targets, visible)
    fun memberAgenciesForEntity(primary: KokohoAgency, label: String): Set<KokohoAgency> = KokohoOntologyCatalog.memberAgenciesForEntity(primary, label)
    fun isEntityAllowedByAgencies(primary: KokohoAgency, label: String, allowed: Set<KokohoAgency>): Boolean = KokohoOntologyCatalog.isEntityAllowedByAgencies(primary, label, allowed)
    fun setEnabledAgencies(context: Context, agencies: Set<KokohoAgency>) = KokohoOntologyCatalog.setEnabledAgencies(context, agencies)
    fun toggleAgency(context: Context, agency: KokohoAgency): Set<KokohoAgency> = KokohoOntologyCatalog.toggleAgency(context, agency)
    fun isMasterDhsEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMasterDhsEnabled(context)
    fun setMasterDhs(context: Context, enabled: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setMasterDhs(context, enabled)
    fun getMapVisibleAgencies(context: Context): Set<KokohoAgency> = KokohoOntologyCatalog.getMapVisibleAgencies(context)
    fun setMapVisibleAgencies(context: Context, agencies: Set<KokohoAgency>) = KokohoOntologyCatalog.setMapVisibleAgencies(context, agencies)
    fun toggleAgencyMapVisible(context: Context, agency: KokohoAgency): Set<KokohoAgency> = KokohoOntologyCatalog.toggleAgencyMapVisible(context, agency)
    fun isDhsMasterMapVisible(context: Context): Boolean = KokohoOntologyCatalog.isDhsMasterMapVisible(context)
    fun setDhsMasterMapVisible(context: Context, visible: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setDhsMasterMapVisible(context, visible)
    fun isMapLocationsVisible(context: Context): Boolean = KokohoOntologyCatalog.isMapLocationsVisible(context)
    fun setMapLocationsVisible(context: Context, visible: Boolean) = KokohoOntologyCatalog.setMapLocationsVisible(context, visible)
    fun isLocationsAlarmEnabled(context: Context): Boolean = KokohoOntologyCatalog.isLocationsAlarmEnabled(context)
    fun setLocationsAlarmEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setLocationsAlarmEnabled(context, enabled)
    fun getEvaluatedAgencies(context: Context): Set<KokohoAgency> = KokohoOntologyCatalog.getEvaluatedAgencies(context)
    fun isDroneDetectionEnabled(context: Context): Boolean = KokohoOntologyCatalog.isDroneDetectionEnabled(context)
    fun setDroneDetectionEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setDroneDetectionEnabled(context, enabled)
    fun isImperialUnits(context: Context): Boolean = KokohoOntologyCatalog.isImperialUnits(context)
    fun setImperialUnits(context: Context, imperial: Boolean) = KokohoOntologyCatalog.setImperialUnits(context, imperial)
    fun ensureSharingStartsOff(context: Context) = KokohoOntologyCatalog.ensureSharingStartsOff(context)
    fun isContributionAllowedInSettings(context: Context): Boolean = KokohoOntologyCatalog.isContributionAllowedInSettings(context)
    fun setContributionAllowedInSettings(context: Context, allowed: Boolean) = KokohoOntologyCatalog.setContributionAllowedInSettings(context, allowed)
    fun isSharingActive(context: Context): Boolean = KokohoOntologyCatalog.isSharingActive(context)
    fun setSharingActive(context: Context, active: Boolean) = KokohoOntologyCatalog.setSharingActive(context, active)
    fun isContributeObservationsEnabled(context: Context): Boolean = KokohoOntologyCatalog.isContributeObservationsEnabled(context)
    fun setContributeObservationsEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setContributeObservationsEnabled(context, enabled)
    fun isPushNotificationsEnabled(context: Context): Boolean = KokohoOntologyCatalog.isPushNotificationsEnabled(context)
    fun setPushNotificationsEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setPushNotificationsEnabled(context, enabled)
    fun isAuxnetEnabled(context: Context): Boolean = KokohoOntologyCatalog.isAuxnetEnabled(context)
    fun setAuxnetEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setAuxnetEnabled(context, enabled)
    fun zoomGravityMergeRadiusM(zoom: Double): Double = KokohoOntologyCatalog.zoomGravityMergeRadiusM(zoom)
    fun mixAgencyColorsArgb(agencyWeights: Map<KokohoAgency, Double>): Int = KokohoOntologyCatalog.mixAgencyColorsArgb(agencyWeights)
    fun getMapTimeWindow(context: Context): MapTimeWindow = KokohoOntologyCatalog.getMapTimeWindow(context)
    fun getActiveMapTimeWindow(context: Context): MapTimeWindow = KokohoOntologyCatalog.getActiveMapTimeWindow(context)
    fun setMapTimeWindow(context: Context, window: MapTimeWindow) = KokohoOntologyCatalog.setMapTimeWindow(context, window)
    fun isMapHeatOverlayEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapHeatOverlayEnabled(context)
    fun setMapHeatOverlayEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapHeatOverlayEnabled(context, enabled)
    fun isMapConfirmedEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapConfirmedEnabled(context)
    fun setMapConfirmedEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapConfirmedEnabled(context, enabled)
    fun isMapUnconfirmedEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapUnconfirmedEnabled(context)
    fun setMapUnconfirmedEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapUnconfirmedEnabled(context, enabled)
    fun isMapDetectionsEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapDetectionsEnabled(context)
    fun setMapDetectionsEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapDetectionsEnabled(context, enabled)
    fun getMapAircraftMode(context: Context): KokohoOntologyCatalog.MapAircraftMode = KokohoOntologyCatalog.getMapAircraftMode(context)
    fun setMapAircraftMode(context: Context, mode: KokohoOntologyCatalog.MapAircraftMode) = KokohoOntologyCatalog.setMapAircraftMode(context, mode)
    fun cycleMapAircraftMode(context: Context): KokohoOntologyCatalog.MapAircraftMode = KokohoOntologyCatalog.cycleMapAircraftMode(context)
    fun isMapAircraftVisible(context: Context): Boolean = KokohoOntologyCatalog.isMapAircraftVisible(context)
    fun isMapAllAircraftEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapAllAircraftEnabled(context)
    fun setMapAircraftVisible(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapAircraftVisible(context, enabled)
    fun getMapConfirmationFilter(context: Context): MapConfirmationFilter = KokohoOntologyCatalog.getMapConfirmationFilter(context)
    fun setMapConfirmationFilter(context: Context, filter: MapConfirmationFilter) = KokohoOntologyCatalog.setMapConfirmationFilter(context, filter)
    fun isMapMilitaryEnabled(context: Context): Boolean = KokohoOntologyCatalog.isMapMilitaryEnabled(context)
    fun setMapMilitaryEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setMapMilitaryEnabled(context, enabled)
    fun clearMilitaryOnRevocation(context: Context) = KokohoOntologyCatalog.clearMilitaryOnRevocation(context)
    fun resolveMilitaryBranchId(
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): String = KokohoOntologyCatalog.resolveMilitaryBranchId(label, facets, owner, exactAgency)
    fun getMilitaryEyeBranches(context: Context): Set<String> = KokohoOntologyCatalog.getMilitaryEyeBranches(context)
    fun getMilitaryAirBranches(context: Context): Set<String> = KokohoOntologyCatalog.getMilitaryAirBranches(context)
    fun getMilitaryAlarmBranches(context: Context): Set<String> = KokohoOntologyCatalog.getMilitaryAlarmBranches(context)
    fun setMilitaryBranchEye(context: Context, branchId: String, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setMilitaryBranchEye(context, branchId, enabled)
    fun setMilitaryBranchAir(context: Context, branchId: String, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setMilitaryBranchAir(context, branchId, enabled)
    fun setMilitaryBranchAlarm(context: Context, branchId: String, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setMilitaryBranchAlarm(context, branchId, enabled)
    fun setAllMilitaryEye(context: Context, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setAllMilitaryEye(context, enabled)
    fun setAllMilitaryAir(context: Context, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setAllMilitaryAir(context, enabled)
    fun setAllMilitaryAlarm(context: Context, enabled: Boolean): Set<String> = KokohoOntologyCatalog.setAllMilitaryAlarm(context, enabled)
    fun isMilitaryEntityVisible(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean = KokohoOntologyCatalog.isMilitaryEntityVisible(context, label, facets, owner, exactAgency)
    fun isMilitaryAircraftVisible(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean = KokohoOntologyCatalog.isMilitaryAircraftVisible(context, label, facets, owner, exactAgency)
    fun isMilitaryAlertEnabled(
        context: Context,
        label: String,
        facets: Collection<String> = emptyList(),
        owner: String? = null,
        exactAgency: String? = null
    ): Boolean = KokohoOntologyCatalog.isMilitaryAlertEnabled(context, label, facets, owner, exactAgency)
    fun signalDecayMinutes(context: Context): Int = KokohoOntologyCatalog.signalDecayMinutes(context)
    fun setSignalDecayMinutes(context: Context, minutes: Int) = KokohoOntologyCatalog.setSignalDecayMinutes(context, minutes)
    fun signalDecayMs(context: Context): Long = KokohoOntologyCatalog.signalDecayMs(context)
    fun mapMaxVisibilityMs(context: Context): Long = KokohoOntologyCatalog.mapMaxVisibilityMs(context)
    fun projectRollingRadiusM(
        window: MapTimeWindow,
        ageMs: Long,
        baseRadiusM: Int,
        isPinpointed: Boolean = false
    ): Int = KokohoOntologyCatalog.projectRollingRadiusM(window, ageMs, baseRadiusM, isPinpointed)
    fun mapWindowOpacity(window: MapTimeWindow, ageMs: Long): Float = KokohoOntologyCatalog.mapWindowOpacity(window, ageMs)
    fun mapStalenessOpacity(context: Context, ageMs: Long): Float = KokohoOntologyCatalog.mapStalenessOpacity(context, ageMs)
    fun mapCorroborationOpacity(
        context: Context,
        ageMs: Long,
        totalSightings: Int,
        distinctSignals: Int,
        radiusM: Int
    ): Float = KokohoOntologyCatalog.mapCorroborationOpacity(context, ageMs, totalSightings, distinctSignals, radiusM)
    fun isAdsbEnabled(context: Context): Boolean = KokohoOntologyCatalog.isAdsbEnabled(context)
    fun setAdsbEnabled(context: Context, enabled: Boolean) = KokohoOntologyCatalog.setAdsbEnabled(context, enabled)
    fun getEnabledAircraftAgencies(context: Context): Set<KokohoAgency> = KokohoOntologyCatalog.getEnabledAircraftAgencies(context)
    fun setEnabledAircraftAgencies(context: Context, agencies: Set<KokohoAgency>) = KokohoOntologyCatalog.setEnabledAircraftAgencies(context, agencies)
    fun setAircraftAgenciesEnabled(context: Context, agencies: Set<KokohoAgency>, enabled: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setAircraftAgenciesEnabled(context, agencies, enabled)
    fun isDhsAircraftEnabled(context: Context): Boolean = KokohoOntologyCatalog.isDhsAircraftEnabled(context)
    fun setDhsAircraftEnabled(context: Context, enabled: Boolean): Set<KokohoAgency> = KokohoOntologyCatalog.setDhsAircraftEnabled(context, enabled)
    fun toggleAircraftAgency(context: Context, agency: KokohoAgency): Set<KokohoAgency> = KokohoOntologyCatalog.toggleAircraftAgency(context, agency)

    // ---- Facade Delegates -> KokohoWitnessStore ----

    fun isConfirmedHardwareFacet(facetKey: String): Boolean = KokohoWitnessStore.isConfirmedHardwareFacet(facetKey)
    fun normalizeEntityId(rawId: String): String = KokohoWitnessStore.normalizeEntityId(rawId)
    fun canonicalWitnessFacetKey(rawId: String): String = KokohoWitnessStore.canonicalWitnessFacetKey(rawId)
    fun spillWitnessPhotoIfInline(context: Context, rawPhoto: String?): String? = KokohoWitnessStore.spillWitnessPhotoIfInline(context, rawPhoto)
    fun resolveWitnessPhotoDataUrl(context: Context, rawRef: String?): String? = KokohoWitnessStore.resolveWitnessPhotoDataUrl(context, rawRef)
    internal fun spillWitnessReportPhotosForV2(context: Context, report: WitnessReportRecord): WitnessReportRecord = KokohoWitnessStore.spillWitnessReportPhotosForV2(context, report)
    internal fun parseWitnessReportsForV2Migration(context: Context, raw: String): List<WitnessReportRecord> = KokohoWitnessStore.parseWitnessReportsForV2Migration(context, raw)
    fun canonicalConfirmableFacetKeys(facets: Collection<String>, hardwareIdentifier: String? = null): Set<String> = KokohoWitnessStore.canonicalConfirmableFacetKeys(facets, hardwareIdentifier)
    fun recordConfirmedEvidence(context: Context?, vararg rawFacetsOrMacs: String) = KokohoWitnessStore.recordConfirmedEvidence(context, *rawFacetsOrMacs)
    fun recordConfirmedHardwareAgency(
        context: Context?,
        facetKeys: Collection<String>,
        agencyCode: String,
        entityUuid: String? = null
    ) = KokohoWitnessStore.recordConfirmedHardwareAgency(context, facetKeys, agencyCode, entityUuid)
    fun lookupConfirmedAgencyForHardware(
        context: Context,
        emitterKey: String?,
        mac: String?,
        entityUuid: String? = null
    ): String? = KokohoWitnessStore.lookupConfirmedAgencyForHardware(context, emitterKey, mac, entityUuid)
    fun lookupConfirmedAgencyForThreat(context: Context, threat: EvaluatedThreat): KokohoAgency? =
        KokohoWitnessStore.lookupConfirmedAgencyForThreat(context, threat)
    fun getWitnessReport(context: Context, keyOrUuid: String, approvedOnly: Boolean = false): WitnessReportRecord? = KokohoWitnessStore.getWitnessReport(context, keyOrUuid, approvedOnly)
    fun getAllWitnessReports(context: Context): List<WitnessReportRecord> = KokohoWitnessStore.getAllWitnessReports(context)
    fun saveWitnessReport(context: Context, report: WitnessReportRecord, syncRemote: Boolean = true) = KokohoWitnessStore.saveWitnessReport(context, report, syncRemote)
    fun mergeRemoteWitnessReports(context: Context, reports: List<WitnessReportRecord>) = KokohoWitnessStore.mergeRemoteWitnessReports(context, reports)
    fun getCustomEntityLabel(context: Context, entityUuid: String): String? = KokohoWitnessStore.getCustomEntityLabel(context, entityUuid)
    fun setCustomEntityLabel(context: Context, entityUuid: String, label: String?) = KokohoWitnessStore.setCustomEntityLabel(context, entityUuid, label)
    fun resolveEntityLabel(context: Context, entityUuid: String, defaultLabel: String): String = KokohoWitnessStore.resolveEntityLabel(context, entityUuid, defaultLabel)
    fun isEntityWhitelisted(context: Context, entityUuid: String): Boolean = KokohoWitnessStore.isEntityWhitelisted(context, entityUuid)
    fun setEntityWhitelisted(context: Context, entityUuid: String, whitelisted: Boolean) = KokohoWitnessStore.setEntityWhitelisted(context, entityUuid, whitelisted)
    fun isEntityWatched(context: Context, entityUuid: String): Boolean = KokohoWitnessStore.isEntityWatched(context, entityUuid)
    fun setEntityWatched(context: Context, entityUuid: String, watched: Boolean) = KokohoWitnessStore.setEntityWatched(context, entityUuid, watched)
    fun hasApprovedWitnessReportForUuid(context: Context, keyOrUuid: String): Boolean = KokohoWitnessStore.hasApprovedWitnessReportForUuid(context, keyOrUuid)
    fun hasApprovedWitnessReport(context: Context, threat: EvaluatedThreat): Boolean = KokohoWitnessStore.hasApprovedWitnessReport(context, threat)
    fun hasConfirmedAgencyTailLabelOrFacets(label: String?, facets: Iterable<String>): Boolean = KokohoWitnessStore.hasConfirmedAgencyTailLabelOrFacets(label, facets)
    fun isThreatConfirmedForMap(context: Context, threat: EvaluatedThreat): Boolean = KokohoWitnessStore.isThreatConfirmedForMap(context, threat)
    fun matchesMapConfirmationFilter(
        context: Context,
        threat: EvaluatedThreat,
        filter: MapConfirmationFilter? = null
    ): Boolean = KokohoWitnessStore.matchesMapConfirmationFilter(context, threat, filter)
    fun saveSuspicionFeedback(context: Context, record: SuspicionFeedbackRecord) = KokohoWitnessStore.saveSuspicionFeedback(context, record)
    fun getSuspicionFeedback(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): SuspicionFeedbackRecord? = KokohoWitnessStore.getSuspicionFeedback(context, keyOrUuid, aircraftHex, facets)
    fun suspicionFeedbackWeight(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Double = KokohoWitnessStore.suspicionFeedbackWeight(context, keyOrUuid, aircraftHex, facets)
    fun isEntityFeedbackMuted(
        context: Context,
        keyOrUuid: String?,
        aircraftHex: String? = null,
        facets: Collection<String> = emptyList()
    ): Boolean = KokohoWitnessStore.isEntityFeedbackMuted(context, keyOrUuid, aircraftHex, facets)

    // ---- Facade Delegates -> KokohoRadioAndAircraftSignatures ----

    fun isHelicopterAirframe(
        type: String?,
        category: String?,
        labelOrDetail: String?,
        agency: KokohoAgency? = null,
        hex: String? = null
    ): Boolean = KokohoRadioAndAircraftSignatures.isHelicopterAirframe(type, category, labelOrDetail, agency, hex)
    fun isAnomalousUnattributedAirRecord(
        primaryKey: String?,
        category: String?,
        label: String?,
        facets: List<String> = emptyList(),
        avgVelocityMps: Double? = null
    ): Boolean = KokohoRadioAndAircraftSignatures.isAnomalousUnattributedAirRecord(primaryKey, category, label, facets, avgVelocityMps)
    fun isMilitaryOrPmcLabelOrCategory(category: String?, label: String?): Boolean = KokohoRadioAndAircraftSignatures.isMilitaryOrPmcLabelOrCategory(category, label)
    fun flightIdentitySuspicionWeight(
        owner: String?,
        registration: String?,
        callsign: String?,
        type: String?,
        hex: String?,
        label: String?,
        agency: KokohoAgency?
    ): Double = KokohoRadioAndAircraftSignatures.flightIdentitySuspicionWeight(owner, registration, callsign, type, hex, label, agency)
    fun inTribalOrBorderlands(lat: Double, lon: Double): Boolean = KokohoRadioAndAircraftSignatures.inTribalOrBorderlands(lat, lon)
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
    ): KokohoAgency? = KokohoRadioAndAircraftSignatures.classifyAircraftAgency(owner, registration, callsign, hitLabel, type, hex, speedKt, isCircling, lat, lon)
    fun isDualUseRepeaterSimplexHz(hz: Long): Boolean = KokohoRadioAndAircraftSignatures.isDualUseRepeaterSimplexHz(hz)
    fun isDmAfbTrunkChannel(hz: Long): Boolean = KokohoRadioAndAircraftSignatures.isDmAfbTrunkChannel(hz)
    fun isMilitaryBaseRepeaterHz(hz: Long, lat: Double? = null, lon: Double? = null): Boolean =
        KokohoRadioAndAircraftSignatures.isMilitaryBaseRepeaterHz(hz, lat, lon)
    fun matchFrequency(
        hz: Long,
        nacHex: String? = null,
        toleranceHz: Long = 6_250L,
        includeRepeaters: Boolean = false,
        snrDb: Int? = null,
        lat: Double? = null,
        lon: Double? = null
    ): RfChannelSig? = KokohoRadioAndAircraftSignatures.matchFrequency(hz, nacHex, toleranceHz, includeRepeaters, snrDb, lat, lon)
    fun matchCloseRangeFederalBand(
        hz: Long,
        snrDb: Int,
        toleranceHz: Long = 6_250L,
        enabledAgencies: Set<KokohoAgency>? = null,
        nacHex: String? = null,
        lat: Double? = null,
        lon: Double? = null
    ): RfChannelSig? = KokohoRadioAndAircraftSignatures.matchCloseRangeFederalBand(hz, snrDb, toleranceHz, enabledAgencies, nacHex, lat, lon)
    fun matchPublicSafetyMobileUplink(
        hz: Long,
        snrDb: Int,
        enabledAgencies: Set<KokohoAgency>? = null,
        primaryPresenceAgency: KokohoAgency? = null
    ): RfChannelSig? = KokohoRadioAndAircraftSignatures.matchPublicSafetyMobileUplink(hz, snrDb, enabledAgencies, primaryPresenceAgency)
    fun matchTalkgroup(tg: Int, systemHint: String? = null): TalkgroupSig? = KokohoRadioAndAircraftSignatures.matchTalkgroup(tg, systemHint)
    fun watchedTargetsForEnabled(context: Context): List<RadioWatch.Target> = KokohoRadioAndAircraftSignatures.watchedTargetsForEnabled(context)
    fun importChannelText(context: Context, text: String, sourceName: String): Int = KokohoRadioAndAircraftSignatures.importChannelText(context, text, sourceName)

    // ---- Facade Delegates -> KokohoHardwareSignatures ----

    fun inPimaTucsonRegion(lat: Double?, lon: Double?): Boolean = KokohoHardwareSignatures.inPimaTucsonRegion(lat, lon)
    fun isAttestedFacilitySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean = KokohoHardwareSignatures.isAttestedFacilitySubblock(mac, lat, lon)
    fun isFacilitySsid(ssid: String?): Boolean = KokohoHardwareSignatures.isFacilitySsid(ssid)
    fun isFacilityCandidate(mac: String?, ssid: String?, lat: Double? = null, lon: Double? = null): Boolean = KokohoHardwareSignatures.isFacilityCandidate(mac, ssid, lat, lon)
    fun isAttestedAgencySubblock(mac: String, lat: Double? = null, lon: Double? = null): Boolean = KokohoHardwareSignatures.isAttestedAgencySubblock(mac, lat, lon)
    fun isMobileVehicleRouterModelSsid(ssid: String?): Boolean = KokohoHardwareSignatures.isMobileVehicleRouterModelSsid(ssid)
    fun canonicalHardwareOuiMac(raw: String): String = KokohoHardwareSignatures.canonicalHardwareOuiMac(raw)
    fun isEnterpriseFacilityAp(mac: String?, vendorOrText: String? = null): Boolean = KokohoHardwareSignatures.isEnterpriseFacilityAp(mac, vendorOrText)
    fun containsEnterpriseFacilityApMac(text: String?): Boolean = KokohoHardwareSignatures.containsEnterpriseFacilityApMac(text)
    fun isExplicitAgencyOrTacticalSsid(ssid: String?, mac: String? = null): Boolean = KokohoHardwareSignatures.isExplicitAgencyOrTacticalSsid(ssid, mac)
    fun isOpenPublicWifiCapabilities(capabilities: String?): Boolean = KokohoHardwareSignatures.isOpenPublicWifiCapabilities(capabilities)
    fun isMunicipalTrafficCabinetOrTransit(mac: String, ssidOrName: String?): Boolean = KokohoHardwareSignatures.isMunicipalTrafficCabinetOrTransit(mac, ssidOrName)
    fun isFixedBranchRouterModelSsid(ssidOrName: String?): Boolean = KokohoHardwareSignatures.isFixedBranchRouterModelSsid(ssidOrName)
    fun isFixedRoomOrBuildingWifiAp(snap: org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot): Boolean = KokohoHardwareSignatures.isFixedRoomOrBuildingWifiAp(snap)
    fun isStationaryOrCommercialRouterGroup(
        groupSnapshots: List<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        context: Context? = null
    ): Boolean = KokohoHardwareSignatures.isStationaryOrCommercialRouterGroup(groupSnapshots, context)
    fun isGenericUnmarkedFleetRouter(mac: String, ssid: String?): Boolean = KokohoHardwareSignatures.isGenericUnmarkedFleetRouter(mac, ssid)
    fun normalizeMac(raw: String): String = KokohoHardwareSignatures.normalizeMac(raw)
    fun routerRadioGroupKey(mac: String): String = KokohoHardwareSignatures.routerRadioGroupKey(mac)
    fun sameMultiRadioFleetChassis(macA: String, macB: String): Boolean = KokohoHardwareSignatures.sameMultiRadioFleetChassis(macA, macB)
    fun isLowConfidenceDefaultRouterSsid(ssid: String?): Boolean = KokohoHardwareSignatures.isLowConfidenceDefaultRouterSsid(ssid)
    fun isHighValueUnitSsid(ssid: String?): Boolean = KokohoHardwareSignatures.isHighValueUnitSsid(ssid)
    fun isFlockCamera(macOrKey: String?, labelOrName: String?): Boolean = KokohoHardwareSignatures.isFlockCamera(macOrKey, labelOrName)
    fun isDjiConsumerHandheld(mac: String?, ssidOrName: String?, vendor: String? = null): Boolean = KokohoHardwareSignatures.isDjiConsumerHandheld(mac, ssidOrName, vendor)
    fun isNonFlockIgnoredInfraOrRetail(mac: String, ssidOrName: String?, vendor: String? = null): Boolean = KokohoHardwareSignatures.isNonFlockIgnoredInfraOrRetail(mac, ssidOrName, vendor)
    fun isIgnoredInfrastructureOrRetail(mac: String, ssidOrName: String?, vendor: String? = null): Boolean = KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail(mac, ssidOrName, vendor)
    fun isTierBInvestigativeOuiOnly(mac: String): Boolean = KokohoHardwareSignatures.isTierBInvestigativeOuiOnly(mac)
    fun invalidateSignatureMemoCaches() = KokohoHardwareSignatures.invalidateSignatureMemoCaches()
    fun matchOui(mac: String, ssidOrName: String? = null): FleetOuiSig? = KokohoHardwareSignatures.matchOui(mac, ssidOrName)
    fun isTacticalOrRemoteIdDrone(
        mac: String,
        ssidOrName: String?,
        vendor: String?,
        hasRemoteId: Boolean
    ): Boolean = KokohoHardwareSignatures.isTacticalOrRemoteIdDrone(mac, ssidOrName, vendor, hasRemoteId)
    fun matchOuiOrSsid(
        mac: String,
        ssid: String?,
        vendor: String?,
        hasRemoteId: Boolean = false
    ): Pair<KokohoAgency, String>? = KokohoHardwareSignatures.matchOuiOrSsid(mac, ssid, vendor, hasRemoteId)
    fun isStaticBaselineRouter(context: Context?, mac: String, lat: Double? = null, lon: Double? = null): Boolean = KokohoHardwareSignatures.isStaticBaselineRouter(context, mac, lat, lon)
    fun isAxonNetworksConsumerRouter(mac: String, nameOrSsid: String?, vendor: String?): Boolean = KokohoHardwareSignatures.isAxonNetworksConsumerRouter(mac, nameOrSsid, vendor)
    fun isPatrolMdtDevice(mac: String, nameOrSsid: String?, vendor: String?): Boolean = KokohoHardwareSignatures.isPatrolMdtDevice(mac, nameOrSsid, vendor)
    fun isRandomStaticBleMac(mac: String): Boolean = KokohoHardwareSignatures.isRandomStaticBleMac(mac)
    fun isDesktopOrRetailZebraPrinter(nameOrSsid: String?, vendor: String? = null): Boolean = KokohoHardwareSignatures.isDesktopOrRetailZebraPrinter(nameOrSsid, vendor)
    fun isRetailStoreBleOrWifiName(nameOrSsid: String?): Boolean = KokohoHardwareSignatures.isRetailStoreBleOrWifiName(nameOrSsid)
    fun isRetailZebraClusterMember(
        mac: String,
        nameOrSsid: String?,
        localDevices: Collection<org.tucsoncommunity.kokoho.service.DeviceRegistry.Snapshot>,
        hasColocatedFleetRouter: Boolean = false
    ): Boolean = KokohoHardwareSignatures.isRetailZebraClusterMember(mac, nameOrSsid, localDevices, hasColocatedFleetRouter)
    fun classifyBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): BleTacticalKind? = KokohoHardwareSignatures.classifyBleTacticalPayload(advert)
    fun matchesBleTacticalPayload(advert: org.tucsoncommunity.kokoho.detect.Advert?): Boolean = KokohoHardwareSignatures.matchesBleTacticalPayload(advert)
    fun isZebraCitationPrinter(mac: String, nameOrSsid: String?, vendor: String?): Boolean = KokohoHardwareSignatures.isZebraCitationPrinter(mac, nameOrSsid, vendor)
    fun isAxonOrAgencyAgnosticAccessory(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = KokohoHardwareSignatures.isAxonOrAgencyAgnosticAccessory(mac, nameOrSsid, vendor, advert)
    fun isHiddenWifiAxonOuiInfra(
        mac: String,
        source: org.tucsoncommunity.kokoho.detect.Advert.Source?,
        nameOrSsid: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        sources: Set<org.tucsoncommunity.kokoho.detect.Advert.Source> = emptySet(),
        uptimeMs: Long? = null,
        isStationary: Boolean = false
    ): Boolean = KokohoHardwareSignatures.isHiddenWifiAxonOuiInfra(
        mac = mac,
        source = source,
        nameOrSsid = nameOrSsid,
        advert = advert,
        sources = sources,
        uptimeMs = uptimeMs,
        isStationary = isStationary
    )
    fun isCompanionKitDevice(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = KokohoHardwareSignatures.isCompanionKitDevice(mac, nameOrSsid, vendor, advert)
    fun inferCapabilitiesFromEvidence(facets: List<String>, details: List<String>): List<String> = KokohoHardwareSignatures.inferCapabilitiesFromEvidence(facets, details)
    fun isRelevantBleOrWifiCandidate(
        mac: String,
        nameOrSsid: String?,
        vendor: String?,
        hasRemoteId: Boolean,
        isBleTrackerPayload: Boolean,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = KokohoHardwareSignatures.isRelevantBleOrWifiCandidate(mac, nameOrSsid, vendor, hasRemoteId, isBleTrackerPayload, advert)
    fun matchInvestigativeMac(context: Context?, mac: String, ssidOrName: String? = null): InvestigativeMacPrefix? = KokohoHardwareSignatures.matchInvestigativeMac(context, mac, ssidOrName)
    fun matchInvestigativeRfRange(context: Context?, hz: Long): InvestigativeRfRange? = KokohoHardwareSignatures.matchInvestigativeRfRange(context, hz)
    fun classifySignalTier(
        context: Context?,
        macOrFacet: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        freqHz: Long? = null,
        snrDb: Int? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null,
        hasRemoteId: Boolean = false
    ): WatchlistTier = KokohoHardwareSignatures.classifySignalTier(context, macOrFacet, ssidOrName, vendor, freqHz, snrDb, advert, hasRemoteId)
    fun isTierBInvestigativeCandidate(
        context: Context?,
        mac: String,
        ssidOrName: String? = null,
        vendor: String? = null,
        advert: org.tucsoncommunity.kokoho.detect.Advert? = null
    ): Boolean = KokohoHardwareSignatures.isTierBInvestigativeCandidate(context, mac, ssidOrName, vendor, advert)

    // ---- Facade Delegates -> KokohoMacIntelStore ----

    fun parseMacOuiAndNic(rawMacOrFacet: String): Triple<String, Long, String>? = KokohoMacIntelStore.parseMacOuiAndNic(rawMacOrFacet)
    fun mergeRemoteMacIntel(
        context: Context,
        macs: List<LearnedMacIntel>,
        blocks: List<LearnedMacBlock>
    ) = KokohoMacIntelStore.mergeRemoteMacIntel(context, macs, blocks)
    fun recordLocalMacCorroboration(
        context: Context?,
        mac: String,
        agency: KokohoAgency,
        label: String,
        isCorroborated: Boolean,
        capabilities: List<String> = emptyList(),
        ssidHint: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) = KokohoMacIntelStore.recordLocalMacCorroboration(context, mac, agency, label, isCorroborated, capabilities, ssidHint, nowMs)
    fun lookupMacIntel(context: Context?, mac: String): LearnedMacIntel? = KokohoMacIntelStore.lookupMacIntel(context, mac)
    fun lookupAssignedMacBlock(context: Context?, mac: String): LearnedMacBlock? = KokohoMacIntelStore.lookupAssignedMacBlock(context, mac)

    // ---- Facade Delegates -> KokohoTpmsRegistry ----

    fun canonicalTpmsFacetKey(raw: String): String? = KokohoTpmsRegistry.canonicalTpmsFacetKey(raw)
    fun canonicalFacetKey(raw: String): String = KokohoTpmsRegistry.canonicalFacetKey(raw)
    fun clearTpmsStateForTest(context: Context?) = KokohoTpmsRegistry.clearTpmsStateForTest(context)
    fun isOwnOrAmbientTpms(context: Context?, rawFacetKey: String): Boolean = KokohoTpmsRegistry.isOwnOrAmbientTpms(context, rawFacetKey)
    fun isOwnVehicleTpms(context: Context?, rawFacetKey: String): Boolean = KokohoTpmsRegistry.isOwnVehicleTpms(context, rawFacetKey)
    fun markOwnVehicleTpms(
        context: Context?,
        rawFacetKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) = KokohoTpmsRegistry.markOwnVehicleTpms(context, rawFacetKey, nowMs)
    fun observeTpmsAmbient(
        context: Context?,
        rawFacetKey: String,
        lat: Double?,
        lon: Double?,
        hasNearbyAgent: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) = KokohoTpmsRegistry.observeTpmsAmbient(context, rawFacetKey, lat, lon, hasNearbyAgent, nowMs)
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
    ): LearnedTpmsIntel? = KokohoTpmsRegistry.recordTpmsAgentCorroboration(context, reading, entityUuid, agency, label, lat, lon, witnessVerified, nowMs)
    fun isTpmsVerifiedAgentChassis(context: Context?, intel: LearnedTpmsIntel): Boolean = KokohoTpmsRegistry.isTpmsVerifiedAgentChassis(context, intel)
    fun lookupVerifiedAgentTpms(context: Context?, rawFacetKey: String): LearnedTpmsIntel? = KokohoTpmsRegistry.lookupVerifiedAgentTpms(context, rawFacetKey)
    fun hasVerifiedAgentTpms(context: Context?): Boolean = KokohoTpmsRegistry.hasVerifiedAgentTpms(context)
    fun purgePoisonedWitnessTpmsClamps(context: Context): Int = KokohoTpmsRegistry.purgePoisonedWitnessTpmsClamps(context)

    // ---- Facade Delegates -> KokohoTitleFormatter ----

    fun hasConfirmingReport(witness: WitnessReportRecord?): Boolean = KokohoTitleFormatter.hasConfirmingReport(witness)
    fun isExactEvidenceConfirmed(
        threat: EvaluatedThreat,
        witness: WitnessReportRecord? = null
    ): Boolean = KokohoTitleFormatter.isExactEvidenceConfirmed(threat, witness)
    fun epistemicPrefix(
        confidence: Int,
        witness: WitnessReportRecord? = null,
        hasExplicitAgencySsid: Boolean = false,
        evidenceConfirmedBefore: Boolean = false
    ): String = KokohoTitleFormatter.epistemicPrefix(confidence, witness, hasExplicitAgencySsid, evidenceConfirmedBefore)
    fun tacticalAgencyShortLabel(agency: KokohoAgency): String = KokohoTitleFormatter.tacticalAgencyShortLabel(agency)
    fun resolveRegionalAgencyShortLabel(
        agency: KokohoAgency,
        evidenceText: String = "",
        lat: Double? = null,
        lon: Double? = null
    ): String = KokohoTitleFormatter.resolveRegionalAgencyShortLabel(agency, evidenceText, lat, lon)
    fun extractVehicleMakeFromFacets(
        facets: Iterable<String>,
        details: Iterable<String> = emptyList(),
        derivedMake: String? = null
    ): String? = KokohoTitleFormatter.extractVehicleMakeFromFacets(facets, details, derivedMake)
    fun formatHighestOrderTitle(
        threat: EvaluatedThreat,
        witness: WitnessReportRecord? = null
    ): String = KokohoTitleFormatter.formatHighestOrderTitle(threat, witness)
    fun formatIdentityWithCapabilities(
        baseLabel: String,
        witness: WitnessReportRecord?,
        capabilities: List<String>
    ): String = KokohoTitleFormatter.formatIdentityWithCapabilities(baseLabel, witness, capabilities)
    fun describeEvidenceOntologically(
        context: Context?,
        facetKey: String,
        badgeOrSnap: Any? = null,
        rfEntry: org.tucsoncommunity.kokoho.sdr.RadioLog.Entry? = null
    ): OntologicalEvidenceDescription = KokohoTitleFormatter.describeEvidenceOntologically(context, facetKey, badgeOrSnap, rfEntry)
}
