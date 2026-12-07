package org.tucsoncommunity.kokoho.posture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.sdr.P25Tsbk
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.sdr.Tpms
import org.tucsoncommunity.kokoho.sdr.TpmsLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoHonestAttributionAndLedgerTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        RadioLog.clear()
        TpmsLog.clear()
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
    }

    @After
    fun tearDown() {
        ScanForegroundService.setLastFixForTest(null)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        RadioLog.clear()
        TpmsLog.clear()
    }

    private fun gpsAt(lat: Double, lon: Double, timeMs: Long, speedMps: Float = 0f): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            time = timeMs
            speed = speedMps
            accuracy = 4.0f
        }

    @Test
    fun task1ExactAttributionZeroImperativeDhsInteropAndBareOuiSuspicious() {
        // 1. All 22 bare 24-bit vendor OUIs resolve to SUSPICIOUS (confidence 58), never DHS_CBP or DHS_HSI
        val bareVendorOuis = listOf(
            "D4:13:F8", "10:56:CA", "00:11:6E", "6C:A3:D3", "00:1A:DD", "A8:C0:EA",
            "00:30:44", "00:E0:1C", "00:14:3E", "00:A0:D5", "28:A3:31", "50:13:9D",
            "64:CE:6E", "84:DB:2F", "CC:93:4A", "00:16:C0", "00:15:FF", "18:EE:86",
            "28:80:A2", "78:0C:71", "E0:86:14", "00:40:9D"
        )
        for (pfx in bareVendorOuis) {
            val sampleMac = "$pfx:AA:BB:CC"
            val ouiHit = KokohoSignatures.matchOui(sampleMac, null)
            assertNotNull("Expected $sampleMac in fleetOuis", ouiHit)
            assertEquals("Bare 24-bit OUI $pfx must resolve to SUSPICIOUS", KokohoAgency.SUSPICIOUS, ouiHit!!.agencyEnum)
            val expectedConf = if (pfx == "CC:93:4A") 52 else 58
            assertEquals("Bare 24-bit OUI $pfx confidence must be $expectedConf", expectedConf, ouiHit.confidence)
        }

        // 2. Wishful 7400 N Oracle static/seed sub-blocks removed from fleetOuis & ATTESTED_AGENCY_SUBBLOCKS
        for (removedSeed in listOf("D4:13:F8:52:4B:10", "D4:13:F8:86:A2:20", "00:30:44:7B:F7:30")) {
            assertFalse(
                "7400 N Oracle static seed $removedSeed must not be in ATTESTED_AGENCY_SUBBLOCKS",
                KokohoSignatures.isAttestedAgencySubblock(removedSeed)
            )
            assertEquals(
                "Removed static seed $removedSeed must fall back to bare SUSPICIOUS",
                KokohoAgency.SUSPICIOUS,
                KokohoSignatures.matchOui(removedSeed, null)?.agencyEnum
            )
        }

        // 3. Verified sub-blocks preserved (PCSD 00:30:44:74:*, Fire 00:30:44:22:8*, TPD 9C:05:D6:37:6D:*, Skydio 38:1D:14:*)
        assertTrue(KokohoSignatures.isAttestedAgencySubblock("00:30:44:74:AB:83"))
        assertEquals(KokohoAgency.SHERIFF, KokohoSignatures.matchOui("00:30:44:74:AB:83")?.agencyEnum)
        assertTrue(KokohoSignatures.matchOui("00:30:44:74:AB:83")!!.label.contains("PCSD"))
        assertEquals(KokohoAgency.FIRE, KokohoSignatures.matchOui("00:30:44:22:81:00")?.agencyEnum)
        assertEquals(KokohoAgency.POLICE, KokohoSignatures.matchOui("9C:05:D6:37:6D:01")?.agencyEnum)
        assertEquals(KokohoAgency.DRONE, KokohoSignatures.matchOui("38:1D:14:01:02:03")?.agencyEnum)

        // 4. matchCloseRangeFederalBand requires explicit P25 NAC 68F and snrDb >= 36
        val allEnabled = KokohoAgency.entries.toSet()
        assertNull(
            "Unlisted NTIA VHF without NAC 68F must NOT synthesize DHS_INTEROP",
            KokohoSignatures.matchCloseRangeFederalBand(171_350_000L, 48, enabledAgencies = allEnabled)
        )
        assertNull(
            "Unlisted NTIA VHF with non-68F NAC must NOT synthesize DHS_INTEROP",
            KokohoSignatures.matchCloseRangeFederalBand(171_350_000L, 48, enabledAgencies = allEnabled, nacHex = "169")
        )
        assertNull(
            "Unlisted NTIA VHF with NAC 68F below 36 dB must return null",
            KokohoSignatures.matchCloseRangeFederalBand(171_350_000L, 32, enabledAgencies = allEnabled, nacHex = "68F")
        )
        val nifog68f = KokohoSignatures.matchCloseRangeFederalBand(171_350_000L, 40, enabledAgencies = allEnabled, nacHex = "68F")
        assertNotNull(nifog68f)
        assertEquals(KokohoAgency.DHS_INTEROP, nifog68f!!.agencyEnum)
        assertEquals(
            "Unlisted VHF without NAC 68F must fall through to TIER_B investigative RF",
            KokohoSignatures.WatchlistTier.TIER_B,
            KokohoSignatures.classifySignalTier(ctx, "rf:chan:171350000:ANY", freqHz = 171_350_000L, snrDb = 44)
        )

        // 5. matchPublicSafetyMobileUplink never falls back to DHS_INTEROP; importChannelText defaults to SUSPICIOUS; PriorityVault defaults to FEDERAL
        val uplinkDhsOnly = KokohoSignatures.matchPublicSafetyMobileUplink(
            808_250_000L,
            38,
            enabledAgencies = setOf(KokohoAgency.DHS_INTEROP, KokohoAgency.DHS_ICE)
        )
        assertNotEquals(KokohoAgency.DHS_INTEROP, uplinkDhsOnly?.agencyEnum)

        KokohoSignatures.importChannelText(ctx, "166.1125,M,MYSTERY-CH,Unidentified Simplex,P25", "TestImport")
        assertEquals(KokohoAgency.SUSPICIOUS, KokohoSignatures.matchFrequency(166_112_500L)?.agencyEnum)

        assertEquals("FEDERAL", PriorityVault.SyncedLocationDto().agencyCode)
        assertEquals("FEDERAL", PriorityVault.SyncedPersonDto().agencyCode)

        // 6. inferCapabilitiesFromEvidence never stamps Bodycam onto ADS-B aircraft
        val airCaps = KokohoSignatures.inferCapabilitiesFromEvidence(
            facets = listOf("adsb:icao:A12345", "OUI:AIR"),
            details = listOf("ADSB_AIR · TASER AXON 00:25:DF")
        )
        assertFalse("ADS-B aircraft must never receive Bodycam capability", "Bodycam" in airCaps)

        // 7. WIFI_PASSIVE_INFRA, WIFI_BLE_TIER_B, and TPMS_CANDIDATE use UNKNOWN (zero DHS_INTEROP),
        //    and solo investigative RF_TIER_B (rf:inv:*) is kept local-only and never uploaded to Hub.
        val now = 1_796_000_000_000L
        ScanForegroundService.setLastFixForTest(gpsAt(32.2226, -110.9747, now))
        val geo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        // Long-uptime (>48h) router -> WIFI_PASSIVE_INFRA
        DeviceRegistry.report(
            Advert("00:30:44:AA:11:20", Advert.Source.WIFI, -64, "GuestPortal",
                wifi = Advert.WifiInfo(2412, "[ESS]", null, emptyList(), client = false, upSince = now - 72L * 3_600_000L),
                timestamp = now),
            emptyList(), idWifi, "Cradlepoint", null, geo, now, here = geo
        )
        // Tier-B investigative MAC -> WIFI_BLE_TIER_B
        DeviceRegistry.report(
            Advert("E4:3E:D7:11:22:33", Advert.Source.WIFI, -63, "Backhaul-1", timestamp = now),
            emptyList(), idWifi, "Digi", null, geo, now, here = geo
        )
        // Investigative UHF mil-air range -> local-only (must NOT leak RF_TIER_B into Hub rawObs)
        val uhfAirBand = RadioWatch.Band("UHF-AIR", 225_000_000L, 399_900_000L, RadioWatch.Kind.SHARED)
        RadioLog.observe(RadioWatch.Event(243_500_000L, 24, uhfAirBand, 75), null, 3, now, 32.2226, -110.9747)
        // Active ground emitter + non-own TPMS -> TPMS_CANDIDATE
        DeviceRegistry.report(
            Advert("00:30:44:74:AB:83", Advert.Source.WIFI, -60, "PCSD-Vehicle", timestamp = now),
            emptyList(), idWifi, "Cradlepoint", null, geo, now, here = geo
        )
        TpmsLog.observe(Tpms.Reading("Schrader", "CAFE9999", 240.0, 27.0), 22.0, now, 32.2226, -110.9747)

        KokohoPostureEngine.evaluate(ctx, now)
        val rawObs = KokohoPostureEngine.latestRawObservationsForTest()
        val passiveAndTierBModalities = rawObs.map { it.modality }.toSet()
        for (expectedMod in listOf("WIFI_PASSIVE_INFRA", "WIFI_BLE_TIER_B", "TPMS_CANDIDATE")) {
            assertTrue("Expected $expectedMod in rawObs ($passiveAndTierBModalities)", expectedMod in passiveAndTierBModalities)
        }
        assertFalse(
            "Solo investigative RF_TIER_B (rf:inv:*) must not be queued for Hub upload ($passiveAndTierBModalities)",
            "RF_TIER_B" in passiveAndTierBModalities || rawObs.any { it.facetKey.startsWith("rf:inv:") }
        )
        val passiveAndTierB = rawObs.filter {
            it.modality in setOf("WIFI_PASSIVE_INFRA", "WIFI_BLE_TIER_B", "TPMS_CANDIDATE")
        }
        for (obs in passiveAndTierB) {
            assertEquals("Modality ${obs.modality} must carry UNKNOWN agency (never DHS_INTEROP)", KokohoAgency.UNKNOWN, obs.agency)
        }

        // Uncataloged federal LRRP fix resolves to FEDERAL (never DHS_CBP / DHS_FPS / DHS_INTEROP)
        KokohoPostureEngine.ingestP25RadioGps(
            context = ctx,
            pos = P25Tsbk.Position(radio = 778899, outbound = false, lat = 32.2230, lon = -110.9740, radiusM = 15.0, altitudeM = null),
            hz = 171_550_000L,
            nac = null,
            nowMs = now + 1_000L
        )
        val lrrpSnap = KokohoPostureEngine.evaluate(ctx, now + 1_000L)
        val lrrpThreat = lrrpSnap.mapThreats.firstOrNull { it.hardwareIdentifier?.contains("778899") == true }
        assertNotNull(lrrpThreat)
        assertEquals(KokohoAgency.FEDERAL, lrrpThreat!!.agency)
    }

    @Test
    fun task2FakeP25NacPreventionAndRule2RepeaterSingleHitGate() {
        val now = 1_796_100_000_000L
        val lat = 32.2226
        val lon = -110.9747
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, now))
        val vhfBand = RadioWatch.Band("VHF", 162_000_000L, 174_000_000L, RadioWatch.Kind.SHARED)

        // 1. 170.7250 MHz (ICE-ERO-OPS, catalog nac = "169") with p25 = false & p25Nac = null -> :ANY, rfP25Verified = false, NEVER surfaces solo!
        RadioLog.observe(RadioWatch.Event(170_725_000L, 38, vhfBand, 85, p25Nac = null), "ICE-ERO-OPS", 3, now, lat, lon)
        RadioLog.observe(RadioWatch.Event(170_725_000L, 39, vhfBand, 85, p25Nac = null), "ICE-ERO-OPS", 3, now + 2_000L, lat, lon)
        val unverifiedSnap = KokohoPostureEngine.evaluate(ctx, now + 2_000L)
        assertTrue(
            "Unverified :ANY hit on 170.7250 MHz must NOT surface as a standalone threat, got ${unverifiedSnap.mapThreats}",
            unverifiedSnap.mapThreats.isEmpty() && unverifiedSnap.activeThreats.isEmpty()
        )

        // 2. Co-located vehicle within 65m & 45s IS enriched with Tactical RF by that :ANY hit without spawning a 2nd entity
        val geo = DeviceRegistry.GeoSample(now + 3_000L, lat, lon)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        DeviceRegistry.report(
            Advert("00:30:44:74:AB:83", Advert.Source.WIFI, -58, "PCSD-Vehicle", timestamp = now + 3_000L),
            emptyList(), idWifi, "Cradlepoint", null, geo, now + 3_000L, here = geo
        )
        val colocatedSnap = KokohoPostureEngine.evaluate(ctx, now + 3_000L)
        assertEquals(1, colocatedSnap.mapThreats.size)
        val veh = colocatedSnap.mapThreats.single()
        assertTrue("Co-located vehicle should receive Tactical RF capability", "Tactical RF" in veh.capabilities)
        assertTrue(
            "RF facet on unverified hit must carry :ANY (never fake catalog NAC :169)",
            veh.evidenceSources.any { it.facetKey == "rf:chan:170725000:ANY" }
        )

        // 3. Mismatched decoded P25 NAC (e.g. 0x293 on 170.7250 MHz expected 0x169) must NOT match ICE-ERO-OPS
        assertNull(
            "Decoded NAC 293 must not match NAC-169-gated 170.7250 MHz signature",
            KokohoSignatures.matchFrequency(170_725_000L, nacHex = "293", snrDb = 40)
        )

        // 4. Rule 2: Single < 30 dB burst on 170.7250 MHz (even with verified P25 NAC 0x169) stays submerged with no vehicle
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        RadioLog.clear()
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, now + 10_000L))
        RadioLog.observe(
            RadioWatch.Event(170_725_000L, 24, vhfBand, 85, p25Nac = 0x169),
            "ICE-ERO-OPS",
            3,
            now + 10_000L,
            lat,
            lon
        )
        val weakSingleSnap = KokohoPostureEngine.evaluate(ctx, now + 10_000L)
        assertTrue(
            "Single <30 dB 170.7250 MHz burst with no vehicle must stay submerged, got ${weakSingleSnap.mapThreats}",
            weakSingleSnap.mapThreats.isEmpty() && weakSingleSnap.activeThreats.isEmpty()
        )

        // 5. Rule 2: Multi-burst >= 30 dB verified P25 NAC 0x169 hit on 170.7250 MHz has shouldPersistLedger = false
        RadioLog.observe(
            RadioWatch.Event(170_725_000L, 36, vhfBand, 92, p25Nac = 0x169),
            "ICE-ERO-OPS",
            3,
            now + 14_000L,
            lat,
            lon
        )
        val strongVerifiedSnap = KokohoPostureEngine.evaluate(ctx, now + 14_000L)
        for (rfThreat in strongVerifiedSnap.mapThreats.filter { KokohoPostureEngine.isSoloRfChanOnlyThreat(it) }) {
            assertFalse("Solo rf:chan:* threat must NEVER set shouldPersistLedger = true", rfThreat.shouldPersistLedger)
            assertNull("Solo rf:chan:* threat must NEVER write to KokohoEntityLedger", KokohoEntityLedger.findByUuid(ctx, rfThreat.uuid))
        }
    }

    @Test
    fun task2Rule1ShortHopReparkCentroidFreezeHiddenAxonWifiAndTierBOuiGates() {
        val t0 = 1_796_200_000_000L
        val spotALat = 32.22260
        val spotALon = -110.97470
        // ~125 m North of Spot A
        val spotBLat = 32.22372
        val spotBLon = -110.97470

        // 1a. recordAndTriangulate: 125 m repark with +4 dB (< +10 dB) keeps centroid frozen at Spot A
        val triUuid = KokohoPostureEngine.deterministicUuidV5("hw:mac:00:30:44:AA:BB:CC")
        val firstTri = KokohoPostureEngine.recordAndTriangulate(triUuid, spotALat, spotALon, -68, 95, t0, 45 * 60_000L)
        assertEquals(spotALat, firstTri.centerLat!!, 1e-4)
        val reparkWeakTri = KokohoPostureEngine.recordAndTriangulate(triUuid, spotBLat, spotBLon, -64, 80, t0 + 90_000L, 45 * 60_000L)
        val driftWeakM = KokohoPostureEngine.haversineMeters(spotALat, spotALon, reparkWeakTri.centerLat!!, reparkWeakTri.centerLon!!)
        assertTrue("Short-hop 125m repark without +10 dB jump must keep centroid frozen at Spot A (drift=$driftWeakM m)", driftWeakM < 15.0)

        // +12 dB (>= +10 dB) jump DOES allow anchor update toward Spot B
        val reparkStrongTri = KokohoPostureEngine.recordAndTriangulate(triUuid, spotBLat, spotBLon, -56, 35, t0 + 120_000L, 45 * 60_000L)
        val distToBM = KokohoPostureEngine.haversineMeters(spotBLat, spotBLon, reparkStrongTri.centerLat!!, reparkStrongTri.centerLon!!)
        assertTrue("A >= +10 dB RSSI jump must update centroid toward Spot B (distToB=$distToBM m)", distToBM < 30.0)

        // 1b. Full evaluate() short-hop 125 m repark does not snap unpinpointed graph entity onto user without +10 dB jump
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        val geoA = DeviceRegistry.GeoSample(t0, spotALat, spotALon)
        ScanForegroundService.setLastFixForTest(gpsAt(spotALat, spotALon, t0))
        DeviceRegistry.report(
            Advert("00:30:44:12:34:50", Advert.Source.WIFI, -68, null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = t0),
            emptyList(), idWifi, "Cradlepoint", null, geoA, t0, here = geoA
        )
        val snapA = KokohoPostureEngine.evaluate(ctx, t0)
        val entA = snapA.mapThreats.first { it.hardwareIdentifier?.startsWith("00:30:44:12:34") == true }
        assertEquals(spotALat, entA.lat!!, 2e-4)

        // Repark 125 m North at t0 + 60s with -65 dBm (only +3 dB): must NOT snap straight onto Spot B!
        val geoB = DeviceRegistry.GeoSample(t0 + 60_000L, spotBLat, spotBLon)
        ScanForegroundService.setLastFixForTest(gpsAt(spotBLat, spotBLon, t0 + 60_000L))
        DeviceRegistry.report(
            Advert("00:30:44:12:34:50", Advert.Source.WIFI, -65, null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = t0 + 60_000L),
            emptyList(), idWifi, "Cradlepoint", null, geoB, t0 + 60_000L, here = geoB
        )
        val snapB = KokohoPostureEngine.evaluate(ctx, t0 + 60_000L)
        val entB = snapB.mapThreats.firstOrNull { it.hardwareIdentifier?.startsWith("00:30:44:12:34") == true }
        if (entB != null) {
            val distFromSpotBM = KokohoPostureEngine.haversineMeters(spotBLat, spotBLon, entB.lat!!, entB.lon!!)
            assertTrue("125m repark without +10 dB jump must not snap circle onto Spot B (distFromB=$distFromSpotBM m)", distFromSpotBM > 20.0)
        }

        // 2. Hidden Wi-Fi 00:25:DF:70:E8:E5 (5 GHz Wi-Fi 6 infra, blank SSID, no BLE 0x034D) does NOT spawn standalone Agent
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        val now2 = t0 + 300_000L
        val geo2 = DeviceRegistry.GeoSample(now2, spotALat, spotALon)
        ScanForegroundService.setLastFixForTest(gpsAt(spotALat, spotALon, now2))
        // Stationary >= 48h hidden 00:25:DF Wi-Fi docks and bare 00:1E:42 / E4:3E:D7 Tier-B routers stay suppressed
        for (hiddenAxonWifi in listOf("00:25:DF:70:E8:E5", "00:25:DF:70:E6:97")) {
            DeviceRegistry.report(
                Advert(hiddenAxonWifi, Advert.Source.WIFI, -61, "",
                    wifi = Advert.WifiInfo(5500, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now2 - 60L * 3_600_000L),
                    timestamp = now2),
                emptyList(), idWifi, "Axon Enterprise", null, geo2, now2, here = geo2
            )
        }
        // Also report Teltonika 00:1E:42 and Digi E4:3E:D7 without agency SSID
        DeviceRegistry.report(
            Advert("00:1E:42:AA:BB:01", Advert.Source.WIFI, -60, "RUTX11-4412", timestamp = now2),
            emptyList(), idWifi, "Teltonika", null, geo2, now2, here = geo2
        )
        DeviceRegistry.report(
            Advert("E4:3E:D7:CC:DD:02", Advert.Source.WIFI, -60, "Ventus-Link", timestamp = now2),
            emptyList(), idWifi, "Digi", null, geo2, now2, here = geo2
        )
        val hiddenSnap = KokohoPostureEngine.evaluate(ctx, now2)
        assertTrue(
            "Stationary >48h hidden 00:25:DF docks and bare 00:1E:42 / E4:3E:D7 routers must spawn 0 threats, got ${hiddenSnap.mapThreats}",
            hiddenSnap.mapThreats.isEmpty() && hiddenSnap.activeThreats.isEmpty()
        )

        // 3. Unattributed Wi-Fi AP stationary (<= 35 m spread) for >= 20 minutes is suppressed as WIFI_PASSIVE_INFRA
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        val statStart = now2 + 60_000L
        val statEnd = statStart + 21 * 60_000L
        DeviceRegistry.report(
            Advert("D4:13:F8:99:11:20", Advert.Source.WIFI, -63, null,
                wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = statStart),
            emptyList(), idWifi, "Peplink", null, DeviceRegistry.GeoSample(statStart, spotALat, spotALon), statStart,
            here = DeviceRegistry.GeoSample(statStart, spotALat, spotALon)
        )
        KokohoPostureEngine.evaluate(ctx, statStart)
        ScanForegroundService.setLastFixForTest(gpsAt(spotALat + 0.00005, spotALon, statEnd))
        val statGeoEnd = DeviceRegistry.GeoSample(statEnd, spotALat + 0.00005, spotALon)
        DeviceRegistry.report(
            Advert("D4:13:F8:99:11:20", Advert.Source.WIFI, -63, null,
                wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = statEnd),
            emptyList(), idWifi, "Peplink", null, statGeoEnd, statEnd, here = statGeoEnd
        )
        val statSnap = KokohoPostureEngine.evaluate(ctx, statEnd)
        assertTrue(
            "Unattributed Wi-Fi AP stationary >= 20m must be suppressed as WIFI_PASSIVE_INFRA, got ${statSnap.mapThreats}",
            statSnap.mapThreats.none { it.hardwareIdentifier?.startsWith("D4:13:F8:99:11") == true }
        )
        assertTrue(
            KokohoPostureEngine.latestRawObservationsForTest().any {
                it.facetKey == "hw:mac:D4:13:F8:99:11:20" &&
                    it.modality == "WIFI_PASSIVE_INFRA" &&
                    it.agency == KokohoAgency.UNKNOWN
            }
        )
    }

    @Test
    fun task2Rule3FastDecayForTransientPassBysClearsMonitorAfter150sAndEvictsSuspiciousAfter180s() {
        val t0 = 1_796_300_000_000L
        val lat = 32.2226
        val lon = -110.9747
        val geo = DeviceRegistry.GeoSample(t0, lat, lon)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, t0))

        // Single-hit PCSD-Vehicle pass-by + single-hit unattributed SUSPICIOUS router pass-by
        DeviceRegistry.report(
            Advert("00:30:44:74:AB:83", Advert.Source.WIFI, -55, "PCSD-Vehicle",
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = t0),
            emptyList(), idWifi, "Cradlepoint", null, geo, t0, here = geo
        )
        DeviceRegistry.report(
            Advert("00:30:44:AA:BB:10", Advert.Source.WIFI, -58, null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = t0),
            emptyList(), idWifi, "Cradlepoint", null, geo, t0, here = geo
        )

        val liveSnap = KokohoPostureEngine.evaluate(ctx, t0 + 5_000L)
        assertTrue("Fresh PCSD pass-by must alert Monitor initially", liveSnap.activeThreats.any { it.agency == KokohoAgency.SHERIFF })

        // After 155s (> 150s radio silence): PCSD transient pass-by (sightingCount <= 2) drops out of monitorThreats -> GREEN,
        // and its map posture is capped to YELLOW!
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, t0 + 155_000L))
        val after155s = KokohoPostureEngine.evaluate(ctx, t0 + 155_000L)
        assertEquals("Monitor must clear back to GREEN after 150s silence on transient pass-by", PostureColor.GREEN, after155s.color)
        assertTrue("monitorThreats must be empty after 155s silence", after155s.activeThreats.isEmpty())
        val mapPcsd = after155s.mapThreats.firstOrNull { it.agency == KokohoAgency.SHERIFF }
        assertNotNull("Attributed PCSD vehicle remains on historical map", mapPcsd)
        assertEquals("Silent transient pass-by map posture must cap to YELLOW", PostureColor.YELLOW, mapPcsd!!.posture)

        // After 185s (> 180s silence): unattributed SUSPICIOUS transient pass-by is evicted from localThreatCache & mapThreats!
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, t0 + 185_000L))
        val after185s = KokohoPostureEngine.evaluate(ctx, t0 + 185_000L)
        assertTrue(
            "Unattributed SUSPICIOUS transient pass-by must be evicted after 180s",
            after185s.mapThreats.none { it.hardwareIdentifier?.startsWith("00:30:44:AA:BB") == true }
        )
    }

    @Test
    fun task3KokohoEntityLedgerStartupSelfCleaningPurgesPoisonRowsOnDiskAndPreservesVerified() {
        val now = 1_796_400_000_000L
        // Ensure ledger DB is initialized with 1 legitimate PCSD vehicle
        val pcsdUuid = KokohoPostureEngine.deterministicUuidV5("hw:mac:00:30:44:74:AB:80")
        val skydioUuid = KokohoPostureEngine.deterministicUuidV5("uas:mac:38:1D:14:AA:BB:CC")
        val witnessRfUuid = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeee0001"

        KokohoEntityLedger.upsert(
            ctx,
            EvaluatedThreat(
                uuid = pcsdUuid,
                trackUuid = pcsdUuid,
                agency = KokohoAgency.SHERIFF,
                label = "Likely Sheriff Fleet Router",
                posture = PostureColor.YELLOW,
                overallConfidence = 88,
                classificationConfidence = 92,
                spatialConfidence = 84,
                estimatedDistanceM = 90,
                uncertaintyRadiusM = 45,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "PCSD-Vehicle",
                evidenceSources = listOf(EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:74:AB:80", "PCSD-Vehicle", 0.9, now)),
                updatedAtMs = now,
                lat = 32.2226,
                lon = -110.9747,
                hardwareIdentifier = "00:30:44:74:AB:80",
                sightingCount = 3,
                shouldPersistLedger = true,
                whatCode = "EQUIPPED_VEHICLE"
            ),
            now
        )
        KokohoEntityLedger.upsert(
            ctx,
            EvaluatedThreat(
                uuid = skydioUuid,
                trackUuid = skydioUuid,
                agency = KokohoAgency.DRONE,
                label = "Likely Tactical Drone",
                posture = PostureColor.ORANGE,
                overallConfidence = 94,
                classificationConfidence = 95,
                spatialConfidence = 92,
                estimatedDistanceM = 120,
                uncertaintyRadiusM = 20,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "Skydio X10",
                evidenceSources = listOf(EvidenceBadge("REMOTE_ID_UAS", "uas:mac:38:1D:14:AA:BB:CC", "Skydio X10", 0.95, now)),
                updatedAtMs = now,
                lat = 32.2230,
                lon = -110.9740,
                isPinpointed = true,
                isDrone = true,
                hardwareIdentifier = "38:1D:14:AA:BB:CC",
                sightingCount = 4,
                shouldPersistLedger = true,
                whatCode = "DRONE"
            ),
            now
        )
        KokohoEntityLedger.upsert(
            ctx,
            EvaluatedThreat(
                uuid = witnessRfUuid,
                trackUuid = witnessRfUuid,
                agency = KokohoAgency.DHS_ICE,
                label = "Confirmed ICE: Veh #44",
                posture = PostureColor.RED,
                overallConfidence = 95,
                classificationConfidence = 96,
                spatialConfidence = 94,
                estimatedDistanceM = 50,
                uncertaintyRadiusM = 25,
                bearingDeg = null,
                closingVelocityMps = null,
                recurrenceSummary = "Visual witness sighting",
                evidenceSources = listOf(
                    EvidenceBadge("WITNESS_REPORT", "witness:point:$witnessRfUuid", "Marked ERO SUV", 0.95, now),
                    EvidenceBadge("RF_P25e", "rf:chan:170725000:169", "ICE-ERO-OPS", 0.80, now)
                ),
                updatedAtMs = now,
                lat = 32.2210,
                lon = -110.9750,
                hardwareIdentifier = "rf:chan:170725000:169",
                sightingCount = 1,
                shouldPersistLedger = true
            ),
            now
        )
        KokohoEntityLedger.simulateProcessRestartForTest(ctx)

        // Inject poison legacy rows directly into SQLite entities in kokoho_v2.db on disk
        val dbFile = ctx.getDatabasePath(KokohoDatabaseV2.DB_FILE_NAME)
        val poisonRows = listOf(
            Triple("bad-rf-chan-1", "rf:chan:170725000:169", """[{"kind":"RF_P25e","facetKey":"rf:chan:170725000:169","detail":"ICE-ERO-OPS","weight":0.7,"lastSeenMs":$now}]"""),
            Triple("bad-radio-mhz-2", "RADIO 165.9250 MHZ", "[]"),
            Triple("bad-tierb-digi", "E4:3E:D7:12:34:56", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:E4:3E:D7:12:34:56","detail":"Digi","weight":0.7,"lastSeenMs":$now}]"""),
            Triple("bad-tierb-teltonika", "00:1E:42:AA:BB:CC", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:1E:42:AA:BB:CC","detail":"Teltonika","weight":0.7,"lastSeenMs":$now}]"""),
            Triple("bad-10746f-single", "10:74:6F:11:22:33", """[{"kind":"COMPANION_RADIO","facetKey":"hw:kit:radio:10:74:6F:11:22:33","detail":"Radio","weight":0.7,"lastSeenMs":$now}]"""),
            Triple("bad-oracle-1", "D4:13:F8:52:4B:08", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:D4:13:F8:52:4B:08","detail":"Peplink","weight":0.8,"lastSeenMs":$now}]"""),
            Triple("bad-oracle-2", "D4:13:F8:86:A2:08", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:D4:13:F8:86:A2:08","detail":"Peplink","weight":0.8,"lastSeenMs":$now}]"""),
            Triple("bad-oracle-3", "00:30:44:7B:F7:00", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:30:44:7B:F7:00","detail":"Cradlepoint","weight":0.8,"lastSeenMs":$now}]"""),
            Triple("bad-oracle-4", "00:14:3E:B9:65:F2", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:14:3E:B9:65:F2","detail":"Sierra","weight":0.8,"lastSeenMs":$now}]"""),
            Triple("bad-oracle-5", "00:30:44:5E:8B:80", """[{"kind":"WIFI_BLE_OUI","facetKey":"hw:mac:00:30:44:5E:8B:80","detail":"Cradlepoint","weight":0.8,"lastSeenMs":$now}]""")
        )
        val liveV2Db = KokohoDatabaseV2.getDatabase(ctx)!!
        for ((u, hw, evJson) in poisonRows) {
            val cv = ContentValues().apply {
                put("uuid", u)
                put("agency_code", "DHS_HSI")
                put("label", "Legacy Poison Row")
                put("posture", "YELLOW")
                put("class_conf", 80)
                put("spatial_conf", 60)
                put("est_dist_m", 100)
                put("base_radius_m", 80)
                put("summary", hw)
                put("first_seen_ms", now)
                put("updated_at_ms", now)
                put("lat", 32.2900)
                put("lon", -110.9780)
                put("hardware_id", hw)
                put("sighting_count", 1)
                put("capabilities_json", "[]")
                put("evidence_json", evJson)
            }
            liveV2Db.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }

        // Trigger startup hydration & self-cleaning
        KokohoEntityLedger.simulateProcessRestartForTest(ctx)

        // Verify memoryMirror purged all 10 poison rows and preserved all 3 valid rows
        for ((badUuid, _, _) in poisonRows) {
            assertNull("Poison row $badUuid must be purged from memoryMirror", KokohoEntityLedger.findByUuid(ctx, badUuid))
        }
        assertNotNull("PCSD 00:30:44:74:* vehicle must be preserved", KokohoEntityLedger.findByUuid(ctx, pcsdUuid))
        assertNotNull("Skydio 38:1D:14:* drone must be preserved", KokohoEntityLedger.findByUuid(ctx, skydioUuid))
        assertNotNull("Witness-backed report row must be preserved", KokohoEntityLedger.findByUuid(ctx, witnessRfUuid))

        // Verify SQLite entities in kokoho_v2.db on disk is permanently cleaned via DELETE FROM entities WHERE uuid IN (...)
        val remainingDiskUuids = HashSet<String>()
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { rawDb ->
            rawDb.rawQuery("SELECT uuid FROM entities", null).use { c ->
                while (c.moveToNext()) {
                    remainingDiskUuids += c.getString(0)
                }
            }
        }
        for ((badUuid, _, _) in poisonRows) {
            assertFalse("Poison row $badUuid must be permanently deleted from kokoho_v2.db on disk", badUuid in remainingDiskUuids)
        }
        assertEquals(setOf(pcsdUuid, skydioUuid, witnessRfUuid), remainingDiskUuids)
    }

    @Test
    fun intelligenceSuspectedFacilityPersistsSurvivesRestartAndPartitionsScopeCatalogRevision() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val now = System.currentTimeMillis()
        val oldSeenMs = now - (72L * 3_600_000L)
        val trendsBody = """
            {
              "server_time_ms": $now,
              "catalog_revision": 1796678876563,
              "tracks": [],
              "heatmap_cells": [],
              "entities": [
                {
                  "entity_uuid": "573033b5-4934-5d9e-b572-a5a7616fc1c5",
                  "primary_facet_key": "hw:mac:E6:55:B8:06:0B:39",
                  "category": "DHS_HSI",
                  "label": "HSI Suspected Facility",
                  "first_seen_ms": ${oldSeenMs - 45_000L},
                  "last_seen_ms": $oldSeenMs,
                  "sighting_count": 7,
                  "estimated_lat": 32.22155,
                  "estimated_lon": -110.88195,
                  "uncertainty_radius_m": 45.0,
                  "corroboration_count": 7,
                  "facets": [
                    "hw:mac:E6:55:B8:06:0B:39",
                    "adapter:internal_wifi",
                    "ssid:HSI - Arizona - Staff",
                    "what:facility",
                    "hw:mac:AC:8B:A9:8B:C6:09",
                    "ssid:DHS-WiFi"
                  ],
                  "visibility_set": "INTELLIGENCE",
                  "what_code": "FACILITY",
                  "spatial_resolution": "TRIANGULATED",
                  "threat_level": 2
                }
              ],
              "learned_macs": [],
              "mac_blocks": [],
              "confirmed_sightings": [],
              "checkpoints": []
            }
        """.trimIndent()

        KokohoHubClient.applyTrendsSnapshotJsonForTest(
            context = ctx,
            body = trendsBody,
            nowMs = now,
            explicitWindowMs = 0L
        )
        KokohoEntityLedger.simulateProcessRestartForTest(ctx)

        val fac = KokohoEntityLedger.findByUuid(ctx, "573033b5-4934-5d9e-b572-a5a7616fc1c5")
        assertNotNull("Fused Intelligence suspected facility must persist and survive restart", fac)
        assertEquals(KokohoAgency.DHS_HSI, fac!!.agency)
        assertEquals("FACILITY", fac.whatCode)
        assertEquals("HSI Suspected Facility", fac.title)
        assertEquals(SpatialResolution.SHIFTED_AREA, fac.spatialResolution)

        val in24hWindow = KokohoEntityLedger.getWithinRollingWindow(
            context = ctx,
            nowMs = now,
            windowMs = 24L * 3_600_000L
        )
        assertTrue(
            "72h-old suspected facility must stay visible inside 24h rolling window",
            in24hWindow.any { it.uuid == "573033b5-4934-5d9e-b572-a5a7616fc1c5" }
        )

        // Scope-partitioned catalog revision: a STANDARD-capped session writing revision R
        // must NOT poison the ELEVATED revision key when VPN later enables ELEVATED scope.
        KokohoHubClient.writeCatalogRevision(ctx, 1796678876563L, now, scopeTag = "standard")
        assertEquals(1796678876563L, KokohoHubClient.readCatalogRevision(ctx, scopeTag = "standard"))
        assertEquals(0L, KokohoHubClient.readCatalogRevision(ctx, scopeTag = "elevated"))

        // Single-source FacilityLocation domain: suspected facilities carry attribution,
        // epistemicStatus, and backing RF evidence with zero threat_level.
        val loc = KokohoDirectory.FacilityLocation(
            id = "loc:intel:suspected:dhs-hsi-322216--1108820",
            title = "HSI Suspected Facility",
            agencyCode = "DHS_HSI",
            lat = 32.22155,
            lon = -110.88195,
            address = "32.22155, -110.88195, Tucson, AZ",
            description = "Suspected HSI facility emerged from 7 co-located Wi-Fi APs.",
            locationGroup = "FEDERAL",
            stateCode = "AZ",
            epistemicStatus = "SUSPECTED",
            evidenceFacets = listOf("hw:mac:E6:55:B8:06:0B:39", "ssid:HSI - Arizona - Staff", "ssid:DHS-WiFi"),
            lastObservedMs = oldSeenMs
        )
        assertTrue(loc.isSuspected)
        assertEquals(KokohoAgency.DHS_HSI, loc.agency)
        assertEquals(3, loc.evidenceFacets.size)
    }
}
