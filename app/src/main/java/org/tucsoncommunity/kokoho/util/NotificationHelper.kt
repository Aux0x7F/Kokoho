package org.tucsoncommunity.kokoho.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.service.ScanForegroundService

object NotificationHelper {
    const val CHANNEL_SERVICE = "rf_sentinel_service"
    const val CHANNEL_ALERTS = "rf_sentinel_alerts"
    private const val ALERT_NOTIFICATION_ID_BASE = 1000
    const val SERVICE_NOTIFICATION_ID = 1

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)

        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE, "Scanner status", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Ongoing passive-scan service notification" }

        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS, "Equipment alerts", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts when watchlisted equipment is detected nearby"
            setSound(null, null)
            enableVibration(false)
        }

        nm.createNotificationChannel(serviceChannel)
        nm.createNotificationChannel(alertChannel)
    }

    @Volatile private var cachedOpenAppPi: PendingIntent? = null
    @Volatile private var cachedStopServicePi: PendingIntent? = null
    @Volatile private var lastNotifiedSignature: String? = null
    @Volatile private var lastNotifyAtMs: Long = 0L
    @Volatile private var legacyCleanedOnce: Boolean = false

    private fun openAppIntent(context: Context): PendingIntent {
        cachedOpenAppPi?.let { return it }
        val app = context.applicationContext
        val intent = Intent(app, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return PendingIntent.getActivity(
            app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { cachedOpenAppPi = it }
    }

    private fun stopServiceIntent(context: Context): PendingIntent {
        cachedStopServicePi?.let { return it }
        val app = context.applicationContext
        return PendingIntent.getBroadcast(
            app, 1,
            Intent(app, org.tucsoncommunity.kokoho.receiver.StopAppReceiver::class.java)
                .setAction(ScanForegroundService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { cachedStopServicePi = it }
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        cachedOpenAppPi = null
        cachedStopServicePi = null
        lastNotifiedSignature = null
        lastNotifyAtMs = 0L
        legacyCleanedOnce = false
    }

    @JvmOverloads
    fun currentPostureSummary(
        context: Context,
        nowMs: Long? = null,
        precomputedSnapshot: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null
    ): Pair<String, String?> {
        val snap = precomputedSnapshot ?: runCatching {
            org.tucsoncommunity.kokoho.posture.PostureAlertSubscriber.withSuppressedDispatch {
                if (nowMs != null) {
                    org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.evaluate(context, nowMs)
                } else {
                    org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekLatestSnapshot()
                        ?: org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.peekImmediateMapSnapshot(context)
                }
            }
        }.getOrNull()
        val groups = snap?.monitorGroups.orEmpty()
        if (groups.isEmpty()) {
            return "No threats detected" to null
        }
        val agencies = groups.joinToString(", ") { it.agency.friendlyLabel }
        val nearest = groups.flatMap { it.distinctUnits }.minByOrNull { it.nearestEdgeDistanceM }
            ?: groups.first().leadThreat
        val effNowMs = nowMs ?: System.currentTimeMillis()
        val distPart = if (nearest.nearestEdgeDistanceM <= 15.0) {
            "±${org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(context, nearest.uncertaintyRadiusM)}"
        } else {
            val edge = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(context, nearest.nearestEdgeDistanceM)
            val rad = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatShortDistance(context, nearest.uncertaintyRadiusM)
            "$edge (±$rad)"
        }
        val staleness = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.formatStaleness(effNowMs, nearest.lastSeenMs)
        return "$agencies · $distPart" to staleness
    }

    @JvmOverloads
    fun buildServiceNotification(
        context: Context,
        @Suppress("UNUSED_PARAMETER") text: String = "",
        precomputedSnapshot: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null
    ): Notification {
        val discreet = Prefs.discreetMode(context)
        val (titleLine, subLine) = currentPostureSummary(context, precomputedSnapshot = precomputedSnapshot)
        val stop = stopServiceIntent(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setContentTitle(if (discreet) context.getString(R.string.app_name) else titleLine)
            .setSmallIcon(R.drawable.ic_tile_scan)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent(context))
            .addAction(0, "Stop", stop)
        if (!discreet && !subLine.isNullOrBlank()) {
            builder.setContentText(subLine)
        }
        lastNotifiedSignature = "$discreet|$titleLine|${subLine.orEmpty()}"
        lastNotifyAtMs = System.currentTimeMillis()
        return builder.build()
    }

    @JvmOverloads
    fun updateServiceNotification(
        context: Context,
        text: String = "",
        precomputedSnapshot: org.tucsoncommunity.kokoho.posture.PostureSnapshot? = null,
        force: Boolean = false
    ) {
        if (!ScanForegroundService.isRunning || ScanForegroundService.isExplicitlyStopped()) return
        try {
            val now = System.currentTimeMillis()
            val discreet = Prefs.discreetMode(context)
            val (titleLine, subLine) = currentPostureSummary(context, precomputedSnapshot = precomputedSnapshot)
            val sig = "$discreet|$titleLine|${subLine.orEmpty()}"
            val returningToGreen = titleLine.contains("No threats detected", ignoreCase = true) &&
                sig != lastNotifiedSignature
            if (!force && !returningToGreen && now - lastNotifyAtMs < 4_500L) return
            if (!force && sig == lastNotifiedSignature && now - lastNotifyAtMs < 30_000L) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (!legacyCleanedOnce) {
                legacyCleanedOnce = true
                runCatching {
                    nm.activeNotifications.filter { it.id >= ALERT_NOTIFICATION_ID_BASE }.forEach { nm.cancel(it.id) }
                }
            }
            nm.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(context, text, precomputedSnapshot))
        } catch (e: SecurityException) {
            // Notifications denied.
        }
    }

    fun sendMapAlert(
        context: Context, key: String, hit: Hit,
        @Suppress("UNUSED_PARAMETER") target: Class<out android.app.Activity> = MainActivity::class.java,
        lat: Double? = null, lon: Double? = null,
        @Suppress("UNUSED_PARAMETER") online: String? = null,
        banner: Boolean = true,
        @Suppress("UNUSED_PARAMETER") shown: String? = null
    ) {
        recordAlert(context, key, null, hit, null, false, lat, lon, card = banner)
        updateServiceNotification(context)
    }

    private fun recordAlert(
        context: Context, key: String, mac: String?, hit: Hit, rssi: Int?, following: Boolean,
        lat: Double?, lon: Double?, card: Boolean = true
    ) {
        runCatching {
            val tag = Prefs.gpsTaggingEnabled(context)
            val here = ScanForegroundService.lastFix
            org.tucsoncommunity.kokoho.data.AlertLog.add(
                context, key, mac, hit, rssi, following,
                if (tag) lat ?: here?.latitude else null, if (tag) lon ?: here?.longitude else null
            )
        }
        if (card) runCatching {
            org.tucsoncommunity.kokoho.ui.AlertCards.publish(org.tucsoncommunity.kokoho.ui.AlertCards.Card(
                key, mac, hit.label, hit.evidence, hit.category, hit.confidence, following, rssi, lat, lon, System.currentTimeMillis()))
        }
    }

    fun sendAlert(context: Context, mac: String, hit: Hit, rssi: Int, following: Boolean = false, via: String? = null, banner: Boolean = true) {
        val rid = org.tucsoncommunity.kokoho.service.DeviceRegistry.get(mac)?.remoteId?.takeIf { it.hasPosition }
        recordAlert(context, mac, mac, hit, rssi, following, rid?.latitude, rid?.longitude, card = banner)
        updateServiceNotification(context)
    }
}
