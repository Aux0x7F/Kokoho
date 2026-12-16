package org.tucsoncommunity.kokoho.capture

import android.content.Context
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.usb.HeardBy
import java.util.EnumMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Automated single-source health posture supervisor for all sensing inputs:
 * Onboard BLE, Onboard Wi-Fi, USB Wi-Fi, USB SDR, and GPS / Location.
 *
 * Replaces manual RF utility screens with automatic stall detection, Android Wi-Fi
 * scan throttling detection, USB disconnect flushing + immediate Monitor re-evaluation,
 * and a live typed health snapshot surfaced in Settings -> System -> Sensor Health Summary.
 */
object SensorHealthSupervisor {

    enum class SensorKind(val labelEn: String, val labelEs: String) {
        ONBOARD_BLE("Onboard BLE", "BLE integrado"),
        ONBOARD_WIFI("Onboard Wi-Fi", "Wi-Fi integrado"),
        USB_WIFI("USB Wi-Fi", "Wi-Fi USB"),
        USB_SDR("USB SDR", "SDR USB"),
        GPS("GPS / Location", "GPS / Ubicacion");

        fun label(context: Context): String = KokohoLocale.t(context, labelEn, labelEs)
    }

    sealed class SensorHealth {
        data object Healthy : SensorHealth()
        data class Degraded(val reason: String) : SensorHealth()
        data class Throttled(val reason: String) : SensorHealth()
        data class Dropped(val reason: String) : SensorHealth()

        fun shortTag(): String = when (this) {
            is Healthy -> "HEALTHY"
            is Degraded -> "DEGRADED"
            is Throttled -> "THROTTLED"
            is Dropped -> "DROPPED"
        }

        fun displayLabel(context: Context, active: Boolean): String = when (this) {
            is Healthy -> if (active) {
                KokohoLocale.t(context, "Healthy", "Saludable")
            } else {
                KokohoLocale.t(context, "Standby", "En espera")
            }
            is Degraded -> {
                val locReason = localizeHealthText(context, reason)
                KokohoLocale.t(context, "Degraded: $reason", "Degradado: $locReason")
            }
            is Throttled -> {
                val locReason = localizeHealthText(context, reason)
                KokohoLocale.t(context, "Throttled: $reason", "Limitado: $locReason")
            }
            is Dropped -> {
                val locReason = localizeHealthText(context, reason)
                KokohoLocale.t(context, "Dropped: $reason", "Desconectado: $locReason")
            }
        }
    }

    data class SensorStatus(
        val kind: SensorKind,
        val health: SensorHealth,
        val active: Boolean,
        val detail: String,
        val updatedAtMs: Long,
        val recoveryCount: Int = 0
    )

    data class HealthSnapshot(
        val statuses: Map<SensorKind, SensorStatus>,
        val wifiThrottleHint: String?,
        val evaluatedAtMs: Long
    ) {
        val hasActiveUsbWifi: Boolean
            get() = statuses[SensorKind.USB_WIFI]?.active == true

        val isWifiThrottled: Boolean
            get() = !hasActiveUsbWifi && statuses[SensorKind.ONBOARD_WIFI]?.health is SensorHealth.Throttled

        val hasAnyIssue: Boolean
            get() = statuses.values.any { it.health !is SensorHealth.Healthy }

        fun statusOf(kind: SensorKind): SensorStatus =
            statuses[kind] ?: SensorStatus(kind, SensorHealth.Healthy, active = false, detail = "", updatedAtMs = evaluatedAtMs)

        fun compactSummary(context: Context): String {
            val issues = statuses.values.filter { it.health !is SensorHealth.Healthy }
            if (issues.isEmpty()) {
                val activeCount = statuses.values.count { it.active }
                return if (activeCount > 0) {
                    KokohoLocale.t(
                        context,
                        "All sensors healthy ($activeCount active)",
                        "Todos los sensores saludables ($activeCount activos)"
                    )
                } else {
                    KokohoLocale.t(
                        context,
                        "All sensors ready (standby)",
                        "Todos los sensores listos (en espera)"
                    )
                }
            }
            return issues.joinToString(" · ") { s ->
                "${s.kind.label(context)}: ${s.health.displayLabel(context, s.active)}"
            }
        }
    }

    const val WIFI_THROTTLE_REFUSAL_THRESHOLD = 2
    const val WIFI_THROTTLE_REASON = "Android Wi-Fi scan throttle"
    const val WIFI_DEFERRED_DETAIL = "Onboard Wi-Fi scan deferred by Android (radio busy or idle); passive scans active"
    const val USB_PERMISSION_NEEDED_REASON = "USB permission needed"
    const val USB_PERMISSION_NEEDED_DETAIL = "Attached on USB - tap to grant access"
    const val USB_NOT_MOUNTED_REASON = "Not mounted"
    const val USB_NOT_MOUNTED_DETAIL = "Attached on USB - tap to mount"
    const val WIFI_THROTTLE_HINT_EN =
        "Android is throttling onboard Wi-Fi scans (limit: 4 scans per 2 min). Disable 'Wi-Fi scan throttling' in Android Developer Options or attach an external USB Wi-Fi adapter."
    const val WIFI_THROTTLE_HINT_ES =
        "Android esta limitando los escaneos Wi-Fi integrados (limite: 4 cada 2 min). Desactiva la limitacion de escaneo Wi-Fi en Opciones de desarrollador o conecta un adaptador Wi-Fi USB."
    const val WIFI_UNTHROTTLED_USB_GUIDANCE_EN =
        "Wi-Fi scan throttling is off, but Android's internal Wi-Fi scan still caps around ~7 s per sweep. Plugging in an external USB Wi-Fi adapter unlocks ~2 s monitor-mode sweeps and real external-antenna range."
    const val WIFI_UNTHROTTLED_USB_GUIDANCE_ES =
        "La limitacion de escaneo Wi-Fi esta desactivada, pero el escaneo Wi-Fi interno de Android aun tiene un limite de unos ~7 s por barrido. Conectar un adaptador Wi-Fi USB externo desbloquea barridos en modo monitor cada ~2 s y alcance real con antena externa."

    /**
     * Localizes canonical English sensor status/reason strings for Spanish UI presentation while
     * keeping internal diagnostic logs and unit-test snapshots strictly canonical in English.
     */
    fun localizeHealthText(context: Context, raw: String): String {
        if (!KokohoLocale.isSpanish(context) || raw.isBlank()) return raw
        val trimmed = raw.trim()
        return when {
            trimmed == "Standby" -> "En espera"
            trimmed == "Scanning" -> "Escaneando"
            trimmed == "Stopped" -> "Detenido"
            trimmed == "Not attached" -> "No conectado"
            trimmed == "Receiving BLE adverts" -> "Recibiendo señales BLE"
            trimmed == "Locked" -> "Fijado"
            trimmed == WIFI_THROTTLE_REASON -> "Limitación de escaneo Wi-Fi de Android"
            trimmed == WIFI_DEFERRED_DETAIL -> "Escaneo Wi-Fi integrado diferido por Android (radio ocupado o en reposo); escaneos pasivos activos"
            trimmed == USB_PERMISSION_NEEDED_REASON -> "Permiso USB requerido"
            trimmed == USB_PERMISSION_NEEDED_DETAIL -> "Conectado por USB - toca para dar permiso"
            trimmed == USB_NOT_MOUNTED_REASON -> "Sin montar"
            trimmed == USB_NOT_MOUNTED_DETAIL -> "Conectado por USB - toca para montar"
            trimmed == "Waiting for initial GPS fix" -> "Esperando señal GPS inicial"
            trimmed == "BLE scan rate limited" -> "Tasa de escaneo BLE limitada"
            trimmed.startsWith("Locked (") -> "Fijado " + trimmed.removePrefix("Locked ")
            trimmed.startsWith("Receiving Wi-Fi results (") -> "Recibiendo resultados Wi-Fi " + trimmed.removePrefix("Receiving Wi-Fi results ")
            trimmed.startsWith("Throttled (ingested ") ->
                "Limitado (" + trimmed.removePrefix("Throttled (ingested ").replace("cached/passive APs)", "APs pasivos/en caché)")
            trimmed.startsWith("Android refused ") && trimmed.endsWith(" scan requests") ->
                "Android rechazó " + trimmed.removePrefix("Android refused ").removeSuffix(" scan requests") + " solicitudes de escaneo"
            trimmed.startsWith("GPS fix stale (") -> "Señal GPS desactualizada " + trimmed.removePrefix("GPS fix stale ")
            trimmed.startsWith("Coarse GPS accuracy (") -> "Precisión GPS aproximada " + trimmed.removePrefix("Coarse GPS accuracy ")
            trimmed.startsWith("Reconnecting (") -> "Reconectando " + trimmed.removePrefix("Reconnecting ")
            trimmed.startsWith("Dropped: ") -> "Desconectado: " + trimmed.removePrefix("Dropped: ")
            else -> raw
        }
    }

    enum class WifiGuidanceKind {
        THROTTLE_WARNING,
        UNTHROTTLED_EXTERNAL_USB_NOTE
    }

    data class WifiGuidance(
        val kind: WifiGuidanceKind,
        val text: String
    )

    /**
     * Graduated soft-reconnect backoff tracker shared by USB Wi-Fi and USB SDR drivers.
     * Triggers after [stallThreshold] consecutive zero-transfer stalls without detach,
     * backing off across 5 s, 15 s, and 30 s (max 3 attempts per attach), and resets
     * once healthy packets flow continuously for >= 15 s.
     */
    internal class UsbStallRepairTracker(
        private val stallThreshold: Int = STALL_THRESHOLD,
        private val backoffScheduleMs: LongArray = BACKOFF_MS,
        private val healthyResetMs: Long = HEALTHY_RESET_MS
    ) {
        var consecutiveStalls: Int = 0
            private set
        var reconnectAttempts: Int = 0
            private set
        private var healthyFlowSinceMs: Long = 0L

        data class ReconnectDecision(
            val attempt: Int,
            val maxAttempts: Int,
            val delayMs: Long
        )

        @Synchronized
        fun onHealthyData(nowMs: Long) {
            consecutiveStalls = 0
            if (healthyFlowSinceMs == 0L) {
                healthyFlowSinceMs = nowMs
            } else if (reconnectAttempts > 0 && nowMs - healthyFlowSinceMs >= healthyResetMs) {
                reconnectAttempts = 0
            }
        }

        @Synchronized
        fun onStall(stallCountOverride: Int? = null): ReconnectDecision? {
            healthyFlowSinceMs = 0L
            consecutiveStalls = stallCountOverride ?: (consecutiveStalls + 1)
            if (consecutiveStalls < stallThreshold) return null
            if (reconnectAttempts >= backoffScheduleMs.size) return null
            val delayMs = backoffScheduleMs[reconnectAttempts]
            reconnectAttempts++
            consecutiveStalls = 0
            return ReconnectDecision(
                attempt = reconnectAttempts,
                maxAttempts = backoffScheduleMs.size,
                delayMs = delayMs
            )
        }

        @Synchronized
        fun reset() {
            consecutiveStalls = 0
            reconnectAttempts = 0
            healthyFlowSinceMs = 0L
        }

        companion object {
            const val STALL_THRESHOLD = 3
            val BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L)
            const val HEALTHY_RESET_MS = 15_000L
        }
    }

    private const val BLE_SCAN_FAILED_TOO_OFTEN = 6
    private const val GPS_COARSE_ACCURACY_M = 120f

    private val lock = Any()
    private val states = EnumMap<SensorKind, SensorStatus>(SensorKind::class.java)
    private val activeUsbWifiDevices = LinkedHashMap<String, String>()
    private val activeUsbSdrDevices = LinkedHashMap<String, String>()
    private val listeners = CopyOnWriteArrayList<(HealthSnapshot) -> Unit>()

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var lastGpsFixAtMs: Long = 0L

    @Volatile
    private var lastBleResultAtMs: Long = 0L

    @Volatile
    private var lastWifiRefusals: Int = 0

    init {
        resetEntriesLocked(0L)
    }

    private fun resetEntriesLocked(nowMs: Long) {
        states.clear()
        for (kind in SensorKind.entries) {
            states[kind] = SensorStatus(
                kind = kind,
                health = SensorHealth.Healthy,
                active = false,
                detail = "Standby",
                updatedAtMs = nowMs,
                recoveryCount = 0
            )
        }
    }

    fun addListener(listener: (HealthSnapshot) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun updateLocked(
        kind: SensorKind,
        health: SensorHealth,
        active: Boolean,
        detail: String,
        nowMs: Long,
        incrementRecovery: Boolean = false
    ): HealthSnapshot {
        val prev = states[kind]
        val nextRecoveries = (prev?.recoveryCount ?: 0) + if (incrementRecovery) 1 else 0
        val next = SensorStatus(
            kind = kind,
            health = health,
            active = active,
            detail = detail,
            updatedAtMs = nowMs,
            recoveryCount = nextRecoveries
        )
        states[kind] = next
        if (prev == null || prev.health != health) {
            val reason = when (health) {
                is SensorHealth.Healthy -> detail
                is SensorHealth.Degraded -> health.reason
                is SensorHealth.Throttled -> health.reason
                is SensorHealth.Dropped -> health.reason
            }
            ScanSchedulerTelemetry.recordHealthTransition(
                sensor = kind.name,
                fromState = prev?.health?.shortTag() ?: "NONE",
                toState = health.shortTag(),
                reason = reason,
                nowMs = nowMs
            )
        }
        return buildSnapshotLocked(nowMs)
    }

    private fun buildSnapshotLocked(nowMs: Long): HealthSnapshot {
        val wifiHealth = states[SensorKind.ONBOARD_WIFI]?.health
        val hasUsbWifi = activeUsbWifiDevices.isNotEmpty()
        val hint = if (!hasUsbWifi && wifiHealth is SensorHealth.Throttled) WIFI_THROTTLE_HINT_EN else null
        return HealthSnapshot(
            statuses = EnumMap(states),
            wifiThrottleHint = hint,
            evaluatedAtMs = nowMs
        )
    }

    private fun notifyListeners(snap: HealthSnapshot) {
        runCatching { org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishSensorHealth(snap) }
        for (listener in listeners) {
            runCatching { listener(snap) }
        }
    }

    fun snapshot(nowMs: Long = clockMs()): HealthSnapshot = synchronized(lock) {
        buildSnapshotLocked(nowMs)
    }

    fun wifiThrottleHintLocalized(context: Context): String? {
        val isThrottled = synchronized(lock) {
            activeUsbWifiDevices.isEmpty() && states[SensorKind.ONBOARD_WIFI]?.health is SensorHealth.Throttled
        }
        return if (isThrottled) {
            KokohoLocale.t(context, WIFI_THROTTLE_HINT_EN, WIFI_THROTTLE_HINT_ES)
        } else {
            null
        }
    }

    /**
     * Single-source Sensor Health Wi-Fi guidance resolver:
     * - Returns `null` when Wi-Fi scanning is disabled or an external USB Wi-Fi adapter is active.
     * - Returns [WifiGuidanceKind.THROTTLE_WARNING] ONLY when OS Wi-Fi scan throttling is ON.
     * - Returns [WifiGuidanceKind.UNTHROTTLED_EXTERNAL_USB_NOTE] when OS throttling is OFF and
     *   no USB Wi-Fi adapter is connected, candidly noting Android's ~7 s internal scan ceiling
     *   and how USB Wi-Fi unlocks ~2 s monitor-mode sweeps and external-antenna range.
     */
    fun resolveWifiGuidance(
        context: Context,
        snap: HealthSnapshot = snapshot(),
        osThrottleEnabled: Boolean = org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler.refreshOsThrottleSettingEnabled(context),
        wifiScanningEnabled: Boolean = org.tucsoncommunity.kokoho.util.Prefs.wifiEnabled(context)
    ): WifiGuidance? {
        if (!wifiScanningEnabled || snap.hasActiveUsbWifi) return null
        return if (osThrottleEnabled) {
            WifiGuidance(
                kind = WifiGuidanceKind.THROTTLE_WARNING,
                text = KokohoLocale.t(context, WIFI_THROTTLE_HINT_EN, WIFI_THROTTLE_HINT_ES)
            )
        } else {
            WifiGuidance(
                kind = WifiGuidanceKind.UNTHROTTLED_EXTERNAL_USB_NOTE,
                text = KokohoLocale.t(context, WIFI_UNTHROTTLED_USB_GUIDANCE_EN, WIFI_UNTHROTTLED_USB_GUIDANCE_ES)
            )
        }
    }

    /** Clears stale Onboard Wi-Fi Throttled state immediately when OS scan throttling is turned OFF. */
    fun syncOsWifiThrottleState(osThrottleEnabled: Boolean, nowMs: Long = clockMs()) {
        if (osThrottleEnabled) return
        val snap = synchronized(lock) {
            val cur = states[SensorKind.ONBOARD_WIFI]
            if (cur?.health is SensorHealth.Throttled) {
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = SensorHealth.Healthy,
                    active = cur.active,
                    detail = WIFI_DEFERRED_DETAIL,
                    nowMs = nowMs
                )
            } else {
                return
            }
        }
        notifyListeners(snap)
    }

    fun isHealthy(kind: SensorKind): Boolean = synchronized(lock) {
        states[kind]?.health is SensorHealth.Healthy
    }

    fun activeUsbWifiCount(): Int = synchronized(lock) { activeUsbWifiDevices.size }

    fun activeUsbSdrCount(): Int = synchronized(lock) { activeUsbSdrDevices.size }

    // ---- Onboard BLE ----

    fun onBleStarted(nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.ONBOARD_BLE,
                health = SensorHealth.Healthy,
                active = true,
                detail = "Scanning",
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onBleStopped(nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.ONBOARD_BLE,
                health = SensorHealth.Healthy,
                active = false,
                detail = "Stopped",
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onBleResult(nowMs: Long = clockMs()) {
        lastBleResultAtMs = nowMs
        val snap = synchronized(lock) {
            val prev = states[SensorKind.ONBOARD_BLE]
            if (prev != null && prev.active && prev.health is SensorHealth.Healthy && nowMs - prev.updatedAtMs < 5_000L) {
                return
            }
            updateLocked(
                kind = SensorKind.ONBOARD_BLE,
                health = SensorHealth.Healthy,
                active = true,
                detail = "Receiving BLE adverts",
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onBleScanFailed(errorCode: Int, reason: String, nowMs: Long = clockMs()) {
        val health = if (errorCode == BLE_SCAN_FAILED_TOO_OFTEN) {
            SensorHealth.Throttled("BLE scan rate limited")
        } else {
            SensorHealth.Degraded("BLE scan error $errorCode ($reason)")
        }
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.ONBOARD_BLE,
                health = health,
                active = false,
                detail = reason,
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    /**
     * Evaluates the BLE zero-packet stall watchdog (18 s moving / 30 s stationary) and
     * triggers [onRestart] automatically when stalled.
     */
    fun checkBleStall(
        nowMs: Long = clockMs(),
        speedMps: Float?,
        screenInteractive: Boolean,
        bleEnabled: Boolean,
        lastResultAtMs: Long,
        startedAtMs: Long,
        onRestart: () -> Unit
    ): Boolean {
        if (!screenInteractive || !bleEnabled) return false
        val thresholdMs = ScanForegroundService.computeBleSilenceThresholdMs(speedMps, screenInteractive = screenInteractive)
        val silentMs = nowMs - maxOf(lastResultAtMs, startedAtMs)
        if (silentMs <= thresholdMs) return false
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.ONBOARD_BLE,
                health = SensorHealth.Degraded("BLE silent for ${silentMs / 1000}s; restarting"),
                active = true,
                detail = "Auto-restarting after ${silentMs / 1000}s silence",
                nowMs = nowMs,
                incrementRecovery = true
            )
        }
        notifyListeners(snap)
        onRestart()
        return true
    }

    // ---- Onboard Wi-Fi ----

    fun onWifiScanRequestResult(
        started: Boolean,
        consecutiveRefusals: Int,
        nowMs: Long = clockMs(),
        osThrottleEnabled: Boolean = true
    ) {
        lastWifiRefusals = if (started) 0 else consecutiveRefusals
        val snap = synchronized(lock) {
            if (!started && !osThrottleEnabled) {
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = SensorHealth.Healthy,
                    active = true,
                    detail = WIFI_DEFERRED_DETAIL,
                    nowMs = nowMs
                )
            } else if (!started && osThrottleEnabled && consecutiveRefusals >= WIFI_THROTTLE_REFUSAL_THRESHOLD) {
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = SensorHealth.Throttled(WIFI_THROTTLE_REASON),
                    active = true,
                    detail = "Android refused $consecutiveRefusals scan requests",
                    nowMs = nowMs
                )
            } else if (started) {
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = SensorHealth.Healthy,
                    active = true,
                    detail = "Scanning",
                    nowMs = nowMs
                )
            } else {
                return
            }
        }
        notifyListeners(snap)
    }

    fun onWifiResultsReceived(resultCount: Int, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            val cur = states[SensorKind.ONBOARD_WIFI]
            if (cur?.health is SensorHealth.Throttled) {
                // Keep Throttled posture until Android accepts a fresh startScan(), updating detail only.
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = cur.health,
                    active = true,
                    detail = "Throttled (ingested $resultCount cached/passive APs)",
                    nowMs = nowMs
                )
            } else {
                updateLocked(
                    kind = SensorKind.ONBOARD_WIFI,
                    health = SensorHealth.Healthy,
                    active = true,
                    detail = "Receiving Wi-Fi results ($resultCount APs)",
                    nowMs = nowMs
                )
            }
        }
        notifyListeners(snap)
    }

    fun onWifiStopped(nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.ONBOARD_WIFI,
                health = SensorHealth.Healthy,
                active = false,
                detail = "Stopped",
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    // ---- USB Wi-Fi ----

    private fun formatUsbWifiHealthyDetail(nowMs: Long): String {
        val chips = activeUsbWifiDevices.values.joinToString(" + ").ifBlank { "USB Wi-Fi" }
        val cal = org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator.formatCalibrationSummary(nowMs)
        return "$chips · $cal"
    }

    fun onUsbWifiConnected(deviceName: String, chipName: String, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            activeUsbWifiDevices[deviceName] = chipName
            updateLocked(
                kind = SensorKind.USB_WIFI,
                health = SensorHealth.Healthy,
                active = true,
                detail = formatUsbWifiHealthyDetail(nowMs),
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onUsbWifiActivity(deviceName: String, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            val prev = states[SensorKind.USB_WIFI]
            if (deviceName !in activeUsbWifiDevices) {
                activeUsbWifiDevices[deviceName] = "USB Wi-Fi"
            }
            if (prev != null && prev.active && prev.health is SensorHealth.Healthy && nowMs - prev.updatedAtMs < 5_000L) {
                return
            }
            updateLocked(
                kind = SensorKind.USB_WIFI,
                health = SensorHealth.Healthy,
                active = true,
                detail = formatUsbWifiHealthyDetail(nowMs),
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onUsbWifiBusObserved(
        attachedCount: Int,
        missingPermissionCount: Int,
        activeCount: Int,
        nowMs: Long = clockMs()
    ) {
        onUsbBusObserved(
            kind = SensorKind.USB_WIFI,
            attachedCount = attachedCount,
            missingPermissionCount = missingPermissionCount,
            activeCount = activeCount,
            healthyDetailProvider = { formatUsbWifiHealthyDetail(nowMs) },
            nowMs = nowMs
        )
    }

    fun onUsbWifiReconnecting(
        deviceName: String,
        attempt: Int,
        nowMs: Long = clockMs()
    ) {
        val snap = synchronized(lock) {
            val label = activeUsbWifiDevices[deviceName] ?: "USB Wi-Fi"
            val maxAttempts = UsbStallRepairTracker.BACKOFF_MS.size
            updateLocked(
                kind = SensorKind.USB_WIFI,
                health = SensorHealth.Degraded("Reconnecting ($attempt/$maxAttempts)"),
                active = false,
                detail = "Reconnecting $label after RX stall (attempt $attempt/$maxAttempts)",
                nowMs = nowMs,
                incrementRecovery = true
            )
        }
        notifyListeners(snap)
    }

    fun onUsbWifiStallSoftReset(deviceName: String, elapsedMs: Long, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            val label = activeUsbWifiDevices[deviceName] ?: "USB Wi-Fi"
            updateLocked(
                kind = SensorKind.USB_WIFI,
                health = SensorHealth.Degraded("$label RX stall (${elapsedMs}ms); soft-reset"),
                active = true,
                detail = "Recovering RX stall on $label",
                nowMs = nowMs,
                incrementRecovery = true
            )
        }
        notifyListeners(snap)
    }

    fun onUsbWifiBadChecksumAudit(
        deviceName: String,
        badChecksums: Long,
        totalFrames: Long,
        nowMs: Long = clockMs()
    ) {
        if (totalFrames < 50L) return
        val ratio = badChecksums.toDouble() / totalFrames.toDouble()
        if (ratio < 0.45) return
        val pct = (ratio * 100.0).toInt()
        val snap = synchronized(lock) {
            val label = activeUsbWifiDevices[deviceName] ?: "USB Wi-Fi"
            updateLocked(
                kind = SensorKind.USB_WIFI,
                health = SensorHealth.Degraded("$label high bad-CRC RX ($pct%)"),
                active = true,
                detail = "$badChecksums/$totalFrames bad FCS frames on $label",
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    /**
     * Handles external USB Wi-Fi disconnect or unrecoverable stall:
     * 1. Updates USB_WIFI posture (`Dropped` on unexpected drop, standby on clean stop).
     * 2. Flushes USB-only detections from [DeviceRegistry] and [KokohoPostureEngine] when no USB Wi-Fi adapters remain.
     * 3. Immediately triggers Monitor posture re-evaluation and refreshes [StatusWidget].
     */
    fun onUsbWifiDisconnected(
        context: Context?,
        deviceName: String,
        reason: String,
        unexpectedDrop: Boolean,
        nowMs: Long = clockMs(),
        explicitUsbExclusiveMacs: Set<String>? = null,
        evaluateSynchronously: Boolean = false
    ): Set<String> {
        val remainingEmpty: Boolean
        val snap = synchronized(lock) {
            val removedChip = activeUsbWifiDevices.remove(deviceName) ?: "USB Wi-Fi"
            remainingEmpty = activeUsbWifiDevices.isEmpty()
            if (remainingEmpty) {
                val nextHealth = if (unexpectedDrop) {
                    SensorHealth.Dropped("$removedChip disconnected ($reason)")
                } else {
                    SensorHealth.Healthy
                }
                updateLocked(
                    kind = SensorKind.USB_WIFI,
                    health = nextHealth,
                    active = false,
                    detail = if (unexpectedDrop) "Dropped: $reason" else "Not attached",
                    nowMs = nowMs
                )
            } else {
                updateLocked(
                    kind = SensorKind.USB_WIFI,
                    health = SensorHealth.Healthy,
                    active = true,
                    detail = activeUsbWifiDevices.values.joinToString(" + "),
                    nowMs = nowMs
                )
            }
        }
        notifyListeners(snap)

        if (!remainingEmpty) return emptySet()

        val usbExclusiveMacs = explicitUsbExclusiveMacs ?: HeardBy.usb
            .recentKeys(nowMs)
            .filterTo(LinkedHashSet()) { !HeardBy.phone.recent(it, nowMs) }
        HeardBy.usb.clear()
        if (usbExclusiveMacs.isNotEmpty()) {
            DeviceRegistry.removeUsbExclusiveTracks(usbExclusiveMacs)
        }
        KokohoPostureEngine.onUsbWifiDisconnected(usbExclusiveMacs, nowMs)
        org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishUsbDisconnected(
            deviceName = deviceName,
            reason = reason,
            unexpectedDrop = unexpectedDrop,
            context = context
        )
        if (context != null) {
            if (evaluateSynchronously) {
                val updated = runCatching { KokohoPostureEngine.evaluate(context, nowMs) }.getOrNull()
                runCatching { StatusWidget.updateAll(context, snapshotOverride = updated, force = true) }
            } else {
                KokohoPostureEngine.requestEvaluationAsync(context, urgent = true)
            }
        }
        return usbExclusiveMacs
    }

    // ---- USB SDR ----

    fun onUsbSdrConnected(deviceName: String, label: String, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            activeUsbSdrDevices[deviceName] = label
            updateLocked(
                kind = SensorKind.USB_SDR,
                health = SensorHealth.Healthy,
                active = true,
                detail = activeUsbSdrDevices.values.joinToString(" + "),
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onUsbSdrActivity(deviceName: String, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            val prev = states[SensorKind.USB_SDR]
            if (deviceName !in activeUsbSdrDevices) {
                activeUsbSdrDevices[deviceName] = "RTL-SDR"
            }
            if (prev != null && prev.active && prev.health is SensorHealth.Healthy && nowMs - prev.updatedAtMs < 5_000L) {
                return
            }
            updateLocked(
                kind = SensorKind.USB_SDR,
                health = SensorHealth.Healthy,
                active = true,
                detail = activeUsbSdrDevices.values.joinToString(" + "),
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onUsbSdrBusObserved(
        attachedCount: Int,
        missingPermissionCount: Int,
        activeCount: Int,
        nowMs: Long = clockMs()
    ) {
        onUsbBusObserved(
            kind = SensorKind.USB_SDR,
            attachedCount = attachedCount,
            missingPermissionCount = missingPermissionCount,
            activeCount = activeCount,
            healthyDetailProvider = { activeUsbSdrDevices.values.joinToString(" + ").ifBlank { "RTL-SDR" } },
            nowMs = nowMs
        )
    }

    fun onUsbSdrReconnecting(
        deviceName: String,
        attempt: Int,
        nowMs: Long = clockMs()
    ) {
        val snap = synchronized(lock) {
            val label = activeUsbSdrDevices[deviceName] ?: "RTL-SDR"
            val maxAttempts = UsbStallRepairTracker.BACKOFF_MS.size
            updateLocked(
                kind = SensorKind.USB_SDR,
                health = SensorHealth.Degraded("Reconnecting ($attempt/$maxAttempts)"),
                active = false,
                detail = "Reconnecting $label after RX stall (attempt $attempt/$maxAttempts)",
                nowMs = nowMs,
                incrementRecovery = true
            )
        }
        notifyListeners(snap)
    }

    private fun onUsbBusObserved(
        kind: SensorKind,
        attachedCount: Int,
        missingPermissionCount: Int,
        activeCount: Int,
        healthyDetailProvider: () -> String,
        nowMs: Long
    ) {
        val snap = synchronized(lock) {
            val prev = states[kind]
            when {
                missingPermissionCount > 0 -> {
                    val targetHealth = SensorHealth.Degraded(USB_PERMISSION_NEEDED_REASON)
                    val isActive = activeCount > 0
                    if (prev != null && prev.health == targetHealth && prev.active == isActive && prev.detail == USB_PERMISSION_NEEDED_DETAIL) {
                        return
                    }
                    updateLocked(
                        kind = kind,
                        health = targetHealth,
                        active = isActive,
                        detail = USB_PERMISSION_NEEDED_DETAIL,
                        nowMs = nowMs
                    )
                }
                attachedCount > activeCount -> {
                    val targetHealth = SensorHealth.Degraded(USB_NOT_MOUNTED_REASON)
                    val isActive = activeCount > 0
                    if (prev != null && prev.health == targetHealth && prev.active == isActive && prev.detail == USB_NOT_MOUNTED_DETAIL) {
                        return
                    }
                    updateLocked(
                        kind = kind,
                        health = targetHealth,
                        active = isActive,
                        detail = USB_NOT_MOUNTED_DETAIL,
                        nowMs = nowMs
                    )
                }
                attachedCount == 0 && activeCount == 0 -> {
                    if (prev != null && prev.health is SensorHealth.Healthy && !prev.active && prev.detail == "Not attached") {
                        return
                    }
                    updateLocked(
                        kind = kind,
                        health = SensorHealth.Healthy,
                        active = false,
                        detail = "Not attached",
                        nowMs = nowMs
                    )
                }
                else -> {
                    // All attached devices are mounted and active. Clear stale bus-degraded states cleanly.
                    val wasBusDegraded = prev?.health is SensorHealth.Degraded &&
                        (prev.health.reason == USB_PERMISSION_NEEDED_REASON || prev.health.reason == USB_NOT_MOUNTED_REASON)
                    if (!wasBusDegraded && prev?.active == true) {
                        return
                    }
                    updateLocked(
                        kind = kind,
                        health = SensorHealth.Healthy,
                        active = true,
                        detail = healthyDetailProvider(),
                        nowMs = nowMs
                    )
                }
            }
        }
        notifyListeners(snap)
    }

    fun onUsbSdrStallRecovery(deviceName: String, consecutiveStalls: Int, nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            val label = activeUsbSdrDevices[deviceName] ?: "RTL-SDR"
            updateLocked(
                kind = SensorKind.USB_SDR,
                health = SensorHealth.Degraded("$label bulk-RX stall #$consecutiveStalls; buffer reset"),
                active = true,
                detail = "Resetting bulk buffer on $label",
                nowMs = nowMs,
                incrementRecovery = true
            )
        }
        notifyListeners(snap)
    }

    fun onUsbSdrDisconnected(
        context: Context?,
        deviceName: String,
        reason: String,
        unexpectedDrop: Boolean,
        nowMs: Long = clockMs(),
        evaluateSynchronously: Boolean = false
    ) {
        val remainingEmpty: Boolean
        val snap = synchronized(lock) {
            val label = activeUsbSdrDevices.remove(deviceName) ?: "RTL-SDR"
            remainingEmpty = activeUsbSdrDevices.isEmpty()
            if (remainingEmpty) {
                val nextHealth = if (unexpectedDrop) {
                    SensorHealth.Dropped("$label disconnected ($reason)")
                } else {
                    SensorHealth.Healthy
                }
                updateLocked(
                    kind = SensorKind.USB_SDR,
                    health = nextHealth,
                    active = false,
                    detail = if (unexpectedDrop) "Dropped: $reason" else "Not attached",
                    nowMs = nowMs
                )
            } else {
                updateLocked(
                    kind = SensorKind.USB_SDR,
                    health = SensorHealth.Healthy,
                    active = true,
                    detail = activeUsbSdrDevices.values.joinToString(" + "),
                    nowMs = nowMs
                )
            }
        }
        notifyListeners(snap)

        if (remainingEmpty) {
            KokohoPostureEngine.onSdrDisconnected(nowMs)
            org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishUsbDisconnected(
                deviceName = deviceName,
                reason = reason,
                unexpectedDrop = unexpectedDrop,
                context = context
            )
            if (context != null) {
                if (evaluateSynchronously) {
                    val updated = runCatching { KokohoPostureEngine.evaluate(context, nowMs) }.getOrNull()
                    runCatching { StatusWidget.updateAll(context, snapshotOverride = updated, force = true) }
                } else {
                    KokohoPostureEngine.requestEvaluationAsync(context, urgent = true)
                }
            }
        }
    }

    // ---- GPS / Location ----

    fun onGpsFix(accuracyM: Float?, nowMs: Long = clockMs()) {
        lastGpsFixAtMs = nowMs
        val health = if (accuracyM != null && accuracyM.isFinite() && accuracyM > GPS_COARSE_ACCURACY_M) {
            SensorHealth.Degraded("Coarse GPS accuracy (${accuracyM.toInt()} m)")
        } else {
            SensorHealth.Healthy
        }
        val detail = if (accuracyM != null && accuracyM.isFinite()) {
            "Locked (+/-${accuracyM.toInt()} m)"
        } else {
            "Locked"
        }
        val snap = synchronized(lock) {
            val prev = states[SensorKind.GPS]
            if (prev != null && prev.active && prev.health == health && nowMs - prev.updatedAtMs < 5_000L) {
                return
            }
            updateLocked(
                kind = SensorKind.GPS,
                health = health,
                active = true,
                detail = detail,
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun checkGpsFreshness(nowMs: Long = clockMs(), staleAfterMs: Long = 30_000L, scanningActive: Boolean = true) {
        if (!scanningActive) return
        val last = lastGpsFixAtMs
        if (last > 0L && nowMs - last <= staleAfterMs) return
        val reason = if (last == 0L) "Waiting for initial GPS fix" else "GPS fix stale (${(nowMs - last) / 1000}s)"
        val snap = synchronized(lock) {
            updateLocked(
                kind = SensorKind.GPS,
                health = SensorHealth.Degraded(reason),
                active = true,
                detail = reason,
                nowMs = nowMs
            )
        }
        notifyListeners(snap)
    }

    fun onScanningStopped(nowMs: Long = clockMs()) {
        val snap = synchronized(lock) {
            activeUsbWifiDevices.clear()
            activeUsbSdrDevices.clear()
            resetEntriesLocked(nowMs)
            buildSnapshotLocked(nowMs)
        }
        notifyListeners(snap)
    }

    fun formatDiagnosticReport(nowMs: Long = clockMs()): String {
        val snap = snapshot(nowMs)
        val sb = StringBuilder()
        for (kind in SensorKind.entries) {
            val s = snap.statusOf(kind)
            sb.appendLine(
                "${kind.labelEn}: ${s.health.shortTag()} | active=${s.active} | recoveries=${s.recoveryCount} | ${s.detail}"
            )
        }
        if (snap.wifiThrottleHint != null) {
            sb.appendLine("Hint: ${snap.wifiThrottleHint}")
        }
        return sb.toString().trimEnd()
    }

    internal fun resetForTest() {
        synchronized(lock) {
            activeUsbWifiDevices.clear()
            activeUsbSdrDevices.clear()
            lastGpsFixAtMs = 0L
            lastBleResultAtMs = 0L
            lastWifiRefusals = 0
            resetEntriesLocked(0L)
        }
        listeners.clear()
        clockMs = { System.currentTimeMillis() }
    }
}
