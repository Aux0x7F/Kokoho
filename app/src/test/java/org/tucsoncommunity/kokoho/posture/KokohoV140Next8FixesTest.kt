package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.location.Location
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.KokohoApp
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.Category
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.detect.Hit
import org.tucsoncommunity.kokoho.esp.HeardBy
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.sdr.SdrRadio
import org.tucsoncommunity.kokoho.sdr.Tpms
import org.tucsoncommunity.kokoho.sdr.TpmsLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.MapEngine
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.usb.Rtl8814auMonitor
import org.tucsoncommunity.kokoho.usb.Rtl8822buMonitor
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoV140Next8FixesTest {

    private lateinit var ctx: Context

    private fun clearHeardBy() {
        HeardBy.esp.clear()
        HeardBy.usb.clear()
        HeardBy.usbBt.clear()
        HeardBy.phone.clear()
        HeardBy.peer.clear()
        HeardBy.peerBluetooth.clear()
        HeardBy.peerMesh.clear()
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("kokoho_hub_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, "witness_photos").deleteRecursively()
        File(ctx.filesDir, "field_telemetry").deleteRecursively()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoReferenceTables.clearAircraftDeltaForTest()
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        RadioLog.clear()
        TpmsLog.clear()
        clearHeardBy()
        SdrRadio.p25ScreenOpen = false
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
    }

    @After
    fun tearDown() {
        SdrRadio.p25ScreenOpen = false
        ScanForegroundService.setLastFixForTest(null)
        KokohoReferenceTables.clearAircraftDeltaForTest()
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        DeviceRegistry.clear()
        RadioLog.clear()
        TpmsLog.clear()
        clearHeardBy()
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
    fun suite1WitnessPhotoStreamingMigrationAndLazyResolutionAvoidsOom() {
        // Build a valid PNG data URL plus padding > 120 KB to trigger streaming JsonReader migration
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(20, 90, 180))
        }
        val pngBytes = ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        val validPngDataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes)
        val largeInlinePhoto2 = "data:image/jpeg;base64," + "A".repeat(120_000)

        val legacyRawJson = JSONArray().put(
            JSONObject()
                .put("targetKey", "entity-oom-1")
                .put("entityUuid", "entity-oom-1")
                .put("agencyCode", "DHS_CBP")
                .put("vehicleMake", "Ford")
                .put("vehicleModel", "F-150")
                .put("notes", "Field photo migration test")
                .put("photoDataUrl", validPngDataUrl)
                .put("photoDataUrls", JSONArray().put(validPngDataUrl).put(largeInlinePhoto2))
                .put("updatedAtMs", 1_796_100_000_000L)
                .put("status", "APPROVED")
                .put("reportKind", "LE")
                .put("subjectKind", "VEHICLE")
        ).toString()
        assertTrue("Legacy JSON must exceed 100 KB threshold", legacyRawJson.length > 100_000)

        val posturePrefs = ctx.getSharedPreferences("kokoho_agency_prefs", Context.MODE_PRIVATE)
        posturePrefs.edit().putString("witness_reports_json", legacyRawJson).commit()
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()

        // Trigger streaming JsonReader migration into kokoho_v2.db user_reports in ensureLoaded(ctx)
        KokohoSignatures.ensureLoaded(ctx)

        assertFalse("Legacy SharedPreferences witness_reports_json must be removed after v2 migration", posturePrefs.contains("witness_reports_json"))
        val v2Db = KokohoDatabaseV2.getDatabase(ctx)
        assertNotNull(v2Db)
        val storedPayloadJson = v2Db!!.rawQuery("SELECT payload_json FROM user_reports WHERE target_key = 'entity-oom-1'", null).use { c ->
            assertTrue(c.moveToFirst())
            c.getString(0)
        }
        assertTrue("Migrated user_reports payload_json must be < 50 KB, got ${storedPayloadJson.length}", storedPayloadJson.length in 10..49_999)
        assertFalse("Migrated payload_json must not retain inline data:image strings", storedPayloadJson.contains("data:image"))
        assertTrue("Migrated payload_json must store file:witness_photos/<sha256>.dat refs", storedPayloadJson.contains("file:witness_photos/"))

        val photoDir = File(ctx.filesDir, "witness_photos")
        val datFiles = photoDir.listFiles { f -> f.name.endsWith(".dat") }.orEmpty()
        assertEquals("Both distinct inline photos must spill to .dat files", 2, datFiles.size)

        val migrated = KokohoSignatures.getWitnessReport(ctx, "entity-oom-1")
        assertNotNull(migrated)
        assertTrue(migrated!!.photoDataUrl!!.startsWith("file:witness_photos/"))
        assertEquals(2, migrated.allPhotos().size)
        assertTrue(migrated.allPhotos().all { it.startsWith("file:witness_photos/") })

        // Lazy resolution for UI & Hub upload
        assertEquals(validPngDataUrl, KokohoSignatures.resolveWitnessPhotoDataUrl(ctx, migrated.photoDataUrl))
        assertEquals(largeInlinePhoto2, KokohoSignatures.resolveWitnessPhotoDataUrl(ctx, migrated.photoDataUrls!![1]))

        val avatarBmp = KokohoViews.renderAgentAvatarBitmap(ctx, "entity-oom-1", migrated.photoDataUrl, 48)
        assertNotNull("UI avatar decoder must lazily resolve file:witness_photos/ ref", avatarBmp)
        assertEquals(Color.rgb(20, 90, 180), avatarBmp.getPixel(24, 24))

        val uploadPayload = KokohoHubClient.serializeWitnessReportJson(migrated, ctx)
        assertTrue("Hub upload payload must lazily restore data:image/png;base64,...", uploadPayload.contains(validPngDataUrl))
        assertTrue("Hub upload payload must lazily restore second photo", uploadPayload.contains(largeInlinePhoto2))
    }

    @Test
    fun suite2SdrP25DefaultOffMigrationUsb5GhzHopRotationAndProvenance() {
        // 1. P25Hunt Default OFF + one-time migration clearing stale default-on sdr_p25
        val mainPrefs = ctx.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE)
        mainPrefs.edit()
            .putBoolean("sdr_p25", true)
            .remove(Prefs.KEY_SDR_P25_DEFAULT_OFF_V1408)
            .commit()

        assertFalse("One-time v1.4.0-next.8 migration must clear stale default-on sdr_p25", Prefs.sdrP25(ctx))
        assertTrue(mainPrefs.getBoolean(Prefs.KEY_SDR_P25_DEFAULT_OFF_V1408, false))
        assertTrue("Ground RadioWatch sweep must remain ON", Prefs.sdrSweep(ctx))

        SdrRadio.modes = buildSet {
            if (Prefs.sdrSweep(ctx)) add(SdrRadio.Mode.SWEEP)
            if (Prefs.sdrP25(ctx)) add(SdrRadio.Mode.P25)
            if (Prefs.sdrAdsb(ctx)) add(SdrRadio.Mode.ADSB)
            if (Prefs.sdrPager(ctx)) add(SdrRadio.Mode.PAGER)
        }
        assertFalse(SdrRadio.Mode.P25 in SdrRadio.activeModesForTest)
        assertTrue(SdrRadio.Mode.SWEEP in SdrRadio.activeModesForTest)

        // Manual opt-in in Settings still works after migration
        Prefs.setSdrP25(ctx, true)
        assertTrue("Manual opt-in after migration must persist", Prefs.sdrP25(ctx))
        Prefs.setSdrP25(ctx, false)
        assertFalse(Prefs.sdrP25(ctx))

        // Opening P25Activity temporarily activates Mode.P25 without mutating saved setting
        SdrRadio.modes = setOf(SdrRadio.Mode.SWEEP)
        SdrRadio.p25ScreenOpen = true
        assertTrue("Mode.P25 must activate while P25Activity is open", SdrRadio.Mode.P25 in SdrRadio.activeModesForTest)
        SdrRadio.p25ScreenOpen = false
        assertFalse("Mode.P25 must deactivate when P25Activity closes", SdrRadio.Mode.P25 in SdrRadio.activeModesForTest)

        // 2. USB Wi-Fi DFS-free 22-channel mobile hop cycle & 180 ms 5 GHz dwell
        val mobileHop = Rtl8822buMonitor.hopCycle(0).toList()
        assertEquals(22, mobileHop.size)
        assertTrue("No DFS radar channels 52..144 allowed in mobile hop cycle", mobileHop.none { it in 52..144 })
        assertEquals(
            listOf(36, 40, 44, 48, 149, 153, 157, 161, 165),
            mobileHop.filter { it > 14 }
        )
        assertEquals(125L, Rtl8814auMonitor.dwellMsForChannel(1))
        assertEquals(125L, Rtl8814auMonitor.dwellMsForChannel(11))
        assertEquals(180L, Rtl8814auMonitor.dwellMsForChannel(36))
        assertEquals(180L, Rtl8814auMonitor.dwellMsForChannel(149))

        // 3. 180-deg ALL_WAYS default rotation
        mainPrefs.edit().clear().commit()
        assertEquals(Prefs.Rotation.ALL_WAYS, Prefs.rotation(ctx))
        val rotActivity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        KokohoApp().applyOrientation(rotActivity)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_FULL_USER, rotActivity.requestedOrientation)

        // 4. Non-flattened provenance telemetry (adapter_source, uptime_ms, epoch_id)
        val now = 1_796_200_050_000L
        val expectedEpoch = now / 10_000L
        val usbMac = "00:30:44:74:AB:83"
        HeardBy.usb.mark(usbMac, now)
        ScanForegroundService.setLastFixForTest(gpsAt(32.2226, -110.9747, now))
        val geo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        DeviceRegistry.report(
            Advert(
                mac = usbMac,
                source = Advert.Source.WIFI,
                rssi = -54,
                name = "PCSD-Vehicle",
                wifi = Advert.WifiInfo(5745, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 95_000L),
                timestamp = now
            ),
            emptyList(), idWifi, "Cradlepoint", null, geo, now, here = geo
        )

        val snap = KokohoPostureEngine.evaluate(ctx, now)
        val rawObs = KokohoPostureEngine.latestRawObservationsForTest()
        val usbCand = rawObs.firstOrNull { it.facetKey == "hw:mac:00:30:44:74:AB:80" }
        assertNotNull("Expected normalized /44 Cradlepoint observation", usbCand)
        assertEquals("USB_WIFI", usbCand!!.adapterSource)
        assertEquals(95_000L, usbCand.uptimeMs)
        assertEquals(expectedEpoch, usbCand.epochId)
        assertEquals("USB_WIFI RSSI -54 dBm must normalize by -10 dB to -64 dBm", -64.0, usbCand.signalDb, 0.01)

        val graphObs = KokohoGraphBridge.lastIngestedBatchForTest.firstOrNull { it.emitterKey == "hw:mac:00:30:44:74:AB:83" }
        assertNotNull(graphObs)
        assertEquals("USB_WIFI", graphObs!!.adapterSource)
        assertEquals(expectedEpoch, graphObs.epochId)
        assertEquals(-64, graphObs.rssiDbm)

        // Verify FieldTelemetryLogger JSONL output & Hub sensor publish payload
        FieldTelemetryLogger.setEnabled(ctx, true)
        FieldTelemetryLogger.recordEvaluationPass(ctx, now, gpsAt(32.2226, -110.9747, now), rawObs, snap.activeThreats)
        Thread.sleep(120L)
        val telemetryFiles = File(ctx.filesDir, "field_telemetry").listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty()
        assertTrue("Expected field_telemetry_*.jsonl file", telemetryFiles.isNotEmpty())
        val evalLine = telemetryFiles.flatMap { it.readLines() }.first { it.contains("EVAL_PASS") }
        val evalJson = JSONObject(evalLine)
        val loggedObs = evalJson.getJSONArray("raw_observations").getJSONObject(0)
        assertEquals("USB_WIFI", loggedObs.getString("adapter_source"))
        assertEquals(95_000L, loggedObs.getLong("uptime_ms"))
        assertEquals(expectedEpoch, loggedObs.getLong("epoch_id"))

        KokohoSignatures.setAuxnetEnabled(ctx, true)
        KokohoHubClient.setSensorContributor(ctx, true, "tucson-sector-1", "test-key")
        KokohoSignatures.setSharingActive(ctx, true)
        KokohoHubClient.publishSensorReportIfEnabled(
            context = ctx,
            lat = 32.2226,
            lon = -110.9747,
            snrDb = usbCand.signalDb,
            modality = usbCand.modality,
            primaryFacet = usbCand.facetKey,
            additionalFacets = emptyList(),
            agency = usbCand.agency,
            label = usbCand.label,
            propagationClass = usbCand.propClass,
            adapterSource = usbCand.adapterSource,
            obsTimestampMs = now
        )
        val hubJson = JSONObject(KokohoHubClient.lastPublishedSensorPayloadJsonForTest!!)
        assertEquals("USB_WIFI", hubJson.getString("adapter_source"))
        assertEquals(expectedEpoch, hubJson.getLong("epoch_id"))
    }

    @Test
    fun suite3FacilityWallChassisSpecificityCradlepoint44AircraftMakeModelAndSatelliteStyle() {
        val now = 1_796_300_000_000L
        ScanForegroundService.setLastFixForTest(gpsAt(32.1850, -110.9550, now))
        val geo = DeviceRegistry.GeoSample(now, 32.1850, -110.9550)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())

        // 1. CBP_Home (long 72h uptime) + Open [ESS] CBP_GUEST_M + colocated Ford TPMS -> FACILITY without TPMS fusion
        DeviceRegistry.report(
            Advert(
                mac = "74:90:BC:52:A4:01",
                source = Advert.Source.WIFI,
                rssi = -58,
                name = "CBP_Home",
                wifi = Advert.WifiInfo(2412, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 72L * 3_600_000L),
                timestamp = now
            ),
            emptyList(), idWifi, "Cisco", null, geo, now, here = geo
        )
        val geo2 = DeviceRegistry.GeoSample(now, 32.3418, -110.9768)
        DeviceRegistry.report(
            Advert(
                mac = "EA:CB:BC:8B:07:02",
                source = Advert.Source.WIFI,
                rssi = -61,
                name = "CBP_GUEST_M",
                wifi = Advert.WifiInfo(5180, "[ESS]", null, emptyList(), client = false, upSince = now - 96L * 3_600_000L),
                timestamp = now
            ),
            emptyList(), idWifi, "Cisco", null, geo2, now, here = geo2
        )
        TpmsLog.observe(Tpms.Reading("Ford", "FD001122", 240.0, 29.0), 26.0, now, 32.1850, -110.9550)

        val facilitySnaps = DeviceRegistry.snapshot(now)
        assertFalse(
            "Explicit agency SSIDs and attested facility subblocks must never be suppressed as commercial routers",
            KokohoSignatures.isStationaryOrCommercialRouterGroup(facilitySnaps, ctx)
        )

        val snap = KokohoPostureEngine.evaluate(ctx, now)
        val facilities = snap.mapThreats.filter { it.whatCode == "FACILITY" }
        assertEquals("Unverified CBP_Home and CBP_GUEST_M facility APs must be suppressed from map", 0, facilities.size)
        assertTrue(
            "Colocated street Ford TPMS must never conflate with suppressed CBP facility APs into a CBP vehicle",
            snap.mapThreats.none { it.agency == KokohoAgency.DHS_CBP }
        )

        // Verify single-observer weak USB_WIFI plug-in + receding drive shifts PCSD into northern half-annulus (not van stall)
        val tVan = now + 20_000L
        val vanLoc = DeviceRegistry.GeoSample(tVan, 32.340312, -110.976437)
        ScanForegroundService.setLastFixForTest(gpsAt(32.340312, -110.976437, tVan))
        org.tucsoncommunity.kokoho.esp.HeardBy.usb.mark("00:30:44:74:AD:39", tVan)
        DeviceRegistry.report(
            Advert(
                mac = "00:30:44:74:AD:39",
                source = Advert.Source.WIFI,
                rssi = -80,
                name = "PCSD-Vehicle",
                wifi = Advert.WifiInfo(2412, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = tVan - 3_600_000L),
                timestamp = tVan
            ),
            emptyList(), idWifi, "Cradlepoint", null, vanLoc, tVan, here = vanLoc
        )
        val snapVan = KokohoPostureEngine.evaluate(ctx, tVan)
        val pcsdAtVan = snapVan.mapThreats.first { it.agency == KokohoAgency.SHERIFF }
        assertTrue(
            "Weak USB_WIFI plug-in (-80 raw / -90 norm) must get >= 250m honest uncertainty halo, got ${pcsdAtVan.uncertaintyRadiusM}",
            pcsdAtVan.uncertaintyRadiusM >= 250
        )

        val tIna = tVan + 180_000L
        val inaLoc = DeviceRegistry.GeoSample(tIna, 32.337611, -110.977468)
        ScanForegroundService.setLastFixForTest(gpsAt(32.337611, -110.977468, tIna))
        org.tucsoncommunity.kokoho.esp.HeardBy.usb.mark("00:30:44:74:AD:37", tIna)
        DeviceRegistry.report(
            Advert(
                mac = "00:30:44:74:AD:37",
                source = Advert.Source.WIFI,
                rssi = -92,
                name = "IBR1700-d36",
                wifi = Advert.WifiInfo(2412, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = tVan - 3_600_000L),
                timestamp = tIna
            ),
            emptyList(), idWifi, "Cradlepoint", null, inaLoc, tIna, here = inaLoc
        )
        val snapIna = KokohoPostureEngine.evaluate(ctx, tIna)
        val pcsdShifted = snapIna.mapThreats.first { it.agency == KokohoAgency.SHERIFF }
        assertTrue(
            "Polar half-annulus solver must push PCSD north of 32.340312 van plug-in spot, got ${pcsdShifted.lat}",
            (pcsdShifted.lat ?: 0.0) > 32.3412
        )
        assertTrue(
            "Half-annulus PCSD circle must remain wide (>= 200m), got ${pcsdShifted.uncertaintyRadiusM}",
            pcsdShifted.uncertaintyRadiusM >= 200
        )

        // 2. Chassis specificity (<AgencyShort>: Equipped <Make> / Equipped <Make>, always PCSD)
        fun sampleVehicle(agency: KokohoAgency, facetKey: String, detail: String): EvaluatedThreat = EvaluatedThreat(
            uuid = "veh-${agency.id}-${detail.hashCode()}",
            trackUuid = "veh-${agency.id}",
            agency = agency,
            label = agency.friendlyLabel,
            posture = PostureColor.ORANGE,
            overallConfidence = 88,
            classificationConfidence = 90,
            spatialConfidence = 86,
            estimatedDistanceM = 90,
            uncertaintyRadiusM = 45,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = detail,
            evidenceSources = listOf(EvidenceBadge("TPMS_CHASSIS", facetKey, detail, 0.85, now)),
            updatedAtMs = now,
            lat = 32.22,
            lon = -110.97,
            whatCode = "EQUIPPED_VEHICLE"
        )
        assertEquals("CBP: Equipped Ford Vehicle", KokohoSignatures.formatHighestOrderTitle(sampleVehicle(KokohoAgency.DHS_CBP, "hw:kit:tpms:ford:112233", "Vehicle TPMS Ford 112233")))
        assertEquals("CBP: Equipped Hyundai Vehicle", KokohoSignatures.formatHighestOrderTitle(sampleVehicle(KokohoAgency.DHS_CBP, "hw:kit:tpms:hyundai:889900", "HYUNDAI_VDO 8899")))
        assertEquals("Sheriff: Equipped Ford Vehicle", KokohoSignatures.formatHighestOrderTitle(sampleVehicle(KokohoAgency.COUNTY_SHERIFF, "hw:kit:tpms:ford:445566", "Vehicle TPMS Ford 445566")))
        assertEquals("PCSD: Equipped Ford Vehicle", KokohoSignatures.formatHighestOrderTitle(sampleVehicle(KokohoAgency.COUNTY_SHERIFF, "hw:kit:tpms:ford:445566", "PCSD Vehicle TPMS Ford 445566")))
        assertEquals("Equipped Ford Vehicle", KokohoSignatures.formatHighestOrderTitle(sampleVehicle(KokohoAgency.SUSPICIOUS, "hw:kit:tpms:ford:778899", "Vehicle TPMS Ford 778899")))

        // 3. Cradlepoint /44 grouping (:36..:39 + 06:30:44 -> 00:30:44:74:AD:30)
        assertEquals("00:30:44:74:AD:30", KokohoSignatures.routerRadioGroupKey("00:30:44:74:AD:36"))
        assertEquals("00:30:44:74:AD:30", KokohoSignatures.routerRadioGroupKey("00:30:44:74:AD:37"))
        assertEquals("00:30:44:74:AD:30", KokohoSignatures.routerRadioGroupKey("00:30:44:74:AD:39"))
        assertEquals("00:30:44:74:AD:30", KokohoSignatures.routerRadioGroupKey("06:30:44:74:AD:39"))

        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        ScanForegroundService.setLastFixForTest(gpsAt(32.2226, -110.9747, now))
        val pcsdGeo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        for ((mac, ssid) in listOf(
            "00:30:44:74:AD:37" to "IBR1700-d36",
            "00:30:44:74:AD:39" to "PCSD-Vehicle",
            "06:30:44:74:AD:39" to ""
        )) {
            DeviceRegistry.report(
                Advert(mac, Advert.Source.WIFI, -58, ssid, timestamp = now),
                emptyList(), idWifi, "Cradlepoint", null, pcsdGeo, now, here = pcsdGeo
            )
        }
        val pcsdSnap = KokohoPostureEngine.evaluate(ctx, now)
        val sheriffUnits = pcsdSnap.mapThreats.filter { it.agency == KokohoAgency.SHERIFF }
        assertEquals("Sibling /44 Cradlepoint VAPs must unify into 1 PCSD unit", 1, sheriffUnits.size)
        assertEquals("00:30:44:74:AD:30", sheriffUnits.single().hardwareIdentifier)

        // 4. WatchGuard 00:01:21: (CBCAlohaMobile) and legacy mis-typed facility EQUIPPED_VEHICLE suppression
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:01:21:AA:BB:CC", "CBCAlohaMobile"))
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "u-wg",
                hwRaw = "00:01:21:AA:BB:CC",
                summaryRaw = "CBCAlohaMobile",
                whatCode = "EQUIPPED_VEHICLE"
            )
        )
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "u-leg-fac",
                hwRaw = "F6:55:A8:52:2C:01",
                summaryRaw = "DHS CBP Unit",
                whatCode = "EQUIPPED_VEHICLE"
            )
        )
        assertTrue(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "u-unverified-fac",
                hwRaw = "F6:55:A8:52:2C:01",
                summaryRaw = "CBP Facility",
                whatCode = "FACILITY"
            )
        )
        assertFalse(
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "u-verified-fac",
                hwRaw = "F6:55:A8:52:2C:01",
                summaryRaw = "CBP Facility",
                extraText = "WITNESS_REPORT witness:u-verified-fac",
                whatCode = "FACILITY"
            )
        )

        // 5. Structured Aircraft (make, model) lookup + /v1/aircraft/delta overlay + Observation propagation
        assertEquals("Airbus Helicopters" to "H125 / AS350B3", KokohoReferenceTables.resolveIcaoTypeMakeModel("AS50"))
        assertEquals("Bell" to "429 GlobalRanger", KokohoReferenceTables.resolveIcaoTypeMakeModel("B429"))
        assertEquals("Pilatus" to "PC-12", KokohoReferenceTables.resolveIcaoTypeMakeModel("PC12"))
        assertEquals("Sikorsky" to "UH-60 Black Hawk", KokohoReferenceTables.resolveIcaoTypeMakeModel("H60"))
        assertEquals("De Havilland Canada" to "Dash 8-300", KokohoReferenceTables.resolveIcaoTypeMakeModel("DH8C"))
        assertEquals("Beechcraft" to "Super King Air 350", KokohoReferenceTables.resolveIcaoTypeMakeModel("B350"))
        assertEquals("General Atomics" to "MQ-9 Reaper", KokohoReferenceTables.resolveIcaoTypeMakeModel("Q9"))

        val deltaJson = """
            {
              "server_time_ms": $now,
              "records": [
                {
                  "icao_hex": "A4F999",
                  "tail": "N849BP",
                  "icao_type": "AS50",
                  "agency_code": "DHS_AMO",
                  "disposition": "LE",
                  "owner": "US CUSTOMS AND BORDER PROTECTION",
                  "updated_at_ms": $now
                }
              ]
            }
        """.trimIndent()
        val (appliedCount, _) = KokohoHubClient.parseAndApplyAircraftDeltaJson(deltaJson)
        assertEquals(1, appliedCount)
        val deltaRef = KokohoReferenceTables.lookupAircraft("A4F999")
        assertNotNull(deltaRef)
        assertEquals("Airbus Helicopters", deltaRef!!.make)
        assertEquals("H125 / AS350B3", deltaRef.model)

        KokohoSignatures.setAuxnetEnabled(ctx, true)
        KokohoHubClient.ingestThreatObjectJson(
            """
            {
              "uuid": "${KokohoPostureEngine.deterministicUuidV5("adsb:icao:A4F999")}",
              "track_uuid": "trk-a4f999",
              "updated_at_ms": $now,
              "confidence": {"overall": 0.94, "classification": 0.95, "spatial": 0.96, "temporal_freshness": 1.0},
              "location": {"lat": 32.2280, "lon": -110.9710, "uncertainty_radius_m": 25.0, "altitude_ft": 4100, "propagation_class": "AIRBORNE"},
              "classification": {
                "master_group": "DHS",
                "category": "DHS_AMO",
                "label": "DHS Air N849BP",
                "recurrence_summary": "ADS-B Helicopter",
                "evidence_sources": [{"kind": "ADSB_AIR", "facet_key": "adsb:icao:A4F999", "detail": "N849BP", "weight": 0.95, "last_seen_ms": $now}]
              },
              "what_code": "HELICOPTER"
            }
            """.trimIndent()
        )
        val airSnap = KokohoPostureEngine.evaluate(ctx, now)
        val airThreat = airSnap.mapThreats.firstOrNull { it.aircraftHex == "A4F999" }
        assertNotNull(airThreat)
        assertEquals("Airbus Helicopters", airThreat!!.derivedCard?.derivedMake)
        assertEquals("H125 / AS350B3", airThreat.derivedCard?.derivedModel)
        val airGraphObs = KokohoGraphBridge.lastIngestedBatchForTest.firstOrNull { it.emitterKey == "adsb:icao:A4F999" }
        assertNotNull(airGraphObs)
        assertEquals("N849BP", airGraphObs!!.aircraftTail)
        assertEquals("AS50", airGraphObs.aircraftIcaoType)
        assertEquals("Airbus Helicopters", airGraphObs.aircraftMake)
        assertEquals("H125 / AS350B3", airGraphObs.aircraftModel)

        // 6. Satellite style switch clears stale sprite cache & synchronously redraws cached tracks/planes/trails
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val fakeEngine = FakeMapEngine(activity)
        val rfMap = RfMap(activity, fakeEngine)
        rfMap.loadStyle(dark = false) {}

        val nowWall = System.currentTimeMillis()
        val cachedTrack = KokohoHubClient.RemoteFlightTrack(
            trackUuid = "trk-1",
            entityUuid = "ent-air-1",
            category = "DHS_AMO",
            label = "N849BP",
            startedAtMs = nowWall - 120_000L,
            endedAtMs = nowWall,
            avgVelocityMps = 48.0,
            simplifiedPolyline = listOf(
                listOf(32.2200, -110.9750, (nowWall - 120_000L).toDouble()),
                listOf(32.2250, -110.9700, (nowWall - 60_000L).toDouble()),
                listOf(32.2300, -110.9650, nowWall.toDouble())
            )
        )
        val droneTrail = PoliceAircraft.LocalDroneTrail(
            entityUuid = "ent-drone-1",
            agencyId = "DRONE",
            label = "Skydio X10",
            points = listOf(32.2210 to -110.9720, 32.2225 to -110.9710),
            endedAtMs = nowWall
        )
        val seenPlane = PoliceAircraft.Seen(
            plane = PoliceAircraft.Plane("A4F999", "N849BP", "N849BP", "AS50", "CBP", 32.2300, -110.9650, 4200, 90.0, 45.0, false),
            hit = Hit(Category.AIRCRAFT, "DHS Air Helicopter", 92, "N849BP", "ADS-B")
        )
        val dummyBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        rfMap.seedCustomBadgeForTest("stale-custom-puck", dummyBmp)
        assertTrue(rfMap.hasBadgeBitmapForTest("stale-custom-puck"))
        rfMap.seedCachedAirStateForTest(
            tracks = mapOf("ent-air-1" to cachedTrack),
            selectedUuid = "ent-air-1",
            selectedRecord = cachedTrack,
            localDroneTrails = mapOf("ent-drone-1" to droneTrail),
            seenPlanes = mapOf("A4F999" to seenPlane)
        )

        // Simulate switching from Vector to Satellite (new style drops sources)
        fakeEngine.simulateNewStyleReload()
        rfMap.loadStyle(dark = true) {}

        assertFalse("Custom badge cache must clear on style rebuild so pucks re-register cleanly", rfMap.hasBadgeBitmapForTest("stale-custom-puck"))
        assertTrue("Standard agency pucks must re-register onto new Satellite/Vector style", fakeEngine.images.isNotEmpty())
        val flightTracksGeo = JSONObject(fakeEngine.sourceData["rf-flight-tracks"] ?: """{"features":[]}""").getJSONArray("features")
        assertEquals("Both cached flight track and local drone trail must restore synchronously", 2, flightTracksGeo.length())
        val selectedTraceGeo = JSONObject(fakeEngine.sourceData["rf-trace"] ?: """{"features":[]}""").getJSONArray("features")
        assertTrue("Selected flight track must restore synchronously onto rf-trace", selectedTraceGeo.length() >= 1)
        val planesGeo = JSONObject(fakeEngine.sourceData["rf-aircraft"] ?: """{"features":[]}""").getJSONArray("features")
        assertEquals("Cached aircraft pucks must restore synchronously onto rf-aircraft", 1, planesGeo.length())
    }

    @Test
    fun suite4HubSelfEchoDedupPeerParallaxCovarianceIntersectionAndUsbPeakCpaGuard() {
        val now = 1_796_400_000_000L
        KokohoSignatures.setAuxnetEnabled(ctx, true)
        ScanForegroundService.setLastFixForTest(gpsAt(32.2226, -110.9747, now))
        val geo = DeviceRegistry.GeoSample(now, 32.2226, -110.9747)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())

        // Local PCSD Cradlepoint at (32.2226, -110.9747)
        DeviceRegistry.report(
            Advert("00:30:44:74:AD:37", Advert.Source.WIFI, -62, "PCSD-Vehicle", timestamp = now),
            emptyList(), idWifi, "Cradlepoint", null, geo, now, here = geo
        )

        // 1. Single-observer Hub self-echo (external_observer_count = 0, different remote UUID, sibling :39 MAC)
        KokohoHubClient.ingestThreatObjectJson(
            """
            {
              "uuid": "remote-self-echo-uuid",
              "track_uuid": "remote-self-echo-uuid",
              "updated_at_ms": $now,
              "confidence": {"overall": 0.72, "classification": 0.88, "spatial": 0.58, "temporal_freshness": 1.0},
              "location": {"lat": 32.2260, "lon": -110.9790, "uncertainty_radius_m": 420.0, "propagation_class": "GROUND_DIRECT"},
              "classification": {
                "master_group": "OTHER",
                "category": "SHERIFF",
                "label": "PCSD Fleet Router",
                "recurrence_summary": "PCSD Fleet Router",
                "evidence_sources": [{"kind": "WIFI_BLE_OUI", "facet_key": "hw:mac:00:30:44:74:AD:39", "detail": "PCSD", "weight": 0.8, "last_seen_ms": $now}]
              },
              "external_observer_count": 0,
              "observer_count": 1,
              "what_code": "EQUIPPED_VEHICLE"
            }
            """.trimIndent()
        )

        val selfEchoSnap = KokohoPostureEngine.evaluate(ctx, now)
        val sheriffSelfEcho = selfEchoSnap.mapThreats.filter { it.agency == KokohoAgency.SHERIFF }
        assertEquals("Single-observer Hub self-echo must produce ZERO duplicate circles", 1, sheriffSelfEcho.size)
        val localOnlyUnit = sheriffSelfEcho.single()
        val localBeforeSigma = localOnlyUnit.uncertaintyRadiusM
        assertEquals(32.2226, localOnlyUnit.lat!!, 0.0005)

        // 2. Peer observer joins (external_observer_count = 1, tighter peer sigma = 30m at parallax anchor 32.2232, -110.9740)
        KokohoHubClient.clearCachedObjects()
        val stateWithCheckpointJson = """
            {
              "seq": 42,
              "server_time_ms": ${now + 2_000L},
              "active_objects": [],
              "checkpoints": [
                {
                  "checkpoint_id": "cp-pcsd-42",
                  "entity_uuid": "hub-checkpoint-pcsd",
                  "epoch_id": ${(now + 2_000L) / 10_000L},
                  "what_code": "EQUIPPED_VEHICLE",
                  "agency_code": "SHERIFF",
                  "display_title": "PCSD: Equipped Ford",
                  "lat": 32.2232,
                  "lon": -110.9740,
                  "sigma_m": 30.0,
                  "observer_count": 2,
                  "external_observer_count": 1,
                  "primary_facet_key": "hw:mac:00:30:44:74:AD:39",
                  "facets": ["hw:mac:00:30:44:74:AD:39"],
                  "active_plate": "AZ G-9912",
                  "updated_at_ms": ${now + 2_000L}
                }
              ]
            }
        """.trimIndent()
        assertNotNull(KokohoHubClient.ingestStateSnapshotJson(ctx, stateWithCheckpointJson))
        assertEquals(1, KokohoHubClient.cachedCheckpoints().size)

        val peerSnap = KokohoPostureEngine.evaluate(ctx, now + 2_000L)
        val sheriffPeer = peerSnap.mapThreats.filter { it.agency == KokohoAgency.SHERIFF }
        assertEquals("Peer checkpoint must unify into the single local entity (0 duplicates)", 1, sheriffPeer.size)
        val fusedUnit = sheriffPeer.single()
        assertTrue(
            "1/sigma^2 Covariance Intersection must tighten uncertainty (${fusedUnit.uncertaintyRadiusM}m < $localBeforeSigma m and <= 30m)",
            fusedUnit.uncertaintyRadiusM <= 30 && fusedUnit.uncertaintyRadiusM < localBeforeSigma
        )
        assertTrue("Centroid must pull toward peer parallax anchor", fusedUnit.lat!! > 32.2227)
        assertEquals("AZ G-9912", fusedUnit.activePlate)

        // 3. USB_WIFI -10 dB gain normalization + Peak-CPA anti-drift lock on stationary ground emitter
        DeviceRegistry.clear()
        KokohoHubClient.clearCachedObjects()
        KokohoPostureEngine.clearLocalState()
        clearHeardBy()

        val cpaLat = 32.2226
        val cpaLon = -110.9747
        val cpaMac = "00:30:44:B3:E7:12"
        HeardBy.usb.mark(cpaMac, now + 10_000L)
        ScanForegroundService.setLastFixForTest(gpsAt(cpaLat, cpaLon, now + 10_000L))
        val cpaGeo = DeviceRegistry.GeoSample(now + 10_000L, cpaLat, cpaLon)
        DeviceRegistry.report(
            Advert(cpaMac, Advert.Source.WIFI, -46, "", timestamp = now + 10_000L),
            emptyList(), idWifi, "Cradlepoint", null, cpaGeo, now + 10_000L, here = cpaGeo
        )
        val pass1 = KokohoPostureEngine.evaluate(ctx, now + 10_000L)
        val cbpPass1 = pass1.mapThreats.single { it.agency == KokohoAgency.DHS_CBP }
        val pass1Radius = cbpPass1.uncertaintyRadiusM

        // Observer drives 280m North while hearing weaker receding USB Wi-Fi beacons (-72 dBm raw -> -82 dBm normalized)
        val northLat = 32.2251
        HeardBy.usb.mark(cpaMac, now + 18_000L)
        ScanForegroundService.setLastFixForTest(gpsAt(northLat, cpaLon, now + 18_000L, speedMps = 14f))
        val northGeo = DeviceRegistry.GeoSample(now + 18_000L, northLat, cpaLon)
        DeviceRegistry.report(
            Advert(cpaMac, Advert.Source.WIFI, -72, "", timestamp = now + 18_000L),
            emptyList(), idWifi, "Cradlepoint", null, northGeo, now + 18_000L, here = northGeo
        )
        val pass2 = KokohoPostureEngine.evaluate(ctx, now + 18_000L)
        val cbpPass2 = pass2.mapThreats.single { it.agency == KokohoAgency.DHS_CBP }
        val driftM = DeviceRegistry.metersBetween(cpaLat, cpaLon, cbpPass2.lat!!, cbpPass2.lon!!)
        assertEquals(
            "Receding multi-position pass must resolve as SHIFTED_AREA (half-annulus), not OBSERVER_RING",
            SpatialResolution.SHIFTED_AREA,
            cbpPass2.spatialResolution
        )
        assertTrue(
            "Peak-CPA / half-annulus shift must stay within peak CPA ring (drift=${driftM}m <= ${pass1Radius + 10.0}m; never dragged 280m North)",
            driftM <= pass1Radius + 10.0
        )
        assertTrue(
            "Peak-CPA lock must prevent receding weaker samples from blooming radius (${cbpPass2.uncertaintyRadiusM} <= ${pass1Radius + 10})",
            cbpPass2.uncertaintyRadiusM <= pass1Radius + 10
        )

        // 4. Graceful UnsatisfiedLinkError fallback on optional JNI clutter & checkpoint symbols
        val clutterPayload = """{"epoch_id": 179640000, "clutter_b64": "${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))}"}"""
        val (_, clutterEpoch) = KokohoHubClient.ingestClutterResponseBody(clutterPayload)
        assertEquals(179_640_000L, clutterEpoch)
    }

    private class FakeMapEngine(context: Context) : MapEngine {
        override val provider = MapEngine.Provider.OPENFREEMAP
        override val view = View(context)
        override val credit = "test"
        override val labelFont = listOf("Noto Sans Regular")
        override var styleLoaded = false
        override var camera = MapEngine.Camera(32.2226, -110.9747, 14.0, 0.0, 0.0)
        override var onCameraMove: (() -> Unit)? = null
        override var onIdle: (() -> Unit)? = null
        override var onClick: ((Float, Float) -> Unit)? = null
        override var onLongClick: ((Double, Double) -> Unit)? = null
        override var onUserGesture: (() -> Unit)? = null
        override val draws3dMarker = false
        override var puckOn = false
        override var onFollowDismissed: (() -> Unit)? = null

        val sources = LinkedHashSet<String>()
        val sourceData = LinkedHashMap<String, String>()
        val images = LinkedHashMap<String, Bitmap>()

        fun simulateNewStyleReload() {
            sources.clear()
            sourceData.clear()
            images.clear()
            styleLoaded = false
        }

        override fun onCreate(state: Bundle?) {}
        override fun onStart() {}
        override fun onResume() {}
        override fun onPause() {}
        override fun onStop() {}
        override fun onLowMemory() {}
        override fun onSaveInstanceState(out: Bundle) {}
        override fun onDestroy() {}
        override fun whenReady(ready: () -> Unit) { ready() }

        override fun setStyle(dark: Boolean, loaded: (fresh: Boolean) -> Unit) {
            val fresh = sources.isEmpty()
            styleLoaded = true
            loaded(fresh)
        }

        override fun hasSource(id: String): Boolean = id in sources
        override fun addImage(id: String, bitmap: Bitmap) { images[id] = bitmap }
        override fun addSource(id: String) { sources += id }
        override fun setData(source: String, geoJson: String) {
            sources += source
            sourceData[source] = geoJson
        }
        override fun addLayer(json: JSONObject) {}
        override fun setPaint(layer: String, name: String, value: String) {}
        override fun jumpTo(lat: Double, lon: Double, zoom: Double?) {
            camera = camera.copy(lat = lat, lon = lon, zoom = zoom ?: camera.zoom)
        }
        override fun zoomTo(zoom: Double) { camera = camera.copy(zoom = zoom) }
        override fun easeTo(lat: Double?, lon: Double?, zoom: Double?, bearing: Double?, tilt: Double?, flat: Boolean, ms: Long) {}
        override fun fit(points: List<Pair<Double, Double>>, paddingPx: Int, bottomPx: Int) {}
        override fun visibleBox(): MapEngine.Box = MapEngine.Box(32.30, -110.85, 32.15, -111.05)
        override fun toLatLon(x: Float, y: Float): Pair<Double, Double> = 32.2226 to -110.9747
        override fun setMinZoom(zoom: Double) {}
        override fun query(box: RectF, layers: List<Pair<String, String>>, result: (List<List<String>>) -> Unit) {
            result(layers.map { emptyList() })
        }
        override fun setMarker(bitmap: Bitmap?) {}
        override fun setMarker3d(model: File?, size: Float) {}
        override fun startPuck(): Boolean { puckOn = true; return true }
        override fun pushFix(fix: Location) {}
        override fun follow(mode: MapEngine.Follow, topPaddingPx: Double?, tilt: Double, zoom: Double?, ms: Long) {}
        override fun placeBranding(topPx: Int, atEnd: Boolean) {}
    }
}
