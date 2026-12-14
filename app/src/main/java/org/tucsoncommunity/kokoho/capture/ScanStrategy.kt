package org.tucsoncommunity.kokoho.capture

/**
 * Policy-as-data declarative scan strategy table for Unit 1 (USB Wi-Fi + RTL-SDR).
 * Hardware drivers execute commands emitted by [ScanScheduler] without hardcoding
 * regional channel rules, investigative TTLs, or TPMS heuristics.
 */
data class ScanStrategyTable(
    val wifi: WifiPatrolPolicy = WifiPatrolPolicy(),
    val sdr: SdrPatrolPolicy = SdrPatrolPolicy(),
    val leases: LeasePolicyTable = LeasePolicyTable()
) {
    companion object {
        val DEFAULT = ScanStrategyTable()
    }
}

data class WifiPatrolPolicy(
    /** Primary US 2.4 GHz non-overlapping channels (Ch 6 carries FAA Wi-Fi Beacon/NAN RID on 2437 MHz). */
    val primary24Channels: List<Int> = listOf(1, 6, 11),
    /** Optional secondary US 2.4 GHz channels (empty by default so routine patrol drops overlapping 2..10). */
    val secondary24Channels: List<Int> = emptyList(),
    /** Active US non-DFS 5 GHz UNII-1 and UNII-3 channels (DFS radar channels 52..144 excluded from patrol). */
    val active5GhzChannels: List<Int> = listOf(36, 40, 44, 48, 149, 153, 157, 161, 165),
    /** 4:1 primary-to-secondary weighting on 2.4 GHz patrol schedule when secondary channels are explicitly enabled. */
    val primaryWeight: Int = 4,
    /** Fast patrol dwell on 2.4 GHz channels (ms; 12-channel dual-band cycle ~1.9 s). */
    val patrolDwell24Ms: Long = 160L,
    /** Fast patrol dwell on 5 GHz channels (ms; 12-channel dual-band cycle ~1.9 s). */
    val patrolDwell5Ms: Long = 160L,
    /** Channel dedicated to FAA Wi-Fi Beacon / NAN Remote ID holds. */
    val remoteIdChannel: Int = 6
) {
    val allUs24Channels: List<Int>
        get() = (primary24Channels + secondary24Channels).distinct()

    val allUsPatrolChannels: List<Int>
        get() = allUs24Channels + active5GhzChannels

    /** US FCC-legal channels allowed for explicit locks / investigative holds (1..11, active 5 GHz, 6 GHz). */
    fun isUsLegalPatrolChannel(channel: Int): Boolean =
        channel in 1..11 ||
            channel in active5GhzChannels ||
            channel >= 5_955

    /** Routine patrol channels: strictly non-overlapping primary 2.4 GHz (1, 6, 11), optional secondary, active 5 GHz, 6 GHz. */
    fun isRoutinePatrolChannel(channel: Int): Boolean =
        channel in primary24Channels ||
            channel in secondary24Channels ||
            channel in active5GhzChannels ||
            channel >= 5_955

    fun dwellMsForChannel(channel: Int): Long =
        if (channel > 14) patrolDwell5Ms else patrolDwell24Ms

    /**
     * Builds the deterministic US-legal routine patrol sequence for an adapter's [capableChannels].
     * Strictly strips non-US channels (12, 13, 14), DFS channels (52..144), and overlapping 2.4 GHz
     * channels (2, 3, 4, 5, 7, 8, 9, 10) unless explicitly configured in [secondary24Channels].
     */
    fun buildWeightedPatrolPlan(capableChannels: List<Int> = allUsPatrolChannels): List<Int> {
        val legal = capableChannels.filter { isUsLegalPatrolChannel(it) }.distinct()
        if (legal.isEmpty()) return primary24Channels
        val p24 = legal.filter { it in primary24Channels }
        val s24 = legal.filter { it in secondary24Channels && it !in primary24Channels }
        val g5 = legal.filter { it > 14 }

        val weighted24 = if (p24.isNotEmpty() && s24.isNotEmpty()) {
            val out = ArrayList<Int>(s24.size * (primaryWeight + 1))
            var pIdx = 0
            for (sec in s24) {
                repeat(primaryWeight) {
                    out += p24[pIdx++ % p24.size]
                }
                out += sec
            }
            out
        } else {
            p24 + s24
        }

        if (weighted24.isEmpty() && g5.isEmpty()) return primary24Channels
        if (g5.isEmpty()) return weighted24
        if (weighted24.isEmpty()) return g5

        // Interleave active 5 GHz UNII-1/UNII-3 channels evenly with non-overlapping 2.4 GHz 1/6/11.
        val out = ArrayList<Int>(weighted24.size + g5.size)
        val stride = maxOf(1, weighted24.size / g5.size)
        var g5Idx = 0
        for (i in weighted24.indices) {
            out += weighted24[i]
            if ((i + 1) % stride == 0 && g5Idx < g5.size) {
                out += g5[g5Idx++]
            }
        }
        while (g5Idx < g5.size) {
            out += g5[g5Idx++]
        }
        return out
    }
}

enum class SdrBandId(
    val label: String,
    val startHz: Long,
    val endHz: Long,
    val tier: Int,
    val patrolDwellMs: Long
) {
    UPLINK_799_815("799-815 MHz Mobile Uplink", 799_000_000L, 815_000_000L, tier = 1, patrolDwellMs = 350L),
    VHF_FEDERAL_162_174("162-174 MHz Federal VHF", 162_000_000L, 174_000_000L, tier = 1, patrolDwellMs = 280L),
    UHF_FEDERAL_406_420("406-420 MHz Federal UHF", 406_000_000L, 420_000_000L, tier = 1, patrolDwellMs = 280L),
    REGIONAL_PS_769_775("769-775 MHz Regional PS", 769_000_000L, 775_000_000L, tier = 2, patrolDwellMs = 220L),
    UHF_PS_MOBILE_458_465("458-465 MHz Public Safety UHF", 458_000_000L, 465_650_000L, tier = 2, patrolDwellMs = 180L)
}

data class SdrPatrolPolicy(
    /** Hard revisit SLA ceiling for 799-815 MHz intermittent mobile uplinks (ms). */
    val uplinkRevisitSlaMs: Long = 2_500L,
    /** Guard threshold inside the SLA where scheduler preempts lower-tier work to revisit 799-815 MHz. */
    val uplinkRevisitGuardMs: Long = 1_600L,
    /** Tier 1 priority bands. */
    val tier1Bands: List<SdrBandId> = listOf(
        SdrBandId.UPLINK_799_815,
        SdrBandId.VHF_FEDERAL_162_174,
        SdrBandId.UHF_FEDERAL_406_420
    ),
    /** Tier 2 regional public safety bands (visited at lower weight; commercial UHF excluded). */
    val tier2Bands: List<SdrBandId> = listOf(
        SdrBandId.REGIONAL_PS_769_775,
        SdrBandId.UHF_PS_MOBILE_458_465
    ),
    /** Intermittent 1090 MHz ADS-B settings: runs periodically even when Hub SSE is online to catch low-altitude / unmarked overhead rotorcraft. */
    val adsbFreqHz: Long = 1_090_000_000L,
    val hubAdsbStaleThresholdMs: Long = 30_000L,
    val adsbOnlinePatrolDwellMs: Long = 1_400L,
    val adsbOnlinePatrolIntervalMs: Long = 25_000L,
    val adsbAllAircraftPatrolDwellMs: Long = 1_600L,
    val adsbAllAircraftPatrolIntervalMs: Long = 12_000L,
    val adsbOfflinePatrolDwellMs: Long = 1_500L,
    val adsbOfflinePatrolIntervalMs: Long = 15_000L,
    /** Mathematically honest TPMS policy. */
    val tpmsFreq433Hz: Long = 433_920_000L,
    val tpmsFreq315Hz: Long = 315_000_000L,
    val tpmsMinRollingSpeedMph: Double = 10.0,
    val tpmsMovingWatchlistDwellMs: Long = 3_500L,
    val tpmsMovingWatchlistIntervalMs: Long = 18_000L,
    val tpmsHarvestPulse433Ms: Long = 4_000L,
    val tpmsHarvestUplinkCheckMs: Long = 2_000L,
    val tpmsHarvestPulse315Ms: Long = 4_000L,
    val tpmsHarvestEarlyExitWheels: Int = 2,
    /** Continuous alternating slice duration on SDR #2 when 2+ RTL-SDR dongles are attached. */
    val dualSdrSecondaryTpmsSliceMs: Long = 4_000L
)

data class LeaseSpec(
    val priority: Int,
    val maxDurationMs: Long,
    val cooldownMs: Long
)

data class LeasePolicyTable(
    val uplinkBurstVerify: LeaseSpec = LeaseSpec(priority = 100, maxDurationMs = 1_500L, cooldownMs = 12_000L),
    val vhfUhfPriorityBurst: LeaseSpec = LeaseSpec(priority = 85, maxDurationMs = 800L, cooldownMs = 10_000L),
    val wifiSsidMicroPark: LeaseSpec = LeaseSpec(priority = 90, maxDurationMs = 2_500L, cooldownMs = 30_000L),
    val droneRidHold: LeaseSpec = LeaseSpec(priority = 95, maxDurationMs = 3_500L, cooldownMs = 20_000L),
    val corroboratedVehicleTpmsHarvest: LeaseSpec = LeaseSpec(priority = 80, maxDurationMs = 40_000L, cooldownMs = 120_000L),
    val unlocatedAdsbCprHold: LeaseSpec = LeaseSpec(priority = 75, maxDurationMs = 1_800L, cooldownMs = 30_000L),
    val uplinkBurstMinSnrDb: Int = 28,
    val uplinkBurstStartHz: Long = 806_000_000L,
    val uplinkBurstEndHz: Long = 815_000_000L
)

/** Typed investigative cues that request bounded Tier B leases. */
sealed class ScanCue {
    abstract val cooldownKey: String
    abstract val cueType: String

    data class UplinkBurstCue(
        val freqHz: Long,
        val snrDb: Int
    ) : ScanCue() {
        override val cooldownKey: String get() = "uplink:${freqHz / 12_500L}"
        override val cueType: String get() = "UplinkBurstCue"
    }

    data class VhfUhfPriorityBurstCue(
        val freqHz: Long,
        val snrDb: Int
    ) : ScanCue() {
        override val cooldownKey: String get() = "vhfuhf:${freqHz / 12_500L}"
        override val cueType: String get() = "VhfUhfPriorityBurstCue"
    }

    data class WifiTargetWithoutSsidCue(
        val mac: String,
        val channel: Int
    ) : ScanCue() {
        override val cooldownKey: String get() = "wifi_ssid:${mac.uppercase()}"
        override val cueType: String get() = "WifiTargetWithoutSsidCue"
    }

    data class DroneRidFrameCue(
        val channel: Int = 6
    ) : ScanCue() {
        override val cooldownKey: String get() = "drone_rid:ch$channel"
        override val cueType: String get() = "DroneRidFrameCue"
    }

    data class CorroboratedVehicleCue(
        val entityKey: String
    ) : ScanCue() {
        override val cooldownKey: String get() = "tpms_harvest:${entityKey.uppercase()}"
        override val cueType: String get() = "CorroboratedVehicleCue"
    }

    data class UnlocatedAdsbTargetCue(
        val icaoHex: String
    ) : ScanCue() {
        override val cooldownKey: String get() = "adsb_cpr:${icaoHex.uppercase()}"
        override val cueType: String get() = "UnlocatedAdsbTargetCue"
    }
}

/** Active bounded investigative lease tracked by [ScanScheduler]. */
data class ActiveLease(
    val cue: ScanCue,
    val startedAtMs: Long,
    val expiresAtMs: Long,
    val earlyExitSatisfied: Boolean = false,
    /** Used by [ScanCue.CorroboratedVehicleCue] to track locked non-own wheel IDs and pulse phase. */
    val harvestedWheelIds: Set<String> = emptySet(),
    val harvestPhaseIndex: Int = 0
)

/** Kinematic and watchlist context read by [ScanScheduler]. */
data class KinematicContext(
    val speedMph: Double = 0.0,
    val hasVerifiedAgentTpmsWatchlist: Boolean = false
) {
    val isRolling: Boolean
        get() = speedMph > 10.0

    companion object {
        fun fromSpeedMps(speedMps: Double, hasVerifiedAgentTpmsWatchlist: Boolean): KinematicContext =
            KinematicContext(
                speedMph = (speedMps * 2.2369362920544).coerceAtLeast(0.0),
                hasVerifiedAgentTpmsWatchlist = hasVerifiedAgentTpmsWatchlist
            )
    }
}

/** Live sensor availability context read by [ScanScheduler]. */
data class SensorContext(
    val usbWifiAttached: Boolean = false,
    val usbWifiCapableChannels: List<Int> = ScanStrategyTable.DEFAULT.wifi.allUsPatrolChannels,
    val sdrCount: Int = 0,
    val hubAdsbLastSeenMs: Long = 0L,
    val nowMsHint: Long = 0L,
    val hubAdsbOnlineOverride: Boolean? = null,
    val allAircraftMapMode: Boolean = false
) {
    fun isHubAdsbOnline(nowMs: Long, staleThresholdMs: Long = 30_000L): Boolean {
        hubAdsbOnlineOverride?.let { return it }
        return hubAdsbLastSeenMs > 0L && (nowMs - hubAdsbLastSeenMs) in 0L..staleThresholdMs
    }
}

enum class DecoderMode {
    WIFI_MONITOR,
    WIFI_SSID_MICRO_PARK,
    WIFI_DRONE_RID_HOLD,
    SDR_WIDEBAND_SWEEP,
    SDR_NARROWBAND_P25_VERIFY,
    SDR_ADSB_1090,
    SDR_TPMS_OOK_FSK
}

/** Deterministic commands emitted by [ScanScheduler.step]. */
sealed class ScanCommand {
    data class WifiTune(
        val channel: Int,
        val dwellMs: Long,
        val mode: DecoderMode,
        val leaseKey: String? = null
    ) : ScanCommand()

    data class SdrSweepBand(
        val band: SdrBandId,
        val dwellMs: Long,
        val mode: DecoderMode = DecoderMode.SDR_WIDEBAND_SWEEP,
        val flushBufferOnBoundary: Boolean = false
    ) : ScanCommand()

    data class SdrNarrowbandVerify(
        val freqHz: Long,
        val dwellMs: Long,
        val leaseKey: String,
        val mode: DecoderMode = DecoderMode.SDR_NARROWBAND_P25_VERIFY,
        val flushBufferOnBoundary: Boolean = true
    ) : ScanCommand()

    data class SdrAdsbListen(
        val freqHz: Long,
        val dwellMs: Long,
        val leaseKey: String? = null,
        val mode: DecoderMode = DecoderMode.SDR_ADSB_1090,
        val flushBufferOnBoundary: Boolean = true
    ) : ScanCommand()

    data class SdrTpmsListen(
        val freqHz: Long,
        val dwellMs: Long,
        val leaseKey: String? = null,
        val isHarvestLease: Boolean = false,
        val mode: DecoderMode = DecoderMode.SDR_TPMS_OOK_FSK,
        val flushBufferOnBoundary: Boolean = true
    ) : ScanCommand()

    data class Composite(
        val wifi: WifiTune?,
        val sdrPrimary: ScanCommand?,
        val sdrSecondary: SdrTpmsListen? = null
    ) : ScanCommand()

    data object Idle : ScanCommand()
}
