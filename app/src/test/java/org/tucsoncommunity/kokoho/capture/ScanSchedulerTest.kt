package org.tucsoncommunity.kokoho.capture

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScanSchedulerTest {

    private val table = ScanStrategyTable.DEFAULT

    @Before
    fun setUp() {
        ScanSchedulerTelemetry.forceEnableForTest = true
        ScanSchedulerTelemetry.reset()
    }

    @After
    fun tearDown() {
        ScanSchedulerTelemetry.reset()
        ScanSchedulerTelemetry.forceEnableForTest = false
    }

    @Test
    fun uplink799To815RevisitSlaHoldsUnderContinuousBurstNoise() {
        var state = ScanScheduler.SchedulerState()
        val sensor = SensorContext(sdrCount = 1, hubAdsbOnlineOverride = true)
        val kinematic = KinematicContext(speedMph = 0.0, hasVerifiedAgentTpmsWatchlist = false)

        var nowMs = 1_000L
        val endMs = 61_000L
        val uplinkVisitTimes = ArrayList<Long>()
        var verifyCount = 0
        var burstFreqToggle = 0

        while (nowMs < endMs) {
            // Continuously inject burst noise across 806-815 MHz and VHF/UHF federal bands every single step.
            val uplinkFreq = 806_500_000L + ((burstFreqToggle % 6) * 25_000L)
            val vhfFreq = 163_625_000L + ((burstFreqToggle % 4) * 25_000L)
            burstFreqToggle++

            state = ScanScheduler.submitCue(
                table = table,
                state = state,
                cue = ScanCue.UplinkBurstCue(freqHz = uplinkFreq, snrDb = 34),
                sensorHealth = sensor,
                kinematicState = kinematic,
                nowMs = nowMs
            )
            state = ScanScheduler.submitCue(
                table = table,
                state = state,
                cue = ScanCue.VhfUhfPriorityBurstCue(freqHz = vhfFreq, snrDb = 30),
                sensorHealth = sensor,
                kinematicState = kinematic,
                nowMs = nowMs
            )

            val outcome = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
            state = outcome.nextState
            val cmd = outcome.command
            val stepMs = when (cmd) {
                is ScanCommand.SdrSweepBand -> {
                    if (cmd.band == SdrBandId.UPLINK_799_815) {
                        uplinkVisitTimes += nowMs
                    }
                    cmd.dwellMs
                }
                is ScanCommand.SdrNarrowbandVerify -> {
                    verifyCount++
                    assertTrue(
                        "Verify dwell must not exceed 1.5s TTL",
                        cmd.dwellMs <= table.leases.uplinkBurstVerify.maxDurationMs
                    )
                    cmd.dwellMs
                }
                is ScanCommand.SdrAdsbListen -> cmd.dwellMs
                is ScanCommand.SdrTpmsListen -> cmd.dwellMs
                else -> 100L
            }
            nowMs += stepMs
        }

        assertTrue("Expected frequent 799-815 MHz visits, got ${uplinkVisitTimes.size}", uplinkVisitTimes.size >= 25)
        assertTrue("Expected bounded narrowband verify leases to fire, got $verifyCount", verifyCount >= 4)

        var maxGapMs = 0L
        for (i in 1 until uplinkVisitTimes.size) {
            val gap = uplinkVisitTimes[i] - uplinkVisitTimes[i - 1]
            if (gap > maxGapMs) maxGapMs = gap
        }
        assertTrue(
            "799-815 MHz revisit SLA violated under continuous burst noise: maxGap=${maxGapMs}ms > 2500ms",
            maxGapMs <= table.sdr.uplinkRevisitSlaMs
        )

        val telemetry = ScanSchedulerTelemetry.snapshot()
        assertTrue("Telemetry must capture uplink revisit samples", telemetry.uplinkRevisit.sampleCount >= 20)
        assertTrue("Telemetry p95 must stay <= 2500ms", telemetry.uplinkRevisit.p95Ms <= table.sdr.uplinkRevisitSlaMs)
    }

    @Test
    fun usbWifiZeroNonUsChannelsAndFourToOnePrimaryWeightingAcross1000Steps() {
        var state = ScanScheduler.SchedulerState()
        // Intentionally feed illegal non-US channels (12, 13, 14) and DFS channels (52, 100, 144) to prove policy drops them.
        val noisyCapable = (1..14).toList() + listOf(36, 40, 44, 48, 52, 56, 100, 144, 149, 153, 157, 161, 165)
        val sensor = SensorContext(
            usbWifiAttached = true,
            usbWifiCapableChannels = noisyCapable,
            sdrCount = 0
        )
        val kinematic = KinematicContext()

        var nowMs = 10_000L
        val counts = HashMap<Int, Int>()
        var steps = 0

        repeat(1_000) {
            val outcome = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
            state = outcome.nextState
            val cmd = outcome.command as ScanCommand.WifiTune
            assertFalse("Non-US channel ${cmd.channel} must NEVER be scheduled", cmd.channel in 12..14)
            assertFalse("DFS channel ${cmd.channel} must NEVER be scheduled in patrol", cmd.channel in 52..144)
            assertFalse("Overlapping secondary 2.4 GHz channel ${cmd.channel} must be omitted from routine patrol", cmd.channel in listOf(2, 3, 4, 5, 7, 8, 9, 10))
            assertTrue("Patrol dwell must be fast (140-200ms), got ${cmd.dwellMs}", cmd.dwellMs in 140L..200L)
            counts[cmd.channel] = (counts[cmd.channel] ?: 0) + 1
            nowMs += cmd.dwellMs
            steps++
        }

        assertEquals(1_000, steps)
        val primary24Hits = (counts[1] ?: 0) + (counts[6] ?: 0) + (counts[11] ?: 0)
        val secondary24Hits = listOf(2, 3, 4, 5, 7, 8, 9, 10).sumOf { counts[it] ?: 0 }
        assertTrue("Primary 1/6/11 channels must be actively patrolled", primary24Hits > 0)
        assertEquals("Dead overlapping 2.4 GHz channels must not waste routine patrol time", 0, secondary24Hits)
        for (ch5 in table.wifi.active5GhzChannels) {
            assertTrue("Active non-DFS 5 GHz channel $ch5 must be visited", (counts[ch5] ?: 0) > 0)
        }
    }

    @Test
    fun wifiTargetWithoutSsidCueParksAndEarlyExitsOnSsidCapture() {
        var state = ScanScheduler.SchedulerState()
        val sensor = SensorContext(usbWifiAttached = true, sdrCount = 0)
        val kinematic = KinematicContext()
        val mac = "00:30:44:AA:BB:CC"

        var nowMs = 50_000L
        state = ScanScheduler.submitCue(
            table = table,
            state = state,
            cue = ScanCue.WifiTargetWithoutSsidCue(mac = mac, channel = 11),
            sensorHealth = sensor,
            kinematicState = kinematic,
            nowMs = nowMs
        )

        // First 3 steps (~600ms) stay micro-parked on channel 11.
        repeat(3) {
            val out = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
            state = out.nextState
            val tune = out.command as ScanCommand.WifiTune
            assertEquals(11, tune.channel)
            assertEquals(DecoderMode.WIFI_SSID_MICRO_PARK, tune.mode)
            assertNotNull(tune.leaseKey)
            nowMs += tune.dwellMs
        }

        // Beacon/ProbeResp SSID captured at +600ms -> immediate early exit!
        state = ScanScheduler.markWifiSsidCaptured(table, state, mac, nowMs)
        val afterCapture = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
        state = afterCapture.nextState
        val patrolCmd = afterCapture.command as ScanCommand.WifiTune
        assertEquals(DecoderMode.WIFI_MONITOR, patrolCmd.mode)
        assertNull("Lease must exit immediately once SSID is captured", patrolCmd.leaseKey)

        // Cooldown (30s) blocks re-triggering for the same MAC at +5s.
        state = ScanScheduler.submitCue(
            table = table,
            state = state,
            cue = ScanCue.WifiTargetWithoutSsidCue(mac = mac, channel = 11),
            sensorHealth = sensor,
            kinematicState = kinematic,
            nowMs = nowMs + 5_000L
        )
        val duringCooldown = ScanScheduler.advance(table, state, sensor, kinematic, nowMs + 5_000L)
        assertEquals(DecoderMode.WIFI_MONITOR, (duringCooldown.command as ScanCommand.WifiTune).mode)

        // After 30s cooldown expires, a new micro-park is allowed and caps strictly at 2.5s TTL.
        val afterCooldownMs = nowMs + 31_000L
        state = ScanScheduler.submitCue(
            table = table,
            state = state,
            cue = ScanCue.WifiTargetWithoutSsidCue(mac = mac, channel = 1),
            sensorHealth = sensor,
            kinematicState = kinematic,
            nowMs = afterCooldownMs
        )
        val parked = ScanScheduler.advance(table, state, sensor, kinematic, afterCooldownMs + 2_400L)
        assertEquals(DecoderMode.WIFI_SSID_MICRO_PARK, (parked.command as ScanCommand.WifiTune).mode)
        val expired = ScanScheduler.advance(table, parked.nextState, sensor, kinematic, afterCooldownMs + 2_500L)
        assertEquals(DecoderMode.WIFI_MONITOR, (expired.command as ScanCommand.WifiTune).mode)

        val telemetry = ScanSchedulerTelemetry.snapshot()
        assertTrue(telemetry.wifiSsidAttempts >= 2)
        assertEquals(1, telemetry.wifiSsidCaptures)
    }

    @Test
    fun droneRidFrameCueHoldsChannel6UpTo3500MsAndEarlyExitsOnBasicId() {
        var state = ScanScheduler.SchedulerState()
        val sensor = SensorContext(usbWifiAttached = true, sdrCount = 0)
        val kinematic = KinematicContext()

        var nowMs = 100_000L
        state = ScanScheduler.submitCue(
            table = table,
            state = state,
            cue = ScanCue.DroneRidFrameCue(channel = 6),
            sensorHealth = sensor,
            kinematicState = kinematic,
            nowMs = nowMs
        )

        // Holds channel 6 across 3.4 seconds when Basic ID has not yet arrived.
        var holdDurationMs = 0L
        while (holdDurationMs < 3_500L) {
            val out = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
            state = out.nextState
            val cmd = out.command as ScanCommand.WifiTune
            assertEquals(6, cmd.channel)
            assertEquals(DecoderMode.WIFI_DRONE_RID_HOLD, cmd.mode)
            holdDurationMs += cmd.dwellMs
            nowMs += cmd.dwellMs
        }
        assertEquals(3_500L, holdDurationMs)

        // At 3.5s TTL boundary, immediately resumes patrol and respects 20s cooldown.
        val resumed = ScanScheduler.advance(table, state, sensor, kinematic, nowMs)
        state = resumed.nextState
        assertEquals(DecoderMode.WIFI_MONITOR, (resumed.command as ScanCommand.WifiTune).mode)

        // After 20s cooldown, test early exit on Basic ID + Location decoded.
        val retryMs = nowMs + 21_000L
        state = ScanScheduler.submitCue(
            table = table,
            state = state,
            cue = ScanCue.DroneRidFrameCue(channel = 6),
            sensorHealth = sensor,
            kinematicState = kinematic,
            nowMs = retryMs
        )
        val holding = ScanScheduler.advance(table, state, sensor, kinematic, retryMs + 400L)
        assertEquals(DecoderMode.WIFI_DRONE_RID_HOLD, (holding.command as ScanCommand.WifiTune).mode)

        state = ScanScheduler.markDroneRidDecoded(table, holding.nextState, channel = 6, nowMs = retryMs + 600L)
        val exited = ScanScheduler.advance(table, state, sensor, kinematic, retryMs + 600L)
        assertEquals(DecoderMode.WIFI_MONITOR, (exited.command as ScanCommand.WifiTune).mode)
    }

    @Test
    fun tpmsZeroMsStationaryPulsedInterleavedHarvestRollingAndDualSdrAutoSplit() {
        val sensorSingle = SensorContext(sdrCount = 1, hubAdsbOnlineOverride = true)

        // 1. Stationary: 0 ms TPMS even when watchlist exists and CorroboratedVehicleCue is submitted.
        var stationaryState = ScanScheduler.SchedulerState()
        val stationaryKin = KinematicContext(speedMph = 0.0, hasVerifiedAgentTpmsWatchlist = true)
        var t = 1_000L
        stationaryState = ScanScheduler.submitCue(
            table = table,
            state = stationaryState,
            cue = ScanCue.CorroboratedVehicleCue("veh-stationary"),
            sensorHealth = sensorSingle,
            kinematicState = stationaryKin,
            nowMs = t
        )
        var stationaryTpmsMs = 0L
        repeat(150) {
            val out = ScanScheduler.advance(table, stationaryState, sensorSingle, stationaryKin, t)
            stationaryState = out.nextState
            if (out.command is ScanCommand.SdrTpmsListen) {
                stationaryTpmsMs += (out.command as ScanCommand.SdrTpmsListen).dwellMs
            }
            t += when (val c = out.command) {
                is ScanCommand.SdrSweepBand -> c.dwellMs
                is ScanCommand.SdrTpmsListen -> c.dwellMs
                else -> 250L
            }
        }
        assertEquals("Stationary TPMS must receive 0 ms airtime", 0L, stationaryTpmsMs)

        // 2. Rolling with CorroboratedVehicleCue: pulsed 40s interleaved harvest
        //    (4s 433.92 -> 2s fast 799-815 check -> 4s 315 -> 2s fast 799-815 check) + early exit at >= 2 wheels.
        var harvestState = ScanScheduler.SchedulerState()
        val rollingNoWatchlist = KinematicContext(speedMph = 35.0, hasVerifiedAgentTpmsWatchlist = false)
        var ht = 200_000L
        harvestState = ScanScheduler.submitCue(
            table = table,
            state = harvestState,
            cue = ScanCue.CorroboratedVehicleCue("veh-rolling-1"),
            sensorHealth = sensorSingle,
            kinematicState = rollingNoWatchlist,
            nowMs = ht
        )

        val pulseSequence = ArrayList<String>()
        repeat(4) {
            val out = ScanScheduler.advance(table, harvestState, sensorSingle, rollingNoWatchlist, ht)
            harvestState = out.nextState
            when (val cmd = out.command) {
                is ScanCommand.SdrTpmsListen -> {
                    assertTrue(cmd.isHarvestLease)
                    assertTrue(cmd.flushBufferOnBoundary)
                    val tag = if (cmd.freqHz == table.sdr.tpmsFreq433Hz) "433:${cmd.dwellMs}" else "315:${cmd.dwellMs}"
                    pulseSequence += tag
                    ht += cmd.dwellMs
                }
                is ScanCommand.SdrSweepBand -> {
                    assertEquals(SdrBandId.UPLINK_799_815, cmd.band)
                    pulseSequence += "UPLINK:${cmd.dwellMs}"
                    ht += cmd.dwellMs
                }
                else -> error("Unexpected command during TPMS harvest: $cmd")
            }
        }
        assertEquals(
            listOf("433:4000", "UPLINK:2000", "315:4000", "UPLINK:2000"),
            pulseSequence
        )

        // Early exit when 2 non-own wheel IDs lock.
        harvestState = ScanScheduler.recordHarvestedTpmsWheel(table, harvestState, "WHEEL_A1", ht)
        assertTrue("1 wheel must not early-exit yet", harvestState.activeLeases.isNotEmpty())
        harvestState = ScanScheduler.recordHarvestedTpmsWheel(table, harvestState, "WHEEL_B2", ht + 200L)
        assertTrue("2 non-own wheels must trigger immediate early exit", harvestState.activeLeases.isEmpty())

        // 3. Rolling with verified agent TPMS watchlist (no harvest cue): 3.5s patrol slot every 18s.
        var watchlistState = ScanScheduler.SchedulerState(lastUplinkVisitMs = 500_000L)
        val rollingWatchlist = KinematicContext(speedMph = 25.0, hasVerifiedAgentTpmsWatchlist = true)
        var wt = 500_350L
        var watchlistSlices = 0
        while (wt < 545_000L) {
            val out = ScanScheduler.advance(table, watchlistState, sensorSingle, rollingWatchlist, wt)
            watchlistState = out.nextState
            when (val c = out.command) {
                is ScanCommand.SdrTpmsListen -> {
                    assertFalse(c.isHarvestLease)
                    assertEquals(table.sdr.tpmsMovingWatchlistDwellMs, c.dwellMs)
                    watchlistSlices++
                    wt += c.dwellMs
                }
                is ScanCommand.SdrSweepBand -> wt += c.dwellMs
                else -> wt += 250L
            }
        }
        assertTrue("Rolling watchlist must schedule 3.5s TPMS slot every ~18s, got $watchlistSlices", watchlistSlices in 2..3)

        // 4. Dual-SDR split (sdrCount == 2): SDR #2 runs continuous 433.92 / 315 MHz while SDR #1 spends 0 ms on TPMS.
        val sensorDual = SensorContext(sdrCount = 2, hubAdsbOnlineOverride = true)
        var dualState = ScanScheduler.SchedulerState()
        var dt = 700_000L
        var rx2Count433 = 0
        var rx2Count315 = 0
        repeat(10) {
            val out = ScanScheduler.advance(table, dualState, sensorDual, rollingWatchlist, dt)
            dualState = out.nextState
            val comp = out.command as ScanCommand.Composite
            assertFalse("SDR #1 must spend 0 ms on TPMS in dual-SDR mode", comp.sdrPrimary is ScanCommand.SdrTpmsListen)
            val rx2 = comp.sdrSecondary
            assertNotNull("SDR #2 must continuously run TPMS in dual-SDR mode", rx2)
            if (rx2!!.freqHz == table.sdr.tpmsFreq433Hz) rx2Count433++ else if (rx2.freqHz == table.sdr.tpmsFreq315Hz) rx2Count315++
            dt += 350L
        }
        assertEquals(5, rx2Count433)
        assertEquals(5, rx2Count315)
    }

    @Test
    fun intermittentAdsbRunsPeriodicallyOnlineAcceleratesInAllAircraftModeAndWhenHubStale() {
        val kin = KinematicContext(speedMph = 0.0, hasVerifiedAgentTpmsWatchlist = false)

        // Online Hub ADS-B feed (fresh 5s ago) -> intermittent 1090 MHz ADS-B still runs periodically.
        var onlineState = ScanScheduler.SchedulerState(lastUplinkVisitMs = 100_000L)
        var t = 100_350L
        var onlineAdsbSlots = 0
        repeat(120) {
            val onlineSensor = SensorContext(sdrCount = 1, hubAdsbLastSeenMs = t - 5_000L)
            val out = ScanScheduler.advance(table, onlineState, onlineSensor, kin, t)
            onlineState = out.nextState
            if (out.command is ScanCommand.SdrAdsbListen) onlineAdsbSlots++
            t += when (val c = out.command) {
                is ScanCommand.SdrSweepBand -> c.dwellMs
                is ScanCommand.SdrAdsbListen -> c.dwellMs
                else -> 350L
            }
        }
        assertTrue("Intermittent 1090 MHz ADS-B must run periodically even when Hub SSE is online", onlineAdsbSlots >= 1)

        // All-Aircraft map mode -> faster intermittent 1090 MHz patrol cadence.
        var allAirState = ScanScheduler.SchedulerState(lastUplinkVisitMs = 100_000L)
        var at = 100_350L
        var allAirAdsbSlots = 0
        repeat(120) {
            val allAirSensor = SensorContext(sdrCount = 1, hubAdsbLastSeenMs = at - 5_000L, allAircraftMapMode = true)
            val out = ScanScheduler.advance(table, allAirState, allAirSensor, kin, at)
            allAirState = out.nextState
            if (out.command is ScanCommand.SdrAdsbListen) allAirAdsbSlots++
            at += when (val c = out.command) {
                is ScanCommand.SdrSweepBand -> c.dwellMs
                is ScanCommand.SdrAdsbListen -> c.dwellMs
                else -> 350L
            }
        }
        assertTrue("All-Aircraft map mode must increase local 1090 MHz ADS-B cadence ($allAirAdsbSlots vs $onlineAdsbSlots)", allAirAdsbSlots >= onlineAdsbSlots)

        // Stale Hub ADS-B feed (> 30s old) -> immediate offline 1090 MHz patrol slot activates.
        var offlineState = ScanScheduler.SchedulerState(lastUplinkVisitMs = 200_000L)
        val offlineSensor = SensorContext(sdrCount = 1, hubAdsbLastSeenMs = 150_000L)
        val out = ScanScheduler.advance(table, offlineState, offlineSensor, kin, 200_350L)
        assertTrue("Expected immediate 1090 MHz ADS-B slot when Hub feed is stale >30s", out.command is ScanCommand.SdrAdsbListen)
    }
}
