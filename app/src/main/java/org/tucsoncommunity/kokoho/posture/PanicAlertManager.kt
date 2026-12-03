package org.tucsoncommunity.kokoho.posture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.R
import java.security.SecureRandom
import java.util.UUID
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Coordinates Panic Alert triggering, 25ft GPS randomization, 150ft proximity gating,
 * live alert upgrades, 3-person All Clear consensus, originator False Alarm retraction,
 * and lockscreen/notification-bar Know Your Rights alerts.
 */
object PanicAlertManager {
    private const val KEY_ORIGINATED_ID = "originated_panic_id"
    private const val KEY_ORIGINATOR_TOKEN = "originator_token"
    private const val KEY_VOTER_ID = "panic_voter_id"
    private const val KEY_VOTED_IDS = "voted_all_clear_ids"
    private const val KEY_DISMISSED_FA_IDS = "dismissed_false_alarm_ids"
    private const val CHANNEL_ID = "kokoho_panic_alarm_v1"
    private const val NOTIF_ID = 44091

    const val PANIC_RADIUS_METERS = 45.72 // 150 feet
    const val RANDOMIZE_RADIUS_METERS = 7.62 // 25 feet

    private val rng = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class ActivePanicUiState(
        val panic: KokohoHubClient.RemotePanicAlert,
        val distanceMeters: Double,
        val isOriginator: Boolean,
        val hasVotedAllClear: Boolean,
        val isFalseAlarmNotice: Boolean
    )

    @Volatile
    private var localPendingPanic: KokohoHubClient.RemotePanicAlert? = null

    @Volatile
    private var lastNotifiedKey: String = ""

    fun getOrCreateVoterId(context: Context): String {
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
        val existing = prefs.getString(KEY_VOTER_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "dev-${UUID.randomUUID()}"
        prefs.edit { putString(KEY_VOTER_ID, created) }
        return created
    }

    fun isOriginatorOf(context: Context, panicId: String): Boolean {
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
        return prefs.getString(KEY_ORIGINATED_ID, null) == panicId
    }

    fun originatorToken(context: Context): String {
        return org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
            .getString(KEY_ORIGINATOR_TOKEN, "")
            .orEmpty()
    }

    fun hasVotedAllClear(context: Context, panicId: String): Boolean {
        val set = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
            .getStringSet(KEY_VOTED_IDS, emptySet())
            .orEmpty()
        return set.contains(panicId)
    }

    private fun markVotedAllClear(context: Context, panicId: String) {
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
        val next = prefs.getStringSet(KEY_VOTED_IDS, emptySet()).orEmpty().toMutableSet()
        next.add(panicId)
        prefs.edit { putStringSet(KEY_VOTED_IDS, next) }
    }

    fun isFalseAlarmDismissed(context: Context, panicId: String): Boolean {
        if (panicId.isBlank()) return false
        val set = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
            .getStringSet(KEY_DISMISSED_FA_IDS, emptySet())
            .orEmpty()
        return set.contains(panicId)
    }

    fun dismissFalseAlarm(context: Context, panicId: String) {
        if (panicId.isBlank()) return
        val prefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context)
        val next = prefs.getStringSet(KEY_DISMISSED_FA_IDS, emptySet()).orEmpty().toMutableSet()
        next.add(panicId)
        prefs.edit { putStringSet(KEY_DISMISSED_FA_IDS, next) }
        if (localPendingPanic?.panicId == panicId) {
            localPendingPanic = null
        }
    }

    /** Uniform random point within 25 ft (7.62 m) of the true coordinates. */
    fun randomizeWithin25Ft(lat: Double, lon: Double): Pair<Double, Double> {
        val r = RANDOMIZE_RADIUS_METERS * sqrt(rng.nextDouble())
        val theta = rng.nextDouble() * 2.0 * Math.PI
        val dLat = (r * cos(theta)) / 111_320.0
        val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.1)
        val dLon = (r * sin(theta)) / (111_320.0 * cosLat)
        return (lat + dLat) to (lon + dLon)
    }

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val out = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, out)
        return out[0].toDouble()
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun currentDeviceLatLon(context: Context): Pair<Double, Double>? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            ?: return null
        val providers = listOf(
            android.location.LocationManager.GPS_PROVIDER,
            android.location.LocationManager.NETWORK_PROVIDER,
            android.location.LocationManager.PASSIVE_PROVIDER
        )
        var best: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
            if (best == null || loc.time > best.time) best = loc
        }
        return best?.let { it.latitude to it.longitude }
    }

    fun triggerPanic(
        context: Context,
        lat: Double,
        lon: Double,
        hexId: String = "",
        onReady: ((KokohoHubClient.RemotePanicAlert) -> Unit)? = null
    ) {
        val (rLat, rLon) = randomizeWithin25Ft(lat, lon)
        val panicId = "panic-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
        val token = UUID.randomUUID().toString()
        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(context).edit {
            putString(KEY_ORIGINATED_ID, panicId)
            putString(KEY_ORIGINATOR_TOKEN, token)
        }
        val optimistic = KokohoHubClient.RemotePanicAlert(
            panicId = panicId,
            lat = rLat,
            lon = rLon,
            hexId = hexId,
            flags = listOf("panic", "unknown"),
            status = "ACTIVE",
            allClearCount = 0,
            allClearRequired = 3,
            createdAtMs = System.currentTimeMillis(),
            updatedAtMs = System.currentTimeMillis(),
            expiresAtMs = System.currentTimeMillis() + 3_600_000L
        )
        localPendingPanic = optimistic
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishPanicUpdate(optimistic, context)
        onReady?.invoke(optimistic)
        scope.launch {
            val saved = KokohoHubClient.triggerPanicAlert(
                context = context,
                panicId = panicId,
                lat = rLat,
                lon = rLon,
                hexId = hexId,
                flags = listOf("panic", "unknown"),
                originatorToken = token
            )
            if (saved != null) {
                localPendingPanic = saved
            }
        }
    }

    fun canAdjustPanic(context: Context, panicId: String): Boolean {
        return isOriginatorOf(context, panicId) || DeviceTrustManager.isEnrolled(context)
    }

    fun upgradePanic(
        context: Context,
        panicId: String,
        agency: String,
        entityType: String,
        summary: String,
        details: String
    ) {
        val tok = if (isOriginatorOf(context, panicId)) originatorToken(context) else ""
        scope.launch {
            val updated = KokohoHubClient.upgradePanicAlert(
                context, panicId, agency, entityType, summary, details, tok
            )
            if (updated != null && localPendingPanic?.panicId == panicId) {
                localPendingPanic = updated
            }
        }
    }

    fun sendAllClear(context: Context, panicId: String, onDone: ((KokohoHubClient.RemotePanicAlert?) -> Unit)? = null) {
        markVotedAllClear(context, panicId)
        val voterId = getOrCreateVoterId(context)
        scope.launch {
            val updated = KokohoHubClient.votePanicAllClear(context, panicId, voterId)
            if (updated != null && localPendingPanic?.panicId == panicId) {
                localPendingPanic = if (updated.status == "ACTIVE") updated else null
            }
            onDone?.invoke(updated)
        }
    }

    fun sendFalseAlarm(context: Context, panicId: String, onDone: ((KokohoHubClient.RemotePanicAlert?) -> Unit)? = null) {
        val token = originatorToken(context)
        scope.launch {
            val updated = KokohoHubClient.retractPanicFalseAlarm(context, panicId, token)
            if (localPendingPanic?.panicId == panicId) {
                localPendingPanic = updated
            }
            onDone?.invoke(updated)
        }
    }

    /**
     * Evaluates whether the device is within 150 ft of any active panic (or recent false-alarm retraction).
     * Also updates/clears the lockscreen KYR notification automatically.
     */
    fun evaluateProximity(context: Context, myLat: Double?, myLon: Double?): ActivePanicUiState? {
        val now = System.currentTimeMillis()
        val remote = KokohoHubClient.cachedActivePanics()
        val runtimePanics = org.tucsoncommunity.kokoho.runtime.KokohoRuntime.panicsFlow.value
        val combined = LinkedHashMap<String, KokohoHubClient.RemotePanicAlert>()
        localPendingPanic?.let { if (it.expiresAtMs > now) combined[it.panicId] = it }
        remote.forEach { if (it.expiresAtMs > now) combined[it.panicId] = it }
        runtimePanics.forEach { if (it.expiresAtMs > now) combined[it.panicId] = it }

        if (combined.isEmpty() || myLat == null || myLon == null || (myLat == 0.0 && myLon == 0.0)) {
            clearNotification(context)
            return null
        }

        var nearestActive: ActivePanicUiState? = null
        var nearestFalseAlarm: ActivePanicUiState? = null

        for (p in combined.values) {
            val dist = distanceMeters(myLat, myLon, p.lat, p.lon)
            if (dist > PANIC_RADIUS_METERS) continue
            val state = ActivePanicUiState(
                panic = p,
                distanceMeters = dist,
                isOriginator = isOriginatorOf(context, p.panicId),
                hasVotedAllClear = hasVotedAllClear(context, p.panicId),
                isFalseAlarmNotice = p.status.equals("FALSE_ALARM", ignoreCase = true)
            )
            if (p.status.equals("ACTIVE", ignoreCase = true)) {
                if (nearestActive == null || dist < nearestActive.distanceMeters) {
                    nearestActive = state
                }
            } else if (p.status.equals("FALSE_ALARM", ignoreCase = true)) {
                if (isFalseAlarmDismissed(context, p.panicId)) continue
                if (nearestFalseAlarm == null || p.updatedAtMs > nearestFalseAlarm.panic.updatedAtMs) {
                    nearestFalseAlarm = state
                }
            }
        }

        val chosen = nearestActive ?: nearestFalseAlarm
        if (chosen != null && !chosen.isFalseAlarmNotice) {
            postPanicNotification(context, chosen)
        } else {
            clearNotification(context)
        }
        return chosen
    }

    private fun postPanicNotification(context: Context, state: ActivePanicUiState) {
        val key = "${state.panic.panicId}|${state.panic.updatedAtMs}|${KokohoLocale.getLocaleCode(context)}"
        if (key == lastNotifiedKey) return
        lastNotifiedKey = key
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    KokohoLocale.t(context, "Panic Alarm & Rights", "Alarma de Panico y Derechos"),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val distStr = KokohoLocale.formatAway(context, state.distanceMeters)
            val title = KokohoLocale.t(
                context,
                "PANIC ALARM ($distStr)",
                "ALARMA DE PANICO ($distStr)"
            )
            val summary = state.panic.upgradedSummary.ifBlank {
                KokohoLocale.t(
                    context,
                    "Seek safety if applicable. Know Your Rights: Remain silent, ask for a lawyer, do not open your door without a judicial warrant.",
                    "Busca resguardo si aplica. Conoce tus derechos: guarda silencio, pide abogado, no abras sin orden judicial."
                )
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID, notif)
        } catch (_: Throwable) {
        }
    }

    fun clearNotification(context: Context) {
        if (lastNotifiedKey.isEmpty()) return
        lastNotifiedKey = ""
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID)
        } catch (_: Throwable) {
        }
    }
}
