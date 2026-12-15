package org.tucsoncommunity.kokoho.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Passive WiFi access-point scanner. NOTE: android.net.wifi.WifiManager
 * scan results only surface access points / hotspots being broadcast -
 * a laptop or MDT acting purely as a WiFi *client* (not broadcasting its
 * own AP/hotspot) will not appear here. This is a real limitation: most
 * in-vehicle laptops (e.g. Panasonic Toughbooks) connect out via cellular
 * and don't broadcast a discoverable AP, so this engine mainly helps for
 * equipment that runs its own WiFi hotspot (some body-cam docking
 * stations, mobile routers, etc).
 */
class WifiScanEngine(
    private val context: Context,
    private val callbackHandler: android.os.Handler? = null,
    private val onResults: (List<ScanResult>) -> Unit
) {
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var registered = false
    /** The newest result handed on (its ScanResult.timestamp). */
    private var newestUs = 0L
    /** Scan requests Android refused in a row (its limit of about 4 per 2 minutes, or WiFi scanning off). */
    @Volatile var refused = 0
        private set
    /** Last formatted scan status string reported by [requestScan] (e.g. [STATUS_DEFERRED]). */
    @Volatile var lastStatusMessage: String = STATUS_SCANNING
        private set

    @androidx.annotation.VisibleForTesting
    internal var startScanHookForTest: (() -> Boolean)? = null

    @androidx.annotation.VisibleForTesting
    internal var osThrottleHookForTest: (() -> Boolean)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            // Even when OUR request was throttled (EXTRA_RESULTS_UPDATED = false) the
            // cached results may come from another app's fresh scan, so use them - but
            // only entries actually heard recently. The cache also holds access points
            // from minutes ago; replaying those as "seen now" would place them at your
            // current position and could fake a device following you.
            try {
                val nowUs = SystemClock.elapsedRealtime() * 1000
                // Every band, always: the WiFi bands setting is for external adapters only.
                // And only once each: a broadcast without a new scan carries the same results again.
                val allResults = wifiManager.scanResults
                val fresh = allResults.filter { nowUs - it.timestamp <= MAX_RESULT_AGE_US && it.timestamp > newestUs }
                if (fresh.isNotEmpty()) {
                    newestUs = fresh.maxOf { it.timestamp }
                    PassByWifiScanScheduler.onPassiveBroadcastIngested(fresh.size)
                    org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onWifiResultsReceived(fresh.size)
                    org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger.recordRawWifiScanBatch(
                        context = context,
                        totalResults = allResults.size,
                        freshResults = fresh.size,
                        speedMps = ScanForegroundService.lastFix?.takeIf { it.hasSpeed() }?.speed?.toDouble()
                    )
                    onResults(fresh)
                }
            } catch (e: SecurityException) {
                // Missing location permission - caller should have requested it already.
            }
        }
    }

    companion object {
        /** Cached scan results older than this are ignored (ScanResult.timestamp is us since boot). */
        const val MAX_RESULT_AGE_US = 30_000_000L

        internal const val STATUS_SCANNING = "WiFi: scanning"
        internal const val STATUS_OS_THROTTLED = "WiFi: Android Wi-Fi scan throttling is enabled (4 scans / 2 min limit)"
        internal const val STATUS_DEFERRED = "WiFi: scan deferred by Android (radio busy or idle)"

        internal fun formatScanStatus(refused: Int, osThrottleEnabled: Boolean): String = when {
            refused >= 3 && osThrottleEnabled -> STATUS_OS_THROTTLED
            refused >= 3 -> STATUS_DEFERRED
            else -> STATUS_SCANNING
        }
    }

    /**
     * Queries whether Android's OS Wi-Fi scan throttling (Developer Options toggle) is enabled.
     * On API 30+ queries [WifiManager.isScanThrottleEnabled]; returns true on older APIs.
     */
    fun isOsScanThrottleEnabled(): Boolean {
        osThrottleHookForTest?.let { return it() }
        return if (Build.VERSION.SDK_INT >= 30) {
            runCatching { wifiManager.isScanThrottleEnabled }.getOrDefault(true)
        } else {
            true
        }
    }

    fun start() {
        if (registered) return
        newestUs = 0L; refused = 0; lastStatusMessage = STATUS_SCANNING
        val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        // Protected system broadcasts still reach NOT_EXPORTED receivers; run off UI thread when callbackHandler is supplied.
        ContextCompat.registerReceiver(context, receiver, filter, null, callbackHandler, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
    }

    fun stop() {
        if (!registered) return
        try {
            context.unregisterReceiver(receiver)
        } catch (e: Exception) {
            // already unregistered
        }
        registered = false
    }

    /**
     * Android throttles startScan() to a handful of calls per app per ~2 minutes
     * outside a small allowance (varies by OEM/API level). A foreground service
     * with a visible notification improves - but doesn't eliminate - this.
     */
    fun requestScan(): Boolean {
        return try {
            @Suppress("DEPRECATION") // no replacement API; still the only way to request a scan
            val started = startScanHookForTest?.invoke() ?: wifiManager.startScan()
            if (started) refused = 0 else refused++
            val osThrottleEnabled = isOsScanThrottleEnabled()
            PassByWifiScanScheduler.onScanRequestResult(started = started, consecutiveRefusals = refused)
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onWifiScanRequestResult(
                started = started,
                consecutiveRefusals = refused,
                osThrottleEnabled = osThrottleEnabled
            )
            val statusMessage = formatScanStatus(refused, osThrottleEnabled)
            lastStatusMessage = statusMessage
            org.tucsoncommunity.kokoho.util.HwLogs.phone.logStatus("WiFi", statusMessage)
            started
        } catch (e: Exception) {
            refused++
            val osThrottleEnabled = isOsScanThrottleEnabled()
            lastStatusMessage = formatScanStatus(refused, osThrottleEnabled)
            PassByWifiScanScheduler.onScanRequestResult(started = false, consecutiveRefusals = refused)
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onWifiScanRequestResult(
                started = false,
                consecutiveRefusals = refused,
                osThrottleEnabled = osThrottleEnabled
            )
            // Throttled or disabled - safe to ignore, next cycle will retry.
            false
        }
    }
}
