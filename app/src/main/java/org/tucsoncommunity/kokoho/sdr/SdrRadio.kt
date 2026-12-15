package org.tucsoncommunity.kokoho.sdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * An RTL-SDR dongle or a HackRF ([SdrDevice]) on an OTG cable, used while scanning as a receive-only radio-activity
 * detector ([RadioWatch]): it sweeps the public-safety bands and reports strong
 * transmissions nearby. Only signal strength per channel is measured. It has its own
 * log ([org.tucsoncommunity.kokoho.util.HwLogs.sdr], Settings → External hardware → Export a hardware log).
 *
 * Or an ADS-B receiver on 1090 MHz ([ModeS], [AdsbTracker]): aircraft heard directly, no internet
 * needed, handed to [onAircraft] every few seconds. Or it finds and follows a P25 trunked-radio
 * control channel ([P25Hunt]). Or it decodes pager messages ([PagerHunt], [PagerLog]). Any mix of them ([modes]): it takes
 * turns, each of its own [turnMs].
 *
 * The radio waterfall screen ([SdrWaterfall]) gets a row per sweep, or, zoomed in with [tuneHz],
 * holds one frequency for a fast live view (the sweep and ADS-B pause meanwhile).
 */
object SdrRadio {

    private const val ACTION_PERMISSION = "org.tucsoncommunity.kokoho.SDR_PERMISSION"
    private const val SAMPLE_RATE = 2_048_000
    private const val GAIN_TENTHS_DB = 297
    private const val NET = "net:"             // runningDevice of a network SDR
    private const val NET_RETRY_MS = 10_000L
    private const val ERROR_RETRY_MS = 30_000L
    /** A dongle that drops off USB and is back within this reset itself (seen: ~0.4 s, a walkie-talkie next to the antenna). */
    private const val RESET_MS = 5_000L
    /** A second reset within this: advice on the status line. */
    private const val RESET_ADVICE_MS = 5 * 60_000L
    /** Stream restarts in a row before the status line says what to try. */
    private const val STALL_ADVICE = 3
    private const val XFER = 16_384           // bytes per USB read (8192 samples)
    /** For continuous decoding: one read is ~33 ms of samples; Android before 9 caps a transfer at 16 KB. */
    private val STREAM_XFER = if (android.os.Build.VERSION.SDK_INT >= 28) 131_072 else XFER
    private const val READS_PER_CHUNK = 8     // ~32 ms of samples per tuned chunk
    private const val SLOT_READS = 16         // ~64 ms: more than one TETRA or DMR frame, so a radio's slot is always in it
    private const val STALL_CHUNKS = 8        // chunks in a row without samples before the stream is restarted
    private const val ADSB_PUSH_MS = 2_000L
    /** Sparing 1090 MHz extension to catch the complementary Even/Odd CPR frame for an unlocated LE/DHS aircraft. */
    internal const val ADSB_CPR_HOLD_EXTEND_MS = 1_800L
    internal const val ADSB_CPR_HOLD_COOLDOWN_MS = 30_000L
    /** Offline-only interleaved 1090 MHz sweep slice parameters (0 ms while Hub ADS-B is online). */
    internal const val ADSB_OFFLINE_SLICE_INTERVAL_MS = 20_000L
    internal const val ADSB_OFFLINE_SLICE_DWELL_MS = 2_000L
    internal const val ADSB_OFFLINE_CPR_HOLD_EXTEND_MS = 1_000L
    internal const val ADSB_OFFLINE_MAX_DWELL_MS = 3_000L
    private const val TUNED_READS = 4          // ~16 ms of samples per waterfall row
    private const val TUNED_ROW_MS = 40L       // at most ~25 rows a second
    private const val TUNED_LOG_MS = 5_000L    // "log everything": what the waterfall hears, every 5 s
    /** Frequency corrections learned per session at most: a warming crystal drifts a little, a wrong reading must not loop. */
    private const val MAX_FREQ_FIXES = 3
    private const val P25_RETRY_MS = 30_000L   // no control channel found: look again after this
    private const val P25_WEAK_RETRY_MS = 5_000L // one heard but too weak to decode: sooner, the antenna may be moving
    internal const val STAY_MS = 30_000L       // Stay on activity: the turn runs on this long after the last activity
    internal const val MAX_STAY_MS = 10 * 60_000L // ...but at most this long in all, so the other scans still get turns
    private const val INPUT_DELAY_MS = 400L    // after a grant: the radio is on the air by then
    private const val INPUT_GAP_MS = 5_000L    // at most one input check this often: each costs ~0.2 s of control channel
    private const val INPUT_READS = 16         // ~70 ms of the input
    private const val INBOUND_GAP_MS = 20_000L // the control channel's input: one listen this often (radios checking in nearby)
    private const val INBOUND_S = 1.5          // each that long: the control channel misses ~7% of its messages
    private const val IDENTIFY_S = 0.8         // VhfUhfPriorityBurstCue 0.8s narrowband P25 NAC+RID verify
    private const val IDENTIFY_GAP_MS = 3_000L // at most one such check this often, so the sweep keeps its pace
    internal const val PRIORITY_P25_NAC_CACHE_MS = 45_000L
    internal const val PRIORITY_P25_ATTEMPT_COOLDOWN_MS = 10_000L
    internal const val P25_NEGATIVE_CACHE_MISS_THRESHOLD = 3
    internal const val P25_NEGATIVE_CACHE_BACKOFF_MS = 300_000L // 5 min backoff after 3 consecutive misses
    internal const val MOBILE_UPLINK_VERIFY_START_HZ = 806_000_000L
    internal const val MOBILE_UPLINK_VERIFY_END_HZ = 815_000_000L
    internal const val MOBILE_UPLINK_VERIFY_MIN_SNR_DB = 28
    internal const val MOBILE_UPLINK_VERIFY_DWELL_S = 1.5
    internal const val MOBILE_UPLINK_VERIFY_COOLDOWN_MS = 12_000L
    private val recentPriorityP25NacBySlot = java.util.concurrent.ConcurrentHashMap<Long, Pair<Int, Long>>()
    private val lastPriorityP25AttemptBySlot = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val lastUplinkVerifyAttemptBySlot = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /**
     * Per-12.5 kHz channel negative cache for [identifyP25].
     * After [missThreshold] consecutive failed checks (0 P25 sync) on a slot, backs off
     * [identifyP25] on that slot for [backoffMs] (5 min) so stationary non-P25 repeaters
     * stop stalling wideband sweeps. Resets immediately on a decoded P25 sync.
     */
    internal class P25NegativeCache(
        private val missThreshold: Int = P25_NEGATIVE_CACHE_MISS_THRESHOLD,
        private val backoffMs: Long = P25_NEGATIVE_CACHE_BACKOFF_MS
    ) {
        private data class SlotState(
            val consecutiveMisses: Int,
            val suppressedUntilMs: Long
        )

        private val slots = java.util.concurrent.ConcurrentHashMap<Long, SlotState>()

        fun slotOf(freqHz: Long): Long = freqHz / 12_500L

        fun isSuppressed(freqHz: Long, nowMs: Long): Boolean {
            val slot = slotOf(freqHz)
            val st = slots[slot] ?: return false
            if (st.suppressedUntilMs <= 0L) return false
            if (nowMs < st.suppressedUntilMs) return true
            slots.remove(slot, st)
            return false
        }

        fun recordMiss(freqHz: Long, nowMs: Long) {
            val slot = slotOf(freqHz)
            slots.compute(slot) { _, prev ->
                val baseMisses = if (prev != null && (prev.suppressedUntilMs == 0L || nowMs < prev.suppressedUntilMs)) {
                    prev.consecutiveMisses
                } else {
                    0
                }
                val nextMisses = baseMisses + 1
                val until = if (nextMisses >= missThreshold) nowMs + backoffMs else 0L
                SlotState(consecutiveMisses = nextMisses, suppressedUntilMs = until)
            }
        }

        fun recordHit(freqHz: Long) {
            slots.remove(slotOf(freqHz))
        }

        fun consecutiveMisses(freqHz: Long): Int = slots[slotOf(freqHz)]?.consecutiveMisses ?: 0

        fun clear() {
            slots.clear()
        }
    }

    internal val p25NegativeCache = P25NegativeCache()

    private data class PendingUplinkVerify(
        val freqHz: Long,
        val peakHz: Long,
        val event: RadioWatch.Event,
        val queuedAtMs: Long
    )

    internal fun clearPriorityP25CacheForTest() {
        recentPriorityP25NacBySlot.clear()
        lastPriorityP25AttemptBySlot.clear()
        lastUplinkVerifyAttemptBySlot.clear()
        p25NegativeCache.clear()
    }

    /**
     * Pure gate deciding whether a wideband sweep burst in 806.0-815.0 MHz with >= 28 dB SNR
     * should queue a 1.5 s narrowband P25/TDMA frame-sync verification dwell on that exact frequency.
     * Raw FFT energy alone NEVER sets rf_p25_verified = true; only decoded P25/TDMA frame sync does.
     */
    internal fun shouldQueue806VerifyDwell(
        freqHz: Long,
        snrDb: Int,
        alreadyVerified: Boolean,
        lastAttemptAtMs: Long?,
        nowMs: Long
    ): Boolean {
        if (alreadyVerified) return false
        if (freqHz !in MOBILE_UPLINK_VERIFY_START_HZ..MOBILE_UPLINK_VERIFY_END_HZ) return false
        if (snrDb < MOBILE_UPLINK_VERIFY_MIN_SNR_DB) return false
        if (lastAttemptAtMs != null && nowMs - lastAttemptAtMs < MOBILE_UPLINK_VERIFY_COOLDOWN_MS) return false
        return true
    }

    internal fun recordDecodedPriorityP25(freqHz: Long, nac: Int, nowMs: Long) {
        recentPriorityP25NacBySlot[freqHz / 12_500L] = nac to nowMs
        p25NegativeCache.recordHit(freqHz)
    }

    internal fun applyCachedPriorityP25(e: RadioWatch.Event, nowMs: Long): RadioWatch.Event {
        if (e.p25Nac != null) return e
        val cached = recentPriorityP25NacBySlot[e.freqHz / 12_500L] ?: return e
        if (nowMs - cached.second >= PRIORITY_P25_NAC_CACHE_MS) {
            recentPriorityP25NacBySlot.remove(e.freqHz / 12_500L, cached)
            return e
        }
        return e.copy(
            p25Nac = cached.first,
            confidence = minOf(e.confidence + P25_BONUS, P25_MAX_CONFIDENCE)
        )
    }

    internal fun shouldPriorityIdentifyP25(
        freqHz: Long,
        snrDb: Int,
        minSnrDb: Int,
        lastDecodedAtMs: Long?,
        lastAttemptAtMs: Long?,
        nowMs: Long
    ): Boolean {
        if (snrDb < maxOf(minSnrDb, 16)) return false
        if (kotlin.math.abs(freqHz - 171_250_000L) <= 6_250L) return false
        val loc = location?.invoke()
        if (org.tucsoncommunity.kokoho.posture.KokohoSignatures.isMilitaryBaseRepeaterHz(freqHz, loc?.first, loc?.second)) return false
        if (lastDecodedAtMs != null && nowMs - lastDecodedAtMs < PRIORITY_P25_NAC_CACHE_MS) return false
        if (lastAttemptAtMs != null && nowMs - lastAttemptAtMs < PRIORITY_P25_ATTEMPT_COOLDOWN_MS) return false
        if (p25NegativeCache.isSuppressed(freqHz, nowMs)) return false
        val inPriorityBlock = (freqHz in 162_000_000L..174_000_000L) ||
            (freqHz in 406_000_000L..420_000_000L) ||
            (freqHz in 769_000_000L..775_000_000L) ||
            (freqHz in 799_000_000L..816_000_000L) ||
            (org.tucsoncommunity.kokoho.posture.KokohoSignatures.matchFrequency(freqHz, includeRepeaters = false) != null)
        return inPriorityBlock
    }
    private const val P25_BONUS = 15           // decoded as P25: that much surer it's a public-safety radio
    private const val P25_MAX_CONFIDENCE = 85
    private const val KNOWN_PPM = 100e-6       // a heard / announced frequency pair further apart than this is a different channel
    /** Tire sensors: tuned this far below the channel, a multiple of [Tpms.RATE] so the centre spike lands on a null. */
    private const val TPMS_OFFSET_HZ = 512_000L
    private const val INPUT_OFFSET_HZ = 250_000L // the input this far above the tuned centre, clear of the DC spike
    private const val RECORD_GAP_MS = 20_000L  // at most one call recording this often: each costs P25Record.SECONDS of control channel
    private const val FOLLOW_START_S = 3.0     // no voice this long after tuning to a call: it isn't there (op25/dsd-neo grant timeout; radios can take 1-2 s to key up)
    private const val FOLLOW_QUIET_S = 2.0     // voice gone this long: the call is over (op25/dsd-neo hangtime; a fade isn't the end, a terminator ends it at once)
    private const val FOLLOW_MAX_MS = 120_000L // then back to the control channel regardless
    /** A call handed to the second SDR that waited longer than this is over or nearly: skipped. */
    private const val VOICE_STALE_MS = 2_000L
    private const val PRIORITY_WAIT_MS = 5_000L // a priority call that cut another: looked for this long on the control channel
    private const val PLAY_START_MS = 1_500L    // Play voice transmissions: no voice this long after tuning, it's over (or wasn't one)
    private const val PLAY_QUIET_MS = 6_000L    // the squelch shut this long after voice, back to the sweep (a reply often comes in this time)
    private const val HOT_MS = 120_000L         // a walkie-talkie channel played is checked often this long after: a reply plays at once
    private const val HOT_CHECK_MS = 400L       // how often, between sweep chunks (~70 ms a look)
    private const val PLAY_MAX_MS = 60_000L     // ...and at most this long, so a stuck carrier doesn't hold the sweep
    private const val STUCK_MS = 10 * 60_000L   // a channel played that long isn't played again for this long

    /** The hardware status line. */
    @Volatile var status: String = ""
        private set
    /** Second SDR thread for either P25 voice follow or automatic dual-SDR TPMS split. */
    @Volatile private var voiceRx: Pair<String, Thread>? = null
    @Volatile private var tpmsRx2: Pair<String, Thread>? = null
    private val activeSdrCount: Int
        get() = (if (runningDevice != null) 1 else 0) + (if (tpmsRx2 != null) 1 else 0)
    /** The call handed to [voiceRx], taken as soon as it's free; [voiceBusy] while it plays one. */
    private val voiceNext = java.util.concurrent.atomic.AtomicReference<P25History.Call?>(null)
    @Volatile private var voiceBusy = false
    val tetraWatched get() = false
    /** ADS-B messages decoded since the app started, for the main screen's messages-per-second line. */
    @Volatile var adsbMessages = 0L; private set
    /** What to watch (Settings > RTL-SDR radio); picked up at the next sweep. */
    @Volatile var config = RadioWatch.Config()
    private var receiver: BroadcastReceiver? = null
    private var onEvent: ((RadioWatch.Event) -> Unit)? = null
    @Volatile private var runningDevice: String? = null
    @Volatile private var stop = false
    /** The thread reading the dongle now; an older one still winding down stops on its own. */
    @Volatile private var worker: Thread? = null
    /** The last thread started, kept after [halt] so the next one can wait for it to let go of the dongle. */
    private var lastWorker: Thread? = null
    @Volatile private var usb: UsbManager? = null
    private var appContext: Context? = null
    /** Settings › "Log everything the RTL-SDR hears": frequencies, aircraft and capcodes in the log too (page text never). */
    private val logAll get() = appContext?.let { org.tucsoncommunity.kokoho.util.Prefs.sdrLogAll(it) } == true
    private fun logHeard(text: String) = org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: heard: $text")
    private val main =android.os.Handler(android.os.Looper.getMainLooper())
    /** "RTL-SDR" or "HackRF": the plugged-in device, for the status line. */
    @Volatile private var deviceLabel = "RTL-SDR"
    private val UNPLUGGED get() = "$deviceLabel unplugged"
    /** For the reading thread: stop now (scan stopped, unplugged, or a newer thread took over). */
    private val halted get() = stop || Thread.currentThread() !== worker
    /** [short] and [color]: the hardware card's graph, coloured by the scan whose turn it was. */
    enum class Mode(val label: String, val short: String, val color: Int) {
        SWEEP("radio sweep", "Sweep", 0xFF3D7BD9.toInt()), ADSB("ADS-B", "ADS-B", 0xFFE0A33A.toInt()),
        P25("P25", "P25", 0xFF9C5BD0.toInt())
    }
    /** What the SDR does; with more than one it takes turns ([turnMs]). */
    @Volatile var modes: Set<Mode> = setOf(Mode.SWEEP)
    /** How long each scan's turn lasts; 60 s when not set. */
    @Volatile var turnMs: Map<Mode, Long> = emptyMap()
    /** The scan whose turn it is now; null when none is ticked. */
    @Volatile var mode: Mode? = null; private set
    @Volatile private var turnEnd = 0L
    @Volatile private var turnStart = 0L
    /** Stay on activity: a scan that hears something keeps the SDR ([activity]). */
    @Volatile var stayOnActivity = false
    /** This turn was lengthened by [activity]. */
    @Volatile private var stayed = false
    /** A turn starts and [activity] lengthens it under this lock (activity can come from the service's thread). */
    private val turnLock = Any()
    /** The scans that get turns: P25 alone while a talkgroup is held ([p25Hold]). */
    internal val activeModesForTest: Set<Mode> get() = active
    private val active get() = when {
        p25Hold != null -> setOf(Mode.P25)
        else -> modes
    }
    /** [m] keeps the SDR while its turn is active. */
    private fun keeps(m: Mode) = mode == m && tuneHz == null && !reapplyNow &&
        m in active && (active.size == 1 || System.currentTimeMillis() < turnEnd)

    /** Bias-tee or frequency correction changed: applied by the worker between turns ([reapplyNow]: cut this one short). */
    @Volatile private var reapply = false
    @Volatile private var reapplyNow = false
    /** "vid:pid/serial" or "host:port": whose learned frequency correction to use. */
    @Volatile private var deviceKey = ""
    /** The USB dongle that last dropped off, "vid:pid", and when: back within [RESET_MS] means it reset itself. */
    @Volatile private var goneId: String? = null
    @Volatile private var goneAt = 0L
    /** When the dongle came back from a reset: its next statuses say so until it runs again. */
    @Volatile private var resetAt = 0L
    private val resetting get() = System.currentTimeMillis() - resetAt < 60_000L
    /** When the last resets happened, for advice once it keeps resetting. Main thread only. */
    private val resetTimes = ArrayDeque<Long>()
    /** The status line's start after a reset: plain, or with what to do once it keeps happening. */
    @Volatile private var resetSays = ""
    /** Where the waterfall was zoomed in (and listening) when the dongle dropped off: given back if it was only a reset. */
    @Volatile private var resetTune: Pair<Long, Boolean>? = null
    private var freqFix: FreqCorrection? = null
    private var freqFixes = 0
    private var biasOn = false
    /** The ADS-B gain and tracker, kept from one ADS-B turn to the next while the dongle stays open. */
    private var adsbGain = AdsbGain()
    private var adsbTracker = AdsbTracker()
    @Volatile private var lastAdsbCprHoldAtMs = 0L

    internal fun maybeExtendAdsbForCprLock(
        tracker: AdsbTracker,
        nowMs: Long,
        currentTurnEndMs: Long,
        lastHoldAtMs: Long,
        alreadyExtendedThisTurn: Boolean,
        multiMode: Boolean,
        sweepHeldByWaterfall: Boolean
    ): Pair<Long, Long>? {
        if (!multiMode || sweepHeldByWaterfall || alreadyExtendedThisTurn) return null
        if (nowMs < currentTurnEndMs) return null
        if (lastHoldAtMs > 0L && nowMs - lastHoldAtMs < ADSB_CPR_HOLD_COOLDOWN_MS) return null
        if (!tracker.hasPendingUnlocatedTacticalHex(nowMs)) return null
        return (nowMs + ADSB_CPR_HOLD_EXTEND_MS) to nowMs
    }

    /** Settings › bias-tee or frequency correction changed; [afterTyping]: a moment after the typing stops, not per key. */
    fun deviceSettingsChanged(afterTyping: Boolean = false) {
        main.removeCallbacks(reapplyLater)
        if (afterTyping) main.postDelayed(reapplyLater, 2_000L) else reapplyLater.run()
    }
    private val reapplyLater = Runnable { reapply = true; reapplyNow = true }

    /** On the worker thread: the bias-tee and frequency correction from Settings. [start]: the session's first time. */
    private fun applyDeviceSettings(sdr: SdrDevice, start: Boolean) {
        reapply = false; reapplyNow = false
        val c = appContext ?: return
        val bias = org.tucsoncommunity.kokoho.util.Prefs.sdrBiasTee(c)
        // Never touched unless asked: on some generic dongles GPIO 0 may be wired to something else.
        if (bias || biasOn) {
            val ok = sdr.setBiasTee(bias)
            biasOn = bias && ok
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: bias-tee ${if (!ok) "not supported by this SDR" else if (bias) "on" else "off"}")
        }
        val ppm = org.tucsoncommunity.kokoho.util.Prefs.sdrPpm(c, deviceKey)
        if (start || kotlin.math.abs(ppm - sdr.ppm) >= 0.01) {
            val changed = !start && kotlin.math.abs(ppm - sdr.ppm) >= 0.01
            sdr.ppm = ppm
            if (start && ppm != 0.0 || changed) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: frequency correction " + "%+.1f ppm".format(java.util.Locale.US, ppm))
            // Everything learned so far was heard through the old correction: learn it again.
            if (changed) { sweepWatch = null; p25Lock = null }
        }
        freqFix = if (org.tucsoncommunity.kokoho.util.Prefs.sdrPpmAuto(c) && freqFixes < MAX_FREQ_FIXES) FreqCorrection(sdr.ppm) else null
    }

    /** A P25 site said where its control channel is: one reading towards the frequency correction. */
    private fun learnFrequency(heardHz: Long, announcedHz: Long?) {
        val fix = freqFix ?: return
        val c = appContext ?: return
        val ppm = fix.add(heardHz, announcedHz ?: return) ?: return
        freqFix = null
        freqFixes++
        org.tucsoncommunity.kokoho.util.Prefs.setSdrPpm(c, ppm.toFloat(), deviceKey)
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: frequency correction learned from the P25 control channel: " +
            "%+.1f ppm (was %+.1f)".format(java.util.Locale.US, ppm, fix.appliedPpm))
        deviceSettingsChanged()
    }
    /** The scan after the current one, round the ticked ones. */
    private fun next(): Mode? = nextAfter(mode, active)
    private fun nextAfter(m: Mode?, active: Set<Mode>): Mode? =
        Mode.entries.filter { it in active }.let { l -> l.firstOrNull { it.ordinal > (m?.ordinal ?: -1) } ?: l.firstOrNull() }
    /** The dongle [backId] ("vid:pid") just plugged in is the one [goneId] that dropped off at [goneAt], moments ago. */
    /** The status line's start after a reset; from the second in a few minutes ([resets]), what to do about it. */
    internal fun resetLine(label: String, resets: Int, biasTee: Boolean) =
        if (resets < 2) "$label reset itself"
        else "$label keeps resetting: keep transmitters a few metres from the antenna" + (if (biasTee) ", and turn off the bias-tee if there's no LNA" else "")

    /** The status while the sample stream stalls; after [restarts] in a row, what to try. */
    internal fun stalledLine(restarts: Int, network: Boolean) = "no samples from the SDR · restarting it" +
        if (restarts < STALL_ADVICE) "" else if (network) " · check the network to the SDR" else " · try another USB cable or port, or a powered hub"

    internal fun resetBack(goneId: String?, goneAt: Long, backId: String, now: Long) = goneId == backId && now - goneAt in 0..RESET_MS

    internal fun pickTurn(held: Boolean, mode: Mode?, tuned: Boolean, resume: Mode?, active: Set<Mode>): Pair<Mode?, Mode?> =
        if (held) Mode.SWEEP to (if (mode != Mode.SWEEP) mode else resume)
        else ((resume ?: mode?.takeIf { tuned })?.takeIf { it in active } ?: nextAfter(mode, active)) to null
    /**
     * [m] heard something worth staying for (a P25 call, a police aircraft, a following car): with
     * [stayOnActivity], its turn runs on [STAY_MS] past now, up to [MAX_STAY_MS] from its start. Any thread.
     */
    fun activity(m: Mode) {
        synchronized(turnLock) {
            if (!stayOnActivity || mode != m || active.size < 2) return
            val end = stayUntil(turnEnd, turnStart, System.currentTimeMillis())
            if (end == turnEnd) return
            turnEnd = end
            if (stayed) return
            stayed = true
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: staying on ${m.label}: activity heard")
    }
    internal fun stayUntil(turnEnd: Long, turnStart: Long, now: Long) = maxOf(turnEnd, minOf(now + STAY_MS, turnStart + MAX_STAY_MS))
    /** " · ADS-B in 40 s" while taking turns, or " · holding talkgroup 1234", for the status line. */
    private fun turnNote(): String {
        p25Hold?.let { return " · holding talkgroup $it" }
        if (modes.size < 2) return ""
        val left = ((turnEnd - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
        return (if (stayed) " · staying for activity" else "") + " · ${next()?.label} in $left s"
    }
    /** P25: the control channel to go back to on its next turn, and the system the talkgroup list is for. */
    private var p25Hunt: P25Hunt? = null
    private var p25Lock: P25Hunt.Lock? = null
    private var p25Nac: Int? = null
    /** Control-channel messages decoded since the app started. */
    @Volatile var p25Messages = 0L; private set
    /** Talkgroups and calls heard on the current control channel. */
    val p25Log = P25Log()
    /** A call started on this talkgroup (the service alerts on watched ones). */
    @Volatile var onP25Call: ((Int) -> Unit)? = null
    /** Settings › RTL-SDR radio: after a call starts, briefly listen where its radio transmits (the site's input). */
    @Volatile var p25Inputs = false
    /** A call's radio heard on the input: [snrDb] above the noise, so close to you (the call, its input frequency). */
    @Volatile var onP25Input: ((P25History.Call, Long, Int) -> Unit)? = null
    /** A radio heard calling the site on the control channel's input, nobody talking: who, how strong, its talkgroup if known. */
    @Volatile var onP25Nearby: ((P25Tsbk.Inbound, Int, Int?) -> Unit)? = null
    /** Decoded Motorola LRRP GPS position from a P25 radio ([P25Pdu]): (position, channelHz, nac). */
    @Volatile var onP25Position: ((P25Tsbk.Position, Long?, Int?) -> Unit)? = null
    /** Settings › RTL-SDR radio: save the radio signal of clear calls ([P25Record]). */
    @Volatile var p25Record = false
    /** Settings › RTL-SDR radio › Save played calls: each P25 call and sweep transmission played is kept ([P25Record.speechFiles]). */
    @Volatile var saveCalls = true
    /** Settings › Listen to P25 voice: which clear calls to play live ([P25Follow]). */
    enum class Listen { OFF, WATCHED, ALL }
    @Volatile var p25Listen = Listen.OFF
    /** Settings › Radio sweep › Play voice transmissions: a new transmission is tuned to and played until it goes quiet. */
    @Volatile var sweepListen = false
    /** Settings › Radio sweep › Record voice transmissions: followed the same way and saved, played aloud only with [sweepListen]. */
    @Volatile var sweepRecord = false
    /** The watched talkgroups (Settings › Watch these talkgroups). */
    @Volatile var p25Watched = P25Log.Watched()
    /** P25 talkgroups › long-press › Priority: their calls play first, and cut a call of another talkgroup that is playing. */
    @Volatile var p25Priority: Set<Int> = emptySet()
    /** P25 talkgroups › long-press › Never play: their calls are listed and alerted on, never played (unless held). */
    @Volatile var p25Lockout: Set<Int> = emptySet()
    /** A priority talkgroup whose call cut the one playing: followed when the control channel names its channel again, for a few seconds. */
    private var p25Wanted: Pair<Int, Long>? = null

    /** [tg] is watched, or is a patch carrying a watched talkgroup. */
    private fun p25IsWatched(tg: Int?) = tg in p25Watched || p25Log.members(tg).any { it in p25Watched }
    /** [tg] is a priority, or is a patch carrying one. */
    private fun p25IsPriority(tg: Int?) = tg != null && (tg in p25Priority || p25Log.members(tg).any { it in p25Priority })
    /** Never played: the talkgroup, or every talkgroup of the patch. */
    private fun p25LockedOut(tg: Int?) = tg != null && (tg in p25Lockout || p25Log.members(tg).let { m -> m.isNotEmpty() && m.all { it in p25Lockout } })

    /** P25 talkgroups › Mute: no call is played, the SDR stays on the control channel. */
    @Volatile var p25Mute = false
    /**
     * P25 talkgroups › Hold: only this talkgroup's clear calls play (whatever Listen is set to, with no length limit),
     * the SDR stays on P25 (no sweep or ADS-B turns), and recordings pause; the input check stays on for its calls.
     * Until released (null) or scanning stops.
     */
    @Volatile var p25Hold: Int? = null
        set(tg) {
            field = tg
            if (tg != null) onAircraft?.invoke(emptyList(), emptyList()) // no ADS-B while held
        }
    /** The call playing now (the P25 screen marks it), or null. */
    @Volatile var p25Playing: P25History.Call? = null; private set
    private var speaker: android.media.AudioTrack? = null
    /**
     * The waterfall screen zoomed in: hold this frequency instead of sweeping (or receiving ADS-B),
     * until set back to null. Picked up within a chunk.
     */
    @Volatile var tuneHz: Long? = null
    /** The waterfall's Listen: play [tuneHz] through the speaker ([AudioDemod]) while it's held. */
    @Volatile var listen = false

    /** Learned channels for the sweep, kept while the waterfall zooms in and out (new per device). */
    private var sweepWatch: RadioWatch? = null
    /** An SDR is plugged in and being read. */
    val running: Boolean get() = runningDevice != null
    /** Where you are (latitude, longitude), to drop impossible aircraft positions. */
    @Volatile var location: (() -> Pair<Double, Double>?)? = null
    /** Aircraft with a position, and addresses heard without one, every couple of seconds in ADS-B mode. */
    @Volatile var onAircraft: ((List<org.tucsoncommunity.kokoho.online.PoliceAircraft.Plane>, List<String>) -> Unit)? = null
    /** Sparing TPMS callback: silent corroboration and post-verification agent chassis matching only. */
    @Volatile var onTpms: ((Tpms.Reading, Double) -> Unit)? = null
    /** True when moving (>= ~10 mph) or when corroborated agent TPMS signatures exist to watch for. */
    @Volatile var shouldOpportunisticTpmsProbe: (() -> Boolean)? = null
    /** Live kinematic and TPMS watchlist context for [org.tucsoncommunity.kokoho.capture.ScanScheduler]. */
    @Volatile var kinematicProvider: (() -> org.tucsoncommunity.kokoho.capture.KinematicContext)? = null
    /** Live Hub ADS-B feed liveness check (intermittent 1090 MHz ADS-B still runs online and accelerates when stale or in All-Aircraft mode). */
    @Volatile var hubAdsbOnlineProvider: ((Long) -> Boolean)? = null
    /** Live All-Aircraft map mode check (accelerates local 1090 MHz ADS-B slices when enabled). */
    @Volatile var allAircraftModeProvider: (() -> Boolean)? = null
    @Volatile private var lastIntermittentAdsbSliceMs = 0L

    private val schedulerLock = Any()
    private var schedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.SchedulerState()

    fun submitCorroboratedVehicleCue(entityKey: String, nowMs: Long = System.currentTimeMillis()) {
        val kin = resolveKinematicContext()
        synchronized(schedulerLock) {
            schedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.submitCue(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = schedulerState,
                cue = org.tucsoncommunity.kokoho.capture.ScanCue.CorroboratedVehicleCue(entityKey),
                sensorHealth = org.tucsoncommunity.kokoho.capture.SensorContext(sdrCount = activeSdrCount.coerceAtLeast(1)),
                kinematicState = kin,
                nowMs = nowMs
            )
        }
    }

    fun recordNonOwnTpmsWheel(wheelId: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(schedulerLock) {
            schedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.recordHarvestedTpmsWheel(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = schedulerState,
                wheelId = wheelId,
                nowMs = nowMs
            )
        }
    }

    fun requestTpmsHarvest(nowMs: Long = System.currentTimeMillis()) {
        submitCorroboratedVehicleCue("vehicle_corroborated", nowMs)
    }

    private fun resolveKinematicContext(): org.tucsoncommunity.kokoho.capture.KinematicContext {
        kinematicProvider?.invoke()?.let { return it }
        val opportunistic = shouldOpportunisticTpmsProbe?.invoke() == true
        return org.tucsoncommunity.kokoho.capture.KinematicContext(
            speedMph = if (opportunistic) 15.0 else 0.0,
            hasVerifiedAgentTpmsWatchlist = opportunistic
        )
    }

    private fun isHubAdsbOnline(nowMs: Long): Boolean =
        hubAdsbOnlineProvider?.invoke(nowMs)
            ?: org.tucsoncommunity.kokoho.posture.KokohoHubClient.isAdsbFeedOnline(nowMs)

    fun isSdr(d: UsbDevice) = RtlSdr.isRtlSdr(d.vendorId, d.productId) || HackRf.isHackRf(d.vendorId, d.productId)
    fun labelOf(d: UsbDevice) = if (HackRf.isHackRf(d.vendorId, d.productId)) "HackRF" else "RTL-SDR"

    private var attachGraceRunnable: Runnable? = null
    private var staggeredConnectRunnable: Runnable? = null
    @Volatile
    private var lastStaggerCompletedAtMs: Long = 0L
    private const val STAGGER_COOLDOWN_MS = 5_000L

    internal fun computeUsbBringUpStaggerDelayMs(
        nowMs: Long,
        lastWifiBringUpAtMs: Long,
        wifiAdapterPresentOnBus: Boolean,
        wifiAlreadyStreaming: Boolean,
        lastStaggerCompletedAtMs: Long
    ): Long {
        if (lastStaggerCompletedAtMs > 0L && (nowMs - lastStaggerCompletedAtMs) in 0L..STAGGER_COOLDOWN_MS) {
            return 0L
        }
        val staggerMs = org.tucsoncommunity.kokoho.usb.UsbWifi.USB_HUB_BRINGUP_STAGGER_MS
        if (lastWifiBringUpAtMs > 0L && (nowMs - lastWifiBringUpAtMs) in 0L until staggerMs) {
            return staggerMs - (nowMs - lastWifiBringUpAtMs)
        }
        if (wifiAdapterPresentOnBus && !wifiAlreadyStreaming && lastWifiBringUpAtMs == 0L) {
            return staggerMs
        }
        return 0L
    }

    private fun cancelPendingStaggeredConnect() {
        staggeredConnectRunnable?.let { main.removeCallbacks(it) }
        staggeredConnectRunnable = null
    }
    private val promptedDeviceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val stallReconnectByDevice =
        java.util.concurrent.ConcurrentHashMap<String, org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker>()
    @Volatile
    private var pendingStallReconnect: Pair<String, org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker.ReconnectDecision>? = null
    @Volatile
    private var stallReconnectExhaustedDevice: String? = null

    private fun stallTrackerFor(deviceName: String) =
        stallReconnectByDevice.computeIfAbsent(deviceName) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker()
        }

    private fun handleUsbSdrStallEscalation(deviceName: String, stallCount: Int): Boolean {
        if (deviceName.startsWith(NET) || gone(deviceName) || stallCount < org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker.STALL_THRESHOLD) {
            return false
        }
        val decision = stallTrackerFor(deviceName).onStall(stallCountOverride = stallCount)
        if (decision != null) {
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                "$deviceLabel: repeated RX stall (#$stallCount) without detach - graduated soft reconnect attempt ${decision.attempt}/${decision.maxAttempts} in ${decision.delayMs / 1000} s"
            )
            pendingStallReconnect = deviceName to decision
            if (!halted) {
                status = "$deviceLabel · reconnecting (${decision.attempt}/${decision.maxAttempts})..."
            }
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrReconnecting(deviceName, decision.attempt)
            return true
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
            "$deviceLabel: repeated RX stall (#$stallCount) exhausted graduated reconnect attempts (3/3) - marking dropped"
        )
        stallReconnectExhaustedDevice = deviceName
        return true
    }

    private fun cancelPendingAttachGrace() {
        attachGraceRunnable?.let { main.removeCallbacks(it) }
        attachGraceRunnable = null
    }

    /** Tries the plugged-in SDR dongles again (explicit user action). */
    @Synchronized
    fun retry(context: Context) {
        val app = context.applicationContext
        appContext = app
        promptedDeviceNames.clear()
        stallReconnectByDevice.clear()
        pendingStallReconnect = null
        stallReconnectExhaustedDevice = null
        connect(app, ask = true)
        reconcileUsbBus(app)
    }

    /**
     * Reconciles the physical Android USB bus against active SDR sessions:
     * - Supported dongle present + permission granted + not running -> auto-mounts immediately.
     * - Supported dongle present + missing permission -> reports honest degraded state and prompts at most once per deviceName.
     * - No supported dongle on bus + no active session -> reports standby cleanly.
     */
    @Synchronized
    fun reconcileUsbBus(context: Context) {
        val app = context.applicationContext
        appContext = app
        val mgr = app.getSystemService(UsbManager::class.java)
        if (mgr != null) usb = mgr
        val all: List<UsbDevice> = runCatching { mgr?.deviceList?.values?.toList() }.getOrNull().orEmpty()
        val saved = org.tucsoncommunity.kokoho.util.Prefs.usbPick(app, org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR.key)
        val candidates = org.tucsoncommunity.kokoho.usb.UsbPick.candidates(org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR, all)
        val wanted = if (saved == null) candidates else candidates.filter { org.tucsoncommunity.kokoho.usb.UsbPick.id(it) == saved }
        val presentNames = wanted.mapTo(HashSet()) { it.deviceName }
        promptedDeviceNames.removeIf { it !in presentNames }
        stallReconnectByDevice.keys.removeIf { it !in presentNames }

        val activeUsbNames = HashSet<String>().apply {
            runningDevice?.takeIf { !it.startsWith(NET) }?.let { add(it) }
            tpmsRx2?.first?.let { add(it) }
            voiceRx?.first?.let { add(it) }
        }

        if (wanted.isEmpty()) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrBusObserved(
                attachedCount = 0,
                missingPermissionCount = 0,
                activeCount = activeUsbNames.size
            )
            return
        }

        var missingPerm = 0
        var shouldAutoMount = false
        var firstPromptDevice: UsbDevice? = null
        for (d in wanted) {
            val isRunning = d.deviceName in activeUsbNames
            val hasPerm = runCatching { mgr?.hasPermission(d) == true }.getOrDefault(false)
            if (hasPerm) {
                promptedDeviceNames.remove(d.deviceName)
                if (!isRunning) shouldAutoMount = true
            } else {
                missingPerm++
                if (!isRunning && firstPromptDevice == null && d.deviceName !in promptedDeviceNames) {
                    firstPromptDevice = d
                }
            }
        }

        if (shouldAutoMount && (onEvent != null || receiver != null)) {
            connect(app, ask = false)
        }

        if (firstPromptDevice != null && mgr != null) {
            promptedDeviceNames.add(firstPromptDevice.deviceName)
            deviceLabel = labelOf(firstPromptDevice)
            status = "Attached - USB permission needed"
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                "%04x:%04x ($deviceLabel) attached on USB bus - requesting USB access once".format(
                    firstPromptDevice.vendorId,
                    firstPromptDevice.productId
                )
            )
            val pi = PendingIntent.getBroadcast(
                app,
                2,
                Intent(ACTION_PERMISSION).setPackage(app.packageName),
                PendingIntent.FLAG_MUTABLE
            )
            runCatching { mgr.requestPermission(firstPromptDevice, pi) }
        } else if (missingPerm > 0 && activeUsbNames.isEmpty()) {
            status = "Attached - USB permission needed"
        }

        val updatedActiveCount = (if (runningDevice != null && !runningDevice!!.startsWith(NET)) 1 else 0) +
            (if (tpmsRx2 != null) 1 else 0) +
            (if (voiceRx != null) 1 else 0)
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrBusObserved(
            attachedCount = wanted.size,
            missingPermissionCount = missingPerm,
            activeCount = updatedActiveCount
        )
    }

    @Synchronized
    fun start(context: Context, events: (RadioWatch.Event) -> Unit) {
        val app = context.applicationContext
        appContext = app
        org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.attachContext(app)
        onEvent = events
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        // Just plugged in: Android's "Open Kokoho?" prompt comes first; ask ourselves only if it didn't help.
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            if (!org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning ||
                                org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
                            ) return
                            deviceOf(intent)?.let { d ->
                                if (resetBack(goneId, goneAt, "%04x:%04x".format(d.vendorId, d.productId), System.currentTimeMillis())) {
                                    resetAt = System.currentTimeMillis(); goneId = null
                                    resetTimes.addLast(resetAt)
                                    while (resetAt - resetTimes.first() > RESET_ADVICE_MS) resetTimes.removeFirst()
                                    resetSays = resetLine(deviceLabel, resetTimes.size, appContext?.let { org.tucsoncommunity.kokoho.util.Prefs.sdrBiasTee(it) } == true)
                                    // Still zoomed in (the screen stayed open): the run picks it up again, nothing to give back.
                                    if (tuneHz != null) resetTune = null
                                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel dropped off USB and came back: it reset itself (a strong signal close to the antenna, or a power dip) - reconnecting")
                                    if (resetTimes.size > 1) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$resetSays (${resetTimes.size} resets in a few minutes)")
                                    status = "$resetSays · reconnecting…"
                                }
                            }
                            connect(app, ask = false)
                            cancelPendingAttachGrace()
                            val graceTask = Runnable {
                                attachGraceRunnable = null
                                if (receiver != null &&
                                    org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning &&
                                    !org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
                                ) {
                                    connect(app)
                                }
                            }
                            attachGraceRunnable = graceTask
                            main.postDelayed(graceTask, org.tucsoncommunity.kokoho.usb.UsbAttachActivity.ATTACH_GRACE_MS)
                        }
                        ACTION_PERMISSION, org.tucsoncommunity.kokoho.usb.UsbAttachActivity.ACTION_READY -> {
                            if (!org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning ||
                                org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
                            ) return
                            connect(app)
                        }
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            val d = deviceOf(intent)
                            if (d != null) {
                                promptedDeviceNames.remove(d.deviceName)
                                stallReconnectByDevice.remove(d.deviceName)
                                if (pendingStallReconnect?.first == d.deviceName) pendingStallReconnect = null
                                if (stallReconnectExhaustedDevice == d.deviceName) stallReconnectExhaustedDevice = null
                            }
                            if (d != null && d.deviceName == runningDevice) {
                                org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbDropped("sdr:${d.deviceName}", "detached", app)
                                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                                    context = app,
                                    deviceName = d.deviceName,
                                    reason = "detached",
                                    unexpectedDrop = true
                                )
                                droppedOff(); halt(UNPLUGGED); clearUnpluggedSoon()
                            } else if (d != null && d.deviceName == tpmsRx2?.first) {
                                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                                    context = app,
                                    deviceName = d.deviceName,
                                    reason = "rx2_detached",
                                    unexpectedDrop = true
                                )
                                tpmsRx2 = null
                            } else {
                                reconcileUsbBus(app)
                            }
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(app, r, IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
                addAction(org.tucsoncommunity.kokoho.usb.UsbAttachActivity.ACTION_READY)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
        connect(app)
    }

    fun isRunning(): Boolean = !stop && runningDevice != null

    @Synchronized
    fun stop(context: Context) {
        cancelPendingAttachGrace()
        cancelPendingStaggeredConnect()
        lastStaggerCompletedAtMs = 0L
        runCatching { main.removeCallbacksAndMessages(null) }
        promptedDeviceNames.clear()
        stallReconnectByDevice.clear()
        pendingStallReconnect = null
        stallReconnectExhaustedDevice = null
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        runningDevice?.takeIf { !it.startsWith(NET) }?.let { devName ->
            org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbStopped("sdr:$devName")
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                context = context,
                deviceName = devName,
                reason = "stopped",
                unexpectedDrop = false
            )
        }
        tpmsRx2?.first?.let { devName ->
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                context = context,
                deviceName = devName,
                reason = "stopped",
                unexpectedDrop = false
            )
        }
        tpmsRx2 = null
        halt("")
        onEvent = null
        onP25Position = null
        onP25Nearby = null
        onP25Input = null
        tuneHz = null
        listen = false
        p25Hold = null
    }

    @Synchronized
    private fun halt(newStatus: String) {
        stop = true
        worker = null
        runningDevice = null
        status = newStatus
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.onSdrDisconnected()
    }

    /** The running USB dongle just went away: remembered, to tell a reset (back at once) from an unplug. */
    private fun droppedOff() { goneId = deviceKey.substringBefore('/'); goneAt = System.currentTimeMillis(); resetTune = tuneHz?.let { it to listen } }

    /** The waterfall screen is closing (Android's USB prompt after a reset can close it): keep its frequency for [screenOpened]. */
    fun screenClosed() { if (resetting) tuneHz?.let { resetTune = it to listen } }

    /** The waterfall screen is open: back on the frequency it held before the dongle reset itself. */
    fun screenOpened() {
        val back = resetTune?.takeIf { resetting && tuneHz == null }
        resetTune = null
        if (back == null) return
        tuneHz = back.first; listen = back.second
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: back on " + "%.4f MHz".format(java.util.Locale.US, back.first / 1e6) + " after the reset")
    }

    /** "RTL-SDR unplugged" stays a little, then leaves the hardware status (unless it came back). */
    private fun clearUnpluggedSoon() = main.postDelayed({ if (status == UNPLUGGED) status = "" }, 15_000L)

    /** Whether the dongle [name] is no longer plugged in (no unplug notice needed). A network SDR never is: its socket says when it's lost. */
    private fun gone(name: String): Boolean = !name.startsWith(NET) &&
        runCatching { usb?.deviceList?.values?.none { it.deviceName == name } }.getOrNull() == true

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /** [ask]: false right after a plug-in, while Android's own prompt may still give access. */
    @Synchronized
    private fun connect(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        usb = mgr
        val all = runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList())
        val d = org.tucsoncommunity.kokoho.usb.UsbPick.pick(context, org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR, all)
        runningDevice?.let { name ->
            if (name.startsWith(NET)) {
                if (d == null) return
                // A plugged-in SDR takes over from the network one.
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: a USB SDR is plugged in - using it instead")
                halt("")
            } else {
                if (!gone(name)) { connectVoice(context, mgr, all, name); return }
                // Unplugged without the system saying so: let that one go so the dongle can start again.
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: $name is gone - starting over")
                halt("")
            }
        }
        if (d == null) {
            val net = RtlTcp.parse(org.tucsoncommunity.kokoho.util.Prefs.networkSdr(context))
            if (net != null) connectNet(net.first, net.second)
            else org.tucsoncommunity.kokoho.usb.UsbPick.waitingFor(context, org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR, all)?.let {
                status = "SDR: waiting for $it, picked in Settings"
            }
            return
        }
        deviceLabel = labelOf(d)
        if (!mgr.hasPermission(d)) {
            status = if (resetting) "$resetSays - allow USB access on the prompt to reconnect"
                else "Attached - USB permission needed"
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrBusObserved(
                attachedCount = org.tucsoncommunity.kokoho.usb.UsbPick.candidates(org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR, all).size,
                missingPermissionCount = 1,
                activeCount = 0
            )
            if (!ask || d.deviceName in promptedDeviceNames) return
            promptedDeviceNames.add(d.deviceName)
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("%04x:%04x ($deviceLabel) plugged in - asking for USB access".format(d.vendorId, d.productId))
            val pi = PendingIntent.getBroadcast(context, 2, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
            runCatching { mgr.requestPermission(d, pi) }
            return
        }
        promptedDeviceNames.remove(d.deviceName)
        val nowMs = System.currentTimeMillis()
        val wifiPresentOnBus = all.any { org.tucsoncommunity.kokoho.usb.UsbWifi.chipOf(it) != null }
        val staggerDelayMs = computeUsbBringUpStaggerDelayMs(
            nowMs = nowMs,
            lastWifiBringUpAtMs = org.tucsoncommunity.kokoho.usb.UsbWifi.lastBringUpStartedAtMs,
            wifiAdapterPresentOnBus = wifiPresentOnBus,
            wifiAlreadyStreaming = org.tucsoncommunity.kokoho.usb.UsbWifi.hasStreamingAdapter(),
            lastStaggerCompletedAtMs = lastStaggerCompletedAtMs
        )
        if (staggerDelayMs > 0L) {
            val app = context.applicationContext
            cancelPendingStaggeredConnect()
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                "$deviceLabel: deferring USB bring-up by ${staggerDelayMs} ms while USB WiFi initializes"
            )
            status = "$deviceLabel · staggering USB hub bring-up..."
            val task = Runnable {
                staggeredConnectRunnable = null
                lastStaggerCompletedAtMs = System.currentTimeMillis()
                if (receiver != null &&
                    org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning &&
                    !org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
                ) {
                    connect(app, ask = ask)
                }
            }
            staggeredConnectRunnable = task
            main.postDelayed(task, staggerDelayMs)
            return
        }
        val conn = mgr.openDevice(d) ?: run { status = "$deviceLabel: couldn't open it"; return }
        deviceKey = "%04x:%04x/%s".format(d.vendorId, d.productId, runCatching { d.serialNumber }.getOrNull().orEmpty())
        launch(d.deviceName, "%04x:%04x".format(d.vendorId, d.productId), { conn.close() }) { device(conn, d) }
        connectVoice(context, mgr, all, d.deviceName)
    }

    private fun device(conn: android.hardware.usb.UsbDeviceConnection, d: UsbDevice): SdrDevice =
        if (HackRf.isHackRf(d.vendorId, d.productId)) HackRf(conn, d, org.tucsoncommunity.kokoho.util.HwLogs.sdr::log) else RtlSdr(conn, d, org.tucsoncommunity.kokoho.util.HwLogs.sdr::log)

    /** P25 voice wanted from a second SDR: P25 on, and calls to play. */
    private fun voiceWanted() = Mode.P25 in modes && (p25Listen != Listen.OFF || p25Hold != null)

    /**
     * Secondary SDR role assignment:
     * - When P25 voice listening is enabled, assigns RX2 to P25 voice calls.
     * - Otherwise automatically activates dual-SDR split: RX2 continuously alternates 433.92 / 315 MHz TPMS
     *   while RX1 stays 100% dedicated to tactical patrol (799-815 / VHF / UHF).
     */
    private fun connectVoice(context: Context, mgr: UsbManager, all: List<UsbDevice>, first: String) {
        val x = org.tucsoncommunity.kokoho.usb.UsbPick.candidates(org.tucsoncommunity.kokoho.usb.UsbPick.Kind.SDR, all)
            .firstOrNull { it.deviceName != first } ?: return
        if (voiceWanted()) {
            if (voiceRx != null) return
            if (!mgr.hasPermission(x)) {
                if (x.deviceName !in promptedDeviceNames) {
                    promptedDeviceNames.add(x.deviceName)
                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: a second ${labelOf(x)} is plugged in - asking for USB access")
                    val pi = PendingIntent.getBroadcast(context, 3, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
                    runCatching { mgr.requestPermission(x, pi) }
                }
                return
            }
            promptedDeviceNames.remove(x.deviceName)
            val conn = mgr.openDevice(x) ?: run { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: couldn't open the second ${labelOf(x)} - the first one plays calls"); return }
            launchVoice(x, conn)
            return
        }
        if (tpmsRx2 != null || onTpms == null) return
        if (!mgr.hasPermission(x)) {
            if (x.deviceName !in promptedDeviceNames) {
                promptedDeviceNames.add(x.deviceName)
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("Dual-SDR TPMS: a second ${labelOf(x)} is plugged in - asking for USB access")
                val pi = PendingIntent.getBroadcast(context, 3, Intent(ACTION_PERMISSION).setPackage(context.packageName), PendingIntent.FLAG_MUTABLE)
                runCatching { mgr.requestPermission(x, pi) }
            }
            return
        }
        promptedDeviceNames.remove(x.deviceName)
        val conn = mgr.openDevice(x) ?: return
        launchTpmsRx2(x, conn)
    }

    /** Dual-SDR automatic split: SDR #2 continuously alternates 433.92 MHz and 315 MHz TPMS slices. */
    private fun launchTpmsRx2(d: UsbDevice, conn: android.hardware.usb.UsbDeviceConnection) {
        val name = d.deviceName
        val lbl = labelOf(d)
        val t = Thread({
            val me = Thread.currentThread()
            val policy = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT.sdr
            val freqs = longArrayOf(policy.tpmsFreq433Hz, policy.tpmsFreq315Hz)
            var idx = 0
            try {
                val sdr = device(conn, d)
                if (!sdr.open()) return@Thread
                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrConnected(name, "$lbl RX2 (TPMS)")
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("Dual-SDR split active: RX2 ($lbl) continuously alternating 433.92 / 315 MHz TPMS")
                val quit = { stop || tpmsRx2?.second !== me || sdr.lost || voiceWanted() || gone(name) }
                while (!quit()) {
                    val cb = onTpms ?: break
                    val hz = freqs[idx % freqs.size]
                    idx++
                    org.tucsoncommunity.kokoho.capture.SdrSliceExecutor.runTpmsSlice(
                        sdr = sdr,
                        deviceName = name,
                        deviceLabel = "$lbl RX2",
                        freqHz = hz,
                        dwellMs = policy.dualSdrSecondaryTpmsSliceMs,
                        sweepSampleRate = SAMPLE_RATE,
                        sweepGainTenths = GAIN_TENTHS_DB,
                        streamXferBytes = STREAM_XFER,
                        shouldContinue = { !quit() },
                        isDeviceGone = { gone(name) },
                        onReading = cb,
                        restoreSweepAfter = false,
                        logAll = logAll
                    )
                }
                if (!sdr.lost && !gone(name)) sdr.close()
            } catch (e: Exception) {
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("Dual-SDR TPMS RX2 failed: ${org.tucsoncommunity.kokoho.util.HwLog.describe(e)}")
            } finally {
                runCatching { conn.close() }
                if (tpmsRx2?.second === me) tpmsRx2 = null
                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                    context = appContext,
                    deviceName = name,
                    reason = if (stop) "stopped" else "rx2_ended",
                    unexpectedDrop = !stop
                )
            }
        }, "sdr-tpms-rx2")
        tpmsRx2 = name to t
        t.start()
    }

    /**
     * The second SDR waits for a call the first one hands it from the control channel ([voiceNext]) and plays it ([followCall]):
     * the control channel isn't left, so no grant is missed meanwhile and a priority call can cut in at once.
     * Gone (unplugged, failed, not wanted): the first one plays calls again.
     */
    private fun launchVoice(d: UsbDevice, conn: android.hardware.usb.UsbDeviceConnection) {
        val name = d.deviceName
        val t = Thread({
            val me = Thread.currentThread()
            var out: android.media.AudioTrack? = null
            var played = 0
            try {
                val sdr = device(conn, d)
                if (!sdr.open()) { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: RX2 (${labelOf(d)}) couldn't start (see the USB log) - the first SDR plays calls"); return@Thread }
                sdr.setSampleRate(P25Demod.SAMPLE_RATE); sdr.setGain(GAIN_TENTHS_DB)
                out = newSpeaker()
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: RX2 (${labelOf(d)}) plays calls, the first SDR stays on the control channel")
                val quit = { stop || voiceRx?.second !== me || sdr.lost || !voiceWanted() || gone(name) }
                while (!quit()) {
                    val call = voiceNext.getAndSet(null)
                    if (call == null) { Thread.sleep(50); continue }
                    if (System.currentTimeMillis() - call.time > VOICE_STALE_MS) continue
                    voiceBusy = true
                    try { if (followCall(sdr, call, quit, "RX2", out)) played++ } finally { voiceBusy = false }
                }
                if (!sdr.lost && !gone(name)) sdr.close()
            } catch (e: Exception) {
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: RX2 failed: ${org.tucsoncommunity.kokoho.util.HwLog.describe(e)}")
            } finally {
                voiceBusy = false; voiceNext.set(null)
                runCatching { out?.release() }
                runCatching { conn.close() }
                if (voiceRx?.second === me) voiceRx = null
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("P25 voice: RX2 stopped after $played calls played - the first SDR plays calls again")
            }
        }, "p25-voice")
        voiceRx = name to t
        t.start()
    }

    /** Listen to P25 voice or the scans changed: a second SDR starts playing calls (or stops on its own). No new access prompt for the first. */
    fun voiceSettingsChanged() {
        synchronized(this) {
            val name = runningDevice ?: return
            val c = appContext ?: return
            val mgr = usb ?: return
            if (receiver == null || name.startsWith(NET) || gone(name)) return
            connectVoice(c, mgr, runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList()), name)
        }
    }

    /** Settings › Network SDR: an rtl_tcp server, used while no USB SDR is plugged in. */
    private fun connectNet(host: String, port: Int) {
        deviceLabel = "Network SDR · $host"
        deviceKey = "$host:$port"
        launch("$NET$host:$port", "$host:$port", {}) { RtlTcp(host, port, org.tucsoncommunity.kokoho.util.HwLogs.sdr::log) }
    }

    /** Settings › Network SDR changed: a moment after the typing stops, drop the old server and try the new one. */
    fun networkChanged() {
        main.removeCallbacks(reconnectNet)
        main.postDelayed(reconnectNet, 2_000L)
    }
    private val reconnectNet = Runnable {
        synchronized(this) {
            if (runningDevice?.startsWith(NET) == true) halt("")
            if (receiver != null) appContext?.let { connect(it) }
        }
    }

    /** Reads [name] on a new thread made by [open]; [release] frees it once the thread is done. */
    private fun launch(name: String, intro: String, release: () -> Unit, open: () -> SdrDevice) {
        runningDevice = name
        stop = false
        val net = name.startsWith(NET)
        // Only a USB dongle resets itself: a network SDR starting in the minute after says what it is.
        status = if (resetting && !net) "$resetSays · reconnecting…" else "$deviceLabel · starting…"
        val previous = lastWorker
        val t = Thread({
            // A quick stop and start: the last session puts the dongle to sleep as it ends (tuner standby, demodulator
            // off). Let it finish first, or that lands in the middle of this session's start.
            runCatching { previous?.join(3_000) }
            val sdr = open()
            val result = runCatching { run(sdr, name, intro) }
            val failure = result.exceptionOrNull()
            if (net) sdr.close()
            runCatching { release() }
            synchronized(this) {
                if (worker !== Thread.currentThread()) return@synchronized
                worker = null
                runningDevice = null
                val stallReconnect = pendingStallReconnect?.takeIf { it.first == name }
                val stallExhausted = stallReconnectExhaustedDevice == name
                if (stallReconnect != null) {
                    pendingStallReconnect = null
                    val decision = stallReconnect.second
                    status = "$deviceLabel · reconnecting (${decision.attempt}/${decision.maxAttempts})..."
                    appContext?.let { ctx ->
                        main.postDelayed({ if (receiver != null) connect(ctx, ask = false) }, decision.delayMs)
                    }
                    return@synchronized
                }
                if (stallExhausted) {
                    stallReconnectExhaustedDevice = null
                    org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbDropped("sdr:$name", "rx_stall_exhausted", appContext)
                    org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                        context = appContext,
                        deviceName = name,
                        reason = "rx_stall_exhausted",
                        unexpectedDrop = true
                    )
                    status = "$deviceLabel stalled - replug or tap Sensor Health to retry"
                    org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.onSdrDisconnected()
                    return@synchronized
                }
                // Never leave the last "live" line behind: unplugged, failed, or just stopped answering.
                if (gone(name) || result.getOrNull() == true) {
                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ${if (net) "can't reach it" else "unplugged or not answering"}")
                    if (!net) {
                        org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbDropped("sdr:$name", "lost_or_stalled", appContext)
                        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrDisconnected(
                            context = appContext,
                            deviceName = name,
                            reason = "lost_or_stalled",
                            unexpectedDrop = true
                        )
                        droppedOff()
                    }
                    status = if (net) "$deviceLabel: " + ((sdr as? RtlTcp)?.why?.let { "can't connect, $it" } ?: "connection lost") + ", retrying" else UNPLUGGED
                    org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.onSdrDisconnected()
                    if (!net) clearUnpluggedSoon()
                    // Plugged back in (it gets a new name), only stuck, or the network server may be back: try again shortly.
                    appContext?.let { main.postDelayed({ if (receiver != null) connect(it) }, if (net) NET_RETRY_MS else 3_000L) }
                } else if (failure != null) {
                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel stopped: ${org.tucsoncommunity.kokoho.util.HwLog.describe(failure)}")
                    status = "$deviceLabel stopped: ${failure.message ?: "unknown error"} · trying again in ${ERROR_RETRY_MS / 1000} s"
                    appContext?.let { main.postDelayed({ if (receiver != null) connect(it) }, ERROR_RETRY_MS) }
                }
            }
        }, "rtl-sdr")
        lastWorker = t
        worker = t
        t.start()
    }

    /** Reads until stopped; true when it ended because the dongle went away (unplugged or not answering). */
    private fun run(sdr: SdrDevice, name: String, intro: String): Boolean {
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("=== $deviceLabel radio activity watch ($intro) ===")
        if (!sdr.open()) {
            if (sdr.lost || gone(name)) return true
            // Control transfers failing: the dongle is stuck (seen after a strong signal), not an unknown tuner.
            status = if (sdr is HackRf) "HackRF: couldn't start it (see the USB log)"
                else if (sdr.ctlErrors > 0) "$deviceLabel isn't answering. Unplug it and plug it back in"
                else "RTL-SDR: this tuner isn't supported yet (R820T / R820T2 / R860 / R828D only)"
            return false
        }
        if (!name.startsWith(NET)) {
            org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbConnected("sdr:$name", appContext)
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrConnected(name, deviceLabel)
        }
        sweepWatch = null; p25Hunt = null; p25Lock = null
        biasOn = false; freqFixes = 0; adsbGain = AdsbGain(); adsbTracker = AdsbTracker(); lastAdsbCprHoldAtMs = 0L
        applyDeviceSettings(sdr, start = true)
        var tuned = false
        var resume: Mode? = null
        while (!halted && !sdr.lost && !gone(name) && pendingStallReconnect?.first != name && stallReconnectExhaustedDevice != name) {
            if (reapply) { applyDeviceSettings(sdr, start = false); tuned = true }
            if (tuneHz != null) { runTuned(sdr, name); tuned = true; continue }
            val nowMs = System.currentTimeMillis()
            // Keep Mode.ADSB active whenever explicitly enabled; when SWEEP runs solo, intermittent
            // 1090 MHz slices inside runSweep still capture local overhead/unmarked aircraft.
            val effectiveActive = active
            val (m, after) = pickTurn(false, mode, tuned, resume, effectiveActive)
            resume = after
            tuned = false
            if (m == null) {
                mode = null
                status = "$deviceLabel · idle: no scan enabled"
                Thread.sleep(500); continue
            }
            val defaultTurnMs = if (m == Mode.P25 && Mode.SWEEP in active && p25Hold == null && p25Listen == Listen.OFF) {
                6_000L // Cap P25 trunking probe to <= 6s per cycle so RadioWatch sweeps >= 90% of the time
            } else {
                54_000L
            }
            val turn = turnMs[m] ?: if (active.size > 1) defaultTurnMs else 60_000L
            if (active.size > 1) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: turn: ${m.label} for ${turn / 1000} s")
            synchronized(turnLock) {
                stayed = false; turnStart = System.currentTimeMillis()
                mode = m; turnEnd = turnStart + turn
            }
            when (m) {
                Mode.SWEEP -> runSweep(sdr, name)
                Mode.ADSB -> runAdsb(sdr, name)
                Mode.P25 -> runP25(sdr, name)
            }
        }
        if (sdr.lost) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: the dongle stopped answering (unplugged?)")
        else if (halted) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: stopped (scanning stopped or the SDR scans switched off)")
        val away = sdr.lost || gone(name)
        if (!away) sdr.close()
        return away && !halted
    }

    /** A radio's GPS position from a P25 data packet ([P25Pdu]): stored in [p25Log] and pushed to [onP25Position]. */
    private fun position(p: P25Tsbk.Position, hz: Long? = null, nac: Int? = p25Nac) {
        val now = System.currentTimeMillis()
        if (p25Log.addPosition(p, now, hz, nac)) {
            onP25Position?.invoke(p, hz, nac)
        }
    }

    /** How many data packets a followed channel carried (counts only). */
    private fun dataNote(f: P25Follow) = if (f.dataPackets > 0) ", ${f.dataPackets} data packets" else ""

    private fun runAdsb(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(ModeS.SAMPLE_RATE)
        val gain = adsbGain
        sdr.setGain(gain.tenths)
        if (!sdr.tune(ModeS.FREQ_HZ)) {
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: the tuner didn't lock on 1090 MHz")
            status = "$deviceLabel · ADS-B: the tuner didn't lock on 1090 MHz"
            var waited = 0
            while (!halted && keeps(Mode.ADSB) && waited < 50) { Thread.sleep(100); waited++ }
            return
        }
        sdr.resetBuffer()
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ADS-B receiver on 1090 MHz, ${sdr.sampleRate} S/s, gain ${gain.tenths / 10.0} dB")
        status = "$deviceLabel · ADS-B · listening on 1090 MHz…" + turnNote()
        val xfer = STREAM_XFER
        val buf = ByteArray(xfer)
        val mag = IntArray(xfer / 2 + 2 * ModeS.OVERLAP)
        var have = 0
        val demod = ModeS.Demod()
        val tracker = adsbTracker
        val frames = ArrayList<ModeS.Frame>()
        val loggedPlanes = HashSet<String>()
        var lastPush = 0L; var lastLog = System.currentTimeMillis(); var fails = 0; var messages = 0L; var logged = 0L
        var lastCheck = System.currentTimeMillis()
        var blockSamples = 0
        var cprHoldUsed = false
        fun pushSnapshot(now: Long) {
            lastPush = now
            tracker.prune(now)
            val located = tracker.located(now)
            val unlocated = tracker.unlocated(now)
            org.tucsoncommunity.kokoho.online.PoliceAircraft.localUnlocatedFrames = tracker.unlocatedPlanes(now).associateBy { it.hex.lowercase(java.util.Locale.US) }
            // Each aircraft once per turn; no position (it would be near you).
            if (logAll) {
                for (p in located) if (loggedPlanes.add(p.hex)) logHeard("aircraft ${p.hex}" + (p.callsign?.let { " $it" } ?: "") + (p.altitudeFt?.let { " at $it ft" } ?: ""))
                for (hex in unlocated) if (loggedPlanes.add(hex)) logHeard("aircraft $hex, no position")
            }
            onAircraft?.invoke(located, unlocated)
            if (!halted) status = "$deviceLabel · ADS-B · ${located.size + unlocated.size} aircraft heard, ${located.size} with a position" + turnNote()
        }
        fun keepsAdsbTurn(): Boolean {
            if (keeps(Mode.ADSB)) return true
            if (mode != Mode.ADSB || tuneHz != null || reapplyNow || Mode.ADSB !in active) {
                return false
            }
            val now = System.currentTimeMillis()
            val extended = synchronized(turnLock) {
                maybeExtendAdsbForCprLock(
                    tracker = tracker,
                    nowMs = now,
                    currentTurnEndMs = turnEnd,
                    lastHoldAtMs = lastAdsbCprHoldAtMs,
                    alreadyExtendedThisTurn = cprHoldUsed,
                    multiMode = active.size > 1,
                    sweepHeldByWaterfall = false
                )?.also { (newEnd, holdAt) ->
                    turnEnd = newEnd
                    lastAdsbCprHoldAtMs = holdAt
                    cprHoldUsed = true
                }
            }
            if (extended != null) {
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                    "$deviceLabel: holding 1090 MHz for ${ADSB_CPR_HOLD_EXTEND_MS} ms to complete tactical ADS-B CPR lock"
                )
                return true
            }
            return false
        }
        // A reader thread keeps a read waiting on the dongle while the last one is decoded: no samples lost in between.
        val ahead = ReadAhead(sdr, xfer)
        try { while (!halted && !sdr.lost && keepsAdsbTurn()) {
            val n = ahead.read(buf)
            // Every couple of seconds: still plugged in? (Reads alone can fail quietly for a long time.)
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            if (n <= 0) {
                if (++fails % STALL_CHUNKS == 0) {
                    val stallCount = fails / STALL_CHUNKS
                    if (fails <= STALL_CHUNKS * 3) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: no samples for $fails reads in a row - restarting the stream")
                    if (!halted) status = "$deviceLabel · ADS-B · " + stalledLine(stallCount, sdr is RtlTcp) + turnNote()
                    if (!name.startsWith(NET)) {
                        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrStallRecovery(name, stallCount)
                    }
                    sdr.resetBuffer()
                    if (handleUsbSdrStallEscalation(name, stallCount)) break
                }
                continue
            }
            fails = 0
            if (!name.startsWith(NET)) {
                val rxNow = System.currentTimeMillis()
                stallTrackerFor(name).onHealthyData(rxNow)
                org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbActivity("sdr:$name", appContext)
                org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrActivity(name, rxNow)
            }
            ModeS.magnitudes(buf, n / 2, mag, have)
            val total = have + n / 2
            if (total < 2 * ModeS.OVERLAP) { have = total; continue }
            frames.clear()
            demod.scan(mag, total, frames, gain.quiet)
            // Once a second: the gain the noise floor asks for.
            blockSamples += n / 2
            if (blockSamples >= sdr.sampleRate) {
                blockSamples = 0
                gain.endOfBlock()?.let { c ->
                    sdr.setGain(c.tenths)
                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ADS-B gain ${c.tenths / 10.0} dB, ${gain.rangeDb.roundToInt()} dB above the noise: ${c.why}")
                }
            }
            val now = System.currentTimeMillis()
            val me = location?.invoke()
            for (f in frames) tracker.add(f, now, me?.first, me?.second)
            messages += frames.size
            adsbMessages += frames.size
            System.arraycopy(mag, total - ModeS.OVERLAP, mag, 0, ModeS.OVERLAP)
            have = ModeS.OVERLAP
            val cprResolvedDuringHold = cprHoldUsed && frames.isNotEmpty() && !tracker.hasPendingUnlocatedTacticalHex(now)
            if (now - lastPush >= ADSB_PUSH_MS || cprResolvedDuringHold) {
                pushSnapshot(now)
                if (cprResolvedDuringHold) {
                    synchronized(turnLock) { if (turnEnd > now) turnEnd = now }
                }
            }
            if (now - lastLog >= 60_000) {
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ADS-B ${messages - logged} messages in ${(now - lastLog) / 1000} s, " +
                    "${demod.preambles} preambles, ${demod.fixed} fixed, ${tracker.count} aircraft, gain ${gain.tenths / 10.0} dB, " +
                    "${gain.rangeDb.roundToInt()} dB above the noise, USB errors ${sdr.ctlErrors}")
                lastLog = now; logged = messages
            }
        } } finally { ahead.close() }
        // Only its turn ended: the aircraft stay listed until they go stale, and come back on the next turn.
        if (Mode.ADSB !in active) onAircraft?.invoke(emptyList(), emptyList())
        else if (!halted && messages > 0) pushSnapshot(System.currentTimeMillis())
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ADS-B receiver stopped after $messages messages")
    }

    private fun runSweep(sdr: SdrDevice, name: String) {
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        var cfg = sweepConfig()
        var plan = RadioWatch.plan(cfg)
        val watch = sweepWatch ?: RadioWatch().also { sweepWatch = it }
        watch.config = cfg
        fun logPlan() = org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ${sdr.sampleRate} S/s, gain ${GAIN_TENTHS_DB / 10.0} dB, ${plan.size} chunks per sweep over " +
            cfg.bands.joinToString { "%.1f-%.1f MHz".format(it.startHz / 1e6, it.endHz / 1e6) } +
            (if (cfg.targets.isNotEmpty()) ", ${cfg.targets.size} watched frequencies" else "") +
            ", reporting from ${cfg.minSnrDb} dB, USB errors ${sdr.ctlErrors}")
        logPlan()
        val buf = ByteArray(XFER)
        val iq = ByteArray(XFER * maxOf(READS_PER_CHUNK, SLOT_READS))
        var lastLog = 0L; var sweepStart = System.currentTimeMillis(); var sweepMs = 0L
        var events = 0; var unlocked = 0; var readErrors = 0; var failedChunks = 0; var emptyChunks = 0
        // Each band's noise floor since the last log line (sum of chunk medians, chunks): a noisy band or a dead antenna shows here.
        val noise = java.util.TreeMap<Long, Pair<Double, Int>>()
        var lastCheck = System.currentTimeMillis()
        // "Log everything": every channel heard in this sweep.
        val heard = ArrayList<P25Hunt.Candidate>()
        var lastIdentify = 0L; var identified = 0; var p25Found = 0; var played = 0
        // Play voice transmissions: a channel played for the whole PLAY_MAX_MS (a stuck carrier) is left alone a while.
        val stuck = HashMap<Long, Long>()
        // The walkie-talkie channel last played: a conversation's reply is caught between chunks instead of a sweep later.
        var hot: Pair<RadioWatch.Event, Long>? = null; var hotUntil = 0L; var hotChecked = 0L
        fun hotOn(): Boolean {
            val now = System.currentTimeMillis()
            if (hot == null || now > hotUntil || !(sweepListen || sweepRecord)) return false
            hotChecked = now
            return (measureInput(sdr, hot!!.second) ?: 0) >= RadioWatch.activeDb(cfg.minSnrDb)
        }
        fun play(e: RadioWatch.Event, hz: Long) {
            val from = System.currentTimeMillis()
            val ok = playTransmission(sdr, e, hz)
            if (ok) played++
            val now = System.currentTimeMillis()
            if (now - from >= PLAY_MAX_MS) stuck[e.freqHz] = now + STUCK_MS
            // Nothing heard, or a stuck carrier: no longer checked (it would hold the sweep).
            if (ok && e.walkie && now - from < PLAY_MAX_MS) { hot = e to hz; hotUntil = now + HOT_MS }
            else if (hot?.first?.freqHz == e.freqHz) hot = null
            sdr.setSampleRate(SAMPLE_RATE); sdr.setGain(GAIN_TENTHS_DB); sdr.resetBuffer()
        }
        while (!halted && !sdr.lost && keeps(Mode.SWEEP) && pendingStallReconnect?.first != name && stallReconnectExhaustedDevice != name) {
            // Settings changed: the new bands / targets / sensitivity from this sweep on.
            if (sweepConfig() != cfg) { cfg = sweepConfig(); plan = RadioWatch.plan(cfg); watch.config = cfg; logPlan() }
            for (center in plan) {
                if (halted || sdr.lost || !keeps(Mode.SWEEP)) break
                if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
                if (System.currentTimeMillis() - hotChecked >= HOT_CHECK_MS && hotOn()) hot?.let { (e, hz) -> play(e, hz) }
                var hotLooked = false
                if (!sdr.tune(center)) { unlocked++; continue }
                repeat(sdr.settleReads) { sdr.read(buf) }
                // TETRA and DMR chunks also keep the power in 2 ms steps, to see a radio's time-slot bursts.
                val slotted = cfg.bands.any { cfg.slotted(it) && RadioWatch.covers(it, center) }
                var got = 0
                for (i in 0 until if (slotted) SLOT_READS else READS_PER_CHUNK) {
                    val n = sdr.read(buf)
                    if (n <= 0) { readErrors++; break }
                    System.arraycopy(buf, 0, iq, got, n); got += n
                }
                if (got < 2 * 1024) {
                    // The sample stream stalled: restart it (as librtlsdr's reset_buffer) instead of sweeping on with nothing.
                    if (++failedChunks % STALL_CHUNKS == 0) {
                        val stallCount = failedChunks / STALL_CHUNKS
                        if (failedChunks <= STALL_CHUNKS * 3) org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: no samples for $failedChunks chunks in a row - restarting the stream")
                        if (!halted) status = "$deviceLabel · " + stalledLine(stallCount, sdr is RtlTcp) + turnNote()
                        if (!name.startsWith(NET)) {
                            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrStallRecovery(name, stallCount)
                        }
                        sdr.resetBuffer()
                        if (handleUsbSdrStallEscalation(name, stallCount)) break
                    }
                    emptyChunks++
                    continue
                }
                failedChunks = 0
                if (!name.startsWith(NET)) {
                    val rxNow = System.currentTimeMillis()
                    stallTrackerFor(name).onHealthyData(rxNow)
                    org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor.onUsbActivity("sdr:$name", appContext)
                    org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbSdrActivity(name, rxNow)
                }
                if (center in 799_000_000L..815_500_000L) {
                    org.tucsoncommunity.kokoho.capture.ScanSchedulerTelemetry.recordUplinkBandVisit(System.currentTimeMillis())
                }
                val bursts = if (slotted) RadioWatch.burstSpectrum(iq, got / 2, sdr.sampleRate) else null
                val psd = bursts?.psd ?: RadioWatch.powerSpectrum(iq, got / 2)
                cfg.bands.firstOrNull { RadioWatch.covers(it, center) }?.let { b ->
                    val med = psd.sorted()[psd.size / 2].toDouble()
                    noise.merge(b.startHz, med to 1) { a, c -> (a.first + c.first) to (a.second + c.second) }
                }
                if (logAll) heard += P25Hunt.candidates(center, psd, sdr.sampleRate)
                var toPlay: Pair<RadioWatch.Event, Long>? = null
                val playing = (sweepListen || sweepRecord)
                watch.walkies = playing
                val chunkAt = System.currentTimeMillis()
                val pending806Verifies = ArrayDeque<PendingUplinkVerify>()
                fun playable(e: RadioWatch.Event) = playing && toPlay == null && (stuck[e.freqHz] ?: 0L) <= chunkAt
                for (found in watch.analyze(center, psd, sdr.sampleRate, chunkAt, bursts)) {
                    // Swept only for the open waterfall (radio sweep not ticked): nothing reported.
                    if (Mode.SWEEP !in active) continue
                    var e = found
                    // A walkie-talkie: played (a reply within minutes too: it's a conversation), never reported. Strongest first.
                    if (e.walkie) { if (playable(e)) toPlay = e to RadioWatch.walkieHz(e.freqHz, center, psd, sdr.sampleRate); continue }
                    if (!e.repeat && playing && identifies(e)) {
                        // Before a check or play of anything else (often a ghost the walkie's own strong signal makes): its reply first.
                        if (playable(e) && !hotLooked) { hotLooked = true; if (hotOn()) toPlay = hot }
                        val on = RadioWatch.activeDb(cfg.minSnrDb)
                        val hz = peakHz(e, center, psd, sdr.sampleRate)
                        // The tuner's image of a walkie-talkie out of this chunk: the walkie is played now, not a sweep later.
                        val w = sdr.imageHz(center, hz)?.let { RadioWatch.walkieChannel(it, cfg) }?.let { e.copy(freqHz = it, walkie = true) }
                        if (w != null && playable(w) && (measureInput(sdr, w.freqHz) ?: 0) >= on) {
                            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ${e.mhz} MHz is the tuner's image of a walkie-talkie (${w.mhz} MHz): played there")
                            toPlay = w to w.freqHz; continue
                        }
                        // Gone when looked at on its own (another tuning): a ghost or a short burst, not checked, played or reported.
                        if ((measureInput(sdr, hz) ?: 0) < on) {
                            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: ${e.mhz} MHz gone when looked at again (a ghost or a short burst): not reported")
                            continue
                        }
                    }
                    val slot = e.freqHz / 12_500L
                    val eventNow = System.currentTimeMillis()
                    e = applyCachedPriorityP25(e, eventNow)
                    val lastDecodedAt = recentPriorityP25NacBySlot[slot]?.second
                    val lastAttemptAt = lastPriorityP25AttemptBySlot[slot]
                    val queuedFor806Dwell = shouldQueue806VerifyDwell(
                        freqHz = e.freqHz,
                        snrDb = e.snrDb,
                        alreadyVerified = e.p25Nac != null,
                        lastAttemptAtMs = lastUplinkVerifyAttemptBySlot[slot],
                        nowMs = eventNow
                    ) && pending806Verifies.size < 4 && pending806Verifies.none { (it.freqHz / 12_500L) == slot }
                    if (queuedFor806Dwell) {
                        lastUplinkVerifyAttemptBySlot[slot] = eventNow
                        pending806Verifies.addLast(
                            PendingUplinkVerify(
                                freqHz = e.freqHz,
                                peakHz = peakHz(e, center, psd, sdr.sampleRate),
                                event = e,
                                queuedAtMs = eventNow
                            )
                        )
                    }
                    val wantPriorityP25 = !queuedFor806Dwell && identifies(e) && !p25NegativeCache.isSuppressed(e.freqHz, eventNow) && (
                        (!e.repeat && playable(e)) ||
                            (toPlay == null && shouldPriorityIdentifyP25(
                                freqHz = e.freqHz,
                                snrDb = e.snrDb,
                                minSnrDb = cfg.minSnrDb,
                                lastDecodedAtMs = lastDecodedAt,
                                lastAttemptAtMs = lastAttemptAt,
                                nowMs = eventNow
                            ))
                        )
                    var newlyDecodedOnRepeat = false
                    if (wantPriorityP25) {
                        val attemptTs = System.currentTimeMillis()
                        lastIdentify = attemptTs
                        lastPriorityP25AttemptBySlot[slot] = attemptTs
                        identified++
                        val decoded = identifyP25(sdr, e, center, psd)
                        if (decoded != null) {
                            p25Found++; activity(Mode.SWEEP)
                            recordDecodedPriorityP25(e.freqHz, decoded.nac, System.currentTimeMillis())
                            e = e.copy(p25Nac = decoded.nac, confidence = minOf(e.confidence + P25_BONUS, P25_MAX_CONFIDENCE))
                            if (e.repeat) newlyDecodedOnRepeat = true
                        } else if (!halted && !sdr.lost) {
                            p25NegativeCache.recordMiss(e.freqHz, attemptTs)
                        }
                    }
                    if (!e.repeat) {
                        events++
                        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: transmission ${e.mhz} MHz, ${e.snrDb} dB above the noise (${e.band.label})" +
                            (e.slots?.let { ", $it time slots" } ?: "") + (if (e.p25Nac != null) ", P25" + (if (logAll) " NAC %03X".format(e.p25Nac) else "") else ""))
                        if (playable(e) && identifies(e)) toPlay = e to peakHz(e, center, psd, sdr.sampleRate)
                    } else if (newlyDecodedOnRepeat && e.p25Nac != null) {
                        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                            "$deviceLabel: priority P25 lock on active ${e.mhz} MHz (${e.snrDb} dB)" +
                                (if (logAll) " NAC %03X".format(e.p25Nac) else "")
                        )
                    }
                    onEvent?.invoke(e)
                }
                while (pending806Verifies.isNotEmpty() && !halted && !sdr.lost && keeps(Mode.SWEEP)) {
                    val item = pending806Verifies.removeFirst()
                    identified++
                    val verified = verifyUplinkP25Tdma(sdr, item.peakHz, MOBILE_UPLINK_VERIFY_DWELL_S)
                    if (verified != null) {
                        p25Found++
                        activity(Mode.SWEEP)
                        val verifiedAt = System.currentTimeMillis()
                        recordDecodedPriorityP25(item.freqHz, verified.nac, verifiedAt)
                        val verifiedEvent = item.event.copy(
                            p25Nac = verified.nac,
                            confidence = minOf(item.event.confidence + P25_BONUS, P25_MAX_CONFIDENCE)
                        )
                        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                            "$deviceLabel: 806-815 MHz narrowband P25/TDMA sync verified on ${verifiedEvent.mhz} MHz (${verifiedEvent.snrDb} dB)" +
                                (if (logAll) " NAC %03X".format(verified.nac) else "")
                        )
                        onEvent?.invoke(verifiedEvent)
                    } else {
                        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log(
                            "$deviceLabel: 806-815 MHz ${MOBILE_UPLINK_VERIFY_DWELL_S}s verify dwell on ${item.event.mhz} MHz (${item.event.snrDb} dB): no P25/TDMA sync decoded (stays unverified)"
                        )
                    }
                }
                toPlay?.let { (e, hz) -> play(e, hz) }
            }
            if (!keeps(Mode.SWEEP) || pendingStallReconnect?.first == name || stallReconnectExhaustedDevice == name) break // cut short: not a whole sweep
            watch.sweepDone()
            if (logAll) logHeard("sweep ${watch.sweeps}: ${P25Hunt.heard(heard)}")
            heard.clear()
            val now = System.currentTimeMillis()
            sweepMs = now - sweepStart; sweepStart = now
            if (gone(name)) break
            if (!halted) status = (if (watch.sweeps < 6) "$deviceLabel · learning the radio bands here…"
                     else "$deviceLabel · live · sweep ${sweepMs / 100 / 10.0} s · $events transmissions nearby so far") + turnNote()
            if (now - lastLog > (if (watch.sweeps < 20) 10_000 else 60_000)) {
                lastLog = now
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: sweep ${watch.sweeps} in $sweepMs ms, ${watch.learnedChannels} channels, ${watch.busyChannels} always busy, " +
                    "$events reported ($identified checked for P25, $p25Found were, $played played), PLL unlocked $unlocked, read errors $readErrors, chunks without samples $emptyChunks, " +
                    "tuner write failures ${sdr.tunerWriteFails}, USB errors ${sdr.ctlErrors}, noise " +
                    noise.entries.joinToString { (hz, v) -> "%.0f MHz %.0f dB".format(hz / 1e6, v.first / v.second) })
                noise.clear()
            }
            if (watch.sweeps >= 4 && maybeRunSparingTpmsSlice(sdr, name)) {
                sweepStart = System.currentTimeMillis()
            }
            if (watch.sweeps >= 4 && maybeRunIntermittentAdsbSlice(sdr, name)) {
                sweepStart = System.currentTimeMillis()
            }
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: radio sweep stopped after ${watch.sweeps} sweeps")
    }

    internal data class IntermittentAdsbSlicePlan(
        val intervalMs: Long,
        val baseDwellMs: Long,
        val cprHoldExtendMs: Long,
        val maxTotalDwellMs: Long
    )

    /**
     * Returns null (0 ms interleaved 1090 MHz slices) whenever Hub ADS-B is online so
     * VHF/UHF/800 MHz sweeps never suffer blind gaps. When genuinely offline, runs a
     * bounded 2.0 s slice every 20 s with at most +1.0 s CPR hold (3.0 s hard cap).
     */
    internal fun resolveIntermittentAdsbSlicePlan(hubOnline: Boolean): IntermittentAdsbSlicePlan? =
        if (hubOnline) {
            null
        } else {
            IntermittentAdsbSlicePlan(
                intervalMs = ADSB_OFFLINE_SLICE_INTERVAL_MS,
                baseDwellMs = ADSB_OFFLINE_SLICE_DWELL_MS,
                cprHoldExtendMs = ADSB_OFFLINE_CPR_HOLD_EXTEND_MS,
                maxTotalDwellMs = ADSB_OFFLINE_MAX_DWELL_MS
            )
        }

    /**
     * True when an offline 1090 MHz CPR hold is worth extending for [hex]: allows flagged/LE/GOV,
     * unlisted/unmarked, and non-airliner general aircraft while skipping obvious commercial
     * airliners, trainers, medevac, gliders, and routine military traffic.
     */
    internal fun isPriorityCprHoldHex(hex: String): Boolean {
        val clean = hex.trim().removePrefix("~").lowercase(java.util.Locale.US)
        if (clean.length != 6) return false
        val ref = org.tucsoncommunity.kokoho.posture.KokohoReferenceTables.lookupAircraft(clean)
        if (ref != null) {
            if (ref.isExplicitLeOrGov) return true
            if (ref.isExcludedNonThreat || ref.airframeKind == 'G') return false
            val t = ref.icaoType.uppercase(java.util.Locale.US)
            if (t.startsWith("B73") || t.startsWith("B74") || t.startsWith("B75") ||
                t.startsWith("B76") || t.startsWith("B77") || t.startsWith("B78") ||
                t.startsWith("A31") || t.startsWith("A32") || t.startsWith("A33") ||
                t.startsWith("A34") || t.startsWith("A35") || t.startsWith("A38") ||
                t.startsWith("E17") || t.startsWith("E19") || t.startsWith("E75") ||
                t.startsWith("CRJ") || t.startsWith("MD8") || t.startsWith("MD9") ||
                t.startsWith("BCS") || t.startsWith("B38M") || t.startsWith("B39M")
            ) {
                return false
            }
            return true
        }
        return true
    }

    internal fun maybeRunIntermittentAdsbSlice(sdr: SdrDevice, name: String): Boolean {
        val cb = onAircraft ?: return false
        if (Mode.SWEEP !in active || halted || sdr.lost || !keeps(Mode.SWEEP)) return false
        val now = System.currentTimeMillis()
        val plan = resolveIntermittentAdsbSlicePlan(hubOnline = isHubAdsbOnline(now)) ?: return false
        if (lastIntermittentAdsbSliceMs > 0L && now - lastIntermittentAdsbSliceMs < plan.intervalMs) {
            return false
        }
        lastIntermittentAdsbSliceMs = now
        val decoded = org.tucsoncommunity.kokoho.capture.SdrSliceExecutor.runAdsbSlice(
            sdr = sdr,
            deviceName = name,
            deviceLabel = deviceLabel,
            dwellMs = plan.baseDwellMs,
            tracker = adsbTracker,
            gain = adsbGain,
            sweepSampleRate = SAMPLE_RATE,
            sweepGainTenths = GAIN_TENTHS_DB,
            streamXferBytes = STREAM_XFER,
            shouldContinue = { !halted && !sdr.lost && keeps(Mode.SWEEP) },
            isDeviceGone = { gone(name) },
            location = location,
            onAircraft = cb,
            logAll = logAll,
            cprHoldExtendMs = plan.cprHoldExtendMs,
            maxTotalDwellMs = plan.maxTotalDwellMs,
            isPriorityHex = ::isPriorityCprHoldHex
        )
        adsbMessages += decoded
        return true
    }

    private fun maybeRunSparingTpmsSlice(sdr: SdrDevice, name: String): Boolean {
        val cb = onTpms ?: return false
        if (Mode.SWEEP !in active || halted || sdr.lost || !keeps(Mode.SWEEP)) return false
        // Automatic dual-SDR split: when RX2 is dedicated to TPMS, RX1 spends 0 ms on TPMS.
        if (activeSdrCount >= 2) return false
        val now = System.currentTimeMillis()
        val kin = resolveKinematicContext()
        // Mathematically honest TPMS: 0 ms when stationary.
        if (!kin.isRolling) return false
        val cmd = synchronized(schedulerLock) {
            val outcome = org.tucsoncommunity.kokoho.capture.ScanScheduler.advance(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = schedulerState,
                sensorHealth = org.tucsoncommunity.kokoho.capture.SensorContext(
                    sdrCount = 1,
                    hubAdsbOnlineOverride = isHubAdsbOnline(now)
                ),
                kinematicState = kin,
                nowMs = now
            )
            schedulerState = outcome.nextState
            outcome.command
        }
        val tpmsCmd = when (cmd) {
            is org.tucsoncommunity.kokoho.capture.ScanCommand.SdrTpmsListen -> cmd
            is org.tucsoncommunity.kokoho.capture.ScanCommand.Composite ->
                cmd.sdrPrimary as? org.tucsoncommunity.kokoho.capture.ScanCommand.SdrTpmsListen
            else -> null
        } ?: return false

        org.tucsoncommunity.kokoho.capture.SdrSliceExecutor.runTpmsSlice(
            sdr = sdr,
            deviceName = name,
            deviceLabel = deviceLabel,
            freqHz = tpmsCmd.freqHz,
            dwellMs = tpmsCmd.dwellMs,
            sweepSampleRate = SAMPLE_RATE,
            sweepGainTenths = GAIN_TENTHS_DB,
            streamXferBytes = STREAM_XFER,
            shouldContinue = { !halted && !sdr.lost && keeps(Mode.SWEEP) },
            isDeviceGone = { gone(name) },
            onReading = cb,
            restoreSweepAfter = true,
            logAll = logAll
        )
        return true
    }

    /** What the sweep covers: the TETRA band only while no extra dongle watches it. */
    private fun sweepConfig() = config.let { c -> if (tetraWatched) c.copy(bands = c.bands - RadioWatch.TETRA_BAND) else c }

    /** Worth a P25 check: a two-way radio band (not cellular, not TETRA), and no time slots (P25 Phase 1 is continuous). */
    private fun identifies(e: RadioWatch.Event) = !e.tdma && e.band.kind != RadioWatch.Kind.CELLULAR_UPLINK && e.band.kind != RadioWatch.Kind.TETRA

    /**
     * Is [e] a P25 radio? The sweep's channel grid is 12.5 kHz, so the peak in [psd] (tuned to [center]) near it gives the
     * real centre first; then a short listen at the P25 sample rate. The sweep's rate is put back after.
     */
    private fun identifyP25(sdr: SdrDevice, e: RadioWatch.Event, center: Long, psd: FloatArray): P25Hunt.Heard? {
        val hz = peakHz(e, center, psd, sdr.sampleRate)
        sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        try { return P25Hunt.identify(sdr, hz, IDENTIFY_S, onPosition = { p -> position(p, hz, null) }) { halted || sdr.lost } }
        finally { sdr.setSampleRate(SAMPLE_RATE); sdr.resetBuffer() }
    }

    /**
     * Narrowband 1.5 s P25/TDMA frame-sync verification dwell for >= 28 dB SNR bursts in 806.0-815.0 MHz.
     * Returns non-null ONLY when actual P25/TDMA frame sync and NIDs decode (never on raw FFT energy).
     */
    private fun verifyUplinkP25Tdma(sdr: SdrDevice, hz: Long, dwellSeconds: Double = MOBILE_UPLINK_VERIFY_DWELL_S): P25Hunt.Heard? {
        sdr.setSampleRate(P25Demod.SAMPLE_RATE)
        try {
            return P25Hunt.identify(sdr, hz, dwellSeconds, onPosition = { p -> position(p, hz, null) }) { halted || sdr.lost }
        } finally {
            sdr.setSampleRate(SAMPLE_RATE)
            sdr.resetBuffer()
        }
    }

    /** [e]'s real centre: the peak in [psd] (tuned to [center]) nearest it, as the sweep's channel grid is 12.5 kHz. */
    private fun peakHz(e: RadioWatch.Event, center: Long, psd: FloatArray, rate: Int) =
        P25Hunt.candidates(center, psd, rate, 3.0).minByOrNull { kotlin.math.abs(it.hz - e.freqHz) }
            ?.hz?.takeIf { kotlin.math.abs(it - e.freqHz) <= RadioWatch.STEP_HZ } ?: e.freqHz

    /**
     * Play voice transmissions: [e], at [hz], played through the speaker until it goes quiet. Analog radios (walkie-talkies,
     * businesses) as narrow FM with its squelch; a P25 or NXDN radio's clear voice decoded, an encrypted one ends it. The sweep
     * goes on after. False when nothing was played.
     */
    private fun playTransmission(sdr: SdrDevice, e: RadioWatch.Event, hz: Long): Boolean {
        val p25 = e.p25Nac != null
        val mhz = "%.4f MHz".format(java.util.Locale.US, hz / 1e6)
        sdr.setSampleRate(if (p25) P25Demod.SAMPLE_RATE else SAMPLE_RATE)
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        var out: android.media.AudioTrack? = null
        // Record voice transmissions without Play: followed and saved the same, nothing played (alerts don't wait for it).
        var verb = "playing"
        fun aloud() { if (out != null) org.tucsoncommunity.kokoho.util.Voice.radioHeard() }
        val heard = if (saveCalls || sweepRecord) ArrayList<ShortArray>() else null
        val raw = if (logAll) P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate) else null
        val follow = if (!p25) null else P25Follow(INPUT_OFFSET_HZ.toDouble(), onPosition = { p -> position(p, hz, e.p25Nac) }) { pcm ->
            heard?.add(pcm.copyOf()); out?.write(pcm, 0, pcm.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
            aloud()
        }
        var nxdn: Nxdn? = null
        var dmr: Dmr? = null
        val demod = if (p25) null else AudioDemod(AudioDemod.modeFor(hz), INPUT_OFFSET_HZ, sdr.sampleRate) { pcm, n ->
            // A digital radio's FM audio is its data's hiss: its decoded voice is played instead.
            if (nxdn?.active != true && dmr?.active != true) { heard?.add(pcm.copyOf(n)); out?.write(pcm, 0, n) }
        }
        // Narrow FM: MDC-1200 bursts name the radio (unit ID) or flag an emergency.
        var mdcUnit: Mdc1200.Packet? = null; var mdcCount = 0
        demod?.takeIf { it.mode == AudioDemod.Mode.NFM }?.let { d ->
            val mdc = Mdc1200(d.audioRate) { p ->
                mdcCount++; if (mdcUnit?.emergency != true) mdcUnit = p
                status = "$deviceLabel · $verb $mhz · ${p.label}" + turnNote()
                RadioLog.digital(e.freqHz, "MDC-1200 ${p.label}")
            }
            // NXDN digital voice (Kenwood NEXEDGE, Icom IDAS) on the same channel: decoded when clear.
            val nx = Nxdn(d.audioRate, d.audioRate) { pcm ->
                heard?.add(pcm); out?.write(pcm, 0, pcm.size)
                aloud()
            }.also { nxdn = it }
            // DMR digital voice (MOTOTRBO, Hytera, most business radios): decoded when clear.
            val dm = Dmr(d.audioRate, d.audioRate) { pcm ->
                heard?.add(pcm); out?.write(pcm, 0, pcm.size)
                aloud()
            }.also { dmr = it }
            d.tap = { v -> mdc.sample(v); nx.sample(v); dm.sample(v) }
        }
        var digital = ""; var cipher = -1
        val track = if (!sweepListen) null else runCatching { newSpeaker(demod?.audioRate ?: ImbeDecoder.RATE).also { it.play() } }
            .onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: no audio output to play a transmission - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
            .getOrNull()
        if (track == null && !sweepRecord) return false
        out = track
        if (track == null) verb = "recording"
        activity(Mode.SWEEP)
        status = "$deviceLabel · $verb $mhz${if (p25) " · P25" else ""}" + turnNote()
        val start = System.currentTimeMillis()
        var heardAt = start; var heardMs = 0L; var fails = 0
        // A radio held next to the dongle overloads it: clipped samples and ghosts 350 kHz away, digital voice unreadable.
        var gain = GAIN_TENTHS_DB; var gainAt = 0L; var clipped = 0L; var bytes = 0L
        val ahead = ReadAhead(sdr, buf.size)
        try {
            while (!halted && !sdr.lost && (sweepListen || sweepRecord) && keeps(Mode.SWEEP) &&
                System.currentTimeMillis() - start < PLAY_MAX_MS) {
                val n = ahead.read(buf)
                if (n <= 0) { if (++fails >= STALL_CHUNKS) break; continue }
                fails = 0
                raw?.takeIf { it.samples < it.rate * P25Record.RAW_MAX_S }?.feed(buf, n / 2)
                val now = System.currentTimeMillis()
                var clip = 0
                for (i in 0 until n) { val b = buf[i].toInt() and 0xff; if (b == 0 || b == 255) clip++ }
                clipped += clip; bytes += n
                if (clip * 200 > n && gain > AdsbGain.STEPS.first() && now - gainAt >= 300) {
                    gain = P25Hunt.lowerGain(gain); sdr.setGain(gain); gainAt = now
                }
                if (demod != null) {
                    demod.feed(buf, n / 2)
                    nxdn?.takeIf { it.frames > 0 }?.let { x ->
                        if (x.cipher >= 0) cipher = x.cipher
                        val note = "digital radio (NXDN)" + Nxdn.cipherLabel(cipher).let { if (it.isEmpty()) "" else " · $it" }
                        if (note != digital) { digital = note; status = "$deviceLabel · $verb $mhz · $note" + turnNote(); RadioLog.digital(e.freqHz, note) }
                    }
                    dmr?.takeIf { it.bursts > 0 }?.let { x ->
                        if (x.cipher >= 0) cipher = x.cipher
                        val note = "digital radio (DMR)" + Dmr.cipherLabel(cipher).let { if (it.isEmpty()) "" else " · $it" }
                        if (note != digital) { digital = note; status = "$deviceLabel · $verb $mhz · $note" + turnNote(); RadioLog.digital(e.freqHz, note) }
                    }
                    // Encrypted: nothing to hear, the sweep goes on (as for P25).
                    if (cipher > 0) break
                    if (demod.open || nxdn?.active == true || dmr?.active == true) { heardMs += now - heardAt; heardAt = now; aloud() }
                    else if (now - heardAt >= if (heardMs == 0L) PLAY_START_MS else PLAY_QUIET_MS) break
                } else if (follow != null) {
                    follow.feed(buf, n / 2)
                    if (follow.ended || follow.quietS >= (if (follow.frames == 0) FOLLOW_START_S else FOLLOW_QUIET_S)) break
                }
            }
        } finally { ahead.close(); track?.stop(); track?.release() }
        saveRaw(raw, hz, start)
        val secs = if (follow != null) follow.frames * 0.18 else if (cipher > 0) 0.0 else heardMs / 1000.0
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: transmission ${if (logAll) "$mhz " else ""}(${e.band.label}) " +
            (if (secs > 0) "${if (track != null) "played" else "recorded"} (%.1f s)".format(java.util.Locale.US, secs) else "not played") +
            (if (follow != null) ", P25" + (follow.endedBy?.let { ", ended: $it" } ?: "") + dataNote(follow) else "") +
            (nxdn?.takeIf { it.frames > 0 }?.let { x -> nxdnNote(x, cipher) } ?: "") +
            (dmr?.takeIf { it.bursts > 0 || it.dataSyncs > 0 }?.let { x -> dmrNote(x) } ?: "") +
            (if (clipped > 0) ", %.2f%% samples clipped".format(java.util.Locale.US, 100.0 * clipped / maxOf(1L, bytes)) else "") +
            (if (gain != GAIN_TENTHS_DB) ", gain lowered to ${gain / 10.0} dB (overload)" else "") +
            // Unit IDs stay off the log unless "log everything" is on.
            (if (mdcCount > 0) ", $mdcCount MDC-1200 bursts" + (mdcUnit?.let { u -> if (logAll) " (${u.label})" else if (u.emergency) " (emergency)" else "" } ?: "") else "") +
            (if (logAll) follow?.talker?.let { ", radio $it" } ?: "" else ""))
        val ctx = appContext
        val rate = demod?.audioRate ?: ImbeDecoder.RATE
        if (heard != null && secs > 0 && ctx != null)
            runCatching { P25Record.saveTransmission(ctx, start, hz, heard, rate,
                mdcUnit?.let { "u" + it.unitText } ?: follow?.talker?.let { "r$it" }) }
                .onSuccess { P25Transcribe.enqueue(ctx, it, heard, rate) }
                .onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: transmission sound not saved - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
        return secs > 0
    }

    /** What the NXDN decoder made of a transmission, for the log: frames, voice, the cipher; IDs only with "log everything". */
    private fun nxdnNote(x: Nxdn, cipher: Int) = ", NXDN ${x.frames} frames (${x.badFrames} bad), ${x.voiceFrames} voice" +
        (if (x.voiceFrames > 0) " (%.1f bits fixed each)".format(java.util.Locale.US, x.ambeErrors.toDouble() / x.voiceFrames) else "") +
        (if (x.longestGap >= 0.2) ", longest gap %.1f s".format(java.util.Locale.US, x.longestGap) else "") +
        (if (x.encryptedFrames > 0) ", ${x.encryptedFrames} encrypted" else "") +
        ", " + (Nxdn.cipherLabel(cipher).ifEmpty { "cipher not heard" }) +
        (if (logAll && x.source >= 0) ", unit ${x.source} to ${x.destination}" else "")

    /** What the DMR decoder made of a transmission, for the log: bursts, voice, privacy; IDs only with "log everything". */
    private fun dmrNote(x: Dmr) = ", DMR ${x.bursts} bursts (${x.badBursts} bad), ${x.dataSyncs} data, ${x.voiceFrames} voice" +
        (if (x.voiceFrames > 0) " (%.1f bits fixed each)".format(java.util.Locale.US, x.ambeErrors.toDouble() / x.voiceFrames) else "") +
        (if (x.longestGap >= 0.2) ", longest gap %.1f s".format(java.util.Locale.US, x.longestGap) else "") +
        (if (x.encryptedFrames > 0) ", ${x.encryptedFrames} encrypted" else "") +
        (if (x.heldFrames > 0) ", ${x.heldFrames} before the privacy was known" else "") +
        ", ${x.linkControls} link controls" + (if (x.polarityFlips > 0) ", polarity flipped ${x.polarityFlips}×" else "") +
        (if (logAll && x.source >= 0) ", unit ${x.source} to ${x.destination}" else "")

    /** Finds a P25 control channel and follows it; looks again when it goes quiet or none was found. */
    private fun runP25(sdr: SdrDevice, name: String) {
        sdr.setGain(GAIN_TENTHS_DB)
        sdr.resetBuffer()
        val hunt = p25Hunt ?: P25Hunt(sdr, readAhead = true, logAll = { logAll },
            bands = { P25Hunt.bandsFor(appContext?.let { org.tucsoncommunity.kokoho.util.Prefs.p25Bands(it) } ?: P25Hunt.DEFAULT_KEYS) },
            gainTenths = GAIN_TENTHS_DB) { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: $it") }.also { p25Hunt = it }
        var lastCheck = System.currentTimeMillis(); var away = false
        val stop = {
            val now = System.currentTimeMillis()
            if (now - lastCheck >= 2_000L) { lastCheck = now; away = gone(name) }
            halted || sdr.lost || away || !keeps(Mode.P25)
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 control channel receiver, gain ${GAIN_TENTHS_DB / 10.0} dB")
        while (!stop()) {
            // Its last turn's control channel first: no new search when it is still there.
            val known = p25Lock
            if (known == null) status = "$deviceLabel · P25 · looking for a control channel…" + turnNote()
            // Before a scan: the last one that decoded, the site's other control channels (and its neighbours') as this
            // dongle hears them, then the older ones found on earlier runs.
            val lock = known ?: hunt.hunt(firstTries(rememberedLocks(), alternates()), stop)
            if (lock == null) {
                if (stop()) break
                if (active.size > 1 && p25Hold == null) {
                    org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 - no control channel decoded (${hunt.tried} channels tried), yielding turn to ${next()?.label ?: "other scans"}")
                    status = "$deviceLabel · P25 · no control channel · yielding turn"
                    break
                }
                val wait = if (hunt.weakSeen) P25_WEAK_RETRY_MS else P25_RETRY_MS
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 - no control channel decoded (${hunt.tried} channels tried), looking again in ${wait / 1000} s")
                status = "$deviceLabel · P25 · ${hunt.hint ?: "no control channel heard here"} · looking again shortly" + turnNote()
                val until = System.currentTimeMillis() + wait
                while (!stop() && System.currentTimeMillis() < until) Thread.sleep(200)
                continue
            }
            // Frequency and network code stay off the log (together they name the local system), unless "log everything" is on.
            val where = "%.3f MHz · NAC %03X".format(java.util.Locale.US, lock.hz / 1e6, lock.nac)
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log((if (known != null) "$deviceLabel: P25 back on the control channel" else "$deviceLabel: P25 control channel found after ${hunt.tried} tries") +
                (if (logAll) " ($where)" else ""))
            p25Lock = lock
            if (known == null) rememberLock(lock)
            if (lock.nac != p25Nac) { p25Log.clear(System.currentTimeMillis()); p25Nac = lock.nac } // another system: a new list
            status = "$deviceLabel · P25 · control channel $where" + turnNote()
            var messages = 0; var lastStatus = 0L
            var pending: Pair<P25History.Call, Long>? = null; var lastInput = 0L; var inputs = 0; var heard = 0
            var pendingDataHz: Long? = null; var lastDataGrant = 0L; var lrrpGpsHits = 0
            var toRecord: P25History.Call? = null; var lastRecord = 0L; var recorded = 0
            var toFollow: P25History.Call? = null; var followed = 0
            var lastInbound = System.currentTimeMillis(); var inbounds = 0; val nearby = HashSet<Int>()
            // A call's input: once it's on the air, tune there for a moment and measure it (the control channel comes back after).
            // A call to play goes first, for as long as it lasts; then a call to record, its voice channel for a few seconds.
            val detour = detour@{
                toFollow?.let { call -> toFollow = null; if (followCall(sdr, call, stop)) followed++; return@detour true }
                toRecord?.let { call -> toRecord = null; if (recordCall(sdr, call)) recorded++; return@detour true }
                pendingDataHz?.let { dHz ->
                    pendingDataHz = null
                    val gotGps = P25Hunt.listenDataPacket(sdr, dHz, lock.nac, 0.45, lock.lsm, stop) { p ->
                        position(p, dHz, lock.nac)
                    }
                    if (gotGps > 0) { lrrpGpsHits += gotGps; activity(Mode.P25) }
                    return@detour true
                }
                if (inboundDue(lastInbound)) {
                    lastInbound = System.currentTimeMillis()
                    controlInput(lock)?.let { hz ->
                        inbounds++
                        var strongest: Int? = null
                        val got = P25Hunt.inbound(sdr, hz, lock.nac, INBOUND_S, stop) { msg, snr ->
                            strongest = maxOf(strongest ?: snr, snr)
                            if (snr < RadioWatch.activeDb(config.minSnrDb)) return@inbound
                            val tg = p25Log.heardRadio(msg.radio, snr, System.currentTimeMillis())
                            if (nearby.add(msg.radio) && logAll) logHeard("P25 radio ${msg.radio} ${msg.kind} on the control channel's input, $snr dB" +
                                (tg?.let { ", talkgroup $it" } ?: ""))
                            onP25Nearby?.invoke(msg, snr, tg); activity(Mode.P25)
                        }
                        // For tuning "near you" from real drives: what the input held, decoded or not.
                        got?.let { (n, peak) -> org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 control channel input: $n radio messages" +
                            (strongest?.let { ", strongest $it dB" } ?: "") + ", peak level $peak dB, nearby from ${RadioWatch.activeDb(config.minSnrDb)} dB") }
                    }
                    return@detour true
                }
                val (call, hz) = pending ?: return@detour false
                if (System.currentTimeMillis() - call.time < INPUT_DELAY_MS) return@detour false
                pending = null
                val snr = measureInput(sdr, hz) ?: return@detour true
                inputs++
                org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 input check: the talking radio $snr dB above the noise, nearby from " +
                    "${RadioWatch.activeDb(config.minSnrDb)} dB" + (if (logAll) " (" + (call.tg?.let { "talkgroup $it" } ?: "private call") + (call.source?.let { ", radio $it" } ?: "") + ")" else ""))
                if (snr >= RadioWatch.activeDb(config.minSnrDb)) {
                    heard++; p25Log.heardInput(call.tg, call.target, snr, System.currentTimeMillis()); onP25Input?.invoke(call, hz, snr)
                    activity(Mode.P25)
                }
                true
            }
            val detourDue = { toFollow != null || toRecord != null || pendingDataHz != null || pending?.let { System.currentTimeMillis() - it.first.time >= INPUT_DELAY_MS } == true ||
                inboundDue(lastInbound) }
            val lost = hunt.listen(lock, stop, detour, detourDue) {
                messages++; p25Messages++
                val now = System.currentTimeMillis()
                if (it is P25Tsbk.Position) {
                    position(it, lock.hz, lock.nac)
                    lrrpGpsHits++
                    activity(Mode.P25)
                } else {
                    for (tg in p25Log.add(it, now)) onP25Call?.invoke(tg)
                }
                if (it is P25Tsbk.Site) learnFrequency(hunt.carrierHz, p25Log.hz(it.channel))
                if (it is P25Tsbk.DataGrant && pendingDataHz == null && toFollow == null && now - lastDataGrant >= 4_000L) {
                    val dataHz = p25Log.inputHz(it.inputChannel) ?: p25Log.hz(it.channel)
                    if (dataHz != null) {
                        pendingDataHz = kotlin.math.round(dataHz * dongleRatio()).toLong()
                        lastDataGrant = now
                    }
                }
                val calls = p25Log.takeCalls()
                if (calls.isNotEmpty()) activity(Mode.P25)
                appContext?.let { c -> P25History.append(c, calls) }
                if (logAll) for (c in calls) logHeard("P25 call" + (c.tg?.let { " talkgroup $it" } ?: "") + (c.target?.let { " to radio $it" } ?: "") +
                    (c.source?.let { " from radio $it" } ?: "") + (c.hz?.let { " on %.4f MHz".format(java.util.Locale.US, it / 1e6) } ?: "") +
                    (if (c.encrypted) ", encrypted" else "") + (if (c.emergency) ", emergency" else "") + (if (c.phase2) ", Phase 2" else ""))
                val hold = p25Hold
                if (p25Inputs && pending == null && now - lastInput >= INPUT_GAP_MS) {
                    calls.lastOrNull { it.source != null && it.channel != null && (hold == null || it.tg == hold) }?.let { c ->
                        p25Log.inputHz(c.channel!!)?.let { hz -> pending = c to hz; lastInput = now }
                    }
                }
                val listen = p25Listen
                val voice = voiceRx != null
                if ((listen != Listen.OFF || hold != null) && !p25Mute && toFollow == null && (!voice || !voiceBusy && voiceNext.get() == null)) {
                    val ok = calls.filter { !it.encrypted && !it.phase2 && it.hz != null &&
                        (if (hold != null) it.tg == hold else !p25LockedOut(it.tg) && (listen == Listen.ALL || p25IsWatched(it.tg) || p25IsPriority(it.tg))) }
                    (ok.lastOrNull { p25IsPriority(it.tg) } ?: ok.lastOrNull())?.let { toFollow = it }
                    // A priority call that cut the one playing: its channel, as the site repeats it.
                    p25Wanted?.let { (tg, at) ->
                        if (toFollow != null || now - at > PRIORITY_WAIT_MS) p25Wanted = null
                        else p25Log.rows().firstOrNull { r -> r.tg == tg && r.lastAt == now && !r.encrypted && !r.phase2 && r.lastHz != null }?.let { r ->
                            toFollow = P25History.Call(now, r.tg, null, r.lastSource, r.lastChannel, r.lastHz, r.emergency, r.encrypted, null, r.phase2)
                            p25Wanted = null
                        }
                    }
                }
                // A second SDR plays it: the first stays here.
                var handed: P25History.Call? = null
                if (voice) toFollow?.let { c -> toFollow = null; if (voiceNext.compareAndSet(null, c)) handed = c }
                if (p25Record && hold == null && toRecord == null && now - lastRecord >= RECORD_GAP_MS) {
                    calls.lastOrNull { !it.encrypted && !it.phase2 && it.hz != null && it !== toFollow && it !== handed }?.let { toRecord = it; lastRecord = now }
                }
                if (now - lastStatus >= 2_000L && !halted) { lastStatus = now; status = "$deviceLabel · P25 · control channel $where · $messages messages" +
                    (p25Playing?.let { c -> " · RX2 playing " + (c.tg?.let { "talkgroup $it" } ?: "a private call") } ?: "") + turnNote() }
            }
            if (lost) p25Lock = null
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 ${if (lost) "control channel went quiet" else "turn over or stopped"} after $messages messages (${hunt.blocks} blocks in all), " +
                p25Log.rows().let { r -> "${r.size} talkgroups / private calls, ${r.sumOf { it.calls }} calls" } +
                (if (inputs > 0) ", $inputs input checks, $heard radios heard nearby" else "") +
                (if (inbounds > 0) ", $inbounds control channel input checks, ${nearby.size} radios heard calling the site nearby" else "") +
                (if (recorded > 0) ", $recorded calls recorded" else "") +
                (if (followed > 0) ", $followed calls played" else ""))
        }
        speaker?.release(); speaker = null
    }

    /** Settings › Listen for radios nearby is on, nothing else is waiting, and the last listen to the control channel's input was a while ago. */
    private fun inboundDue(last: Long) = p25Inputs && p25Hold == null && System.currentTimeMillis() - last >= INBOUND_GAP_MS

    /** How this dongle's frequencies relate to the site's own: the control channel as heard over as announced (1 when unknown). */
    private fun dongleRatio(): Double {
        val lock = p25Lock ?: return 1.0
        val announced = p25Log.summary().site?.channel?.let(p25Log::hz) ?: return 1.0
        val r = lock.hz.toDouble() / announced
        return if (kotlin.math.abs(r - 1) <= KNOWN_PPM) r else 1.0
    }

    /** Where the radios transmit to the control channel [lock] (as this dongle hears it), once the site's channel table said so. */
    private fun controlInput(lock: P25Hunt.Lock): Long? {
        val site = p25Log.summary().site ?: return null
        val input = p25Log.inputHz(site.channel) ?: return null
        val down = p25Log.hz(site.channel) ?: return null
        // Only when the channel the site names is the one being listened to (not a secondary that didn't say so).
        if (kotlin.math.abs(lock.hz.toDouble() / down - 1) > KNOWN_PPM) return null
        return kotlin.math.round(input * dongleRatio()).toLong()
    }

    /** The site's other control channels and its neighbours', as this dongle hears them (empty before a site was heard). */
    private fun alternates(): List<Long> {
        val r = dongleRatio()
        return p25Log.alternates().map { kotlin.math.round(it * r).toLong() }.filter { hz -> p25Lock?.let { kotlin.math.abs(it.hz - hz) <= 6_250L } != true }
    }

    /**
     * The last control channel that decoded leads: a site announcing many alternates pushed it past the hunt's first tries.
     * One channel heard a few hundred Hz apart (announced vs measured) is tried once: a tester's log tried it twice in a row.
     */
    internal fun firstTries(remembered: List<Long>, alternates: List<Long>): List<Long> {
        val out = ArrayList<Long>()
        for (hz in remembered.take(1) + alternates + remembered.drop(1)) if (out.none { kotlin.math.abs(it - hz) <= 6_250L }) out += hz
        return out
    }

    /** Control channels this dongle found on earlier runs, newest first (kept on the phone only). */
    private fun rememberedLocks(): List<Long> = appContext?.let { c -> org.tucsoncommunity.kokoho.util.Prefs.p25Known(c).map { it.hz } }.orEmpty()

    private fun rememberLock(lock: P25Hunt.Lock) { appContext?.let { org.tucsoncommunity.kokoho.util.Prefs.addP25Known(it, lock) } }

    /**
     * Plays [call] live from its voice channel until it ends, goes quiet, or listening stops ([FOLLOW_MAX_MS] at most,
     * unless its talkgroup is held);
     * false when no voice was heard. Frequency kept off the log.
     */
    private fun followCall(sdr: SdrDevice, call: P25History.Call, stop: () -> Boolean, rx: String? = null, own: android.media.AudioTrack? = null): Boolean {
        val hz = call.hz ?: return false
        val who = deviceLabel + (rx?.let { " $it" } ?: "")
        val out = own ?: speaker ?: runCatching { newSpeaker() }.onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 no audio output - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
            .getOrNull()?.also { speaker = it } ?: return false
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        var started = false
        val heard = if (saveCalls) ArrayList<ShortArray>() else null
        val raw = if (logAll) P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate) else null
        // A priority talkgroup's call announced on this voice channel (not while one is held, nor when this one is a priority).
        var priority: Int? = null
        val otherCall = { _: Int, tg: Int ->
            if (priority == null && p25Hold == null && tg != call.tg && p25IsPriority(tg) && !p25IsPriority(call.tg) && !p25LockedOut(tg)) priority = tg
        }
        val follow = P25Follow(INPUT_OFFSET_HZ.toDouble(), lsm = p25Lock?.lsm == true, grantClear = !call.encrypted, onOtherCall = otherCall,
            onPosition = { p -> position(p, hz, p25Lock?.nac) }) { pcm ->
            heard?.add(pcm.copyOf())
            // A little silence first: voice comes in 180 ms bursts, and the buffer shouldn't run dry between them.
            if (!started) { started = true; out.write(ShortArray(ImbeDecoder.RATE / 5), 0, ImbeDecoder.RATE / 5, android.media.AudioTrack.WRITE_NON_BLOCKING) }
            out.write(pcm, 0, pcm.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
            org.tucsoncommunity.kokoho.util.Voice.radioHeard()
        }
        p25Playing = call
        if (rx == null) status = "$deviceLabel · P25 · playing ${call.tg?.let { "talkgroup $it" } ?: "a private call"}" + turnNote()
        out.play()
        val start = System.currentTimeMillis()
        var fails = 0
        val ahead = ReadAhead(sdr, buf.size)
        try {
            var talker: Int? = null
            while (!stop() && !p25Mute && !follow.ended && fails < STALL_CHUNKS && priority == null &&
                follow.quietS < (if (follow.frames == 0) FOLLOW_START_S else FOLLOW_QUIET_S)) {
                val hold = p25Hold
                if (if (hold != null) hold != call.tg else p25Listen == Listen.OFF || System.currentTimeMillis() - start >= FOLLOW_MAX_MS) break
                val n = ahead.read(buf)
                if (n <= 0) { fails++; continue }
                fails = 0 // stalls in a row end it, not stalls over a long call
                follow.feed(buf, n / 2)
                raw?.takeIf { it.samples < it.rate * P25Record.RAW_MAX_S }?.feed(buf, n / 2)
                if (follow.talker != talker && rx == null) { talker = follow.talker
                    status = "$deviceLabel · P25 · playing ${call.tg?.let { "talkgroup $it" } ?: "a private call"} · radio $talker" + turnNote() }
            }
        } finally { ahead.close(); p25Playing = null; out.stop() } // stop: what's buffered still plays
        saveRaw(raw, hz, start)
        priority?.let { p25Wanted = it to System.currentTimeMillis() }
        val why = follow.endedBy ?: when {
            priority != null -> "priority call" + (if (logAll) " on talkgroup $priority" else "")
            stop() || p25Mute -> "stopped"
            fails >= STALL_CHUNKS -> "no samples"
            follow.frames == 0 -> "no voice heard"
            follow.quietS >= FOLLOW_QUIET_S -> "voice lost for 2 s"
            else -> "listening changed"
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$who: P25 call " + (if (follow.frames > 0) "played (%.1f s)".format(java.util.Locale.US, follow.frames * 0.18) else "not played") +
            ", ended: $why" + (if (follow.garbled > 0) ", ${follow.garbled} garbled frames skipped" else "") + dataNote(follow))
        val ctx = appContext
        if (heard != null && follow.frames > 0 && ctx != null) runCatching { P25Record.saveSpeech(ctx, call, heard, follow.talker) }
            .onSuccess { P25Transcribe.enqueue(ctx, it, heard) }
            .onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$who: P25 call sound not saved - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
        return follow.frames > 0
    }

    /** Log everything: a followed signal's raw I/Q kept for decoding elsewhere ([P25Record.saveRaw]); under a second isn't. */
    private fun saveRaw(raw: P25Record.Baseband?, hz: Long, time: Long) {
        val ctx = appContext ?: return
        if (raw == null || raw.samples < raw.rate) return
        runCatching { P25Record.saveRaw(ctx, time, hz, raw.wav()) }
            .onSuccess { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: raw I/Q saved (%.1f s at %d Hz)".format(java.util.Locale.US, raw.samples.toDouble() / raw.rate, raw.rate)) }
            .onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: raw I/Q not saved - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
    }

    /** 8 kHz mono speech out, as media (so it goes to the car or headphones like other audio). */
    private fun newSpeaker(rate: Int = ImbeDecoder.RATE): android.media.AudioTrack = android.media.AudioTrack.Builder()
        .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate)
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
        .setTransferMode(android.media.AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(rate) // half a second
        .build()

    /** Records [P25Record.SECONDS] of [call]'s voice channel to a file; false when nothing was saved. Frequency kept off the log. */
    private fun recordCall(sdr: SdrDevice, call: P25History.Call): Boolean {
        val ctx = appContext ?: return false
        val hz = call.hz ?: return false
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return false
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val rec = P25Record.Baseband(INPUT_OFFSET_HZ, sdr.sampleRate)
        var fails = 0
        ReadAhead(sdr, buf.size).use { ahead ->
            while (rec.samples < P25Record.SECONDS * P25Record.RATE && !halted && fails < STALL_CHUNKS) {
                val n = ahead.read(buf)
                if (n <= 0) { fails++; continue }
                fails = 0
                rec.feed(buf, n / 2)
            }
        }
        if (rec.samples < P25Record.RATE) return false
        val wav = rec.wav()
        runCatching { P25Record.save(ctx, call, wav) }.onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 recording not saved - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}"); return false }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: P25 call recorded (%.1f s, %d KB)".format(java.util.Locale.US, rec.samples.toDouble() / P25Record.RATE, wav.size / 1024))
        return true
    }

    /** A call's input level in dB above the noise, or null when the tuner didn't get there. Frequency kept off the log. */
    private fun measureInput(sdr: SdrDevice, hz: Long): Int? {
        if (!sdr.tune(hz - INPUT_OFFSET_HZ)) return null
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        val iq = ByteArray(XFER * INPUT_READS)
        var got = 0
        for (i in 0 until INPUT_READS) {
            val n = sdr.read(buf)
            if (n <= 0) break
            System.arraycopy(buf, 0, iq, got, n); got += n
        }
        if (got < 2 * 1024) return null
        return RadioWatch.channelSnrDb(RadioWatch.powerSpectrum(iq, got / 2), sdr.sampleRate, INPUT_OFFSET_HZ)
    }

    /**
     * Holds [tuneHz] for the waterfall screen: a row of the ~2 MHz around it every few tens of ms. With [listen] on,
     * it's also played: tuned [INPUT_OFFSET_HZ] below so the channel sits clear of the centre spike, read without gaps.
     */
    private fun runTuned(sdr: SdrDevice, name: String) {
        val hz = tuneHz ?: return
        val listening = listen
        val center = if (listening) hz - INPUT_OFFSET_HZ else hz
        sdr.setSampleRate(SAMPLE_RATE)
        sdr.setGain(GAIN_TENTHS_DB)
        val mhz = "%.3f MHz".format(java.util.Locale.US, hz / 1e6)
        val still = { !halted && !sdr.lost && tuneHz == hz && listen == listening && !reapplyNow }
        if (!sdr.tune(center)) {
            org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: the tuner didn't lock on $mhz")
            status = "$deviceLabel · waterfall: the tuner can't tune to $mhz"
            while (still()) Thread.sleep(100)
            return
        }
        sdr.resetBuffer()
        val buf = ByteArray(XFER)
        repeat(sdr.settleReads) { sdr.read(buf) }
        // Listening: the channel demodulated to the speaker; without an audio output the waterfall carries on alone.
        var speakerOut: android.media.AudioTrack? = null
        val demod = if (!listening) null else AudioDemod(AudioDemod.modeFor(hz), INPUT_OFFSET_HZ, sdr.sampleRate) { pcm, n ->
            speakerOut?.write(pcm, 0, n)
        }
        // Narrow FM: an MDC-1200 burst names the radio keying up (unit ID, or an emergency), shown on the status line.
        var mdcCount = 0
        demod?.takeIf { it.mode == AudioDemod.Mode.NFM }?.let { d ->
            val mdc = Mdc1200(d.audioRate) { p ->
                mdcCount++
                status = "$deviceLabel · waterfall on $mhz · listening, ${d.mode.label} · ${p.label}"
                if (logAll) logHeard("MDC-1200 on $mhz: ${p.label}, opcode %02X argument %02X".format(p.op, p.arg))
            }
            d.tap = mdc::sample
        }
        if (demod != null) speakerOut = runCatching { newSpeaker(demod.audioRate).also { it.play() } }
            .onFailure { org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: no audio output for listening - ${org.tucsoncommunity.kokoho.util.HwLog.describe(it)}") }
            .getOrNull()
        val ahead = if (listening) ReadAhead(sdr, XFER) else null
        val what = demod?.let { "listening, ${it.mode.label}" } ?: "radio sweep paused"
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: waterfall on $mhz ($what)")
        status = "$deviceLabel · waterfall on $mhz · " + (if (demod != null && speakerOut == null) "no audio output" else what)
        val iq = ByteArray(XFER * TUNED_READS)
        var lastRow = 0L; var lastCheck = System.currentTimeMillis(); var fails = 0; var lastHeard = 0L
        try { while (still()) {
            if (System.currentTimeMillis() - lastCheck >= 2_000L) { lastCheck = System.currentTimeMillis(); if (gone(name)) break }
            var got = 0
            for (i in 0 until TUNED_READS) {
                val n = ahead?.read(buf) ?: sdr.read(buf)
                if (n <= 0) break
                demod?.feed(buf, n / 2)
                if (demod?.open == true && speakerOut != null) org.tucsoncommunity.kokoho.util.Voice.radioHeard()
                System.arraycopy(buf, 0, iq, got, n); got += n
            }
            if (got < 2 * 1024) {
                if (++fails % STALL_CHUNKS == 0) sdr.resetBuffer()
                continue
            }
            fails = 0
            val now = System.currentTimeMillis()
            val logNow = now - lastHeard >= TUNED_LOG_MS && logAll
            if (!logNow) continue
            val psd = RadioWatch.powerSpectrum(iq, got / 2)
            lastHeard = now; logHeard("waterfall on $mhz: ${P25Hunt.heard(P25Hunt.candidates(center, psd, sdr.sampleRate))}")
        } } finally {
            ahead?.close()
            speakerOut?.let { runCatching { it.stop(); it.release() } }
        }
        org.tucsoncommunity.kokoho.util.HwLogs.sdr.log("$deviceLabel: waterfall left $mhz" + (if (listening) ", stopped listening" else "") +
            (if (mdcCount > 0) ", $mdcCount MDC-1200 bursts" else ""))
    }
}
