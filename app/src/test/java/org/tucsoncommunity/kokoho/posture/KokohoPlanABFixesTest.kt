package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.location.Location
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
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.capture.SdrSliceExecutor
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.sdr.AdsbGain
import org.tucsoncommunity.kokoho.sdr.AdsbTracker
import org.tucsoncommunity.kokoho.sdr.ModeS
import org.tucsoncommunity.kokoho.sdr.SdrDevice
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.ui.KokohoReportCatalog
import kotlin.math.floor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoPlanABFixesTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        DeviceRegistry.clear()
        DeviceRegistry.startSession(1_796_400_000_000L)
    }

    @After
    fun tearDown() {
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
    }

    @Test
    fun campusPoliceAndUapdPreserveDistinctFilterSeparateFromCityPolice() {
        // Canonical normalization preserves CAMPUS_POLICE distinctly from CITY_POLICE
        assertEquals(KokohoAgency.CAMPUS_POLICE, KokohoAgency.fromCode("CAMPUS_POLICE"))
        assertEquals(KokohoAgency.CAMPUS_POLICE, KokohoAgency.fromCode("UAPD"))
        assertEquals(KokohoAgency.CAMPUS_POLICE, KokohoAgency.fromCode("UA PD"))
        assertEquals(KokohoAgency.CAMPUS_POLICE, KokohoAgency.fromCode("University of Arizona Police"))
        assertEquals(KokohoAgency.CAMPUS_POLICE, KokohoAgency.fromCode("LOCAL_CAMPUS_TRANSIT"))
        assertEquals(KokohoAgency.CITY_POLICE, KokohoAgency.fromCode("CITY_POLICE"))
        assertEquals(KokohoAgency.CITY_POLICE, KokohoAgency.fromCode("TPD"))
        assertEquals("CAMPUS_POLICE", KokohoDatabaseV2.normalizeAgencyCodeV2("UAPD"))
        assertEquals("CITY_POLICE", KokohoDatabaseV2.normalizeAgencyCodeV2("TPD"))

        // ORG_UNIT_TREE wires Local -> Campus & Transit Police strictly to CAMPUS_POLICE
        val localNode = KokohoSignatures.ORG_UNIT_TREE.first { it.id == "LOCAL" }
        val cityNode = localNode.children.first { it.id == "CITY_POLICE" }
        val campusNode = localNode.children.first { it.id == "LOCAL_CAMPUS_TRANSIT" }
        assertEquals(setOf(KokohoAgency.CITY_POLICE), cityNode.agencies)
        assertEquals(setOf(KokohoAgency.CAMPUS_POLICE), campusNode.agencies)
        assertTrue(KokohoAgency.CAMPUS_POLICE in localNode.allAgencies())
        assertTrue(KokohoAgency.CITY_POLICE in localNode.allAgencies())

        // Tapping ONLY Campus filter isolates UAPD / Campus Police (including legacy CITY_POLICE UAPD labels)
        val campusOnly = setOf(KokohoAgency.CAMPUS_POLICE)
        assertTrue(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CAMPUS_POLICE, "UAPD Patrol Vehicle", campusOnly))
        assertTrue(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CAMPUS_POLICE, "Campus Police", campusOnly))
        assertTrue(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CITY_POLICE, "UAPD Cruiser 14", campusOnly))
        assertFalse(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CITY_POLICE, "TPD Patrol Vehicle", campusOnly))
        assertFalse(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CITY_POLICE, "Municipal Police", campusOnly))

        // Tapping ONLY Municipal Police excludes UAPD / Campus Police cleanly
        val cityOnly = setOf(KokohoAgency.CITY_POLICE)
        assertTrue(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CITY_POLICE, "TPD Patrol Vehicle", cityOnly))
        assertFalse(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CAMPUS_POLICE, "UAPD Patrol Vehicle", cityOnly))
        assertFalse(KokohoSignatures.isEntityAllowedByAgencies(KokohoAgency.CITY_POLICE, "UAPD Cruiser 14", cityOnly))

        // Accurate labels and SSID/report catalog classification
        assertEquals("Campus Police", KokohoSignatures.tacticalAgencyShortLabel(KokohoAgency.CAMPUS_POLICE))
        assertEquals(
            "UAPD",
            KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.CAMPUS_POLICE, "UAPD_UNIT_7", 32.2319, -110.9501)
        )
        assertEquals(
            "Campus Police",
            KokohoSignatures.resolveRegionalAgencyShortLabel(KokohoAgency.CAMPUS_POLICE, "Patrol Router", 32.2319, -110.9501)
        )
        val ssidMatch = KokohoSignatures.matchOuiOrSsid("AA:11:22:33:44:55", "UAPD_PATROL_12", null)
        assertNotNull(ssidMatch)
        assertEquals(KokohoAgency.CAMPUS_POLICE, ssidMatch!!.first)

        assertEquals("CAMPUS_POLICE", KokohoReportCatalog.resolveAgencyCode(listOf("Local LE", "UAPD")))
        assertEquals(listOf("Local LE", "UAPD"), KokohoReportCatalog.pillsForAgencyCode("CAMPUS_POLICE"))
        assertEquals("CITY_POLICE", KokohoReportCatalog.resolveAgencyCode(listOf("Local LE", "TPD")))
    }

    @Test
    fun randomAndLocallyAdministeredBleMacsAreBlockedWhilePublicOuiMotorolaRadiosIngest() {
        // Parity with Hub reconsider_v3.rs::is_random_ble_mac: (firstOctet & 0xC0) == 0xC0 || (firstOctet & 0x02) != 0
        assertTrue(KokohoSignatures.isRandomStaticBleMac("02:E2:8C:11:22:33"))
        assertTrue(KokohoSignatures.isRandomStaticBleMac("42:11:22:33:44:55"))
        assertTrue(KokohoSignatures.isRandomStaticBleMac("6E:AA:BB:CC:DD:EE"))
        assertTrue(KokohoSignatures.isRandomStaticBleMac("D4:11:22:33:44:55"))
        assertTrue(KokohoSignatures.isRandomStaticBleMac("FC:81:DF:4F:D7:CF"))

        // Real public-OUI Motorola / L3Harris / Tait addresses (bit 1 = 0, not 0xC0)
        assertFalse(KokohoSignatures.isRandomStaticBleMac("B8:E2:8C:45:8F:2A"))
        assertFalse(KokohoSignatures.isRandomStaticBleMac("10:74:6F:E6:42:40"))
        assertFalse(KokohoSignatures.isRandomStaticBleMac("00:0A:95:11:22:33"))
        assertFalse(KokohoSignatures.isRandomStaticBleMac("00:1F:92:11:22:33"))
        assertFalse(KokohoSignatures.isRandomStaticBleMac("4C:CC:34:01:02:03"))

        val nowMs = 1_796_400_100_000L
        val locallyAdminRadio = Advert(
            mac = "02:E2:8C:11:22:33",
            source = Advert.Source.BLE,
            rssi = -68,
            name = "APX8000",
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            manufacturerData = mapOf(0x04EC to byteArrayOf(0x01, 0x02, 0x03)),
            timestamp = nowMs
        )
        val publicOuiRadio = Advert(
            mac = "B8:E2:8C:45:8F:2A",
            source = Advert.Source.BLE,
            rssi = -71,
            name = "APX6000",
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            manufacturerData = mapOf(0x04EC to byteArrayOf(0x01, 0x02, 0x03)),
            timestamp = nowMs
        )

        assertNull(
            "Locally-administered BLE MAC 02:E2:8C:11:22:33 must NOT classify as MOTOROLA_RADIO",
            KokohoSignatures.classifyBleTacticalPayload(locallyAdminRadio)
        )
        assertEquals(
            KokohoSignatures.BleTacticalKind.MOTOROLA_RADIO,
            KokohoSignatures.classifyBleTacticalPayload(publicOuiRadio)
        )

        val geo = DeviceRegistry.GeoSample(nowMs, 32.2319, -110.9501)
        DeviceRegistry.report(
            locallyAdminRadio,
            emptyList(),
            DeviceIntel.Identity("Motorola Solutions radio", emptyList()),
            "Motorola Solutions",
            null,
            geo,
            nowMs,
            here = geo
        )
        DeviceRegistry.report(
            publicOuiRadio,
            emptyList(),
            DeviceIntel.Identity("Motorola Solutions radio", emptyList()),
            "Motorola Solutions",
            null,
            geo,
            nowMs,
            here = geo
        )

        val snaps = DeviceRegistry.snapshot(nowMs)
        val byGroup = snaps.groupBy { KokohoSignatures.routerRadioGroupKey(KokohoSignatures.normalizeMac(it.mac)) }
        val byNormMac = snaps.associateBy { KokohoSignatures.normalizeMac(it.mac) }
        val obsBatch = ArrayList<KokohoGraphBridge.Observation>()
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = nowMs,
            userLoc = Location("gps").apply { latitude = 32.2319; longitude = -110.9501; time = nowMs },
            observerSpeedMps = 4.0,
            localDevices = snaps,
            snapshotsByGroup = byGroup,
            snapshotsByNormMac = byNormMac,
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.CITY_POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = obsBatch
        )

        assertNull(
            "Locally-administered BLE MAC 02:E2:8C:11:22:33 must NEVER ingest as hw:kit:radio or fallback kit",
            obsBatch.firstOrNull { it.emitterKey.contains("02:E2:8C:11:22:33", ignoreCase = true) }
        )
        val validObs = obsBatch.firstOrNull { it.emitterKey.contains("B8:E2:8C:45:8F:2A", ignoreCase = true) }
        assertNotNull("Genuine Motorola public OUI B8:E2:8C:45:8F:2A must ingest cleanly", validObs)
        assertEquals(KokohoGraphBridge.EmitterKind.PORTABLE_RADIO, validObs!!.emitterKind)
    }

    @Test
    fun adsbSliceExtendsUpTo4500MsWhenHalfCprIsPendingAndReturnsAtBaseDurationOtherwise() {
        val refLat = 32.2226
        val refLon = -110.9747
        val sliceStart = 1_000_000L
        val baseDwell = 2_200L
        val baseDeadline = sliceStart + baseDwell

        // 1. Pure deadline helper: no half-CPR pending -> stays at base 2,200 ms deadline
        val emptyTracker = AdsbTracker()
        val (noExtDeadline, noExtFlag) = SdrSliceExecutor.computeAdsbSliceDeadlineMs(
            sliceStartMs = sliceStart,
            baseDwellMs = baseDwell,
            nowMs = baseDeadline,
            currentDeadlineMs = baseDeadline,
            alreadyExtended = false,
            tracker = emptyTracker
        )
        assertEquals(baseDeadline, noExtDeadline)
        assertFalse(noExtFlag)

        // 2. Fresh single Even CPR frame during this slice -> extends by ADSB_CPR_HOLD_EXTEND_MS (up to 4,500 ms total)
        val chopperIcao = 0xA12345
        val evenFrame = buildDf17PositionFrame(chopperIcao, 32.2400, -110.9600, 1_800, odd = false)
        val oddFrame = buildDf17PositionFrame(chopperIcao, 32.2400, -110.9600, 1_800, odd = true)
        val halfTracker = AdsbTracker()
        halfTracker.add(evenFrame, sliceStart + 1_100L, refLat, refLon)
        assertTrue(halfTracker.hasPendingHalfCprFrame(now = baseDeadline, sinceMs = sliceStart))

        val (extDeadline, extFlag) = SdrSliceExecutor.computeAdsbSliceDeadlineMs(
            sliceStartMs = sliceStart,
            baseDwellMs = baseDwell,
            nowMs = baseDeadline,
            currentDeadlineMs = baseDeadline,
            alreadyExtended = false,
            tracker = halfTracker
        )
        assertTrue(extFlag)
        assertEquals(baseDeadline + SdrRadio.ADSB_CPR_HOLD_EXTEND_MS, extDeadline)
        assertTrue(extDeadline - sliceStart <= SdrSliceExecutor.ADSB_SLICE_MAX_DWELL_MS)

        // 3. Offline 3,000 ms base dwell + 1,800 ms hold caps strictly at 4,500 ms total
        val offlineBase = 3_000L
        val offlineDeadline = sliceStart + offlineBase
        val (cappedDeadline, cappedFlag) = SdrSliceExecutor.computeAdsbSliceDeadlineMs(
            sliceStartMs = sliceStart,
            baseDwellMs = offlineBase,
            nowMs = offlineDeadline,
            currentDeadlineMs = offlineDeadline,
            alreadyExtended = false,
            tracker = halfTracker
        )
        assertTrue(cappedFlag)
        assertEquals(sliceStart + 4_500L, cappedDeadline)

        // 4. Complementary Odd frame completes CPR lock -> pending half-CPR clears immediately
        halfTracker.add(oddFrame, baseDeadline + 500L, refLat, refLon)
        assertFalse(halfTracker.hasPendingHalfCprFrame(now = baseDeadline + 550L, sinceMs = sliceStart))
        assertEquals(1, halfTracker.located(baseDeadline + 550L).size)

        // 5. End-to-end runAdsbSlice with deterministic virtual clock:
        //    (a) no pending half-CPR returns at base 2,200 ms (after 1 settle discard read)
        var clockA = 2_000_000L
        var sliceStartA = -1L
        val fakeSdrA = FakeSdrDevice(onRead = { clockA += 200L })
        SdrSliceExecutor.runAdsbSlice(
            sdr = fakeSdrA,
            deviceName = "test-sdr",
            deviceLabel = "Test SDR",
            dwellMs = 2_200L,
            tracker = AdsbTracker(),
            gain = AdsbGain(),
            sweepSampleRate = 2_048_000,
            sweepGainTenths = 297,
            streamXferBytes = 16_384,
            shouldContinue = { true },
            isDeviceGone = { false },
            location = { refLat to refLon },
            onAircraft = null,
            clock = {
                if (sliceStartA < 0L) sliceStartA = clockA
                clockA
            }
        )
        assertEquals(2_200L, clockA - sliceStartA)

        //    (b) pending half-CPR extends dwell past 2,200 ms by ADSB_CPR_HOLD_EXTEND_MS (4,000 ms total)
        var clockB = 3_000_000L
        var sliceStartB = -1L
        val trackerB = AdsbTracker()
        var injectedHalfB = false
        val fakeSdrB = FakeSdrDevice(onRead = {
            clockB += 200L
            if (!injectedHalfB && sliceStartB > 0L && clockB >= sliceStartB + 1_000L) {
                injectedHalfB = true
                trackerB.add(evenFrame, clockB, refLat, refLon)
            }
        })
        SdrSliceExecutor.runAdsbSlice(
            sdr = fakeSdrB,
            deviceName = "test-sdr",
            deviceLabel = "Test SDR",
            dwellMs = 2_200L,
            tracker = trackerB,
            gain = AdsbGain(),
            sweepSampleRate = 2_048_000,
            sweepGainTenths = 297,
            streamXferBytes = 16_384,
            shouldContinue = { true },
            isDeviceGone = { false },
            location = { refLat to refLon },
            onAircraft = null,
            clock = {
                if (sliceStartB < 0L) sliceStartB = clockB
                clockB
            }
        )
        assertEquals(2_200L + SdrRadio.ADSB_CPR_HOLD_EXTEND_MS, clockB - sliceStartB)

        //    (c) pending half-CPR whose complementary Odd frame arrives 600 ms into extension locks and exits early
        var clockC = 4_000_000L
        var sliceStartC = -1L
        val trackerC = AdsbTracker()
        var injectedEvenC = false
        var injectedOddC = false
        var locatedCountC = 0
        val fakeSdrC = FakeSdrDevice(onRead = {
            clockC += 200L
            if (!injectedEvenC && sliceStartC > 0L && clockC >= sliceStartC + 1_000L) {
                injectedEvenC = true
                trackerC.add(evenFrame, clockC, refLat, refLon)
            } else if (injectedEvenC && !injectedOddC && clockC >= sliceStartC + 2_800L) {
                injectedOddC = true
                trackerC.add(oddFrame, clockC, refLat, refLon)
            }
        })
        SdrSliceExecutor.runAdsbSlice(
            sdr = fakeSdrC,
            deviceName = "test-sdr",
            deviceLabel = "Test SDR",
            dwellMs = 2_200L,
            tracker = trackerC,
            gain = AdsbGain(),
            sweepSampleRate = 2_048_000,
            sweepGainTenths = 297,
            streamXferBytes = 16_384,
            shouldContinue = { true },
            isDeviceGone = { false },
            location = { refLat to refLon },
            onAircraft = { located, _ -> locatedCountC = located.size },
            clock = {
                if (sliceStartC < 0L) sliceStartC = clockC
                clockC
            }
        )
        assertEquals(1, locatedCountC)
        assertEquals(2_800L, clockC - sliceStartC)
    }

    private class FakeSdrDevice(
        private val onRead: () -> Unit
    ) : SdrDevice {
        override val label: String = "Fake SDR"
        override val settleReads: Int = 0
        override val sampleRate: Int = 2_048_000
        override val lost: Boolean = false
        override val tunerWriteFails: Int = 0
        override val ctlErrors: Int = 0

        override fun open(): Boolean = true
        override fun setSampleRate(rate: Int) = Unit
        override fun setGain(tenthsDb: Int) = Unit
        override fun tune(hz: Long): Boolean = true
        override fun resetBuffer() = Unit
        override fun read(buf: ByteArray, len: Int): Int {
            onRead()
            buf.fill(127.toByte(), 0, len)
            return len
        }
        override fun close() = Unit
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
