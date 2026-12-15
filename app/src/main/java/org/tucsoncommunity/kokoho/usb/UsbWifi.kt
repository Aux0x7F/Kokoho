package org.tucsoncommunity.kokoho.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import androidx.core.content.ContextCompat

/** One device heard by a USB WiFi adapter in monitor mode. */
data class MonitorSighting(
    val mac: String,
    /** Network name (access points), null for client devices and hidden networks. */
    val ssid: String?,
    val rssi: Int,
    val frequencyMhz: Int,
    /** Access point (beacon / probe response) or a client device (probe request, data). */
    val isAccessPoint: Boolean,
    /** The access point a client was talking to, when known. */
    val bssid: String? = null,
    /** Network names a client device asked for by name (probe requests). */
    val probedSsids: List<String> = emptyList(),
    /** Maker / model / device name from its WPS block. */
    val wps: ProbeIntel.Wps? = null,
    /** How it builds its probe requests: marks a device model / OS ([ProbeIntel.fingerprint]). */
    val fingerprint: String? = null,
    /** What its probe requests say about it in words ([ProbeIntel.traits]). */
    val probeTraits: String? = null,
    /** FlipDeFlock's probe skeleton hash ([ProbeIntel.skeletonHash]). */
    val probeSkeleton: Long? = null,
    /** An access point hiding its name; [ssid] is then the name revealed by a device joining or asking for it. */
    val hiddenNetwork: Boolean = false,
    /** A client that sent wildcard probe requests (no network name). */
    val wildcardProbe: Boolean = false,
    /** Its probe requests carried the Wi-Fi Alliance element Flock cameras send ([MonitorFrames.Ies.flockIe]). */
    val flockProbeIe: Boolean = false,
    /** Its latest run of wildcard probes: how steadily it probes ([org.tucsoncommunity.kokoho.detect.ProbeBehaviour]). */
    val probeRun: org.tucsoncommunity.kokoho.detect.ProbeBehaviour.Run? = null,
    /** An access point's beacon elements, security text and WiFi generation, read like the phone's own scan. */
    val infoElements: List<Pair<Int, ByteArray>> = emptyList(),
    val capabilities: String = "",
    val standard: String? = null,
    /** When its WiFi came up, from the beacon clock. */
    val upSince: Long? = null,
    /** Data bytes it sent while heard. */
    val dataBytes: Long = 0,
    /** The random address this client used before it changed it, when linked ([MonitorFrames]: probe fingerprint and sequence number). */
    val previousMac: String? = null,
    /** True only when at least one received frame carried a real PHY signal reading. */
    val rssiMeasured: Boolean = true
) {
    /** Real measured RSSI in dBm, or null when no frame carried a PHY signal report. */
    val measuredRssi: Int? get() = if (rssiMeasured && rssi > -127) rssi else null
}

/**
 * USB WiFi adapters on an OTG cable, put in receive-only monitor mode while
 * scanning: no Android scan throttling, longer range, and client devices (laptops,
 * phones, cameras talking to a router) that the phone's own WiFi scan never sees.
 * Android asks once per adapter for USB permission.
 */
object UsbWifi {

    private const val TAG = "UsbWifi"
    internal const val ACTION_PERMISSION = "org.tucsoncommunity.kokoho.USB_WIFI_PERMISSION"
    /** Delay between USB Wi-Fi and RTL-SDR hub bring-up so peak USB inrush current never overlaps. */
    const val USB_HUB_BRINGUP_STAGGER_MS = 1_500L

    @Volatile
    internal var lastBringUpStartedAtMs: Long = 0L

    internal fun hasStreamingAdapter(): Boolean = sessions.any { !it.stopped && it.channels.isNotEmpty() }

    /** Driver families. */
    enum class Driver { RTL88XXAU, RTL8812AU, RTL88X2BU, RTL8187, RT3070, RTL8814AU, MT7612U, MT7610U, MT7921U, AR9271 }

    /** A supported adapter: the chip name shown to the user and the driver that runs it. */
    data class Chip(val name: String, val driver: Driver)

    private val AU = Chip("RTL8811AU / 8821AU", Driver.RTL88XXAU)
    private val AU12 = Chip("RTL8812AU", Driver.RTL8812AU)
    private val BU = Chip("RTL8812BU / 8822BU", Driver.RTL88X2BU)
    private val L8187 = Chip("RTL8187L", Driver.RTL8187)
    private val B8187 = Chip("RTL8187B", Driver.RTL8187)
    private val RT3070 = Chip("RT3070", Driver.RT3070)
    private val RT53 = Chip("RT5370", Driver.RT3070)
    private val AU14 = Chip("RTL8814AU", Driver.RTL8814AU)
    private val MT = Chip("MT7612U", Driver.MT7612U)
    private val MT10 = Chip("MT7610U", Driver.MT7610U)
    private val ATH = Chip("AR9271", Driver.AR9271)
    private val MT21 = Chip("MT7921AU", Driver.MT7921U)

    /**
     * USB IDs with a working driver: vendor:product -> chip. 88x2bu and 8814au IDs from the
     * Linux rtw88 driver, RTL8187 IDs from rtl8187, RT3070 IDs from rt2800usb (the RT3070
     * driver checks the chip and declines other Ralink chips sharing an ID), MT76x2U IDs from
     * mt76x2u, MT7921AU IDs from mt7921u (not its MT7902, which needs other firmware), AR9271 IDs
     * from ath9k_htc (not its AR7010 ones, which need other firmware).
     */
    private val SUPPORTED: Map<Pair<Int, Int>, Chip> = mapOf(
        (0x0bda to 0x0811) to AU, // ALFA AWUS036ACS and other 88xxau dongles
        (0x0bda to 0x8812) to AU12, // ALFA AWUS036ACH and other RTL8812AU dongles (IDs from the rtl8812au driver)
        (0x0bda to 0x881a) to AU12, (0x0bda to 0x881b) to AU12, (0x0bda to 0x881c) to AU12,
        (0x0409 to 0x0408) to AU12, (0x0411 to 0x025d) to AU12, (0x04bb to 0x0952) to AU12, // NEC, Buffalo WI-U3-866D, I-O DATA
        (0x050d to 0x1106) to AU12, (0x050d to 0x1109) to AU12, (0x0586 to 0x3426) to AU12, (0x0789 to 0x016e) to AU12, // Belkin, ZyXEL, Logitec
        (0x07b8 to 0x8812) to AU12, (0x0846 to 0x9051) to AU12, (0x0b05 to 0x17d2) to AU12, (0x0df6 to 0x0074) to AU12, // Abocom, Netgear A6200v2, ASUS
        (0x0e66 to 0x0022) to AU12, (0x1058 to 0x0632) to AU12, (0x13b1 to 0x003f) to AU12, (0x148f to 0x9097) to AU12, // Hawking, WD, Linksys WUSB6300
        (0x1740 to 0x0100) to AU12, (0x2001 to 0x330e) to AU12, (0x2001 to 0x3313) to AU12, (0x2001 to 0x3315) to AU12, // EnGenius, D-Link
        (0x2001 to 0x3316) to AU12, (0x2019 to 0xab30) to AU12, (0x20f4 to 0x805b) to AU12, // Planex, TRENDnet
        (0x2357 to 0x0101) to AU12, (0x2357 to 0x0103) to AU12, (0x2357 to 0x010d) to AU12, // TP-Link Archer T4U / T4UH
        (0x2357 to 0x010e) to AU12, (0x2357 to 0x010f) to AU12, (0x2357 to 0x0122) to AU12,
        (0x2604 to 0x0012) to AU12, (0x7392 to 0xa822) to AU12, // Tenda U12, Edimax
        (0x0bda to 0xb812) to Chip("RTL8812BU", Driver.RTL88X2BU), // generic AC1200 dongles (e.g. Wise Tiger)
        (0x0bda to 0xb82c) to Chip("RTL8822BU", Driver.RTL88X2BU),
        (0x0bda to 0x2102) to BU, (0x0bda to 0xb81a) to BU,
        (0x7392 to 0xb822) to BU, (0x7392 to 0xc822) to BU, (0x7392 to 0xd822) to BU, // Edimax EW-7822U*
        (0x7392 to 0xe822) to BU, (0x7392 to 0xf822) to BU,
        (0x0b05 to 0x1841) to BU, (0x0b05 to 0x184c) to BU, (0x0b05 to 0x19aa) to BU, // ASUS USB-AC53 / AC55 / AC58
        (0x0b05 to 0x1870) to BU, (0x0b05 to 0x1874) to BU,
        (0x2001 to 0x331e) to BU, (0x2001 to 0x331c) to BU, (0x2001 to 0x331f) to BU, (0x2001 to 0x3322) to BU, // D-Link
        (0x13b1 to 0x0043) to BU, (0x13b1 to 0x0045) to BU, // Linksys WUSB6400M / WUSB3600 v2
        (0x2357 to 0x012d) to BU, (0x2357 to 0x0138) to BU, (0x2357 to 0x0115) to BU, // TP-Link Archer T3U / T4U v3
        (0x2357 to 0x012e) to BU, (0x2357 to 0x0116) to BU, (0x2357 to 0x0117) to BU,
        (0x0846 to 0x9055) to BU, // Netgear A6150
        (0x0e66 to 0x0025) to BU, (0x04ca to 0x8602) to BU,
        (0x20f4 to 0x808a) to BU, (0x20f4 to 0x805a) to BU, // TRENDnet
        (0x056e to 0x4011) to BU, (0x2c4e to 0x0107) to BU, (0x2c4e to 0x010a) to BU,
        (0x0411 to 0x03d1) to BU, (0x0411 to 0x03d0) to BU, // Buffalo
        (0x0bda to 0x8187) to L8187, // ALFA AWUS036H and other RTL8187L dongles
        (0x0b05 to 0x171d) to L8187, (0x0769 to 0x11f2) to L8187, (0x0789 to 0x010c) to L8187,
        (0x0846 to 0x6100) to L8187, (0x0846 to 0x6a00) to L8187, (0x03f0 to 0xca02) to L8187, // Netgear WG111v2, HP
        (0x0df6 to 0x000d) to L8187, (0x114b to 0x0150) to L8187, (0x1371 to 0x9401) to L8187,
        (0x13d1 to 0xabe6) to L8187, (0x18e8 to 0x6232) to L8187, (0x1b75 to 0x8187) to L8187,
        (0x0bda to 0x8189) to B8187, (0x0bda to 0x8197) to B8187, (0x0bda to 0x8198) to B8187,
        (0x050d to 0x705e) to B8187, (0x0846 to 0x4260) to B8187, (0x0df6 to 0x0028) to B8187, // Belkin, Netgear WG111v3
        (0x0df6 to 0x0029) to B8187, (0x1737 to 0x0073) to B8187,
        (0x148f to 0x3070) to RT3070, // ALFA AWUS036NH / AWUS036NEH and other RT3070 dongles
        (0x148f to 0x2070) to RT3070, (0x7392 to 0x7711) to RT3070, (0x1737 to 0x0077) to RT3070, (0x2019 to 0xab25) to RT3070,
        (0x148f to 0x5370) to RT53, (0x148f to 0x5372) to Chip("RT5372", Driver.RT3070), // generic Ralink dongles
        (0x043e to 0x7a12) to RT53, (0x0b05 to 0x17e8) to RT53, (0x13d3 to 0x3329) to RT53, (0x13d3 to 0x3365) to RT53,
        (0x2001 to 0x3c15) to RT53, (0x2001 to 0x3c19) to RT53, (0x2001 to 0x3c1c) to RT53, (0x2001 to 0x3c1d) to RT53,
        (0x2001 to 0x3c1e) to RT53, (0x2001 to 0x3c20) to RT53, (0x2001 to 0x3c22) to RT53, (0x2001 to 0x3c23) to RT53,
        (0x043e to 0x7a22) to RT53, (0x043e to 0x7a42) to RT53, (0x04da to 0x1801) to RT53, (0x04da to 0x1800) to RT53,
        (0x04da to 0x23f6) to RT53, (0x0471 to 0x2104) to RT53, (0x0471 to 0x2180) to RT53, (0x0471 to 0x2181) to RT53,
        (0x0471 to 0x2182) to RT53,
        (0x148f to 0x7610) to MT10, (0x13b1 to 0x003e) to MT10, (0x0e8d to 0x7610) to MT10, (0x7392 to 0xa711) to MT10,
        (0x148f to 0x761a) to MT10, (0x148f to 0x760a) to MT10, (0x0b05 to 0x17d1) to MT10, (0x0b05 to 0x17db) to MT10,
        (0x0df6 to 0x0075) to MT10, (0x2019 to 0xab31) to MT10, (0x2001 to 0x3d02) to MT10, (0x0586 to 0x3425) to MT10,
        (0x07b8 to 0x7610) to MT10, (0x04bb to 0x0951) to MT10, (0x057c to 0x8502) to MT10, (0x293c to 0x5702) to MT10,
        (0x20f4 to 0x806b) to MT10, (0x7392 to 0xc711) to MT10, (0x0df6 to 0x0079) to MT10, (0x2357 to 0x0123) to MT10,
        (0x2357 to 0x010b) to MT10, (0x2357 to 0x0105) to MT10,
        (0x0bda to 0x8813) to AU14, // ALFA AWUS1900
        (0x056e to 0x400b) to AU14, (0x056e to 0x400d) to AU14, (0x0846 to 0x9054) to AU14, // ELECOM, Netgear A7000
        (0x0b05 to 0x1817) to AU14, (0x0b05 to 0x1852) to AU14, (0x0b05 to 0x1853) to AU14, // ASUS USB-AC68
        (0x0e66 to 0x0026) to AU14, (0x2001 to 0x331a) to AU14, (0x20f4 to 0x809a) to AU14, (0x20f4 to 0x809b) to AU14,
        (0x2357 to 0x0106) to AU14, (0x7392 to 0xa834) to AU14, (0x7392 to 0xa833) to AU14, // TP-Link Archer T9UH, Edimax
        (0x0e8d to 0x7612) to MT, // ALFA AWUS036ACM, Aukey USB-AC1200
        (0x0b05 to 0x1833) to MT, (0x0b05 to 0x17eb) to MT, (0x0b05 to 0x180b) to MT, // ASUS USB-AC54 / AC55 / N53 B1
        (0x057c to 0x8503) to MT, (0x7392 to 0xb711) to MT, (0x056e to 0x400a) to MT, (0x0e8d to 0x7632) to MT,
        (0x0471 to 0x2126) to MT, (0x0471 to 0x7600) to MT, (0x2c4e to 0x0103) to MT,
        (0x0846 to 0x9014) to MT, (0x0846 to 0x9053) to MT, // Netgear WNDA3100v3, A6210
        (0x045e to 0x02e6) to MT, (0x045e to 0x02fe) to MT, (0x2357 to 0x0137) to MT, // Xbox One wireless adapter, TP-Link
        (0x0e8d to 0x7961) to MT21, // ALFA AWUS036AXML and other MT7921AU (WiFi 6E) dongles
        (0x3574 to 0x6211) to MT21, (0x0846 to 0x9060) to MT21, (0x0846 to 0x9065) to MT21, // Comfast CF-952AX, Netgear A8000 / A7500
        (0x35bc to 0x0107) to MT21, // TP-Link TXE50UH
        (0x0cf3 to 0x9271) to ATH, // ALFA AWUS036NHA, TP-Link TL-WN722N v1
        (0x0cf3 to 0x1006) to ATH, (0x0846 to 0x9030) to ATH, (0x07b8 to 0x9271) to ATH, (0x07d1 to 0x3a10) to ATH,
        (0x13d3 to 0x3327) to ATH, (0x13d3 to 0x3328) to ATH, (0x13d3 to 0x3346) to ATH, (0x13d3 to 0x3348) to ATH,
        (0x13d3 to 0x3349) to ATH, (0x13d3 to 0x3350) to ATH, (0x04ca to 0x4605) to ATH, (0x040d to 0x3801) to ATH,
        (0x0cf3 to 0xb003) to ATH, (0x0cf3 to 0xb002) to ATH, (0x057c to 0x8403) to ATH, (0x0471 to 0x209e) to ATH,
        (0x1eda to 0x2315) to ATH
    )
    /** Known monitor-mode chips without a driver here yet (named in the status so users know why). */
    private val KNOWN = mapOf(
        (0x0bda to 0xc811) to "RTL8811CU / 8821CU", (0x0bda to 0xc820) to "RTL8821CU", (0x0bda to 0xc812) to "RTL8812CU",
        (0x0cf3 to 0x7010) to "AR7010", (0x0cf3 to 0x7015) to "AR7010",
        (0x148f to 0x3071) to "RT3071", (0x148f to 0x3072) to "RT3072"
    )

    private var receiver: BroadcastReceiver? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var attachGraceRunnable: Runnable? = null

    private fun cancelPendingAttachGrace() {
        attachGraceRunnable?.let { runCatching { main.removeCallbacks(it) } }
        attachGraceRunnable = null
    }
    /** Debug builds: driver commands from adb, e.g.
     *  `adb shell am broadcast -a org.tucsoncommunity.kokoho.USB_WIFI_CMD -p org.tucsoncommunity.kokoho.debug --es cmd "park 11"` */
    private var cmdReceiver: BroadcastReceiver? = null
    private const val ACTION_CMD = "org.tucsoncommunity.kokoho.USB_WIFI_CMD"
    private var onSightings: ((List<MonitorSighting>) -> Unit)? = null
    @Volatile private var appContext: Context? = null

    private fun supervisorSourceId(deviceName: String): String = "wifi:$deviceName"

    private val promptedDeviceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val stallReconnectByDevice =
        java.util.concurrent.ConcurrentHashMap<String, org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker>()

    private fun stallTrackerFor(deviceName: String) =
        stallReconnectByDevice.computeIfAbsent(deviceName) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker()
        }

    /** Refreshes UsbSensorSupervisor and SensorHealthSupervisor liveness whenever BulkRx receives bytes from the active adapter. */
    internal fun noteBulkRxActivity() {
        val s = current.get() ?: return
        if (!s.stopped) {
            val now = System.currentTimeMillis()
            stallTrackerFor(s.device).onHealthyData(now)
            UsbSensorSupervisor.onUsbActivity(supervisorSourceId(s.device), appContext)
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiActivity(s.device, now)
        }
    }

    /** Called by BulkRx at 6,000 ms zero-transfer silence after attempting endpoint halt clear / driver soft-reset. */
    internal fun onBulkRxStallSoftReset(tag: String, elapsedMs: Long) {
        val s = current.get() ?: return
        if (s.stopped) return
        log("$tag: stall soft-reset invoked at ${elapsedMs} ms on ${s.device}")
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiStallSoftReset(s.device, elapsedMs)
        val decision = stallTrackerFor(s.device).onStall()
        if (decision != null) {
            scheduleGraduatedStallReconnect(s.device, tag, "rx_stall_${elapsedMs}ms", decision)
        }
    }

    /**
     * Called by BulkRx at 8,000 ms zero-transfer silence when soft-reset did not restore transfers:
     * triggers graduated soft reconnect (5 s, 15 s, 30 s; max 3 attempts per attach), or escalates
     * to honest Dropped posture once attempts are exhausted.
     */
    internal fun onBulkRxStallHardDrop(tag: String, elapsedMs: Long) {
        val s = current.get() ?: return
        if (s.stopped) return
        val decision = stallTrackerFor(s.device).onStall(
            stallCountOverride = org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker.STALL_THRESHOLD
        )
        if (decision != null) {
            scheduleGraduatedStallReconnect(s.device, tag, "rx_stall_${elapsedMs}ms", decision)
            return
        }
        val ctx = appContext
        log("$tag: RX stall (${elapsedMs} ms) on ${s.device} exhausted graduated reconnect attempts (3/3) - marking dropped")
        UsbSensorSupervisor.onUsbDropped(supervisorSourceId(s.device), "rx_stall_${elapsedMs}ms", ctx)
        stopAdapter(
            s.device,
            "USB WiFi adapter stalled - replug or tap Sensor Health to retry",
            reason = "rx_stall_${elapsedMs}ms",
            unexpectedDrop = true
        )
    }

    @Synchronized
    private fun scheduleGraduatedStallReconnect(
        deviceName: String,
        tag: String,
        reason: String,
        decision: org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.UsbStallRepairTracker.ReconnectDecision
    ) {
        val ctx = appContext
        val target = sessions.firstOrNull { it.device == deviceName } ?: return
        if (target.stopped) return
        log("$tag: zero-transfer stall ($reason) on $deviceName - graduated soft reconnect attempt ${decision.attempt}/${decision.maxAttempts} in ${decision.delayMs / 1000} s")
        target.reconnecting = true
        target.stop()
        sessions -= target
        if (sessions.isEmpty()) {
            idle = "USB WiFi (${target.chip.name}) - reconnecting (${decision.attempt}/${decision.maxAttempts})"
        }
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiReconnecting(deviceName, decision.attempt)
        if (ctx != null && receiver != null) {
            main.postDelayed({
                if (receiver != null) connect(ctx, ask = false)
            }, decision.delayMs)
        }
    }

    /** Reports bad-checksum RX stats for periodic hardware health auditing (e.g. RTL8814AU). */
    internal fun reportBadChecksumStats(badChecksums: Long, totalFrames: Long) {
        val s = current.get() ?: return
        if (!s.stopped) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiBadChecksumAudit(
                deviceName = s.device,
                badChecksums = badChecksums,
                totalFrames = totalFrames
            )
        }
    }

    /**
     * One running adapter. Several run side by side, each with its own driver instance and thread, and share the
     * channels between them ([share]): two adapters visit every channel twice as often, four four times.
     */
    private class Session(val device: String, val chip: Chip) {
        @Volatile var status = ""
        /** The channels its driver can tune (the number; MHz on 6 GHz), known once the driver asked for its hops. */
        @Volatile var channels: Set<Int> = emptySet()
        @Volatile var stopped = false
        @Volatile var reconnecting = false
        @Volatile var abortDriver: (() -> Unit)? = null
        /** Every channel its driver planned to visit since the last per-channel log line ([takePlanned]). */
        val planned: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        fun stop() { stopped = true; abortDriver?.invoke() }
    }
    private val sessions = java.util.concurrent.CopyOnWriteArrayList<Session>()
    /** The session of the driver thread asking. */
    private val current = ThreadLocal<Session>()
    /** Each device's last thread, so a quick stop and start waits for the old session to let go of the adapter. */
    private val lastThread = HashMap<String, Thread>()
    /** How long a new session waits for the last one on the same adapter to end. */
    private const val PREVIOUS_WAIT_S = 20
    /** What to show while no adapter runs: waiting for access, firmware, an unsupported chip, the last error. */
    @Volatile private var idle = ""

    /** The first running adapter's chip name ("MT7612U"), for the antenna check; null when none is running. */
    val runningChip: String? get() = sessions.firstOrNull()?.chip?.name

    /** How many adapters are running. */
    val running: Int get() = sessions.size

    /** Latest adapter status for the main screen and Settings ("" when none is plugged in); one part per running adapter. */
    val status: String get() = sessions.map { it.status }.filter { it.isNotBlank() }.joinToString(" + ").ifEmpty { idle }

    /**
     * The part of [all] (channel numbers; MHz on 6 GHz) that is this adapter's to visit. Alone: all of it. With others:
     * each channel belongs to one of the adapters that can tune it, in turn, so a 2.4 GHz-only adapter next to a
     * dual-band one leaves all of 5 GHz to the other and shares 2.4 GHz with it. Asked again every hop round, so the
     * split follows adapters being plugged in and out; never empty.
     */
    fun share(all: List<Int>): List<Int> {
        val me = current.get() ?: return all
        me.channels = all.toSet()
        val ours = linkShare?.invoke()?.let { l ->
            if (l.peers.size != sharedWith) { sharedWith = l.peers.size; log("sharing the channels with ${l.peers.size} linked phone${if (l.peers.size == 1) "" else "s"}") }
            linkSplit(all, l.myId, l.peers)
        } ?: all
        val live = sessions.filter { !it.stopped && it.channels.isNotEmpty() }
        val at = live.indexOf(me)
        return if (live.size < 2 || at < 0) ours else split(ours, at, live.map { it.channels })
    }

    /** True when a running adapter tunes 5 GHz too: linked phones give 5 GHz channels only to those that can. */
    val wide: Boolean get() = sessions.any { s -> !s.stopped && s.channels.any { it in 15 until SIX_GHZ } }

    /** This phone's Sentinel id and the linked ones running a USB WiFi adapter (true: it tunes 5 GHz too). */
    class LinkShare(val myId: Long, val peers: Map<Long, Boolean>)
    /** Set by the scan service while Settings › Share WiFi channels with linked phones is on; null or no peers: all channels. */
    @Volatile var linkShare: (() -> LinkShare?)? = null
    @Volatile private var sharedWith = 0

    /**
     * The part of [all] that is phone [me]'s to visit, shared with the linked phones [peers]: each 2.4 / 5 GHz channel
     * belongs to one of the phones that can tune it, by Sentinel id, so every phone works out the same split from its
     * own list. Owner by the channel's number, not its place in a list, as phones' adapters list different channels.
     * 6 GHz isn't shared (few adapters tune it): every phone that can visits it. Never empty.
     */
    internal fun linkSplit(all: List<Int>, me: Long, peers: Map<Long, Boolean>): List<Int> {
        // shortcut: dual-band adapters are taken to tune the same 5 GHz channels; one only some tune (DFS) can fall to a
        // phone that can't, so nobody visits it. Send each adapter's channel list if testers see gaps.
        if (peers.isEmpty()) return all
        val ids = (peers.keys + me).sorted()
        val mine = all.filter { c ->
            if (c >= SIX_GHZ) return@filter true
            val can = ids.filter { it == me || c <= 14 || peers[it] == true }
            can[(if (c <= 14) c else c / 4) % can.size] == me
        }
        return mine.ifEmpty { all }
    }
    /** 6 GHz channels are given in MHz (5955 and up). */
    private const val SIX_GHZ = 5_000

    /** [all] for adapter [me] of the adapters whose tunable channels are [caps]: see [share]. */
    internal fun split(all: List<Int>, me: Int, caps: List<Set<Int>>): List<Int> {
        val order = caps.flatten().distinct().sorted()
        val mine = all.filter { c -> caps.indices.filter { c in caps[it] }.let { can -> can[order.indexOf(c) % can.size] == me } }
        return mine.ifEmpty { all }
    }

    /** Settings > WiFi bands, read as a session starts. */
    @Volatile var band = org.tucsoncommunity.kokoho.util.Prefs.WifiBand.ALL
    /** True when a channel of the 5 / 6 GHz bands ([high]) or of 2.4 GHz is in the chosen band. */
    fun inBand(high: Boolean) = when (band) {
        org.tucsoncommunity.kokoho.util.Prefs.WifiBand.LOW -> !high
        org.tucsoncommunity.kokoho.util.Prefs.WifiBand.HIGH -> high
        else -> true
    }
    /** Primary patrol channels: non-overlapping 2.4 GHz (1, 6, 11) and active non-DFS 5 GHz UNII-1/UNII-3. */
    internal val PATROL_PRIORITY_CHANNELS: Set<Int> = setOf(1, 6, 11, 36, 40, 44, 48, 149, 153, 157, 161, 165)
    internal const val PATROL_PRIORITY_WEIGHT: Int = 4

    /**
     * Weighted patrol hop schedule: weights primary patrol channels (2.4 GHz 1/6/11 and 5 GHz 36/40/44/48/149/153/157/161)
     * 4:1 (>= 80% dwell) over secondary channels while visiting every assigned channel at least once per round.
     * Applied after [share] so multi-adapter channel splitting is preserved intact.
     */
    internal fun <T> weightPatrolChannels(plan: List<T>, channelOf: (T) -> Int): List<T> {
        if (plan.size <= 1) return plan
        val (priority, secondary) = plan.partition { channelOf(it) in PATROL_PRIORITY_CHANNELS }
        if (priority.isEmpty() || secondary.isEmpty()) return plan
        val priorityPerSecondary = maxOf(
            PATROL_PRIORITY_WEIGHT,
            (priority.size + secondary.size - 1) / secondary.size
        )
        val out = ArrayList<T>(secondary.size * (priorityPerSecondary + 1))
        var pIdx = 0
        for (sec in secondary) {
            repeat(priorityPerSecondary) {
                out.add(priority[pIdx++ % priority.size])
            }
            out.add(sec)
        }
        return out
    }

    internal fun weightPatrolChannels(plan: List<Int>): List<Int> = weightPatrolChannels(plan) { it }

    /**
     * Shared catch-all routine patrol schedule for all USB Wi-Fi drivers:
     * keeps strictly non-overlapping US 2.4 GHz (1, 6, 11), active non-DFS 5 GHz UNII-1/UNII-3
     * (36, 40, 44, 48, 149, 153, 157, 161, 165), and 6 GHz when supported by the adapter.
     * Drops overlapping 2.4 GHz channels (2..5, 7..10), non-US channels (12..14), and DFS channels.
     */
    fun hops(all: IntArray): IntArray {
        val policy = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT.wifi
        val patrol = all.filter { policy.isRoutinePatrolChannel(it) }
            .distinct()
            .ifEmpty { HOP_24.toList() }
        return (share(patrol).filter { inBand(it > 14) }.takeIf { it.isNotEmpty() }
            ?: patrol.filter { inBand(it > 14) }.takeIf { it.isNotEmpty() } ?: patrol)
            .let { p -> mostlyLow(p) { it <= 14 } }
            .let { p -> weightPatrolChannels(p) { it } }
            .let { p -> prioritizeDroneBeaconChannels(p, hasActiveUnpositionedDrone()) { it } }
            .toIntArray()
            .also { p -> current.get()?.planned?.addAll(p.asList()) }
    }

    private val wifiSchedulerLock = Any()
    private var wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.SchedulerState()

    fun requestSsidMicroPark(mac: String, channel: Int, nowMs: Long = System.currentTimeMillis()) {
        if (!org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT.wifi.isUsLegalPatrolChannel(channel)) return
        synchronized(wifiSchedulerLock) {
            wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.submitCue(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = wifiSchedulerState,
                cue = org.tucsoncommunity.kokoho.capture.ScanCue.WifiTargetWithoutSsidCue(mac, channel),
                sensorHealth = org.tucsoncommunity.kokoho.capture.SensorContext(usbWifiAttached = true),
                kinematicState = org.tucsoncommunity.kokoho.capture.KinematicContext(),
                nowMs = nowMs
            )
        }
    }

    fun onWifiSsidCaptured(mac: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(wifiSchedulerLock) {
            wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.markWifiSsidCaptured(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = wifiSchedulerState,
                mac = mac,
                nowMs = nowMs
            )
        }
    }

    fun requestDroneRidHold(channel: Int = 6, nowMs: Long = System.currentTimeMillis()) {
        synchronized(wifiSchedulerLock) {
            wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.submitCue(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = wifiSchedulerState,
                cue = org.tucsoncommunity.kokoho.capture.ScanCue.DroneRidFrameCue(channel),
                sensorHealth = org.tucsoncommunity.kokoho.capture.SensorContext(usbWifiAttached = true),
                kinematicState = org.tucsoncommunity.kokoho.capture.KinematicContext(),
                nowMs = nowMs
            )
        }
    }

    fun onDroneRidDecoded(channel: Int = 6, nowMs: Long = System.currentTimeMillis()) {
        synchronized(wifiSchedulerLock) {
            wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.markDroneRidDecoded(
                table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
                state = wifiSchedulerState,
                channel = channel,
                nowMs = nowMs
            )
        }
    }

    /**
     * Returns an active bounded investigative hold (`WifiTargetWithoutSsidCue` or `DroneRidFrameCue`)
     * if one is live for a channel tunable by [capableChannels], or null when normal patrol should advance.
     */
    internal fun activeInvestigativeHold(
        capableChannels: IntArray,
        nowMs: Long = System.currentTimeMillis()
    ): org.tucsoncommunity.kokoho.capture.ScanCommand.WifiTune? = synchronized(wifiSchedulerLock) {
        if (wifiSchedulerState.activeLeases.isEmpty()) return null
        val outcome = org.tucsoncommunity.kokoho.capture.ScanScheduler.advance(
            table = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT,
            state = wifiSchedulerState,
            sensorHealth = org.tucsoncommunity.kokoho.capture.SensorContext(
                usbWifiAttached = true,
                usbWifiCapableChannels = capableChannels.toList()
            ),
            kinematicState = org.tucsoncommunity.kokoho.capture.KinematicContext(),
            nowMs = nowMs
        )
        wifiSchedulerState = outcome.nextState
        val cmd = outcome.command as? org.tucsoncommunity.kokoho.capture.ScanCommand.WifiTune ?: return null
        if (cmd.leaseKey != null && cmd.channel in capableChannels) cmd else null
    }

    /** Primary Wi-Fi beacon / NAN Remote ID & DJI DroneID channels interleaved sparingly until GPS locks. */
    internal val DRONE_BEACON_PRIORITY_CHANNELS = setOf(1, 6, 11, 149)
    private val DRONE_PRIORITY_ORDER = listOf(6, 149, 1, 11)
    internal const val DRONE_ACTIVE_WINDOW_MS = 30_000L
    internal const val DRONE_FRESH_POS_MS = 15_000L
    private const val DRONE_PRIORITY_STRIDE = 6

    private val DRONE_PRIORITY_HEX_PREFIXES = listOf(
        // DJI + DJI Baiwang + DJI DroneID IE OUI
        "60601F", "34D262", "481CB9", "E47A2C", "58B858", "04A85A", "8C5823", "0C9AE6",
        "882985", "4C43F6", "9C5A8A", "EC72F7", "3491F0", "263712",
        // Skydio
        "381D14",
        // Autel Robotics
        "EC5B73", "18D793", "EC5BCDE",
        // Parrot
        "9003B7", "A0143D", "00121C", "00267E", "903AE6",
        // Tactical sUAS & Remote ID modules
        "FA0BBC", "6A5C35", "D88039", "B030C8", "001AF9", "8C1F64B07",
        "14DD48", "E8B470C", "AC86D17", "34B5F32", "EC715E", "04714B1", "546F71"
    )

    private data class DroneBeaconState(val lastSeenMs: Long, val lastPositionedAtMs: Long)
    private val activeDroneBeacons = java.util.concurrent.ConcurrentHashMap<String, DroneBeaconState>()

    fun isDronePriorityOui(mac: String): Boolean {
        val hex = mac.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        if (hex.length < 6) return false
        if (((hex.substring(0, 2).toIntOrNull(16) ?: 0) and 0x02) != 0 && !hex.startsWith("263712") && !hex.startsWith("FA0BBC") && !hex.startsWith("6A5C35")) {
            return false
        }
        return DRONE_PRIORITY_HEX_PREFIXES.any { hex.startsWith(it) }
    }

    fun noteDroneActivity(mac: String, hasPosition: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val hex = mac.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        if (hex.length < 6) return
        activeDroneBeacons.compute(hex) { _, prev ->
            val seen = maxOf(prev?.lastSeenMs ?: 0L, nowMs)
            val posAt = if (hasPosition) maxOf(prev?.lastPositionedAtMs ?: 0L, nowMs) else (prev?.lastPositionedAtMs ?: 0L)
            DroneBeaconState(seen, posAt)
        }
        if (activeDroneBeacons.size > 64) {
            activeDroneBeacons.entries.removeIf { nowMs - it.value.lastSeenMs > DRONE_ACTIVE_WINDOW_MS * 2 }
        }
    }

    fun clearDroneBeaconPriorityForTest() {
        activeDroneBeacons.clear()
    }

    fun hasActiveUnpositionedDrone(nowMs: Long = System.currentTimeMillis()): Boolean {
        activeDroneBeacons.entries.removeIf { nowMs - it.value.lastSeenMs > DRONE_ACTIVE_WINDOW_MS }
        val inFastTable = activeDroneBeacons.values.any { st ->
            nowMs - st.lastSeenMs in 0L..DRONE_ACTIVE_WINDOW_MS &&
                (st.lastPositionedAtMs == 0L || nowMs - st.lastPositionedAtMs > DRONE_FRESH_POS_MS)
        }
        if (inFastTable) return true
        return org.tucsoncommunity.kokoho.service.DeviceRegistry.hasActiveUnpositionedDrone(
            nowMs = nowMs,
            activeWindowMs = DRONE_ACTIVE_WINDOW_MS,
            freshPosMs = DRONE_FRESH_POS_MS
        )
    }

    /**
     * When a tactical drone OUI or Remote ID beacon is active (<= 30 s) without a fresh GPS fix,
     * front-loads and sparingly interleaves primary beacon channels (1, 6, 11, 149) every
     * [DRONE_PRIORITY_STRIDE] hops while still visiting every channel in [plan] once per round.
     */
    internal fun <T> prioritizeDroneBeaconChannels(
        plan: List<T>,
        active: Boolean,
        channelOf: (T) -> Int
    ): List<T> {
        if (!active || plan.size <= 4) return plan
        val priority = plan.filter { channelOf(it) in DRONE_BEACON_PRIORITY_CHANNELS }
            .sortedBy { ch -> DRONE_PRIORITY_ORDER.indexOf(channelOf(ch)).let { if (it >= 0) it else 99 } }
        val others = plan.filter { channelOf(it) !in DRONE_BEACON_PRIORITY_CHANNELS }
        if (priority.isEmpty() || others.isEmpty()) return plan
        val stride = if (others.size <= 8) 3 else DRONE_PRIORITY_STRIDE
        val out = ArrayList<T>(plan.size + (others.size / stride) + 1)
        out.addAll(priority)
        var pIdx = 0
        for (i in others.indices) {
            out.add(others[i])
            if ((i + 1) % stride == 0 && (others.size - 1 - i) >= 2) {
                out.add(priority[pIdx++ % priority.size])
            }
        }
        return out
    }

    /** Settings › Log everything the USB WiFi adapter hears: each device as it comes and goes ([MonitorFrames]). */
    @Volatile var logAll = false
    /** The asking driver thread's chip name, for its log lines. */
    internal val label: String get() = current.get()?.chip?.name ?: "USB WiFi"
    /** A driver that plans its own hops (MT7921AU) tunes [channel]: for the per-channel log, as [hops] does. */
    internal fun visiting(channel: Int) { current.get()?.planned?.add(channel) }
    /** The channels the asking driver planned since the last call ([hops]). */
    internal fun takePlanned(): Set<Int> = current.get()?.planned?.let { p -> p.toSet().also { p.removeAll(it) } }.orEmpty()

    /**
     * Mostly 2.4 GHz: [plan] with its 2.4 GHz hops ([isLow]) woven between the 5 / 6 GHz ones, [LOW_PER_HIGH] to one,
     * so 2.4 GHz gets about three quarters of the time and every 5 / 6 GHz channel is still visited once a round.
     * Every 2.4 GHz channel is visited at least once. Any other band setting: [plan] as it is.
     */
    fun <T> mostlyLow(plan: List<T>, isLow: (T) -> Boolean): List<T> {
        if (band != org.tucsoncommunity.kokoho.util.Prefs.WifiBand.MOSTLY_LOW) return plan
        val (low, high) = plan.partition(isLow)
        if (low.isEmpty() || high.isEmpty()) return plan
        val per = maxOf(LOW_PER_HIGH, (low.size + high.size - 1) / high.size)
        var i = 0
        return high.flatMap { h -> List(per) { low[i++ % low.size] } + h }
    }
    private const val LOW_PER_HIGH = 3

    /**
     * Strictly non-overlapping US 2.4 GHz routine patrol channels (1, 6, 11) sourced from [ScanStrategyTable].
     */
    val HOP_24 = org.tucsoncommunity.kokoho.capture.ScanStrategyTable.DEFAULT.wifi.primary24Channels.toIntArray()

    /** The adapter waiting for its chip firmware (FOSS build, not downloaded yet), for [FirmwarePrompt]; null when none. */
    @Volatile var firmwareNeeded: Chip? = null
        private set

    /** The USB WiFi adapter's own log ([HwLogs.usbWifi]); the USB drivers write to it. */
    fun log(line: String) = org.tucsoncommunity.kokoho.util.HwLogs.usbWifi.log(line)

    /** An error for a log: its type, message and where it happened. */
    fun describe(e: Throwable): String = org.tucsoncommunity.kokoho.util.HwLog.describe(e)

    /** The USB devices plugged in now, for a hardware log's export. No nearby devices' addresses or network names. */
    fun usbDevices(context: Context): String {
        val mgr = context.applicationContext.getSystemService(UsbManager::class.java)
        val devices = runCatching { mgr?.deviceList?.values?.toList() }.getOrNull().orEmpty()
        val sb = StringBuilder("USB devices plugged in now:\n")
        if (devices.isEmpty()) sb.append("  none\n")
        for (d in devices) sb.append(describe(mgr, d))
        return sb.toString()
    }

    private fun describe(mgr: UsbManager?, d: UsbDevice): String {
        val sb = StringBuilder()
        val what = chipOf(d)?.let { "supported (${it.name})" }
            ?: knownOnly(d)?.let { "$it, not supported yet" }
            ?: if (org.tucsoncommunity.kokoho.sdr.RtlSdr.isRtlSdr(d.vendorId, d.productId)) "RTL-SDR (radio activity detector)"
            else if (org.tucsoncommunity.kokoho.sdr.HackRf.isHackRf(d.vendorId, d.productId)) "HackRF (radio activity detector, receive only)"
            else "not a supported WiFi adapter"
        val allowed = runCatching { mgr?.hasPermission(d) }.getOrNull() == true
        // Names are only readable once USB access is allowed.
        val name = listOfNotNull(runCatching { d.manufacturerName }.getOrNull(), runCatching { d.productName }.getOrNull())
            .joinToString(" ").ifBlank { "(name shown once USB access is allowed)" }
        sb.append("  %04x:%04x %s - %s - USB access %s\n".format(d.vendorId, d.productId, name, what,
            if (allowed) "allowed" else "not allowed yet"))
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            val eps = (0 until intf.endpointCount).joinToString(", ") { e ->
                val ep = intf.getEndpoint(e)
                val type = when (ep.type) { 0 -> "control"; 1 -> "iso"; 2 -> "bulk"; else -> "interrupt" }
                val dir = if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) "in" else "out"
                "0x%02x %s %s %d".format(ep.address, type, dir, ep.maxPacketSize)
            }
            sb.append("    interface %d class %02x/%02x: %s\n".format(i, intf.interfaceClass, intf.interfaceSubclass, eps.ifBlank { "no endpoints" }))
        }
        return sb.toString()
    }


    fun chipOf(d: UsbDevice): Chip? = SUPPORTED[d.vendorId to d.productId]

    /** The chip behind a USB ID, for tests and the status line. */
    fun chipOf(vendorId: Int, productId: Int): Chip? = SUPPORTED[vendorId to productId]
    private fun knownOnly(d: UsbDevice): String? = KNOWN[d.vendorId to d.productId]

    @Synchronized
    fun start(context: Context, sightings: (List<MonitorSighting>) -> Unit) {
        val app = context.applicationContext
        appContext = app
        UsbSensorSupervisor.attachContext(app)
        onSightings = sightings
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        // Just plugged in: Android's "Open Kokoho?" prompt comes first; ask ourselves only if it didn't help.
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            if (!org.tucsoncommunity.kokoho.service.ScanForegroundService.isRunning ||
                                org.tucsoncommunity.kokoho.service.ScanForegroundService.isExplicitlyStopped()
                            ) return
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
                            main.postDelayed(graceTask, UsbAttachActivity.ATTACH_GRACE_MS)
                        }
                        ACTION_PERMISSION, UsbAttachActivity.ACTION_READY -> {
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
                            }
                            if (d != null && sessions.any { it.device == d.deviceName }) {
                                UsbSensorSupervisor.onUsbDropped(supervisorSourceId(d.deviceName), "detached", app)
                                stopAdapter(d.deviceName, "USB WiFi adapter unplugged", reason = "detached", unexpectedDrop = true)
                            } else if (firmwareNeeded != null && d != null && chipOf(d) == firmwareNeeded) {
                                firmwareNeeded = null; idle = ""; FirmwarePrompt.cancel(app)
                            } else {
                                reconcileUsbBus(app)
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
                addAction(UsbAttachActivity.ACTION_READY)
            }
            ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
        if (org.tucsoncommunity.kokoho.BuildConfig.DEBUG && cmdReceiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val cmd = intent.getStringExtra("cmd") ?: return
                    log("adb command: $cmd")
                    Rtl8822buMonitor.commands.add(cmd)
                }
            }
            ContextCompat.registerReceiver(app, r, IntentFilter(ACTION_CMD), ContextCompat.RECEIVER_EXPORTED)
            cmdReceiver = r
        }
        connect(app)
    }

    /** Tries the plugged-in adapters again (explicit user retry or after firmware download). */
    @Synchronized
    fun retry(context: Context) {
        val app = context.applicationContext
        appContext = app
        promptedDeviceNames.clear()
        stallReconnectByDevice.clear()
        connect(app, ask = true)
        reconcileUsbBus(app)
    }

    /**
     * Reconciles the physical Android USB bus against active monitor sessions:
     * - Supported adapter present + permission granted + not running -> auto-mounts immediately.
     * - Supported adapter present + missing permission -> reports honest degraded state and prompts at most once per deviceName.
     * - No supported adapter on bus + no active session -> reports standby cleanly.
     */
    @Synchronized
    fun reconcileUsbBus(context: Context) {
        val app = context.applicationContext
        appContext = app
        val mgr = app.getSystemService(UsbManager::class.java)
        val all: List<UsbDevice> = runCatching { mgr?.deviceList?.values?.toList() }.getOrNull().orEmpty()
        val saved = org.tucsoncommunity.kokoho.util.Prefs.usbPick(app, UsbPick.Kind.WIFI.key)
        val wanted = UsbPick.candidates(UsbPick.Kind.WIFI, all).filter { saved == null || UsbPick.id(it) == saved }
        val presentNames = wanted.mapTo(HashSet()) { it.deviceName }
        promptedDeviceNames.removeIf { it !in presentNames }
        stallReconnectByDevice.keys.removeIf { it !in presentNames }

        if (wanted.isEmpty()) {
            val activeCount = sessions.count { !it.stopped }
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiBusObserved(
                attachedCount = 0,
                missingPermissionCount = 0,
                activeCount = activeCount
            )
            return
        }

        var missingPerm = 0
        var shouldAutoMount = false
        var firstPromptDevice: UsbDevice? = null
        for (d in wanted) {
            val isRunning = sessions.any { !it.stopped && it.device == d.deviceName }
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

        if (shouldAutoMount && (onSightings != null || receiver != null)) {
            connect(app, ask = false)
        }

        if (firstPromptDevice != null && mgr != null) {
            promptedDeviceNames.add(firstPromptDevice.deviceName)
            idle = "Attached - USB permission needed"
            log("%04x:%04x (%s) attached on USB bus - requesting USB access once".format(
                firstPromptDevice.vendorId,
                firstPromptDevice.productId,
                chipOf(firstPromptDevice)?.name
            ))
            val pi = PendingIntent.getBroadcast(
                app,
                1,
                Intent(ACTION_PERMISSION).setPackage(app.packageName),
                PendingIntent.FLAG_MUTABLE
            )
            runCatching { mgr.requestPermission(firstPromptDevice, pi) }
        } else if (missingPerm > 0 && sessions.isEmpty()) {
            idle = "Attached - USB permission needed"
        }

        val activeCount = sessions.count { !it.stopped }
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiBusObserved(
            attachedCount = wanted.size,
            missingPermissionCount = missingPerm,
            activeCount = activeCount
        )
    }

    @Synchronized
    fun stop(context: Context) {
        cancelPendingAttachGrace()
        runCatching { main.removeCallbacksAndMessages(null) }
        lastBringUpStartedAtMs = 0L
        promptedDeviceNames.clear()
        stallReconnectByDevice.clear()
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        cmdReceiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        cmdReceiver = null
        for (s in sessions) {
            UsbSensorSupervisor.onUsbStopped(supervisorSourceId(s.device))
        }
        stopAdapter(null, "", reason = "stopped", unexpectedDrop = false)
        onSightings = null
    }

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /**
     * Starts every supported adapter that is plugged in and not running yet: all of them on Auto, only the one picked
     * in Settings otherwise. [ask]: false right after a plug-in, while Android's own prompt may still give access.
     */
    @Synchronized
    private fun connect(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        val all = runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList())
        val saved = org.tucsoncommunity.kokoho.util.Prefs.usbPick(context, UsbPick.Kind.WIFI.key)
        val wanted = UsbPick.candidates(UsbPick.Kind.WIFI, all).filter { saved == null || UsbPick.id(it) == saved }
        if (wanted.isEmpty()) {
            if (sessions.isNotEmpty()) return
            UsbPick.waitingFor(context, UsbPick.Kind.WIFI, all)?.let { idle = "USB WiFi: waiting for $it, picked in Settings"; return }
            val known = all.firstOrNull { knownOnly(it) != null }
            val newStatus = known?.let { "USB WiFi adapter (${knownOnly(it)}) found - this chip isn't supported yet" }.orEmpty()
            if (known != null && newStatus != idle) log("%04x:%04x (%s) plugged in: not supported yet".format(known.vendorId, known.productId, knownOnly(known)))
            idle = newStatus
            return
        }
        var asked = false
        var missingPerm = 0
        for (d in wanted) {
            if (sessions.any { it.device == d.deviceName }) continue
            if (!mgr.hasPermission(d)) {
                missingPerm++
                idle = "Attached - USB permission needed"
                // One prompt per unique deviceName: never spam OS USB permission popups.
                if (ask && !asked && d.deviceName !in promptedDeviceNames) {
                    asked = true
                    promptedDeviceNames.add(d.deviceName)
                    log("%04x:%04x (%s) plugged in - asking for USB access".format(d.vendorId, d.productId, chipOf(d)?.name))
                    val pi = PendingIntent.getBroadcast(context, 1, Intent(ACTION_PERMISSION).setPackage(context.packageName),
                        PendingIntent.FLAG_MUTABLE)
                    runCatching { mgr.requestPermission(d, pi) }
                }
                continue
            }
            promptedDeviceNames.remove(d.deviceName)
            val chip = chipOf(d)!!
            val missing = Firmware.missing(context, chip.driver)
            if (missing.isNotEmpty()) {
                if (firmwareNeeded != chip) {
                    log("${chip.name} needs firmware that isn't downloaded yet: ${missing.joinToString { it.name }}")
                    FirmwarePrompt.notify(context, chip.name)
                }
                firmwareNeeded = chip
                idle = "USB WiFi (${chip.name}) needs its chip firmware: tap the notification, or this line in Settings, to download it"
                continue
            }
            if (firmwareNeeded == chip) firmwareNeeded = null
            launch(context, d, chip)
        }
        if (missingPerm > 0) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiBusObserved(
                attachedCount = wanted.size,
                missingPermissionCount = missingPerm,
                activeCount = sessions.count { !it.stopped }
            )
        }
    }

    private fun launch(context: Context, d: UsbDevice, chip: Chip) {
        lastBringUpStartedAtMs = System.currentTimeMillis()
        val s = Session(d.deviceName, chip)
        s.status = "USB WiFi (${chip.name}) · starting…"
        sessions += s
        UsbSensorSupervisor.onUsbConnected(supervisorSourceId(d.deviceName), context)
        WifiAdapterCalibrator.init(context)
        WifiAdapterCalibrator.setActiveUsbAdapter("%04x:%04x".format(d.vendorId, d.productId))
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiConnected(d.deviceName, chip.name)
        log("Starting ${chip.name} (${"%04x:%04x".format(d.vendorId, d.productId)}) - Kokoho ${org.tucsoncommunity.kokoho.BuildConfig.VERSION_NAME}, " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}" +
            if (sessions.size > 1) " - adapter ${sessions.size} of ${sessions.size}, sharing the channels" else "")
        val previous = lastThread[d.deviceName]
        lastThread[d.deviceName] = Thread({
            current.set(s)
            var last = ""
            runCatching {
                // A quick stop and start: the last session switches the adapter off as it ends; let it finish first.
                // An adapter that just dropped off USB (the car's power going) ends slowly: its transfers time out one by one
                // (4 s seen). Giving up after 3 s left it off for the rest of the scan, with nothing in the log.
                var waited = 0
                while (previous?.isAlive == true && !s.stopped && waited < PREVIOUS_WAIT_S) { previous?.join(1_000); waited++ }
                if (previous?.isAlive == true) {
                    if (!s.stopped) log("${chip.name}: not started - the last session is still stopping after $waited s (unplug and replug the adapter)")
                    last = "USB WiFi (${chip.name}): the last session is still stopping - unplug and replug the adapter"; return@runCatching
                }
                if (waited > 3) log("${chip.name}: the last session took $waited s to stop")
                band = org.tucsoncommunity.kokoho.util.Prefs.wifiBand(context)
                logAll = org.tucsoncommunity.kokoho.util.Prefs.usbWifiLogAll(context)
                UsbCtl.reset()
                val onStatus: (String) -> Unit = { text -> s.status = text; last = text }
                val onFrames: (List<MonitorSighting>) -> Unit = { list -> onSightings?.invoke(list) }
                /** Runs one driver instance, stoppable through the session. */
                fun go(abort: () -> Unit, run: () -> Unit) { s.abortDriver = abort; if (!s.stopped) run() }
                when (chip.driver) {
                    Driver.RTL88XXAU -> {
                        Rtl8821auMonitor.scan5g = org.tucsoncommunity.kokoho.util.Prefs.rtl8821au5g(context)
                        Rtl8821auMonitor.lightEnabled = org.tucsoncommunity.kokoho.util.Prefs.usbAdapterLight(context)
                        Rtl8821auMonitor().let { m -> go(m::abort) { m.run(context, d, onStatus, onFrames) } }
                    }
                    Driver.RTL8812AU -> Rtl8812auMonitor().let { m -> go(m::abort) { m.run(context, d, onStatus, onFrames) } }
                    Driver.RTL88X2BU -> Rtl8822buMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.RTL8187 -> Rtl8187Monitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.RT3070 -> Rt3070Monitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.RTL8814AU -> Rtl8814auMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.MT7612U -> Mt7612uMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.MT7610U -> Mt7612uMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames, x0 = true) } }
                    Driver.MT7921U -> Mt7921uMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.AR9271 -> Ar9271Monitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } }
                }
            }.onFailure {
                log("Driver stopped: ${describe(it)}"); last = "USB WiFi adapter error: ${it.message}"
                // The firmware file vanished or failed to load after the check above: offer the download again.
                if (Firmware.missing(context, chip.driver).isNotEmpty()) { firmwareNeeded = chip; FirmwarePrompt.notify(context, chip.name) }
            }
            synchronized(this) {
                // Never leave the last "live" line behind when the adapter stopped answering on its own.
                if (UsbCtl.gone && !s.stopped) {
                    log("${chip.name}: the adapter stopped answering (${UsbCtl.run} register accesses failed in a row)")
                    last = "USB WiFi (${chip.name}): the adapter stopped answering - unplug it and plug it back in"
                }
                if (!s.stopped) {
                    UsbSensorSupervisor.onUsbDropped(supervisorSourceId(s.device), "driver_ended", context)
                }
                sessions -= s
                if (s.reconnecting) return@synchronized
                // It ended on its own (an error, a failed start): its last word stays up while nothing else runs.
                if (sessions.isEmpty()) {
                    if (!s.stopped) idle = last
                    notifyUsbWifiDisconnected(s.device, reason = if (s.stopped) "stopped" else "driver_ended", unexpectedDrop = !s.stopped)
                } else {
                    org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiDisconnected(
                        context = appContext,
                        deviceName = s.device,
                        reason = if (s.stopped) "stopped" else "driver_ended",
                        unexpectedDrop = !s.stopped
                    )
                }
                if (!s.stopped && sessions.isNotEmpty()) log("${chip.name} stopped; ${sessions.size} adapter${if (sessions.size == 1) "" else "s"} still running, taking over its channels")
            }
        }, "usb-wifi-${sessions.size}").also { it.start() }
    }

    private fun notifyUsbWifiDisconnected(
        deviceName: String = "usb-wifi",
        reason: String = "disconnected",
        unexpectedDrop: Boolean = true
    ) {
        val now = System.currentTimeMillis()
        activeDroneBeacons.clear()
        synchronized(wifiSchedulerLock) {
            wifiSchedulerState = org.tucsoncommunity.kokoho.capture.ScanScheduler.SchedulerState()
        }
        org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiDisconnected(
            context = appContext,
            deviceName = deviceName,
            reason = reason,
            unexpectedDrop = unexpectedDrop,
            nowMs = now
        )
    }

    /** Stops the adapter [device], or all of them (null); [newStatus] shows once none is left. */
    @Synchronized
    private fun stopAdapter(
        device: String?,
        newStatus: String,
        reason: String = "stopped",
        unexpectedDrop: Boolean = false
    ) {
        val targets = sessions.filter { device == null || it.device == device }
        for (s in targets) { s.stop(); sessions -= s }
        if (sessions.isEmpty()) {
            idle = newStatus
            notifyUsbWifiDisconnected(
                deviceName = device ?: targets.firstOrNull()?.device ?: "usb-wifi",
                reason = reason,
                unexpectedDrop = unexpectedDrop
            )
        } else if (device != null) {
            org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor.onUsbWifiDisconnected(
                context = appContext,
                deviceName = device,
                reason = reason,
                unexpectedDrop = unexpectedDrop
            )
        }
    }
}
