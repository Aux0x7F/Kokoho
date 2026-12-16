package org.tucsoncommunity.kokoho.posture

import android.content.Context
import com.google.gson.annotations.SerializedName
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

/**
 * Dual-resolution gallery photo descriptor supporting both Hub `/v1/media/{id}?size=thumb|full`
 * records and legacy inline `data:image/...` or local `file:` witness photos.
 */
data class GalleryPhotoRecord(
    @SerializedName("media_id") val mediaId: String = "",
    @SerializedName("thumb_url") val thumbUrl: String = "",
    @SerializedName("full_url") val fullUrl: String = "",
    @SerializedName("captured_at_ms") val capturedAtMs: Long = 0L,
    @SerializedName("label") val label: String = "",
    @SerializedName("target_key") val targetKey: String = "",
    @SerializedName("inline_data_url") val inlineDataUrl: String? = null
) {
    /** Stable deduplication key across Hub media IDs, URLs, and inline base64 photos. */
    fun dedupKey(): String {
        val mid = mediaId.trim()
        if (mid.isNotEmpty()) return "media:$mid"
        val tUrl = thumbUrl.trim()
        if (tUrl.isNotEmpty()) return "url:$tUrl"
        val fUrl = fullUrl.trim()
        if (fUrl.isNotEmpty()) return "url:$fUrl"
        val inl = inlineDataUrl?.trim().orEmpty()
        if (inl.isNotEmpty()) return "inline:${inl.length}:${inl.take(96)}:${inl.takeLast(32)}"
        return ""
    }

    /** Preferred thumbnail source (`640 px` thumb URL, `/v1/media/{id}?size=thumb`, full URL, or inline data URL). */
    fun effectiveThumbRef(): String =
        thumbUrl.trim().ifEmpty {
            mediaId.trim().takeIf { it.isNotEmpty() }?.let { "/v1/media/$it?size=thumb" }
                ?: fullUrl.trim().ifEmpty { inlineDataUrl?.trim().orEmpty() }
        }

    /** Preferred full-resolution source (`1600 px` full URL, `/v1/media/{id}?size=full`, thumb URL, or inline data URL). */
    fun effectiveFullRef(): String =
        fullUrl.trim().ifEmpty {
            mediaId.trim().takeIf { it.isNotEmpty() }?.let { "/v1/media/$it?size=full" }
                ?: thumbUrl.trim().ifEmpty { inlineDataUrl?.trim().orEmpty() }
        }

    companion object {
        fun fromInlineDataUrl(
            dataUrl: String,
            capturedAtMs: Long = 0L,
            label: String = "",
            targetKey: String = ""
        ): GalleryPhotoRecord = GalleryPhotoRecord(
            mediaId = "",
            thumbUrl = "",
            fullUrl = "",
            capturedAtMs = capturedAtMs,
            label = label,
            targetKey = targetKey,
            inlineDataUrl = dataUrl
        )
    }
}

data class EpistemicBadgeSpec(
    val status: String,
    val label: String,
    val bgArgb: Int,
    val borderArgb: Int,
    val inkArgb: Int
)

object EpistemicBadgeFormatter {
    fun normalizeStatus(raw: String?): String? {
        val clean = raw?.trim()?.uppercase(Locale.US).orEmpty()
        return when (clean) {
            "SUSPECTED", "CORROBORATED", "CONFIRMED", "EXONERATED" -> clean
            "DISMISSED", "FALSE_POSITIVE", "CLEARED" -> "EXONERATED"
            "APPROVED", "VERIFIED" -> "CONFIRMED"
            else -> null
        }
    }

    fun weightToPercent(suspicionWeight: Double?): Int? {
        val w = suspicionWeight ?: return null
        if (!w.isFinite() || w < 0.0) return null
        val pct = if (w <= 1.0) (w * 100.0).roundToInt() else w.roundToInt()
        return pct.coerceIn(0, 100)
    }

    fun format(
        epistemicStatus: String?,
        suspicionWeight: Double? = null,
        fallbackPct: Int? = null
    ): EpistemicBadgeSpec? {
        val status = normalizeStatus(epistemicStatus) ?: return null
        val pct = weightToPercent(suspicionWeight) ?: fallbackPct?.coerceIn(0, 100)
        return when (status) {
            "SUSPECTED" -> EpistemicBadgeSpec(
                status = status,
                label = if (pct != null) "SUSPECTED · $pct%" else "SUSPECTED",
                bgArgb = 0xD9B45309.toInt(),
                borderArgb = 0xFFFDE68A.toInt(),
                inkArgb = 0xFFFFFFFF.toInt()
            )
            "CORROBORATED" -> EpistemicBadgeSpec(
                status = status,
                label = if (pct != null) "CORROBORATED · $pct%" else "CORROBORATED",
                bgArgb = 0xD91D4ED8.toInt(),
                borderArgb = 0xFF93C5FD.toInt(),
                inkArgb = 0xFFFFFFFF.toInt()
            )
            "CONFIRMED" -> EpistemicBadgeSpec(
                status = status,
                label = "CONFIRMED",
                bgArgb = 0xD915803D.toInt(),
                borderArgb = 0xFF86EFAC.toInt(),
                inkArgb = 0xFFFFFFFF.toInt()
            )
            "EXONERATED" -> EpistemicBadgeSpec(
                status = status,
                label = "EXONERATED",
                bgArgb = 0xD9475569.toInt(),
                borderArgb = 0xFFCBD5E1.toInt(),
                inkArgb = 0xFFFFFFFF.toInt()
            )
            else -> null
        }
    }
}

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
    val orbitRadiusM: Double? = null,
    val aircraftSpeedMps: Double? = null,
    val isCombGrid: Boolean = false,
    val flightPhase: String? = null,
    val altAglFt: Double? = null,
    val behaviorSummary: String? = null,
    val isIntelligenceOnly: Boolean = false,
    val motionCorridor: KokohoGraphBridge.MotionCorridorDto? = null,
    val epistemicStatus: String? = null,
    val suspicionWeight: Double? = null,
    /** Smallest / tightest max-precision observation ring (m) ever achieved during this sighting/session (`<= uncertaintyRadiusM`). */
    val minUncertaintyRadiusM: Int? = null,
    /** Ephemeral live-only motion-drift radius (m) for fresh moving/sparse RF-only tracks; null for witness, facility, stationary, or historical sightings. */
    val liveDriftRadiusM: Int? = null
) {
    companion object {
        /** Ephemeral live-drift rings are strictly bounded to fresh detections (`<= 5 min`). */
        const val LIVE_DRIFT_MAX_AGE_MS: Long = 300_000L
        /** Minimum margin (m) below primary `uncertaintyRadiusM` required to draw the innermost max-precision ring. */
        const val MIN_PRECISION_RING_MARGIN_M: Int = 6
        /** Minimum margin (m) above primary `uncertaintyRadiusM` required to draw the outer dashed live-drift ring. */
        const val LIVE_DRIFT_RING_MARGIN_M: Int = 15
    }

    val friendlyLabel: String get() = label.ifBlank { agency.friendlyLabel }
    val lastSeenMs: Long get() = updatedAtMs
    val title: String get() = recurrenceSummary.ifBlank { friendlyLabel }
    val evidenceSummary: String get() = evidenceSources.firstOrNull()?.detail ?: recurrenceSummary
    val combinedConfidence: Int
        get() = ((classificationConfidence + spatialConfidence) / 2.0).roundToInt().coerceIn(1, 99)
    val evidenceCount: Int
        get() = evidenceSources.size.coerceAtLeast(1)

    /** True when backed by a witness report badge or facet key. */
    val hasWitnessReportEvidence: Boolean
        get() = evidenceSources.any {
            it.kind.equals("WITNESS_REPORT", ignoreCase = true) ||
                it.facetKey.startsWith("witness:", ignoreCase = true)
        }

    /** True when this threat represents a static facility rather than a mobile emitter. */
    val isFacilityEntity: Boolean
        get() = whatCode.equals("FACILITY", ignoreCase = true) ||
            derivedCard?.subjectKindHint.equals("FACILITY", ignoreCase = true)

    /** True when this entity is a manual/witness report or a CONFIRMED witness pin (never eligible for RF live-drift ring). */
    val isWitnessOrConfirmedPin: Boolean
        get() = hasWitnessReportEvidence ||
            (epistemicStatus.equals("CONFIRMED", ignoreCase = true) && (
                isPinpointed ||
                    spatialResolution == SpatialResolution.PINPOINT ||
                    evidenceSources.none { b ->
                        val fk = b.facetKey.lowercase(Locale.US)
                        fk.startsWith("hw:") || fk.startsWith("rf:") || fk.startsWith("ble:") || fk.startsWith("wifi:")
                    }
                ))

    /**
     * Returns the innermost max-precision ring radius (m) when strictly smaller than
     * `renderedRadiusM - MIN_PRECISION_RING_MARGIN_M`, else null.
     */
    fun effectiveMinPrecisionRadiusM(renderedRadiusM: Int = uncertaintyRadiusM): Int? {
        val minR = minUncertaintyRadiusM ?: return null
        if (minR <= 0 || minR >= renderedRadiusM - MIN_PRECISION_RING_MARGIN_M) return null
        return minR
    }

    /**
     * True only when this entity is a fresh (`<= 5 min`) unpinpointed RF-only ground detection
     * (never a witness report, CONFIRMED witness pin, facility, aircraft, drone, or historical sighting)
     * with an ephemeral `liveDriftRadiusM` exceeding `renderedRadiusM + LIVE_DRIFT_RING_MARGIN_M`.
     */
    fun isEligibleForLiveDriftRing(nowMs: Long, renderedRadiusM: Int = uncertaintyRadiusM): Boolean {
        val drift = liveDriftRadiusM ?: return false
        if (drift <= renderedRadiusM + LIVE_DRIFT_RING_MARGIN_M) return false
        if (isAircraft || isDrone || isFacilityEntity || isPinpointed) return false
        if (spatialResolution == SpatialResolution.PINPOINT) return false
        if (isWitnessOrConfirmedPin) return false
        val ageMs = (nowMs - updatedAtMs).coerceAtLeast(0L)
        return ageMs <= LIVE_DRIFT_MAX_AGE_MS
    }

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
     * Actionable headline for Monitor: never leaves a generic "Suspicious" headline when
     * the lead unit has a concrete What classification (e.g. "Tactical Radio (Bluetooth)", "Bodycam").
     */
    fun formatMonitorHeadline(): String {
        val lead = distinctUnits.firstOrNull()
        if (agency == KokohoAgency.SUSPICIOUS && lead != null) {
            val cleanLbl = lead.label.trim()
                .removePrefix("Suspicious [").removeSuffix("]").trim()
            if (cleanLbl.isNotEmpty() && !cleanLbl.equals("Suspicious", ignoreCase = true)) {
                return cleanLbl
            }
            return when (lead.whatCode?.uppercase(java.util.Locale.US)) {
                "TACTICAL_RADIO", "PORTABLE_RADIO" -> "Tactical Radio (Bluetooth)"
                "BODYCAM" -> "Bodycam"
                "AGENT" -> "Tactical Radio (Bluetooth)"
                "EQUIPPED_VEHICLE", "VEHICLE" -> "Equipped Vehicle"
                else -> agency.friendlyLabel
            }
        }
        return agency.friendlyLabel
    }

    /**
     * Formats the inline subtext shown directly beneath the agency headline on the Monitor page:
     * e.g. `x1 · ~0.2 mi N (±180 ft) · 45s ago`
     */
    fun formatMonitorSubtext(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val countPrefix = "x$primaryCount"
        val leadUnit = distinctUnits.firstOrNull()
        val userLoc = org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix
        val cardinalSuffix = if (leadUnit != null &&
            leadUnit.lat != null && leadUnit.lon != null &&
            userLoc != null && leadUnit.estimatedDistanceM >= 35
        ) {
            val brg = cardinalDirectionFrom(userLoc.latitude, userLoc.longitude, leadUnit.lat, leadUnit.lon)
            " $brg"
        } else {
            ""
        }
        val kindTag = if (agency != KokohoAgency.SUSPICIOUS && leadUnit != null) {
            when (leadUnit.whatCode?.uppercase(java.util.Locale.US)) {
                "TACTICAL_RADIO", "PORTABLE_RADIO" -> "Tactical Radio · "
                "BODYCAM" -> "Bodycam · "
                "FACILITY" -> "Facility · "
                else -> ""
            }
        } else {
            ""
        }
        val isSpanish = KokohoLocale.isSpanish(context)
        val wifiPart = leadUnit?.let { KokohoTitleFormatter.formatPrimaryWifiNameLabel(it, isSpanish = isSpanish) }
            ?.let { "$it · " }
            .orEmpty()
        val accuracyPart = when {
            leadUnit?.isDrone == true && leadUnit.altitudeFtAgl != null -> {
                val distStr = KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)
                "$distStr$cardinalSuffix · ${leadUnit.altitudeFtAgl} ft AGL"
            }
            leadUnit?.isAircraft == true -> {
                val distStr = KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)
                if (leadUnit.isCircling) "$distStr$cardinalSuffix · Circling" else "$distStr$cardinalSuffix"
            }
            leadUnit != null -> {
                "${KokohoPostureEngine.formatAccuracyOrEdge(context, leadUnit)}$cardinalSuffix"
            }
            else -> KokohoPostureEngine.formatAccuracyRadius(context, primaryRadiusM)
        }
        val widerPart = if (widerCount > 0 && widerRadiusM != null) {
            " · +$widerCount (${KokohoPostureEngine.formatShortDistance(context, widerRadiusM)})"
        } else {
            ""
        }
        val agePart = KokohoPostureEngine.formatStalenessAge(nowMs - lastSeenMs)
        return "$countPrefix · $kindTag$wifiPart$accuracyPart$widerPart · $agePart"
    }

    companion object {
        fun cardinalDirectionFrom(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double): String {
            val lat1 = Math.toRadians(fromLat)
            val lat2 = Math.toRadians(toLat)
            val dLon = Math.toRadians(toLon - fromLon)
            val y = kotlin.math.sin(dLon) * kotlin.math.cos(lat2)
            val x = kotlin.math.cos(lat1) * kotlin.math.sin(lat2) -
                kotlin.math.sin(lat1) * kotlin.math.cos(lat2) * kotlin.math.cos(dLon)
            val brg = (Math.toDegrees(kotlin.math.atan2(y, x)) + 360.0) % 360.0
            val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
            return dirs[((brg + 22.5) / 45.0).toInt() % 8]
        }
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

