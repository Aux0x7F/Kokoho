package org.tucsoncommunity.kokoho.runtime

import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.PostureAlertSubscriber
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor

/**
 * Immutable live sharing, enrollment, scanning, and Hub SSE transport posture.
 */
data class ShareState(
    val auxnetEnabled: Boolean = true,
    val contributionAllowed: Boolean = false,
    val sharingActive: Boolean = false,
    val enrolled: Boolean = false,
    val seatRole: String = "",
    val sseStatus: String = "idle",
    val sseConnected: Boolean = false,
    val scanningRunning: Boolean = false,
    val usbState: UsbSensorSupervisor.State = UsbSensorSupervisor.State.ONBOARD_ONLY
)

/**
 * Deduplicated projection key for the observer-only home-screen widget.
 * Excludes volatile evaluation timestamps so identical posture/sensor states
 * never trigger redundant widget redraws.
 */
data class WidgetRenderState(
    val isRunning: Boolean,
    val color: PostureColor,
    val headline: String,
    val activeThreatCount: Int,
    val primaryThreatUuid: String?,
    val primaryThreatLabel: String?,
    val primaryThreatProximityM: Int?,
    val usbState: UsbSensorSupervisor.State,
    val wifiThrottled: Boolean
)

/**
 * One-shot reactive runtime events emitted on [KokohoRuntime.eventsFlow].
 */
sealed class KokohoRuntimeEvent {
    data class PanicAlertReceived(
        val panic: KokohoHubClient.RemotePanicAlert
    ) : KokohoRuntimeEvent()

    data class ThreatAlertTriggered(
        val action: PostureAlertSubscriber.MonitorAlertAction
    ) : KokohoRuntimeEvent()

    data class UsbDisconnected(
        val deviceName: String,
        val reason: String,
        val unexpectedDrop: Boolean
    ) : KokohoRuntimeEvent()

    data class SyncCompleted(
        val source: String,
        val seq: Long = 0L,
        val completedAtMs: Long = System.currentTimeMillis()
    ) : KokohoRuntimeEvent()
}
