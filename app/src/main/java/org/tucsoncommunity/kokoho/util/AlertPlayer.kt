package org.tucsoncommunity.kokoho.util

import org.tucsoncommunity.kokoho.data.AlertKind
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.tucsoncommunity.kokoho.detect.Tier

/**
 * Plays match alerts directly (synthesized beeps, a vibration pattern
 * that encodes the confidence tier, optional spoken announcement).
 */
object AlertPlayer {

    private fun phoneAttributes(context: Context, contentType: Int): AudioAttributes = AudioAttributes.Builder()
        .setUsage(Prefs.alertVolume(context).usage)
        .setContentType(contentType)
        .build()

    private fun toneAttributes(context: Context) =
        phoneAttributes(context, AudioAttributes.CONTENT_TYPE_SONIFICATION)

    private fun alertSpeech(context: Context) =
        phoneAttributes(context, AudioAttributes.CONTENT_TYPE_SPEECH)

    private val main = Handler(Looper.getMainLooper())
    private var focusRequest: AudioFocusRequest? = null
    private var focusReleaseRunnable: Runnable? = null
    internal val hasActiveFocusForTest: Boolean get() = focusRequest != null

    /** [off]: the ways this device's watchlist entry says not to alert ([AlertKind]). */
    fun play(context: Context, tier: Tier, spoken: String?, following: Boolean = false, off: Set<AlertKind> = emptySet()) {
        val muted = Prefs.alertsSilenced(context)
        val willSpeak = !muted && spoken != null && AlertKind.VOICE !in off && Prefs.voiceEnabled(context)
        var beepMs = 0
        if (!muted && AlertKind.SOUND !in off && Prefs.soundEnabled(context) && ringerAllowsSound(context)) {
            val detector = Prefs.detectorSound(context)
            duckOthers(context, if (detector) 3_500L else 1_800L)
            val beeps = when (tier) { Tier.STRONG -> 3; Tier.MEDIUM -> 2; else -> 1 }
            val attrs = toneAttributes(context)
            beepMs = if (detector) {
                val chosen = Prefs.detectorEffect(context)
                val clip = SoundClips.Clip.effect(when {
                    chosen != 0 -> chosen
                    following -> 4
                    beeps == 3 -> 1
                    beeps == 2 -> 2
                    else -> 3
                })
                SoundClips.play(context, attrs, clip).takeIf { it > 0 }
                    ?: Beeper.playTones(attrs, Beeper.detectorAlert(if (following) 3 else beeps))
            } else Beeper.play(attrs, Beeper.pattern(beeps, following))
            if (beepMs > 0) {
                alertSoundUntil = System.currentTimeMillis() + beepMs
                scheduleFocusRelease(context, beepMs + 250L)
            } else {
                abandonFocus(context)
            }
        }
        if (AlertKind.VIBRATE !in off && Prefs.vibrateEnabled(context)) {
            val pattern = when {
                following -> longArrayOf(0, 600, 150, 150, 150, 600)
                tier == Tier.STRONG -> longArrayOf(0, 220, 120, 220, 120, 220)
                tier == Tier.MEDIUM -> longArrayOf(0, 250, 150, 250)
                else -> longArrayOf(0, 300)
            }
            vibrate(context, pattern)
        }
        if (willSpeak) {
            val app = context.applicationContext
            val attrs = alertSpeech(context)
            val priority = when {
                following -> VoiceQueue.FOLLOWING
                tier == Tier.STRONG -> VoiceQueue.STRONG
                tier == Tier.MEDIUM -> VoiceQueue.PROBABLE
                else -> VoiceQueue.WEAK
            }
            if (beepMs > 0) main.postDelayed({ Voice.say(app, spoken!!, priority, attrs) }, beepMs + 150L)
            else Voice.say(app, spoken!!, priority, attrs)
        }
    }

    fun tick(context: Context) {
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !ringerAllowsSound(context)) return
        if (System.currentTimeMillis() < alertSoundUntil) return
        val attrs = toneAttributes(context)
        if (Prefs.detectorSound(context)) detectorTick(context, attrs) else Beeper.play(attrs, listOf(70 to 0))
    }

    private fun detectorTick(context: Context, attrs: AudioAttributes) {
        val tick = SoundClips.Clip.tick(Prefs.detectorEffect(context).takeIf { it != 0 } ?: 1)
        if (SoundClips.play(context, attrs, tick) == 0) Beeper.playTones(attrs, Beeper.detectorTick)
    }

    fun previewEffect(context: Context, effect: Int) {
        main.removeCallbacks(retryPreview)
        val clip = SoundClips.Clip.effect(effect.takeIf { it != 0 } ?: 1)
        val attrs = toneAttributes(context)
        if (SoundClips.playPreview(context, attrs, clip)) return
        retryPreview = Runnable { SoundClips.playPreview(context, attrs, clip) }
        main.postDelayed(retryPreview, 250L)
    }

    private var retryPreview = Runnable { }

    fun stopPreview(stopIntro: Boolean) {
        main.removeCallbacks(retryPreview)
        SoundClips.stopPreview()
        if (stopIntro) SoundClips.stopIntro()
    }

    fun testIntro(context: Context, onDone: () -> Unit): Boolean {
        stopPreview(false)
        if (SoundClips.introPlaying()) { SoundClips.stopIntro(); return false }
        SoundClips.playIntro(context, toneAttributes(context)) { main.post(onDone) }
        return true
    }

    @Volatile private var alertSoundUntil = 0L

    fun preload(context: Context) {
        if (Prefs.detectorSound(context)) {
            SoundClips.preload(context, toneAttributes(context))
        }
    }

    fun locateTick(context: Context) {
        val attrs = toneAttributes(context)
        if (Prefs.detectorSound(context)) detectorTick(context, attrs) else Beeper.play(attrs, listOf(60 to 0))
    }

    fun startup(context: Context) {
        val intro = Prefs.scanIntro(context)
        if (!intro && !(Prefs.detectorSound(context) && Prefs.startupSweep(context))) return
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !ringerAllowsSound(context)) return
        val attrs = toneAttributes(context)
        if (intro) SoundClips.playIntro(context, attrs) else Beeper.playTones(attrs, Beeper.detectorStartup)
    }

    fun stopIntro() = SoundClips.stopIntro()

    fun gpsConnected(context: Context) {
        if (Prefs.detectorSound(context) && Prefs.gpsVoice(context)) announce(context, "GPS connected")
    }

    /** Crisp rising two-tone chime when an external USB sensor connects. Respects mute/ringer rules like [tick]. */
    fun usbConnected(context: Context) {
        if (Prefs.alertsSilenced(context) || !Prefs.soundEnabled(context) || !ringerAllowsSound(context)) return
        val attrs = toneAttributes(context)
        Beeper.playTones(attrs, Beeper.usbConnected)
    }

    /** Falling unplug alert tone + short double vibration when an external USB sensor disconnects or stalls. */
    fun usbDropped(context: Context) {
        if (!Prefs.alertsSilenced(context) && Prefs.soundEnabled(context) && ringerAllowsSound(context)) {
            val attrs = toneAttributes(context)
            Beeper.playTones(attrs, Beeper.usbDropped)
        }
        if (Prefs.vibrateEnabled(context)) {
            vibrate(context, longArrayOf(0, 90, 80, 120))
        }
    }

    fun announce(context: Context, text: String) {
        if (Prefs.alertsSilenced(context)) return
        Voice.say(context.applicationContext, text, VoiceQueue.STRONG, alertSpeech(context))
    }

    fun callout(context: Context, text: String) {
        if (Prefs.alertsSilenced(context) || !Prefs.voiceEnabled(context)) return
        Voice.say(context.applicationContext, text, VoiceQueue.STRONG, alertSpeech(context))
    }

    /** The Settings "Test voice" button: speaks right away with the chosen voice and speed. */
    fun testVoice(context: Context, short: Boolean = Prefs.shortVoice(context)) {
        Voice.test(context.applicationContext, if (short) "Body cam" else "Kokoho voice alerts. Axon body camera nearby.",
            alertSpeech(context))
    }

    /**
     * Silent and vibrate ringer modes, and Do Not Disturb, mute the beeps on the
     * phone (vibration still runs) - like the notification sound they replace.
     */
    private fun ringerAllowsSound(context: Context): Boolean {
        val mode = context.getSystemService(AudioManager::class.java)?.ringerMode
        if (mode == AudioManager.RINGER_MODE_SILENT || mode == AudioManager.RINGER_MODE_VIBRATE) return false
        val filter = context.getSystemService(android.app.NotificationManager::class.java)?.currentInterruptionFilter
        return filter == null || filter == android.app.NotificationManager.INTERRUPTION_FILTER_ALL ||
            filter == android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /** Short "may duck" focus so music dips under the alert, then comes back. */
    @Synchronized
    private fun duckOthers(context: Context, forMs: Long) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        focusReleaseRunnable?.let { main.removeCallbacks(it) }
        focusReleaseRunnable = null
        focusRequest?.let { am.abandonAudioFocusRequest(it) }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(alertSpeech(context))
            .build()
        focusRequest = req
        am.requestAudioFocus(req)
        scheduleFocusReleaseLocked(am, req, forMs)
    }

    @Synchronized
    private fun scheduleFocusRelease(context: Context, forMs: Long) {
        val req = focusRequest ?: return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        scheduleFocusReleaseLocked(am, req, forMs)
    }

    private fun scheduleFocusReleaseLocked(am: AudioManager, req: AudioFocusRequest, forMs: Long) {
        focusReleaseRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            synchronized(this) {
                if (focusRequest === req) {
                    runCatching { am.abandonAudioFocusRequest(req) }
                    focusRequest = null
                    focusReleaseRunnable = null
                }
            }
        }
        focusReleaseRunnable = r
        main.postDelayed(r, forMs.coerceAtLeast(100L))
    }

    @Synchronized
    fun abandonFocus(context: Context) {
        focusReleaseRunnable?.let { main.removeCallbacks(it) }
        focusReleaseRunnable = null
        val req = focusRequest ?: return
        focusRequest = null
        context.getSystemService(AudioManager::class.java)?.let { am ->
            runCatching { am.abandonAudioFocusRequest(req) }
        }
    }

    fun vibrate(context: Context, pattern: LongArray) {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() != true) return
        vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    fun shutdown(context: Context? = null) {
        main.removeCallbacks(retryPreview)
        context?.let { abandonFocus(it) }
        SoundClips.releaseAll()
        Voice.shutdown()
    }
}
