package org.tucsoncommunity.kokoho.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.tucsoncommunity.kokoho.service.ScanForegroundService

/**
 * Non-exported BroadcastReceiver invoked by the ongoing service notification's "Stop" action.
 * Performs a clean, full shutdown of foreground scanning, background Hub SSE sync, the ongoing
 * notification, and the MainActivity task (`finishAndRemoveTask()`).
 */
class StopAppReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ScanForegroundService.requestFullAppStop(context)
    }
}
