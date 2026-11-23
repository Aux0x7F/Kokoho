package org.tucsoncommunity.kokoho.posture

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic two-hierarchy objecthood model + Encounter / Story tracker.
 *
 * - Tree 1 (`AgencyNode`): who operates the entity (Unknown -> OccupyingForce -> Federal/State/Local ... | Civilian/Commercial/FireEms/Military)
 * - Tree 2 (`EntityNode`): what physical object it is (Unknown | Vehicle | Aircraft | Agent | Facility | Infrastructure)
 * - `DeviceEstimate`: what physical device a detection estimates (never conflated with an agency verdict).
 * - `Encounter` + `EncounterStory`: co-spatiotemporal presence in an attention window. Moving across
 *   multiple distinct locations with the same suspicious Entity elevates posture to `TRACKED` (highway following).
 *   Separate `Agent` and `Vehicle` entities allow an agent switching cars to link cleanly without corrupting weights.
 */
object KokohoObjecthood {

    enum class AgencyNode(val parent: AgencyNode?, val isNonLe: Boolean = false) {
        UNKNOWN(null),
        OCCUPYING_FORCE(null),
        FEDERAL(OCCUPYING_FORCE),
        DHS(FEDERAL),
        ICE(DHS),
        CBP(DHS),
        HSI(DHS),
        AMO(DHS),
        FPS(DHS),
        DOJ(FEDERAL),
        FBI(DOJ),
        DEA(DOJ),
        ATF(DOJ),
        USMS(DOJ),
        STATE_LE(OCCUPYING_FORCE),
        AZDPS(STATE_LE),
        LOCAL_LE(OCCUPYING_FORCE),
        TPD(LOCAL_LE),
        PCSD(LOCAL_LE),
        MILITARY(null, isNonLe = true),
        FIRE_EMS(null, isNonLe = true),
        COMMERCIAL(null, isNonLe = true),
        CIVILIAN(null, isNonLe = true),
        SELF(CIVILIAN, isNonLe = true)
    }

    enum class EntityNode {
        UNKNOWN,
        VEHICLE,
        AIRCRAFT,
        AGENT,
        FACILITY,
        INFRASTRUCTURE
    }

    enum class DeviceEstimate {
        UNKNOWN,
        TPMS_SENSOR,
        FLEET_ROUTER,
        COMMERCIAL_ROUTER,
        BODYCAM,
        PORTABLE_RADIO,
        UAS_BEACON,
        AIRCRAFT_TRANSPONDER
    }

    enum class EncounterPosture {
        PASSIVE,
        PRESENT,
        SUSPICIOUS,
        TRACKED
    }

    data class RawObservation(
        val facetKey: String,
        val modality: String,
        val ssidHint: String?,
        val labelHint: String,
        val lat: Double?,
        val lon: Double?,
        val timestampMs: Long,
        val isStationaryOrCabinet: Boolean = false,
        val isOwnSelfDevice: Boolean = false,
        val attestedVehicleUid: String? = null,
        val attestedAgency: AgencyNode? = null,
        val matchedAgency: AgencyNode? = null,
        val isFleetRouterHardware: Boolean = false,
        val isFlagged: Boolean = false
    )

    sealed class ClassificationVerdict {
        data class Excluded(val reason: String, val agency: AgencyNode, val entity: EntityNode) : ClassificationVerdict()
        data class BackgroundOnly(val device: DeviceEstimate, val entity: EntityNode) : ClassificationVerdict()
        data class UnknownFleetRouter(val device: DeviceEstimate, val entity: EntityNode) : ClassificationVerdict()
        data class Attributed(val agency: AgencyNode, val entity: EntityNode, val device: DeviceEstimate) : ClassificationVerdict()

        val canPublishLiveRoomIngest: Boolean
            get() = this is Attributed || this is UnknownFleetRouter
    }

    private val COMMERCIAL_ISP_SUBSTRINGS = listOf(
        "cox wifi", "coxwifi", "xfinitywifi", "spectrum", "centurylink",
        "attwifi", "guest", "starbucks", "walmart", "target guest", "hotel"
    )

    private val PASSIVE_MODALITIES = setOf(
        "WIFI_PASSIVE_INFRA", "WIFI_BLE_TIER_B", "RF_TIER_B", "TPMS_CANDIDATE"
    )

    /**
     * Pure deterministic classifier: RawObservation -> ClassificationVerdict.
     * - Never fabricates DHS_INTEROP for stationary, commercial, unattested TPMS, or generic fleet routers.
     * - Prefers Vehicle over Infrastructure for mobile fleet routers, and Infrastructure for stationary/cabinet routers.
     */
    fun classifyObservation(obs: RawObservation): ClassificationVerdict {
        if (obs.isOwnSelfDevice) {
            return ClassificationVerdict.Excluded("self_device", AgencyNode.SELF, EntityNode.VEHICLE)
        }
        val ssidL = obs.ssidHint.orEmpty().trim().lowercase()
        if (ssidL.isNotEmpty() && COMMERCIAL_ISP_SUBSTRINGS.any { ssidL.contains(it) }) {
            return ClassificationVerdict.Excluded("commercial_isp_ssid", AgencyNode.COMMERCIAL, EntityNode.INFRASTRUCTURE)
        }
        if (obs.isStationaryOrCabinet || obs.labelHint.contains("Suppressed Stationary", ignoreCase = true)) {
            return ClassificationVerdict.Excluded("stationary_or_cabinet", AgencyNode.COMMERCIAL, EntityNode.INFRASTRUCTURE)
        }
        val modU = obs.modality.trim().uppercase()
        val facetL = obs.facetKey.trim().lowercase()
        val device = when {
            facetL.startsWith("hw:kit:tpms:") || modU.contains("TPMS") -> DeviceEstimate.TPMS_SENSOR
            facetL.startsWith("adsb:") || modU.contains("ADSB") -> DeviceEstimate.AIRCRAFT_TRANSPONDER
            facetL.startsWith("uas:") || modU.contains("REMOTE_ID") -> DeviceEstimate.UAS_BEACON
            facetL.startsWith("hw:kit:bwc:") || obs.labelHint.contains("bodycam", ignoreCase = true) -> DeviceEstimate.BODYCAM
            obs.isFleetRouterHardware || obs.labelHint.contains("cradlepoint", ignoreCase = true) ||
                obs.labelHint.contains("sierra", ignoreCase = true) || obs.labelHint.contains("pepwave", ignoreCase = true) -> DeviceEstimate.FLEET_ROUTER
            modU.contains("P25") || facetL.startsWith("rf:") -> DeviceEstimate.PORTABLE_RADIO
            else -> DeviceEstimate.UNKNOWN
        }

        // Direct device attestation short-circuit (e.g., full TPMS ID directly attested to Vehicle-UID -> Agency)
        if (obs.attestedVehicleUid != null && obs.attestedAgency != null && !obs.attestedAgency.isNonLe) {
            val ent = when (device) {
                DeviceEstimate.TPMS_SENSOR, DeviceEstimate.FLEET_ROUTER -> EntityNode.VEHICLE
                DeviceEstimate.BODYCAM, DeviceEstimate.PORTABLE_RADIO -> EntityNode.AGENT
                DeviceEstimate.AIRCRAFT_TRANSPONDER -> EntityNode.AIRCRAFT
                else -> EntityNode.UNKNOWN
            }
            return ClassificationVerdict.Attributed(obs.attestedAgency, ent, device)
        }

        // Unattested TPMS or passive-only modalities stay strictly BackgroundOnly (never live alert!)
        if (device == DeviceEstimate.TPMS_SENSOR || modU in PASSIVE_MODALITIES || !obs.isFlagged) {
            val ent = if (device == DeviceEstimate.TPMS_SENSOR) EntityNode.VEHICLE else EntityNode.UNKNOWN
            return ClassificationVerdict.BackgroundOnly(device, ent)
        }

        // Confirmed agency match -> Attributed
        val matched = obs.matchedAgency
        if (matched != null && matched != AgencyNode.UNKNOWN) {
            if (matched.isNonLe) {
                return ClassificationVerdict.Excluded("non_le_agency", matched, EntityNode.UNKNOWN)
            }
            val ent = when (device) {
                DeviceEstimate.FLEET_ROUTER, DeviceEstimate.TPMS_SENSOR -> EntityNode.VEHICLE
                DeviceEstimate.AIRCRAFT_TRANSPONDER -> EntityNode.AIRCRAFT
                DeviceEstimate.BODYCAM, DeviceEstimate.PORTABLE_RADIO -> EntityNode.AGENT
                else -> EntityNode.UNKNOWN
            }
            return ClassificationVerdict.Attributed(matched, ent, device)
        }

        // Non-excluded mobile fleet router without a known agency block -> Unknown Fleet Router (Vehicle preferred)
        if (device == DeviceEstimate.FLEET_ROUTER) {
            return ClassificationVerdict.UnknownFleetRouter(device, EntityNode.VEHICLE)
        }

        return ClassificationVerdict.BackgroundOnly(device, EntityNode.UNKNOWN)
    }

    /**
     * Explicit Attention Window primitive: bounded in space (`centerLat`, `centerLon`, `radiusM`)
     * and time (`startMs..endMs`). Every [Encounter] is instantiated strictly from the evidence
     * observed within an [AttentionWindow]; weak matches outside the window lose attention.
     */
    data class AttentionWindow(
        val windowId: String,
        val centerLat: Double,
        val centerLon: Double,
        val radiusM: Double,
        val startMs: Long,
        val endMs: Long,
        val observations: List<RawObservation> = emptyList()
    ) {
        fun containsTime(tsMs: Long): Boolean = tsMs in startMs..endMs
    }

    /**
     * Encounter & Story tracker operating strictly over [AttentionWindow] primitives.
     * Moving across distinct locations with overlapping specific facets instantiates a new
     * linked Encounter and elevates posture to `TRACKED` (highway following).
     */
    data class Encounter(
        val encounterId: String,
        val windowId: String,
        val entityId: String,
        val agency: AgencyNode,
        val entityType: EntityNode,
        val facets: Set<String>,
        val lat: Double,
        val lon: Double,
        val firstSeenMs: Long,
        val lastSeenMs: Long,
        val posture: EncounterPosture
    )

    class EncounterStoryTracker(
        private val minTrackedSeparationMeters: Double = 250.0,
        private val minFacetOverlapToLink: Int = 2,
        private val attentionDecayMs: Long = 10 * 60_000L
    ) {
        private val encountersByEntity = LinkedHashMap<String, MutableList<Encounter>>()

        /**
         * Evaluates a bounded [AttentionWindow]: classifies all in-window observations,
         * instantiates/links [Encounter]s per emerging Entity, and returns active encounters
         * while letting stale weak encounters decay out of attention.
         */
        fun evaluateWindow(window: AttentionWindow): List<Encounter> {
            val active = mutableListOf<Encounter>()
            val grouped = LinkedHashMap<Pair<EntityNode, AgencyNode>, MutableList<RawObservation>>()
            for (obs in window.observations) {
                if (!window.containsTime(obs.timestampMs)) continue
                when (val v = classifyObservation(obs)) {
                    is ClassificationVerdict.Excluded -> continue
                    is ClassificationVerdict.BackgroundOnly -> continue
                    is ClassificationVerdict.UnknownFleetRouter -> {
                        grouped.getOrPut(v.entity to AgencyNode.UNKNOWN) { mutableListOf() }.add(obs)
                    }
                    is ClassificationVerdict.Attributed -> {
                        grouped.getOrPut(v.entity to v.agency) { mutableListOf() }.add(obs)
                    }
                }
            }
            for ((key, obsList) in grouped) {
                val (entNode, agNode) = key
                val facets = obsList.map { it.facetKey }.toSet()
                val lat = obsList.mapNotNull { it.lat }.average().takeIf { !it.isNaN() } ?: window.centerLat
                val lon = obsList.mapNotNull { it.lon }.average().takeIf { !it.isNaN() } ?: window.centerLon
                val seedId = "${entNode.name.lowercase()}-${facets.sorted().firstOrNull().orEmpty()}"
                active += recordEncounter(
                    windowId = window.windowId,
                    entityId = seedId,
                    agency = agNode,
                    entityType = entNode,
                    facets = facets,
                    lat = lat,
                    lon = lon,
                    nowMs = window.endMs
                )
            }
            pruneDecayed(window.endMs)
            return active
        }

        private fun pruneDecayed(nowMs: Long) {
            val it = encountersByEntity.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val latest = entry.value.lastOrNull()
                if (latest == null || (nowMs - latest.lastSeenMs) > attentionDecayMs) {
                    it.remove()
                }
            }
        }

        fun recordEncounter(
            entityId: String,
            agency: AgencyNode,
            entityType: EntityNode,
            facets: Set<String>,
            lat: Double,
            lon: Double,
            nowMs: Long,
            windowId: String = "win-$nowMs"
        ): Encounter {
            val resolvedEntityId = findMatchingEntityId(entityId, entityType, facets) ?: entityId
            val list = encountersByEntity.getOrPut(resolvedEntityId) { mutableListOf() }
            val last = list.lastOrNull()
            if (last != null && haversineM(last.lat, last.lon, lat, lon) < minTrackedSeparationMeters) {
                val merged = last.copy(
                    windowId = windowId,
                    facets = last.facets + facets,
                    lastSeenMs = maxOf(last.lastSeenMs, nowMs),
                    agency = if (agency != AgencyNode.UNKNOWN) agency else last.agency
                )
                list[list.lastIndex] = merged
                return merged
            }
            val posture = when {
                agency.isNonLe -> EncounterPosture.PASSIVE
                list.isNotEmpty() -> EncounterPosture.TRACKED
                agency == AgencyNode.UNKNOWN -> EncounterPosture.SUSPICIOUS
                else -> EncounterPosture.PRESENT
            }
            val enc = Encounter(
                encounterId = "enc-$resolvedEntityId-${list.size + 1}",
                windowId = windowId,
                entityId = resolvedEntityId,
                agency = agency,
                entityType = entityType,
                facets = facets,
                lat = lat,
                lon = lon,
                firstSeenMs = nowMs,
                lastSeenMs = nowMs,
                posture = posture
            )
            list += enc
            return enc
        }

        private fun findMatchingEntityId(
            requestedId: String,
            entityType: EntityNode,
            facets: Set<String>
        ): String? {
            if (encountersByEntity.containsKey(requestedId)) return requestedId
            if (facets.isEmpty()) return null
            var bestId: String? = null
            var bestOverlap = 0
            for ((eid, encs) in encountersByEntity) {
                val last = encs.lastOrNull() ?: continue
                if (last.entityType != entityType) continue
                val overlap = last.facets.intersect(facets).size
                val required = if (last.facets.size == 1 && facets.size == 1) 1 else minFacetOverlapToLink
                if (overlap >= required && overlap > bestOverlap) {
                    bestOverlap = overlap
                    bestId = eid
                }
            }
            return bestId
        }

        fun storyFor(entityId: String): List<Encounter> = encountersByEntity[entityId].orEmpty().toList()

        private fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return r * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        }
    }
}
