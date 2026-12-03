package org.tucsoncommunity.kokoho.usb

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.util.AlertPlayer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tracks external USB scanning hardware (UsbWifi adapters and USB RTL-SDR / HackRF dongles)
 * and drives the top header subtitle and USB connect/drop audio cues:
 *  - ONBOARD_ONLY -> "Onboard scanning" ("Escaneo integrado")
 *  - USB_ACTIVE   -> "USB scanning" ("Escaneo USB")
 *  - USB_DROPPED  -> "USB Dropped!" ("¡USB desconectado!") in red (#FF5252) for 10 s,
 *                    reverting to ONBOARD_ONLY (or USB_ACTIVE if another USB sensor remains live
 *                    or reconnects).
 */
object UsbSensorSupervisor {

    enum class State {
        ONBOARD_ONLY,
        USB_ACTIVE,
        USB_DROPPED
    }

    const val DROP_HOLD_MS: Long = 10_000L
    const val STALL_WATCHDOG_MS: Long = 6_000L
    const val STALL_ESCALATE_MS: Long = 8_000L
    const val USB_DROPPED_COLOR_ARGB: Int = 0xFFFF5252.toInt()
    const val HEADER_NORMAL_COLOR_ARGB: Int = 0xEEFFFFFF.toInt()

    data class SubtitlePresentation(
        val state: State,
        val text: String,
        val colorArgb: Int
    )

    private val lock = Any()
    private val activeSources = LinkedHashMap<String, Long>()
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var suppressAudioForTest: Boolean = false

    @Volatile
    private var droppedUntilMs: Long = 0L

    @Volatile
    private var appContext: Context? = null

    private var dropRevertRunnable: Runnable? = null

    fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun addListener(listener: (State) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun currentState(nowMs: Long = clockMs()): State = synchronized(lock) {
        if (droppedUntilMs > nowMs) {
            State.USB_DROPPED
        } else {
            if (droppedUntilMs != 0L) {
                droppedUntilMs = 0L
            }
            if (activeSources.isNotEmpty()) State.USB_ACTIVE else State.ONBOARD_ONLY
        }
    }

    fun activeSourceCount(): Int = synchronized(lock) { activeSources.size }

    fun hasActiveUsb(): Boolean = synchronized(lock) { activeSources.isNotEmpty() }

    fun subtitleFor(context: Context, nowMs: Long = clockMs()): SubtitlePresentation {
        val st = currentState(nowMs)
        return when (st) {
            State.ONBOARD_ONLY -> SubtitlePresentation(
                state = st,
                text = KokohoLocale.t(context, "Onboard scanning", "Escaneo integrado"),
                colorArgb = HEADER_NORMAL_COLOR_ARGB
            )
            State.USB_ACTIVE -> SubtitlePresentation(
                state = st,
                text = KokohoLocale.t(context, "USB scanning", "Escaneo USB"),
                colorArgb = HEADER_NORMAL_COLOR_ARGB
            )
            State.USB_DROPPED -> SubtitlePresentation(
                state = st,
                text = KokohoLocale.t(context, "USB Dropped!", "¡USB desconectado!"),
                colorArgb = USB_DROPPED_COLOR_ARGB
            )
        }
    }

    /**
     * Marks an external USB sensor source (e.g. "wifi:/dev/bus/usb/..." or "sdr:/dev/bus/usb/...")
     * as connected and operational. Plays the rising plug-in chime on new connection.
     */
    fun onUsbConnected(sourceId: String, context: Context? = null) {
        if (sourceId.isBlank()) return
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) appContext = ctx
        val now = clockMs()
        val isNewSource: Boolean
        val nextState: State
        synchronized(lock) {
            isNewSource = !activeSources.containsKey(sourceId)
            activeSources[sourceId] = now
            droppedUntilMs = 0L
            nextState = State.USB_ACTIVE
        }
        cancelDropRevertTimer()
        if (isNewSource && !suppressAudioForTest && ctx != null) {
            runCatching { AlertPlayer.usbConnected(ctx) }
        }
        notifyListeners(nextState)
    }

    /** Refreshes last-seen activity timestamp for an active external USB source. */
    fun onUsbActivity(sourceId: String, context: Context? = null) {
        if (sourceId.isBlank()) return
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) appContext = ctx
        val now = clockMs()
        val recoveredFromDrop: Boolean
        synchronized(lock) {
            val wasMissing = !activeSources.containsKey(sourceId)
            val wasDropped = droppedUntilMs > now
            activeSources[sourceId] = now
            if (wasDropped || wasMissing) {
                droppedUntilMs = 0L
                recoveredFromDrop = true
            } else {
                recoveredFromDrop = false
            }
        }
        if (recoveredFromDrop) {
            cancelDropRevertTimer()
            notifyListeners(State.USB_ACTIVE)
        }
    }

    /**
     * Reports an unexpected USB disconnect or zero-transfer stall.
     * Immediately transitions to USB_DROPPED for 10 seconds and plays the unplug tone + short double buzz.
     */
    fun onUsbDropped(sourceId: String, @Suppress("UNUSED_PARAMETER") reason: String = "", context: Context? = null) {
        if (sourceId.isBlank()) return
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) appContext = ctx
        val now = clockMs()
        val wasActive: Boolean
        synchronized(lock) {
            wasActive = activeSources.remove(sourceId) != null
            if (!wasActive) return
            droppedUntilMs = now + DROP_HOLD_MS
        }
        if (!suppressAudioForTest && ctx != null) {
            runCatching { AlertPlayer.usbDropped(ctx) }
        }
        notifyListeners(State.USB_DROPPED)
        scheduleDropRevertTimer()
    }

    /**
     * Cleanly removes a USB source (e.g. user stopped scanning) without triggering USB_DROPPED or drop audio.
     */
    fun onUsbStopped(sourceId: String) {
        if (sourceId.isBlank()) return
        val nextState: State
        synchronized(lock) {
            val removed = activeSources.remove(sourceId) != null
            if (!removed) return
            nextState = currentStateLocked(clockMs())
        }
        notifyListeners(nextState)
    }

    /** Cleanly clears all USB sources when scanning service stops (no drop alert). */
    fun onAllStopped() {
        synchronized(lock) {
            activeSources.clear()
            droppedUntilMs = 0L
        }
        cancelDropRevertTimer()
        notifyListeners(State.ONBOARD_ONLY)
    }

    /**
     * Checks whether any active USB source has been silent for >= [STALL_WATCHDOG_MS] (default 6 s)
     * and escalates it as dropped when invoked by a supervisor poll or unit test.
     */
    fun checkStalls(thresholdMs: Long = STALL_WATCHDOG_MS, context: Context? = null): List<String> {
        val now = clockMs()
        val stalled = synchronized(lock) {
            activeSources.entries.filter { (_, lastMs) -> now - lastMs >= thresholdMs }.map { it.key }
        }
        for (src in stalled) {
            onUsbDropped(src, "stall_${thresholdMs}ms", context)
        }
        return stalled
    }

    private fun currentStateLocked(nowMs: Long): State {
        if (droppedUntilMs > nowMs) return State.USB_DROPPED
        if (droppedUntilMs != 0L) droppedUntilMs = 0L
        return if (activeSources.isNotEmpty()) State.USB_ACTIVE else State.ONBOARD_ONLY
    }

    private fun scheduleDropRevertTimer() {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        val handler = Handler(mainLooper)
        cancelDropRevertTimer()
        val r = Runnable {
            val state = currentState()
            notifyListeners(state)
        }
        synchronized(lock) { dropRevertRunnable = r }
        handler.postDelayed(r, DROP_HOLD_MS + 25L)
    }

    private fun cancelDropRevertTimer() {
        val prev = synchronized(lock) {
            val r = dropRevertRunnable
            dropRevertRunnable = null
            r
        } ?: return
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        Handler(mainLooper).removeCallbacks(prev)
    }

    private fun notifyListeners(state: State) {
        runCatching { org.tucsoncommunity.kokoho.runtime.KokohoRuntime.publishUsbState(state) }
        if (listeners.isEmpty()) return
        val dispatch = Runnable {
            for (l in listeners) {
                runCatching { l(state) }
            }
        }
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(dispatch)
        } else {
            dispatch.run()
        }
    }

    internal fun resetForTest() {
        cancelDropRevertTimer()
        synchronized(lock) {
            activeSources.clear()
            droppedUntilMs = 0L
        }
        listeners.clear()
        clockMs = { System.currentTimeMillis() }
        suppressAudioForTest = false
        appContext = null
    }
}
