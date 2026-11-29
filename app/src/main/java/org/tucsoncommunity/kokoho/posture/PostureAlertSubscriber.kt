package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.data.AlertKind
import org.tucsoncommunity.kokoho.data.AlertMutes
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.detect.Tier
import org.tucsoncommunity.kokoho.util.AlertPlayer
import org.tucsoncommunity.kokoho.util.NotificationHelper
import org.tucsoncommunity.kokoho.util.Prefs
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max

/**
 * Single-brain audio and notification subscriber wired directly into [KokohoPostureEngine.evaluate].
 *
 * Enforces strict 1:1 parity between `Monitor` (`PostureSnapshot.activeThreats`) and audio/notifications:
 *  - Fires [AlertPlayer.play] + [NotificationHelper.sendMapAlert] ONLY when a threat entity newly surfaces
 *    on `Monitor`, escalates posture (`YELLOW -> ORANGE`, `ORANGE -> RED`, `YELLOW -> RED`), or newly
 *    enters `IMMINENT PROXIMITY`.
 *  - Submerged emitters, suppressed retail/infrastructure signals, and stationary un-escalated repeats
 *    produce zero phantom beeps.
 */
object PostureAlertSubscriber {

    enum class AlertReason {
        NEW_MONITOR_ENTITY,
        POSTURE_ESCALATION,
        IMMINENT_PROXIMITY
    }

    data class EntityAlertMemory(
        val uuid: String,
        val highestAlertedPosture: PostureColor,
        val lastSeenPosture: PostureColor,
        val wasImminentProximity: Boolean,
        val lastAlertedAtMs: Long,
        val lastSeenOnMonitorAtMs: Long
    )

    data class MonitorAlertAction(
        val shouldAlert: Boolean,
        val reason: AlertReason? = null,
        val leadThreat: EvaluatedThreat? = null,
        val triggeredUuids: Set<String> = emptySet(),
        val tier: Tier = Tier.MEDIUM,
        val spokenText: String? = null,
        val titleText: String = "",
        val updatedMemory: Map<String, EntityAlertMemory> = emptyMap()
    )

    private val lock = Any()
    private var memoryByUuid: Map<String, EntityAlertMemory> = emptyMap()
    private val inSummaryUpdate = ThreadLocal<Boolean>()
    val recordedActionsForTest = CopyOnWriteArrayList<MonitorAlertAction>()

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

    /**
     * Pure, deterministic state transition evaluator for single-brain `Monitor` alerts.
     */
    fun computeMonitorAlertAction(
        snapshot: PostureSnapshot,
        previousMemory: Map<String, EntityAlertMemory>,
        nowMs: Long = snapshot.evaluatedAtMs,
        dedupeWindowMs: Long = 10 * 60_000L,
        alertsSilenced: Boolean = false,
        isEntityMuted: (EvaluatedThreat) -> Boolean = { false }
    ): MonitorAlertAction {
        val retentionMs = max(dedupeWindowMs, 30 * 60_000L)
        val nextMemory = LinkedHashMap<String, EntityAlertMemory>()
        for ((id, mem) in previousMemory) {
            if (nowMs - mem.lastSeenOnMonitorAtMs <= retentionMs) {
                nextMemory[id] = mem
            }
        }

        val triggered = ArrayList<Pair<EvaluatedThreat, AlertReason>>()
        for (threat in snapshot.activeThreats) {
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
        val spoken = when {
            reason == AlertReason.IMMINENT_PROXIMITY || lead.posture == PostureColor.RED ->
                "$agencyText imminent proximity"
            reason == AlertReason.POSTURE_ESCALATION ->
                "$agencyText approaching"
            else ->
                "$agencyText nearby"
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
        if (inSummaryUpdate.get() == true) {
            return MonitorAlertAction(shouldAlert = false, updatedMemory = memoryByUuid)
        }
        val action = synchronized(lock) {
            val computed = computeMonitorAlertAction(
                snapshot = snapshot,
                previousMemory = memoryByUuid,
                nowMs = nowMs,
                dedupeWindowMs = Prefs.dedupeWindowMs(context),
                alertsSilenced = Prefs.alertsSilenced(context),
                isEntityMuted = { t -> isThreatMuted(context, t, nowMs) }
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
                off = off
            )
        }
        return action
    }

    fun reset() {
        synchronized(lock) {
            memoryByUuid = emptyMap()
        }
        recordedActionsForTest.clear()
    }
}
