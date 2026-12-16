package org.tucsoncommunity.kokoho.posture

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * By-reference declarative ontology v3 evidence record compiled by `kokoho-graph` or Hub.
 * Carries a typed `ref_id` (e.g. `"evid:wifi_fleet_router"`) and observed structured `slots`
 * rendered generically by `kokoho_ontology.json` v3.
 */
data class EvidenceRefRecord(
    @SerializedName("ref_id") val refId: String = "",
    @SerializedName("facet_key") val facetKey: String = "",
    @SerializedName("tier") val tier: String = "1",
    @SerializedName("slots") val slots: Map<String, String> = emptyMap()
) {
    val tierInt: Int
        get() {
            val clean = ((tier as String?) ?: "").trim()
            clean.toIntOrNull()?.let { return it.coerceAtLeast(1) }
            return if (clean.equals("SECONDARY", ignoreCase = true) ||
                clean.equals("TIER_2", ignoreCase = true)
            ) 2 else 1
        }

    fun normalized(): EvidenceRefRecord = copy(
        refId = (refId as String?) ?: "",
        facetKey = (facetKey as String?) ?: "",
        tier = ((tier as String?) ?: "").ifBlank { "1" },
        slots = slots ?: emptyMap()
    )
}

/**
 * Input payload for single-source elevation-aware `FlightPhase` evaluation in `kokoho-graph`.
 */
data class FlightPhaseInput(
    @SerializedName("lat") val lat: Double = 0.0,
    @SerializedName("lon") val lon: Double = 0.0,
    @SerializedName("alt_msl_ft") val altMslFt: Double? = null,
    @SerializedName("alt_baro_is_ground") val altBaroIsGround: Boolean = false,
    @SerializedName("gs_kt") val gsKt: Double? = null,
    @SerializedName("icao_type") val icaoType: String? = null,
    @SerializedName("airframe_desc") val airframeDesc: String? = null,
    @SerializedName("emitter_category") val emitterCategory: String? = null,
    @SerializedName("was_recently_airborne") val wasRecentlyAirborne: Boolean = false,
    @SerializedName("is_orbiting") val isOrbiting: Boolean = false,
    @SerializedName("is_comb_grid") val isCombGrid: Boolean = false
)

/**
 * Output of single-source elevation-aware `FlightPhase` evaluation from `kokoho-graph`.
 */
data class FlightPhaseAssessment(
    @SerializedName("phase") val phase: String = "TRANSIT",
    @SerializedName("airframe_envelope") val airframeEnvelope: String = "UNKNOWN",
    @SerializedName("alt_agl_ft") val altAglFt: Double? = null,
    @SerializedName("ground_elev_ft") val groundElevFt: Double = 0.0,
    @SerializedName("inside_apron") val insideApron: Boolean = false,
    @SerializedName("nearest_apron_ident") val nearestApronIdent: String? = null,
    @SerializedName("should_discard_grounded") val shouldDiscardGrounded: Boolean = false,
    @SerializedName("behavior_summary_en") val behaviorSummaryEn: String = "In transit",
    @SerializedName("behavior_summary_es") val behaviorSummaryEs: String = "En transito"
) {
    fun normalized(): FlightPhaseAssessment = copy(
        phase = ((phase as String?) ?: "").ifBlank { "TRANSIT" },
        airframeEnvelope = ((airframeEnvelope as String?) ?: "").ifBlank { "UNKNOWN" },
        behaviorSummaryEn = ((behaviorSummaryEn as String?) ?: "").ifBlank { "In transit" },
        behaviorSummaryEs = ((behaviorSummaryEs as String?) ?: "").ifBlank { "En transito" }
    )

    fun behaviorSummary(isSpanish: Boolean): String =
        if (isSpanish) behaviorSummaryEs else behaviorSummaryEn
}

/**
 * Structured Derived Entity Resolution card rendered directly above `Submit Report`
 * across Android Entity Details, Map selection footer, and Hub `/app`.
 */
data class DerivedEntityCardInfo(
    @SerializedName("what_resolution") val whatResolution: String = "",
    @SerializedName("who_resolution") val whoResolution: String = "",
    @SerializedName("what_ref") val whatRef: String = "",
    @SerializedName("who_ref") val whoRef: String = "",
    @SerializedName("subject_kind_hint") val subjectKindHint: String = "",
    @SerializedName("agency_pills_hint") val agencyPillsHint: List<String> = emptyList(),
    @SerializedName("derived_make") val derivedMake: String? = null,
    @SerializedName("derived_model") val derivedModel: String? = null,
    @SerializedName("derived_identifier") val derivedIdentifier: String? = null,
    @SerializedName("derived_callsign") val derivedCallsign: String? = null,
    @SerializedName("derived_icao_type") val derivedIcaoType: String? = null,
    @SerializedName("derived_owner") val derivedOwner: String? = null,
    @SerializedName("kinematic_state") val kinematicState: String = "Active",
    @SerializedName("affirming_emitters_count") val affirmingEmittersCount: Int = 1,
    @SerializedName("affirming_summary") val affirmingSummary: String = "",
    @SerializedName("constituent_emitter_keys") val constituentEmitterKeys: List<String> = emptyList(),
    @SerializedName("evidence_descriptors") val evidenceDescriptors: List<KokohoGraphBridge.EvidenceDescriptor> = emptyList(),
    @SerializedName("evidence_refs") val evidenceRefs: List<EvidenceRefRecord> = emptyList(),
    @SerializedName("ontology_tags") val ontologyTags: List<String> = emptyList()
) {
    fun normalized(): DerivedEntityCardInfo = copy(
        whatResolution = (whatResolution as String?) ?: "",
        whoResolution = (whoResolution as String?) ?: "",
        whatRef = (whatRef as String?) ?: "",
        whoRef = (whoRef as String?) ?: "",
        subjectKindHint = ((subjectKindHint as String?) ?: "").trim(),
        agencyPillsHint = agencyPillsHint ?: emptyList(),
        kinematicState = ((kinematicState as String?) ?: "").ifBlank { "Active" },
        affirmingEmittersCount = affirmingEmittersCount.coerceAtLeast(1),
        affirmingSummary = (affirmingSummary as String?) ?: "",
        constituentEmitterKeys = constituentEmitterKeys ?: emptyList(),
        evidenceDescriptors = (evidenceDescriptors ?: emptyList()).map { it.normalized() },
        evidenceRefs = (evidenceRefs ?: emptyList()).map { it.normalized() },
        ontologyTags = ontologyTags ?: emptyList()
    )
}

/**
 * Multi-unit tactical operation rollup surfaced by `kokoho-graph` or `/v1/state`.
 */
data class SurfacedOperationInfo(
    @SerializedName("operation_id") val operationId: String = "",
    @SerializedName("umbrella_who") val umbrellaWho: String = "FEDERAL",
    @SerializedName("lead_agency_code") val leadAgencyCode: String = "DHS_ICE",
    @SerializedName("headline") val headline: String = "",
    @SerializedName("tally_line") val tallyLine: String = "",
    @SerializedName("member_entity_uuids") val memberEntityUuids: List<String> = emptyList(),
    @SerializedName("center_lat") val centerLat: Double = 0.0,
    @SerializedName("center_lon") val centerLon: Double = 0.0,
    @SerializedName("radius_m") val radiusM: Double = 150.0,
    @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L
) {
    val entityUuids: List<String> get() = memberEntityUuids ?: emptyList()
    val agencyCodes: List<String>
        get() = listOfNotNull(
            leadAgencyCode.takeIf { it.isNotBlank() },
            umbrellaWho.takeIf { it.isNotBlank() }
        ).distinct()

    fun normalized(): SurfacedOperationInfo = copy(
        memberEntityUuids = memberEntityUuids ?: emptyList()
    )
}

/**
 * Thread-safe singleton and session bridge over [KokohoGraphNative], serializing `Observation`
 * batches and parsing `GraphDelta` + `GraphSnapshot` (`entities`, `active_operations`, `plate_assets`).
 */
object KokohoGraphBridge {

    object EmitterKind {
        const val FLEET_ROUTER = "FLEET_ROUTER"
        const val WIFI_AP = "WIFI_AP"
        const val BLE_BEACON = "BLE_BEACON"
        const val BODYCAM = "BODYCAM"
        const val PORTABLE_RADIO = "PORTABLE_RADIO"
        const val TPMS_SENSOR = "TPMS_SENSOR"
        const val LICENSE_PLATE = "LICENSE_PLATE"
        const val UAS_BEACON = "UAS_BEACON"
        const val UAS_CONTROLLER = "UAS_CONTROLLER"
        const val AIRCRAFT_TRANSPONDER = "AIRCRAFT_TRANSPONDER"
        const val WITNESS_REPORT = "WITNESS_REPORT"
        const val FACILITY_ANCHOR = "FACILITY_ANCHOR"
    }

    data class Observation(
        @SerializedName("timestamp_ms") val timestampMs: Long = 0L,
        @SerializedName("emitter_key") val emitterKey: String = "",
        @SerializedName("emitter_kind") val emitterKind: String = EmitterKind.WIFI_AP,
        @SerializedName("lat") val lat: Double? = null,
        @SerializedName("lon") val lon: Double? = null,
        @SerializedName("alt_m") val altM: Double? = null,
        @SerializedName("uncertainty_m") val uncertaintyM: Double? = null,
        @SerializedName("rssi_dbm") val rssiDbm: Int? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("observer_lat") val observerLat: Double? = null,
        @SerializedName("observer_lon") val observerLon: Double? = null,
        @SerializedName("ssid") val ssid: String? = null,
        @SerializedName("label_hint") val labelHint: String? = null,
        @SerializedName("claimed_who") val claimedWho: String? = null,
        @SerializedName("claimed_what") val claimedWhat: String? = null,
        @SerializedName("exact_unit_id") val exactUnitId: String? = null,
        @SerializedName("exact_agency_code") val exactAgencyCode: String? = null,
        @SerializedName("make_model") val makeModel: String? = null,
        @SerializedName("identifier") val identifier: String? = null,
        @SerializedName("is_stationary_hint") val isStationaryHint: Boolean = false,
        @SerializedName("is_circling") val isCircling: Boolean = false,
        @SerializedName("is_false_positive") val isFalsePositive: Boolean = false,
        @SerializedName("is_validator_confirmed") val isValidatorConfirmed: Boolean = false,
        @SerializedName("device_type_hint") val deviceTypeHint: String? = null,
        @SerializedName("uptime_ms") val uptimeMs: Long? = null,
        @SerializedName("is_open_wifi") val isOpenWifi: Boolean = false,
        @SerializedName("observer_speed_mps") val observerSpeedMps: Double? = null,
        @SerializedName("rf_role") val rfRole: String? = null,
        @SerializedName("rf_repeat_flag") val rfRepeatFlag: Boolean = false,
        @SerializedName("rf_span_m") val rfSpanM: Double? = null,
        @SerializedName("rf_dynamic_range_db") val rfDynamicRangeDb: Int? = null,
        @SerializedName("rf_p25_verified") val rfP25Verified: Boolean? = null,
        @SerializedName("adapter_source") val adapterSource: String? = null,
        @SerializedName("epoch_id") val epochId: Long? = if (timestampMs > 0L) timestampMs / 10_000L else null,
        @SerializedName("aircraft_tail") val aircraftTail: String? = null,
        @SerializedName("aircraft_hex") val aircraftHex: String? = null,
        @SerializedName("aircraft_icao_type") val aircraftIcaoType: String? = null,
        @SerializedName("aircraft_make") val aircraftMake: String? = null,
        @SerializedName("aircraft_model") val aircraftModel: String? = null,
        @SerializedName("aircraft_owner") val aircraftOwner: String? = null
    )

    data class EpochCheckpoint(
        @SerializedName("checkpoint_id") val checkpointId: String = "",
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("epoch_id") val epochId: Long = 0L,
        @SerializedName("what_code") val whatCode: String = "EQUIPPED_VEHICLE",
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("category") val category: String = "",
        @SerializedName("display_title") val displayTitle: String = "",
        @SerializedName("label") val label: String = "",
        @SerializedName("lat") val lat: Double? = null,
        @SerializedName("lon") val lon: Double? = null,
        @SerializedName("sigma_m") val sigmaM: Double? = null,
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double? = null,
        @SerializedName("min_uncertainty_radius_m") val minUncertaintyRadiusM: Double? = null,
        @SerializedName("live_drift_radius_m") val liveDriftRadiusM: Double? = null,
        @SerializedName("observer_count") val observerCount: Int = 1,
        @SerializedName("external_observer_count") val externalObserverCount: Int? = null,
        @SerializedName("primary_facet_key") val primaryFacetKey: String = "",
        @SerializedName("constituent_emitter_keys") val constituentEmitterKeys: List<String> = emptyList(),
        @SerializedName("facets") val facets: List<String> = emptyList(),
        @SerializedName("active_plate") val activePlate: String? = null,
        @SerializedName("updated_at_ms") val updatedAtMs: Long = 0L,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo? = null,
        @SerializedName("spatial_resolution") val spatialResolution: SpatialResolution = SpatialResolution.OBSERVER_RING,
        @SerializedName("observer_regime") val observerRegime: String? = null,
        @SerializedName("threat_level") val threatLevel: Int = 1,
        @SerializedName("is_intelligence_only") val isIntelligenceOnly: Boolean = false,
        @SerializedName("motion_corridor") val motionCorridor: MotionCorridorDto? = null
    ) {
        val resolvedSpatialResolution: SpatialResolution
            get() = (spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING
        val resolvedThreatLevel: Int
            get() = if (threatLevel in 1..5) threatLevel else 1
        val resolvedUuid: String
            get() = entityUuid.ifBlank { checkpointId }
        val resolvedAgencyCode: String
            get() = agencyCode.takeIf { it.isNotBlank() && !it.equals("UNKNOWN", ignoreCase = true) }
                ?: category.ifBlank { agencyCode }
        val resolvedTitle: String
            get() = displayTitle.ifBlank { label }
        val resolvedSigmaM: Double
            get() = (sigmaM ?: uncertaintyRadiusM ?: 180.0).coerceAtLeast(10.0)
        val resolvedTimestampMs: Long
            get() = maxOf(updatedAtMs, lastSeenMs, epochId * 10_000L)
        val resolvedExternalObserverCount: Int
            get() = externalObserverCount ?: (observerCount - 1).coerceAtLeast(0)
        fun allFacetKeys(): List<String> =
            (listOf(primaryFacetKey) + (constituentEmitterKeys ?: emptyList()) + (facets ?: emptyList()))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()

        internal fun toNativeCollapsedPayload(): NativeCollapsedCheckpointPayload =
            NativeCollapsedCheckpointPayload(
                entityUuid = resolvedUuid,
                canonicalFacets = allFacetKeys(),
                ackedEpoch = if (epochId > 0L) epochId else (resolvedTimestampMs / 10_000L),
                whatCode = whatCode.ifBlank { "EQUIPPED_VEHICLE" },
                whoCode = resolvedAgencyCode,
                agencyCode = resolvedAgencyCode,
                displayTitle = resolvedTitle,
                bDU = listOf(0.85f, 0.0f, 0.15f),
                immModeProbs = listOf(0.45f, 0.35f, 0.20f),
                lat = lat,
                lon = lon,
                uncertaintyM = resolvedSigmaM,
                externalObserverCount = resolvedExternalObserverCount.coerceAtLeast(0),
                spatialResolution = resolvedSpatialResolution,
                threatLevel = resolvedThreatLevel
            )
    }

    internal data class NativeCollapsedCheckpointPayload(
        @SerializedName("entity_uuid") val entityUuid: String,
        @SerializedName("canonical_facets") val canonicalFacets: List<String>,
        @SerializedName("acked_epoch") val ackedEpoch: Long,
        @SerializedName("what_code") val whatCode: String,
        @SerializedName("who_code") val whoCode: String,
        @SerializedName("agency_code") val agencyCode: String,
        @SerializedName("display_title") val displayTitle: String,
        @SerializedName("b_d_u") val bDU: List<Float>,
        @SerializedName("imm_mode_probs") val immModeProbs: List<Float>,
        @SerializedName("lat") val lat: Double?,
        @SerializedName("lon") val lon: Double?,
        @SerializedName("uncertainty_m") val uncertaintyM: Double,
        @SerializedName("external_observer_count") val externalObserverCount: Int,
        @SerializedName("spatial_resolution") val spatialResolution: SpatialResolution,
        @SerializedName("threat_level") val threatLevel: Int
    )

    data class EncounterSlice(
        @SerializedName("slice_start_ms") val sliceStartMs: Long = 0L,
        @SerializedName("slice_end_ms") val sliceEndMs: Long = 0L,
        @SerializedName("lat") val lat: Double = 0.0,
        @SerializedName("lon") val lon: Double = 0.0,
        @SerializedName("plausibility_radius_m") val plausibilityRadiusM: Double = 60.0,
        @SerializedName("weight") val weight: Double = 1.0,
        @SerializedName("peak_signal_db") val peakSignalDb: Int = -90,
        @SerializedName("sample_count") val sampleCount: Int = 1
    )

    data class LearnedRepeater(
        @SerializedName("freq_mhz") val freqMhz: Double = 0.0,
        @SerializedName("est_lat") val estLat: Double = 0.0,
        @SerializedName("est_lon") val estLon: Double = 0.0,
        @SerializedName("span_m") val spanM: Double = 0.0,
        @SerializedName("peak_snr_db") val peakSnrDb: Int = 0,
        @SerializedName("sample_count") val sampleCount: Int = 0,
        @SerializedName("repeat_hits") val repeatHits: Int = 0
    )

    data class AirborneRfCue(
        @SerializedName("emitter_key") val emitterKey: String = "",
        @SerializedName("freq_mhz") val freqMhz: Double = 0.0,
        @SerializedName("agency_code") val agencyCode: String = "DHS_AMO",
        @SerializedName("label") val label: String = "",
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("observer_lat") val observerLat: Double? = null,
        @SerializedName("observer_lon") val observerLon: Double? = null,
        @SerializedName("snr_db") val snrDb: Int? = null,
        @SerializedName("correlated_aircraft_uuid") val correlatedAircraftUuid: String? = null
    )

    data class PlateMountSpan(
        @SerializedName("vehicle_entity_uuid") val vehicleEntityUuid: String = "",
        @SerializedName("vehicle_unit_uuid") val vehicleUnitUuid: String? = null,
        @SerializedName("make_model") val makeModel: String? = null,
        @SerializedName("first_seen_ms") val firstSeenMs: Long = 0L,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L
    )

    data class MintedPlateAsset(
        @SerializedName("plate_asset_uuid") val plateAssetUuid: String = "",
        @SerializedName("plate_state") val plateState: String? = null,
        @SerializedName("plate_number") val plateNumber: String = "",
        @SerializedName("is_partial") val isPartial: Boolean = false,
        @SerializedName("attested_agency_code") val attestedAgencyCode: String? = null,
        @SerializedName("mount_spans") val mountSpans: List<PlateMountSpan> = emptyList()
    ) {
        fun normalized(): MintedPlateAsset = copy(mountSpans = mountSpans ?: emptyList())
    }

    data class ContextualAffinity(
        @SerializedName("agency_code") val agencyCode: String = "",
        @SerializedName("weight") val weight: Float = 0f,
        @SerializedName("source_entity_uuid") val sourceEntityUuid: String = "",
        @SerializedName("edge_kind") val edgeKind: String = ""
    )

    data class DirectedRelationEdge(
        @SerializedName("from_uuid") val fromUuid: String = "",
        @SerializedName("to_uuid") val toUuid: String = "",
        @SerializedName("edge_kind") val edgeKind: String = "",
        @SerializedName("weight") val weight: Float = 0f,
        @SerializedName("distance_m") val distanceM: Double = 0.0,
        @SerializedName("dt_ms") val dtMs: Long = 0L,
        @SerializedName("velocity_coherence") val velocityCoherence: Float = 0.55f,
        @SerializedName("source_intrinsic_agency") val sourceIntrinsicAgency: String? = null,
        @SerializedName("promotes_agency") val promotesAgency: Boolean = false
    )

    data class CorridorSampleDto(
        @SerializedName("lat") val lat: Double = 0.0,
        @SerializedName("lon") val lon: Double = 0.0,
        @SerializedName("half_width_m") val halfWidthM: Float = 4.5f,
        @SerializedName("ts_ms") val tsMs: Long = 0L
    )

    data class MotionCorridorDto(
        @SerializedName("regime") val regime: String = "STATIONARY_PUCK",
        @SerializedName("samples") val samples: List<CorridorSampleDto> = emptyList(),
        @SerializedName("terminal_heading_deg") val terminalHeadingDeg: Float? = null
    )

    data class SurfacedEntity(
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("unit_uuid") val unitUuid: String? = null,
        @SerializedName("prior_unit_or_constellation_id") val priorUnitOrConstellationId: String? = null,
        @SerializedName("deployed_from_entity_uuid") val deployedFromEntityUuid: String? = null,
        @SerializedName("operation_id") val operationId: String? = null,
        @SerializedName("what_code") val whatCode: String = "UNKNOWN",
        @SerializedName("who_code") val whoCode: String = "UNKNOWN",
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("intrinsic_agency_code") val intrinsicAgencyCode: String = "",
        @SerializedName("contextual_affinities") val contextualAffinities: List<ContextualAffinity> = emptyList(),
        @SerializedName("what_confidence") val whatConfidence: Float = 0f,
        @SerializedName("who_confidence") val whoConfidence: Float = 0f,
        @SerializedName("threat_score") val threatScore: Float = 0f,
        @SerializedName("is_clamped") val isClamped: Boolean = false,
        @SerializedName("should_persist_ledger") val shouldPersistLedger: Boolean = false,
        @SerializedName("has_scene_corroboration") val hasSceneCorroboration: Boolean = false,
        @SerializedName("display_title") val displayTitle: String = "",
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo = DerivedEntityCardInfo(),
        @SerializedName("active_plate") val activePlate: String? = null,
        @SerializedName("prior_plates") val priorPlates: List<String> = emptyList(),
        @SerializedName("lat") val lat: Double? = null,
        @SerializedName("lon") val lon: Double? = null,
        @SerializedName("alt_m") val altM: Double? = null,
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double = 60.0,
        @SerializedName("min_uncertainty_radius_m") val minUncertaintyRadiusM: Double? = null,
        @SerializedName("live_drift_radius_m") val liveDriftRadiusM: Double? = null,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("is_circling") val isCircling: Boolean = false,
        @SerializedName("operator_lat") val operatorLat: Double? = null,
        @SerializedName("operator_lon") val operatorLon: Double? = null,
        @SerializedName("first_seen_ms") val firstSeenMs: Long = 0L,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("constellation_vec32") val constellationVec32: List<Float> = emptyList(),
        @SerializedName("recent_slices") val recentSlices: List<EncounterSlice> = emptyList(),
        @SerializedName("spatial_resolution") val spatialResolution: SpatialResolution = SpatialResolution.OBSERVER_RING,
        @SerializedName("observer_regime") val observerRegime: String? = null,
        @SerializedName("threat_level") val threatLevel: Int = 1,
        @SerializedName("is_intelligence_only") val isIntelligenceOnly: Boolean = false,
        @SerializedName("motion_corridor") val motionCorridor: MotionCorridorDto? = null
    ) {
        fun normalized(): SurfacedEntity = copy(
            intrinsicAgencyCode = ((intrinsicAgencyCode as String?) ?: "").ifBlank { agencyCode },
            contextualAffinities = contextualAffinities ?: emptyList(),
            derivedCard = (derivedCard ?: DerivedEntityCardInfo()).normalized(),
            priorPlates = priorPlates ?: emptyList(),
            minUncertaintyRadiusM = minUncertaintyRadiusM?.takeIf { it.isFinite() && it > 0.0 },
            liveDriftRadiusM = liveDriftRadiusM?.takeIf { it.isFinite() && it > 0.0 },
            constellationVec32 = constellationVec32 ?: emptyList(),
            recentSlices = recentSlices ?: emptyList(),
            spatialResolution = (spatialResolution as SpatialResolution?) ?: SpatialResolution.OBSERVER_RING,
            threatLevel = if (threatLevel in 1..5) threatLevel else 1
        )
    }

    data class EncounterRecord(
        @SerializedName("encounter_id") val encounterId: String = "",
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("unit_uuid") val unitUuid: String? = null,
        @SerializedName("prior_unit_or_constellation_id") val priorUnitOrConstellationId: String? = null,
        @SerializedName("constellation_vec32") val constellationVec32: List<Float> = emptyList(),
        @SerializedName("what_code") val whatCode: String = "UNKNOWN",
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("display_title") val displayTitle: String = "",
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo = DerivedEntityCardInfo(),
        @SerializedName("active_plate") val activePlate: String? = null,
        @SerializedName("prior_plates") val priorPlates: List<String> = emptyList(),
        @SerializedName("started_at_ms") val startedAtMs: Long = 0L,
        @SerializedName("ended_at_ms") val endedAtMs: Long = 0L,
        @SerializedName("simplified_polyline") val simplifiedPolyline: List<List<Double>> = emptyList(),
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double = 60.0,
        @SerializedName("operation_id") val operationId: String? = null
    ) {
        fun normalized(): EncounterRecord = copy(
            constellationVec32 = constellationVec32 ?: emptyList(),
            derivedCard = (derivedCard ?: DerivedEntityCardInfo()).normalized(),
            priorPlates = priorPlates ?: emptyList(),
            simplifiedPolyline = simplifiedPolyline ?: emptyList()
        )
    }

    data class GraphEvent(
        @SerializedName("kind") val kind: String = "",
        @SerializedName("entity_uuid") val entityUuid: String? = null,
        @SerializedName("what_code") val whatCode: String? = null,
        @SerializedName("agency_code") val agencyCode: String? = null,
        @SerializedName("display_title") val displayTitle: String? = null,
        @SerializedName("parent_entity_uuid") val parentEntityUuid: String? = null,
        @SerializedName("child_entity_uuid") val childEntityUuid: String? = null,
        @SerializedName("child_what_code") val childWhatCode: String? = null,
        @SerializedName("plate_asset_uuid") val plateAssetUuid: String? = null,
        @SerializedName("from_vehicle_uuid") val fromVehicleUuid: String? = null,
        @SerializedName("to_vehicle_uuid") val toVehicleUuid: String? = null,
        @SerializedName("encounter_id") val encounterId: String? = null
    )

    data class EvidenceDescriptor(
        @SerializedName("facet_key") val facetKey: String = "",
        @SerializedName("headline") val headline: String = "",
        @SerializedName("subtext") val subtext: String = "",
        @SerializedName("modality") val modality: String = "",
        @SerializedName("tier") val tier: Int = 1,
        @SerializedName("vendor") val vendor: String? = null,
        @SerializedName("ssid_or_alpha") val ssidOrAlpha: String? = null,
        @SerializedName("make_model") val makeModel: String? = null,
        @SerializedName("agency_hint") val agencyHint: String? = null,
        @SerializedName("weight") val weight: Float = 0.5f,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("peak_signal_db") val peakSignalDb: Int? = null,
        @SerializedName("ontology_tags") val ontologyTags: List<String> = emptyList()
    ) {
        val facet_key: String get() = facetKey
        val ssid_or_alpha: String? get() = ssidOrAlpha
        val make_model: String? get() = makeModel
        val agency_hint: String? get() = agencyHint
        val last_seen_ms: Long get() = lastSeenMs
        val peak_signal_db: Int? get() = peakSignalDb
        val ontology_tags: List<String> get() = ontologyTags

        fun normalized(): EvidenceDescriptor = copy(
            facetKey = (facetKey as String?) ?: "",
            headline = (headline as String?) ?: "",
            subtext = (subtext as String?) ?: "",
            modality = (modality as String?) ?: "",
            tier = if (tier <= 0) 1 else tier,
            ontologyTags = ontologyTags ?: emptyList()
        )
    }

    data class LocationSightingRecord(
        @SerializedName("sighting_id") val sightingId: String = "",
        @SerializedName("subject_key") val subjectKey: String = "",
        @SerializedName("entity_uuid") val entityUuid: String? = null,
        @SerializedName("facet_key") val facetKey: String? = null,
        @SerializedName("h3_res8") val h3Res8: Long = 0L,
        @SerializedName("lat") val lat: Double = 0.0,
        @SerializedName("lon") val lon: Double = 0.0,
        @SerializedName("uncertainty_m") val uncertaintyM: Double = 60.0,
        @SerializedName("seen_start_ms") val seenStartMs: Long = 0L,
        @SerializedName("seen_end_ms") val seenEndMs: Long = 0L,
        @SerializedName("peak_signal_db") val peakSignalDb: Int? = null,
        @SerializedName("what_code") val whatCode: String = "UNKNOWN",
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("supposition_pct") val suppositionPct: Int = 50,
        @SerializedName("semantic_summary") val semanticSummary: String = "",
        @SerializedName("co_present_facets") val coPresentFacets: List<String> = emptyList(),
        @SerializedName("ontology_tags") val ontologyTags: List<String> = emptyList()
    ) {
        val sighting_id: String get() = sightingId
        val subject_key: String get() = subjectKey
        val entity_uuid: String? get() = entityUuid
        val facet_key: String? get() = facetKey
        val h3_res8: Long get() = h3Res8
        val uncertainty_m: Double get() = uncertaintyM
        val seen_start_ms: Long get() = seenStartMs
        val seen_end_ms: Long get() = seenEndMs
        val peak_signal_db: Int? get() = peakSignalDb
        val what_code: String get() = whatCode
        val agency_code: String get() = agencyCode
        val supposition_pct: Int get() = suppositionPct
        val semantic_summary: String get() = semanticSummary
        val co_present_facets: List<String> get() = coPresentFacets
        val ontology_tags: List<String> get() = ontologyTags

        fun normalized(): LocationSightingRecord = copy(
            sightingId = (sightingId as String?) ?: "",
            subjectKey = (subjectKey as String?) ?: "",
            whatCode = ((whatCode as String?) ?: "").ifBlank { "UNKNOWN" },
            agencyCode = ((agencyCode as String?) ?: "").ifBlank { "UNKNOWN" },
            semanticSummary = (semanticSummary as String?) ?: "",
            coPresentFacets = coPresentFacets ?: emptyList(),
            ontologyTags = ontologyTags ?: emptyList()
        )
    }

    data class RelationEdgeRecord(
        @SerializedName("id_a") val idA: String = "",
        @SerializedName("id_b") val idB: String = "",
        @SerializedName("co_presence_llr") val coPresenceLlr: Float = 0f,
        @SerializedName("kinematic_corr") val kinematicCorr: Float = 0f,
        @SerializedName("shared_sightings") val sharedSightings: Int = 1,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("last_h3_res8") val lastH3Res8: Long = 0L,
        @SerializedName("relation_kind") val relationKind: String = "CO_PRESENT"
    ) {
        val id_a: String get() = idA
        val id_b: String get() = idB
        val co_presence_llr: Float get() = coPresenceLlr
        val kinematic_corr: Float get() = kinematicCorr
        val shared_sightings: Int get() = sharedSightings
        val last_seen_ms: Long get() = lastSeenMs
        val last_h3_res8: Long get() = lastH3Res8
        val relation_kind: String get() = relationKind

        fun normalized(): RelationEdgeRecord = copy(
            idA = (idA as String?) ?: "",
            idB = (idB as String?) ?: "",
            sharedSightings = sharedSightings.coerceAtLeast(1),
            relationKind = ((relationKind as String?) ?: "").ifBlank { "CO_PRESENT" }
        )
    }

    data class GraphDelta(
        @SerializedName("events") val events: List<GraphEvent> = emptyList(),
        @SerializedName("disconfirmed_entity_uuids") val disconfirmedEntityUuids: List<String> = emptyList(),
        @SerializedName("sealed_encounters") val sealedEncounters: List<EncounterRecord> = emptyList(),
        @SerializedName("baked_sightings") val bakedSightings: List<LocationSightingRecord> = emptyList(),
        @SerializedName("baked_relations") val bakedRelations: List<RelationEdgeRecord> = emptyList()
    ) {
        fun normalized(): GraphDelta = copy(
            events = events ?: emptyList(),
            disconfirmedEntityUuids = disconfirmedEntityUuids ?: emptyList(),
            sealedEncounters = (sealedEncounters ?: emptyList()).map { it.normalized() },
            bakedSightings = (bakedSightings ?: emptyList()).map { it.normalized() },
            bakedRelations = (bakedRelations ?: emptyList()).map { it.normalized() }
        )
    }

    data class GraphSnapshot(
        @SerializedName("now_ms") val nowMs: Long = 0L,
        @SerializedName("locale") val locale: String = "en",
        @SerializedName("entities") val entities: List<SurfacedEntity> = emptyList(),
        @SerializedName("active_operations") val activeOperations: List<SurfacedOperationInfo> = emptyList(),
        @SerializedName("directed_edges") val directedEdges: List<DirectedRelationEdge> = emptyList(),
        @SerializedName("plate_assets") val plateAssets: List<MintedPlateAsset> = emptyList(),
        @SerializedName("submerged_emitter_count") val submergedEmitterCount: Int = 0,
        @SerializedName("learned_repeaters") val learnedRepeaters: List<LearnedRepeater> = emptyList(),
        @SerializedName("airborne_rf_cues") val airborneRfCues: List<AirborneRfCue> = emptyList()
    ) {
        fun normalized(): GraphSnapshot = copy(
            entities = (entities ?: emptyList()).map { it.normalized() },
            activeOperations = (activeOperations ?: emptyList()).map { it.normalized() },
            directedEdges = directedEdges ?: emptyList(),
            plateAssets = (plateAssets ?: emptyList()).map { it.normalized() },
            learnedRepeaters = learnedRepeaters ?: emptyList(),
            airborneRfCues = airborneRfCues ?: emptyList()
        )
    }

    /**
     * Scoped graph handle for isolated replay or JUnit tests without mutating the process singleton.
     */
    class Session internal constructor(private var handle: Long) : Closeable {
        val isValid: Boolean get() = handle != 0L

        @Synchronized
        fun reset() {
            if (handle != 0L) {
                KokohoGraphNative.nativeReset(handle)
            }
        }

        @Synchronized
        fun ingest(observation: Observation, nowMs: Long = observation.timestampMs): GraphDelta =
            ingestBatch(listOf(observation), nowMs)

        @Synchronized
        fun ingestBatch(observations: List<Observation>, nowMs: Long): GraphDelta {
            if (handle == 0L || observations.isEmpty()) return GraphDelta()
            val payload = gson.toJson(observations)
            val raw = KokohoGraphNative.nativeIngestBatchJson(handle, payload, nowMs)
            return parseDelta(raw)
        }

        @Synchronized
        fun tick(nowMs: Long): GraphDelta {
            if (handle == 0L) return GraphDelta()
            val raw = KokohoGraphNative.nativeTickJson(handle, nowMs)
            return parseDelta(raw)
        }

        @Synchronized
        fun snapshot(nowMs: Long, locale: String = "en"): GraphSnapshot {
            if (handle == 0L) return GraphSnapshot(nowMs = nowMs, locale = locale)
            val raw = KokohoGraphNative.nativeSnapshotJson(handle, nowMs, locale.ifBlank { "en" })
            return parseSnapshot(raw, nowMs, locale)
        }

        @Synchronized
        fun reconcileCheckpoints(
            checkpointsJson: String,
            unackedObsJson: String = "[]",
            nowMs: Long = System.currentTimeMillis()
        ): GraphDelta? {
            if (handle == 0L) return null
            val raw = KokohoGraphNative.reconcileCheckpointsJsonSafe(handle, checkpointsJson, unackedObsJson, nowMs)
                ?: return null
            return parseDelta(raw)
        }

        @Synchronized
        fun loadClutterBin(bytes: ByteArray): Boolean {
            if (handle == 0L || bytes.isEmpty()) return false
            return KokohoGraphNative.loadClutterBinSafe(handle, bytes)
        }

        @Synchronized
        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                KokohoGraphNative.nativeDestroy(h)
            }
        }
    }

    private data class IngestedObsStamp(
        val timestampMs: Long,
        val stateSignature: String
    )

    private val gson = Gson()
    private val lock = Any()
    private var singletonHandle: Long = 0L
    private val ingestedStamps = ConcurrentHashMap<String, IngestedObsStamp>()

    val isNativeAvailable: Boolean
        get() = KokohoGraphNative.isAvailable

    fun hasIngestedRouterGroup(groupKey: String): Boolean {
        val targetGroup = KokohoSignatures.routerRadioGroupKey(groupKey)
        return ingestedStamps.keys.any { k ->
            val rawMac = k.removePrefix("HW:MAC:")
            rawMac.length == 17 && rawMac.count { it == ':' } == 5 &&
                KokohoSignatures.routerRadioGroupKey(rawMac) == targetGroup
        }
    }

    fun newSession(): Session {
        val loaded = KokohoGraphNative.ensureLoaded()
        if (loaded) {
            org.tucsoncommunity.kokoho.KokohoApp.appContext?.let { app ->
                runCatching { C123ModelPackManager.ensureCachedPackLoaded(app) }
            }
        }
        val h = if (loaded) KokohoGraphNative.nativeCreate() else 0L
        return Session(h)
    }

    private fun ensureSingletonHandleLocked(): Long {
        if (singletonHandle != 0L) return singletonHandle
        if (!KokohoGraphNative.ensureLoaded()) return 0L
        org.tucsoncommunity.kokoho.KokohoApp.appContext?.let { app ->
            runCatching { C123ModelPackManager.ensureCachedPackLoaded(app) }
        }
        singletonHandle = KokohoGraphNative.nativeCreate()
        return singletonHandle
    }

    @Volatile
    private var clutterSeedAttempted = false

    @Volatile
    internal var lastIngestedBatchForTest: List<Observation> = emptyList()

    private val reconciledCheckpointStamps = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun reset() {
        synchronized(lock) {
            ingestedStamps.clear()
            reconciledCheckpointStamps.clear()
            clutterSeedAttempted = false
            lastIngestedBatchForTest = emptyList()
            val h = singletonHandle
            if (h != 0L) {
                KokohoGraphNative.nativeReset(h)
            }
        }
    }

    fun destroySingleton() {
        synchronized(lock) {
            ingestedStamps.clear()
            reconciledCheckpointStamps.clear()
            clutterSeedAttempted = false
            lastIngestedBatchForTest = emptyList()
            val h = singletonHandle
            if (h != 0L) {
                singletonHandle = 0L
                KokohoGraphNative.nativeDestroy(h)
            }
        }
    }

    fun ingest(observation: Observation, nowMs: Long = observation.timestampMs): GraphDelta =
        ingestBatch(listOf(observation), nowMs)

    fun ingestBatch(observations: List<Observation>, nowMs: Long): GraphDelta {
        if (observations.isEmpty()) return GraphDelta()
        lastIngestedBatchForTest = observations.toList()
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return GraphDelta()
            val payload = gson.toJson(observations)
            FieldTelemetryLogger.recordGraphIngest(payload, nowMs)
            val raw = KokohoGraphNative.nativeIngestBatchJson(h, payload, nowMs)
            return parseDelta(raw)
        }
    }

    /**
     * Feeds only observations whose timestamp advanced or whose epistemic/SSID/disconfirmation state
     * changed since the previous evaluation pass, preventing duplicate score accumulation on idle UI ticks.
     */
    fun ingestIncremental(observations: List<Observation>, nowMs: Long): GraphDelta {
        if (observations.isEmpty()) return GraphDelta()
        val fresh = ArrayList<Observation>(observations.size)
        for (obs in observations) {
            val key = obs.emitterKey.trim().uppercase()
            val sig = buildString {
                append(obs.emitterKind).append('|')
                append(obs.ssid.orEmpty()).append('|')
                append(obs.labelHint.orEmpty()).append('|')
                append(obs.claimedWho.orEmpty()).append('|')
                append(obs.claimedWhat.orEmpty()).append('|')
                append(obs.exactAgencyCode.orEmpty()).append('|')
                append(obs.identifier.orEmpty()).append('|')
                append(obs.makeModel.orEmpty()).append('|')
                append(obs.isStationaryHint).append('|')
                append(obs.isCircling).append('|')
                append(obs.isFalsePositive).append('|')
                append(obs.isValidatorConfirmed).append('|')
                append(obs.deviceTypeHint.orEmpty()).append('|')
                append(obs.isOpenWifi).append('|')
                append(obs.rfRole.orEmpty()).append('|')
                append(obs.rfRepeatFlag).append('|')
                append(obs.rfP25Verified).append('|')
                append(obs.adapterSource.orEmpty()).append('|')
                append(obs.aircraftTail.orEmpty()).append('|')
                append(obs.aircraftIcaoType.orEmpty()).append('|')
                append(obs.aircraftMake.orEmpty()).append('|')
                append(obs.aircraftModel.orEmpty()).append('|')
                if (obs.observerLat != null && obs.observerLon != null) {
                    append((obs.observerLat * 2000.0).toLong()).append(',')
                    append((obs.observerLon * 2000.0).toLong())
                }
            }
            val prev = ingestedStamps[key]
            if (prev == null || obs.timestampMs > prev.timestampMs || sig != prev.stateSignature) {
                ingestedStamps[key] = IngestedObsStamp(obs.timestampMs, sig)
                fresh += obs
            }
        }
        if (fresh.any { it.emitterKind == EmitterKind.FLEET_ROUTER }) {
            val freshKeys = fresh.map { it.emitterKey.trim().uppercase() }.toHashSet()
            for (obs in observations) {
                val k = obs.emitterKey.trim().uppercase()
                if (k !in freshKeys && (
                    obs.emitterKind == EmitterKind.BODYCAM ||
                        obs.emitterKind == EmitterKind.PORTABLE_RADIO ||
                        obs.emitterKind == EmitterKind.BLE_BEACON ||
                        obs.emitterKind == EmitterKind.TPMS_SENSOR
                    )
                ) {
                    fresh += obs
                    freshKeys += k
                }
            }
        }
        return if (fresh.isEmpty()) GraphDelta() else ingestBatch(fresh, nowMs)
    }

    fun reconcileCheckpoints(
        checkpoints: List<EpochCheckpoint>,
        unackedObs: List<Observation> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): GraphDelta? {
        if (checkpoints.isEmpty()) return null
        val fresh = if (unackedObs.isNotEmpty()) {
            checkpoints
        } else {
            checkpoints.filter { cp ->
                val key = cp.resolvedUuid.ifBlank { "${cp.epochId}:${cp.allFacetKeys().firstOrNull().orEmpty()}" }
                val stamp = "${cp.epochId}|${cp.resolvedExternalObserverCount}|${cp.lat}|${cp.lon}|${cp.resolvedSigmaM}|${cp.whatCode}|${cp.resolvedAgencyCode}|${cp.allFacetKeys().joinToString(",")}"
                val prev = reconciledCheckpointStamps[key]
                if (prev == stamp) {
                    false
                } else {
                    reconciledCheckpointStamps[key] = stamp
                    true
                }
            }
        }
        if (fresh.isEmpty()) return GraphDelta()
        val nativePayloads = fresh.map { it.toNativeCollapsedPayload() }
        return reconcileCheckpoints(gson.toJson(nativePayloads), gson.toJson(unackedObs), nowMs)
    }

    fun reconcileCheckpoints(
        checkpointsJson: String,
        unackedObsJson: String = "[]",
        nowMs: Long = System.currentTimeMillis()
    ): GraphDelta? {
        if (checkpointsJson.isBlank()) return null
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return null
            val raw = KokohoGraphNative.reconcileCheckpointsJsonSafe(h, checkpointsJson, unackedObsJson, nowMs)
                ?: return null
            return parseDelta(raw)
        }
    }

    fun loadClutterBin(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return false
            return KokohoGraphNative.loadClutterBinSafe(h, bytes)
        }
    }

    fun ensureClutterSeedLoaded(context: android.content.Context): Boolean {
        runCatching { C123ModelPackManager.ensureCachedPackLoaded(context) }
        if (clutterSeedAttempted) return false
        clutterSeedAttempted = true
        val gzBytes = runCatching {
            context.assets.open("reference/clutter_seed.bin.gz").use { raw ->
                java.util.zip.GZIPInputStream(raw).use { it.readBytes() }
            }
        }.getOrNull()
        if (gzBytes != null && gzBytes.isNotEmpty()) {
            return loadClutterBin(gzBytes)
        }
        val rawBytes = runCatching {
            context.assets.open("reference/clutter_seed.bin").use { it.readBytes() }
        }.getOrNull()
        if (rawBytes != null && rawBytes.isNotEmpty()) {
            return loadClutterBin(rawBytes)
        }
        return false
    }

    fun tick(nowMs: Long): GraphDelta {
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return GraphDelta()
            val raw = KokohoGraphNative.nativeTickJson(h, nowMs)
            return parseDelta(raw)
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis(), locale: String = "en"): GraphSnapshot {
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return GraphSnapshot(nowMs = nowMs, locale = locale)
            val raw = KokohoGraphNative.nativeSnapshotJson(h, nowMs, locale.ifBlank { "en" })
            return parseSnapshot(raw, nowMs, locale)
        }
    }

    fun findEntity(
        uuidOrEmitterKey: String,
        nowMs: Long = System.currentTimeMillis(),
        locale: String = "en"
    ): SurfacedEntity? {
        val clean = KokohoSignatures.normalizeEntityId(uuidOrEmitterKey)
        val cleanUpper = clean.uppercase()
        val snap = snapshot(nowMs, locale)
        snap.entities.firstOrNull { it.entityUuid.equals(clean, ignoreCase = true) }?.let { return it }
        return snap.entities.firstOrNull { ent ->
            ent.derivedCard.constituentEmitterKeys.any { k ->
                k.equals(cleanUpper, ignoreCase = true) ||
                    KokohoPostureEngine.deterministicUuidV5("hw:mac:${k.uppercase()}").equals(clean, ignoreCase = true)
            }
        }
    }

    fun ontologyJson(): String {
        if (!KokohoGraphNative.ensureLoaded()) return ""
        return KokohoGraphNative.nativeOntologyJson()
    }

    /**
     * Evaluates declarative, elevation-aware `FlightPhase` via the single-source Rust reducer in
     * `kokoho-graph`, falling back gracefully only if the native library cannot be loaded.
     */
    fun evaluateFlightPhase(input: FlightPhaseInput): FlightPhaseAssessment {
        val raw = KokohoGraphNative.evaluateFlightPhaseJsonSafe(gson.toJson(input))
        if (!raw.isNullOrBlank()) {
            runCatching { gson.fromJson(raw, FlightPhaseAssessment::class.java)?.normalized() }
                .getOrNull()
                ?.let { return it }
        }
        return evaluateFlightPhaseFallback(input)
    }

    private fun evaluateFlightPhaseFallback(input: FlightPhaseInput): FlightPhaseAssessment {
        val alt = input.altMslFt?.takeIf { it.isFinite() }
        val isGrounded = input.altBaroIsGround || alt == null || alt <= 100.0
        return when {
            isGrounded -> FlightPhaseAssessment(
                phase = "GROUNDED",
                airframeEnvelope = "UNKNOWN",
                altAglFt = alt?.coerceAtLeast(0.0),
                shouldDiscardGrounded = true,
                behaviorSummaryEn = "On ground",
                behaviorSummaryEs = "En tierra"
            )
            input.isCombGrid -> FlightPhaseAssessment(
                phase = "COMB_GRID",
                airframeEnvelope = "UNKNOWN",
                altAglFt = alt,
                shouldDiscardGrounded = false,
                behaviorSummaryEn = "Comb/grid survey",
                behaviorSummaryEs = "Barrido en cuadricula"
            )
            input.isOrbiting -> FlightPhaseAssessment(
                phase = "ORBITING",
                airframeEnvelope = "UNKNOWN",
                altAglFt = alt,
                shouldDiscardGrounded = false,
                behaviorSummaryEn = "Orbiting overhead",
                behaviorSummaryEs = "Orbitando en zona"
            )
            else -> FlightPhaseAssessment(
                phase = "TRANSIT",
                airframeEnvelope = "UNKNOWN",
                altAglFt = alt,
                shouldDiscardGrounded = false,
                behaviorSummaryEn = "In transit",
                behaviorSummaryEs = "En transito"
            )
        }
    }

    /**
     * Returns comma-separated signed i64 H3 resolution-5 sector hex IDs covering `(lat, lon)` out to `radiusM`.
     * Returns empty string when native JNI library is unavailable or coordinates are invalid.
     */
    fun hexRes5DiskCsv(lat: Double, lon: Double, radiusM: Double): String {
        if (!lat.isFinite() || !lon.isFinite() || !radiusM.isFinite() || radiusM <= 0.0) return ""
        if (!KokohoGraphNative.ensureLoaded()) return ""
        return runCatching { KokohoGraphNative.nativeHexRes5DiskCsv(lat, lon, radiusM).trim() }.getOrDefault("")
    }

    private fun parseDelta(raw: String): GraphDelta =
        runCatching { gson.fromJson(raw, GraphDelta::class.java)?.normalized() }.getOrNull() ?: GraphDelta()

    internal fun parseSnapshotJsonForTest(raw: String, nowMs: Long = 0L, locale: String = "en"): GraphSnapshot =
        parseSnapshot(raw, nowMs, locale)

    private fun parseSnapshot(raw: String, nowMs: Long, locale: String): GraphSnapshot =
        runCatching { gson.fromJson(raw, GraphSnapshot::class.java)?.normalized() }.getOrNull()
            ?: GraphSnapshot(nowMs = nowMs, locale = locale)
}
