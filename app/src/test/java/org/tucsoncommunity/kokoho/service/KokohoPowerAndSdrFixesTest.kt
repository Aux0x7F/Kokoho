package org.tucsoncommunity.kokoho.service

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.location.Location
import android.os.Looper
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.capture.SdrSliceExecutor
import org.tucsoncommunity.kokoho.detect.AddressType
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.posture.CaptureCvAnalyzer
import org.tucsoncommunity.kokoho.posture.FieldTelemetryLogger
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoReferenceTables
import org.tucsoncommunity.kokoho.sdr.AdsbTracker
import org.tucsoncommunity.kokoho.sdr.ModeS
import org.tucsoncommunity.kokoho.sdr.SdrDevice
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.ui.MapGps
import kotlin.math.floor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoPowerAndSdrFixesTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ScanForegroundService.isRunning = false
        MapGps.resetForTest()
        CaptureCvAnalyzer.cancelIdleSessionRelease()
        CaptureCvAnalyzer.resetCachedSessions()
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
        SdrRadio.hubAdsbOnlineProvider = null
        SdrRadio.onAircraft = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        ScanForegroundService.isRunning = false
        MapGps.resetForTest()
        CaptureCvAnalyzer.cancelIdleSessionRelease()
        CaptureCvAnalyzer.resetCachedSessions()
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.getTelemetryDir(ctx).listFiles()?.forEach { it.delete() }
        SdrRadio.hubAdsbOnlineProvider = null
        SdrRadio.onAircraft = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ---- 1. ONNX Runtime Thread Spin-Wait + Idle Session Release ----

    @Test
    fun captureCvAnalyzerDisablesOnnxSpinningAndReleasesIdleSessionsCleanly() {
        assertEquals(2, CaptureCvAnalyzer.ONNX_INTRA_OP_THREADS)
        assertEquals(1, CaptureCvAnalyzer.ONNX_INTER_OP_THREADS)
        assertEquals("0", CaptureCvAnalyzer.ONNX_SESSION_CONFIG_ENTRIES["session.intra_op.allow_spinning"])
        assertEquals("0", CaptureCvAnalyzer.ONNX_SESSION_CONFIG_ENTRIES["session.inter_op.allow_spinning"])
        assertEquals(60_000L, CaptureCvAnalyzer.DEFAULT_IDLE_SESSION_RELEASE_MS)

        // Simulate loaded pack stamp, schedule release, then cancel before firing -> state preserved.
        CaptureCvAnalyzer.markPackStampForTest(123456L)
        assertTrue(CaptureCvAnalyzer.hasCachedSessionsForTest())

        val countBefore = CaptureCvAnalyzer.idleReleaseCountForTest
        CaptureCvAnalyzer.scheduleIdleSessionRelease(delayMs = 5_000L)
        assertTrue(CaptureCvAnalyzer.hasPendingIdleSessionReleaseForTest())
        CaptureCvAnalyzer.cancelIdleSessionRelease()
        assertFalse(CaptureCvAnalyzer.hasPendingIdleSessionReleaseForTest())
        assertTrue("Cancelling idle release must keep cached sessions intact", CaptureCvAnalyzer.hasCachedSessionsForTest())
        assertEquals(countBefore, CaptureCvAnalyzer.idleReleaseCountForTest)

        // Schedule a short idle release and verify background worker acquires write lock and clears state.
        CaptureCvAnalyzer.scheduleIdleSessionRelease(delayMs = 40L)
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && CaptureCvAnalyzer.idleReleaseCountForTest <= countBefore) {
            Thread.sleep(15L)
        }
        assertTrue(
            "Idle session release must fire after delay",
            CaptureCvAnalyzer.idleReleaseCountForTest > countBefore
        )
        assertFalse("Cached pack state must be cleared after idle release", CaptureCvAnalyzer.hasCachedSessionsForTest())
        assertFalse(CaptureCvAnalyzer.hasPendingIdleSessionReleaseForTest())
    }

    // ---- 2. BLE Hardware Batching + Adaptive Scan Mode ----

    @Test
    fun bleScanEngineAppliesOffloadedBatchingWithFallbackAndDeliversBatchedResults() {
        assertEquals(1_500L, BleScanEngine.resolveEffectiveReportDelayMs(1_500L, offloadedBatchingSupported = true))
        assertEquals(0L, BleScanEngine.resolveEffectiveReportDelayMs(1_500L, offloadedBatchingSupported = false))
        assertEquals(0L, BleScanEngine.resolveEffectiveReportDelayMs(0L, offloadedBatchingSupported = true))

        val batchedSettings = BleScanEngine.buildScanSettings(
            mode = ScanSettings.SCAN_MODE_BALANCED,
            eased = false,
            extended = false,
            passive = false,
            reportDelayMs = 1_500L
        )
        assertEquals(1_500L, batchedSettings.reportDelayMillis)
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, batchedSettings.scanMode)

        val immediateSettings = BleScanEngine.buildScanSettings(
            mode = ScanSettings.SCAN_MODE_LOW_LATENCY,
            eased = false,
            extended = false,
            passive = false,
            reportDelayMs = 0L
        )
        assertEquals(0L, immediateSettings.reportDelayMillis)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, immediateSettings.scanMode)

        // Verify onBatchScanResults forwards every ScanResult into the exact same callback as onScanResult.
        val delivered = ArrayList<ScanResult>()
        val engine = BleScanEngine(ctx) { delivered.add(it) }
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val dev1 = adapter.getRemoteDevice("AA:BB:CC:DD:EE:01")
        val dev2 = adapter.getRemoteDevice("AA:BB:CC:DD:EE:02")
        val r1 = ScanResult(dev1, 0, 0, 0, 0, 0, -64, 0, null, 1_000L)
        val r2 = ScanResult(dev2, 0, 0, 0, 0, 0, -71, 0, null, 2_000L)

        assertEquals(0L, engine.lastUnfilteredAt)
        engine.dispatchBatchScanResultsForTest(mutableListOf(r1, r2), filtered = false)
        assertEquals(2, delivered.size)
        assertEquals("AA:BB:CC:DD:EE:01", delivered[0].device.address)
        assertEquals("AA:BB:CC:DD:EE:02", delivered[1].device.address)
        assertTrue("Unfiltered batch must update lastUnfilteredAt", engine.lastUnfilteredAt > 0L)

        engine.dispatchBatchScanResultsForTest(mutableListOf(r1), filtered = true)
        assertEquals(3, delivered.size)
    }

    @Test
    fun adaptiveBleScanModeAndBatchDelayReserveLowLatencyForDrivingOrLocating() {
        assertEquals(1_500L, ScanForegroundService.resolveBleBatchReportDelayMs(locating = false))
        assertEquals(0L, ScanForegroundService.resolveBleBatchReportDelayMs(locating = true))
        assertEquals(6.7f, ScanForegroundService.BLE_LOW_LATENCY_SPEED_MPS, 0.01f)

        // Stationary indoors (screen on or off) -> BALANCED.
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
        // Walking speed (1.5 m/s or 4.0 m/s < 6.7 m/s) -> BALANCED.
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = true,
                speedMps = 4.0f,
                isStationary = false
            )
        )
        // Active driving (>= 6.7 m/s = 15 mph) -> LOW_LATENCY.
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = false,
                speedMps = 6.7f,
                isStationary = false
            )
        )
        // Pinpoint locating -> LOW_LATENCY even while stationary.
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_LATENCY,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false,
                screenInteractive = false,
                speedMps = 0.0f,
                isStationary = true,
                locating = true
            )
        )
        // Audio easing always steps down to BALANCED.
        assertEquals(
            ScanSettings.SCAN_MODE_BALANCED,
            ScanForegroundService.resolveBleScanMode(
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = true,
                screenInteractive = true,
                speedMps = 15.0f,
                isStationary = false,
                locating = true
            )
        )
    }

    // ---- 3. Indoor GPS-Jitter Immunity + Close Live Flagged GNSS Filter ----

    @Test
    fun stationaryMotionTrackerIgnoresIndoorJitterAndRequires25mOrTwoConsecutivePreciseSpeedFixes() {
        val tracker = ScanForegroundService.StationaryMotionTracker()
        val t0 = 1_797_000_000_000L

        // Establish stationary anchor over 125s.
        tracker.onFix(32.22260, -110.97470, speedMps = 0.0f, nowMs = t0, accuracyM = 12f)
        tracker.onFix(32.22262, -110.97471, speedMps = 0.1f, nowMs = t0 + 125_000L, accuracyM = 14f)
        assertTrue(tracker.isStationary(t0 + 125_000L))

        // Indoor 2.1 mph (0.94 m/s) GPS jitter spike with ~10 m wander -> MUST stay stationary!
        tracker.onFix(32.22269, -110.97470, speedMps = 0.94f, nowMs = t0 + 130_000L, accuracyM = 15f)
        assertTrue("2.1 mph indoor speed jitter must not break stationary state", tracker.isStationary(t0 + 130_000L))

        // 20 m wander (< 25 m) -> still stationary!
        tracker.onFix(32.22278, -110.97470, speedMps = 0.3f, nowMs = t0 + 135_000L, accuracyM = 18f)
        assertTrue("20 m indoor drift (< 25 m) must not break stationary state", tracker.isStationary(t0 + 135_000L))

        // Single precise 3.2 m/s speed spike -> MUST NOT break stationary on 1 fix!
        assertFalse(tracker.isMovedFromAnchor(32.22265, -110.97470, speedMps = 3.2f, accuracyM = 12f))
        tracker.onFix(32.22265, -110.97470, speedMps = 3.2f, nowMs = t0 + 140_000L, accuracyM = 12f)
        assertTrue("Single noisy speed spike must not break stationary state", tracker.isStationary(t0 + 140_000L))

        // Next fix drops back to 0.2 m/s -> resets consecutive moving speed streak.
        tracker.onFix(32.22264, -110.97470, speedMps = 0.2f, nowMs = t0 + 142_000L, accuracyM = 12f)
        assertTrue(tracker.isStationary(t0 + 142_000L))

        // Two consecutive COARSE (acc = 35 m > 20 m) high-speed fixes -> MUST stay stationary!
        tracker.onFix(32.22266, -110.97470, speedMps = 4.0f, nowMs = t0 + 145_000L, accuracyM = 35f)
        tracker.onFix(32.22267, -110.97470, speedMps = 4.5f, nowMs = t0 + 147_000L, accuracyM = 35f)
        assertTrue("Coarse indoor fixes (> 20 m accuracy) must not break stationary state", tracker.isStationary(t0 + 147_000L))

        // Two consecutive PRECISE (acc <= 20 m) fixes with speed >= 2.5 m/s -> snaps out of stationary!
        tracker.onFix(32.22266, -110.97470, speedMps = 2.6f, nowMs = t0 + 150_000L, accuracyM = 12f)
        assertTrue("1st precise moving fix still awaits confirmation", tracker.isStationary(t0 + 150_000L))
        assertTrue(tracker.isMovedFromAnchor(32.22268, -110.97470, speedMps = 2.8f, accuracyM = 10f))
        tracker.onFix(32.22268, -110.97470, speedMps = 2.8f, nowMs = t0 + 152_000L, accuracyM = 10f)
        assertFalse("2 consecutive precise fixes >= 2.5 m/s must break stationary", tracker.isStationary(t0 + 152_000L))

        // Re-establish stationary and verify >= 25 m anchor displacement breaks stationary on a single fix.
        val t1 = t0 + 300_000L
        tracker.reset()
        tracker.onFix(32.22260, -110.97470, speedMps = 0.0f, nowMs = t1, accuracyM = 10f)
        assertTrue(tracker.isStationary(t1 + 125_000L))
        assertTrue(tracker.isMovedFromAnchor(32.22286, -110.97470, speedMps = 0.0f, accuracyM = 15f))
        tracker.onFix(32.22286, -110.97470, speedMps = 0.0f, nowMs = t1 + 126_000L, accuracyM = 15f)
        assertFalse("Displacement >= 25 m must break stationary immediately", tracker.isStationary(t1 + 126_000L))
    }

    @Test
    fun closeLiveFlaggedFilterDoesNotBlockStationaryRelaxedGpsForDistantOrStaleDevices() {
        val now = 1_797_000_500_000L
        val flaggedHit = Hit(Category.ALPR, "Flock ALPR", 85, "Matched", "sig")

        fun snap(lastSeen: Long, rssi: Int, distM: Double) = DeviceRegistry.Snapshot(
            mac = "AA:BB:CC:DD:EE:99",
            source = Advert.Source.WIFI,
            sources = setOf(Advert.Source.WIFI),
            name = "Flock",
            vendor = "Flock",
            deviceType = "Camera",
            facts = emptyList(),
            hits = listOf(flaggedHit),
            rssi = rssi,
            bestRssi = rssi,
            distanceM = distM,
            addressType = AddressType.PUBLIC,
            firstSeen = lastSeen - 5_000L,
            lastSeen = lastSeen,
            sightings = 3,
            remoteId = null,
            following = false,
            known = null,
            advert = null,
            history = emptyList(),
            path = emptyList(),
            bestPosition = null
        )

        // Distant & weak (rssi -88 < -78, dist 350 m > 250 m) -> does NOT require fast GNSS.
        assertFalse(ScanForegroundService.isCloseLiveFlaggedForGps(snap(now - 5_000L, rssi = -88, distM = 350.0), now))
        // Stale (> 60 s ago) -> does NOT require fast GNSS.
        assertFalse(ScanForegroundService.isCloseLiveFlaggedForGps(snap(now - 65_000L, rssi = -60, distM = 30.0), now))
        // Recent & strong (rssi -74 >= -78) -> requires fast GNSS.
        assertTrue(ScanForegroundService.isCloseLiveFlaggedForGps(snap(now - 5_000L, rssi = -74, distM = 400.0), now))
        // Recent & close (dist 120 m <= 250 m) -> requires fast GNSS.
        assertTrue(ScanForegroundService.isCloseLiveFlaggedForGps(snap(now - 5_000L, rssi = -85, distM = 120.0), now))
    }

    // ---- 4. Consolidate Dual GNSS (MapGps) ----

    @Test
    fun mapGpsSkipsDuplicateLocationManagerWhenScanServiceRunsAndDispatchesOfferToSubscribers() {
        val app = ctx.applicationContext as Application
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        // While ScanForegroundService.isRunning == true, MapGps must NOT open its own LocationManager listener.
        ScanForegroundService.isRunning = true
        val received = ArrayList<Location>()
        val sub: (Location) -> Unit = { received.add(it) }
        MapGps.subscribe(ctx, sub)
        assertFalse("MapGps must not open a duplicate LocationManager listener when ScanForegroundService is running", MapGps.running)

        // Offering a fix from ScanForegroundService (even off main thread) dispatches cleanly to MapGps subscribers.
        val fix1 = Location("fused").apply {
            latitude = 32.2226
            longitude = -110.9747
            accuracy = 8f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos()
        }
        val bgThread = Thread { MapGps.offer(fix1) }
        bgThread.start()
        bgThread.join(2_000L)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, received.size)
        assertEquals(32.2226, received[0].latitude, 1e-6)
        assertEquals(-110.9747, received[0].longitude, 1e-6)

        // When ScanForegroundService stops while Map is still subscribed, MapGps engages its fallback listener.
        ScanForegroundService.isRunning = false
        MapGps.onScanServiceStateChanged()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("MapGps must engage its own fallback LocationManager when ScanForegroundService stops", MapGps.running)

        // When ScanForegroundService starts again, MapGps tears down its duplicate listener.
        ScanForegroundService.isRunning = true
        MapGps.onScanServiceStateChanged()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("MapGps must tear down its own listener once ScanForegroundService starts", MapGps.running)

        MapGps.unsubscribe(sub)
    }

    // ---- 5. Posture Eval Coalescing & Stationary Telemetry Dedup ----

    @Test
    fun postureEngineUses1500msNonUrgentCoalesceAndRadioSweepDowngradesRoutineHits() {
        assertEquals(1_500L, KokohoPostureEngine.NON_URGENT_EVAL_COALESCE_MS)
        assertTrue(KokohoPostureEngine.shouldCoalesceNonUrgentEval(elapsedMs = 250L, hasSnapshot = true))
        assertTrue(KokohoPostureEngine.shouldCoalesceNonUrgentEval(elapsedMs = 1_500L, hasSnapshot = true))
        assertFalse(KokohoPostureEngine.shouldCoalesceNonUrgentEval(elapsedMs = 1_501L, hasSnapshot = true))
        assertFalse(KokohoPostureEngine.shouldCoalesceNonUrgentEval(elapsedMs = 100L, hasSnapshot = false))

        // Routine RF sweep entries and repeat bursts must NOT trigger urgent evaluation.
        assertFalse(
            ScanForegroundService.shouldTriggerUrgentRadioPostureEval(
                isLocalUplinkOrP25Voice = false,
                isHighConfidenceFlagged = false,
                isRepeat = false
            )
        )
        assertFalse(
            ScanForegroundService.shouldTriggerUrgentRadioPostureEval(
                isLocalUplinkOrP25Voice = true,
                isHighConfidenceFlagged = true,
                isRepeat = true
            )
        )
        // Actual matched local uplink / P25 voice or high-confidence non-repeat flagged detection -> urgent.
        assertTrue(
            ScanForegroundService.shouldTriggerUrgentRadioPostureEval(
                isLocalUplinkOrP25Voice = true,
                isHighConfidenceFlagged = false,
                isRepeat = false
            )
        )
        assertTrue(
            ScanForegroundService.shouldTriggerUrgentRadioPostureEval(
                isLocalUplinkOrP25Voice = false,
                isHighConfidenceFlagged = true,
                isRepeat = false
            )
        )
    }

    @Test
    fun fieldTelemetryLoggerUses30sAnd6dBDedupWhenStationaryAndLossless1500msWhenMoving() {
        FieldTelemetryLogger.setEnabled(ctx, true)
        val t0 = System.currentTimeMillis()
        val stationaryLoc = Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            speed = 0.2f
        }
        val movingLoc = Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            speed = 5.0f
        }

        // Stationary: first frame kept.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "BLE", "11:22:33:44:55:01", "Beacon", -68, null, null, stationaryLoc, tsMs = t0)
        // Stationary: 10 s later with 4 dB shift (< 6 dB, < 30 s) -> dropped.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "BLE", "11:22:33:44:55:01", "Beacon", -64, null, null, stationaryLoc, tsMs = t0 + 10_000L)
        // Stationary: 15 s later with 6 dB shift (-68 -> -62, >= 6 dB) -> kept.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "BLE", "11:22:33:44:55:01", "Beacon", -62, null, null, stationaryLoc, tsMs = t0 + 15_000L)
        // Stationary: 20 s after that (35 s total, but only 20 s since -62) same RSSI -> dropped.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "BLE", "11:22:33:44:55:01", "Beacon", -62, null, null, stationaryLoc, tsMs = t0 + 35_000L)
        // Stationary: 30 s after -62 -> kept.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "BLE", "11:22:33:44:55:01", "Beacon", -62, null, null, stationaryLoc, tsMs = t0 + 45_000L)
        assertEquals("Stationary dedup must keep initial, >=6dB shift, and >=30s refresh", 3, FieldTelemetryLogger.pendingRawCountForTest())

        // Moving pass-by: even a 1 dB RSSI change after 400 ms is kept losslessly, while identical RSSI < 1.5 s drops.
        FieldTelemetryLogger.logRawSensorFrame(ctx, "WIFI", "AA:BB:CC:DD:EE:09", "PatrolAP", -70, null, 2437, movingLoc, tsMs = t0)
        FieldTelemetryLogger.logRawSensorFrame(ctx, "WIFI", "AA:BB:CC:DD:EE:09", "PatrolAP", -70, null, 2437, movingLoc, tsMs = t0 + 400L)
        FieldTelemetryLogger.logRawSensorFrame(ctx, "WIFI", "AA:BB:CC:DD:EE:09", "PatrolAP", -69, null, 2437, movingLoc, tsMs = t0 + 500L)
        FieldTelemetryLogger.logRawSensorFrame(ctx, "WIFI", "AA:BB:CC:DD:EE:09", "PatrolAP", -69, null, 2437, movingLoc, tsMs = t0 + 2_100L)
        assertEquals("Moving pass-by must preserve every RSSI shift and >=1.5s sample", 6, FieldTelemetryLogger.pendingRawCountForTest())
    }

    // ---- 6. RTL-SDR 1090 MHz Sweep Interruption Fix ----

    @Test
    fun sdrRadioSkips1090MhzSweepSliceWhenHubOnlineAndCapsOfflineHoldToPriorityHexes() {
        // Hub online -> 0 ms interleaved 1090 MHz slices!
        assertNull(SdrRadio.resolveIntermittentAdsbSlicePlan(hubOnline = true))

        // Hub offline -> 20 s interval, 2.0 s base dwell, +1.0 s CPR hold, 3.0 s max cap.
        val offlinePlan = SdrRadio.resolveIntermittentAdsbSlicePlan(hubOnline = false)
        assertNotNull(offlinePlan)
        assertEquals(20_000L, offlinePlan!!.intervalMs)
        assertEquals(2_000L, offlinePlan.baseDwellMs)
        assertEquals(1_000L, offlinePlan.cprHoldExtendMs)
        assertEquals(3_000L, offlinePlan.maxTotalDwellMs)

        // End-to-end maybeRunIntermittentAdsbSlice returns false with 0 reads/tunes when hubOnline == true.
        var tuneCount = 0
        var readCount = 0
        val fakeSdr = object : SdrDevice {
            override val label = "Fake SDR"
            override val settleReads = 0
            override val sampleRate = 2_048_000
            override val lost = false
            override val tunerWriteFails = 0
            override val ctlErrors = 0
            override fun open() = true
            override fun setSampleRate(rate: Int) = Unit
            override fun setGain(tenthsDb: Int) = Unit
            override fun tune(hz: Long): Boolean { tuneCount++; return true }
            override fun resetBuffer() = Unit
            override fun read(buf: ByteArray, len: Int): Int { readCount++; return len }
            override fun close() = Unit
        }
        SdrRadio.onAircraft = { _, _ -> }
        SdrRadio.hubAdsbOnlineProvider = { true }
        assertFalse(SdrRadio.maybeRunIntermittentAdsbSlice(fakeSdr, "test-sdr"))
        assertEquals(0, tuneCount)
        assertEquals(0, readCount)

        // Priority hex predicate skips commercial/excluded aircraft and holds for LE/GOV and unlisted hexes.
        KokohoReferenceTables.ensureLoaded(ctx)
        assertNotNull("Aircraft reference table must load in test", KokohoReferenceTables.lookupAircraft("a25082"))
        assertFalse("Excluded trainer must not hold offline 1090 MHz slice", SdrRadio.isPriorityCprHoldHex("a25082"))
        assertTrue("Flagged CBP aircraft must be eligible for offline CPR hold", SdrRadio.isPriorityCprHoldHex("a0aa61"))
        assertTrue("Unlisted/unmarked hex must be eligible for offline CPR hold", SdrRadio.isPriorityCprHoldHex("00ff99"))

        val refLat = 32.2226
        val refLon = -110.9747
        val sliceStart = 5_000_000L
        val baseDeadline = sliceStart + offlinePlan.baseDwellMs

        // Tracker with ONLY an excluded trainer half-CPR frame -> does NOT extend offline slice past 2.0 s.
        val trainerTracker = AdsbTracker()
        trainerTracker.add(buildDf17PositionFrame(0xA25082, 32.15, -111.15, 3_500, odd = false), sliceStart + 500L, refLat, refLon)
        assertTrue(trainerTracker.hasPendingHalfCprFrame(baseDeadline, sliceStart))
        assertFalse(trainerTracker.hasPendingHalfCprFrame(baseDeadline, sliceStart, SdrRadio::isPriorityCprHoldHex))
        val (trainerDeadline, trainerExtended) = SdrSliceExecutor.computeAdsbSliceDeadlineMs(
            sliceStartMs = sliceStart,
            baseDwellMs = offlinePlan.baseDwellMs,
            nowMs = baseDeadline,
            currentDeadlineMs = baseDeadline,
            alreadyExtended = false,
            tracker = trainerTracker,
            cprHoldExtendMs = offlinePlan.cprHoldExtendMs,
            maxTotalDwellMs = offlinePlan.maxTotalDwellMs,
            isPriorityHex = SdrRadio::isPriorityCprHoldHex
        )
        assertFalse(trainerExtended)
        assertEquals(baseDeadline, trainerDeadline)

        // Tracker with CBP LE hex half-CPR frame -> extends by +1.0 s capped strictly at 3.0 s total.
        val leTracker = AdsbTracker()
        leTracker.add(buildDf17PositionFrame(0xA0AA61, 32.16, -110.88, 6_000, odd = false), sliceStart + 700L, refLat, refLon)
        assertTrue(leTracker.hasPendingHalfCprFrame(baseDeadline, sliceStart, SdrRadio::isPriorityCprHoldHex))
        val (leDeadline, leExtended) = SdrSliceExecutor.computeAdsbSliceDeadlineMs(
            sliceStartMs = sliceStart,
            baseDwellMs = offlinePlan.baseDwellMs,
            nowMs = baseDeadline,
            currentDeadlineMs = baseDeadline,
            alreadyExtended = false,
            tracker = leTracker,
            cprHoldExtendMs = offlinePlan.cprHoldExtendMs,
            maxTotalDwellMs = offlinePlan.maxTotalDwellMs,
            isPriorityHex = SdrRadio::isPriorityCprHoldHex
        )
        assertTrue(leExtended)
        assertEquals(sliceStart + 3_000L, leDeadline)
    }

    private fun modPositive(a: Double, b: Double): Double = ((a % b) + b) % b

    private fun buildDf17PositionFrame(
        icao: Int,
        lat: Double,
        lon: Double,
        altitudeFt: Int,
        odd: Boolean,
        signal: Int = 180
    ): ModeS.Frame {
        val i = if (odd) 1 else 0
        val dLat = 360.0 / (60 - i)
        val yz = floor(131072.0 * (modPositive(lat, dLat) / dLat) + 0.5).toInt() and 0x1FFFF
        val rlat = dLat * ((yz / 131072.0) + floor(lat / dLat))
        val nl = ModeS.nl(rlat)
        val dLon = 360.0 / maxOf(nl - i, 1)
        val xz = floor(131072.0 * (modPositive(lon, dLon) / dLon) + 0.5).toInt() and 0x1FFFF

        val altN = (altitudeFt + 1000) / 25
        val altCode = ((altN and 0x7F0) shl 1) or 0x10 or (altN and 0x0F)

        val bytes = ByteArray(14)
        bytes[0] = ((17 shl 3) or 5).toByte()
        bytes[1] = ((icao ushr 16) and 0xFF).toByte()
        bytes[2] = ((icao ushr 8) and 0xFF).toByte()
        bytes[3] = (icao and 0xFF).toByte()

        var meBits = 0L
        meBits = meBits or (11L shl 51)
        meBits = meBits or ((altCode.toLong() and 0xFFF) shl 36)
        if (odd) meBits = meBits or (1L shl 34)
        meBits = meBits or ((yz.toLong() and 0x1FFFF) shl 17)
        meBits = meBits or (xz.toLong() and 0x1FFFF)

        for (k in 0 until 7) {
            bytes[4 + k] = ((meBits ushr (8 * (6 - k))) and 0xFF).toByte()
        }
        val crc = ModeS.parity(bytes, 112)
        bytes[11] = ((crc ushr 16) and 0xFF).toByte()
        bytes[12] = ((crc ushr 8) and 0xFF).toByte()
        bytes[13] = (crc and 0xFF).toByte()
        assertEquals(0, ModeS.syndrome(bytes, 112))
        return ModeS.Frame(bytes, icao, signal)
    }
}
