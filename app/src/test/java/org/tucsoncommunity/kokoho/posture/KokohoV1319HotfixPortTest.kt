package org.tucsoncommunity.kokoho.posture

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService

/**
 * Port of production hotfix v1.3.19 (`4cf405d`, `v1319UncorroboratedPs800AndVamcSplatterHotfixTest`) onto `next/v1.4.0`.
 *
 * Invariants preserved:
 * - 799-814 MHz uplinks require verified P25 sync/NAC or a recent (`<= 45 s`) colocated (`<= 150 m`) vehicle/kit.
 * - 171.25 MHz VAMC splatter is suppressed unless P25 verified.
 * - Stale unverified RF rows are evicted from the local `kokoho_v2.db` ledger.
 *
 * Adaptations to next APIs/invariants:
 * - Next ledger persistence evicts every solo `rf:chan:*` row (no durable non-channel anchor), so NAC-verified solo RF rows
 *   are kept only on the non-persistence (map/Hub ingest) path.
 * - Next never binds shared RF channels into hardware MAC facets in Hub uploads (`additionalFacets` stays empty).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class KokohoV1319HotfixPortTest {

    private lateinit var ctx: Context
    private val nowMs = 1_795_900_000_000L
    private val userLat = 32.21496
    private val userLon = -110.90388
    private val band800 = RadioWatch.Band("800", 806_000_000L, 814_000_000L, RadioWatch.Kind.PUBLIC_SAFETY_MOBILE)
    private val bandVhf = RadioWatch.Band("VHF", 162_000_000L, 174_000_000L, RadioWatch.Kind.SHARED)

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx)
        DeviceRegistry.clear()
        RadioLog.clear()
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        ScanForegroundService.setLastFixForTest(
            android.location.Location("gps").apply {
                latitude = userLat
                longitude = userLon
                accuracy = 6.0f
                time = nowMs
            }
        )
    }

    @After
    fun tearDown() {
        ScanForegroundService.setLastFixForTest(null)
        RadioLog.clear()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx)
        DeviceRegistry.clear()
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.DHS_AGENCIES.toSet())
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun reportPcsdVehicle(atMs: Long, lat: Double, lon: Double) {
        val geo = DeviceRegistry.GeoSample(atMs, lat, lon)
        DeviceRegistry.report(
            Advert(
                mac = "06:30:44:74:AB:83",
                source = Advert.Source.WIFI,
                rssi = -58,
                name = "PCSD-Vehicle",
                wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = atMs - 600_000L),
                timestamp = atMs
            ),
            emptyList(), DeviceIntel.Identity("WiFi access point", emptyList()), "Cradlepoint", null, geo, atMs, here = geo
        )
    }

    @Test
    fun v1319UncorroboratedPs800AndVamcSplatterHotfixTest() {
        // 1. Unverified raw FFT energy spikes on 806.9875, 808.6250, and 171.2500 MHz must NOT create threats or uploads
        assertNull(KokohoSignatures.matchCloseRangeFederalBand(171_250_000L, 42, enabledAgencies = KokohoAgency.entries.toSet()))
        assertNull(KokohoSignatures.matchFrequency(171_250_000L, snrDb = 42))
        RadioLog.observe(RadioWatch.Event(806_987_500L, 36, band800, 80), "PS-800-IN", 3, nowMs, userLat, userLon)
        RadioLog.observe(RadioWatch.Event(808_625_000L, 35, band800, 80), "PS-800-IN", 3, nowMs, userLat, userLon)
        RadioLog.observe(RadioWatch.Event(171_250_000L, 40, bandVhf, 85), "FED", 3, nowMs, userLat, userLon)

        val unverifiedSnap = KokohoPostureEngine.evaluate(ctx, nowMs)
        assertEquals(PostureColor.GREEN, unverifiedSnap.color)
        assertTrue(unverifiedSnap.activeThreats.isEmpty())
        assertTrue(unverifiedSnap.mapThreats.isEmpty())
        assertTrue(KokohoPostureEngine.latestRawObservationsForTest().none { it.facetKey.startsWith("rf:chan:") })
        // Unverified splatter / 800 MHz energy must not count as a live ground detection either.
        assertFalse(KokohoPostureEngine.hasActiveGroundOrVehicleDetection(ctx, nowMs))

        // 2. Decoded P25 frame sync (p25Nac = 0x293) on 806.9875 MHz DOES alert and emit NAC-tagged observation
        RadioLog.clear()
        KokohoPostureEngine.clearLocalState()
        RadioLog.observe(
            RadioWatch.Event(806_987_500L, 38, band800, 92, p25Nac = 0x293),
            "PS-800-IN", 3, nowMs + 1_000L, userLat, userLon
        )
        val p25Snap = KokohoPostureEngine.evaluate(ctx, nowMs + 1_000L)
        assertEquals(1, p25Snap.activeThreats.size)
        assertTrue(KokohoPostureEngine.latestRawObservationsForTest().any { it.facetKey == "rf:chan:806987500:293" })

        // 3. Colocated vehicle within <= 150m & <= 45s corroborates unverified 806.9875 MHz burst without solo RF puck
        RadioLog.clear()
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        reportPcsdVehicle(nowMs + 5_000L, userLat, userLon)
        assertTrue(KokohoPostureEngine.hasActiveNonRfVehicleOrAgent(ctx, nowMs + 6_000L, userLat, userLon))
        RadioLog.observe(
            RadioWatch.Event(806_987_500L, 38, band800, 84),
            "PS-800-IN", 3, nowMs + 6_000L, userLat, userLon
        )
        val colocatedSnap = KokohoPostureEngine.evaluate(ctx, nowMs + 6_000L)
        assertEquals(1, colocatedSnap.activeThreats.size)
        val fusedVeh = colocatedSnap.activeThreats.single()
        assertTrue(fusedVeh.evidenceSources.any { it.facetKey == "rf:chan:806987500:ANY" })
        assertTrue(fusedVeh.evidenceSources.any { !it.facetKey.startsWith("rf:chan:") })
        // Next invariant: shared RF channels are never bound into hardware MAC facets on the Hub.
        assertTrue(
            KokohoPostureEngine.latestRawObservationsForTest()
                .filter { it.facetKey.startsWith("rf:chan:806987500") }
                .none { obs -> obs.additionalFacets.any { it.startsWith("hw:mac:") } }
        )

        // 4. Ledger auto-eviction rules suppress cached false positives while keeping NAC and vehicle-corroborated rows
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "96cafb1e-6d94-5237-ba05-71728e2282ae", "rf:chan:806987500:ANY", "Police [Tactical RF]", "rf:chan:806987500:ANY"
            )
        )
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "local-ps800-uuid",
                "PS-800-IN · 806.9875 MHz",
                "PS-800-IN (Public Safety 800 MHz Mobile Uplink (806.9875 MHz))",
                "[{\"facetKey\":\"rf:chan:806987500:ANY\"}]"
            )
        )
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "ee2b2de6-4cb2-53f7-8e5e-dcdbf791a0dd", "rf:chan:171250000:ANY", "Federal Interop [Tactical RF]", "rf:chan:171250000:ANY"
            )
        )
        assertFalse(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "b4309308-7e7f-510c-a134-ba259bd2a724", "rf:chan:170725000:169", "ICE [Tactical RF]", "rf:chan:170725000:169",
                forLedgerPersistence = false
            )
        )
        assertFalse(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "p25-verified-806",
                "PS-800-IN · 806.9875 MHz",
                "PS-800-IN (Public Safety 800 MHz Mobile Uplink (806.9875 MHz))",
                "[{\"facetKey\":\"rf:chan:806987500:293\"}]",
                forLedgerPersistence = false
            )
        )
        for (persist in listOf(true, false)) {
            assertFalse(
                KokohoEntityLedger.isSuppressedFalsePositiveRow(
                    "veh-corroborated-806",
                    "hw:mac:00:30:44:74:AB:80",
                    "Pima County Sheriff",
                    "hw:mac:00:30:44:74:AB:80 rf:chan:806987500:ANY",
                    forLedgerPersistence = persist
                )
            )
        }
    }

    @Test
    fun v1319AnyUnverified799To814ChannelIsEvictedAndTpmsIsNotVehicleCorroboration() {
        // Any uncataloged 799-814 MHz `:ANY` channel (not only the two field-observed ones) is unverified on the map/Hub path.
        for (hz in listOf(799_412_500L, 807_450_000L, 811_062_500L, 814_000_000L)) {
            assertTrue(
                "rf:chan:$hz:ANY must be suppressed without P25 or vehicle corroboration",
                KokohoEntityLedger.isSuppressedFalsePositiveRow(
                    "u-$hz", "rf:chan:$hz:ANY", "Police [Tactical RF]", "rf:chan:$hz:ANY", forLedgerPersistence = false
                )
            )
        }
        // Outside the uplink band, unverified `:ANY` rows are not touched by this rule on the non-persistence path.
        assertFalse(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "u-816", "rf:chan:816500000:ANY", "Police [Tactical RF]", "rf:chan:816500000:ANY", forLedgerPersistence = false
            )
        )
        // A TPMS sensor is not a colocated vehicle/kit corroboration for an 800 MHz uplink.
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                "tpms-only-806",
                "rf:chan:806987500:ANY",
                "Police [Tactical RF]",
                "hw:kit:tpms:schrader:aa11bb22 rf:chan:806987500:ANY",
                forLedgerPersistence = false
            )
        )
    }

    @Test
    fun v1319DistantVehicleDoesNotCorroborateSustainedUnverified800Ramp() {
        // Vehicle ~1.1 km away: not colocated (> 150 m). A sustained unverified 806.9875 MHz ramp must not mint a solo RF entity.
        val farLat = userLat + 0.010
        reportPcsdVehicle(nowMs, farLat, userLon)
        assertFalse(KokohoPostureEngine.hasActiveNonRfVehicleOrAgent(ctx, nowMs + 1_000L, userLat, userLon))
        for ((i, snr) in listOf(34, 40, 46, 48).withIndex()) {
            RadioLog.observe(
                RadioWatch.Event(806_987_500L, snr, band800, 84),
                "PS-800-IN", 3, nowMs + i * 1_000L, userLat, userLon
            )
        }
        val snap = KokohoPostureEngine.evaluate(ctx, nowMs + 4_000L)
        assertTrue(snap.activeThreats.none { t -> t.evidenceSources.any { it.facetKey.startsWith("rf:chan:806987500") } })
        assertTrue(KokohoPostureEngine.latestRawObservationsForTest().none { it.facetKey.startsWith("rf:chan:806987500") })
    }
}
