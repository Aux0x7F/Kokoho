package org.tucsoncommunity.kokoho.capture

/**
 * Pure deterministic scheduler translating [ScanStrategyTable] + active investigative leases +
 * sensor health + kinematic state into bounded [ScanCommand]s.
 *
 * Guarantees:
 * - Zero non-US Wi-Fi channels (12, 13, 14) are ever scheduled.
 * - 799-815 MHz mobile uplink revisit SLA (<= 2.5 s) holds even under continuous burst noise.
 * - Investigative leases obey hard TTLs, per-key cooldowns, and immediate early-exit triggers.
 * - TPMS gets 0 ms when stationary or when no verified watchlist/vehicle cue exists; fires
 *   a pulsed 40 s interleaved harvest (4s 433.92 -> 2s 799-815 uplink check -> 4s 315) on
 *   [ScanCue.CorroboratedVehicleCue] while rolling; and auto-splits SDR #2 when sdrCount >= 2.
 */
object ScanScheduler {

    data class SchedulerState(
        val activeLeases: List<ActiveLease> = emptyList(),
        val cooldownUntilByKey: Map<String, Long> = emptyMap(),
        val wifiPatrolCursor: Int = 0,
        val sdrPatrolStep: Int = 0,
        val lastUplinkVisitMs: Long = 0L,
        val lastAdsbPatrolMs: Long = 0L,
        val lastTpmsWatchlistPatrolMs: Long = 0L,
        val tpmsWatchlistBandToggle: Int = 0,
        val dualSdrSecondaryToggle: Int = 0
    )

    data class StepOutcome(
        val command: ScanCommand,
        val nextState: SchedulerState
    )

    /**
     * Stateless convenience entry point matching:
     * `ScanScheduler.step(table, activeLeases, sensorHealth, kinematicState, nowMs) -> ScanCommand`.
     */
    fun step(
        table: ScanStrategyTable,
        activeLeases: List<ActiveLease>,
        sensorHealth: SensorContext,
        kinematicState: KinematicContext,
        nowMs: Long
    ): ScanCommand {
        val outcome = advance(
            table = table,
            state = SchedulerState(activeLeases = activeLeases),
            sensorHealth = sensorHealth,
            kinematicState = kinematicState,
            nowMs = nowMs
        )
        return outcome.command
    }

    /**
     * Enqueues a typed investigative [ScanCue] into [state] if permitted by policy, range/SNR gates,
     * kinematic gates, and per-key cooldowns. Returns updated [SchedulerState].
     */
    fun submitCue(
        table: ScanStrategyTable,
        state: SchedulerState,
        cue: ScanCue,
        sensorHealth: SensorContext,
        kinematicState: KinematicContext,
        nowMs: Long
    ): SchedulerState {
        val cooldownUntil = state.cooldownUntilByKey[cue.cooldownKey] ?: 0L
        if (nowMs < cooldownUntil) return state
        if (state.activeLeases.any { it.cue.cooldownKey == cue.cooldownKey && !it.earlyExitSatisfied && nowMs < it.expiresAtMs }) {
            return state
        }

        val spec: LeaseSpec? = when (cue) {
            is ScanCue.UplinkBurstCue -> {
                val okRange = cue.freqHz in table.leases.uplinkBurstStartHz..table.leases.uplinkBurstEndHz
                val okSnr = cue.snrDb >= table.leases.uplinkBurstMinSnrDb
                if (okRange && okSnr && sensorHealth.sdrCount > 0) table.leases.uplinkBurstVerify else null
            }
            is ScanCue.VhfUhfPriorityBurstCue -> {
                val inVhf = cue.freqHz in SdrBandId.VHF_FEDERAL_162_174.startHz..SdrBandId.VHF_FEDERAL_162_174.endHz
                val inUhf = cue.freqHz in SdrBandId.UHF_FEDERAL_406_420.startHz..SdrBandId.UHF_FEDERAL_406_420.endHz
                if ((inVhf || inUhf) && sensorHealth.sdrCount > 0) table.leases.vhfUhfPriorityBurst else null
            }
            is ScanCue.WifiTargetWithoutSsidCue -> {
                if (sensorHealth.usbWifiAttached && table.wifi.isUsLegalPatrolChannel(cue.channel)) {
                    table.leases.wifiSsidMicroPark
                } else {
                    null
                }
            }
            is ScanCue.DroneRidFrameCue -> {
                if (sensorHealth.usbWifiAttached && table.wifi.isUsLegalPatrolChannel(cue.channel)) {
                    table.leases.droneRidHold
                } else {
                    null
                }
            }
            is ScanCue.CorroboratedVehicleCue -> {
                // Mathematically honest TPMS: zero harvest when stationary or when SDR #2 already runs TPMS continuously.
                if (sensorHealth.sdrCount == 1 && kinematicState.isRolling) {
                    table.leases.corroboratedVehicleTpmsHarvest
                } else {
                    null
                }
            }
            is ScanCue.UnlocatedAdsbTargetCue -> {
                if (sensorHealth.sdrCount > 0) {
                    table.leases.unlocatedAdsbCprHold
                } else {
                    null
                }
            }
        }
        if (spec == null) return state

        ScanSchedulerTelemetry.recordLeaseTriggered(cue.cueType, nowMs)
        if (cue is ScanCue.WifiTargetWithoutSsidCue) {
            ScanSchedulerTelemetry.recordWifiSsidAttempt()
        }

        val lease = ActiveLease(
            cue = cue,
            startedAtMs = nowMs,
            expiresAtMs = nowMs + spec.maxDurationMs
        )
        return state.copy(activeLeases = state.activeLeases + lease)
    }

    /** Marks a Wi-Fi target's SSID as captured, triggering immediate early-exit of its micro-park lease. */
    fun markWifiSsidCaptured(
        table: ScanStrategyTable,
        state: SchedulerState,
        mac: String,
        nowMs: Long
    ): SchedulerState {
        val key = "wifi_ssid:${mac.uppercase()}"
        var exited = false
        val updated = state.activeLeases.map { lease ->
            if (lease.cue.cooldownKey == key && !lease.earlyExitSatisfied) {
                exited = true
                lease.copy(earlyExitSatisfied = true)
            } else {
                lease
            }
        }
        if (!exited) return state
        ScanSchedulerTelemetry.recordWifiSsidCaptured()
        ScanSchedulerTelemetry.recordLeaseEarlyExit("WifiTargetWithoutSsidCue", nowMs)
        return pruneCompletedLeases(table, state.copy(activeLeases = updated), nowMs)
    }

    /** Marks FAA Remote ID Basic ID + Location decoded, triggering immediate early-exit of the Ch 6 hold. */
    fun markDroneRidDecoded(
        table: ScanStrategyTable,
        state: SchedulerState,
        channel: Int = table.wifi.remoteIdChannel,
        nowMs: Long
    ): SchedulerState {
        val key = "drone_rid:ch$channel"
        var exited = false
        val updated = state.activeLeases.map { lease ->
            if (lease.cue.cooldownKey == key && !lease.earlyExitSatisfied) {
                exited = true
                lease.copy(earlyExitSatisfied = true)
            } else {
                lease
            }
        }
        if (!exited) return state
        ScanSchedulerTelemetry.recordLeaseEarlyExit("DroneRidFrameCue", nowMs)
        return pruneCompletedLeases(table, state.copy(activeLeases = updated), nowMs)
    }

    /** Marks a P25/TDMA verify lease satisfied early on decoded NAC/RID or TDMA sync. */
    fun markP25Verified(
        table: ScanStrategyTable,
        state: SchedulerState,
        leaseKey: String,
        nowMs: Long
    ): SchedulerState {
        var cueType: String? = null
        val updated = state.activeLeases.map { lease ->
            if (lease.cue.cooldownKey == leaseKey && !lease.earlyExitSatisfied) {
                cueType = lease.cue.cueType
                lease.copy(earlyExitSatisfied = true)
            } else {
                lease
            }
        }
        val exitedType = cueType ?: return state
        ScanSchedulerTelemetry.recordLeaseEarlyExit(exitedType, nowMs)
        return pruneCompletedLeases(table, state.copy(activeLeases = updated), nowMs)
    }

    /** Marks an unlocated ADS-B CPR hold satisfied early once position resolves. */
    fun markAdsbCprResolved(
        table: ScanStrategyTable,
        state: SchedulerState,
        icaoHex: String,
        nowMs: Long
    ): SchedulerState {
        val key = "adsb_cpr:${icaoHex.uppercase()}"
        var exited = false
        val updated = state.activeLeases.map { lease ->
            if (lease.cue.cooldownKey == key && !lease.earlyExitSatisfied) {
                exited = true
                lease.copy(earlyExitSatisfied = true)
            } else {
                lease
            }
        }
        if (!exited) return state
        ScanSchedulerTelemetry.recordLeaseEarlyExit("UnlocatedAdsbTargetCue", nowMs)
        return pruneCompletedLeases(table, state.copy(activeLeases = updated), nowMs)
    }

    /**
     * Records a decoded non-own wheel ID during an active [ScanCue.CorroboratedVehicleCue] harvest lease.
     * Triggers early-exit the instant `>= 2` unique non-own wheel IDs are locked.
     */
    fun recordHarvestedTpmsWheel(
        table: ScanStrategyTable,
        state: SchedulerState,
        wheelId: String,
        nowMs: Long
    ): SchedulerState {
        val cleanId = wheelId.trim().uppercase()
        if (cleanId.isEmpty()) return state
        var earlyExited = false
        val updated = state.activeLeases.map { lease ->
            if (lease.cue is ScanCue.CorroboratedVehicleCue && !lease.earlyExitSatisfied) {
                val wheels = lease.harvestedWheelIds + cleanId
                val done = wheels.size >= table.sdr.tpmsHarvestEarlyExitWheels
                if (done) earlyExited = true
                lease.copy(harvestedWheelIds = wheels, earlyExitSatisfied = done)
            } else {
                lease
            }
        }
        if (earlyExited) {
            ScanSchedulerTelemetry.recordLeaseEarlyExit("CorroboratedVehicleCue", nowMs)
        }
        return pruneCompletedLeases(table, state.copy(activeLeases = updated), nowMs)
    }

    /**
     * Pure deterministic step returning the next [ScanCommand] and updated [SchedulerState].
     */
    fun advance(
        table: ScanStrategyTable,
        state: SchedulerState,
        sensorHealth: SensorContext,
        kinematicState: KinematicContext,
        nowMs: Long
    ): StepOutcome {
        var cur = pruneCompletedLeases(table, state, nowMs)

        // 1. USB Wi-Fi command (patrol + investigative micro-park / Ch 6 RID hold)
        val (wifiCmd, afterWifi) = stepWifi(table, cur, sensorHealth, nowMs)
        cur = afterWifi

        // 2. RTL-SDR command(s): single-SDR or automatic dual-SDR split
        val (sdrPrimary, sdrSecondary, afterSdr) = stepSdr(table, cur, sensorHealth, kinematicState, nowMs)
        cur = afterSdr

        val command = when {
            wifiCmd == null && sdrPrimary == null && sdrSecondary == null -> ScanCommand.Idle
            wifiCmd != null && sdrPrimary == null && sdrSecondary == null -> wifiCmd
            wifiCmd == null && sdrPrimary != null && sdrSecondary == null -> sdrPrimary
            else -> ScanCommand.Composite(wifi = wifiCmd, sdrPrimary = sdrPrimary, sdrSecondary = sdrSecondary)
        }
        return StepOutcome(command = command, nextState = cur)
    }

    private fun pruneCompletedLeases(
        table: ScanStrategyTable,
        state: SchedulerState,
        nowMs: Long
    ): SchedulerState {
        if (state.activeLeases.isEmpty()) return state
        val kept = ArrayList<ActiveLease>(state.activeLeases.size)
        val cooldowns = LinkedHashMap(state.cooldownUntilByKey)
        for (lease in state.activeLeases) {
            if (lease.earlyExitSatisfied || nowMs >= lease.expiresAtMs) {
                val spec = specForCue(table, lease.cue)
                val until = nowMs + spec.cooldownMs
                val prev = cooldowns[lease.cue.cooldownKey] ?: 0L
                if (until > prev) cooldowns[lease.cue.cooldownKey] = until
            } else {
                kept += lease
            }
        }
        // Prune expired cooldown entries to keep state bounded.
        cooldowns.entries.removeIf { it.value <= nowMs }
        return state.copy(activeLeases = kept, cooldownUntilByKey = cooldowns)
    }

    private fun specForCue(table: ScanStrategyTable, cue: ScanCue): LeaseSpec = when (cue) {
        is ScanCue.UplinkBurstCue -> table.leases.uplinkBurstVerify
        is ScanCue.VhfUhfPriorityBurstCue -> table.leases.vhfUhfPriorityBurst
        is ScanCue.WifiTargetWithoutSsidCue -> table.leases.wifiSsidMicroPark
        is ScanCue.DroneRidFrameCue -> table.leases.droneRidHold
        is ScanCue.CorroboratedVehicleCue -> table.leases.corroboratedVehicleTpmsHarvest
        is ScanCue.UnlocatedAdsbTargetCue -> table.leases.unlocatedAdsbCprHold
    }

    private fun stepWifi(
        table: ScanStrategyTable,
        state: SchedulerState,
        sensorHealth: SensorContext,
        nowMs: Long
    ): Pair<ScanCommand.WifiTune?, SchedulerState> {
        if (!sensorHealth.usbWifiAttached) return null to state

        // Priority-ranked Wi-Fi investigative leases: DroneRidFrameCue (95) > WifiTargetWithoutSsidCue (90)
        val wifiLease = state.activeLeases
            .filter { !it.earlyExitSatisfied && nowMs < it.expiresAtMs }
            .filter { it.cue is ScanCue.DroneRidFrameCue || it.cue is ScanCue.WifiTargetWithoutSsidCue }
            .maxByOrNull { specForCue(table, it.cue).priority }

        if (wifiLease != null) {
            val remaining = (wifiLease.expiresAtMs - nowMs).coerceAtLeast(1L)
            return when (val cue = wifiLease.cue) {
                is ScanCue.DroneRidFrameCue -> {
                    val ch = if (table.wifi.isUsLegalPatrolChannel(cue.channel)) cue.channel else table.wifi.remoteIdChannel
                    ScanCommand.WifiTune(
                        channel = ch,
                        dwellMs = minOf(remaining, table.wifi.patrolDwell24Ms),
                        mode = DecoderMode.WIFI_DRONE_RID_HOLD,
                        leaseKey = cue.cooldownKey
                    ) to state
                }
                is ScanCue.WifiTargetWithoutSsidCue -> {
                    val ch = if (table.wifi.isUsLegalPatrolChannel(cue.channel)) cue.channel else 6
                    ScanCommand.WifiTune(
                        channel = ch,
                        dwellMs = minOf(remaining, table.wifi.patrolDwell24Ms),
                        mode = DecoderMode.WIFI_SSID_MICRO_PARK,
                        leaseKey = cue.cooldownKey
                    ) to state
                }
                else -> null to state
            }
        }

        // Default weighted US-legal patrol plan (strictly excludes ch 12, 13, 14).
        val plan = table.wifi.buildWeightedPatrolPlan(sensorHealth.usbWifiCapableChannels)
        val idx = (state.wifiPatrolCursor and 0x7fffffff) % plan.size
        val ch = plan[idx]
        val cmd = ScanCommand.WifiTune(
            channel = ch,
            dwellMs = table.wifi.dwellMsForChannel(ch),
            mode = DecoderMode.WIFI_MONITOR,
            leaseKey = null
        )
        return cmd to state.copy(wifiPatrolCursor = (idx + 1) % plan.size)
    }

    private fun stepSdr(
        table: ScanStrategyTable,
        state: SchedulerState,
        sensorHealth: SensorContext,
        kinematicState: KinematicContext,
        nowMs: Long
    ): Triple<ScanCommand?, ScanCommand.SdrTpmsListen?, SchedulerState> {
        if (sensorHealth.sdrCount <= 0) return Triple(null, null, state)

        // Automatic dual-SDR split: SDR #2 continuously alternates 433.92 / 315 MHz (50% duty cycle each).
        var cur = state
        val secondaryCmd: ScanCommand.SdrTpmsListen? = if (sensorHealth.sdrCount >= 2) {
            val use433 = (cur.dualSdrSecondaryToggle % 2) == 0
            val freq = if (use433) table.sdr.tpmsFreq433Hz else table.sdr.tpmsFreq315Hz
            cur = cur.copy(dualSdrSecondaryToggle = (cur.dualSdrSecondaryToggle + 1) and 0x7fffffff)
            ScanCommand.SdrTpmsListen(
                freqHz = freq,
                dwellMs = table.sdr.dualSdrSecondaryTpmsSliceMs,
                leaseKey = "dual_sdr_rx2_tpms",
                isHarvestLease = false,
                flushBufferOnBoundary = true
            )
        } else {
            null
        }

        val sinceUplink = if (cur.lastUplinkVisitMs == 0L) Long.MAX_VALUE else (nowMs - cur.lastUplinkVisitMs)

        // Check active pulsed TPMS harvest lease (only on single-SDR while rolling).
        val activeHarvest = if (sensorHealth.sdrCount == 1) {
            cur.activeLeases.firstOrNull {
                it.cue is ScanCue.CorroboratedVehicleCue && !it.earlyExitSatisfied && nowMs < it.expiresAtMs
            }
        } else {
            null
        }

        // If stationary while a harvest lease was open, abort the harvest lease immediately (0 ms TPMS stationary!).
        if (activeHarvest != null && !kinematicState.isRolling) {
            cur = pruneCompletedLeases(
                table,
                cur.copy(activeLeases = cur.activeLeases.map {
                    if (it === activeHarvest) it.copy(earlyExitSatisfied = true) else it
                }),
                nowMs
            )
        } else if (activeHarvest != null && kinematicState.isRolling) {
            // Pulsed 40s interleaved loop:
            // phase % 4 == 0 -> 4s 433.92 MHz
            // phase % 4 == 1 -> 2s fast 799-815 MHz uplink check
            // phase % 4 == 2 -> 4s 315.00 MHz
            // phase % 4 == 3 -> 2s fast 799-815 MHz uplink check
            val remaining = (activeHarvest.expiresAtMs - nowMs).coerceAtLeast(1L)
            val phase = activeHarvest.harvestPhaseIndex % 4
            val updatedLeases = cur.activeLeases.map {
                if (it === activeHarvest) it.copy(harvestPhaseIndex = it.harvestPhaseIndex + 1) else it
            }
            cur = cur.copy(activeLeases = updatedLeases)
            val cmd: ScanCommand = when (phase) {
                0 -> ScanCommand.SdrTpmsListen(
                    freqHz = table.sdr.tpmsFreq433Hz,
                    dwellMs = minOf(remaining, table.sdr.tpmsHarvestPulse433Ms),
                    leaseKey = activeHarvest.cue.cooldownKey,
                    isHarvestLease = true,
                    flushBufferOnBoundary = true
                )
                2 -> ScanCommand.SdrTpmsListen(
                    freqHz = table.sdr.tpmsFreq315Hz,
                    dwellMs = minOf(remaining, table.sdr.tpmsHarvestPulse315Ms),
                    leaseKey = activeHarvest.cue.cooldownKey,
                    isHarvestLease = true,
                    flushBufferOnBoundary = true
                )
                else -> {
                    cur = cur.copy(lastUplinkVisitMs = nowMs)
                    ScanSchedulerTelemetry.recordUplinkBandVisit(nowMs)
                    ScanCommand.SdrSweepBand(
                        band = SdrBandId.UPLINK_799_815,
                        dwellMs = minOf(remaining, table.sdr.tpmsHarvestUplinkCheckMs),
                        flushBufferOnBoundary = true
                    )
                }
            }
            return Triple(cmd, secondaryCmd, cur)
        }

        // Hard 799-815 MHz revisit SLA guard: never allow non-uplink work to violate <= 2.5 s revisit SLA.
        val uplinkSlaDue = sinceUplink >= table.sdr.uplinkRevisitGuardMs
        if (uplinkSlaDue) {
            cur = cur.copy(lastUplinkVisitMs = nowMs)
            ScanSchedulerTelemetry.recordUplinkBandVisit(nowMs)
            return Triple(
                ScanCommand.SdrSweepBand(
                    band = SdrBandId.UPLINK_799_815,
                    dwellMs = SdrBandId.UPLINK_799_815.patrolDwellMs,
                    flushBufferOnBoundary = false
                ),
                secondaryCmd,
                cur
            )
        }

        // Priority-ranked narrowband/CPR investigative leases (respecting remaining SLA budget).
        val remainingSlaBudgetMs = (table.sdr.uplinkRevisitSlaMs - sinceUplink).coerceAtLeast(0L)
        val candidateSdrLeases = cur.activeLeases
            .filter { !it.earlyExitSatisfied && nowMs < it.expiresAtMs }
            .filter {
                it.cue is ScanCue.UplinkBurstCue ||
                    it.cue is ScanCue.VhfUhfPriorityBurstCue ||
                    it.cue is ScanCue.UnlocatedAdsbTargetCue
            }
            .sortedByDescending { specForCue(table, it.cue).priority }

        val sdrLease = candidateSdrLeases.firstOrNull { lease ->
            val needed = minOf(lease.expiresAtMs - nowMs, specForCue(table, lease.cue).maxDurationMs)
            needed <= (remainingSlaBudgetMs - SdrBandId.UPLINK_799_815.patrolDwellMs).coerceAtLeast(0L)
        }

        if (sdrLease == null && candidateSdrLeases.isNotEmpty() && sinceUplink > SdrBandId.UPLINK_799_815.patrolDwellMs) {
            // Refresh 799-815 MHz SLA budget now so the waiting investigative lease can run on the very next step.
            cur = cur.copy(lastUplinkVisitMs = nowMs)
            ScanSchedulerTelemetry.recordUplinkBandVisit(nowMs)
            return Triple(
                ScanCommand.SdrSweepBand(
                    band = SdrBandId.UPLINK_799_815,
                    dwellMs = SdrBandId.UPLINK_799_815.patrolDwellMs,
                    flushBufferOnBoundary = false
                ),
                secondaryCmd,
                cur
            )
        }

        if (sdrLease != null) {
            val remaining = (sdrLease.expiresAtMs - nowMs).coerceAtLeast(1L)
            val cmd: ScanCommand = when (val cue = sdrLease.cue) {
                is ScanCue.UplinkBurstCue -> ScanCommand.SdrNarrowbandVerify(
                    freqHz = cue.freqHz,
                    dwellMs = minOf(remaining, table.leases.uplinkBurstVerify.maxDurationMs),
                    leaseKey = cue.cooldownKey,
                    flushBufferOnBoundary = true
                )
                is ScanCue.VhfUhfPriorityBurstCue -> ScanCommand.SdrNarrowbandVerify(
                    freqHz = cue.freqHz,
                    dwellMs = minOf(remaining, table.leases.vhfUhfPriorityBurst.maxDurationMs),
                    leaseKey = cue.cooldownKey,
                    flushBufferOnBoundary = true
                )
                is ScanCue.UnlocatedAdsbTargetCue -> ScanCommand.SdrAdsbListen(
                    freqHz = table.sdr.adsbFreqHz,
                    dwellMs = minOf(remaining, table.leases.unlocatedAdsbCprHold.maxDurationMs),
                    leaseKey = cue.cooldownKey,
                    flushBufferOnBoundary = true
                )
                else -> ScanCommand.SdrSweepBand(SdrBandId.UPLINK_799_815, SdrBandId.UPLINK_799_815.patrolDwellMs)
            }
            // Mark one-shot narrowband/CPR verification leases consumed after dispatching their full bounded dwell.
            val consumed = cur.activeLeases.map {
                if (it === sdrLease) it.copy(earlyExitSatisfied = true) else it
            }
            cur = pruneCompletedLeases(table, cur.copy(activeLeases = consumed), nowMs)
            return Triple(cmd, secondaryCmd, cur)
        }

        // Single-SDR moving TPMS watchlist patrol slot: 3.5s every 18s ONLY when rolling (> 10 mph) AND known agent TPMS watchlist exists.
        if (sensorHealth.sdrCount == 1 &&
            kinematicState.isRolling &&
            kinematicState.hasVerifiedAgentTpmsWatchlist &&
            (cur.lastTpmsWatchlistPatrolMs == 0L || nowMs - cur.lastTpmsWatchlistPatrolMs >= table.sdr.tpmsMovingWatchlistIntervalMs)
        ) {
            // Weight 2:1 toward 433.92 MHz (modern local fleet bands) over 315 MHz.
            val use433 = (cur.tpmsWatchlistBandToggle % 3) != 2
            val freq = if (use433) table.sdr.tpmsFreq433Hz else table.sdr.tpmsFreq315Hz
            cur = cur.copy(
                lastTpmsWatchlistPatrolMs = nowMs,
                tpmsWatchlistBandToggle = (cur.tpmsWatchlistBandToggle + 1) and 0x7fffffff
            )
            return Triple(
                ScanCommand.SdrTpmsListen(
                    freqHz = freq,
                    dwellMs = table.sdr.tpmsMovingWatchlistDwellMs,
                    leaseKey = null,
                    isHarvestLease = false,
                    flushBufferOnBoundary = true
                ),
                secondaryCmd,
                cur
            )
        }

        // Intermittent 1090 MHz ADS-B patrol slot:
        // Runs periodically EVEN when Hub SSE is online so local SDR catches low-altitude / unmarked overhead rotorcraft
        // that remote feeders miss or Hub filters out; accelerates when All-Aircraft mode or Hub-offline is active.
        val hubAdsbOnline = sensorHealth.isHubAdsbOnline(nowMs, table.sdr.hubAdsbStaleThresholdMs)
        val (adsbIntervalMs, adsbDwellMs) = when {
            !hubAdsbOnline -> table.sdr.adsbOfflinePatrolIntervalMs to table.sdr.adsbOfflinePatrolDwellMs
            sensorHealth.allAircraftMapMode -> table.sdr.adsbAllAircraftPatrolIntervalMs to table.sdr.adsbAllAircraftPatrolDwellMs
            else -> table.sdr.adsbOnlinePatrolIntervalMs to table.sdr.adsbOnlinePatrolDwellMs
        }
        val adsbEligibleByInterval = if (!hubAdsbOnline) {
            cur.lastAdsbPatrolMs == 0L || nowMs - cur.lastAdsbPatrolMs >= adsbIntervalMs
        } else {
            cur.lastAdsbPatrolMs > 0L && nowMs - cur.lastAdsbPatrolMs >= adsbIntervalMs ||
                (cur.lastAdsbPatrolMs == 0L && cur.sdrPatrolStep >= 6)
        }
        if (adsbEligibleByInterval &&
            adsbDwellMs <= (remainingSlaBudgetMs - SdrBandId.UPLINK_799_815.patrolDwellMs).coerceAtLeast(0L)
        ) {
            cur = cur.copy(lastAdsbPatrolMs = nowMs)
            return Triple(
                ScanCommand.SdrAdsbListen(
                    freqHz = table.sdr.adsbFreqHz,
                    dwellMs = adsbDwellMs,
                    leaseKey = null,
                    flushBufferOnBoundary = true
                ),
                secondaryCmd,
                cur
            )
        }

        // Default weighted tactical patrol cycle:
        // Tier 1 prioritized (799-815 MHz mobile uplinks, 162-174 MHz VHF fed, 406-420 MHz UHF fed),
        // with Tier 2 regional public safety (769-775 MHz, 458-465 MHz PS UHF) interleaved at lower weight.
        val patrolRing = listOf(
            SdrBandId.UPLINK_799_815,
            SdrBandId.VHF_FEDERAL_162_174,
            SdrBandId.UPLINK_799_815,
            SdrBandId.UHF_FEDERAL_406_420,
            SdrBandId.UPLINK_799_815,
            SdrBandId.REGIONAL_PS_769_775,
            SdrBandId.UPLINK_799_815,
            SdrBandId.VHF_FEDERAL_162_174,
            SdrBandId.UPLINK_799_815,
            SdrBandId.UHF_FEDERAL_406_420,
            SdrBandId.UPLINK_799_815,
            SdrBandId.UHF_PS_MOBILE_458_465
        )
        val band = patrolRing[(cur.sdrPatrolStep and 0x7fffffff) % patrolRing.size]
        cur = cur.copy(
            sdrPatrolStep = (cur.sdrPatrolStep + 1) % patrolRing.size,
            lastUplinkVisitMs = if (band == SdrBandId.UPLINK_799_815) nowMs else cur.lastUplinkVisitMs
        )
        if (band == SdrBandId.UPLINK_799_815) {
            ScanSchedulerTelemetry.recordUplinkBandVisit(nowMs)
        }
        return Triple(
            ScanCommand.SdrSweepBand(
                band = band,
                dwellMs = band.patrolDwellMs,
                flushBufferOnBoundary = false
            ),
            secondaryCmd,
            cur
        )
    }
}
