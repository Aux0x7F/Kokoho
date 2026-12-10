package org.tucsoncommunity.kokoho.posture

import android.content.Context
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

enum class PostureColor(val colorArgb: Int, val badgeLabel: String) {
    GREEN(0xFF1B5E20.toInt(), "CLEAR"),
    YELLOW(0xFFB26A00.toInt(), "PERIPHERY PRESENCE"),
    ORANGE(0xFFD84315.toInt(), "HEADING THIS WAY"),
    RED(0xFFB71C1C.toInt(), "IMMINENT PROXIMITY")
}

enum class SpatialResolution {
    OBSERVER_RING,
    TRACK_CONSTRAINED,
    SHIFTED_AREA,
    PINPOINT;

    companion object {
        fun fromWire(raw: String?): SpatialResolution = when (raw?.trim()?.uppercase(Locale.US)) {
            "PINPOINT" -> PINPOINT
            "SHIFTED_AREA", "TRIANGULATED", "BUILDING", "RESOLVED_AREA" -> SHIFTED_AREA
            "TRACK_CONSTRAINED" -> TRACK_CONSTRAINED
            "OBSERVER_RING" -> OBSERVER_RING
            else -> OBSERVER_RING
        }
    }
}

data class EvidenceBadge(
    val kind: String,
    val facetKey: String,
    val detail: String,
    val weight: Double,
    val lastSeenMs: Long
)

data class EvaluatedThreat(
    val uuid: String,
    val trackUuid: String,
    val agency: KokohoAgency,
    val label: String,
    val posture: PostureColor,
    val overallConfidence: Int,
    val classificationConfidence: Int,
    val spatialConfidence: Int,
    val estimatedDistanceM: Int,
    val uncertaintyRadiusM: Int,
    val bearingDeg: Int?,
    val closingVelocityMps: Double?,
    val recurrenceSummary: String,
    val evidenceSources: List<EvidenceBadge>,
    val updatedAtMs: Long,
    val lat: Double?,
    val lon: Double?,
    /** True once multi-GPS 2D client triangulation or Auxnet room correlation approximates the source position. */
    val isApproximatedPosition: Boolean = false,
    /** True only when the approximated position uncertainty is narrow enough to render as a point (<= 25m with 2D spread) or exact ADS-B/RemoteID GPS. */
    val isPinpointed: Boolean = false,
    /** True if this threat is an airborne ADS-B aircraft. */
    val isAircraft: Boolean = false,
    val isHelicopter: Boolean = false,
    val aircraftTrackDeg: Double? = null,
    val aircraftHex: String? = null,
    val isCircling: Boolean = false,
    /** True if this threat is a Pro / Enterprise / Military / Remote ID drone. */
    val isDrone: Boolean = false,
    val altitudeFtAgl: Int? = null,
    val operatorLat: Double? = null,
    val operatorLon: Double? = null,
    val hardwareIdentifier: String? = null,
    val sightingCount: Int = 1,
    val capabilities: List<String> = emptyList(),
    val derivedCard: DerivedEntityCardInfo? = null,
    val activePlate: String? = null,
    val priorPlates: List<String> = emptyList(),
    val shouldPersistLedger: Boolean = true,
    val whatCode: String? = null,
    val operationId: String? = null,
    val spatialResolution: SpatialResolution = SpatialResolution.OBSERVER_RING,
    val threatLevel: Int = 1,
    val orbitActive: Boolean? = null,
    val orbitCenterLat: Double? = null,
    val orbitCenterLon: Double? = null,
    val aircraftSpeedMps: Double? = null,
    val isCombGrid: Boolean = false,
    val flightPhase: String? = null,
    val altAglFt: Double? = null,
    val behaviorSummary: String? = null,
    val isIntelligenceOnly: Boolean = false,
    val motionCorridor: KokohoGraphBridge.MotionCorridorDto? = null
) {
    val friendlyLabel: String get() = label.ifBlank { agency.friendlyLabel }
    val lastSeenMs: Long get() = updatedAtMs
    val title: String get() = recurrenceSummary.ifBlank { friendlyLabel }
    val evidenceSummary: String get() = evidenceSources.firstOrNull()?.detail ?: recurrenceSummary
    val combinedConfidence: Int
        get() = ((classificationConfidence + spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99)
    val evidenceCount: Int
        get() = evidenceSources.size.coerceAtLeast(1)

    /**
     * Distance (in meters) from the user to the NEAREST edge of the confidence circle.
     *  - When the user is inside the confidence circle (`!isApproximatedPosition` or `estimatedDistanceM <= uncertaintyRadiusM`), returns 0.
     *  - When the circle is displaced from the user (`estimatedDistanceM > uncertaintyRadiusM`), returns `estimatedDistanceM - uncertaintyRadiusM`.
     */
    val nearestEdgeDistanceM: Int
        get() = if (!isApproximatedPosition) {
            0
        } else {
            max(0, estimatedDistanceM - uncertaintyRadiusM)
        }

    /**
     * Effective proximity metric (meters) used for Monitor sorting and headline distance:
     *  - Known centroid (`lat != null && lon != null`): true distance to center centroid `estimatedDistanceM`
     *  - Unlocated signal (`lat == null || lon == null`): `uncertaintyRadiusM`
     */
    val effectiveProximityM: Int
        get() = if (lat != null && lon != null) {
            estimatedDistanceM.coerceAtLeast(0)
        } else {
            uncertaintyRadiusM.coerceAtLeast(20)
        }

    /**
     * Radius (in meters) to draw on the Map:
     *  - Whenever an observation has a recorded coordinate (`lat != null && lon != null`), always draw its
     *    intrinsic `uncertaintyRadiusM` so driving away NEVER balloons a stationary circle to `estimatedDistanceM`.
     *  - Only fall back to `estimatedDistanceM` when no coordinate was recorded (`lat == null || lon == null`).
     */
    val mapCircleRadiusM: Int
        get() = if (lat != null && lon != null) {
            uncertaintyRadiusM.coerceAtLeast(20)
        } else {
            estimatedDistanceM.coerceAtLeast(35)
        }
}

/**
 * Grouped active detections for a single [KokohoAgency] on the Monitor tab,
 * ordered strictly by [KokohoAgency.priorityRank] regardless of detection time or distance.
 */
data class AgencyMonitorGroup(
    val agency: KokohoAgency,
    val posture: PostureColor,
    val distinctUnits: List<EvaluatedThreat>,
    val primaryCount: Int,
    val primaryRadiusM: Int,
    val primaryEdgeDistanceM: Int,
    val widerCount: Int,
    val widerRadiusM: Int?,
    val lastSeenMs: Long
) {
    val totalDistinctCount: Int get() = distinctUnits.size.coerceAtLeast(1)
    val leadThreat: EvaluatedThreat get() = distinctUnits.first()

    /**
     * Formats the inline subtext shown directly beneath the agency headline on the Monitor page:
     * e.g. `x2 · ~400 ft (±0.3 mi) · +1 (~1.1 mi) · 1m ago`
     */
    fun formatMonitorSubtext(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val countPrefix = "x$primaryCount"
        val leadUnit = distinctUnits.firstOrNull()
        val accuracyPart = when {
            leadUnit?.isDrone == true && leadUnit.altitudeFtAgl != null -> {
                val distStr = KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)
                "$distStr · ${leadUnit.altitudeFtAgl} ft AGL"
            }
            leadUnit?.isAircraft == true -> {
                val distStr = KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)
                if (leadUnit.isCircling) "$distStr · Circling" else distStr
            }
            leadUnit != null -> {
                KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)
            }
            else -> KokohoPostureEngine.formatAccuracyRadius(context, primaryRadiusM)
        }
        val widerPart = if (widerCount > 0 && widerRadiusM != null) {
            " · +$widerCount (${KokohoPostureEngine.formatShortDistance(context, widerRadiusM)})"
        } else {
            ""
        }
        val agePart = KokohoPostureEngine.formatStalenessAge(nowMs - lastSeenMs)
        return "$countPrefix · $accuracyPart$widerPart · $agePart"
    }
}

data class PostureSnapshot(
    val color: PostureColor,
    val headline: String,
    val subheadline: String,
    val distanceAndBearingText: String,
    val bottomConfidenceText: String,
    val primaryThreat: EvaluatedThreat?,
    /** Active proximate threats within the 3-hour Monitor window, sorted by priorityRank. */
    val activeThreats: List<EvaluatedThreat>,
    /** Grouped proximate agencies within the 3-hour Monitor window, sorted strictly by priorityRank. */
    val monitorGroups: List<AgencyMonitorGroup>,
    /** Retained threats within the Map visibility window (30m solid + 2h fade = 2.5h). */
    val mapThreats: List<EvaluatedThreat>,
    val enabledScopeText: String,
    val sectorTempoText: String? = null,
    val activeOperations: List<SurfacedOperationInfo> = emptyList(),
    val evaluatedAtMs: Long = System.currentTimeMillis()
) {
    val threats: List<EvaluatedThreat> get() = activeThreats
    val posture: PostureColor get() = color
}

