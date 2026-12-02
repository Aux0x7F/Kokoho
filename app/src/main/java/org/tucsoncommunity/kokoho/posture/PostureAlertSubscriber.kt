package org.tucsoncommunity.kokoho.posture

import android.content.Context
import org.tucsoncommunity.kokoho.detect.Tier
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Compatibility facade whose types and methods delegate to [KokohoAlertDriver].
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

    val recordedActionsForTest: CopyOnWriteArrayList<MonitorAlertAction>
        get() = KokohoAlertDriver.recordedActionsForTest

    fun <T> withSuppressedDispatch(block: () -> T): T =
        KokohoAlertDriver.withSuppressedDispatch(block)

    fun isImminentProximity(threat: EvaluatedThreat, nowMs: Long): Boolean =
        KokohoAlertDriver.isImminentProximity(threat, nowMs)

    fun computeMonitorAlertAction(
        snapshot: PostureSnapshot,
        previousMemory: Map<String, EntityAlertMemory>,
        nowMs: Long = snapshot.evaluatedAtMs,
        dedupeWindowMs: Long = 10 * 60_000L,
        alertsSilenced: Boolean = false,
        isEntityMuted: (EvaluatedThreat) -> Boolean = { false }
    ): MonitorAlertAction = KokohoAlertDriver.computeMonitorAlertAction(
        snapshot = snapshot,
        previousMemory = previousMemory,
        nowMs = nowMs,
        dedupeWindowMs = dedupeWindowMs,
        alertsSilenced = alertsSilenced,
        requireMapPresence = snapshot.mapThreats.isNotEmpty(),
        isEntityMuted = isEntityMuted
    )

    fun isThreatMuted(context: Context, threat: EvaluatedThreat, nowMs: Long): Boolean =
        KokohoAlertDriver.isThreatMuted(context, threat, nowMs)

    fun onPostureEvaluated(
        context: Context,
        snapshot: PostureSnapshot,
        nowMs: Long = snapshot.evaluatedAtMs
    ): MonitorAlertAction = KokohoAlertDriver.onPostureEvaluated(context, snapshot, nowMs)

    fun reset() {
        KokohoAlertDriver.reset()
    }

    fun resetForTest() {
        KokohoAlertDriver.reset()
    }
}
