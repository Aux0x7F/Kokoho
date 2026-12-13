package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.Intent
import android.location.Location
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.BuildConfig
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.usb.HeardBy
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.RadioWatch
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.sdr.Tpms
import org.tucsoncommunity.kokoho.sdr.TpmsLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.KokohoSearchView
import org.tucsoncommunity.kokoho.util.CrashLog
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoV140Next10EpistemicAndSightingsTest {

    private lateinit var ctx: Context

    private fun clearHeardBy() {
        HeardBy.usb.clear()
        HeardBy.usbBt.clear()
        HeardBy.phone.clear()
    }

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kokoho_hub_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, "field_telemetry").deleteRecursively()
        CrashLog.clear(ctx)
        SdrRadio.clearPriorityP25CacheForTest()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.invalidateSignatureMemoCaches()
        org.tucsoncommunity.kokoho.detect.FixedRouter.load(emptyList())
        KokohoSignatures.clearTpmsStateForTest(ctx)
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoSightingsStore.clearAll(ctx, synchronous = true)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
        RadioLog.clear()
        TpmsLog.clear()
        clearHeardBy()
        ScanForegroundService.isRunning = false
        ScanForegroundService.setLastFixForTest(null)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
    }

    @After
    fun tearDown() {
        ScanForegroundService.isRunning = false
        ScanForegroundService.setLastFixForTest(null)
        SdrRadio.clearPriorityP25CacheForTest()
        KokohoPostureEngine.clearLocalState()
        KokohoSightingsStore.clearAll(ctx, synchronous = true)
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        DeviceRegistry.startSession(0L)
        RadioLog.clear()
        TpmsLog.clear()
        clearHeardBy()
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun gpsAt(lat: Double, lon: Double, timeMs: Long, speedMps: Float = 0f): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            time = timeMs
            speed = speedMps
            accuracy = 4.0f
        }

    private fun collectAllTexts(view: View): List<String> {
        val out = ArrayList<String>()
        if (view is TextView && view.visibility == View.VISIBLE) {
            val t = view.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out += t
        }
        if (view is ViewGroup && view.visibility == View.VISIBLE) {
            for (i in 0 until view.childCount) {
                out += collectAllTexts(view.getChildAt(i))
            }
        }
        return out
    }

    private fun findFirstEditText(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstEditText(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    @Test
    fun suite1PriorityIdentifyP25RepeatCooldownDm408ExclusionAndRfProximityRamp() {
        assertTrue(BuildConfig.VERSION_CODE >= 1447)
        assertTrue(
            "Version name must be 1.4.x or newer, got ${BuildConfig.VERSION_NAME}",
            BuildConfig.VERSION_NAME.startsWith("1.4.") ||
                BuildConfig.VERSION_NAME.startsWith("1.5.") ||
                BuildConfig.VERSION_NAME.startsWith("1.6.")
        )
        assertFalse("Trunked P25Hunt must remain OFF by default", Prefs.sdrP25(ctx))

        val now = 1_796_500_000_000L
        // 1. Priority identifyP25 triggers on 170.7250 MHz (both first hit and repeat=true after 6s cooldown)
        assertTrue(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = 170_725_000L,
                snrDb = 30,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = null,
                nowMs = now
            )
        )
        // Honors 10s per-channel retry cooldown (VhfUhfPriorityBurstCue Slice 3 SLA)
        assertFalse(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = 170_725_000L,
                snrDb = 36,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = now - 9_500L,
                nowMs = now
            )
        )
        assertTrue(
            "Must re-attempt priority identifyP25 on repeat bursts once 10s cooldown expires",
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = 170_725_000L,
                snrDb = 36,
                minSnrDb = 16,
                lastDecodedAtMs = null,
                lastAttemptAtMs = now - 10_100L,
                nowMs = now
            )
        )
        // Honors 45s decoded NAC cache
        assertFalse(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = 170_725_000L,
                snrDb = 53,
                minSnrDb = 16,
                lastDecodedAtMs = now - 20_000L,
                lastAttemptAtMs = now - 20_000L,
                nowMs = now
            )
        )
        assertTrue(
            SdrRadio.shouldPriorityIdentifyP25(
                freqHz = 170_725_000L,
                snrDb = 53,
                minSnrDb = 16,
                lastDecodedAtMs = now - 46_000L,
                lastAttemptAtMs = now - 46_000L,
                nowMs = now
            )
        )

        // Cached recent p25Nac propagates onto subsequent repeat=true bursts within 45s
        val fedBand = RadioWatch.Band("VHF Fed", 162_000_000L, 174_000_000L, RadioWatch.Kind.PUBLIC_SAFETY_MOBILE)
        SdrRadio.recordDecodedPriorityP25(170_725_000L, 0x301, now)
        val repeatEvt = RadioWatch.Event(
            freqHz = 170_725_000L,
            snrDb = 44,
            band = fedBand,
            confidence = 65,
            repeat = true,
            p25Nac = null
        )
        val enrichedEvt = SdrRadio.applyCachedPriorityP25(repeatEvt, now + 8_000L)
        assertEquals(0x301, enrichedEvt.p25Nac)

        // Skips 153.6000 MHz commercial VHF, 464.5000 MHz commercial UHF, 171.2500 MHz VAMC splatter, and 408.0500 MHz DM AFB trunk
        assertFalse(SdrRadio.shouldPriorityIdentifyP25(153_600_000L, 42, 16, null, null, now))
        assertFalse(SdrRadio.shouldPriorityIdentifyP25(464_500_000L, 42, 16, null, null, now))
        assertFalse(SdrRadio.shouldPriorityIdentifyP25(171_250_000L, 45, 16, null, null, now))
        assertFalse(SdrRadio.shouldPriorityIdentifyP25(408_050_000L, 48, 16, null, null, now))
        assertFalse(SdrRadio.shouldPriorityIdentifyP25(410_125_000L, 48, 16, null, null, now))

        // 2. Davis-Monthan AFB 407.8-410.3 MHz exclusion in KokohoSignatures & KokohoPostureEngine
        assertTrue(KokohoSignatures.isDmAfbTrunkChannel(408_050_000L))
        assertTrue(KokohoSignatures.isDmAfbTrunkChannel(410_125_000L))
        assertNull(KokohoSignatures.matchCloseRangeFederalBand(408_050_000L, 50, enabledAgencies = KokohoAgency.entries.toSet()))
        assertNull(KokohoSignatures.matchInvestigativeRfRange(ctx, 408_050_000L))
        assertEquals(
            KokohoSignatures.WatchlistTier.AMBIENT,
            KokohoSignatures.classifySignalTier(ctx, "rf:chan:408050000:ANY", freqHz = 408_050_000L, snrDb = 50)
        )

        val uhfBand = RadioWatch.Band("UHF Fed", 406_000_000L, 420_000_000L, RadioWatch.Kind.PUBLIC_SAFETY_MOBILE)
        ScanForegroundService.setLastFixForTest(gpsAt(32.1700, -110.8800, now))
        for ((idx, snr) in listOf(34, 41, 49).withIndex()) {
            val ts = now + idx * 4_000L
            RadioLog.observe(
                RadioWatch.Event(408_050_000L, snr, uhfBand, 75, repeat = idx > 0),
                null,
                6,
                ts,
                32.1700,
                -110.8800
            )
        }
        val dmSnap = KokohoPostureEngine.evaluate(ctx, now + 10_000L)
        assertTrue("DM AFB 408.0500 MHz trunk must produce zero DHS_ICE threats", dmSnap.activeThreats.none { it.agency == KokohoAgency.DHS_ICE })

        // 3. Sustained hostile-band RF proximity ramp (170.7250 MHz 30 -> 36 -> 53 dB :ANY) surfaces and is NOT deleted by allUnverifiedAny
        RadioLog.clear()
        val iceFoLat = 32.2218
        val iceFoLon = -110.9712
        ScanForegroundService.setLastFixForTest(gpsAt(iceFoLat, iceFoLon, now + 20_000L))
        for ((idx, snr) in listOf(30, 36, 53).withIndex()) {
            val ts = now + 20_000L + idx * 3_000L
            RadioLog.observe(
                RadioWatch.Event(170_725_000L, snr, fedBand, 78, repeat = idx > 0, p25Nac = null),
                "ICE-ERO-OPS",
                6,
                ts,
                iceFoLat,
                iceFoLon
            )
        }
        val rampSnap = KokohoPostureEngine.evaluate(ctx, now + 27_000L)
        val iceRamp = rampSnap.activeThreats.firstOrNull {
            it.evidenceSources.any { b -> b.facetKey.startsWith("rf:chan:170725000:") }
        }
        assertNotNull("Sustained 170.7250 MHz 30 -> 36 -> 53 dB proximity ramp must surface on Monitor", iceRamp)
        assertEquals(KokohoAgency.DHS_ICE, iceRamp!!.agency)
    }

    @Test
    fun suite2SensorDeGatekeepingZebraDfnMotorolaBleAndStoppedRouterDeClamping() {
        val now = 1_796_510_000_000L
        val lat = 32.2226
        val lon = -110.9747
        val geo = DeviceRegistry.GeoSample(now, lat, lon)
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, now))
        val bleId = DeviceIntel.Identity("BLE tactical kit", emptyList())
        val wifiId = DeviceIntel.Identity("WiFi access point", emptyList())

        // Weak -92 dBm Zebra DFN252103302 (0xFE79), -96 dBm Motorola BLE (0xFD8E), and -90 dBm router
        val zebraAdvert = Advert(
            mac = "60:95:32:4B:4B:29",
            source = Advert.Source.BLE,
            rssi = -92,
            name = "DFN252103302",
            serviceUuids = listOf(Advert.uuid16(0xFE79)),
            timestamp = now
        )
        val motoAdvert = Advert(
            mac = "B8:E2:8C:45:8D:6E",
            source = Advert.Source.BLE,
            rssi = -96,
            name = null,
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            timestamp = now
        )
        val weakRouterAdvert = Advert(
            mac = "00:30:44:91:AA:12",
            source = Advert.Source.WIFI,
            rssi = -90,
            name = "CP-Mobile",
            wifi = Advert.WifiInfo(2412, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 180_000L),
            timestamp = now
        )
        assertTrue(KokohoSignatures.isRelevantBleOrWifiCandidate("60:95:32:4B:4B:29", "DFN252103302", "Zebra Technologies", false, false, zebraAdvert))
        assertTrue(KokohoSignatures.isRelevantBleOrWifiCandidate("B8:E2:8C:45:8D:6E", null, "Motorola Solutions", false, false, motoAdvert))

        DeviceRegistry.report(zebraAdvert, emptyList(), bleId, "Zebra Technologies", null, geo, now, here = geo)
        DeviceRegistry.report(motoAdvert, emptyList(), bleId, "Motorola Solutions", null, geo, now, here = geo)
        DeviceRegistry.report(weakRouterAdvert, emptyList(), wifiId, "Cradlepoint", null, geo, now, here = geo)

        KokohoPostureEngine.evaluate(ctx, now)
        val rawObs = KokohoPostureEngine.latestRawObservationsForTest()
        assertTrue(
            "Weak -90 dBm router must not be dropped by -86 gate",
            rawObs.any { it.facetKey == "hw:mac:00:30:44:91:AA:10" && it.signalDb.toInt() == -90 }
        )

        // Retail STORE* and >= 2 stationary 88:BC:AC cluster without a router must be suppressed
        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        val storeLat = 32.2500
        val storeLon = -110.9400
        val storeGeo = DeviceRegistry.GeoSample(now, storeLat, storeLon)
        ScanForegroundService.setLastFixForTest(gpsAt(storeLat, storeLon, now))
        DeviceRegistry.report(
            Advert("60:95:32:AA:00:01", Advert.Source.BLE, -68, "STORE142-PRN", serviceUuids = listOf(Advert.uuid16(0xFE79)), timestamp = now),
            emptyList(), bleId, "Zebra Technologies", null, storeGeo, now, here = storeGeo
        )
        DeviceRegistry.report(
            Advert("88:BC:AC:11:22:01", Advert.Source.BLE, -70, "ZQ520-A", serviceUuids = listOf(Advert.uuid16(0xFE79)), timestamp = now),
            emptyList(), bleId, "Zebra Technologies", null, storeGeo, now, here = storeGeo
        )
        DeviceRegistry.report(
            Advert("88:BC:AC:11:22:02", Advert.Source.BLE, -72, "ZQ520-B", serviceUuids = listOf(Advert.uuid16(0xFE79)), timestamp = now),
            emptyList(), bleId, "Zebra Technologies", null, storeGeo, now, here = storeGeo
        )
        val retailSnap = KokohoPostureEngine.evaluate(ctx, now)
        assertTrue("Retail STORE* and >=2 88:BC:AC cluster must produce zero patrol alerts", retailSnap.activeThreats.isEmpty())

        // PCSD-Vehicle stopped at an intersection with 0 TPMS frames must NEVER get FIXED_INFRA or [Fixed / Pole Infrastructure]
        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        TpmsLog.clear()
        for ((dt, rssi) in listOf(0L to -58, 32_000L to -59, 64_000L to -58, 96_000L to -58)) {
            val ts = now + 100_000L + dt
            val stopGeo = DeviceRegistry.GeoSample(ts, 32.2226, -110.9747)
            ScanForegroundService.setLastFixForTest(gpsAt(32.2226, -110.9747, ts))
            DeviceRegistry.report(
                Advert(
                    mac = "00:30:44:80:D2:F7",
                    source = Advert.Source.WIFI,
                    rssi = rssi,
                    name = "PCSD-Vehicle",
                    wifi = Advert.WifiInfo(5745, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = ts - 600_000L),
                    timestamp = ts
                ),
                emptyList(), wifiId, "Cradlepoint", null, stopGeo, ts, here = stopGeo
            )
            KokohoPostureEngine.evaluate(ctx, ts + 100L)
        }
        val pcsdSnap = KokohoPostureEngine.evaluate(ctx, now + 197_000L)
        val pcsdUnit = pcsdSnap.activeThreats.firstOrNull { it.agency == KokohoAgency.SHERIFF }
        assertNotNull("PCSD-Vehicle must surface as County Sheriff", pcsdUnit)
        assertFalse(
            "Stopped PCSD-Vehicle with 0 TPMS frames must never be stamped [Fixed / Pole Infrastructure]",
            pcsdUnit!!.label.contains("Fixed / Pole Infrastructure") || "Fixed / Pole Infrastructure" in pcsdUnit.capabilities
        )
    }

    @Test
    fun suite3SingleBrainPostureAlertSubscriberZeroPhantomAudioParity() {
        PostureAlertSubscriber.reset()
        val now = 1_796_520_000_000L

        fun makeSnap(color: PostureColor, threats: List<EvaluatedThreat>, ts: Long): PostureSnapshot =
            PostureSnapshot(
                color = color,
                headline = threats.firstOrNull()?.agency?.friendlyLabel ?: "No threats detected",
                subheadline = "",
                distanceAndBearingText = "",
                bottomConfidenceText = "",
                primaryThreat = threats.firstOrNull(),
                activeThreats = threats,
                monitorGroups = emptyList(),
                mapThreats = threats,
                enabledScopeText = "All",
                evaluatedAtMs = ts
            )

        // 1. Submerged / empty Monitor threats -> zero audio
        var mem: Map<String, PostureAlertSubscriber.EntityAlertMemory> = emptyMap()
        val emptyDecision = PostureAlertSubscriber.computeMonitorAlertAction(
            snapshot = makeSnap(PostureColor.GREEN, emptyList(), now),
            previousMemory = mem,
            nowMs = now,
            dedupeWindowMs = 60_000L,
            alertsSilenced = false
        )
        assertFalse("Submerged signals with zero Monitor threats must never fire audio", emptyDecision.shouldAlert)
        mem = emptyDecision.updatedMemory

        val unitYellow = EvaluatedThreat(
            uuid = "unit-single-brain-1",
            trackUuid = "unit-single-brain-1",
            agency = KokohoAgency.SHERIFF,
            label = "Likely County Sheriff Equipped Vehicle",
            posture = PostureColor.YELLOW,
            overallConfidence = 86,
            classificationConfidence = 88,
            spatialConfidence = 84,
            estimatedDistanceM = 950,
            uncertaintyRadiusM = 80,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "PCSD-Vehicle",
            evidenceSources = listOf(EvidenceBadge("WIFI_BLE_OUI", "hw:mac:00:30:44:80:D2:F0", "PCSD-Vehicle", 0.85, now)),
            updatedAtMs = now,
            lat = 32.2226,
            lon = -110.9747,
            hardwareIdentifier = "00:30:44:80:D2:F0"
        )

        // 2. Newly surfaced Monitor entity fires audio once
        val dSurface = PostureAlertSubscriber.computeMonitorAlertAction(
            snapshot = makeSnap(PostureColor.YELLOW, listOf(unitYellow), now + 1_000L),
            previousMemory = mem,
            nowMs = now + 1_000L,
            dedupeWindowMs = 60_000L,
            alertsSilenced = false
        )
        assertTrue(dSurface.shouldAlert)
        assertEquals(PostureAlertSubscriber.AlertReason.NEW_MONITOR_ENTITY, dSurface.reason)
        mem = dSurface.updatedMemory

        // 3. Steady re-evaluation at YELLOW inside dedupe window -> silent
        val dSteady = PostureAlertSubscriber.computeMonitorAlertAction(
            snapshot = makeSnap(PostureColor.YELLOW, listOf(unitYellow.copy(updatedAtMs = now + 5_000L)), now + 5_000L),
            previousMemory = mem,
            nowMs = now + 5_000L,
            dedupeWindowMs = 60_000L,
            alertsSilenced = false
        )
        assertFalse("Unchanged YELLOW posture within dedupe window must not re-beep", dSteady.shouldAlert)
        mem = dSteady.updatedMemory

        // 4. Escalation YELLOW -> ORANGE fires immediately
        val unitOrange = unitYellow.copy(posture = PostureColor.ORANGE, estimatedDistanceM = 450, updatedAtMs = now + 10_000L)
        val dEscOrange = PostureAlertSubscriber.computeMonitorAlertAction(
            snapshot = makeSnap(PostureColor.ORANGE, listOf(unitOrange), now + 10_000L),
            previousMemory = mem,
            nowMs = now + 10_000L,
            dedupeWindowMs = 60_000L,
            alertsSilenced = false
        )
        assertTrue(dEscOrange.shouldAlert)
        assertEquals(PostureAlertSubscriber.AlertReason.POSTURE_ESCALATION, dEscOrange.reason)
        mem = dEscOrange.updatedMemory

        // 5. Escalation ORANGE -> RED (IMMINENT PROXIMITY) fires immediately
        val unitRed = unitOrange.copy(posture = PostureColor.RED, estimatedDistanceM = 120, updatedAtMs = now + 14_000L)
        val dImminent = PostureAlertSubscriber.computeMonitorAlertAction(
            snapshot = makeSnap(PostureColor.RED, listOf(unitRed), now + 14_000L),
            previousMemory = mem,
            nowMs = now + 14_000L,
            dedupeWindowMs = 60_000L,
            alertsSilenced = false
        )
        assertTrue(dImminent.shouldAlert)
        assertEquals(PostureAlertSubscriber.AlertReason.IMMINENT_PROXIMITY, dImminent.reason)
    }

    @Test
    fun suite4WitnessTpmsDeClampPurgeAndWitnessKeyUnification() {
        val now = 1_796_530_000_000L
        val prefs = ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE)

        // 1. Seed Nov 18 report 961018ee poisoned witnessVerified=true ambient civilian TPMS entries + own-vehicle TPMS + witness report
        val poisonedReadings = listOf(
            Tpms.Reading("HYUNDAI", "5140D671", 230.0, 28.0),
            Tpms.Reading("CITROEN", "986082C7", 230.0, 28.0),
            Tpms.Reading("CITROEN", "9857C26B", 230.0, 28.0),
            Tpms.Reading("FORD", "3558DFB9", 240.0, 28.0),
            Tpms.Reading("FORD", "122E210D", 240.0, 28.0)
        )
        val poisonedIds = poisonedReadings.map { it.canonicalFacetKey }
        KokohoSignatures.clearTpmsStateForTest(ctx)
        KokohoSignatures.markOwnVehicleTpms(ctx, "hw:kit:tpms:TOYOTA:AABB1122", now)
        for (rd in poisonedReadings) {
            KokohoSignatures.recordTpmsAgentCorroboration(
                context = ctx,
                reading = rd,
                entityUuid = "961018ee-aaaa-4bbb-8ccc-111122223333",
                agency = KokohoAgency.DHS_CBP,
                label = "Border Patrol",
                lat = 32.2220,
                lon = -110.9740,
                witnessVerified = true,
                nowMs = now - 86_400_000L
            )
        }
        for (pid in poisonedIds) {
            assertNotNull("Precondition: seeded poisoned TPMS $pid must initially appear verified", KokohoSignatures.lookupVerifiedAgentTpms(ctx, pid))
        }

        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = "961018ee-aaaa-4bbb-8ccc-111122223333",
                entityUuid = "961018ee-aaaa-4bbb-8ccc-111122223333",
                agencyCode = "DHS_CBP",
                notes = "Nov 18 field report",
                updatedAtMs = now - 3_600_000L,
                status = "APPROVED",
                reportKind = "LE",
                lat = 32.2220,
                lon = -110.9740
            )
        )

        val purgedCount = KokohoSignatures.purgePoisonedWitnessTpmsClamps(ctx)
        assertEquals("All 5 poisoned witnessVerified TPMS entries must be purged", 5, purgedCount)
        for (pid in poisonedIds) {
            assertNull("Purged ambient TPMS $pid must not resolve as verified agent TPMS", KokohoSignatures.lookupVerifiedAgentTpms(ctx, pid))
            assertFalse("TPMS $pid must never be in confirmedHardwareFacets", KokohoSignatures.isConfirmedHardwareFacet(pid))
        }
        assertTrue("Own-vehicle TPMS exclusion must remain intact", KokohoSignatures.isOwnVehicleTpms(ctx, "hw:kit:tpms:TOYOTA:AABB1122"))
        assertNotNull("Saved witness report must remain intact", KokohoSignatures.getWitnessReport(ctx, "961018ee-aaaa-4bbb-8ccc-111122223333"))

        // Submitting a new report with ambient TPMS in TpmsLog must NOT stamp witnessVerified=true
        TpmsLog.observe(Tpms.Reading("HYUNDAI", "5140D671", 230.0, 28.0), 22.0, now, 32.2226, -110.9747)
        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = "fresh-report-uuid-0001",
                entityUuid = "fresh-report-uuid-0001",
                agencyCode = "POLICE",
                notes = "Ambient traffic nearby",
                updatedAtMs = now,
                status = "APPROVED",
                reportKind = "LE",
                lat = 32.2226,
                lon = -110.9747
            )
        )
        assertNull(
            "promoteWitnessTpmsForReport must record soft co-observation only, never witnessVerified=true",
            KokohoSignatures.lookupVerifiedAgentTpms(ctx, "hw:kit:tpms:HYUNDAI:5140D671")
        )

        // 2. Witness key unification: witness:point:<uuid>, WITNESS:<UUID>, and witness:<uuid> normalize to 1 entity
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        prefs.edit().remove("witness_reports_json").commit()

        val rawUuid = "a1b2c3d4-1111-4222-8333-444455556666"
        val upperUuid = rawUuid.uppercase()
        assertEquals(rawUuid, KokohoSignatures.normalizeEntityId("witness:point:$upperUuid"))
        assertEquals(rawUuid, KokohoSignatures.normalizeEntityId("WITNESS:$upperUuid"))
        assertEquals(rawUuid, KokohoSignatures.normalizeEntityId("witness:$rawUuid"))
        assertEquals("witness:$rawUuid", KokohoSignatures.canonicalWitnessFacetKey("witness:point:$upperUuid"))
        assertEquals("witness:$rawUuid", KokohoSignatures.canonicalWitnessFacetKey("WITNESS:$upperUuid"))

        ScanForegroundService.setLastFixForTest(gpsAt(32.2230, -110.9750, now))
        KokohoSignatures.setAuxnetEnabled(ctx, true)
        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = "witness:point:$rawUuid",
                entityUuid = "WITNESS:$upperUuid",
                agencyCode = "POLICE",
                notes = "Marked TPD unit at corner",
                updatedAtMs = now,
                status = "PENDING",
                reportKind = "LE",
                subjectKind = "VEHICLE",
                lat = 32.2230,
                lon = -110.9750
            )
        )
        val remoteJson = JSONObject()
            .put("uuid", "WITNESS:$upperUuid")
            .put("track_uuid", "witness:point:$rawUuid")
            .put("updated_at_ms", now)
            .put("location", JSONObject().put("lat", 32.2230).put("lon", -110.9750).put("uncertainty_radius_m", 35.0))
            .put(
                "classification",
                JSONObject()
                    .put("master_group", "LOCAL_LE")
                    .put("category", "POLICE")
                    .put("label", "City Police")
                    .put(
                        "evidence_sources",
                        JSONArray().put(
                            JSONObject()
                                .put("kind", "WITNESS_REPORT")
                                .put("facet_key", "witness:point:$upperUuid")
                                .put("detail", "Synced witness echo")
                                .put("weight", 0.95)
                                .put("last_seen_ms", now)
                        )
                    )
            )
            .toString()
        KokohoHubClient.ingestThreatObjectJson(remoteJson)

        val unifiedSnap = KokohoPostureEngine.evaluate(ctx, now)
        val policeEntities = unifiedSnap.activeThreats.filter { it.agency == KokohoAgency.POLICE }
        assertEquals("1 submitted witness report + Hub echo must unify into exactly 1 POLICE entity", 1, policeEntities.size)
        val searchablePolice = KokohoPostureEngine.allSearchableThreats(ctx, now).filter { it.agency == KokohoAgency.POLICE }
        assertEquals("allSearchableThreats must also contain exactly 1 unified POLICE entity", 1, searchablePolice.size)
        assertTrue(
            searchablePolice.single().evidenceSources.any { it.facetKey == "witness:$rawUuid" }
        )
    }

    @Test
    fun suite5OntologicalEvidenceSightingsStoreDeviceDetailSearchAndEpistemicMigration() {
        val now = 1_796_540_000_000L

        // 1. Exact ontological descriptor formatting
        val tpmsDesc = KokohoSignatures.describeEvidenceOntologically(ctx, "hw:kit:tpms:FORD:3558DFB9", null, null)
        assertEquals("Ford (TPMS)", tpmsDesc.headline)
        assertEquals("Sensor 3558DFB9 · 315 MHz", tpmsDesc.subtext)
        assertTrue("Ford" in tpmsDesc.ontologyTags && "TPMS" in tpmsDesc.ontologyTags)

        val routerSnapAdvert = Advert(
            mac = "00:30:44:80:D2:F7",
            source = Advert.Source.WIFI,
            rssi = -56,
            name = "PCSD-Vehicle",
            wifi = Advert.WifiInfo(5745, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 120_000L),
            timestamp = now
        )
        val geo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        DeviceRegistry.report(
            routerSnapAdvert,
            emptyList(),
            DeviceIntel.Identity("WiFi access point", emptyList()),
            "Cradlepoint",
            null,
            geo,
            now,
            here = geo
        )
        val zebraAdvert = Advert(
            mac = "60:95:32:4B:4B:29",
            source = Advert.Source.BLE,
            rssi = -84,
            name = "DFN252103302",
            serviceUuids = listOf(Advert.uuid16(0xFE79)),
            timestamp = now
        )
        DeviceRegistry.report(
            zebraAdvert,
            emptyList(),
            DeviceIntel.Identity("Citation printer", emptyList()),
            "Zebra Technologies",
            null,
            geo,
            now,
            here = geo
        )
        val motoAdvert = Advert(
            mac = "B8:E2:8C:45:8D:6E",
            source = Advert.Source.BLE,
            rssi = -88,
            name = null,
            serviceUuids = listOf(Advert.uuid16(0xFD8E)),
            timestamp = now
        )
        DeviceRegistry.report(
            motoAdvert,
            emptyList(),
            DeviceIntel.Identity("Portable radio", emptyList()),
            "Motorola Solutions",
            null,
            geo,
            now,
            here = geo
        )

        val routerDesc = KokohoSignatures.describeEvidenceOntologically(ctx, "hw:mac:00:30:44:80:D2:F0", null, null)
        assertEquals("Cradlepoint Fleet Router · Wi-Fi name: PCSD-Vehicle", routerDesc.headline)
        assertEquals("00:30:44:80:D2:F0 (/44 group) · 5 GHz", routerDesc.subtext)

        val zebraDesc = KokohoSignatures.describeEvidenceOntologically(ctx, "hw:kit:printer:60:95:32:4B:4B:29", null, null)
        assertEquals("Zebra Citation Printer · DFN252103302", zebraDesc.headline)
        assertEquals("60:95:32:4B:4B:29 · BLE 0xFE79", zebraDesc.subtext)

        val motoDesc = KokohoSignatures.describeEvidenceOntologically(ctx, "hw:kit:radio:B8:E2:8C:45:8D:6E", null, null)
        assertEquals("Motorola Tactical Radio BLE", motoDesc.headline)
        assertEquals("B8:E2:8C:45:8D:6E · BLE 0xFD8E", motoDesc.subtext)

        val rfEntry = RadioLog.Entry(
            freqHz = 170_725_000L,
            bandLabel = "VHF Fed",
            kind = RadioWatch.Kind.PUBLIC_SAFETY_MOBILE,
            firstSeen = now - 5_000L,
            lastSeen = now,
            snrDb = 53,
            peakSnrDb = 53,
            confidence = 85,
            name = "ICE-ERO-OPS",
            trend = RadioLog.Trend.CLOSER,
            refSnrDb = 36,
            minSnrDb = 30,
            hitCount = 3,
            p25 = true,
            p25Nac = 0x301
        )
        val rfDesc = KokohoSignatures.describeEvidenceOntologically(ctx, "rf:chan:170725000:301", null, rfEntry)
        assertEquals("ICE-ERO-OPS Tactical Channel · 170.7250 MHz", rfDesc.headline)
        assertEquals("Peak 53 dB SNR · VHF", rfDesc.subtext)

        // 2. Co-moving Ford TPMS + PCSD-Vehicle router + Zebra printer -> KokohoSightingsStore, DeviceDetailActivity, KokohoSearchView
        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        KokohoSightingsStore.clearAll(ctx, synchronous = true)
        for ((idx, rssi) in listOf(-72, -62, -52, -66).withIndex()) {
            val ts = now + idx * 6_000L
            val g = DeviceRegistry.GeoSample(ts, 32.2226 + idx * 0.0002, -110.9747)
            ScanForegroundService.setLastFixForTest(gpsAt(g.lat, g.lon, ts, speedMps = 4f))
            DeviceRegistry.report(
                Advert(
                    mac = "00:30:44:80:D2:F7",
                    source = Advert.Source.WIFI,
                    rssi = rssi,
                    name = "PCSD-Vehicle",
                    wifi = Advert.WifiInfo(5745, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = ts - 300_000L),
                    timestamp = ts
                ),
                emptyList(), DeviceIntel.Identity("WiFi access point", emptyList()), "Cradlepoint", null, g, ts, here = g
            )
            DeviceRegistry.report(
                Advert(
                    mac = "60:95:32:4B:4B:29",
                    source = Advert.Source.BLE,
                    rssi = rssi - 12,
                    name = "DFN252103302",
                    serviceUuids = listOf(Advert.uuid16(0xFE79)),
                    timestamp = ts
                ),
                emptyList(), DeviceIntel.Identity("Citation printer", emptyList()), "Zebra Technologies", null, g, ts, here = g
            )
            val tpmsSnr = 40 + rssi / 2 // co-moving peak with router RSSI
            TpmsLog.observe(Tpms.Reading("FORD", "3558DFB9", 240.0, 26.0), tpmsSnr.toDouble(), ts, g.lat, g.lon)
            CoMovingTpmsTracker.recordTpmsSample(ctx, "hw:kit:tpms:FORD:3558DFB9", ts, tpmsSnr.toDouble())
            KokohoPostureEngine.evaluate(ctx, ts)
        }
        KokohoSightingsStore.flushForTest()

        val finalSnap = KokohoPostureEngine.evaluate(ctx, now + 20_000L)
        KokohoSightingsStore.flushForTest()
        val sheriffVeh = finalSnap.activeThreats.firstOrNull { it.agency == KokohoAgency.SHERIFF }
        assertNotNull("Expected Sheriff vehicle entity", sheriffVeh)

        val entitySightings = KokohoSightingsStore.sightingsForEntity(ctx, sheriffVeh!!.uuid)
        assertTrue("Expected location sightings recorded for entity", entitySightings.isNotEmpty())
        val routerSightings = KokohoSightingsStore.sightingsForFacet(ctx, "hw:mac:00:30:44:80:D2:F0")
        assertTrue("Expected location sightings recorded for Cradlepoint router facet", routerSightings.isNotEmpty())
        assertNotNull(KokohoSightingsStore.evidenceEntry(ctx, "hw:mac:00:30:44:80:D2:F0"))
        val neighbors = KokohoSightingsStore.relatedNeighborhood(ctx, sheriffVeh.uuid, maxHops = 2)
        assertTrue("Expected related neighborhood links for multi-sensor entity", neighbors.isNotEmpty())

        assertTrue(KokohoSightingsStore.searchCatalogAndSightings(ctx, listOf("cradlepoint")).isNotEmpty())
        assertTrue(KokohoSightingsStore.searchCatalogAndSightings(ctx, listOf("pcsd-vehicle")).isNotEmpty())
        assertTrue(KokohoSightingsStore.searchCatalogAndSightings(ctx, listOf("zebra")).isNotEmpty())

        // 3. DeviceDetailActivity Entity & ConstituentDevice rendering
        val entityIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${sheriffVeh.uuid}")
        val entityAct = Robolectric.buildActivity(DeviceDetailActivity::class.java, entityIntent).setup().get()
        val entityTexts = collectAllTexts(entityAct.window.decorView)
        assertTrue("Entity details must render PAST SIGHTINGS section", entityTexts.any { it.contains("PAST SIGHTINGS") })
        assertTrue("Entity details must render ontological Cradlepoint headline", entityTexts.any { it.contains("Cradlepoint Fleet Router") })
        entityAct.finish()

        val devIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "device:hw:mac:00:30:44:80:D2:F0")
        val devAct = Robolectric.buildActivity(DeviceDetailActivity::class.java, devIntent).setup().get()
        val devTexts = collectAllTexts(devAct.window.decorView)
        assertTrue("Constituent device details must render ontological classification banner", devTexts.any { it.contains("Cradlepoint Fleet Router") })
        assertTrue("Constituent device details must render PAST SIGHTINGS", devTexts.any { it.contains("PAST SIGHTINGS") })
        assertTrue("Constituent device details must render SEEN WITH section", devTexts.any { it.contains("SEEN WITH") })
        devAct.finish()

        // 4. KokohoSearchView ontological search ("Cradlepoint", "Zebra", "Ford", "TPMS")
        val hostAct = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val searchView = KokohoSearchView(hostAct)
        hostAct.setContentView(searchView.root)

        for (query in listOf("Cradlepoint", "Zebra", "Ford", "TPMS", "PCSD-Vehicle")) {
            searchView.searchInput.setText(query)
            searchView.refreshNowSynchronously()
            val summary = searchView.summaryCountView.text.toString()
            assertFalse("Search for '$query' must surface matching ontological results, got '$summary'", summary.startsWith("0 MATCHING"))
            val texts = collectAllTexts(searchView.root)
            assertTrue("Search results must never contain em-dashes or en-dashes", texts.none { '\u2014' in it || '\u2013' in it })
        }
        hostAct.finish()

        // 5. MIGRATION_V1446_EPISTEMIC_REBUILD end-to-end replay
        val staleCrash = CrashLog.file(ctx)
        staleCrash.writeText("2026-11-18T12:00:00Z  1.4.0-next.7 (1443)  Android 16\nOutOfMemoryError\n")
        assertTrue(staleCrash.exists())

        val agencyPrefs = org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(ctx)
        KokohoSignatures.recordTpmsAgentCorroboration(
            context = ctx,
            reading = Tpms.Reading("HYUNDAI", "5140D671", 230.0, 28.0),
            entityUuid = "961018ee-poison-uuid",
            agency = KokohoAgency.DHS_CBP,
            label = "Border Patrol",
            lat = 32.2226,
            lon = -110.9747,
            witnessVerified = true,
            nowMs = now - 10_000L
        )
        agencyPrefs.edit()
            .remove(KokohoPostureEngine.MIGRATION_V1446_EPISTEMIC_REBUILD)
            .commit()

        val ftDir = File(ctx.filesDir, "field_telemetry").apply { mkdirs() }
        val ftFile = File(ftDir, "field_telemetry_20261126.jsonl")
        val evalLine = JSONObject()
            .put("event", "EVAL_PASS")
            .put("ts_ms", now - 5_000L)
            .put("obs_lat", 32.2226)
            .put("obs_lon", -110.9747)
            .put(
                "raw_observations",
                JSONArray().put(
                    JSONObject()
                        .put("facet", "hw:mac:00:30:44:74:AB:80")
                        .put("modality", "WIFI_BLE_OUI")
                        .put("agency", "SHERIFF")
                        .put("label", "County Sheriff")
                        .put("ssid", "PCSD-Vehicle")
                        .put("sig_db", -58.0)
                        .put("lat", 32.2226)
                        .put("lon", -110.9747)
                        .put("flagged", true)
                        .put("tier", "TIER_A")
                        .put("adapter_source", "USB_WIFI")
                )
            )
            .toString()
        val dmNoiseLine = JSONObject()
            .put("event", "RAW_RF_PEAK")
            .put("ts_ms", now - 4_000L)
            .put("freq_hz", 408_050_000L)
            .put("snr_db", 48)
            .put("lat", 32.1700)
            .put("lon", -110.8800)
            .toString()
        ftFile.writeText("$evalLine\n$dmNoiseLine\n")

        assertTrue(KokohoPostureEngine.ensureEpistemicRebuildMigrationIfDue(ctx))
        assertFalse("Migration must be idempotent once completed", KokohoPostureEngine.ensureEpistemicRebuildMigrationIfDue(ctx))
        assertFalse("Stale crash_log.txt predating 1.4.0-next.9 must be deleted", staleCrash.exists())
        assertNull("Poisoned HYUNDAI:5140D671 TPMS clamp must be purged", KokohoSignatures.lookupVerifiedAgentTpms(ctx, "hw:kit:tpms:HYUNDAI:5140D671"))

        val rebuiltLedger = KokohoEntityLedger.getWithinRollingWindow(ctx, now, KokohoSignatures.MapTimeWindow.HEAT.windowMs)
        assertTrue("Clean PCSD-Vehicle entity must be rebuilt in ledger.db", rebuiltLedger.any { it.agency == KokohoAgency.SHERIFF })
        assertTrue("DM 408.0500 MHz noise must not enter rebuilt ledger.db", rebuiltLedger.none { it.agency == KokohoAgency.DHS_ICE })
        assertTrue(
            "Rebuilt sightings.db must contain PCSD-Vehicle Cradlepoint catalog entry",
            KokohoSightingsStore.evidenceEntry(ctx, "hw:mac:00:30:44:74:AB:80") != null
        )
    }

    @Test
    fun suite6RealNov26PulledPhoneArtifactsFullNativeJniRebuildValidation() {
        val pullDir = File("C:/Users/Kylec/.gemini/antigravity/brain/8e41e183-a902-4216-9b55-1a522665c0a1/scratch/pull_drive_1126")
        val pulledDb = File(pullDir, "kokoho.db")
        val pulledJsonl = File(pullDir, "files_field_telemetry_field_telemetry_20261126.jsonl")
        if (!pulledDb.exists() || !pulledJsonl.exists()) {
            return
        }

        // Stage real Nov 26 kokoho.db (+ WAL/SHM if present) and field_telemetry_20261126.jsonl into Robolectric app dir
        val targetDb = ctx.getDatabasePath("kokoho.db")
        targetDb.parentFile?.mkdirs()
        pulledDb.copyTo(targetDb, overwrite = true)
        for (ext in listOf("-wal", "-shm")) {
            val srcSide = File(pullDir, "databases_kokoho.db$ext")
            if (srcSide.exists()) {
                srcSide.copyTo(File(targetDb.absolutePath + ext), overwrite = true)
            }
        }
        val ftDir = File(ctx.filesDir, "field_telemetry").apply { mkdirs() }
        pulledJsonl.copyTo(File(ftDir, "field_telemetry_20261126.jsonl"), overwrite = true)

        // Seed poisoned Nov 18 961018ee HYUNDAI:5140D671 TPMS clamp + TPD witness report a4ea0d56
        KokohoSignatures.recordTpmsAgentCorroboration(
            context = ctx,
            reading = Tpms.Reading("HYUNDAI", "5140D671", 230.0, 28.0),
            entityUuid = "961018ee-0000-4000-8000-000000000001",
            agency = KokohoAgency.DHS_CBP,
            label = "Border Patrol",
            lat = 32.3390,
            lon = -110.9770,
            witnessVerified = true,
            nowMs = 1_795_000_000_000L
        )
        KokohoSignatures.saveWitnessReport(
            ctx,
            WitnessReportRecord(
                targetKey = "witness:point:a4ea0d56-1111-4222-8333-444455556666",
                entityUuid = "WITNESS:A4EA0D56-1111-4222-8333-444455556666",
                agencyCode = "POLICE",
                notes = "Passed TPD cruiser on Pantano",
                updatedAtMs = 1_795_735_186_000L,
                status = "PENDING",
                reportKind = "LE",
                subjectKind = "VEHICLE",
                lat = 32.1992,
                lon = -110.8411
            ),
            syncRemote = false
        )

        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE)
            .edit()
            .remove(KokohoPostureEngine.MIGRATION_V1446_EPISTEMIC_REBUILD)
            .commit()

        assertTrue(KokohoPostureEngine.ensureEpistemicRebuildMigrationIfDue(ctx))

        // 1. Poisoned Nov 18 HYUNDAI:5140D671 clamp purged and zero false CBP Hyundai alerts in rebuilt ledger
        assertNull(KokohoSignatures.lookupVerifiedAgentTpms(ctx, "hw:kit:tpms:HYUNDAI:5140D671"))
        val rebuilt = KokohoEntityLedger.getWithinRollingWindow(ctx, 1_795_736_000_000L, KokohoSignatures.MapTimeWindow.HEAT.windowMs)
        assertTrue(
            "Solo HYUNDAI:5140D671 ping on Nov 26 must not produce a CBP ledger entity",
            rebuilt.none { t -> t.agency == KokohoAgency.DHS_CBP && t.evidenceSources.any { it.facetKey.contains("5140D671") } }
        )

        // 2. Zero CBP Meraki facility AP leaks and zero retail STORE3652/88:BC:AC alerts
        assertTrue(
            "Unverified CBP_Home / CBP_GUEST_M Meraki facility APs must stay suppressed from ledger",
            rebuilt.none { t -> t.whatCode.equals("FACILITY", true) }
        )
        assertTrue(
            "Retail STORE3652 / 88:BC:AC cluster must stay suppressed",
            rebuilt.none { t -> t.evidenceSources.any { it.facetKey.contains("88:BC:AC", true) } }
        )

        // 3. Rebuilt PCSD-Vehicle + TPD witness + ICE FO sightings & ontological search work end-to-end
        assertTrue("Rebuilt Nov 26 ledger must include PCSD Sheriff vehicle", rebuilt.any { it.agency == KokohoAgency.SHERIFF })
        val tpdRows = rebuilt.filter { it.agency == KokohoAgency.POLICE && it.evidenceSources.any { b -> b.facetKey.contains("a4ea0d56", true) } }
        assertEquals("TPD witness report must unify into at most 1 entity", 1, tpdRows.size)
        assertTrue(
            "KokohoSightingsStore must populate rich ontological Cradlepoint catalog entries from Nov 26 drive",
            KokohoSightingsStore.searchCatalogAndSightings(ctx, listOf("cradlepoint")).isNotEmpty()
        )
    }
}
