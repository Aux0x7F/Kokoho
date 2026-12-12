package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.data.AlertKind
import org.tucsoncommunity.kokoho.data.AlertMutes
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.posture.PostureAlertSubscriber.AlertReason
import org.tucsoncommunity.kokoho.posture.PostureAlertSubscriber.EntityAlertMemory
import org.tucsoncommunity.kokoho.posture.PostureAlertSubscriber.MonitorAlertAction
import org.tucsoncommunity.kokoho.util.AlertPlayer
import org.tucsoncommunity.kokoho.util.NotificationHelper
import org.tucsoncommunity.kokoho.util.Prefs
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max

/**
 * Dedicated single-brain alert driver for Kokoho.
 *
 * Sole production owner of detection audio, TTS, vibration, and alert notifications:
 *  - Enforces strict 1:1 visual parity: every alerted entity MUST carry finite `(lat, lon)` coordinates
 *    and be present on the active visual surface (`Monitor` + `Map`).
 *  - Enforces live airborne freshness (`<= 5 min`) on all aircraft, ADS-B `UAS`, and `DRONE` entities
 *    so historical `<24h` flight tracks never trigger alerts when passed underneath.
 *  - Legacy sidecar alerts (`checkFollowing`, `checkKnownAlpr`, `checkServingCellChange`, `onCellAnomaly`,
 *    `onGnssAnomaly`, `onPagerPage`, `reportAttack`, `onOnlineHit`) have zero direct access to alerts.
 */
object KokohoAlertDriver {

    private val lock = Any()
    private var memoryByUuid: Map<String, EntityAlertMemory> = emptyMap()
    private val inSummaryUpdate = ThreadLocal<Boolean>()
    val recordedActionsForTest = CopyOnWriteArrayList<MonitorAlertAction>()
    val recordedPanicsForTest = CopyOnWriteArrayList<KokohoHubClient.RemotePanicAlert>()

    fun <T> withSuppressedDispatch(block: () -> T): T {
        val prev = inSummaryUpdate.get() == true
        inSummaryUpdate.set(true)
        return try {
            block()
        } finally {
            inSummaryUpdate.set(prev)
        }
    }

    fun isImminentProximity(threat: EvaluatedThreat, nowMs: Long): Boolean {
        if (threat.posture == PostureColor.RED) return true
        return threat.isApproximatedPosition &&
            !threat.isAircraft &&
            threat.nearestEdgeDistanceM <= 50.0 &&
            threat.estimatedDistanceM <= 150 &&
            (nowMs - threat.updatedAtMs) <= 30_000L
    }

    fun hasValidVisualCoordinates(threat: EvaluatedThreat): Boolean {
        val lat = threat.lat ?: return false
        val lon = threat.lon ?: return false
        return lat.isFinite() && lon.isFinite()
    }

    fun isAirborneOrDroneFresh(threat: EvaluatedThreat, nowMs: Long): Boolean {
        val whatUp = threat.whatCode?.trim()?.uppercase().orEmpty()
        val isAirOrUas = threat.isAircraft || threat.isDrone ||
            whatUp == "AIRCRAFT" || whatUp == "HELICOPTER" || whatUp == "FIXED_WING" ||
            whatUp == "UAS" || whatUp == "DRONE"
        if (!isAirOrUas) return true
        return (nowMs - threat.updatedAtMs) <= KokohoPostureEngine.LIVE_AIRCRAFT_MAX_AGE_MS
    }

    /**
     * Pure, deterministic state transition evaluator for single-brain `Monitor` + `Map` alerts.
     */
    fun computeMonitorAlertAction(
        snapshot: PostureSnapshot,
        previousMemory: Map<String, EntityAlertMemory>,
        nowMs: Long = snapshot.evaluatedAtMs,
        dedupeWindowMs: Long = 10 * 60_000L,
        alertsSilenced: Boolean = false,
        requireMapPresence: Boolean = snapshot.mapThreats.isNotEmpty(),
        isEntityMuted: (EvaluatedThreat) -> Boolean = { false },
        cautionLevel: Prefs.FlightCautionLevel? = null,
        radiusM: Double = CautionPolicy.DEFAULT_RADIUS_M,
        isAgencyAllowed: (EvaluatedThreat) -> Boolean = { true },
        observerLat: Double? = null,
        observerLon: Double? = null
    ): MonitorAlertAction {
        val retentionMs = max(dedupeWindowMs, 30 * 60_000L)
        val nextMemory = LinkedHashMap<String, EntityAlertMemory>()
        for ((id, mem) in previousMemory) {
            if (nowMs - mem.lastSeenOnMonitorAtMs <= retentionMs) {
                nextMemory[id] = mem
            }
        }

        val mapUuidSet = if (requireMapPresence) {
            snapshot.mapThreats.mapTo(HashSet(snapshot.mapThreats.size)) { it.uuid }
        } else {
            emptySet()
        }

        val triggered = ArrayList<Pair<EvaluatedThreat, AlertReason>>()
        for (threat in snapshot.activeThreats) {
            if (!hasValidVisualCoordinates(threat)) continue
            if (!isAirborneOrDroneFresh(threat, nowMs)) continue
            if (requireMapPresence && threat.uuid !in mapUuidSet) continue
            if (!isAgencyAllowed(threat)) continue
            if (KokohoAviationRules.isPmc(hex = threat.aircraftHex, label = "${threat.label} ${threat.recurrenceSummary}")) {
                continue
            }
            if (cautionLevel != null) {
                val policyDecision = if (threat.isAircraft) {
                    CautionPolicy.evaluateFlight(
                        threatLevel = threat.threatLevel,
                        isConfirmed = false,
                        distanceM = threat.effectiveProximityM.toDouble(),
                        radiusM = radiusM,
                        caution = cautionLevel,
                        isCircling = threat.isCircling,
                        orbitActive = threat.orbitActive,
                        orbitCenterLat = threat.orbitCenterLat,
                        orbitCenterLon = threat.orbitCenterLon,
                        isCombGrid = threat.isCombGrid,
                        aircraftLat = threat.lat,
                        aircraftLon = threat.lon,
                        headingDeg = threat.aircraftTrackDeg,
                        speedMps = threat.aircraftSpeedMps ?: threat.closingVelocityMps,
                        observerLat = observerLat,
                        observerLon = observerLon,
                        orbitRadiusM = threat.orbitRadiusM
                    )
                } else {
                    CautionPolicy.evaluate(
                        threatLevel = threat.threatLevel,
                        isConfirmed = false,
                        distanceM = threat.effectiveProximityM.toDouble(),
                        radiusM = radiusM,
                        caution = cautionLevel
                    )
                }
                if (!policyDecision.alert) continue
            }

            val prev = nextMemory[threat.uuid]
            val imminentNow = isImminentProximity(threat, nowMs)
            val muted = alertsSilenced || isEntityMuted(threat)
            val dedupeExpired = prev == null || (nowMs - prev.lastAlertedAtMs) > dedupeWindowMs

            val candidateReason: AlertReason? = when {
                prev == null -> AlertReason.NEW_MONITOR_ENTITY
                (nowMs - prev.lastSeenOnMonitorAtMs) > 60_000L && dedupeExpired -> AlertReason.NEW_MONITOR_ENTITY
                imminentNow && !prev.wasImminentProximity &&
                    (prev.highestAlertedPosture.ordinal < PostureColor.RED.ordinal || dedupeExpired) ->
                    AlertReason.IMMINENT_PROXIMITY
                threat.posture.ordinal > prev.lastSeenPosture.ordinal &&
                    (threat.posture.ordinal > prev.highestAlertedPosture.ordinal || dedupeExpired) ->
                    if (imminentNow) AlertReason.IMMINENT_PROXIMITY else AlertReason.POSTURE_ESCALATION
                else -> null
            }

            if (candidateReason != null && !muted) {
                triggered += threat to candidateReason
                val newHighest = if (prev != null && prev.highestAlertedPosture.ordinal > threat.posture.ordinal) {
                    prev.highestAlertedPosture
                } else {
                    threat.posture
                }
                nextMemory[threat.uuid] = EntityAlertMemory(
                    uuid = threat.uuid,
                    highestAlertedPosture = if (imminentNow) PostureColor.RED else newHighest,
                    lastSeenPosture = threat.posture,
                    wasImminentProximity = imminentNow,
                    lastAlertedAtMs = nowMs,
                    lastSeenOnMonitorAtMs = nowMs
                )
            } else {
                nextMemory[threat.uuid] = EntityAlertMemory(
                    uuid = threat.uuid,
                    highestAlertedPosture = prev?.highestAlertedPosture ?: threat.posture,
                    lastSeenPosture = threat.posture,
                    wasImminentProximity = imminentNow || (prev?.wasImminentProximity == true && threat.posture == PostureColor.RED),
                    lastAlertedAtMs = prev?.lastAlertedAtMs ?: nowMs,
                    lastSeenOnMonitorAtMs = nowMs
                )
            }
        }

        if (triggered.isEmpty()) {
            return MonitorAlertAction(
                shouldAlert = false,
                updatedMemory = nextMemory
            )
        }

        val bestPair = triggered.sortedWith(
            compareByDescending<Pair<EvaluatedThreat, AlertReason>> { it.first.posture.ordinal }
                .thenBy { if (it.second == AlertReason.IMMINENT_PROXIMITY) 0 else 1 }
                .thenBy { it.first.agency.priorityRank }
                .thenBy { it.first.effectiveProximityM }
        ).first()
        val lead = bestPair.first
        val reason = bestPair.second
        val tier = when {
            reason == AlertReason.IMMINENT_PROXIMITY || lead.posture == PostureColor.RED -> Tier.STRONG
            lead.posture == PostureColor.ORANGE -> Tier.MEDIUM
            else -> Tier.WEAK
        }
        val agencyText = lead.agency.friendlyLabel
        val subjectSuffix = when {
            lead.whatCode.equals("AGENT", ignoreCase = true) -> " agent"
            lead.isDrone -> " drone"
            lead.isAircraft -> " aircraft"
            else -> ""
        }
        val spoken = when {
            reason == AlertReason.IMMINENT_PROXIMITY || lead.posture == PostureColor.RED ->
                "$agencyText$subjectSuffix imminent proximity"
            reason == AlertReason.POSTURE_ESCALATION ->
                "$agencyText$subjectSuffix approaching"
            else ->
                "$agencyText$subjectSuffix nearby"
        }
        val title = lead.label.ifBlank { agencyText }
        return MonitorAlertAction(
            shouldAlert = true,
            reason = reason,
            leadThreat = lead,
            triggeredUuids = triggered.mapTo(LinkedHashSet()) { it.first.uuid },
            tier = tier,
            spokenText = spoken,
            titleText = title,
            updatedMemory = nextMemory
        )
    }

    fun isThreatMuted(context: Context, threat: EvaluatedThreat, nowMs: Long): Boolean {
        if (AlertMutes.isMuted(context, threat.uuid, nowMs)) return true
        if (AlertMutes.isMuted(context, "kokoho:${threat.uuid}", nowMs)) return true
        threat.hardwareIdentifier?.takeIf { it.isNotBlank() }?.let { hw ->
            if (AlertMutes.isMuted(context, hw, nowMs)) return true
        }
        for (b in threat.evidenceSources) {
            if (AlertMutes.isMuted(context, b.facetKey, nowMs)) return true
            val rawMac = b.facetKey.removePrefix("hw:mac:")
                .removePrefix("hw:kit:bwc:")
                .removePrefix("hw:kit:printer:")
                .removePrefix("hw:kit:radio:")
                .removePrefix("uas:mac:")
            if (rawMac != b.facetKey && AlertMutes.isMuted(context, rawMac, nowMs)) return true
        }
        return false
    }

    fun onPostureEvaluated(context: Context, snapshot: PostureSnapshot, nowMs: Long = snapshot.evaluatedAtMs): MonitorAlertAction {
        if (!org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning ||
            org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
        ) {
            return MonitorAlertAction(shouldAlert = false, updatedMemory = memoryByUuid)
        }
        if (inSummaryUpdate.get() == true) {
            return MonitorAlertAction(shouldAlert = false, updatedMemory = memoryByUuid)
        }
        val enabledAgencies = KokohoSignatures.getEnabledAgencies(context)
        val enabledAirAgencies = KokohoSignatures.getEnabledAircraftAgencies(context)
        val obsFix = org.tucsoncommunity.kokoho.service.ScanForegroundService.lastFix
        val action = synchronized(lock) {
            val computed = computeMonitorAlertAction(
                snapshot = snapshot,
                previousMemory = memoryByUuid,
                nowMs = nowMs,
                dedupeWindowMs = Prefs.dedupeWindowMs(context),
                alertsSilenced = Prefs.alertsSilenced(context),
                requireMapPresence = true,
                isEntityMuted = { t -> isThreatMuted(context, t, nowMs) },
                cautionLevel = Prefs.cautionLevel(context),
                radiusM = Prefs.cautionRadiusMeters(context),
                isAgencyAllowed = { t ->
                    val combinedMilLabel = "${t.label} ${t.recurrenceSummary}"
                    val isMilitaryThreat = t.agency == KokohoAgency.MILITARY ||
                        KokohoSignatures.isMilitaryOrPmcLabelOrCategory(t.agency.id, combinedMilLabel)
                    if (isMilitaryThreat) {
                        val facetKeys = t.evidenceSources.map { it.facetKey }
                        val branchFacets = if (!t.aircraftHex.isNullOrBlank()) facetKeys + "adsb:icao:${t.aircraftHex}" else facetKeys
                        KokohoSignatures.isMilitaryAlertEnabled(
                            context = context,
                            label = combinedMilLabel,
                            facets = branchFacets,
                            exactAgency = t.agency.id
                        )
                    } else if (t.isAircraft) {
                        t.agency in enabledAirAgencies || t.agency in enabledAgencies
                    } else {
                        t.agency in enabledAgencies
                    }
                },
                observerLat = obsFix?.latitude,
                observerLon = obsFix?.longitude
            )
            memoryByUuid = computed.updatedMemory
            computed
        }
        NotificationHelper.updateServiceNotification(context, precomputedSnapshot = snapshot)
        if (action.shouldAlert && action.leadThreat != null) {
            recordedActionsForTest += action
            val lead = action.leadThreat
            val cat = when {
                lead.isDrone -> Category.DRONE
                lead.isAircraft -> Category.AIRCRAFT
                lead.whatCode.equals("AGENT", ignoreCase = true) ||
                    lead.evidenceSources.any { it.kind == "COMPANION_BODY_CAM" || it.facetKey.startsWith("hw:kit:bwc:", ignoreCase = true) } ->
                    Category.BODY_CAM
                lead.evidenceSources.any { it.kind == "COMPANION_PRINTER" || it.facetKey.startsWith("hw:kit:printer:", ignoreCase = true) } ->
                    Category.MOBILE_PRINTER
                lead.evidenceSources.isNotEmpty() && lead.evidenceSources.all { it.facetKey.startsWith("rf:", ignoreCase = true) } ->
                    Category.RADIO
                else -> Category.PUBLIC_SAFETY
            }
            val off = Prefs.categoryAlertsOff(context, cat)
            val hit = Hit(
                category = cat,
                label = action.titleText,
                confidence = lead.combinedConfidence,
                evidence = lead.recurrenceSummary.ifBlank { action.titleText },
                source = "Monitor posture (${action.reason?.name ?: lead.posture.name})"
            )
            NotificationHelper.sendMapAlert(
                context = context,
                key = "kokoho:${lead.uuid}",
                hit = hit,
                lat = lead.lat,
                lon = lead.lon,
                banner = AlertKind.BANNER !in off
            )
            AlertPlayer.play(
                context = context,
                tier = action.tier,
                spoken = action.spokenText,
                following = action.reason == AlertReason.IMMINENT_PROXIMITY,
                off = off
            )
        }
        return action
    }

    /**
     * Push-driven panic alert handler invoked immediately from `KokohoRuntime` whenever a live
     * SSE `panic_alert` frame or Hub panic update arrives, so lockscreen KYR alerts trigger
     * without waiting for any UI polling tick.
     */
    fun onPanicAlertReceived(
        context: Context,
        panic: KokohoHubClient.RemotePanicAlert
    ): PanicAlertManager.ActivePanicUiState? {
        recordedPanicsForTest += panic
        val myLatLon = PanicAlertManager.currentDeviceLatLon(context)
        return PanicAlertManager.evaluateProximity(context, myLatLon?.first, myLatLon?.second)
    }

    fun reset() {
        synchronized(lock) {
            memoryByUuid = emptyMap()
        }
        recordedActionsForTest.clear()
        recordedPanicsForTest.clear()
    }

    fun resetForTest() = reset()
}
