package org.tucsoncommunity.kokoho.posture

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/**
 * Structured Derived Entity Resolution card rendered directly above `Submit Report`
 * across Android Entity Details, Map selection footer, and Hub `/app`.
 */
data class DerivedEntityCardInfo(
    @SerializedName("what_resolution") val whatResolution: String = "",
    @SerializedName("who_resolution") val whoResolution: String = "",
    @SerializedName("subject_kind_hint") val subjectKindHint: String = "VEHICLE",
    @SerializedName("agency_pills_hint") val agencyPillsHint: List<String> = emptyList(),
    @SerializedName("derived_make") val derivedMake: String? = null,
    @SerializedName("derived_model") val derivedModel: String? = null,
    @SerializedName("derived_identifier") val derivedIdentifier: String? = null,
    @SerializedName("kinematic_state") val kinematicState: String = "Active",
    @SerializedName("affirming_emitters_count") val affirmingEmittersCount: Int = 1,
    @SerializedName("affirming_summary") val affirmingSummary: String = "",
    @SerializedName("constituent_emitter_keys") val constituentEmitterKeys: List<String> = emptyList()
) {
    fun normalized(): DerivedEntityCardInfo = copy(
        whatResolution = whatResolution,
        whoResolution = whoResolution,
        subjectKindHint = subjectKindHint.ifBlank { "VEHICLE" },
        agencyPillsHint = agencyPillsHint ?: emptyList(),
        kinematicState = kinematicState.ifBlank { "Active" },
        affirmingEmittersCount = affirmingEmittersCount.coerceAtLeast(1),
        affirmingSummary = affirmingSummary,
        constituentEmitterKeys = constituentEmitterKeys ?: emptyList()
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
        @SerializedName("rf_p25_verified") val rfP25Verified: Boolean? = null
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

    data class SurfacedEntity(
        @SerializedName("entity_uuid") val entityUuid: String = "",
        @SerializedName("unit_uuid") val unitUuid: String? = null,
        @SerializedName("prior_unit_or_constellation_id") val priorUnitOrConstellationId: String? = null,
        @SerializedName("deployed_from_entity_uuid") val deployedFromEntityUuid: String? = null,
        @SerializedName("operation_id") val operationId: String? = null,
        @SerializedName("what_code") val whatCode: String = "UNKNOWN",
        @SerializedName("who_code") val whoCode: String = "UNKNOWN",
        @SerializedName("agency_code") val agencyCode: String = "UNKNOWN",
        @SerializedName("what_confidence") val whatConfidence: Float = 0f,
        @SerializedName("who_confidence") val whoConfidence: Float = 0f,
        @SerializedName("threat_score") val threatScore: Float = 0f,
        @SerializedName("is_clamped") val isClamped: Boolean = false,
        @SerializedName("should_persist_ledger") val shouldPersistLedger: Boolean = false,
        @SerializedName("display_title") val displayTitle: String = "",
        @SerializedName("derived_card") val derivedCard: DerivedEntityCardInfo = DerivedEntityCardInfo(),
        @SerializedName("active_plate") val activePlate: String? = null,
        @SerializedName("prior_plates") val priorPlates: List<String> = emptyList(),
        @SerializedName("lat") val lat: Double? = null,
        @SerializedName("lon") val lon: Double? = null,
        @SerializedName("alt_m") val altM: Double? = null,
        @SerializedName("uncertainty_radius_m") val uncertaintyRadiusM: Double = 60.0,
        @SerializedName("speed_mps") val speedMps: Double? = null,
        @SerializedName("heading_deg") val headingDeg: Double? = null,
        @SerializedName("is_circling") val isCircling: Boolean = false,
        @SerializedName("operator_lat") val operatorLat: Double? = null,
        @SerializedName("operator_lon") val operatorLon: Double? = null,
        @SerializedName("first_seen_ms") val firstSeenMs: Long = 0L,
        @SerializedName("last_seen_ms") val lastSeenMs: Long = 0L,
        @SerializedName("constellation_vec32") val constellationVec32: List<Float> = emptyList(),
        @SerializedName("recent_slices") val recentSlices: List<EncounterSlice> = emptyList()
    ) {
        fun normalized(): SurfacedEntity = copy(
            derivedCard = (derivedCard ?: DerivedEntityCardInfo()).normalized(),
            priorPlates = priorPlates ?: emptyList(),
            constellationVec32 = constellationVec32 ?: emptyList(),
            recentSlices = recentSlices ?: emptyList()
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

    data class GraphDelta(
        @SerializedName("events") val events: List<GraphEvent> = emptyList(),
        @SerializedName("disconfirmed_entity_uuids") val disconfirmedEntityUuids: List<String> = emptyList(),
        @SerializedName("sealed_encounters") val sealedEncounters: List<EncounterRecord> = emptyList()
    ) {
        fun normalized(): GraphDelta = copy(
            events = events ?: emptyList(),
            disconfirmedEntityUuids = disconfirmedEntityUuids ?: emptyList(),
            sealedEncounters = (sealedEncounters ?: emptyList()).map { it.normalized() }
        )
    }

    data class GraphSnapshot(
        @SerializedName("now_ms") val nowMs: Long = 0L,
        @SerializedName("locale") val locale: String = "en",
        @SerializedName("entities") val entities: List<SurfacedEntity> = emptyList(),
        @SerializedName("active_operations") val activeOperations: List<SurfacedOperationInfo> = emptyList(),
        @SerializedName("plate_assets") val plateAssets: List<MintedPlateAsset> = emptyList(),
        @SerializedName("submerged_emitter_count") val submergedEmitterCount: Int = 0,
        @SerializedName("learned_repeaters") val learnedRepeaters: List<LearnedRepeater> = emptyList(),
        @SerializedName("airborne_rf_cues") val airborneRfCues: List<AirborneRfCue> = emptyList()
    ) {
        fun normalized(): GraphSnapshot = copy(
            entities = (entities ?: emptyList()).map { it.normalized() },
            activeOperations = (activeOperations ?: emptyList()).map { it.normalized() },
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
        val h = if (KokohoGraphNative.ensureLoaded()) KokohoGraphNative.nativeCreate() else 0L
        return Session(h)
    }

    private fun ensureSingletonHandleLocked(): Long {
        if (singletonHandle != 0L) return singletonHandle
        if (!KokohoGraphNative.ensureLoaded()) return 0L
        singletonHandle = KokohoGraphNative.nativeCreate()
        return singletonHandle
    }

    fun reset() {
        synchronized(lock) {
            ingestedStamps.clear()
            val h = singletonHandle
            if (h != 0L) {
                KokohoGraphNative.nativeReset(h)
            }
        }
    }

    fun destroySingleton() {
        synchronized(lock) {
            ingestedStamps.clear()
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
        synchronized(lock) {
            val h = ensureSingletonHandleLocked()
            if (h == 0L) return GraphDelta()
            val payload = gson.toJson(observations)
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

    private fun parseSnapshot(raw: String, nowMs: Long, locale: String): GraphSnapshot =
        runCatching { gson.fromJson(raw, GraphSnapshot::class.java)?.normalized() }.getOrNull()
            ?: GraphSnapshot(nowMs = nowMs, locale = locale)
}
