package org.tucsoncommunity.kokoho

import android.app.Application
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.Location
import android.media.AudioAttributes
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoViews
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.MapLibreEngine
import org.tucsoncommunity.kokoho.util.AlertPlayer
import org.tucsoncommunity.kokoho.util.NotificationHelper
import org.tucsoncommunity.kokoho.util.Voice
import org.tucsoncommunity.kokoho.util.VoiceQueue
import java.io.File
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoPowerAndAnrHygieneTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        PassByWifiScanScheduler.reset()
        KokohoHubClient.clearCachedObjects()
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
        NotificationHelper.resetForTest()
        ShadowTextToSpeech.reset()
        Voice.shutdown()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        PassByWifiScanScheduler.reset()
        KokohoHubClient.clearCachedObjects()
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
        NotificationHelper.resetForTest()
        AlertPlayer.shutdown(ctx)
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---- 1. MapLibre TextureView + Hidden-Tab Pause ----

    @Test
    fun mapLibreEngineOptionsEnableTextureModeToAvoidSurfaceDestroyedAnr() {
        val opts = MapLibreEngine.createMapOptions(ctx)
        assertTrue(
            "MapLibre must use TextureView (textureMode=true) to avoid SurfaceView surfaceDestroyed ANR",
            opts.textureMode
        )
    }

    @Test
    fun switchingAwayFromMapTabPausesMapHostAndStopsMapGpsAndResumesOnReturn() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = controller.get()

        // Default startup tab is MONITOR: Map host must start paused/hidden.
        assertEquals(KokohoViews.Tab.MONITOR, act.kokohoViews.currentTab)
        assertFalse("Map host must not be visible on MONITOR startup", act.panes.mapHostVisible)

        // Switch to MAP tab -> Map host becomes visible and attaches MapFragment.
        act.kokohoViews.selectTab(KokohoViews.Tab.MAP)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Map host must be visible on Tab.MAP", act.panes.mapHostVisible)
        val mapFrag = act.panes.mapFragment()
        assertNotNull("MapFragment must be attached when Tab.MAP is selected", mapFrag)
        assertTrue("MapFragment hostTabVisible must be true on Tab.MAP", mapFrag!!.isHostTabVisibleForTest)

        // Switch away to CAPTURE -> MapFragment must pause GL and stop map GPS immediately.
        act.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Map host must be hidden on Tab.CAPTURE", act.panes.mapHostVisible)
        assertFalse("MapFragment hostTabVisible must be false when hidden", mapFrag.isHostTabVisibleForTest)
        assertFalse("MapFragment GPS must be stopped when hidden", mapFrag.isGpsListeningForTest())

        // Switch away to SEARCH -> remains paused.
        act.kokohoViews.selectTab(KokohoViews.Tab.MONITOR)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(mapFrag.isHostTabVisibleForTest)
        assertFalse(mapFrag.isGpsListeningForTest())

        // Switch back to MAP -> resumes cleanly.
        act.kokohoViews.selectTab(KokohoViews.Tab.MAP)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(act.panes.mapHostVisible)
        assertTrue("MapFragment must resume cleanly on return to Tab.MAP", mapFrag.isHostTabVisibleForTest)

        controller.pause().stop().destroy()
    }

    // ---- 2. Wakelock Release + Notification Dedup + Stationary Screen-Off GPS/BLE/Wi-Fi ----

    @Test
    fun withWakeSliceReleasesWakeLockOnNormalReturnAndOnException() {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kokoho::TestSliceLock")
        lock.setReferenceCounted(false)

        var heldInside = false
        val value = ScanForegroundService.withWakeSlice(lock, maxMs = 3_000L) {
            heldInside = lock.isHeld
            42
        }
        assertEquals(42, value)
        assertTrue("WakeLock should be held inside work slice", heldInside)
        assertFalse("WakeLock MUST be released immediately after work slice", lock.isHeld)

        var caught = false
        try {
            ScanForegroundService.withWakeSlice(lock, maxMs = 3_000L) {
                assertTrue(lock.isHeld)
                throw IllegalStateException("simulated failure")
            }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse("WakeLock MUST be released even when work slice throws", lock.isHeld)
    }

    @Test
    fun serviceNotificationDeduplicatesUnchangedStatusText() {
        assertTrue(ScanForegroundService.shouldPostServiceNotification(null, "3 devices nearby"))
        assertFalse(ScanForegroundService.shouldPostServiceNotification("3 devices nearby", "3 devices nearby"))
        assertTrue(ScanForegroundService.shouldPostServiceNotification("3 devices nearby", "3 devices nearby · 1 flagged"))
    }

    @Test
    fun stationaryScreenOffRelaxesGpsAndBleAndSnapsBackImmediatelyOnMotionOrScreenOn() {
        val tracker = ScanForegroundService.StationaryMotionTracker()
        val t0 = 1_797_000_000_000L

        // Initial fix at indoor desk: not stationary until > 120s dwell.
        tracker.onFix(32.22260, -110.97470, speedMps = 0.0f, nowMs = t0)
        assertFalse(tracker.isStationary(t0 + 60_000L))

        // Tiny GPS jitter (< 15m, < 0.8 m/s) over 125s -> genuinely stationary.
        tracker.onFix(32.22263, -110.97472, speedMps = 0.2f, nowMs = t0 + 125_000L)
        assertTrue("Phone must classify as stationary after >120s within 15m at <0.8 m/s", tracker.isStationary(t0 + 125_000L))

        // Screen off + stationary + map hidden + no flagged emitter -> relaxed 60s/20m GPS & BALANCED BLE.
        assertEquals(
            ScanForegroundService.GpsPowerMode.STATIONARY_RELAXED,
            ScanForegroundService.resolveGpsPowerMode(
                isStationary = true,
                screenInteractive = false,
                mapVisible = false,
                locating = false,
                hasActiveFlagged = false
            )
        )
        assertEquals(60_000L, ScanForegroundService.GPS_STATIONARY_INTERVAL_MS)
        assertEquals(20f, ScanForegroundService.GPS_STATIONARY_MIN_DISTANCE_M, 0.001f)
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = false,
                speedMps = 0.1f,
                isStationary = true
            )
        )
        assertTrue(
            "Screen-off BLE silence threshold must widen to >= 120s",
            ScanForegroundService.computeBleSilenceThresholdMs(0.0f, screenInteractive = false) >= 120_000L
        )

        // Screen ON or Map visible or active flagged detection -> snaps back to fast GNSS & LOW_LATENCY BLE.
        assertEquals(
            ScanForegroundService.GpsPowerMode.ACTIVE_FAST,
            ScanForegroundService.resolveGpsPowerMode(
                isStationary = true,
                screenInteractive = true,
                mapVisible = false,
                locating = false,
                hasActiveFlagged = false
            )
        )
        assertEquals(
            ScanForegroundService.GpsPowerMode.ACTIVE_FAST,
            ScanForegroundService.resolveGpsPowerMode(
                isStationary = true,
                screenInteractive = false,
                mapVisible = false,
                locating = false,
                hasActiveFlagged = true
            )
        )
        assertEquals(
            ScanForegroundService.GpsPowerMode.PINPOINT_FAST,
            ScanForegroundService.resolveGpsPowerMode(
                isStationary = true,
                screenInteractive = false,
                mapVisible = false,
                locating = true,
                hasActiveFlagged = true
            )
        )
        // Stationary or walking indoors stays BALANCED even with screen on; driving (>= 6.7 m/s) or locating uses LOW_LATENCY.
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = true,
                speedMps = 0.0f,
                isStationary = true
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = true,
                speedMps = 0.0f,
                isStationary = true,
                locating = true
            )
        )

        // Anchor displacement (>= 25 m) snaps immediately out of stationary state.
        tracker.onFix(32.22290, -110.97470, speedMps = 2.5f, nowMs = t0 + 130_000L)
        assertFalse("Motion >= 25 m must snap out of stationary immediately", tracker.isStationary(t0 + 130_000L))
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = false,
                speedMps = 2.5f,
                isStationary = false
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = false,
                speedMps = 7.0f,
                isStationary = false
            )
        )

        // Wi-Fi scan pacing: >= 25s screen-on stationary, >= 45s screen-off stationary.
        assertTrue(
            ScanForegroundService.computeWifiPollDelayMs(
                prefsIntervalMs = 10_000L,
                isThrottled = true,
                cruising = false,
                screenInteractive = true
            ) >= 25_000L
        )
        assertTrue(
            ScanForegroundService.computeWifiPollDelayMs(
                prefsIntervalMs = 10_000L,
                isThrottled = true,
                cruising = false,
                screenInteractive = false
            ) >= 45_000L
        )

        var wifiScans = 0
        assertTrue(PassByWifiScanScheduler.tryRoutinePoll(t0, 0.0, screenInteractive = false) { wifiScans++; true })
        assertFalse(
            "Screen-off stationary Wi-Fi must not re-scan before 45s",
            PassByWifiScanScheduler.tryRoutinePoll(t0 + 30_000L, 0.0, screenInteractive = false) { wifiScans++; true }
        )
        assertTrue(
            "Screen-off stationary Wi-Fi must scan once 45s elapses",
            PassByWifiScanScheduler.tryRoutinePoll(t0 + 46_000L, 0.0, screenInteractive = false) { wifiScans++; true }
        )
        assertEquals(2, wifiScans)
    }

    // ---- 3. Event-Driven Two-Way Hub Sync ----

    @Test
    fun hubClientUses90sSseTimeoutGatesScreenOffTrendsAndCoalescesOutboundBursts() {
        assertTrue(
            "SSE readTimeout must be >= 90_000 ms to eliminate 28s TLS reconnect storms",
            KokohoHubClient.SSE_READ_TIMEOUT_MS >= 90_000
        )

        // Screen-off suppresses periodic /v1/trends history downloads.
        assertFalse(
            KokohoHubClient.shouldFetchTrendsHistory(
                screenInteractive = false,
                explicitWindowMs = null,
                triggeredByInboundPush = false
            )
        )
        // Screen-on allows /v1/trends.
        assertTrue(
            KokohoHubClient.shouldFetchTrendsHistory(
                screenInteractive = true,
                explicitWindowMs = null,
                triggeredByInboundPush = false
            )
        )
        // Inbound SSE push for threat/panic overrides screen-off gate on demand.
        assertTrue(
            KokohoHubClient.shouldFetchTrendsHistory(
                screenInteractive = false,
                explicitWindowMs = null,
                triggeredByInboundPush = true
            )
        )

        // Outbound push coalescer: zero wake when empty, immediate wake on first push, 5s burst coalescing.
        val coalescer = KokohoHubClient.OutboundPushCoalescer(windowMs = 5_000L)
        val t0 = 1_797_000_000_000L
        assertEquals(0, coalescer.pendingCount())
        assertTrue(coalescer.drainDue(t0).isEmpty())

        val push1 = KokohoHubClient.PendingOutboundPush(ctx, """{"n":1}""", "", "hw:mac:AA:BB:CC:DD:EE:01", true)
        val firstDelay = coalescer.enqueue("WIFI|hw:mac:AA:BB:CC:DD:EE:01", push1, t0)
        assertEquals("First observation after idle must wake immediately (0 ms)", 0L, firstDelay)
        assertEquals(1, coalescer.drainDue(t0).size)

        // Burst arriving 1s later coalesces over the remaining ~4s window, deduping same key.
        val push2a = KokohoHubClient.PendingOutboundPush(ctx, """{"n":2}""", "", "hw:mac:AA:BB:CC:DD:EE:01", true)
        val push2b = KokohoHubClient.PendingOutboundPush(ctx, """{"n":3}""", "", "hw:mac:AA:BB:CC:DD:EE:01", true)
        val push3 = KokohoHubClient.PendingOutboundPush(ctx, """{"n":4}""", "", "hw:mac:AA:BB:CC:DD:EE:02", true)
        val burstDelay = coalescer.enqueue("WIFI|hw:mac:AA:BB:CC:DD:EE:01", push2a, t0 + 1_000L)
        assertEquals(4_000L, burstDelay)
        assertNull("Already scheduled burst must return null", coalescer.enqueue("WIFI|hw:mac:AA:BB:CC:DD:EE:01", push2b, t0 + 1_500L))
        assertNull(coalescer.enqueue("BLE|hw:mac:AA:BB:CC:DD:EE:02", push3, t0 + 2_000L))
        val drained = coalescer.drainDue(t0 + 5_000L)
        assertEquals("Burst should coalesce to 2 unique keys keeping latest payload", 2, drained.size)
        assertEquals("""{"n":3}""", drained[0].json)
        assertEquals("""{"n":4}""", drained[1].json)
    }

    // ---- 4. Lean Batched FieldTelemetryLogger ----

    @Test
    fun fieldTelemetryLoggerDeduplicatesRawFramesAndEnforces20MbCapWhilePreservingReplayRecords() {
        FieldTelemetryLogger.setEnabled(ctx, true)
        val nowMs = System.currentTimeMillis()
        val dayStamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(nowMs))

        // 1.5s unchanged (sensor, id, rssi) burst dedup while moving
        val movingLoc = Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            speed = 5.0f
        }
        FieldTelemetryLogger.logRawSensorFrame(
            context = ctx, sensor = "BLE", identifier = "AA:BB:CC:DD:EE:FF",
            ssidOrName = "APX", rawRssiDbm = -68, snrDb = null, freqMhz = null, userLoc = movingLoc, tsMs = nowMs
        )
        // Same sensor/id/rssi 500ms later -> dropped
        FieldTelemetryLogger.logRawSensorFrame(
            context = ctx, sensor = "BLE", identifier = "AA:BB:CC:DD:EE:FF",
            ssidOrName = "APX", rawRssiDbm = -68, snrDb = null, freqMhz = null, userLoc = movingLoc, tsMs = nowMs + 500L
        )
        // Changed RSSI 600ms later -> kept
        FieldTelemetryLogger.logRawSensorFrame(
            context = ctx, sensor = "BLE", identifier = "AA:BB:CC:DD:EE:FF",
            ssidOrName = "APX", rawRssiDbm = -62, snrDb = null, freqMhz = null, userLoc = movingLoc, tsMs = nowMs + 600L
        )
        // Same RSSI >= 1500ms later -> kept
        FieldTelemetryLogger.logRawSensorFrame(
            context = ctx, sensor = "BLE", identifier = "AA:BB:CC:DD:EE:FF",
            ssidOrName = "APX", rawRssiDbm = -62, snrDb = null, freqMhz = null, userLoc = movingLoc, tsMs = nowMs + 2_200L
        )
        assertEquals("Exactly 3 non-duplicate RAW_FRAME lines should be buffered", 3, FieldTelemetryLogger.pendingRawCountForTest())
        FieldTelemetryLogger.flushBlocking(ctx)
        assertEquals(0, FieldTelemetryLogger.pendingRawCountForTest())

        // Enforce 20 MB daily cap on RAW_FRAME lines
        FieldTelemetryLogger.setDailyRawBytesForTest(dayStamp, FieldTelemetryLogger.MAX_DAILY_RAW_BYTES)
        FieldTelemetryLogger.logRawSensorFrame(
            context = ctx, sensor = "WIFI", identifier = "11:22:33:44:55:66",
            ssidOrName = "TestNet", rawRssiDbm = -55, snrDb = null, freqMhz = 2437, userLoc = null, tsMs = nowMs + 5_000L
        )
        assertEquals("RAW_FRAME above 20 MB daily cap must be dropped", 0, FieldTelemetryLogger.pendingRawCountForTest())

        // Replay-critical records (EVAL_PASS & USER_INTERACTION) must STILL be written despite RAW_FRAME cap!
        FieldTelemetryLogger.recordUserInteraction(ctx, "OPEN_DETAILS", "ent-1", agency = "DHS_ICE")
        FieldTelemetryLogger.recordEvaluationPass(
            context = ctx,
            nowMs = nowMs + 10_000L,
            userLoc = Location("gps").apply { latitude = 32.2226; longitude = -110.9747 },
            rawObservations = listOf(
                KokohoPostureEngine.RawSensorReportCandidate(
                    facetKey = "hw:mac:AA:BB:CC:DD:EE:FF",
                    modality = "BLE",
                    agency = KokohoAgency.DHS_ICE,
                    label = "Axon Body",
                    signalDb = -62.0,
                    rawLat = 32.2226,
                    rawLon = -110.9747,
                    propClass = "GROUND_DIRECT",
                    uncertaintyRadiusM = 25.0,
                    isDerived = false,
                    localSightings = 2,
                    isFlagged = true,
                    ssidHint = null,
                    additionalFacets = emptyList()
                )
            ),
            activeThreats = emptyList()
        )
        // Wait briefly for Dispatchers.IO append
        val file = File(FieldTelemetryLogger.getTelemetryDir(ctx), "field_telemetry_$dayStamp.jsonl")
        val deadline = System.currentTimeMillis() + 3_000L
        var content = ""
        while (System.currentTimeMillis() < deadline) {
            if (file.exists()) {
                content = file.readText()
                if (content.contains("\"USER_INTERACTION\"") && content.contains("\"EVAL_PASS\"")) break
            }
            Thread.sleep(25L)
        }
        val lines = content.lines().filter { it.isNotBlank() }
        assertEquals("Only the 3 pre-cap RAW_FRAME lines may be present", 3, lines.count { it.contains("\"RAW_FRAME\"") })
        assertTrue("USER_INTERACTION must be preserved past RAW_FRAME cap", content.contains("\"USER_INTERACTION\""))
        assertTrue("EVAL_PASS must be preserved past RAW_FRAME cap", content.contains("\"EVAL_PASS\""))
    }

    // ---- 5. Screen-Off Camera Unbind & AudioMix Cleanup ----

    @Test
    fun mainActivityOnPauseUnbindsCaptureCameraAndStopsSensorsAndOnlyRebindsOnCaptureTab() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act = controller.get()

        act.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
        val captureView = act.kokohoViews.captureView
        assertNotNull(captureView)
        val unbindsBefore = captureView!!.cameraUnbindCountForTest

        // Screen off / Activity pause -> must unbind camera & stop orientation sensors immediately!
        controller.pause()
        assertTrue("onHostPause must mark host paused", captureView.isHostPausedForTest)
        assertFalse("Orientation sensors must be unregistered on pause", captureView.orientationSensorsRegisteredForTest)
        assertTrue("Camera unbind must run on Activity.onPause()", captureView.cameraUnbindCountForTest > unbindsBefore)

        // Switch tab to MONITOR while paused, then resume -> camera must NOT bind while on MONITOR!
        act.kokohoViews.selectTab(KokohoViews.Tab.MONITOR)
        val bindsBeforeResumeOnMonitor = captureView.cameraBindAttemptCountForTest
        controller.resume()
        assertEquals(
            "Resuming on MONITOR tab must not bind Capture camera",
            bindsBeforeResumeOnMonitor,
            captureView.cameraBindAttemptCountForTest
        )
        assertFalse(captureView.orientationSensorsRegisteredForTest)

        controller.pause().stop().destroy()
    }

    @Test
    fun voiceAbandonsAudioFocusAndShutsDownIdleTtsEngineToPreventAudioMixLeak() {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).build()
        Voice.say(ctx, "Body camera nearby", VoiceQueue.STRONG, attrs)
        shadowOf(Looper.getMainLooper()).idle()

        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(tts)
        shadowOf(tts).onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(Voice.hasActiveEngineForTest)

        // Utterance completes -> pump releases audio focus after 250ms breath.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
        assertFalse("Voice must abandon audio focus promptly after speaking", Voice.hasActiveFocusForTest)

        // After 30s of idle silence -> TTS engine shuts down cleanly so AudioMix never stays awake.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(Voice.IDLE_TTS_SHUTDOWN_MS + 1_000L))
        assertFalse("Idle TTS engine must shut down after 30s silence", Voice.hasActiveEngineForTest)
        assertFalse(Voice.hasActiveFocusForTest)
    }
}
