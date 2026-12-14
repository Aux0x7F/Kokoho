package org.tucsoncommunity.kokoho.capture

import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.runtime.KokohoRuntime
import org.tucsoncommunity.kokoho.service.PassByWifiScanScheduler
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.service.WifiScanEngine
import org.tucsoncommunity.kokoho.util.HwLogs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TravelModeAndPowerBudgetTest {

    private lateinit var ctx: Context
    private val baseLat = 32.2226
    private val baseLon = -110.9747
    private val metersPerDegLat = 111_132.0

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoRuntime.resetForTest()
        PassByWifiScanScheduler.reset()
        HwLogs.phone.onLine = null
    }

    @After
    fun tearDown() {
        HwLogs.phone.onLine = null
        KokohoRuntime.resetForTest()
        PassByWifiScanScheduler.reset()
    }

    private fun latOffsetMeters(metersNorth: Double): Double = baseLat + (metersNorth / metersPerDegLat)

    // ---- 1. TravelModeTracker Hysteresis ----

    @Test
    fun vehicleUpgradesIn30sHoldsAcross4m59sRedLightAndStepsDownAfter5m01s() {
        val tracker = TravelModeTracker()
        val t0 = 1_797_100_000_000L
        assertEquals(TravelMode.STOPPED, tracker.currentMode())

        // Sustained 20+ mph (9.2 m/s): stays STOPPED until 30 s elapsed, then upgrades to VEHICLE.
        assertEquals(TravelMode.STOPPED, tracker.update(baseLat, baseLon, 8f, 9.2f, t0))
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(150.0), baseLon, 8f, 9.2f, t0 + 15_000L))
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(265.0), baseLon, 8f, 9.2f, t0 + 29_000L))
        assertEquals(TravelMode.VEHICLE, tracker.update(latOffsetMeters(280.0), baseLon, 8f, 9.2f, t0 + 30_000L))
        assertEquals(TravelMode.VEHICLE, tracker.currentMode())

        // Red-light / alley stop: 0 m/s for 4m59s (299 s) must HOLD VEHICLE.
        val stopStart = t0 + 40_000L
        val stopLat = latOffsetMeters(370.0)
        assertEquals(TravelMode.VEHICLE, tracker.update(stopLat, baseLon, 10f, 0.0f, stopStart))
        assertEquals(TravelMode.VEHICLE, tracker.update(stopLat, baseLon, 10f, 0.3f, stopStart + 180_000L))
        assertEquals(TravelMode.VEHICLE, tracker.update(stopLat, baseLon, 10f, 0.2f, stopStart + 299_000L))

        // Stationary past 5m01s (301 s) with < 25 m displacement steps down cleanly to STOPPED.
        assertEquals(TravelMode.STOPPED, tracker.update(stopLat, baseLon, 10f, 0.0f, stopStart + 301_000L))
        assertEquals(TravelMode.STOPPED, tracker.currentMode())
    }

    @Test
    fun slowDriveThruCrawlDisplacing25mResetsStopDwellAndHoldsVehicle() {
        val tracker = TravelModeTracker()
        val t0 = 1_797_100_500_000L

        tracker.update(baseLat, baseLon, 8f, 9.5f, t0)
        assertEquals(TravelMode.VEHICLE, tracker.update(latOffsetMeters(300.0), baseLon, 8f, 9.5f, t0 + 30_000L))

        // Enter drive-thru at t0 + 40 s, creep 30 m every 3 minutes at low speed (< 2.5 mph).
        val dtStart = t0 + 40_000L
        assertEquals(TravelMode.VEHICLE, tracker.update(latOffsetMeters(300.0), baseLon, 8f, 0.4f, dtStart))
        assertEquals(TravelMode.VEHICLE, tracker.update(latOffsetMeters(330.0), baseLon, 8f, 0.6f, dtStart + 180_000L))
        assertEquals(TravelMode.VEHICLE, tracker.update(latOffsetMeters(360.0), baseLon, 8f, 0.5f, dtStart + 360_000L))
    }

    @Test
    fun bicycleRequires10MphSustainedFor2Minutes() {
        val tracker = TravelModeTracker()
        val t0 = 1_797_101_000_000L

        assertEquals(TravelMode.STOPPED, tracker.update(baseLat, baseLon, 8f, 4.8f, t0))
        // After 60 s and >= 25 m displacement, intermediate upgrade to PEDESTRIAN occurs without resetting BICYCLE timer.
        assertEquals(TravelMode.PEDESTRIAN, tracker.update(latOffsetMeters(288.0), baseLon, 8f, 4.8f, t0 + 60_000L))
        assertEquals(TravelMode.PEDESTRIAN, tracker.update(latOffsetMeters(570.0), baseLon, 8f, 4.8f, t0 + 119_000L))
        assertEquals(TravelMode.BICYCLE, tracker.update(latOffsetMeters(576.0), baseLon, 8f, 4.8f, t0 + 120_000L))
    }

    @Test
    fun pedestrianRequires2Point5MphAnd25mDisplacementFor1MinuteAndIgnoresIndoorJitterAndCoarseFixes() {
        val tracker = TravelModeTracker()
        val t0 = 1_797_102_000_000L

        // Indoor GPS jitter: stays within <= 20 m of anchor even with noisy 1.5 m/s speed for > 2 min -> STOPPED.
        assertEquals(TravelMode.STOPPED, tracker.update(baseLat, baseLon, 15f, 0.0f, t0))
        for (step in 1..15) {
            val offsetM = if (step % 2 == 0) 18.0 else 8.0
            assertEquals(
                "Indoor jitter <= 20 m must never upgrade from STOPPED",
                TravelMode.STOPPED,
                tracker.update(latOffsetMeters(offsetM), baseLon, 15f, 1.5f, t0 + step * 10_000L)
            )
        }

        // Coarse fixes (accuracyM > 35 m) are ignored when upgrading from STOPPED even with high speed and displacement.
        val tCoarse = t0 + 200_000L
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(200.0), baseLon, 45f, 12.0f, tCoarse))
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(600.0), baseLon, 50f, 12.0f, tCoarse + 35_000L))

        // Genuine outdoor walk: >= 2.5 mph (1.3 m/s) AND >= 25 m displacement sustained for 60 s -> PEDESTRIAN.
        tracker.reset()
        val tWalk = t0 + 300_000L
        assertEquals(TravelMode.STOPPED, tracker.update(baseLat, baseLon, 10f, 1.3f, tWalk))
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(40.0), baseLon, 10f, 1.3f, tWalk + 30_000L))
        assertEquals(TravelMode.STOPPED, tracker.update(latOffsetMeters(75.0), baseLon, 10f, 1.3f, tWalk + 59_000L))
        assertEquals(TravelMode.PEDESTRIAN, tracker.update(latOffsetMeters(78.0), baseLon, 10f, 1.3f, tWalk + 60_000L))
    }

    // ---- 2. ScanPowerBudgetPolicy ----

    @Test
    fun powerBudgetPolicyResolvesAllBatteryChargingMobilityAndOverrideTiers() {
        // Charging override at 15% battery (even stopped + screen-off) -> FULL.
        val chargingLow = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = true,
                batteryPct = 15,
                travelMode = TravelMode.STOPPED,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.FULL, chargingLow.tier)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, chargingLow.bleScanMode)
        assertEquals(0L, chargingLow.bleReportDelayMs)
        assertEquals(2_000L, chargingLow.gpsMovingIntervalMs)
        assertEquals(60_000L, chargingLow.gpsStationaryIntervalMs)
        assertEquals(25_000L, chargingLow.wifiPollScreenOnMs)
        assertEquals(45_000L, chargingLow.wifiPollScreenOffMs)

        // Active threat / locating override at 15% battery -> FULL.
        val threatLow = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 15,
                travelMode = TravelMode.STOPPED,
                screenInteractive = false,
                activeThreatOrLocating = true
            )
        )
        assertEquals(ScanBudgetTier.FULL, threatLow.tier)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, threatLow.bleScanMode)
        assertEquals(0L, threatLow.bleReportDelayMs)

        // 70% stopped screen-off -> CONSERVE.
        val highStoppedOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 70,
                travelMode = TravelMode.STOPPED,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.CONSERVE, highStoppedOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, highStoppedOff.bleScanMode)
        assertEquals(1_500L, highStoppedOff.bleReportDelayMs)
        assertEquals(5_000L, highStoppedOff.gpsMovingIntervalMs)
        assertEquals(60_000L, highStoppedOff.gpsStationaryIntervalMs)
        assertEquals(30_000L, highStoppedOff.wifiPollScreenOnMs)
        assertEquals(45_000L, highStoppedOff.wifiPollScreenOffMs)

        // 70% walking screen-off -> FULL.
        val highWalkingOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 70,
                travelMode = TravelMode.PEDESTRIAN,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.FULL, highWalkingOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, highWalkingOff.bleScanMode)
        assertEquals(0L, highWalkingOff.bleReportDelayMs)

        // 40% vehicle screen-off -> FULL.
        val midVehicleOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 40,
                travelMode = TravelMode.VEHICLE,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.FULL, midVehicleOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, midVehicleOff.bleScanMode)
        assertEquals(0L, midVehicleOff.bleReportDelayMs)

        // 40% walking screen-off -> CONSERVE.
        val midWalkingOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 40,
                travelMode = TravelMode.PEDESTRIAN,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.CONSERVE, midWalkingOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, midWalkingOff.bleScanMode)
        assertEquals(1_500L, midWalkingOff.bleReportDelayMs)

        // 20% stopped screen-off -> LOW_BATTERY with SCAN_MODE_LOW_POWER.
        val lowStoppedOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 20,
                travelMode = TravelMode.STOPPED,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.LOW_BATTERY, lowStoppedOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, lowStoppedOff.bleScanMode)
        assertEquals(2_500L, lowStoppedOff.bleReportDelayMs)
        assertEquals(10_000L, lowStoppedOff.gpsMovingIntervalMs)
        assertEquals(90_000L, lowStoppedOff.gpsStationaryIntervalMs)
        assertEquals(45_000L, lowStoppedOff.wifiPollScreenOnMs)
        assertEquals(60_000L, lowStoppedOff.wifiPollScreenOffMs)

        // 20% vehicle screen-off -> LOW_BATTERY with SCAN_MODE_BALANCED.
        val lowVehicleOff = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(
                isCharging = false,
                batteryPct = 20,
                travelMode = TravelMode.VEHICLE,
                screenInteractive = false,
                activeThreatOrLocating = false
            )
        )
        assertEquals(ScanBudgetTier.LOW_BATTERY, lowVehicleOff.tier)
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, lowVehicleOff.bleScanMode)
        assertEquals(2_500L, lowVehicleOff.bleReportDelayMs)

        // Preferred BLE mode and audio easing respect caps without upgrading LOW_POWER.
        val preferredBalanced = ScanPowerBudgetPolicy.resolve(
            ctx = PowerAndMobilityContext(true, 90, TravelMode.VEHICLE, true, false),
            preferredBleMode = ScanSettings.SCAN_MODE_BALANCED,
            easedForAudio = false
        )
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, preferredBalanced.bleScanMode)

        val audioEased = ScanPowerBudgetPolicy.resolve(
            ctx = PowerAndMobilityContext(true, 90, TravelMode.VEHICLE, true, false),
            preferredBleMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
            easedForAudio = true
        )
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, audioEased.bleScanMode)

        val lowPowerNotUpgraded = ScanPowerBudgetPolicy.resolve(
            ctx = PowerAndMobilityContext(false, 20, TravelMode.STOPPED, false, false),
            preferredBleMode = ScanSettings.SCAN_MODE_BALANCED,
            easedForAudio = true
        )
        assertEquals(ScanSettings.SCAN_MODE_LOW_POWER, lowPowerNotUpgraded.bleScanMode)
    }

    // ---- 3. KokohoRuntime & ScanForegroundService Wiring Helpers ----

    @Test
    fun runtimePublishesTravelModeAndScanBudgetTierAndServiceParsesBatteryAndWifiCadence() {
        assertEquals(TravelMode.STOPPED, KokohoRuntime.travelModeFlow.value)
        assertEquals(ScanBudgetTier.FULL, KokohoRuntime.scanBudgetTierFlow.value)

        KokohoRuntime.publishTravelMode(TravelMode.VEHICLE)
        KokohoRuntime.publishScanBudgetTier(ScanBudgetTier.CONSERVE)
        assertEquals(TravelMode.VEHICLE, KokohoRuntime.travelModeFlow.value)
        assertEquals(ScanBudgetTier.CONSERVE, KokohoRuntime.scanBudgetTierFlow.value)

        KokohoRuntime.resetForTest()
        assertEquals(TravelMode.STOPPED, KokohoRuntime.travelModeFlow.value)
        assertEquals(ScanBudgetTier.FULL, KokohoRuntime.scanBudgetTierFlow.value)

        val chargingIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            putExtra(BatteryManager.EXTRA_LEVEL, 18)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
        }
        val parsedCharging = ScanForegroundService.parseBatteryState(chargingIntent)
        assertNotNull(parsedCharging)
        assertEquals(true to 18, parsedCharging)

        val dischargingIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            putExtra(BatteryManager.EXTRA_LEVEL, 42)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
        }
        assertEquals(false to 42, ScanForegroundService.parseBatteryState(dischargingIntent))

        val lowBatterySpec = ScanPowerBudgetPolicy.resolve(
            PowerAndMobilityContext(false, 20, TravelMode.STOPPED, false, false)
        )
        assertEquals(
            60_000L,
            ScanForegroundService.computeWifiPollDelayMs(
                prefsIntervalMs = 10_000L,
                isThrottled = true,
                cruising = false,
                screenInteractive = false,
                budget = lowBatterySpec
            )
        )
        assertEquals(
            45_000L,
            ScanForegroundService.computeWifiPollDelayMs(
                prefsIntervalMs = 10_000L,
                isThrottled = false,
                cruising = true,
                screenInteractive = true,
                budget = lowBatterySpec
            )
        )
        assertEquals(
            ScanSettings.SCAN_MODE_LOW_POWER,
            ScanForegroundService.resolveBleScanMode(
                ctx = PowerAndMobilityContext(false, 20, TravelMode.STOPPED, false, false),
                preferredMode = ScanSettings.SCAN_MODE_LOW_LATENCY,
                easedForAudio = false
            )
        )
    }

    // ---- 4. WifiScanEngine.isOsScanThrottleEnabled() & Honest Status Logging ----

    @Test
    fun wifiScanEngineDistinguishesOsScanThrottlingFromTransientDeferral() {
        // Direct status formatter check (zero em/en dashes, honest messaging)
        assertEquals(
            "WiFi: Android Wi-Fi scan throttling is enabled (4 scans / 2 min limit)",
            WifiScanEngine.formatScanStatus(refused = 3, osThrottleEnabled = true)
        )
        assertEquals(
            "WiFi: scan deferred by Android (radio busy or idle)",
            WifiScanEngine.formatScanStatus(refused = 3, osThrottleEnabled = false)
        )
        assertEquals(
            "WiFi: scanning",
            WifiScanEngine.formatScanStatus(refused = 2, osThrottleEnabled = true)
        )

        // End-to-end WifiScanEngine check on API 34: real WifiManager.isScanThrottleEnabled() query does not crash.
        val engine = WifiScanEngine(ctx) {}
        assertTrue(
            "API 34 isOsScanThrottleEnabled() should return a valid Boolean without throwing",
            engine.isOsScanThrottleEnabled() || !engine.isOsScanThrottleEnabled()
        )

        val throttledLines = ArrayList<String>()
        HwLogs.phone.onLine = { throttledLines.add(it) }
        engine.startScanHookForTest = { false }
        engine.osThrottleHookForTest = { true }
        assertTrue(engine.isOsScanThrottleEnabled())
        repeat(3) { assertFalse(engine.requestScan()) }
        assertEquals(3, engine.refused)
        assertTrue(
            "Expected OS throttle log when refused >= 3 and throttle enabled, got: $throttledLines",
            throttledLines.any { it == WifiScanEngine.STATUS_OS_THROTTLED }
        )

        // Reset refusal streak via an accepted scan, then verify unthrottled deferral logs honestly.
        engine.startScanHookForTest = { true }
        assertTrue(engine.requestScan())
        assertEquals(0, engine.refused)

        val unthrottledLines = ArrayList<String>()
        HwLogs.phone.onLine = { unthrottledLines.add(it) }
        engine.startScanHookForTest = { false }
        engine.osThrottleHookForTest = { false }
        assertFalse(engine.isOsScanThrottleEnabled())
        repeat(3) { assertFalse(engine.requestScan()) }
        assertEquals(3, engine.refused)
        assertTrue(
            "Expected deferral log when throttle disabled, got: $unthrottledLines",
            unthrottledLines.any { it == WifiScanEngine.STATUS_DEFERRED }
        )
        assertFalse(
            "Must never blame OS scan throttling when isScanThrottleEnabled is false",
            unthrottledLines.any { it == WifiScanEngine.STATUS_OS_THROTTLED }
        )
    }

    @Test
    @Config(sdk = [29])
    fun wifiScanEngineDefaultsToThrottleEnabledBelowApi30() {
        val engine = WifiScanEngine(ctx) {}
        assertTrue("API < 30 must default isOsScanThrottleEnabled() to true", engine.isOsScanThrottleEnabled())
    }
}
