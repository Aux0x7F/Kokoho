package org.tucsoncommunity.kokoho.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import androidx.core.location.LocationListenerCompat
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.tucsoncommunity.kokoho.KokohoApp
import org.tucsoncommunity.kokoho.data.AlertKind
import org.tucsoncommunity.kokoho.data.DetectionEntity
import org.tucsoncommunity.kokoho.data.KnownDeviceEntity
import org.tucsoncommunity.kokoho.data.LastHeard
import org.tucsoncommunity.kokoho.data.WhitelistCache
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.detect.DroneProximity
import org.tucsoncommunity.kokoho.detect.EvidenceFusion
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.detect.RemoteId
import org.tucsoncommunity.kokoho.detect.SignatureEngine
import org.tucsoncommunity.kokoho.detect.VendorDb
import org.tucsoncommunity.kokoho.oui.OuiWatchlist
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.usb.HeardBy
import org.tucsoncommunity.kokoho.util.AlertPlayer
import org.tucsoncommunity.kokoho.util.NotificationHelper
import org.tucsoncommunity.kokoho.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Passive, receive-only scanning service. Does not transmit, connect to,
 * jam, or interact with any detected device beyond reading its publicly
 * broadcast advertisement/beacon (BLE) or access-point announcement (WiFi).
 */
class ScanForegroundService : Service() {

    companion object {
        /** Radar beeps: start after the alert's own beeps, last up to 2 min, stop once the device is out of range. */
        private const val RADAR_QUIET_MS = 2_500L
        private const val OWNER_CHECK_MS = 30_000L
        private const val RADAR_HOLD_MS = 120_000L
        /** A watched talkgroup's call: the user asked for it, like a watched frequency. */
        const val P25_CONFIDENCE = 70
        /** A talkgroup's radio heard on the site's input, [snr] dB above the noise ([min]: the radio threshold): near you. */
        fun p25InputConfidence(snr: Int, min: Int) = if (snr >= min + 10) 75 else 60
        /** A talkgroup much busier than usual: probable, not certain (an event, a shift change, a drill). */
        private const val P25_UNUSUAL_CONFIDENCE = 55
        private const val P25_UNUSUAL_CHECK_MS = 5 * 60_000L
        /** One unusual-activity alert per talkgroup this often. */
        private const val P25_UNUSUAL_AGAIN_MS = 2 * 60 * 60_000L
        /** "GPS connected" again only after the fix was lost this long. */
        private const val GPS_RECONNECT_MS = 120_000L
        /** The latest position's time and accuracy, for the GPS dot (null: none while scanning). */
        @Volatile var gpsAt = 0L; private set
        @Volatile var gpsAccuracyM: Float? = null; private set
        /** How old the latest position may get before the GPS dot calls it lost: fixes come every ~20 s on balanced. */
        @Volatile var gpsStaleMs = 10_000L; private set
        /** No fused fix this long after asking (precise / balanced): raw GPS and network fill in. */
        private const val FUSED_SILENT_FAST_MS = 15_000L
        private const val FUSED_SILENT_MS = 30_000L

        private const val TAG = "ScanForegroundService"
        const val ACTION_STOP = "org.tucsoncommunity.kokoho.action.STOP"
        /** Re-evaluates location updates, e.g. after trace recording starts or stops. */
        const val ACTION_REFRESH_LOCATION = "org.tucsoncommunity.kokoho.action.REFRESH_LOCATION"
        /** Re-applies Sentinel Link (joined, left, sharing switched) to a running scan. */
        const val ACTION_REFRESH_LINK = "org.tucsoncommunity.kokoho.action.REFRESH_LINK"
        const val ACTION_RESCAN = "org.tucsoncommunity.kokoho.action.RESCAN"
        /** Legacy snapshot action (no-op after Unified DB v2 removed RF Sentinel Snapshots). */
        const val ACTION_SNAPSHOT = "org.tucsoncommunity.kokoho.action.SNAPSHOT"

        fun snapshotNow(context: Context, said: (String) -> Unit) {
            android.os.Handler(Looper.getMainLooper()).post { said("Snapshots removed in Unified DB v2") }
        }

        /** Android downgrades an unfiltered BLE scan to opportunistic after ~30 min; restart before. */
        private const val BLE_RESTART_INTERVAL_MS = 25 * 60 * 1000L
        /** Bluetooth back on this soon after it went off: Android restarting it after a crash, not you turning it off. */
        private const val BT_RESTART_MS = 15_000L
        /** Active BLE zero-packet stall watchdog thresholds: 18 s while moving (>= 1.5 m/s), 30 s stationary, 120 s screen-off. */
        internal const val BLE_SILENCE_MOVING_MS = 18_000L
        internal const val BLE_SILENCE_STATIONARY_MS = 30_000L
        internal const val BLE_SILENCE_SCREEN_OFF_MS = 120_000L
        internal const val BLE_MOVING_SPEED_MPS = 1.5f
        /** Reserve SCAN_MODE_LOW_LATENCY for active driving (>= 15 mph = 6.7 m/s) or pinpoint locating. */
        internal const val BLE_LOW_LATENCY_SPEED_MPS = 6.7f
        internal const val BLE_BATCH_REPORT_DELAY_MS = 1_500L
        private const val BLE_SILENCE_MS = BLE_SILENCE_STATIONARY_MS

        internal fun computeBleSilenceThresholdMs(
            speedMps: Float?,
            screenInteractive: Boolean = true
        ): Long = when {
            !screenInteractive -> BLE_SILENCE_SCREEN_OFF_MS
            speedMps != null && speedMps.isFinite() && speedMps >= BLE_MOVING_SPEED_MPS -> BLE_SILENCE_MOVING_MS
            else -> BLE_SILENCE_STATIONARY_MS
        }

        internal fun resolveBleBatchReportDelayMs(locating: Boolean): Long =
            if (locating) 0L else BLE_BATCH_REPORT_DELAY_MS

        internal fun resolveBleScanMode(
            preferredMode: Int,
            easedForAudio: Boolean,
            @Suppress("UNUSED_PARAMETER") screenInteractive: Boolean,
            speedMps: Float?,
            @Suppress("UNUSED_PARAMETER") isStationary: Boolean,
            locating: Boolean = false
        ): Int {
            if (preferredMode != android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY) {
                return preferredMode
            }
            if (easedForAudio) {
                return android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED
            }
            val driving = speedMps != null && speedMps.isFinite() && speedMps >= BLE_LOW_LATENCY_SPEED_MPS
            return if (driving || locating) {
                android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY
            } else {
                android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED
            }
        }
        internal fun resolveBleScanMode(
            ctx: org.tucsoncommunity.kokoho.capture.PowerAndMobilityContext,
            preferredMode: Int,
            easedForAudio: Boolean
        ): Int = org.tucsoncommunity.kokoho.capture.ScanPowerBudgetPolicy.resolve(
            ctx = ctx,
            preferredBleMode = preferredMode,
            easedForAudio = easedForAudio
        ).bleScanMode

        internal fun parseBatteryState(intent: Intent?): Pair<Boolean, Int>? {
            if (intent == null) return null
            val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
            val pct = if (level >= 0 && scale > 0) {
                ((level * 100) / scale).coerceIn(0, 100)
            } else {
                100
            }
            return isCharging to pct
        }

        internal const val POSTURE_SHARE_EVAL_ACTIVE_FLOOR_MS = 15_000L
        internal const val POSTURE_IMMEDIATE_EVAL_MIN_GAP_MS = 250L

        internal fun shouldBackOffWifiWatchdog(
            travelMode: org.tucsoncommunity.kokoho.capture.TravelMode,
            screenInteractive: Boolean,
            wifiLastStatus: String,
            elapsedSinceResultMs: Long,
            effectiveSilenceMs: Long
        ): Boolean {
            if (travelMode != org.tucsoncommunity.kokoho.capture.TravelMode.STOPPED) return false
            val deferredOrScreenOff = !screenInteractive || wifiLastStatus == WifiScanEngine.STATUS_DEFERRED
            if (!deferredOrScreenOff) return false
            val backedOffThresholdMs = maxOf(effectiveSilenceMs * 4L, MAX_SILENCE_MS)
            return elapsedSinceResultMs <= backedOffThresholdMs
        }

        internal fun shouldTriggerImmediatePostureEval(
            wallNowMs: Long,
            lastImmediateEvalWallMs: Long,
            isNewTierAEmitter: Boolean,
            minGapMs: Long = POSTURE_IMMEDIATE_EVAL_MIN_GAP_MS
        ): Boolean {
            if (isNewTierAEmitter) return true
            if (lastImmediateEvalWallMs <= 0L) return true
            if (wallNowMs < lastImmediateEvalWallMs) return true
            return (wallNowMs - lastImmediateEvalWallMs) >= minGapMs
        }

        internal fun computePostureShareEvalFloorMs(
            travelMode: org.tucsoncommunity.kokoho.capture.TravelMode,
            hasActiveThreats: Boolean,
            isFlaggedOrTierA: Boolean
        ): Long = if (
            travelMode == org.tucsoncommunity.kokoho.capture.TravelMode.STOPPED &&
            !hasActiveThreats &&
            !isFlaggedOrTierA
        ) {
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.STATIONARY_QUIET_EVAL_COALESCE_MS
        } else {
            POSTURE_SHARE_EVAL_ACTIVE_FLOOR_MS
        }

        private const val BLE_RESTART_WINDOW_MS = 30_000L
        private const val BLE_RESTART_MAX_PER_WINDOW = 3
        private const val BLE_RESTART_MIN_GAP_MS = 10_000L
        private const val BLE_RESTART_STOP_PAUSE_MS = 150L
        private const val USB_BUS_RECONCILE_INTERVAL_MS = 25_000L

        /** After the screen comes on, the unfiltered BLE scan should be delivering again within this long. */
        private const val SCREEN_ON_CHECK_MS = 10_000L
        private const val WIFI_SILENCE_MS = 3 * 60_000L
        private const val MAX_SILENCE_MS = 16 * 60_000L

        /** At most one logged row per device per this interval (BLE repeats many times a second). */
        private const val LOG_THROTTLE_MS = 30_000L

        /** Re-run identification/signatures per device at most this often; RSSI still updates every advert. */
        private const val CLASSIFY_INTERVAL_MS = 2_000L

        internal const val STATUS_INTERVAL_SCREEN_ON_MS = 30_000L
        internal const val STATUS_INTERVAL_SCREEN_OFF_MS = 60_000L
        /** Maximum safety cap for a deterministic CPU wake slice; always released in `finally`. */
        internal const val WAKE_SLICE_MAX_MS = 3_000L
        /** Indoor GPS-jitter immune stationary break thresholds: >= 25 m anchor displacement OR 2 consecutive precise (<= 20 m) fixes >= 2.5 m/s (5.6 mph). */
        internal const val STATIONARY_SPEED_THRESHOLD_MPS = 2.5f
        internal const val STATIONARY_DISPLACEMENT_M = 25.0
        internal const val STATIONARY_PRECISE_ACCURACY_MAX_M = 20f
        internal const val STATIONARY_CONSECUTIVE_MOVING_FIXES = 2
        internal const val STATIONARY_DWELL_MS = 120_000L
        internal const val GPS_ACTIVE_FLAGGED_MAX_AGE_MS = 60_000L
        internal const val GPS_ACTIVE_FLAGGED_MIN_RSSI = -78
        internal const val GPS_ACTIVE_FLAGGED_MAX_DISTANCE_M = 250.0
        internal const val GPS_PINPOINT_INTERVAL_MS = 1_000L
        internal const val GPS_FAST_INTERVAL_MS = 2_000L
        internal const val GPS_STATIONARY_INTERVAL_MS = 60_000L
        internal const val GPS_STATIONARY_MIN_DISTANCE_M = 20f
        internal const val WIFI_POLL_SCREEN_ON_MIN_MS = 25_000L
        internal const val WIFI_POLL_SCREEN_OFF_MIN_MS = 45_000L

        internal fun isCloseLiveFlaggedForGps(
            d: DeviceRegistry.Snapshot,
            nowMs: Long
        ): Boolean {
            if (!org.tucsoncommunity.kokoho.ui.LiveWindow.alerting(d, nowMs)) return false
            val ageMs = nowMs - d.lastSeen
            if (ageMs !in 0L..GPS_ACTIVE_FLAGGED_MAX_AGE_MS) return false
            val strongSignal = d.rssi >= GPS_ACTIVE_FLAGGED_MIN_RSSI
            val closeDistance = d.distanceM.isFinite() && d.distanceM > 0.0 && d.distanceM <= GPS_ACTIVE_FLAGGED_MAX_DISTANCE_M
            return strongSignal || closeDistance
        }

        internal fun shouldTriggerUrgentRadioPostureEval(
            isLocalUplinkOrP25Voice: Boolean,
            isHighConfidenceFlagged: Boolean,
            isRepeat: Boolean
        ): Boolean = !isRepeat && (isLocalUplinkOrP25Voice || isHighConfidenceFlagged)

        internal fun resolveGpsPowerMode(
            isStationary: Boolean,
            screenInteractive: Boolean,
            mapVisible: Boolean,
            locating: Boolean,
            hasActiveFlagged: Boolean
        ): GpsPowerMode = when {
            locating -> GpsPowerMode.PINPOINT_FAST
            !screenInteractive && isStationary && !mapVisible && !hasActiveFlagged -> GpsPowerMode.STATIONARY_RELAXED
            else -> GpsPowerMode.ACTIVE_FAST
        }

        internal fun computeWifiPollDelayMs(
            prefsIntervalMs: Long,
            isThrottled: Boolean,
            cruising: Boolean,
            screenInteractive: Boolean,
            budget: org.tucsoncommunity.kokoho.capture.ScanBudgetSpec? = null
        ): Long {
            val screenOnMin = budget?.wifiPollScreenOnMs ?: WIFI_POLL_SCREEN_ON_MIN_MS
            val screenOffMin = budget?.wifiPollScreenOffMs ?: WIFI_POLL_SCREEN_OFF_MIN_MS
            return when {
                !screenInteractive && !cruising -> maxOf(prefsIntervalMs, screenOffMin)
                !isThrottled && cruising -> when (budget?.tier) {
                    org.tucsoncommunity.kokoho.capture.ScanBudgetTier.LOW_BATTERY -> maxOf(prefsIntervalMs, screenOnMin)
                    else -> minOf(prefsIntervalMs, PassByWifiScanScheduler.UNTHROTTLED_CRUISING_MIN_GAP_MS)
                }
                isThrottled && cruising -> maxOf(screenOnMin, PassByWifiScanScheduler.CRUISING_ROUTINE_MIN_GAP_MS)
                else -> maxOf(prefsIntervalMs, screenOnMin)
            }
        }

        internal fun shouldPostServiceNotification(lastText: String?, nextText: String): Boolean =
            lastText != nextText

        /**
         * Acquires [lock] with a bounded safety cap ([maxMs]) for a short work slice and ALWAYS
         * releases it in `finally` (even when [block] throws) so the CPU returns to deep sleep
         * immediately after housekeeping or scan-request work finishes.
         */
        internal inline fun <T> withWakeSlice(
            lock: PowerManager.WakeLock?,
            maxMs: Long = WAKE_SLICE_MAX_MS,
            block: () -> T
        ): T {
            val acquired = runCatching {
                if (lock != null) {
                    lock.acquire(maxMs)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            return try {
                block()
            } finally {
                if (acquired) {
                    runCatching {
                        if (lock?.isHeld == true) {
                            lock.release()
                        }
                    }
                }
            }
        }
        private const val HISTORY_FLUSH_MS = 60_000L
        /** A device page's details are saved at least this often while it's heard (and whenever its matches change). */
        private const val DETAILS_SAVE_MS = 5 * 60_000L
        /** Saved device pages kept (newest first, plus every favourite / named / noted device): a few KB each. */
        private const val DETAILS_KEEP = 10_000
        private const val DRONE_OVERHEAD_REPEAT_MS = 5 * 60_000L
        private const val KNOWN_ALPR_REPEAT_MS = 30 * 60_000L
        private const val CELL_CHECK_MS = 15_000L
        private const val CELL_REPEAT_MS = 30 * 60_000L
        private const val PLACING_MAX_AGE_MS = 30_000L
        private const val ESP_HIT_TTL_MS = 5 * 60_000L
        /** Sentinel Link: what this phone gathers goes out about this often. */
        private const val LINK_FLUSH_MS = 1_000L
        /** A device this phone (or its hardware) heard this recently isn't taken from another Sentinel. */
        private const val HEARD_HERE_MS = 10_000L
        /** Mesh: how often the send queue is checked, the shortest gap for a watchlist match, a presence packet, the name. */
        private const val MESH_TICK_MS = 5_000L
        private const val MESH_MIN_GAP_MS = 15_000L
        private const val MESH_PRESENCE_MS = 10 * 60_000L
        private const val MESH_NAME_MS = 10 * 60_000L
        private const val MQTT_TICK_MS = 5_000L
        private const val MQTT_PRESENCE_MS = 60_000L
        /** Packets per tick at most: a burst of new devices goes out over a few ticks. */
        private const val MQTT_MAX_PACKETS = 8
        private const val MQTT_PLANES_MS = 10_000L
        private const val MQTT_PLANE_PACKETS = 4
        private const val LINK_PLANES_MS = 5_000L
        /** A network fix this soon after a raw GPS fix is ignored. */
        private const val RAW_GPS_PREFERRED_MS = 10_000L
        private const val PLACING_MAX_ACCURACY_M = 50f
        /** Pinpointing: precise 1 s fixes for this long after a flagged device was last heard. */
        private const val LOCATING_HOLD_MS = 120_000L

        /**
         * Maps on screen (phone or car). While any is, location switches to precise
         * GPS so the devices they show are placed where they really were heard.
         */
        private val mapViewers = java.util.concurrent.atomic.AtomicInteger(0)
        val mapVisible: Boolean get() = mapViewers.get() > 0

        fun mapShown(context: Context) { mapViewers.incrementAndGet(); refreshLocation(context) }
        fun mapHidden(context: Context) { mapViewers.updateAndGet { (it - 1).coerceAtLeast(0) }; refreshLocation(context) }

        /** Re-applies the location mode of a running scan (never starts one). */
        private fun refreshLocation(context: Context) {
            // The debug demo pretends to scan: never start real location updates for it.
            if (!isRunning || org.tucsoncommunity.kokoho.ui.DemoData.fakeLocation != null) return
            runCatching {
                context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_REFRESH_LOCATION))
            }
        }

        /** Latest location fix while scanning (for the car map), or null. */
        @Volatile
        var lastFix: Location? = null
            private set

        /** Tests only: pretend the scanner has this fix. */
        @androidx.annotation.VisibleForTesting
        fun setLastFixForTest(l: Location?) { lastFix = l }

        /**
         * Monotonic/wall-clock aligned GPS scan-latency compensation: places delayed Wi-Fi/BLE
         * receptions (e.g. cached Android Wi-Fi ScanResults up to 30 s old while moving 35 m/s)
         * at the exact GPS coordinate where the packet arrived rather than the car's current spot.
         */
        @androidx.annotation.VisibleForTesting
        internal fun projectAlongBearing(
            lat: Double,
            lon: Double,
            speedMps: Double,
            bearingDeg: Double,
            seconds: Double
        ): Pair<Double, Double> {
            if (speedMps < 1.0 || seconds <= 0.0) return lat to lon
            val d = speedMps * seconds
            val rad = Math.toRadians(bearingDeg)
            val dLat = (d * kotlin.math.cos(rad)) / 110_540.0
            val lonScale = (111_320.0 * kotlin.math.cos(Math.toRadians(lat))).coerceAtLeast(1.0)
            val dLon = (d * kotlin.math.sin(rad)) / lonScale
            return (lat + dLat) to (lon + dLon)
        }

        @androidx.annotation.VisibleForTesting
        internal fun interpolatePositionAt(
            targetWallMs: Long,
            snapshot: List<Pair<Long, Location>>,
            fallback: Location,
            sysNow: Long = System.currentTimeMillis()
        ): DeviceRegistry.GeoSample {
            if (snapshot.isNotEmpty()) {
                val first = snapshot.first()
                val last = snapshot.last()
                if (targetWallMs <= first.first) {
                    val backSec = ((first.first - targetWallMs) / 1000.0).coerceIn(0.0, 30.0)
                    val fLoc = first.second
                    val (lat, lon) = if (backSec > 0.25 && fLoc.hasSpeed() && fLoc.hasBearing()) {
                        projectAlongBearing(
                            fLoc.latitude,
                            fLoc.longitude,
                            fLoc.speed.toDouble(),
                            (fLoc.bearing.toDouble() + 180.0) % 360.0,
                            backSec
                        )
                    } else {
                        fLoc.latitude to fLoc.longitude
                    }
                    return DeviceRegistry.GeoSample(targetWallMs, lat, lon)
                }
                if (targetWallMs >= last.first) {
                    val fwdSec = ((targetWallMs - last.first) / 1000.0).coerceIn(0.0, 4.0)
                    val lLoc = last.second
                    val (lat, lon) = if (fwdSec > 0.1 && lLoc.hasSpeed() && lLoc.hasBearing()) {
                        projectAlongBearing(
                            lLoc.latitude,
                            lLoc.longitude,
                            lLoc.speed.toDouble(),
                            lLoc.bearing.toDouble(),
                            fwdSec
                        )
                    } else {
                        lLoc.latitude to lLoc.longitude
                    }
                    return DeviceRegistry.GeoSample(targetWallMs, lat, lon)
                }
                for (idx in 0 until snapshot.size - 1) {
                    val a = snapshot[idx]
                    val b = snapshot[idx + 1]
                    if (targetWallMs in a.first..b.first) {
                        val span = (b.first - a.first).coerceAtLeast(1L).toDouble()
                        val frac = ((targetWallMs - a.first).toDouble() / span).coerceIn(0.0, 1.0)
                        val lat = a.second.latitude + (b.second.latitude - a.second.latitude) * frac
                        val lon = a.second.longitude + (b.second.longitude - a.second.longitude) * frac
                        return DeviceRegistry.GeoSample(targetWallMs, lat, lon)
                    }
                }
            }
            val fixWallMs = if (fallback.elapsedRealtimeNanos > 0L) {
                sysNow - ((android.os.SystemClock.elapsedRealtimeNanos() - fallback.elapsedRealtimeNanos) / 1_000_000L)
            } else {
                fallback.time.takeIf { it > 0L } ?: sysNow
            }
            val deltaSec = ((targetWallMs - fixWallMs) / 1000.0).coerceIn(-30.0, 4.0)
            val (lat, lon) = if (kotlin.math.abs(deltaSec) > 0.15 && fallback.hasSpeed() && fallback.hasBearing()) {
                val heading = if (deltaSec >= 0.0) fallback.bearing.toDouble() else (fallback.bearing.toDouble() + 180.0) % 360.0
                projectAlongBearing(
                    fallback.latitude,
                    fallback.longitude,
                    fallback.speed.toDouble(),
                    heading,
                    kotlin.math.abs(deltaSec)
                )
            } else {
                fallback.latitude to fallback.longitude
            }
            return DeviceRegistry.GeoSample(targetWallMs, lat, lon)
        }

        /** Last watchdog restart (time, which scanner), for the status line. */
        @Volatile
        var lastWatchdogRestart: Pair<Long, String>? = null
            private set

        /** The restarted-scan note was hidden by the user. */
        fun forgetWatchdogRestart() { lastWatchdogRestart = null }

        /** Live service instance in this process so Stop can detach foreground synchronously before cancelling notifications. */
        @Volatile
        private var activeInstance: ScanForegroundService? = null

        /** True while an instance is alive in this process. Source of truth for the UI. */
        @Volatile
        var isRunning = false
            @VisibleForTesting internal set

        /** True after the user explicitly tapped Stop (notification or full stop) until a fresh launch or manual Start. */
        @Volatile
        private var explicitUserStop = false

        fun isExplicitlyStopped(): Boolean = explicitUserStop

        fun clearExplicitUserStop() {
            explicitUserStop = false
        }

        /**
         * Clean full shutdown triggered by the notification Stop action or [ACTION_STOP]:
         * detaches foreground service before cancelling notifications (eliminating the Android FGS cancel race),
         * cancels periodic Hub check-in alarms, stops all USB drivers, and finishes all live tasks cleanly.
         */
        fun requestFullAppStop(context: Context) {
            val app = context.applicationContext ?: context
            explicitUserStop = true
            isRunning = false
            val svc = activeInstance
            if (svc != null) {
                runCatching { ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                runCatching { svc.stopSelf() }
            }
            runCatching {
                val nm = app.getSystemService(android.app.NotificationManager::class.java)
                nm?.cancel(NotificationHelper.SERVICE_NOTIFICATION_ID)
                nm?.cancelAll()
            }
            runCatching {
                app.stopService(Intent(app, ScanForegroundService::class.java))
            }
            runCatching {
                org.tucsoncommunity.kokoho.runtime.KokohoRuntime.detachFromService(app)
            }
            runCatching {
                org.tucsoncommunity.kokoho.posture.KokohoHubClient.cancelPeriodicCheckin(app)
            }
            runCatching { org.tucsoncommunity.kokoho.sdr.SdrRadio.stop(app) }
            runCatching { org.tucsoncommunity.kokoho.usb.UsbWifi.stop(app) }
            runCatching { org.tucsoncommunity.kokoho.usb.UsbBluetooth.stop(app) }
            runCatching {
                KokohoApp.finishAllActivitiesAndTasks()
            }
            runCatching {
                org.tucsoncommunity.kokoho.MainActivity.finishAllTasksFromStop()
            }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ScanForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScanForegroundService::class.java))
        }

        /** The list's pull-down: a running scan scans WiFi and checks the cells right now (never starts a scan). */
        fun rescan(context: Context) {
            if (!isRunning) return
            runCatching { context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_RESCAN)) }
        }

        /** Sentinel Link changed: a running scan starts or stops linking (never starts a scan). */
        fun refreshLink(context: Context) {
            if (!isRunning) return
            runCatching { context.startService(Intent(context, ScanForegroundService::class.java).setAction(ACTION_REFRESH_LINK)) }
        }

        /**
         * Applies the Pedestrian+ kinematic gate to local history persistence:
         * on `!isDebug` while `STATIONARY` (`!allowUnflaggedHistory`), unflagged ambient snapshots
         * are skipped so stationary home/work dwell never logs ambient devices.
         */
        @androidx.annotation.VisibleForTesting
        internal fun filterHistoryForKinematicGate(
            seen: List<DeviceRegistry.Snapshot>,
            allowUnflaggedHistory: Boolean
        ): List<DeviceRegistry.Snapshot> {
            if (allowUnflaggedHistory) return seen
            return seen.filter { s ->
                s.hits.isNotEmpty() ||
                    s.remoteId != null ||
                    s.known?.favorite == true ||
                    !s.known?.alias.isNullOrBlank() ||
                    !s.known?.note.isNullOrBlank()
            }
        }
    }

    internal enum class GpsPowerMode {
        STATIONARY_RELAXED,
        ACTIVE_FAST,
        PINPOINT_FAST
    }

    internal class StationaryMotionTracker {
        private var anchorLat: Double? = null
        private var anchorLon: Double? = null
        private var anchorSinceMs: Long = 0L
        private var consecutiveMovingSpeedFixes: Int = 0
        private var lastConfirmedMoving: Boolean = false

        private fun isPreciseMovingSpeed(speedMps: Float?, accuracyM: Float?): Boolean {
            val spd = speedMps?.takeIf { it.isFinite() } ?: return false
            if (spd < STATIONARY_SPEED_THRESHOLD_MPS) return false
            return accuracyM == null || (accuracyM.isFinite() && accuracyM <= STATIONARY_PRECISE_ACCURACY_MAX_M)
        }

        @Synchronized
        fun onFix(
            lat: Double,
            lon: Double,
            speedMps: Float?,
            nowMs: Long,
            accuracyM: Float? = null
        ) {
            if (!lat.isFinite() || !lon.isFinite()) return
            val prevLat = anchorLat
            val prevLon = anchorLon
            val movedM = if (prevLat != null && prevLon != null) {
                DeviceRegistry.metersBetween(prevLat, prevLon, lat, lon)
            } else {
                Double.MAX_VALUE
            }
            val displacedFromAnchor = prevLat != null && movedM >= STATIONARY_DISPLACEMENT_M
            if (isPreciseMovingSpeed(speedMps, accuracyM)) {
                consecutiveMovingSpeedFixes++
            } else {
                consecutiveMovingSpeedFixes = 0
            }
            val confirmedSpeedMotion = consecutiveMovingSpeedFixes >= STATIONARY_CONSECUTIVE_MOVING_FIXES
            if (prevLat == null || displacedFromAnchor || confirmedSpeedMotion) {
                anchorLat = lat
                anchorLon = lon
                anchorSinceMs = nowMs
                lastConfirmedMoving = prevLat != null && (displacedFromAnchor || confirmedSpeedMotion)
            } else {
                lastConfirmedMoving = false
            }
        }

        @Synchronized
        fun isStationary(nowMs: Long): Boolean {
            val since = anchorSinceMs
            if (anchorLat == null || since <= 0L) return false
            return (nowMs - since) >= STATIONARY_DWELL_MS && !lastConfirmedMoving
        }

        @Synchronized
        fun isMovedFromAnchor(
            lat: Double,
            lon: Double,
            speedMps: Float?,
            accuracyM: Float? = null
        ): Boolean {
            val prevLat = anchorLat
            val prevLon = anchorLon
            if (prevLat != null && prevLon != null &&
                DeviceRegistry.metersBetween(prevLat, prevLon, lat, lon) >= STATIONARY_DISPLACEMENT_M
            ) {
                return true
            }
            return isPreciseMovingSpeed(speedMps, accuracyM) &&
                (consecutiveMovingSpeedFixes + 1) >= STATIONARY_CONSECUTIVE_MOVING_FIXES
        }

        @Synchronized
        fun isPotentialMovingFix(speedMps: Float?, accuracyM: Float? = null): Boolean =
            isPreciseMovingSpeed(speedMps, accuracyM)

        @Synchronized
        fun hasPendingSpeedStreak(): Boolean = consecutiveMovingSpeedFixes > 0

        @Synchronized
        fun reset() {
            anchorLat = null
            anchorLon = null
            anchorSinceMs = 0L
            consecutiveMovingSpeedFixes = 0
            lastConfirmedMoving = false
        }
    }

    private class Classified(val time: Long, val hits: List<Hit>, val identity: DeviceIntel.Identity, val vendor: String?)

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Scan results arrive on the main thread (BLE callbacks, the WiFi broadcast).
     * Detection runs here instead, one result at a time in arrival order, so a
     * busy street never stalls the UI.
     */
    private lateinit var pipelineThread: HandlerThread
    private lateinit var pipeline: Handler

    private lateinit var bleEngine: BleScanEngine
    private lateinit var wifiEngine: WifiScanEngine
    /** Flagged devices that keep turning up at places along your way (pipeline thread only). */
    private val placeFollow = PlaceFollow()
    /** Drone Remote ID over Wi-Fi Aware, on phones that have it. */
    private var nanRemoteId: NanRemoteId? = null

    private val classified = ConcurrentHashMap<String, Classified>()
    private val stationaryClutterRecordedThisSession = ConcurrentHashMap.newKeySet<String>()
    private val lastAlerted = ConcurrentHashMap<String, Long>()
    private val lastLogged = ConcurrentHashMap<String, Long>()
    private val lastDroneOverhead = ConcurrentHashMap<String, Long>()
    private val lastUrgentEvalByMac = ConcurrentHashMap<String, Long>()
    private var wifiPollJob: Job? = null
    private var bleRestartJob: Job? = null
    private var housekeepingJob: Job? = null
    private var bubbleJob: Job? = null
    private var radarJob: Job? = null
    private var btStateReceiverRegistered = false
    private var screenStateReceiverRegistered = false
    private var batteryReceiverRegistered = false
    @Volatile private var batteryCharging: Boolean = false
    @Volatile private var batteryPct: Int = 100
    private var lastHistoryFlush = 0L
    @Volatile private var lastNotificationText: String? = null
    private val stationaryTracker = StationaryMotionTracker()
    private val travelModeTracker = org.tucsoncommunity.kokoho.capture.TravelModeTracker()

    private fun isScreenInteractive(): Boolean = runCatching {
        (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive != false
    }.getOrDefault(true)

    private fun updateBatteryFromIntent(intent: Intent?, triggerReeval: Boolean) {
        val parsed = parseBatteryState(intent) ?: return
        val (nextCharging, nextPct) = parsed
        val prevCharging = batteryCharging
        val prevPct = batteryPct
        batteryCharging = nextCharging
        batteryPct = nextPct
        if (!triggerReeval || !isRunning) return
        val chargingChanged = prevCharging != nextCharging
        val prevBand = when {
            prevPct < 25 -> 0
            prevPct < 50 -> 1
            else -> 2
        }
        val nextBand = when {
            nextPct < 25 -> 0
            nextPct < 50 -> 1
            else -> 2
        }
        if (chargingChanged || prevBand != nextBand) {
            onPowerOrMobilityChanged("battery")
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                updateBatteryFromIntent(intent, triggerReeval = true)
            }
        }
    }

    private fun onPowerOrMobilityChanged(@Suppress("UNUSED_PARAMETER") reason: String) {
        if (!isRunning) return
        updateLocationOnMain()
        locatingHandler.post {
            if (isRunning) applyBle()
        }
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isRunning) return
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                    onPowerOrMobilityChanged(intent.action ?: "screen")
                }
            }
        }
    }

    @Volatile private var lastLocation: Location? = null
    /** Monotonic-aligned GPS fix ring buffer (~120 s) so delayed Wi-Fi ScanResults are placed where the packet arrived. */
    private val recentFixes = java.util.ArrayDeque<Pair<Long, Location>>()
    private var locationListening = false
    /** 0 = balanced, 1 = precise moving, 2 = precise every second (pinpointing a flagged device). */
    private var locationMode = 0
    private var locationIntervalMs = 0L
    /** A flagged device was heard recently: GPS runs precise and fast so it can be pinpointed. */
    @Volatile private var locatingUntil = 0L
    /** This round of [locatingUntil] pinpoints (the setting is on and precise location allowed). */
    @Volatile private var pinpointing = false
    private val locatingHandler = android.os.Handler(Looper.getMainLooper())
    private val locatingCheck = object : Runnable {
        override fun run() {
            val left = locatingUntil - System.currentTimeMillis()
            if (left > 0) {
                locatingHandler.postDelayed(this, left + 1_000)
            } else {
                updateLocationUpdates()
                if (isRunning) applyBle()
            }
        }
    }
    /** Radar-detector sound style: last good GPS fix, to say "GPS connected" when it locks or comes back. */
    private var lastGoodGpsAt = 0L

    /**
     * Fused location can stay silent on a phone without Google's location services: if it hasn't
     * given a single fix by [backstopCheck], raw GPS / network fill in until it does.
     */
    private var fusedEverFixed = false
    private var backstopOn = false
    private val backstopListener = LocationListenerCompat { onFix(it) }
    private val backstopCheck = Runnable { engageBackstop() }

    private val locationListener = LocationListenerCompat {
        if (it.provider == LocationManager.FUSED_PROVIDER && !fusedEverFixed) {
            fusedEverFixed = true
            locatingHandler.removeCallbacks(backstopCheck)
            if (backstopOn) {
                Log.i(TAG, "Fused location is giving fixes: raw GPS backstop off")
                runCatching { (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(backstopListener) }
                backstopOn = false
            }
        }
        onFix(it)
    }

    /** When raw GPS last gave a fix (backstop, or a phone without fused location). */
    private var lastRawGpsAt = 0L

    private fun onFix(it: Location) {
        // Raw GPS and network run side by side: while GPS gives fixes, the coarser network ones would make the
        // position (and a recorded trace) jump back and forth between the two.
        if (it.provider == LocationManager.GPS_PROVIDER) lastRawGpsAt = System.currentTimeMillis()
        else if (it.provider == LocationManager.NETWORK_PROVIDER && System.currentTimeMillis() - lastRawGpsAt < RAW_GPS_PREFERRED_MS) return
        if (it.provider == LocationManager.GPS_PROVIDER && it.hasAccuracy() && it.accuracy <= 50f) {
            val now = System.currentTimeMillis()
            if (now - lastGoodGpsAt > GPS_RECONNECT_MS) AlertPlayer.gpsConnected(this)
            lastGoodGpsAt = now
        }
        lastLocation = it
        lastFix = it
        val sysNow = System.currentTimeMillis()
        val fixAgeMs = if (it.elapsedRealtimeNanos > 0L) {
            ((android.os.SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L).coerceIn(0L, 60_000L)
        } else {
            (sysNow - it.time).coerceIn(0L, 60_000L)
        }
        val fixWallMs = sysNow - fixAgeMs
        if (!it.hasAccuracy() || it.accuracy <= PLACING_MAX_ACCURACY_M) {
            synchronized(recentFixes) {
                if (recentFixes.isEmpty() || fixWallMs >= recentFixes.last.first) {
                    recentFixes.addLast(fixWallMs to Location(it))
                }
                while (recentFixes.size > 120 || (recentFixes.isNotEmpty() && sysNow - recentFixes.first.first > 120_000L)) {
                    recentFixes.removeFirst()
                }
            }
        }
        if (it.hasAccuracy()) { gpsAt = sysNow; gpsAccuracyM = it.accuracy }
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onGpsFix(
            accuracyM = if (it.hasAccuracy()) it.accuracy else null,
            nowMs = sysNow
        )
        org.tucsoncommunity.kokoho.ui.MapGps.offer(it)
        org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.onLocation(it, fixWallMs)
        val wasStationaryMode = locationMode == 0
        val prevTravelMode = travelModeTracker.currentMode()
        val nextTravelMode = travelModeTracker.update(
            lat = it.latitude,
            lon = it.longitude,
            accuracyM = if (it.hasAccuracy()) it.accuracy else null,
            speedMps = if (it.hasSpeed()) it.speed else null,
            nowMs = sysNow
        )
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishTravelMode(nextTravelMode)
        stationaryTracker.onFix(
            it.latitude,
            it.longitude,
            if (it.hasSpeed()) it.speed else null,
            sysNow,
            if (it.hasAccuracy()) it.accuracy else null
        )
        if ((wasStationaryMode && !stationaryTracker.isStationary(sysNow)) || nextTravelMode != prevTravelMode) {
            onPowerOrMobilityChanged("gps-motion")
        }
        if (isRunning && wifiWanted()) {
            val smoothedSpeedMps = org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.effectiveSpeedMps(sysNow)
            PassByWifiScanScheduler.onSpeedSample(smoothedSpeedMps, sysNow) { wifiEngine.requestScan() }
        }
        checkKnownAlpr(it)
    }

    private fun triggerPassByWifiCue(cueSource: String, nowMs: Long = System.currentTimeMillis()) {
        if (!isRunning || !wifiWanted()) return
        PassByWifiScanScheduler.onVehicleCue(cueSource, nowMs) { wifiEngine.requestScan() }
    }

    /** Known plate cameras: distance at the previous fix, and when each last alerted. */
    private val alprLastDistance = HashMap<String, Double>()
    private val alprLastAlert = HashMap<String, Long>()

    /** When Bluetooth went off during an extended scan; 0 when it didn't. */
    private var btDroppedAt = 0L

    /** Starts BLE scanning if the user turns Bluetooth on after the service started. */
    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    // Off and straight back on during an extended scan: Android restarting its crashed Bluetooth.
                    if (System.currentTimeMillis() - btDroppedAt < BT_RESTART_MS) BleScanEngine.strike(context, "Bluetooth restarted")
                    btDroppedAt = 0L
                    if (bleWanted()) startBle()
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (bleEngine.extended) btDroppedAt = System.currentTimeMillis()
                    stopBle() // its periodic restart too
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        NotificationHelper.createChannels(this)
        org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.init(this)
        org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.attachContext(this)
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.attachToService(this)
        serviceScope.launch(Dispatchers.IO) {
            OuiWatchlist.load(this@ScanForegroundService)
            org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.getDatabase(this@ScanForegroundService)
            org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.hydrateFixedRouter(this@ScanForegroundService)
        }

        pipelineThread = HandlerThread("rf-pipeline").apply { start() }
        pipeline = Handler(pipelineThread.looper)
        bleEngine = BleScanEngine(this) { r ->
            val t = System.currentTimeMillis()
            lastBleResultAt = t
            bleResults.incrementAndGet()
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onBleResult(t)
            bleWatchdogRestartAt?.let {
                onRecovered("Bluetooth", it, t)
                bleWatchdogRestartAt = null
                val smoothedSpeed = org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.effectiveSpeedMps(t).toFloat()
                bleSilenceMs = computeBleSilenceThresholdMs(smoothedSpeed.takeIf { s -> s > 0f } ?: lastFix?.takeIf { fix -> fix.hasSpeed() }?.speed)
            }
            pipeline.post { AdvertFactory.fromBle(r)?.let(::processPhone) }
        }
        wifiEngine = WifiScanEngine(this, callbackHandler = pipeline) { results ->
            val t = System.currentTimeMillis()
            lastWifiResultAt = t
            wifiWatchdogRestartAt?.let { onRecovered("WiFi", it, t); wifiWatchdogRestartAt = null; wifiSilenceMs = WIFI_SILENCE_MS }
            val processBatch = {
                var sawTierAInBatch = false
                for (r in results) {
                    val adv = AdvertFactory.fromWifi(r) ?: continue
                    if (processPhone(adv)) {
                        sawTierAInBatch = true
                    }
                }
                if (sawTierAInBatch) {
                    requestImmediatePostureEvaluation(System.currentTimeMillis(), isNewTierAEmitter = true)
                }
            }
            if (android.os.Looper.myLooper() == pipeline.looper) {
                processBatch()
            } else {
                pipeline.post { processBatch() }
            }
        }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kokoho::ScanWakeLock")
        wakeLock?.setReferenceCounted(false)
        val stickyBattery = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        updateBatteryFromIntent(stickyBattery, triggerReeval = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            runCatching { org.tucsoncommunity.kokoho.posture.KokohoHubClient.cancelPeriodicCheckin(this) }
            requestFullAppStop(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (isExplicitlyStopped()) {
            runCatching { org.tucsoncommunity.kokoho.posture.KokohoHubClient.cancelPeriodicCheckin(this) }
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_REFRESH_LOCATION) {
            // A settings refresh must never start a scan by itself.
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            updateLocationUpdates()
            return if (isExplicitlyStopped()) START_NOT_STICKY else START_STICKY
        }
        if (intent?.action == ACTION_SNAPSHOT) {
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            snapshotNow(this) { android.widget.Toast.makeText(applicationContext, it, android.widget.Toast.LENGTH_SHORT).show() }
            return if (isExplicitlyStopped()) START_NOT_STICKY else START_STICKY
        }
        if (intent?.action == ACTION_RESCAN) {
            if (!isRunning) { stopSelf(); return START_NOT_STICKY }
            // Bluetooth and the external boards report all the time; WiFi is polled.
            if (wifiPollJob?.isActive == true) wifiEngine.requestScan()
            return if (isExplicitlyStopped()) START_NOT_STICKY else START_STICKY
        }
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!btStateReceiverRegistered) {
            ContextCompat.registerReceiver(
                this, btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            btStateReceiverRegistered = true
        }
        if (!screenStateReceiverRegistered) {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this, screenStateReceiver, screenFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenStateReceiverRegistered = true
        }
        if (!batteryReceiverRegistered) {
            val stickyBattery = runCatching {
                ContextCompat.registerReceiver(
                    this, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.getOrNull()
            batteryReceiverRegistered = true
            updateBatteryFromIntent(stickyBattery, triggerReeval = false)
        } else {
            val stickyBattery = runCatching {
                registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            updateBatteryFromIntent(stickyBattery, triggerReeval = false)
        }

        if (!isRunning) {
            DeviceRegistry.startSession()
            classified.clear()
            lastUrgentEvalByMac.clear()
            stationaryClutterRecordedThisSession.clear()
            travelModeTracker.reset()
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishTravelMode(travelModeTracker.currentMode())
            lastGoodGpsAt = 0L
            gpsAt = 0L; gpsAccuracyM = null
            AlertPlayer.preload(this)
            AlertPlayer.startup(this)
            serviceScope.launch { pruneOldData() }
        }

        applyBle()
        if (wifiWanted()) startWifiPolling() else stopWifiPolling()
        if (Prefs.categoryEnabled(this, Category.DRONE) && NanRemoteId.supported(this) && nearbyWifiAllowed()) {
            if (nanRemoteId == null) nanRemoteId = NanRemoteId(this) { a -> pipeline.post { processPhone(a) } }.also { it.start() }
        } else { nanRemoteId?.stop(); nanRemoteId = null }
        // A USB WiFi adapter in monitor mode (e.g. AWUS036ACS): access points and client devices.
        org.tucsoncommunity.kokoho.usb.UsbWifi.start(this) { list -> pipeline.post { list.forEach(::processUsbWifi) } }
        // A USB Bluetooth adapter (dongle or combo adapter), next to the phone's own Bluetooth.
        org.tucsoncommunity.kokoho.usb.UsbBluetooth.start(this) { list -> pipeline.post { list.forEach(::processUsbBt) } }
        org.tucsoncommunity.kokoho.usb.DeauthWatch.onAttack = { a -> pipeline.post { onDeauth(a) } }
        org.tucsoncommunity.kokoho.usb.KarmaWatch.onAttack = { a -> pipeline.post { onKarma(a) } }
        val radioOn = Prefs.categoryEnabled(this, Category.RADIO)
        val sdrModes = listOfNotNull(
            org.tucsoncommunity.kokoho.sdr.SdrRadio.Mode.SWEEP.takeIf { radioOn && Prefs.sdrSweep(this) },
            org.tucsoncommunity.kokoho.sdr.SdrRadio.Mode.ADSB.takeIf { Prefs.sdrAdsb(this) && Prefs.categoryEnabled(this, Category.AIRCRAFT) },
            org.tucsoncommunity.kokoho.sdr.SdrRadio.Mode.P25.takeIf { radioOn && Prefs.sdrP25(this) }
        ).toSet()
        org.tucsoncommunity.kokoho.sdr.SdrRadio.modes = sdrModes
        org.tucsoncommunity.kokoho.sdr.SdrRadio.turnMs = org.tucsoncommunity.kokoho.sdr.SdrRadio.Mode.entries.associateWith { Prefs.sdrTurnS(this, it) * 1000L }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onP25Call = { tg -> pipeline.post { onP25Call(tg) } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Inputs = Prefs.p25Inputs(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Record = Prefs.p25Record(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Listen = org.tucsoncommunity.kokoho.sdr.SdrRadio.Listen.entries[Prefs.p25Listen(this)]
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Watched = org.tucsoncommunity.kokoho.sdr.P25Log.watched(Prefs.p25Talkgroups(this))
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Priority = Prefs.p25Priority(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Lockout = Prefs.p25Lockout(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Mute = Prefs.p25Mute(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.stayOnActivity = Prefs.sdrStay(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.saveCalls = Prefs.p25SaveCalls(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.sweepListen = Prefs.sweepListen(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.sweepRecord = Prefs.sweepRecord(this)
        org.tucsoncommunity.kokoho.sdr.P25Transcribe.enabled = Prefs.p25Transcribe(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onP25Input = { call, hz, snr -> pipeline.post { onP25Input(call, hz, snr) } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onP25Nearby = { msg, snr, tg -> pipeline.post { onP25Nearby(msg, snr, tg) } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onP25Position = { pos, hz, nac -> pipeline.post { onP25Position(pos, hz, nac) } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.location = { (lastLocation ?: lastFix)?.let { it.latitude to it.longitude } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onAircraft = { planes, unlocated -> onlineWatch.localAircraft(planes, unlocated) }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onTpms = { reading, snrDb -> pipeline.post { onTpmsReading(reading, snrDb) } }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.kinematicProvider = {
            val speedMps = ((lastLocation ?: lastFix)?.takeIf { it.hasSpeed() }?.speed ?: 0f).toDouble()
            org.tucsoncommunity.kokoho.capture.KinematicContext.fromSpeedMps(
                speedMps = speedMps,
                hasVerifiedAgentTpmsWatchlist = org.tucsoncommunity.kokoho.posture.KokohoSignatures.hasVerifiedAgentTpms(this)
            )
        }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.hubAdsbOnlineProvider = { nowMs ->
            org.tucsoncommunity.kokoho.posture.KokohoHubClient.isAdsbFeedOnline(nowMs)
        }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.allAircraftModeProvider = {
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMapAllAircraftEnabled(this)
        }
        org.tucsoncommunity.kokoho.sdr.SdrRadio.shouldOpportunisticTpmsProbe = {
            Prefs.categoryEnabled(this, Category.RADIO) && (
                ((lastLocation ?: lastFix)?.let { if (it.hasSpeed()) it.speed else 0f } ?: 0f) >= 4.5f &&
                    (org.tucsoncommunity.kokoho.posture.KokohoSignatures.hasVerifiedAgentTpms(this) ||
                        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.hasActiveGroundOrVehicleDetection(this))
                )
        }
        if (sdrModes.isNotEmpty() || radioOn) {
            // Load multi-MB reference tables & watched frequencies off the Main UI Thread so launch never drops frames.
            serviceScope.launch(Dispatchers.IO) {
                org.tucsoncommunity.kokoho.posture.KokohoSignatures.ensureLoaded(this@ScanForegroundService)
                val baseCfg = org.tucsoncommunity.kokoho.sdr.RadioSettings.config(this@ScanForegroundService)
                val kokohoTargets = org.tucsoncommunity.kokoho.posture.KokohoSignatures.watchedTargetsForEnabled(this@ScanForegroundService)
                org.tucsoncommunity.kokoho.sdr.SdrRadio.config = baseCfg.copy(
                    targets = (baseCfg.targets + kokohoTargets).distinctBy { it.freqHz }
                )
                org.tucsoncommunity.kokoho.sdr.FreqNames.load(this@ScanForegroundService)
                android.os.Handler(Looper.getMainLooper()).post {
                    if (isRunning) {
                        org.tucsoncommunity.kokoho.sdr.SdrRadio.start(this@ScanForegroundService) { e -> pipeline.post { onRadio(e) } }
                    }
                }
            }
        }
        else org.tucsoncommunity.kokoho.sdr.SdrRadio.stop(this)
        updateLocationUpdates()
        startHousekeeping()
        startGnssChecks()
        onlineWatch.sync()
        startRadarBeep()

        isRunning = true
        org.tucsoncommunity.kokoho.ui.MapGps.onScanServiceStateChanged()
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.onScanningStarted(this)
        return if (isExplicitlyStopped()) START_NOT_STICKY else START_STICKY
    }

    /**
     * Promotes the service to the foreground. The `location` type is what lets
     * WiFi scan results (and GPS tagging / follower detection) keep working in
     * the background, but Android only allows it when location permission is
     * granted AND the start came from a foreground context. When started from
     * boot it can be refused, so fall back to `connectedDevice` alone.
     */
    private fun enterForeground(): Boolean {
        val notification = NotificationHelper.buildServiceNotification(this, "Listening for nearby devices...")
        val hasLocation = hasFineLocation()
        val types = mutableListOf<Int>()
        if (hasLocation) {
            types += ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        types += ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

        for (type in types) {
            try {
                ServiceCompat.startForeground(this, NotificationHelper.SERVICE_NOTIFICATION_ID, notification, type)
                return true
            } catch (e: Exception) {
                // SecurityException / ForegroundServiceStartNotAllowedException / InvalidForegroundServiceTypeException
                Log.w(TAG, "startForeground refused for type $type", e)
            }
        }
        return false
    }

    private fun hasFineLocation() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    /**
     * Resolves where the phone actually was at [targetWallMs] (the packet's reception timestamp):
     * - For delayed Wi-Fi ScanResults (up to 30 s old), interpolates across [recentFixes] or projects
     *   backward along the vehicle course instead of tagging side-street APs at the current highway spot.
     * - For live packets arriving slightly after the latest GPS fix, dead-reckons forward by at most 4 s.
     */
    private fun placeAt(targetWallMs: Long, fallback: Location): DeviceRegistry.GeoSample {
        val snapshot = synchronized(recentFixes) { recentFixes.toList() }
        return interpolatePositionAt(targetWallMs, snapshot, fallback)
    }

    /**
     * A flagged device ([mac]) was heard: keep precise, fast GPS on for a while so it can be pinpointed, and show
     * its live read on the map ([org.tucsoncommunity.kokoho.ui.LiveRead]).
     */
    private fun noteLocating(mac: String) {
        val now = System.currentTimeMillis()
        if (Prefs.pinpointAlertsOnly(this) && now - (lastAlerted[mac] ?: 0L) > LOCATING_HOLD_MS) return
        val was = now < locatingUntil
        locatingUntil = now + LOCATING_HOLD_MS
        // Called for every packet of a flagged device: only the switch-on does the setting / permission checks.
        if (!was) {
            pinpointing = Prefs.pinpointFlagged(this) && hasFineLocation()
            if (pinpointing) {
                updateLocationOnMain()
                locatingHandler.post { if (isRunning) applyBle() }
                locatingHandler.removeCallbacks(locatingCheck)
                locatingHandler.postDelayed(locatingCheck, LOCATING_HOLD_MS + 1_000)
            }
        }
        if (pinpointing) org.tucsoncommunity.kokoho.ui.LiveRead.pinpoint(mac, now, locatingUntil)
    }

    /** A fix good enough to pin a device on the map: under 30 s old (or 120 s stationary anchor) and within ~50 m. */
    private fun usableForPlacing(l: Location): Boolean {
        val ageMs = (android.os.SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000
        val maxAge = if (locationMode == 0) STATIONARY_DWELL_MS else PLACING_MAX_AGE_MS
        return ageMs in 0..maxAge && (!l.hasAccuracy() || l.accuracy <= PLACING_MAX_ACCURACY_M)
    }

    // ---- Scanning -----------------------------------------------------------

    private fun isLocatingNow(now: Long = System.currentTimeMillis()): Boolean =
        Prefs.pinpointFlagged(this) && now < locatingUntil

    private fun hasActiveThreatOrLocating(now: Long = System.currentTimeMillis()): Boolean {
        if (isLocatingNow(now)) return true
        return DeviceRegistry.snapshot(now).any { d -> isCloseLiveFlaggedForGps(d, now) }
    }

    private fun currentScanBudget(now: Long = System.currentTimeMillis()): org.tucsoncommunity.kokoho.capture.ScanBudgetSpec {
        val ctx = org.tucsoncommunity.kokoho.capture.PowerAndMobilityContext(
            isCharging = batteryCharging,
            batteryPct = batteryPct,
            travelMode = travelModeTracker.currentMode(),
            screenInteractive = isScreenInteractive(),
            activeThreatOrLocating = hasActiveThreatOrLocating(now)
        )
        val spec = org.tucsoncommunity.kokoho.capture.ScanPowerBudgetPolicy.resolve(
            ctx = ctx,
            preferredBleMode = Prefs.bleScanMode(this),
            easedForAudio = bleEased()
        )
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishScanBudgetTier(spec.tier)
        return spec
    }

    private fun bleBatchReportDelayMs(now: Long = System.currentTimeMillis()): Long =
        currentScanBudget(now).bleReportDelayMs

    // Exact addresses only: a name rule can be 17 characters long too.
    private fun bleWatched() = OuiWatchlist.allEntries().filter { it.isCustom && org.tucsoncommunity.kokoho.util.MacUtil.isValidMac(it.prefix) }.map { it.prefix }
    private fun bleSettingsKey(budget: org.tucsoncommunity.kokoho.capture.ScanBudgetSpec = currentScanBudget()) =
        "${budget.bleScanMode}|${bleEased()}|${budget.bleReportDelayMs}|${bleWatched()}|${Prefs.blePassive(this)}|${Prefs.bleScreenOffAll(this)}"

    /** Settings › Ease off for Bluetooth audio, with headphones, a car or a speaker connected. */
    private fun bleEased(): Boolean {
        if (!Prefs.bleEaseForAudio(this)) return false
        val am = getSystemService(AUDIO_SERVICE) as? android.media.AudioManager ?: return false
        val bt = setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            android.media.AudioDeviceInfo.TYPE_HEARING_AID, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER, android.media.AudioDeviceInfo.TYPE_BLE_BROADCAST)
        return am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any { it.type in bt }
    }

    /** Resolves BLE scan mode from power, battery, charging, travel mode, screen state, and active threats. */
    private fun bleMode(now: Long = System.currentTimeMillis()): Int =
        currentScanBudget(now).bleScanMode

    /** Bluetooth audio coming and going re-checks the scan (restarted only when easing changes it). */
    private val audioDevices = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) { if (isRunning) applyBle() }
        override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>) { if (isRunning) applyBle() }
    }
    private var audioDevicesWatched = false
    /** [bleSettingsKey] of the running scan. */
    private var bleStartedWith = ""

    /**
     * The phone's Bluetooth scan on or off as Settings say. With "Phone Bluetooth scan with OUI-SPY" off it pauses
     * while the OUI-SPY board is live (the board hears farther) and comes back as soon as the board drops out.
     */
    private fun ownOn() = true
    private fun bleWanted() = Prefs.bleEnabled(this)
    private fun wifiWanted() = Prefs.wifiEnabled(this)

    private val blePolicyRetryRunnable = Runnable {
        if (isRunning) applyBle()
    }
    private val bleDelayedStartRunnable = Runnable {
        if (isRunning && bleWanted()) startBle(recordAttempt = false)
    }

    private fun recordBleStartAttempt(tNow: Long = android.os.SystemClock.elapsedRealtime()) {
        synchronized(bleRestartWindowMs) {
            bleRestartWindowMs.removeAll { tNow - it > BLE_RESTART_WINDOW_MS }
            bleRestartWindowMs.addLast(tNow)
        }
    }

    /**
     * Serialized BLE restart guard respecting Android's 5-starts-per-30s OS scan throttle:
     * cap at <= 3 restarts per 30 s, enforce >= 10 s gap, and pause 150 ms between stop and start.
     */
    private fun restartBleSafely(reason: String, rescheduleOnDefer: Boolean = false): Boolean {
        val tNow = android.os.SystemClock.elapsedRealtime()
        val deferDelayMs: Long? = synchronized(bleRestartWindowMs) {
            bleRestartWindowMs.removeAll { tNow - it > BLE_RESTART_WINDOW_MS }
            val lastRestart = bleRestartWindowMs.lastOrNull() ?: 0L
            val tooMany = bleRestartWindowMs.size >= BLE_RESTART_MAX_PER_WINDOW
            val tooSoon = lastRestart > 0L && (tNow - lastRestart) < BLE_RESTART_MIN_GAP_MS
            if (tooMany || tooSoon) {
                val gapWait = if (tooSoon) BLE_RESTART_MIN_GAP_MS - (tNow - lastRestart) else 0L
                val windowWait = if (tooMany && bleRestartWindowMs.isNotEmpty()) {
                    BLE_RESTART_WINDOW_MS - (tNow - bleRestartWindowMs.first())
                } else 0L
                maxOf(gapWait, windowWait, 500L) + 100L
            } else {
                bleRestartWindowMs.addLast(tNow)
                null
            }
        }
        if (deferDelayMs != null) {
            Log.i(TAG, "BLE restart deferred ($reason; retry in ${deferDelayMs}ms)")
            if (rescheduleOnDefer && isRunning) {
                locatingHandler.removeCallbacks(blePolicyRetryRunnable)
                locatingHandler.postDelayed(blePolicyRetryRunnable, deferDelayMs)
            }
            return false
        }
        locatingHandler.removeCallbacks(blePolicyRetryRunnable)
        locatingHandler.removeCallbacks(bleDelayedStartRunnable)
        locatingHandler.post {
            bleEngine.stop()
            locatingHandler.postDelayed(bleDelayedStartRunnable, BLE_RESTART_STOP_PAUSE_MS)
        }
        return true
    }

    private fun applyBle() {
        if (Prefs.bleEaseForAudio(this) != audioDevicesWatched) {
            val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            if (audioDevicesWatched) am.unregisterAudioDeviceCallback(audioDevices)
            else am.registerAudioDeviceCallback(audioDevices, android.os.Handler(Looper.getMainLooper()))
            audioDevicesWatched = !audioDevicesWatched
        }
        if (bleWanted()) {
            val budget = currentScanBudget()
            val nextKey = bleSettingsKey(budget)
            if (!bleEngine.isScanning()) {
                locatingHandler.removeCallbacks(blePolicyRetryRunnable)
                locatingHandler.removeCallbacks(bleDelayedStartRunnable)
                bleEngine.stop()
                startBle(recordAttempt = true, budgetOverride = budget)
            } else if (nextKey != bleStartedWith) {
                restartBleSafely("policy-change", rescheduleOnDefer = true)
            }
        } else stopBle()
    }

    private fun startBle(
        recordAttempt: Boolean = true,
        budgetOverride: org.tucsoncommunity.kokoho.capture.ScanBudgetSpec? = null
    ) {
        if (recordAttempt) recordBleStartAttempt()
        bleStartedAt = System.currentTimeMillis()
        val budget = budgetOverride ?: currentScanBudget(bleStartedAt)
        val watched = bleWatched()
        bleStartedWith = bleSettingsKey(budget)
        bleEngine.start(budget.bleScanMode, watched, bleEased(), batchReportDelayMs = budget.bleReportDelayMs)
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onBleStarted(bleStartedAt)
        bleRestartJob?.cancel()
        bleRestartJob = serviceScope.launch {
            while (isActive) {
                delay(BLE_RESTART_INTERVAL_MS)
                bleEngine.stop()
                delay(1_000)
                recordBleStartAttempt()
                bleStartedAt = System.currentTimeMillis()
                val nextBudget = currentScanBudget(bleStartedAt)
                bleStartedWith = bleSettingsKey(nextBudget)
                bleEngine.start(nextBudget.bleScanMode, watched, bleEased(), batchReportDelayMs = nextBudget.bleReportDelayMs)
                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onBleStarted(bleStartedAt)
            }
        }
    }

    private fun stopBle() {
        locatingHandler.removeCallbacks(blePolicyRetryRunnable)
        locatingHandler.removeCallbacks(bleDelayedStartRunnable)
        bleRestartJob?.cancel()
        bleEngine.stop()
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onBleStopped()
    }

    private fun startWifiPolling() {
        wifiStartedAt = System.currentTimeMillis()
        wifiEngine.start()
        wifiPollJob?.cancel()
        wifiPollJob = serviceScope.launch {
            while (isActive) {
                val loopDelayMs = withWakeSlice {
                    val interval = Prefs.scanIntervalMs(this@ScanForegroundService)
                    val now = System.currentTimeMillis()
                    val interactive = isScreenInteractive()
                    val curSpeedMps = org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.effectiveSpeedMps(now)
                    val isThrottled = PassByWifiScanScheduler.refreshOsThrottleState(this@ScanForegroundService)
                    val cruising = curSpeedMps.isFinite() && curSpeedMps >= PassByWifiScanScheduler.PASS_BY_SPEED_MPS
                    val budget = currentScanBudget(now)
                    val nextDelay = computeWifiPollDelayMs(
                        prefsIntervalMs = interval,
                        isThrottled = isThrottled,
                        cruising = cruising,
                        screenInteractive = interactive,
                        budget = budget
                    )
                    org.tucsoncommunity.kokoho.ui.LiveWindow.wifiScanMs = nextDelay
                    org.tucsoncommunity.kokoho.ui.LiveWindow.usbQuickClear = Prefs.usbQuickClear(this@ScanForegroundService)
                    val stationaryBudgetGapMs = if (interactive) budget.wifiPollScreenOnMs else budget.wifiPollScreenOffMs
                    if (PassByWifiScanScheduler.tryRoutinePoll(
                            nowMs = now,
                            currentSpeedMps = curSpeedMps,
                            screenInteractive = interactive,
                            minStationaryGapMs = stationaryBudgetGapMs
                        ) { wifiEngine.requestScan() }
                    ) {
                        org.tucsoncommunity.kokoho.ui.LiveWindow.wifiScanAt = now
                    }
                    nextDelay
                }
                delay(loopDelayMs)
            }
        }
    }

    /** Wi-Fi Aware needs location, and the nearby-WiFi permission from Android 13. */
    private fun nearbyWifiAllowed() = hasFineLocation() && (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED)

    private fun stopWifiPolling() {
        wifiPollJob?.cancel()
        wifiEngine.stop()
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onWifiStopped()
    }

    /**
     * Motion + detection-triggered GNSS policy:
     * - Active fast GNSS (1-2s) whenever moving, screen-on / Map visible, or a flagged emitter is nearby.
     * - Relaxed GNSS (60s / 20m, keeping free PASSIVE_PROVIDER active) ONLY when genuinely stationary
     *   for > 120s with the screen off, Map hidden, and zero active flagged detections.
     */
    @SuppressLint("MissingPermission") // checked by hasFineLocation()
    fun updateLocationUpdates() {
        val now = System.currentTimeMillis()
        val locating = Prefs.pinpointFlagged(this) && now < locatingUntil
        val wanted = hasFineLocation() &&
            (ownOn() || Prefs.gpsTaggingEnabled(this) || Prefs.followerAlerts(this) || knownAlprActive() ||
                mapVisible || onlineActive() || locating)
        val hasActiveFlagged = locating || DeviceRegistry.snapshot(now).any { d ->
            isCloseLiveFlaggedForGps(d, now)
        }
        val budget = currentScanBudget(now)
        val isStationary = stationaryTracker.isStationary(now) &&
            travelModeTracker.currentMode() == org.tucsoncommunity.kokoho.capture.TravelMode.STOPPED
        val gpsMode = resolveGpsPowerMode(
            isStationary = isStationary,
            screenInteractive = isScreenInteractive(),
            mapVisible = mapVisible,
            locating = locating,
            hasActiveFlagged = hasActiveFlagged
        )
        val fast = gpsMode != GpsPowerMode.STATIONARY_RELAXED
        val mode = when (gpsMode) {
            GpsPowerMode.PINPOINT_FAST -> 2
            GpsPowerMode.ACTIVE_FAST -> 1
            GpsPowerMode.STATIONARY_RELAXED -> 0
        }
        val targetIntervalMs = when (gpsMode) {
            GpsPowerMode.PINPOINT_FAST -> GPS_PINPOINT_INTERVAL_MS
            GpsPowerMode.ACTIVE_FAST -> budget.gpsMovingIntervalMs
            GpsPowerMode.STATIONARY_RELAXED -> budget.gpsStationaryIntervalMs
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        if (locationListening && (!wanted || mode != locationMode || targetIntervalMs != locationIntervalMs)) {
            stopLocationUpdates(lm)
        }
        if (wanted && !locationListening) {
            locationMode = mode
            locationIntervalMs = targetIntervalMs
            val fused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.hasProvider(LocationManager.FUSED_PROVIDER)
            if (fused) {
                requestFixes(lm, listOf(LocationManager.FUSED_PROVIDER), locationListener)
                when {
                    backstopOn -> requestFixes(lm, rawProviders(lm), backstopListener)
                    // The first fused fix can take a while on a balanced, 60 s request.
                    !fusedEverFixed -> locatingHandler.postDelayed(backstopCheck, if (fast) FUSED_SILENT_FAST_MS else FUSED_SILENT_MS)
                }
            } else requestFixes(lm, rawProviders(lm), locationListener)
            requestDotFixes(lm)
            locationListening = true
        }
    }

    private fun rawProviders(lm: LocationManager) =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { lm.isProviderEnabled(it) }

    @SuppressLint("MissingPermission") // only called from updateLocationUpdates(), which checks it
    private fun requestFixes(lm: LocationManager, providers: List<String>, listener: LocationListenerCompat) {
        val locating = locationMode == 2
        val fast = locationMode >= 1
        val intervalMs = when {
            locating -> GPS_PINPOINT_INTERVAL_MS
            locationIntervalMs > 0L -> locationIntervalMs
            fast -> GPS_FAST_INTERVAL_MS
            else -> GPS_STATIONARY_INTERVAL_MS
        }
        val minDistanceM = when {
            locating -> 0f
            fast -> 5f
            else -> GPS_STATIONARY_MIN_DISTANCE_M
        }
        providers.forEach { p ->
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val request = android.location.LocationRequest.Builder(intervalMs)
                        .setQuality(
                            if (fast) android.location.LocationRequest.QUALITY_HIGH_ACCURACY
                            else android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
                        )
                        .setMinUpdateDistanceMeters(minDistanceM)
                        .build()
                    lm.requestLocationUpdates(p, request, mainExecutor, listener)
                } else {
                    lm.requestLocationUpdates(p, intervalMs, minDistanceM, listener, Looper.getMainLooper())
                }
                lm.getLastKnownLocation(p)?.let { if (lastLocation == null) lastLocation = it }
            } catch (e: Exception) {
                Log.w(TAG, "Location provider $p unavailable", e)
            }
        }
    }

    /** No fused fix yet: GPS and network join in (fused stays on, and takes over at its first fix). */
    private fun engageBackstop() {
        if (!locationListening || fusedEverFixed || backstopOn || !hasFineLocation()) return
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val raw = rawProviders(lm)
        if (raw.isEmpty()) { Log.w(TAG, "No fused fix yet, and GPS and network location are both off: nothing to fall back on"); return }
        Log.i(TAG, "No fused fix yet: raw ${raw.joinToString("+")} location on as a backstop")
        backstopOn = true
        requestFixes(lm, raw, backstopListener)
    }

    /**
     * Every fix the phone computes, with no distance filter: the requests above skip fixes until you move 5-25 m,
     * so standing still would leave the GPS dot red. Only refreshes the dot; the scan still uses [onFix].
     */
    private val dotListener = LocationListenerCompat {
        if (!it.hasAccuracy()) return@LocationListenerCompat
        if (it.provider == LocationManager.NETWORK_PROVIDER && System.currentTimeMillis() - lastRawGpsAt < RAW_GPS_PREFERRED_MS) return@LocationListenerCompat
        gpsAt = System.currentTimeMillis(); gpsAccuracyM = it.accuracy
        if (locationMode == 0) {
            val speed = if (it.hasSpeed()) it.speed else null
            if (stationaryTracker.isMovedFromAnchor(it.latitude, it.longitude, speed, it.accuracy)) {
                onFix(it)
            } else if (stationaryTracker.isPotentialMovingFix(speed, it.accuracy) || stationaryTracker.hasPendingSpeedStreak()) {
                val nowMs = System.currentTimeMillis()
                stationaryTracker.onFix(it.latitude, it.longitude, speed, nowMs, it.accuracy)
                if (!stationaryTracker.isStationary(nowMs)) {
                    onFix(it)
                }
            }
        }
    }

    @SuppressLint("MissingPermission") // only called from updateLocationUpdates(), which checks it
    private fun requestDotFixes(lm: LocationManager) {
        gpsStaleMs = if (locationMode >= 1) {
            maxOf(10_000L, locationIntervalMs * 3L)
        } else {
            maxOf(90_000L, (locationIntervalMs * 3L) / 2L)
        }
        if (!lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) return
        runCatching { lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1_000L, 0f, dotListener, Looper.getMainLooper()) }
            .onFailure { Log.w(TAG, "Passive location unavailable", it) }
    }

    private fun stopLocationUpdates(lm: LocationManager) {
        locatingHandler.removeCallbacks(backstopCheck)
        runCatching { lm.removeUpdates(dotListener) }
        runCatching { lm.removeUpdates(locationListener) }
        runCatching { lm.removeUpdates(backstopListener) } // backstopOn stays: re-requested with the next mode
        locationListening = false
    }

    // ---- Pipeline -------------------------------------------------------------

    /** Resolves an arrival-time GPS fix for raw frame telemetry without waiting on DeviceRegistry. */
    private fun arrivalLocationFor(now: Long): Location? {
        val best = lastLocation ?: lastFix ?: return null
        val usable = best.takeIf { usableForPlacing(it) } ?: return null
        val geo = placeAt(now, usable) ?: return usable
        return Location(usable).apply {
            latitude = geo.lat
            longitude = geo.lon
            time = now
        }
    }

    /** Something the phone's own Bluetooth or Wi-Fi chip heard. Returns true when a Tier-A emitter arrived. */
    private fun processPhone(a: Advert): Boolean {
        HeardBy.phone.mark(a.mac)
        if (a.source == Advert.Source.WIFI) {
            if (a.rssiMeasured && a.rssi > -127) {
                org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.recordInternalWifi(
                    mac = a.mac,
                    freqMhz = a.wifi?.frequencyMhz,
                    rssiDbm = a.rssi,
                    nowMs = a.timestamp
                )
            }
        } else {
            org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.recordBle(a.mac, a.timestamp)
        }
        org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.logRawSensorFrame(
            context = this,
            sensor = if (a.source == Advert.Source.WIFI) "INTERNAL_WIFI" else "BLE",
            identifier = org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac(a.mac),
            ssidOrName = a.name,
            rawRssiDbm = a.measuredRssi,
            snrDb = null,
            freqMhz = a.wifi?.frequencyMhz,
            userLoc = arrivalLocationFor(a.timestamp),
            tsMs = a.timestamp
        )
        return process(a)
    }

    private fun isBleTrackerAdvert(a: Advert): Boolean {
        if (!a.isBle) return false
        // Apple FindMy / AirTag (0x004C type 0x12 or 0x07), Samsung SmartTag (0xFD5A/0xFD59),
        // Tile (0xFEED/0xFEEC), Google Find My Device (0xFEAA), Chipolo/Pebblebee (0xFE63)
        a.manufacturerData[0x004C]?.let { bytes ->
            if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF == 0x12 || bytes[0].toInt() and 0xFF == 0x07)) return true
        }
        val trackerUuids = listOf(0xFD5A, 0xFD59, 0xFEED, 0xFEEC, 0xFEAA, 0xFE63).map { Advert.uuid16(it) }
        if (a.serviceUuids.any { it in trackerUuids } || a.serviceData.keys.any { it in trackerUuids }) return true
        return false
    }

    /**
     * @param via the linked Sentinel that heard it (Sentinel Link), with [peerAt] where that Sentinel was;
     * null for what this phone and its hardware heard. [quiet]: listed and logged, no alert (Sentinel Link screen).
     */
    private fun process(a: Advert, reportedRemoteId: RemoteId.Info? = null, broadcast: DeviceRegistry.GeoSample? = null,
                        via: String? = null, peerAt: Location? = null, toMesh: Boolean = via == null, quiet: Boolean = false): Boolean {
        val now = a.timestamp
        val mac = a.mac
        if (OuiWatchlist.version != watchlistVersion) recheckWatchlist(now)

        // Remote ID messages arrive one type at a time; merge every packet.
        var remoteId: RemoteId.Info? = reportedRemoteId
        if (a.isBle) {
            a.serviceData[Advert.uuid16(0xFFFA)]?.let { remoteId = RemoteId.decodeBle(it, DeviceRegistry.remoteIdOf(mac)) }
        } else {
            a.wifi?.infoElements?.forEach { (id, payload) ->
                if (id == 221 && RemoteId.isWifiIe(payload)) {
                    RemoteId.decodeWifiIe(payload, remoteId ?: DeviceRegistry.remoteIdOf(mac))?.let { remoteId = it }
                }
            }
        }
        if (via == null && (remoteId != null || org.tucsoncommunity.kokoho.usb.UsbWifi.isDronePriorityOui(mac))) {
            val hasPos = remoteId?.hasPosition == true
            val hasBasicId = !remoteId?.uasId.isNullOrBlank()
            org.tucsoncommunity.kokoho.usb.UsbWifi.noteDroneActivity(
                mac = mac,
                hasPosition = hasPos,
                nowMs = now
            )
            if (hasPos && hasBasicId) {
                org.tucsoncommunity.kokoho.usb.UsbWifi.onDroneRidDecoded(6, now)
            } else {
                org.tucsoncommunity.kokoho.usb.UsbWifi.requestDroneRidHold(6, now)
            }
        }

        // Layer 1 Unfiltered Evidence Ring vs Layer 2 Alert Candidate Gate:
        // Capture all Wi-Fi APs/clients and structured BLE devices into the bounded 48h `DeviceRegistry` / `known_devices`
        // evidence ring (excluding only unidentifiable Apple/Samsung consumer RPA clutter without tactical UUIDs),
        // while keeping alert/follow processing strictly gated on `isRelevantCandidate`.
        val fastVendor = if (a.randomBle) null else VendorDb.macVendor(mac)
        val (_, effectiveVendor) = advertVendors(a, fastVendor)
        val isTrackerPayload = isBleTrackerAdvert(a)
        val isBleTactical = org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchesBleTacticalPayload(a)
        val isRelevantCandidate = isBleTactical || org.tucsoncommunity.kokoho.posture.KokohoSignatures.isRelevantBleOrWifiCandidate(
            mac = mac,
            nameOrSsid = a.name,
            vendor = effectiveVendor,
            hasRemoteId = remoteId != null,
            isBleTrackerPayload = isTrackerPayload,
            advert = a
        )
        if (via == null && a.isBle) {
            org.tucsoncommunity.kokoho.sdr.Tpms.decodeBle(a)?.let { bleTpms ->
                onTpmsReading(bleTpms, (a.rssi + 105).coerceIn(8, 55).toDouble())
            }
        }
        val signalTier = org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifySignalTier(
            context = this,
            macOrFacet = mac,
            ssidOrName = a.name,
            vendor = effectiveVendor,
            advert = a,
            hasRemoteId = remoteId != null
        )
        val isTierBCandidate = signalTier == org.tucsoncommunity.kokoho.posture.KokohoSignatures.WatchlistTier.TIER_B
        val keepInEvidenceRing = isRelevantCandidate || isTierBCandidate || a.isWifi || !a.randomBle || !a.name.isNullOrBlank() || a.serviceUuids.isNotEmpty()
        if (!keepInEvidenceRing) {
            return false
        }

        if (a.isWifi) org.tucsoncommunity.kokoho.data.TrustedNetworks.onSeen(mac, a.name) // before anything asks whether it's whitelisted

        // Every tracker advert counts toward a fake-tracker flood (HackerWatch).
        if (a.isBle) org.tucsoncommunity.kokoho.detect.HackerWatch.tagFlood(a, now)?.let { onTagFlood(it) }

        val prev = classified[mac]
        val newlyNamed = !a.name.isNullOrBlank() && DeviceRegistry.knownNameOf(mac) == null
        // A newly heard address counts toward a Bluetooth spam flood (HackerWatch).
        val spam = if (prev == null) org.tucsoncommunity.kokoho.detect.HackerWatch.bleSpam(a, now) else null
        val c = if (prev == null || newlyNamed || now - prev.time >= CLASSIFY_INTERVAL_MS) {
            classify(a, now, listOfNotNull(spam, org.tucsoncommunity.kokoho.detect.HackerWatch.evilTwin(a))).also { classified[mac] = it }
        } else {
            prev
        }
        // Whitelist rules (Ignore all like this...) look at its matches: before anything asks whether it's whitelisted.
        if (org.tucsoncommunity.kokoho.data.TrustRules.rules.isNotEmpty())
            org.tucsoncommunity.kokoho.data.TrustRules.onSeen(org.tucsoncommunity.kokoho.data.TrustRules.factsOf(mac, a.name, c.vendor, c.hits, a))

        // Place devices only with a fresh, precise fix: a stale or WiFi/cell-based one
        // (often 100 m+ off) would put the dot far from where the device really was.
        val bestLoc = lastLocation ?: lastFix
        val loc = if (via != null) peerAt else bestLoc?.takeIf { usableForPlacing(it) }
        val geo = if (via != null) loc?.let { DeviceRegistry.GeoSample(now, it.latitude, it.longitude) } else loc?.let { placeAt(now, it) }
        val placedLoc: Location? = if (via != null || geo == null) {
            loc
        } else {
            (if (loc != null) Location(loc) else Location("interpolated")).apply {
                latitude = geo.lat
                longitude = geo.lon
                time = now
            }
        }
        val here = bestLoc?.let { DeviceRegistry.GeoSample(System.currentTimeMillis(), it.latitude, it.longitude) }
        val isFirst = DeviceRegistry.report(a, c.hits, c.identity, c.vendor, remoteId, geo, now, broadcast, here, false, via != null)
        if (isFirst) serviceScope.launch { loadHistory(mac) }
        if (via == null) {
            val ringFacet = if (remoteId != null) {
                "uas:mac:${org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac(mac)}"
            } else {
                "hw:mac:${org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac(mac)}"
            }
            org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.record(
                context = this,
                facetKey = ringFacet,
                tier = signalTier,
                modality = a.source.name,
                signalDb = a.rssi.toDouble(),
                label = a.name ?: c.vendor,
                lat = placedLoc?.latitude,
                lon = placedLoc?.longitude,
                timestampMs = now,
                freqMhz = a.wifi?.frequencyMhz,
                isHiddenSsid = a.isWifi && a.name.isNullOrBlank(),
                isRandomMac = a.randomBle,
                bleManufacturerId = a.manufacturerData.keys.firstOrNull(),
                bleServiceUuid = a.serviceUuids.firstOrNull()?.toString()
            )
            org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.updateSensorPosture(
                internalWifiActive = a.isWifi || org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.currentSensorPosture().internalWifiActive,
                bleActive = a.isBle || org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.currentSensorPosture().bleActive,
                gpsAccuracyM = bestLoc?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble(),
                nowMs = now
            )
            if (a.isBle && (isRelevantCandidate || isTierBCandidate) && !isTrackerPayload) {
                triggerPassByWifiCue("BLE_VEHICLE_CUE", now)
            }
        }

        if (via == null) remoteId?.let { info -> if (loc != null) maybeAlertDroneOverhead(a, info, loc, now) }
        val wallNow = System.currentTimeMillis()
        val isTierAEmitter = via == null &&
            signalTier == org.tucsoncommunity.kokoho.posture.KokohoSignatures.WatchlistTier.TIER_A &&
            !isTrackerPayload &&
            !WhitelistCache.contains(mac)
        if (isTierAEmitter) {
            val prevUrgentAt = lastUrgentEvalByMac[mac] ?: 0L
            if (isFirst || (wallNow - prevUrgentAt) >= 2_000L) {
                lastUrgentEvalByMac[mac] = wallNow
                requestImmediatePostureEvaluation(wallNow, isNewTierAEmitter = isFirst)
            }
        } else if (via == null && org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSharingActive(this)) {
            maybeEvaluatePostureForSharing(wallNow, isFlaggedOrTierA = isRelevantCandidate)
        }
        if (!isRelevantCandidate) return isTierAEmitter

        val best = c.hits.firstOrNull() ?: return isTierAEmitter
        // Ignored trackers (their address changes, so they can't be whitelisted); this is
        // also where an ignored "it's mine" tag carries its mute over to a new address.
        // Any tracker match counts, not just the top one.
        val trackerHit = c.hits.firstOrNull { it.category == Category.TRACKER }
        if (trackerHit != null && org.tucsoncommunity.kokoho.data.TrackerMutes.onSeen(
                this, mac, trackerHit.label, a.rssi, now, DeviceRegistry.linkedFrom(mac))
        ) return isTierAEmitter
        if (WhitelistCache.contains(mac)) return isTierAEmitter
        if (via == null && placedLoc != null &&
            (org.tucsoncommunity.kokoho.detect.FixedRouter.routerOnly(c.hits) || c.hits.any { it.category == Category.MOBILE_PRINTER }) &&
            stationaryClutterRecordedThisSession.add(mac)
        ) {
            org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2.recordStationaryClutter(
                context = this,
                mac = mac,
                lat = placedLoc.latitude,
                lon = placedLoc.longitude,
                nowMs = now
            )
        }
        if (!org.tucsoncommunity.kokoho.detect.FixedRouter.quiet(
                mac, c.hits, a.name, a.wifi?.capabilities, placedLoc?.latitude, placedLoc?.longitude
            )
        ) noteLocating(mac)

        maybeLog(a, best, c.vendor, placedLoc, now, via)
        if (!quiet) maybeAlert(a, best, c.hits, now, via)
        // Following is about this phone: a device near another Sentinel isn't following it.
        if (via != null) return isTierAEmitter

        val trackerPaused = best.category == Category.TRACKER && now < Prefs.trackerFollowPausedUntil(this)
        val followMs = Prefs.followMinMinutes(this) * 60_000L
        val followM = Prefs.followMinMeters(this).toDouble()
        // Followers that stay in range, and ones that keep turning up at places along your way.
        if (placedLoc != null && !best.listOnly) placeFollow.heard(mac, DeviceRegistry.linkedFrom(mac), now, placedLoc.latitude, placedLoc.longitude)
        // Legacy checkFollowing direct alerts are intentionally disabled under KokohoAlertDriver.
        return isTierAEmitter
    }

    /** [DeviceRegistry.ownerPhone] per tracker, rechecked every [OWNER_CHECK_MS]. */
    private val ownerChecks = HashMap<String, Pair<Long, String?>>()

    private fun ownerPhone(mac: String, now: Long): String? = synchronized(ownerChecks) {
        ownerChecks[mac]?.takeIf { now - it.first < OWNER_CHECK_MS }?.let { return it.second }
        if (ownerChecks.size > 200) ownerChecks.entries.removeIf { now - it.value.first >= OWNER_CHECK_MS }
        DeviceRegistry.ownerPhone(mac).also { ownerChecks[mac] = now to it }
    }

    /** Matches an ESP32 board reported, kept a few minutes so re-classification keeps them. */
    private val espHits = HashMap<String, Pair<Long, List<Hit>>>()

    /** Watchlist matches from what external hardware heard in a device's frames, kept like [espHits]. */
    private val probeHits = HashMap<String, Pair<Long, List<Hit>>>()

    /**
     * What a USB adapter or a Marauder board heard from [mac] beyond its address: the
     * network names it asked for (kept in the requested-networks list when that's on),
     * its WPS maker / model / name and its probe fingerprint. All checked against the watchlist.
     */
    private fun noteProbes(mac: String, ssids: List<String>, rssi: Int, now: Long,
                           wps: org.tucsoncommunity.kokoho.usb.ProbeIntel.Wps? = null, fingerprint: String? = null, hidden: Boolean = false,
                           skeleton: Long? = null, traits: String? = null) {
        org.tucsoncommunity.kokoho.usb.ProbeIntel.note(mac, wps, fingerprint, ssids, hidden, skeleton, traits)
        // Kept in the requested-networks list when that's on, and always while a trace records.
        // Where it was asked for: this phone's position, when the fix is fresh and good enough to place devices.
        val at = lastFix?.takeIf { usableForPlacing(it) }
            ?.let { it.latitude to it.longitude }
        org.tucsoncommunity.kokoho.data.ProbeLog.record(this, mac, ssids, rssi, now, force = false,
            wps = wps, fingerprint = fingerprint, at = at, traits = traits)
        val hits = OuiWatchlist.probeHits(ssids) + OuiWatchlist.fingerprintHits(fingerprint) + OuiWatchlist.wpsHits(wps) +
            OuiWatchlist.fingerprintHits(skeleton?.let { org.tucsoncommunity.kokoho.usb.ProbeIntel.shapeKey(it) }) +
            OuiWatchlist.fingerprintHits(wps?.uuid?.let { org.tucsoncommunity.kokoho.usb.ProbeIntel.uuidKey(it) })
        if (hits.isEmpty()) return
        val before = probeHits[mac]
        probeHits[mac] = now to hits
        if (before == null || before.second != hits || now - before.first >= ESP_HIT_TTL_MS) classified.remove(mac)
    }

    private fun processUsbWifi(m: org.tucsoncommunity.kokoho.usb.MonitorSighting) {
        val now = System.currentTimeMillis()
        val mac = org.tucsoncommunity.kokoho.util.MacUtil.normalize(m.mac)
        org.tucsoncommunity.kokoho.usb.HeardBy.usb.mark(mac, now)
        if (m.rssiMeasured && m.rssi > -127) {
            org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.recordUsbWifi(
                mac = mac,
                freqMhz = m.frequencyMhz,
                rssiDbm = m.rssi,
                nowMs = now
            )
        }
        org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.logRawSensorFrame(
            context = this,
            sensor = "USB_WIFI",
            identifier = mac,
            ssidOrName = m.ssid ?: m.wps?.label,
            rawRssiDbm = m.measuredRssi,
            snrDb = null,
            freqMhz = m.frequencyMhz.takeIf { it > 0 },
            userLoc = arrivalLocationFor(now),
            tsMs = now
        )
        if (!m.ssid.isNullOrBlank()) {
            org.tucsoncommunity.kokoho.usb.UsbWifi.onWifiSsidCaptured(mac, now)
        } else if (m.isAccessPoint) {
            val ch = org.tucsoncommunity.kokoho.usb.MonitorFrames.channelOf(m.frequencyMhz)
            if (ch > 0 && org.tucsoncommunity.kokoho.posture.KokohoSignatures.isRelevantBleOrWifiCandidate(
                    mac = mac,
                    nameOrSsid = null,
                    vendor = VendorDb.macVendor(mac),
                    hasRemoteId = false,
                    isBleTrackerPayload = false,
                    advert = null
                )
            ) {
                org.tucsoncommunity.kokoho.usb.UsbWifi.requestSsidMicroPark(mac, ch, now)
            }
        }
        noteProbes(mac, m.probedSsids, m.rssi, now, m.wps, m.fingerprint, m.hiddenNetwork, m.probeSkeleton, m.probeTraits)
        val a = Advert(
            // A client has no network name; its WPS device name or model says what it is.
            mac = mac, source = Advert.Source.WIFI, rssi = m.rssi, name = m.ssid ?: m.wps?.label,
            addressType = org.tucsoncommunity.kokoho.detect.AddressType.ofWifi(mac),
            wifi = Advert.WifiInfo(m.frequencyMhz, m.capabilities, m.standard, m.infoElements, client = !m.isAccessPoint,
                wildcardProbe = m.wildcardProbe, flockProbeIe = m.flockProbeIe, probeSkeleton = m.probeSkeleton,
                probeRun = m.probeRun,
                bssid = m.bssid?.takeIf { !m.isAccessPoint }?.let { org.tucsoncommunity.kokoho.util.MacUtil.normalize(it) }?.takeIf { it != mac },
                upSince = m.upSince, dataBytes = m.dataBytes),
            timestamp = now,
            rssiMeasured = m.rssiMeasured
        )
        process(a, null)
    }

    /** A USB Bluetooth adapter's advertising report: the same as one the phone's Bluetooth heard, badged USB BT. */
    private fun processUsbBt(r: org.tucsoncommunity.kokoho.usb.UsbBluetooth.Report) {
        val a = AdvertFactory.fromHci(r)
        org.tucsoncommunity.kokoho.usb.HeardBy.usbBt.mark(a.mac, a.timestamp)
        org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.recordBle(a.mac, a.timestamp)
        org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.logRawSensorFrame(
            context = this,
            sensor = "USB_BT",
            identifier = org.tucsoncommunity.kokoho.posture.KokohoSignatures.normalizeMac(a.mac),
            ssidOrName = a.name,
            rawRssiDbm = a.measuredRssi,
            snrDb = null,
            freqMhz = null,
            userLoc = arrivalLocationFor(a.timestamp),
            tsMs = a.timestamp
        )
        process(a)
    }

    /** The watchlist version the cached classifications were made with. */
    private var watchlistVersion = OuiWatchlist.version

    /**
     * The watchlist changed (entry added or removed, preset switched): re-check every device
     * now instead of waiting for cached results and held matches to expire. A device that is
     * no longer flagged stops its radar beeps and can alert again if it's re-added.
     */
    private fun recheckWatchlist(now: Long) {
        watchlistVersion = OuiWatchlist.version
        classified.clear()
        for (a in DeviceRegistry.lastAdverts()) {
            val c = classify(a, now)
            DeviceRegistry.replaceHits(a.mac, c.hits)
            if (c.hits.isEmpty()) lastAlerted.remove(a.mac)
        }
    }

    /** Resolves manufacturer/service-UUID vendors (even for randomized BLE adverts such as Axon BWC/Signal). */
    private fun advertVendors(a: Advert, macVendor: String?): Pair<List<String>, String?> {
        val isRandomStaticBle = a.isBle && org.tucsoncommunity.kokoho.posture.KokohoSignatures.isRandomStaticBleMac(a.mac)
        val companyVendors = a.manufacturerData.keys.mapNotNull { id ->
            when {
                id == 0x067C -> "Axon Enterprise"
                isRandomStaticBle && id == 0x04EC -> null
                else -> VendorDb.company(id)
            }
        }
        val serviceVendors = a.serviceUuids.mapNotNull { uuid ->
            when (Advert.shortOf(uuid)) {
                0xFE6C, 0xFC81, 0xFE6B -> "Axon Enterprise"
                0xFE79, 0xFD66 -> "Zebra Technologies"
                0xFD8E, 0xFE04 -> if (isRandomStaticBle) null else "Motorola Solutions"
                else -> null
            }
        }
        val extraVendors = (companyVendors + serviceVendors).distinct()
        return extraVendors to (macVendor ?: extraVendors.firstOrNull())
    }

    private fun classify(a: Advert, now: Long, extra: List<Hit> = emptyList()): Classified {
        val macVendor = if (a.randomBle) null else VendorDb.macVendor(a.mac)
        val identity = DeviceIntel.identify(a, macVendor)
        val (companyVendors, vendor) = advertVendors(a, macVendor)
        // Per-packet rules, the watchlist, matches carried over from a rotated address and the
        // patrol-vehicle cluster, then fused into one calibrated score.
        // A network whose name has one of your ignored words (Settings › Ignored network names): listed, never flagged.
        val ignored = (a.source == Advert.Source.WIFI && a.wifi?.client != true &&
            a.name?.let { SignatureEngine.ignoredSsid(it, Prefs.ignoredSsidAll(this)) } == true) ||
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.isNonFlockIgnoredInfraOrRetail(a.mac, a.name, vendor)
        val raw = if (ignored) emptyList() else SignatureEngine.classify(a) +
            OuiWatchlist.hits(a.mac, a.name, listOfNotNull(macVendor) + companyVendors) +
            OuiWatchlist.advertHits(a) +
            OuiWatchlist.comboHits(org.tucsoncommunity.kokoho.oui.ComboRule.Facts(a.name, listOfNotNull(macVendor) + companyVendors,
                org.tucsoncommunity.kokoho.oui.ComboRule.band(a.isBle, a.wifi?.frequencyMhz),
                org.tucsoncommunity.kokoho.usb.ProbeIntel.of(a.mac)?.let { p -> setOfNotNull(p.fingerprint, p.skeleton?.let { org.tucsoncommunity.kokoho.usb.ProbeIntel.shapeKey(it) }) }.orEmpty(),
                identity.type, a.rssi)) +
            DeviceRegistry.inheritedHits(a.mac) +
            listOfNotNull(DeviceRegistry.clusterHit(a.mac, now), org.tucsoncommunity.kokoho.sdr.P25Link.hitFor(a.mac)) +
            espHits[a.mac]?.takeIf { now - it.first < ESP_HIT_TTL_MS }?.second.orEmpty() +
            probeHits[a.mac]?.takeIf { now - it.first < ESP_HIT_TTL_MS }?.second.orEmpty() +
            extra
        val noAirTags = Prefs.excludeAirTags(this)
        val kept = DeviceIntel.dropTrainRouter(org.tucsoncommunity.kokoho.detect.FlockNoise.filter(raw, a.name, OuiWatchlist.flockRegion, Prefs.flockCameras(this)), a)
        // Non-stop probing backs up a fixed-camera match that survived the noise filters (never alone).
        val sifted = kept + listOfNotNull(org.tucsoncommunity.kokoho.detect.ProbeBehaviour.supportHit(a, kept))
        val (on, off) = sifted.filter { !(noAirTags && SignatureEngine.isAppleFindMy(it)) }
            .partition { Prefs.categoryEnabled(this, it.category) }
        val hits = EvidenceFusion.fuse(on)
        // A kind turned off in the detection list still names the device (an Arlo base station with home
        // cameras off): listed like any other device, no colour, no alert, not logged.
        val quiet = if (hits.isEmpty()) EvidenceFusion.fuse(off).firstOrNull()?.takeIf { !it.listOnly } else null
        val named = quiet?.let { DeviceIntel.quietlyIdentified(identity, it) } ?: identity
        return Classified(now, hits, named, vendor)
    }

    private fun maybeLog(a: Advert, best: Hit, vendor: String?, loc: Location?, now: Long, via: String? = null) {
        if (via != null && !Prefs.saveLinked(this)) return
        val prevLogged = lastLogged[a.mac] ?: 0L
        if (now - prevLogged < LOG_THROTTLE_MS) return
        lastLogged[a.mac] = now
        logDetection(a.mac, a.source.name, best, now, loc?.latitude, loc?.longitude,
            rssi = a.rssi, vendor = vendor, deviceName = a.name,
            radio = org.tucsoncommunity.kokoho.detect.DeviceIntel.radioSummary(a),
            heardBy = via?.let { "via $it" } ?: org.tucsoncommunity.kokoho.usb.HeardBy.own(a.mac, a.source, a.name))
    }

    private fun logDetection(
        @Suppress("UNUSED_PARAMETER") mac: String,
        @Suppress("UNUSED_PARAMETER") source: String,
        @Suppress("UNUSED_PARAMETER") hit: Hit,
        @Suppress("UNUSED_PARAMETER") now: Long,
        @Suppress("UNUSED_PARAMETER") latitude: Double?,
        @Suppress("UNUSED_PARAMETER") longitude: Double?,
        @Suppress("UNUSED_PARAMETER") rssi: Int = 0,
        @Suppress("UNUSED_PARAMETER") vendor: String? = null,
        @Suppress("UNUSED_PARAMETER") deviceName: String? = null,
        @Suppress("UNUSED_PARAMETER") radio: String? = null,
        @Suppress("UNUSED_PARAMETER") heardBy: String? = null
    ) {
        // Intentional detections are persisted exclusively via KokohoDatabaseV2 (KokohoEntityLedger + user_reports);
        // raw debug telemetry is handled by FieldTelemetryLogger on BuildConfig.DEBUG builds.
    }

    /**
     * The ways not to alert you about this: what its category has turned off (Settings › What to detect)
     * plus what your watchlist entry for the device has.
     */
    private fun alertsOff(category: Category, mac: String? = null, hits: List<Hit> = emptyList()): Set<AlertKind> =
        Prefs.categoryAlertsOff(this, category) + (if (mac != null) OuiWatchlist.alertsOff(mac, hits) else emptySet())

    private fun maybeAlert(a: Advert, best: Hit, hits: List<Hit>, now: Long, via: String? = null) {
        // Single-brain Monitor parity: raw sensor hits NEVER fire AlertPlayer or NotificationHelper directly.
        // Instead, trigger KokohoPostureEngine.evaluate so PostureAlertSubscriber alerts strictly on Monitor surface/escalation.
        if (best.category == Category.TRACKER) return
        if (best.listOnly || best.confidence < Prefs.alertThreshold(this, best.category)) return
        if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isIgnoredInfrastructureOrRetail(a.mac, a.name)) return
        val wifi = a.wifi
        if (wifi != null && !wifi.client && !org.tucsoncommunity.kokoho.posture.KokohoSignatures.isExplicitAgencyOrTacticalSsid(a.name, a.mac)) {
            val upSince = wifi.upSince
            if (upSince != null && now > upSince && (now - upSince) > org.tucsoncommunity.kokoho.posture.KokohoSignatures.MAX_MOBILE_BEACON_UPTIME_MS) return
            if (!a.name.isNullOrBlank() && org.tucsoncommunity.kokoho.posture.KokohoSignatures.isOpenPublicWifiCapabilities(wifi.capabilities)) return
        }
        val alertPos = lastLocation ?: lastFix
        if (org.tucsoncommunity.kokoho.detect.FixedRouter.quiet(
                a.mac, hits, a.name, a.wifi?.capabilities, alertPos?.latitude, alertPos?.longitude
            )
        ) return
        if (org.tucsoncommunity.kokoho.data.AlertMutes.isMuted(this, a.mac, now)) return
        lastAlerted[a.mac] = now
        if (via == null) {
            requestImmediatePostureEvaluation(System.currentTimeMillis(), isNewTierAEmitter = false)
        }
    }

    private fun knownAlprActive() = false

    private fun checkKnownAlpr(@Suppress("UNUSED_PARAMETER") loc: Location) = Unit

    /** Remote ID drone proximity triggers immediate single-brain Monitor evaluation rather than a separate out-of-band beep. */
    private fun maybeAlertDroneOverhead(a: Advert, info: RemoteId.Info, loc: Location, now: Long) {
        if (!Prefs.categoryEnabled(this, Category.DRONE) || WhitelistCache.contains(a.mac)) return
        if (org.tucsoncommunity.kokoho.data.AlertMutes.isMuted(this, a.mac, now)) return
        DroneProximity.overheadHit(info, loc.latitude, loc.longitude) ?: return
        lastDroneOverhead[a.mac] = now
        requestImmediatePostureEvaluation(now)
    }

    // ---- History & housekeeping -----------------------------------------------

    private suspend fun loadHistory(@Suppress("UNUSED_PARAMETER") mac: String) {
        // Ambient per-MAC Room history lookup disabled under Unified DB v2 (`kokoho_v2.db`).
    }

    /**
     * Runs [block] while holding a bounded CPU wake slice and releases the wakelock
     * deterministically in `finally` so the phone can deep-sleep immediately between slices.
     */
    private inline fun <T> withWakeSlice(maxMs: Long = WAKE_SLICE_MAX_MS, block: () -> T): T =
        Companion.withWakeSlice(wakeLock, maxMs, block)

    private suspend fun flushHistory() {
        // Ambient known_devices/device_details flushing disabled under Unified DB v2.
    }

    private suspend fun pruneOldData() {
        // Intentional entity/sighting retention is managed by KokohoDatabaseV2 (`kokoho_v2.db`).
    }

    private fun startHousekeeping() {
        housekeepingJob?.cancel()
        housekeepingJob = serviceScope.launch {
            while (isActive) {
                val intervalMs = if (isScreenInteractive()) STATUS_INTERVAL_SCREEN_ON_MS else STATUS_INTERVAL_SCREEN_OFF_MS
                delay(intervalMs)
                withWakeSlice {
                    val devices = DeviceRegistry.snapshot()
                    val flagged = devices.count { d -> org.tucsoncommunity.kokoho.ui.LiveWindow.alerting(d) }
                    val text = "${devices.size} device${if (devices.size == 1) "" else "s"} nearby" +
                        (if (flagged > 0) " · $flagged flagged" else "") +
                        (org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Hold?.let { " · holding P25 talkgroup $it" } ?: "")
                    if (shouldPostServiceNotification(lastNotificationText, text)) {
                        lastNotificationText = text
                        NotificationHelper.updateServiceNotification(this@ScanForegroundService, text)
                    }
                    // Settings > Data > Live export: files another mapping app can read (every 30 s).
                    runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            org.tucsoncommunity.kokoho.util.LiveExport.maybeWrite(this@ScanForegroundService, DeviceRegistry.sessionStart, lastLocation ?: lastFix)
                        }
                    }.onFailure { Log.w(TAG, "Live export failed", it) }
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastHistoryFlush >= HISTORY_FLUSH_MS) {
                        runCatching { flushHistory() }.onFailure { Log.w(TAG, "History flush failed", it) }
                    }
                    // Forget classification cache for devices that left.
                    classified.keys.retainAll(devices.map { it.mac }.toSet())
                    pruneTimestamps(nowMs)
                    watchdog()
                    if (nowMs - lastUsbBusReconcileAt >= USB_BUS_RECONCILE_INTERVAL_MS) {
                        lastUsbBusReconcileAt = nowMs
                        runCatching { org.tucsoncommunity.kokoho.usb.UsbWifi.reconcileUsbBus(this@ScanForegroundService) }
                        runCatching { org.tucsoncommunity.kokoho.sdr.SdrRadio.reconcileUsbBus(this@ScanForegroundService) }
                    }
                    // Re-evaluate stationary screen-off GPS & BLE power modes once dwell crosses 120 s.
                    updateLocationOnMain()
                    android.os.Handler(Looper.getMainLooper()).post {
                        if (isRunning) applyBle()
                    }
                }
            }
        }
    }

    /**
     * Drops per-address timestamps old enough to make no difference any more (an entry past its window acts
     * the same as none), so a long scan past thousands of rotating addresses doesn't keep every one of them.
     */
    private fun pruneTimestamps(now: Long) {
        val alertKeep = maxOf(Prefs.dedupeWindowMs(this), RADAR_HOLD_MS)
        lastAlerted.entries.removeAll { now - it.value > alertKeep }
        lastLogged.entries.removeAll { now - it.value >= LOG_THROTTLE_MS }
        lastDroneOverhead.entries.removeAll { now - it.value >= DRONE_OVERHEAD_REPEAT_MS }
        lastUrgentEvalByMac.entries.removeAll { now - it.value >= 60_000L }
        // These two belong to the pipeline thread.
        pipeline.post {
            espHits.entries.removeAll { now - it.value.first >= ESP_HIT_TTL_MS }
            probeHits.entries.removeAll { now - it.value.first >= ESP_HIT_TTL_MS }
        }
    }

    // ---- Watchdog ----------------------------------------------------------------

    @Volatile private var lastBleResultAt = 0L
    @Volatile private var lastWifiResultAt = 0L
    @Volatile private var lastUsbBusReconcileAt = 0L
    @Volatile private var bleStartedAt = 0L
    @Volatile private var wifiStartedAt = 0L
    /** Set when the watchdog restarted a scanner; cleared by its next result. */
    @Volatile private var bleWatchdogRestartAt: Long? = null
    private val bleRestartWindowMs = ArrayDeque<Long>()
    @Volatile private var wifiWatchdogRestartAt: Long? = null
    /** Silence allowed before a restart; doubles after each restart that brought nothing back. */
    @Volatile private var bleSilenceMs = BLE_SILENCE_MS
    @Volatile private var wifiSilenceMs = WIFI_SILENCE_MS
    /** Bluetooth results since the last watchdog tick, for [bleRate]. */
    private val bleResults = java.util.concurrent.atomic.AtomicInteger()
    private val bleRate = BleRateWatch()
    private var rateTickAt = 0L
    private var wasInteractive = false
    /** When the screen last came on, and whether the unfiltered scan was checked since. */
    private var screenOnAt = 0L
    private var screenOnChecked = true

    /** Results came back after a restart: the scanner really was stuck, so say so. */
    private fun onRecovered(which: String, restartAt: Long, now: Long) {
        if (now - restartAt <= 90_000L) {
            Log.i(TAG, "Watchdog: $which scan recovered after restart")
            lastWatchdogRestart = restartAt to which
        }
    }

    /**
     * A scanner that goes silent is restarted. Android (or a phone maker's battery
     * manager) can stop delivering results without reporting an error - the scan
     * looks alive but nothing arrives until it's restarted. Nearly every place has
     * some Bluetooth or WiFi around, so minutes of silence mean a stuck scanner.
     * Skipped with the screen off: Android pauses unfiltered BLE scans then by design.
     */
    private fun watchdog() {
        val now = System.currentTimeMillis()
        val interactive = (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        val adapterOn = runCatching {
            (getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.isEnabled == true
        }.getOrDefault(false)
        val nowBleCheck = System.currentTimeMillis()
        val smoothedBleSpeed = org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.effectiveSpeedMps(nowBleCheck).toFloat()
        val baseBleSilenceMs = computeBleSilenceThresholdMs(
            speedMps = smoothedBleSpeed.takeIf { it > 0f } ?: lastFix?.takeIf { it.hasSpeed() }?.speed,
            screenInteractive = interactive
        )
        if (bleWatchdogRestartAt == null) {
            bleSilenceMs = baseBleSilenceMs
        }
        if (interactive && adapterOn && bleWanted() &&
            now - maxOf(lastBleResultAt, bleStartedAt) > bleSilenceMs
        ) {
            Log.w(TAG, "Watchdog: no Bluetooth results for ${(now - maxOf(lastBleResultAt, bleStartedAt)) / 1000} s - restarting the scan")
            org.tucsoncommunity.kokoho.util.HwLogs.phone.log("Watchdog: no Bluetooth results for ${(now - maxOf(lastBleResultAt, bleStartedAt)) / 1000} s - restarting the scan")
            // A quiet area isn't a stuck scanner: back off while restarts bring nothing.
            if (bleWatchdogRestartAt != null) bleSilenceMs = (bleSilenceMs * 2).coerceAtMost(MAX_SILENCE_MS)
            bleWatchdogRestartAt = now
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.checkBleStall(
                nowMs = now,
                speedMps = lastFix?.takeIf { it.hasSpeed() }?.speed,
                screenInteractive = interactive,
                bleEnabled = true,
                lastResultAtMs = lastBleResultAt,
                startedAtMs = bleStartedAt
            ) {
                restartBleSafely("silence")
            }
        }
        // Throttled rather than silent: results still trickle in, at a tenth of the usual rate.
        val count = bleResults.getAndSet(0)
        val span = now - rateTickAt
        rateTickAt = now
        val bleRunning = adapterOn && bleWanted() && bleEngine.isScanning()
        var restarted = bleWatchdogRestartAt == now
        if (interactive && wasInteractive && bleRunning && !restarted) {
            if (bleRate.tick(count, span, now)) {
                Log.w(TAG, "Watchdog: Bluetooth results down to %.1f/s - restarting the scan".format(count * 1000.0 / span))
                org.tucsoncommunity.kokoho.util.HwLogs.phone.log("Watchdog: Bluetooth results down to %.1f/s - restarting the scan".format(count * 1000.0 / span))
                restarted = restartBleSafely("rate-drop")
            }
        } else if (!bleRunning || restarted) bleRate.reset()
        // With the screen off the baseline learned with it on is kept, so a scan that doesn't come back is still spotted.
        if (interactive && !wasInteractive) { screenOnAt = now; screenOnChecked = false }
        // Screen back on: Android should resume the unfiltered scan by itself, but it can stay paused while the
        // filtered one keeps running - alerts still come, the list stays empty. Nothing unfiltered since: restart once.
        if (interactive && !screenOnChecked && now - screenOnAt >= SCREEN_ON_CHECK_MS) {
            screenOnChecked = true
            if (bleRunning && !restarted && bleEngine.lastUnfilteredAt < screenOnAt && now - bleStartedAt >= SCREEN_ON_CHECK_MS) {
                Log.w(TAG, "Watchdog: no unfiltered Bluetooth results since the screen came on - restarting the scan")
                org.tucsoncommunity.kokoho.util.HwLogs.phone.log("Watchdog: no unfiltered Bluetooth results since the screen came on - restarting the scan")
                restartBleSafely("screen-on")
            }
        }
        wasInteractive = interactive
        val wifiOn = runCatching {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val scanAlways = wm.isScanAlwaysAvailable
            scanAlways || wm.isWifiEnabled
        }.getOrDefault(false)
        val wifiElapsedMs = now - maxOf(lastWifiResultAt, wifiStartedAt)
        val wifiEffectiveSilenceMs = maxOf(wifiSilenceMs, 4 * Prefs.scanIntervalMs(this))
        if (wifiOn && wifiWanted() &&
            wifiElapsedMs > wifiEffectiveSilenceMs &&
            !shouldBackOffWifiWatchdog(
                travelMode = travelModeTracker.currentMode(),
                screenInteractive = interactive,
                wifiLastStatus = wifiEngine.lastStatusMessage,
                elapsedSinceResultMs = wifiElapsedMs,
                effectiveSilenceMs = wifiEffectiveSilenceMs
            )
        ) {
            Log.w(TAG, "Watchdog: no WiFi results - restarting the WiFi scan")
            org.tucsoncommunity.kokoho.util.HwLogs.phone.log("Watchdog: no WiFi results - restarting the WiFi scan")
            if (wifiWatchdogRestartAt != null) wifiSilenceMs = (wifiSilenceMs * 2).coerceAtMost(MAX_SILENCE_MS)
            wifiWatchdogRestartAt = now
            android.os.Handler(Looper.getMainLooper()).post { wifiEngine.stop(); startWifiPolling() }
        }
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.checkGpsFreshness(
            nowMs = now,
            staleAfterMs = maxOf(gpsStaleMs * 3L, 30_000L),
            scanningActive = isRunning
        )
    }

    /**
     * A strong two-way radio transmission on a normally quiet public-safety channel, from
     * an RTL-SDR ([org.tucsoncommunity.kokoho.sdr.RadioWatch]): logged, and an alert when it clears
     * the alert threshold. Only signal strength is known - nothing that was said.
     */
    private fun onRadio(e: org.tucsoncommunity.kokoho.sdr.RadioWatch.Event, via: String? = null, quiet: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val enabledAgencies = org.tucsoncommunity.kokoho.posture.KokohoSignatures.getEnabledAgencies(this)
        val nacHex = e.p25Nac?.let { "%03X".format(java.util.Locale.US, it) }
        val p25Verified = e.p25Nac != null
        val isUnverifiedVamcSplatter = kotlin.math.abs(e.freqHz - 171_250_000L) <= 6_250L && !p25Verified
        val catalogAny = org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency(
            e.freqHz,
            nacHex = nacHex,
            includeRepeaters = true
        )
        if (catalogAny != null && catalogAny.agencyEnum in enabledAgencies && catalogAny.role.equals("REPEATER", ignoreCase = true)) {
            org.tucsoncommunity.kokoho.sdr.RadioLog.recordRepeaterBurst(now)
        }
        // Solidly exclude unknown commercial/municipal VHF/UHF, 171.250 MHz VAMC splatter, and repeater downlinks
        val kokohoFreq = if (isUnverifiedVamcSplatter) {
            null
        } else {
            org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency(e.freqHz, nacHex = nacHex, snrDb = e.snrDb)
                ?: org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchPublicSafetyMobileUplink(
                    e.freqHz, e.snrDb, enabledAgencies = enabledAgencies
                )
                ?: org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchCloseRangeFederalBand(
                    e.freqHz, e.snrDb, enabledAgencies = enabledAgencies
                )
        }
        val curLocForRf = lastLocation ?: lastFix
        val isSoloUnverified700Or800Uplink = e.freqHz in 799_000_000L..816_000_000L &&
            !p25Verified &&
            !org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.hasActiveNonRfVehicleOrAgent(
                this,
                now,
                curLocForRf?.latitude,
                curLocForRf?.longitude
            )
        if (via == null) {
            val curLoc = lastLocation ?: lastFix
            org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordRawRadioPeak(
                context = this,
                freqHz = e.freqHz,
                snrDb = e.snrDb,
                confidence = e.confidence,
                bandLabel = e.band.label,
                isRepeat = e.repeat,
                isTdma = e.tdma,
                matchedAgency = (kokohoFreq ?: catalogAny)?.agency,
                matchedAlpha = (kokohoFreq ?: catalogAny)?.alpha,
                location = curLoc,
                nowMs = now
            )
            val rfTier = org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifySignalTier(
                context = this,
                macOrFacet = "rf:chan:${e.freqHz}:ANY",
                freqHz = e.freqHz,
                snrDb = e.snrDb
            )
            org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.record(
                context = this,
                facetKey = if (kokohoFreq != null) "rf:chan:${e.freqHz}:${kokohoFreq.nac ?: "ANY"}" else "rf:inv:${e.freqHz}:${e.band.label}",
                tier = rfTier,
                modality = "SDR_RF",
                signalDb = e.snrDb.toDouble(),
                label = (kokohoFreq ?: catalogAny)?.alpha ?: e.band.label,
                lat = curLoc?.latitude,
                lon = curLoc?.longitude,
                timestampMs = now,
                freqMhz = (e.freqHz / 1_000_000L).toInt().takeIf { it > 0 }
            )
            org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.updateSensorPosture(
                rtlSdrActive = true,
                gpsAccuracyM = curLoc?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble(),
                nowMs = now
            )
            if (rfTier != org.tucsoncommunity.kokoho.posture.KokohoSignatures.WatchlistTier.AMBIENT) {
                if (!e.repeat) {
                    triggerPassByWifiCue("SDR_RF_CUE", now)
                }
            }
        }
        if (kokohoFreq == null) return
        val resolvedAgency = kokohoFreq.agencyEnum
        if (!kokohoFreq.isAlertableDirectOrMobile) return
        if (resolvedAgency !in enabledAgencies) return

        val name = "${kokohoFreq.alpha} (${kokohoFreq.description})"
        val threshold = Prefs.alertThreshold(this, Category.RADIO)
        val radioGeo = if (via != null) null else (lastLocation ?: lastFix)?.takeIf { usableForPlacing(it) }?.let { placeAt(now, it) }
        val trend = org.tucsoncommunity.kokoho.sdr.RadioLog.observe(e, name, Prefs.radioTrendDb(this), now, radioGeo?.lat, radioGeo?.lon)
        if (isSoloUnverified700Or800Uplink) {
            return
        }

        val isMatchedLocalUplinkOrP25 = p25Verified ||
            kokohoFreq.role.equals("UPLINK", ignoreCase = true) ||
            kokohoFreq.role.equals("INPUT", ignoreCase = true)
        val isHighConfFlagged = e.confidence >= threshold && e.snrDb >= 30
        val isUrgent = shouldTriggerUrgentRadioPostureEval(
            isLocalUplinkOrP25Voice = isMatchedLocalUplinkOrP25,
            isHighConfidenceFlagged = isHighConfFlagged,
            isRepeat = e.repeat
        )
        if (e.repeat) {
            if (via == null) {
                org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = false)
            }
            return
        }
        val near = when { e.snrDb >= 40 -> "very close"; e.snrDb >= 30 -> "close" else -> "nearby" }
        val detail = "${resolvedAgency.friendlyLabel}: ${kokohoFreq.alpha} (${kokohoFreq.description}) on ${e.mhz} MHz, ${e.snrDb} dB SNR ($near)."
        val label = "${resolvedAgency.friendlyLabel}: ${kokohoFreq.alpha}" + (via?.let { " · via $it" } ?: "")
        val hit = Hit(Category.RADIO, label, e.confidence, detail, "SDR direct/mobile tactical signature")
        val spoken = if (Prefs.radioSpeakFreq(this)) "Radio ${spokenMhz(e.freqHz)}, $name" else "${resolvedAgency.friendlyLabel} radio nearby"
        radioDetection(hit, "RADIO " + e.mhz + " MHz", e.snrDb, now, "radio:" + e.freqHz, spoken, false, via, urgent = isUrgent)
    }

    /**
     * Silent TPMS ingestion: never emits raw tire alerts or map rows. Feeds TpmsLog so KokohoPostureEngine
     * can exclude the observer's own wheels, corroborate colocated agent vehicles, and surface verified
     * agent vehicles when they later pass radio-silent.
     */
    private fun onTpmsReading(reading: org.tucsoncommunity.kokoho.sdr.Tpms.Reading, snrDb: Double) {
        if (!Prefs.categoryEnabled(this, Category.RADIO) && !reading.protocol.equals("BLE", ignoreCase = true)) return
        val now = System.currentTimeMillis()
        val geo = (lastLocation ?: lastFix)?.takeIf { usableForPlacing(it) }?.let { placeAt(now, it) }
        val activeGround = org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.hasActiveGroundOrVehicleDetection(this, now)
        org.tucsoncommunity.kokoho.posture.KokohoSignatures.observeTpmsAmbient(
            context = this,
            rawFacetKey = reading.canonicalFacetKey,
            lat = geo?.lat,
            lon = geo?.lon,
            hasNearbyAgent = activeGround,
            nowMs = now
        )
        if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isOwnVehicleTpms(this, reading.canonicalFacetKey)) return
        org.tucsoncommunity.kokoho.sdr.SdrRadio.recordNonOwnTpmsWheel(reading.canonicalFacetKey, now)
        if (!org.tucsoncommunity.kokoho.posture.KinematicPrivacyGate.shouldCollectNonOwnTpms(activeGround, now)) return

        org.tucsoncommunity.kokoho.sdr.TpmsLog.observe(reading, snrDb, now, geo?.lat, geo?.lon)
        org.tucsoncommunity.kokoho.posture.CoMovingTpmsTracker.recordTpmsSample(
            context = this,
            rawTpmsFacetKey = reading.canonicalFacetKey,
            timestampMs = now,
            rssiDb = snrDb
        )
        val tier = org.tucsoncommunity.kokoho.posture.KokohoSignatures.classifySignalTier(this, reading.canonicalFacetKey)
        org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer.record(
            context = this,
            facetKey = reading.canonicalFacetKey,
            tier = tier,
            modality = if (reading.protocol.equals("BLE", ignoreCase = true)) "BLE_TPMS" else "SDR_TPMS",
            signalDb = snrDb,
            label = "${reading.protocol} ${reading.id}",
            lat = geo?.lat,
            lon = geo?.lon,
            timestampMs = now
        )
        triggerPassByWifiCue("TPMS_PASS_BY_CUE", now)
        val verified = org.tucsoncommunity.kokoho.posture.KokohoSignatures.lookupVerifiedAgentTpms(this, reading.canonicalFacetKey)
        if (verified != null) {
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
        } else if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSharingActive(this)) {
            maybeEvaluatePostureForSharing(now)
        }
    }

    @Volatile private var lastPostureShareEvalAt = 0L
    @Volatile private var lastImmediatePostureEvalAt = 0L

    private fun requestImmediatePostureEvaluation(
        now: Long = System.currentTimeMillis(),
        isNewTierAEmitter: Boolean = false
    ) {
        val wallNow = System.currentTimeMillis()
        if (!shouldTriggerImmediatePostureEval(wallNow, lastImmediatePostureEvalAt, isNewTierAEmitter)) return
        lastImmediatePostureEvalAt = wallNow
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
    }

    private fun maybeEvaluatePostureForSharing(
        now: Long = System.currentTimeMillis(),
        isFlaggedOrTierA: Boolean = false
    ) {
        val wallNow = System.currentTimeMillis()
        val hasActiveThreats = !org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
            .peekLatestSnapshot()?.activeThreats.isNullOrEmpty()
        val floorMs = computePostureShareEvalFloorMs(
            travelMode = travelModeTracker.currentMode(),
            hasActiveThreats = hasActiveThreats,
            isFlaggedOrTierA = isFlaggedOrTierA
        )
        if (lastPostureShareEvalAt > 0L && wallNow >= lastPostureShareEvalAt && (wallNow - lastPostureShareEvalAt) < floorMs) return
        lastPostureShareEvalAt = wallNow
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = false)
    }

    /** Logs a radio [hit] into detection history and delegates alerting strictly to single-brain [KokohoPostureEngine]. */
    private fun radioDetection(
        hit: Hit,
        mac: String,
        rssi: Int,
        now: Long,
        @Suppress("UNUSED_PARAMETER") key: String,
        @Suppress("UNUSED_PARAMETER") spoken: String,
        @Suppress("UNUSED_PARAMETER") alert: Boolean,
        via: String? = null,
        @Suppress("UNUSED_PARAMETER") talkgroup: Boolean = false,
        urgent: Boolean = false
    ) {
        val loc = lastLocation ?: lastFix
        if (via == null || Prefs.saveLinked(this))
            logDetection(mac, "SDR", hit, now, loc?.latitude, loc?.longitude, rssi = rssi, heardBy = via?.let { "via $it" })
        if (via == null) {
            if (urgent) {
                requestImmediatePostureEvaluation(now)
            } else {
                org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = false)
            }
        }
    }

    /** A call started on a P25 talkgroup: reported when it is one you watch (Settings > RTL-SDR radio). */
    private fun onP25Call(tg: Int) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        checkP25Unusual()
        val name = org.tucsoncommunity.kokoho.sdr.P25Log.watched(Prefs.p25Talkgroups(this))[tg] ?: return
        val row = org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Log.rows().firstOrNull { it.tg == tg }
        val called = name.ifEmpty { "talkgroup $tg" }
        val detail = "A call started on P25 talkgroup $tg${if (name.isNotEmpty()) " ($name)" else ""}, one you watch. " +
            (row?.lastSource?.let { "Radio $it keyed up. " } ?: "") +
            (if (row?.emergency == true) "Marked as an emergency call. " else "") +
            (if (row?.encrypted == true) "Encrypted. " else "") +
            "Heard on the site's control channel: the radios may be anywhere the site covers, not necessarily near you."
        val hit = Hit(Category.RADIO, "Talkgroup active: $called", P25_CONFIDENCE, detail, "P25 control channel (signalling only, no voice)")
        val meetsAlert = P25_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO)
        radioDetection(hit, "P25 TG $tg", 0, System.currentTimeMillis(), "p25:$tg", "Talkgroup $called active",
            meetsAlert, talkgroup = true, urgent = meetsAlert)
    }

    /** A call's radio heard strongly on the site's input: it is keying up close to you. */
    private fun onP25Input(call: org.tucsoncommunity.kokoho.sdr.P25History.Call, hz: Long, snr: Int) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        // The devices around right now (not your whitelisted ones): one that's here each time this radio is may ride with it.
        call.source?.let { radio ->
            org.tucsoncommunity.kokoho.sdr.P25Link.heard(radio, DeviceRegistry.snapshot(now)
                .filter { org.tucsoncommunity.kokoho.ui.LiveWindow.inRange(it, now) && !WhitelistCache.contains(it.mac) }.map { it.mac }, now)
        }
        val min = Prefs.radioMinSnr(this)
        val confidence = p25InputConfidence(snr, min)
        val name = call.tg?.let { org.tucsoncommunity.kokoho.sdr.P25Log.watched(Prefs.p25Talkgroups(this))[it]?.ifEmpty { null } }
        val called = name ?: call.tg?.let { "talkgroup $it" } ?: "a private call"
        val near = when { snr >= 40 -> "very close"; snr >= 30 -> "close"; else -> "nearby" }
        val mhz = "%.4f".format(java.util.Locale.US, hz / 1e6)
        val detail = "Radio ${call.source} keyed up on $called and was heard on the site's input ($mhz MHz), $snr dB above the " +
            "noise - $near. On the input only radios transmit, so this one is near you, not just somewhere the site covers." +
            (if (call.emergency) " Marked as an emergency call." else "") + (if (call.encrypted) " Encrypted." else "")
        val hit = Hit(Category.RADIO, "P25 radio keyed up $near: $called", confidence, detail,
            "P25 control channel grant + SDR signal strength on the input (no voice)")
        radioDetection(hit, "P25 radio ${call.source}", snr, now, "p25in:${call.tg ?: call.target}",
            "Radio keyed up $near, $called", confidence >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true, urgent = true)
    }

    /** A P25 radio heard directly on the control channel's uplink (switching on, affiliating, status, emergency). */
    private fun onP25Nearby(msg: org.tucsoncommunity.kokoho.sdr.P25Tsbk.Inbound, snr: Int, tg: Int?) {
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val now = System.currentTimeMillis()
        org.tucsoncommunity.kokoho.sdr.P25Link.heard(
            msg.radio,
            DeviceRegistry.snapshot(now)
                .filter { org.tucsoncommunity.kokoho.ui.LiveWindow.inRange(it, now) && !WhitelistCache.contains(it.mac) }
                .map { it.mac },
            now
        )
        if (tg != null && org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupTalkgroup(tg)?.agencyCode == "IGNORE") return
        val min = Prefs.radioMinSnr(this)
        val confidence = p25InputConfidence(snr, min)
        val tgSig = tg?.let { org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchTalkgroup(it) }
        val called = tgSig?.label ?: tg?.let { "talkgroup $it" } ?: "RID ${msg.radio}"
        val near = when { snr >= 40 -> "very close"; snr >= 30 -> "close"; else -> "nearby" }
        val detail = "P25 radio ${msg.radio} sent ${msg.kind} on the site's uplink ($snr dB SNR - $near)" +
            (tg?.let { " while affiliated to $called" }.orEmpty()) + "."
        val hit = Hit(Category.RADIO, "P25 radio $near: $called", confidence, detail, "P25 control-channel uplink")
        if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSharingActive(this)) {
            maybeEvaluatePostureForSharing(now)
        }
        radioDetection(hit, "P25 radio ${msg.radio}", snr, now, "p25up:${msg.radio}",
            "P25 radio $near", confidence >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true, urgent = true)
    }

    /** Actual hardware GPS coordinates broadcast by a P25 radio via Motorola LRRP PDU! */
    private fun onP25Position(pos: org.tucsoncommunity.kokoho.sdr.P25Tsbk.Position, hz: Long?, nac: Int?) {
        val now = System.currentTimeMillis()
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.ingestP25RadioGps(this, pos, hz, nac, now)
        if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isSharingActive(this)) {
            lastPostureShareEvalAt = 0L // evaluate immediately for an exact radio GPS fix
            maybeEvaluatePostureForSharing(now)
        } else {
            org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.requestEvaluationAsync(this, urgent = true)
        }
        if (!Prefs.categoryEnabled(this, Category.RADIO)) return
        val tg = org.tucsoncommunity.kokoho.sdr.SdrRadio.p25Log.talkgroupOf(pos.radio)
        if (tg != null && org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupTalkgroup(tg)?.agencyCode == "IGNORE") return
        val tgSig = tg?.let { org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchTalkgroup(it) }
        val freqSig = hz?.let { org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency(it, includeRepeaters = true) }
        val agencyLabel = tgSig?.agencyEnum?.friendlyLabel ?: freqSig?.agencyEnum?.friendlyLabel ?: "P25 Radio"
        val mhzStr = hz?.let { String.format(java.util.Locale.US, " on %.4f MHz", it / 1e6) }.orEmpty()
        val radStr = pos.radiusM?.let { " (±${it.toInt()} m)" }.orEmpty()
        val hit = Hit(
            Category.RADIO,
            "$agencyLabel LRRP GPS: RID ${pos.radio}",
            90,
            "P25 radio ${pos.radio} broadcast LRRP GPS coordinates %.5f, %.5f%s%s.".format(
                java.util.Locale.US, pos.lat, pos.lon, radStr, mhzStr
            ),
            "P25 Phase 1 LRRP data packet"
        )
        logDetection("P25 GPS ${pos.radio}", "SDR", hit, now, pos.lat, pos.lon, rssi = 45)
    }

    private var p25UnusualAt = 0L
    private val p25UnusualAlerted = HashMap<Int, Long>()

    /** Every few minutes while calls come in: talkgroups much busier than usual for the hour (Settings › RTL-SDR radio). */
    private fun checkP25Unusual() {
        val now = System.currentTimeMillis()
        if (!Prefs.p25Unusual(this) || Prefs.p25LogDays(this) == 0 || now - p25UnusualAt < P25_UNUSUAL_CHECK_MS) return
        p25UnusualAt = now
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val found = org.tucsoncommunity.kokoho.sdr.P25History.unusual(org.tucsoncommunity.kokoho.sdr.P25History.read(this@ScanForegroundService), now)
            if (found.isNotEmpty()) pipeline.post { found.forEach { onP25Unusual(it, now) } }
        }
    }

    private fun onP25Unusual(u: org.tucsoncommunity.kokoho.sdr.P25History.Unusual, now: Long) {
        if (now - (p25UnusualAlerted[u.tg] ?: 0L) < P25_UNUSUAL_AGAIN_MS) return
        p25UnusualAlerted[u.tg] = now
        val name = org.tucsoncommunity.kokoho.sdr.P25Log.watched(Prefs.p25Talkgroups(this))[u.tg]?.ifEmpty { null }
        val called = name ?: "talkgroup ${u.tg}"
        val detail = "P25 talkgroup ${u.tg}${name?.let { " ($it)" }.orEmpty()}: ${u.recent} calls in the last hour" +
            (if (u.new) ", never heard before in ${u.days} days of log. "
            else String.format(java.util.Locale.US, ", against %.1f on average at this hour over the last %d days. ", u.usual, u.days)) +
            "Busier than usual can mean an incident, an event or a planned operation. Heard on the site's control channel: " +
            "the radios may be anywhere the site covers."
        val hit = Hit(Category.RADIO, "Unusual activity: $called", P25_UNUSUAL_CONFIDENCE, detail, "P25 call log (signalling only, no voice)")
        radioDetection(hit, "P25 TG ${u.tg}", 0, now, "p25u:${u.tg}", "Unusual activity on $called",
            P25_UNUSUAL_CONFIDENCE >= Prefs.alertThreshold(this, Category.RADIO), talkgroup = true, urgent = false)
    }

    /** "154.43" for 154.430 MHz: three decimals, trailing zeros dropped, read well by the voice. */
    private fun spokenMhz(hz: Long): String =
        "%.3f".format(java.util.Locale.US, hz / 1e6).trimEnd('0').trimEnd('.')

    /** Police aircraft (ADS-B) feed: alerts route strictly through KokohoPostureEngine -> KokohoAlertDriver. */
    private val onlineWatchLazy = lazy {
        org.tucsoncommunity.kokoho.online.OnlineWatch(this, serviceScope, { lastLocation ?: lastFix },
            onCallout = { _ -> /* Disabled */ }) { alert ->
            pipeline.post { onOnlineHit(alert) }
        }
    }
    private val onlineWatch by onlineWatchLazy

    private fun onlineActive() = Prefs.categoryEnabled(this, Category.AIRCRAFT)

    private fun onOnlineHit(alert: org.tucsoncommunity.kokoho.online.OnlineWatch.Alert) {
        val hit = alert.hit
        if (!Prefs.categoryEnabled(this, hit.category)) return
        // Aircraft alerts and evaluation route strictly through KokohoPostureEngine -> KokohoAlertDriver.
        requestImmediatePostureEvaluation(System.currentTimeMillis())
    }

    private var gnssWatching = false
    private val gnssListener: (org.tucsoncommunity.kokoho.detect.GnssAnalyzer.Anomaly) -> Unit = { a -> pipeline.post { onGnssAnomaly(a) } }

    /**
     * GPS / Galileo / GLONASS / BeiDou jamming and spoofing signs ([GnssWatch]): heard
     * whenever GPS is on; it doesn't turn GPS on itself.
     */
    private fun startGnssChecks() {
        val want = ownOn() && Prefs.categoryEnabled(this, Category.GNSS) && hasFineLocation()
        if (want && !gnssWatching) { GnssWatch.start(this, gnssListener); gnssWatching = true }
        else if (!want && gnssWatching) { GnssWatch.stop(this, gnssListener); gnssWatching = false }
    }

    private fun onGnssAnomaly(@Suppress("UNUSED_PARAMETER") a: org.tucsoncommunity.kokoho.detect.GnssAnalyzer.Anomaly) {
        // Legacy GNSS heuristic sidecar alerts disabled; KokohoAlertDriver is the sole alert dispatcher.
    }

    /** A WiFi deauthentication flood heard by the USB WiFi adapter (Hacking tools category). */
    private fun onDeauth(a: org.tucsoncommunity.kokoho.usb.DeauthWatch.Attack) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        val ssid = DeviceRegistry.get(a.bssid)?.name
        val net = ssid?.let { "\"$it\"" } ?: "network ${a.bssid}"
        val channel = if (a.channel >= 5955) "6 GHz channel ${(a.channel - 5950) / 5}" else "channel ${a.channel}" // 6 GHz comes in MHz
        val detail = "${a.frames} deauthentication / disassociation frames in ${a.windowS} s for $net ($channel)" +
            (if (a.broadcast) ", sent to every device on it" else "") + ". Something is knocking devices off this WiFi: a jammer " +
            "or a hacking tool (ESP32 / ESP8266 deauther, Flipper Zero WiFi board, WiFi Pineapple). A normal network sends a " +
            "handful, never a stream. Heard by the USB WiFi adapter; nothing is sent."
        val hit = Hit(Category.HACKER, "WiFi deauth attack on $net", if (a.broadcast) 80 else 70, detail,
            "802.11 management frames (USB WiFi adapter, receive-only)")
        reportAttack(a.bssid, "WIFI", hit, ssid, "deauth:" + a.bssid, "WiFi attack nearby", now, "USB WiFi")
    }

    /** One transmitter answering under many network names (USB WiFi adapter): a Karma / PineAP fake access point. */
    private fun onKarma(a: org.tucsoncommunity.kokoho.usb.KarmaWatch.Attack) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        val shown = a.names.take(6).joinToString { "\"$it\"" } + if (a.names.size > 6) "..." else ""
        val channel = if (a.channel >= 5955) "6 GHz channel ${(a.channel - 5950) / 5}" else "channel ${a.channel}"
        val detail = "One access point (${a.transmitter}, $channel) answered under ${a.names.size} different network names " +
            "in ${a.windowS} s: $shown. A real access point answers under its own name only. This is how a WiFi Pineapple " +
            "or ESP32 Karma attack makes phones join it, posing as networks they know - don't join open networks here. " +
            "Heard by the USB WiFi adapter; nothing is sent."
        val hit = Hit(Category.HACKER, "Fake WiFi access point (Karma / PineAP)", 80, detail,
            "802.11 beacons and probe responses (USB WiFi adapter, receive-only); SignalSweep research (GPL-3.0; facts only)")
        reportAttack(a.transmitter, "WIFI", hit, a.names.firstOrNull(), "karma:" + a.transmitter, "WiFi attack nearby", now, "USB WiFi")
    }

    /** A flood of fake trackers on throwaway addresses (HackerWatch.tagFlood). */
    private fun onTagFlood(f: org.tucsoncommunity.kokoho.detect.HackerWatch.TagFlood) {
        if (!Prefs.categoryEnabled(this, Category.HACKER)) return
        val now = System.currentTimeMillis()
        val detail = "${f.addresses} of the ${f.heard} ${f.network} trackers heard in ${f.windowS / 60} min were each heard once or twice " +
            "on an address they never used again - real tags keep theirs. Their signal strengths differ by about ${f.spreadDb} dB" +
            (if (f.spreadDb <= 4) " (alike: likely one transmitter)" else "") + "." +
            (if (f.invalidKeys > 0) " ${f.invalidKeys} sent a key no real tag can have." else "") +
            " A Flipper Zero or ESP32 tracker-spam attack makes phones show \"tracker found\" warnings that aren't real; " +
            "in a crowd, many real tags come and go too, which lowers the confidence. Real trackers are still reported as usual."
        val hit = Hit(Category.HACKER, "Fake tracker flood (${f.network})", f.score, detail,
            "Bluetooth adverts, receive-only; SignalSweep research (GPL-3.0; facts only)")
        reportAttack(f.sample, "BLE", hit, null, "tagflood:" + f.network, "Fake trackers nearby", now,
            org.tucsoncommunity.kokoho.usb.HeardBy.tag(f.sample, Advert.Source.BLE))
    }

    private fun reportAttack(
        @Suppress("UNUSED_PARAMETER") mac: String,
        @Suppress("UNUSED_PARAMETER") source: String,
        @Suppress("UNUSED_PARAMETER") hit: Hit,
        @Suppress("UNUSED_PARAMETER") name: String?,
        @Suppress("UNUSED_PARAMETER") key: String,
        @Suppress("UNUSED_PARAMETER") spoken: String,
        @Suppress("UNUSED_PARAMETER") now: Long,
        @Suppress("UNUSED_PARAMETER") heardBy: String
    ) {
        // Legacy attack sidecar alerts disabled; KokohoAlertDriver is the sole alert dispatcher.
    }

    /**
     * Single-brain Monitor audio parity: raw DeviceRegistry radar-beep ticks are disabled so
     * zero phantom ticks fire without a surfaced Monitor entity or escalation.
     */
    private fun startRadarBeep() {
        radarJob?.cancel()
        radarJob = null
    }

    private fun updateLocationOnMain() {
        android.os.Handler(Looper.getMainLooper()).post { updateLocationUpdates() }
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        isRunning = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(NotificationHelper.SERVICE_NOTIFICATION_ID)
        }
        org.tucsoncommunity.kokoho.ui.LiveRead.reset()
        org.tucsoncommunity.kokoho.usb.DeauthWatch.onAttack = null
        org.tucsoncommunity.kokoho.usb.DeauthWatch.clear()
        org.tucsoncommunity.kokoho.usb.KarmaWatch.onAttack = null
        org.tucsoncommunity.kokoho.usb.KarmaWatch.clear()
        org.tucsoncommunity.kokoho.usb.PcapRecorder.stop()
        locatingHandler.removeCallbacks(locatingCheck)
        locatingHandler.removeCallbacks(blePolicyRetryRunnable)
        locatingHandler.removeCallbacks(bleDelayedStartRunnable)
        synchronized(bleRestartWindowMs) { bleRestartWindowMs.clear() }
        org.tucsoncommunity.kokoho.usb.UsbWifi.stop(this)
        org.tucsoncommunity.kokoho.usb.UsbBluetooth.stop(this)
        org.tucsoncommunity.kokoho.sdr.SdrRadio.stop(this)
        org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onAllStopped()
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onScanningStopped()
        // Its hooks point into this service: cleared, so a stopped scan isn't kept in memory by them.
        org.tucsoncommunity.kokoho.sdr.SdrRadio.onAircraft = null
        org.tucsoncommunity.kokoho.sdr.SdrRadio.location = null
        if (gnssWatching) { GnssWatch.stop(this, gnssListener); gnssWatching = false }
        if (onlineWatchLazy.isInitialized()) onlineWatch.stop() // not built just to be stopped
        // External hardware is gone with the scan: its "heard by" marks go too.
        org.tucsoncommunity.kokoho.usb.HeardBy.usb.clear()
        org.tucsoncommunity.kokoho.usb.HeardBy.usbBt.clear()
        org.tucsoncommunity.kokoho.usb.ProbeIntel.clear()
        org.tucsoncommunity.kokoho.data.ProbeLog.flush(this)
        org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.flush(this)
        nanRemoteId?.stop()
        if (audioDevicesWatched) {
            (getSystemService(AUDIO_SERVICE) as android.media.AudioManager).unregisterAudioDeviceCallback(audioDevices)
            audioDevicesWatched = false
        }
        bleEngine.stop()
        wifiEngine.stop()
        if (btStateReceiverRegistered) {
            try { unregisterReceiver(btStateReceiver) } catch (_: Exception) {}
            btStateReceiverRegistered = false
        }
        if (screenStateReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Exception) {}
            screenStateReceiverRegistered = false
        }
        if (batteryReceiverRegistered) {
            try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
            batteryReceiverRegistered = false
        }
        if (locationListening) stopLocationUpdates(getSystemService(LOCATION_SERVICE) as LocationManager)
        AlertPlayer.shutdown(this)
        lastNotificationText = null
        stationaryTracker.reset()
        travelModeTracker.reset()
        locationIntervalMs = 0L
        serviceScope.cancel()
        pipelineThread.quitSafely()
        wakeLock?.let { if (it.isHeld) it.release() }
        lastFix = null // only true while scanning: kept, it would pass for your position hours later
        isRunning = false
        lastUrgentEvalByMac.clear()
        runCatching { org.tucsoncommunity.kokoho.posture.KokohoHubClient.cancelPeriodicCheckin(this) }
        org.tucsoncommunity.kokoho.ui.MapGps.onScanServiceStateChanged()
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.detachFromService(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
