package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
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
import org.tucsoncommunity.kokoho.runtime.KokohoRuntime
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.usb.MonitorFrames
import org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator
import org.tucsoncommunity.kokoho.util.Prefs
import java.io.File

/**
 * Targeted regression suite for Dec 10-13 Android sensor, calibration, telemetry hygiene,
 * commercial false-positive suppression, BLE bodycam radius capping, and distant aircraft gating.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoDec10To13SensorAndFpHygieneTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoRuntime.resetForTest()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoPostureEngine.clearLocalState()
        KokohoHubClient.clearCachedObjects()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        DeviceRegistry.clear()
        WifiAdapterCalibrator.resetForTest()
        FieldTelemetryLogger.resetForTest()
        FieldTelemetryLogger.setEnabled(ctx, true)
        File(ctx.filesDir, "field_telemetry").deleteRecursively()
        ScanForegroundService.setLastFixForTest(null)
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
        Prefs.setAircraftAlertMilesFloat(ctx, 1.5f)
    }

    @After
    fun tearDown() {
        FieldTelemetryLogger.resetForTest()
        File(ctx.filesDir, "field_telemetry").deleteRecursively()
        ScanForegroundService.setLastFixForTest(null)
        KokohoPostureEngine.clearLocalState()
        DeviceRegistry.clear()
        WifiAdapterCalibrator.resetForTest()
        KokohoRuntime.resetForTest()
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun makeLocation(lat: Double, lon: Double, speedMps: Float, tsMs: Long): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            speed = speedMps
            accuracy = 6f
            time = tsMs
        }

    @Test
    fun unmeasuredWifiFramesRegisterPresenceWithoutPollutingRssiOrCalibrator() {
        val now = 1_797_100_000_000L
        val mac = "00:30:44:74:AA:11"

        // 1. MonitorFrames beacon with rssi=null must register MAC/SSID without emitting synthetic -60.
        val mf = MonitorFrames()
        val hdr = ByteArray(24).apply {
            this[0] = 0x80.toByte()
            for (i in 4..9) this[i] = 0xFF.toByte()
            val macBytes = mac.split(":").map { it.toInt(16).toByte() }.toByteArray()
            System.arraycopy(macBytes, 0, this, 10, 6)
            System.arraycopy(macBytes, 0, this, 16, 6)
        }
        val ssid = "Unit-42"
        val beacon = hdr + ByteArray(12) + byteArrayOf(0, ssid.length.toByte()) + ssid.toByteArray() + byteArrayOf(3, 1, 6)
        mf.frame(beacon, 0, beacon.size, 6, rssi = null, now = now)
        val drained = mf.drain(now, 5_000L).single()
        assertFalse("Unmeasured sighting must set rssiMeasured=false", drained.rssiMeasured)
        assertNull("Unmeasured sighting must expose null measuredRssi", drained.measuredRssi)
        assertNotEquals(-60, drained.rssi)
        assertEquals(ssid, drained.ssid)

        // 2. DeviceRegistry records MAC/SSID presence while refusing to store synthetic RSSI or history.
        val geo = DeviceRegistry.GeoSample(now, 32.2500, -110.9500)
        val advUnmeasured = Advert(
            mac = mac,
            source = Advert.Source.WIFI,
            rssi = drained.rssi,
            name = drained.ssid,
            wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList()),
            timestamp = now,
            rssiMeasured = drained.rssiMeasured
        )
        DeviceRegistry.report(
            a = advUnmeasured,
            hits = emptyList(),
            identity = DeviceIntel.Identity("WiFi access point", emptyList()),
            vendor = "Cradlepoint, Inc.",
            remoteId = null,
            location = geo,
            now = now,
            here = geo
        )
        val snap = DeviceRegistry.get(mac)
        assertNotNull("Unmeasured frame must still register DeviceRegistry presence", snap)
        assertEquals(ssid, snap!!.name)
        assertFalse("DeviceRegistry snapshot must mark rssiMeasured=false", snap.rssiMeasured)
        assertNull("DeviceRegistry snapshot must expose null measuredRawRssi", snap.measuredRawRssi)
        assertEquals(-127, snap.rawRssi)
        assertTrue("Unmeasured frame must not push synthetic RSSI into history", snap.history.isEmpty())
        assertTrue("Unmeasured frame must not push synthetic RSSI into spatial readings", snap.rawSpatialReadings.isEmpty())

        // 3. KokohoGraphIngestAdapter passes rssiDbm=null (never synthetic -60) into kokoho-graph observations,
        //    and does NOT emit post-DeviceRegistry RAW_FRAME lines.
        val userLoc = makeLocation(32.2500, -110.9500, 5.0f, now)
        val batch = ArrayList<KokohoGraphBridge.Observation>()
        val normMac = KokohoSignatures.normalizeMac(mac)
        val groupKey = KokohoSignatures.routerRadioGroupKey(normMac)
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = now,
            userLoc = userLoc,
            observerSpeedMps = 5.0,
            localDevices = listOf(snap),
            snapshotsByGroup = mapOf(groupKey to listOf(snap)),
            snapshotsByNormMac = mapOf(normMac to snap),
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = batch
        )
        val routerObs = batch.firstOrNull { it.emitterKey.contains(mac, ignoreCase = true) }
        assertNotNull("Unmeasured router must still produce presence observation", routerObs)
        assertNull("Unmeasured router observation must carry rssiDbm=null, never synthetic -60", routerObs!!.rssiDbm)
        assertEquals("KokohoGraphIngestAdapter must not emit post-DeviceRegistry RAW_FRAME", 0, FieldTelemetryLogger.pendingRawCountForTest())

        // 4. WifiAdapterCalibrator remains unpolluted because unmeasured frames are never recorded.
        WifiAdapterCalibrator.recordInternalWifi(mac, 2437, -74, now)
        assertEquals(0, WifiAdapterCalibrator.snapshot(now).pairs24)

        // 5. Once a real RSSI reading arrives, it takes effect, and a later unmeasured frame never overwrites it.
        val advReal = Advert(
            mac = mac,
            source = Advert.Source.WIFI,
            rssi = -78,
            name = ssid,
            wifi = Advert.WifiInfo(2437, "[WPA2-PSK-CCMP][ESS]", null, emptyList()),
            timestamp = now + 500L,
            rssiMeasured = true
        )
        DeviceRegistry.report(advReal, emptyList(), DeviceIntel.Identity("WiFi access point", emptyList()), "Cradlepoint, Inc.", null, geo, now + 500L, here = geo)
        DeviceRegistry.report(
            Advert(mac = mac, source = Advert.Source.WIFI, rssi = -60, name = ssid, wifi = advReal.wifi, timestamp = now + 1_000L, rssiMeasured = false),
            emptyList(),
            DeviceIntel.Identity("WiFi access point", emptyList()),
            "Cradlepoint, Inc.",
            null,
            geo,
            now + 1_000L,
            here = geo
        )
        val afterSnap = DeviceRegistry.get(mac)!!
        assertTrue(afterSnap.rssiMeasured)
        assertEquals(-78, afterSnap.rawRssi)
        assertEquals(-78, afterSnap.measuredRawRssi)
    }

    @Test
    fun evalPassLogsRawCoordsAndObsTimestampAndDropsStaleOrFrozenSnapshots() {
        val t0 = 1_797_110_000_000L
        val loc0 = makeLocation(32.2400, -110.9400, 12.0f, t0)
        val obs0 = KokohoPostureEngine.RawSensorReportCandidate(
            facetKey = "hw:mac:00:30:44:74:BB:22",
            rawLat = 32.2400,
            rawLon = -110.9400,
            signalDb = -68.0,
            modality = "WIFI_BLE_OUI",
            additionalFacets = emptyList(),
            agency = KokohoAgency.SHERIFF,
            label = "Sheriff Patrol",
            propClass = "GROUND_DIRECT",
            uncertaintyRadiusM = 60.0,
            isDerived = false,
            localSightings = 2,
            ssidHint = "PCSD-Unit",
            obsTimestampMs = t0,
            adapterSource = "CALIBRATED_WIFI"
        )
        FieldTelemetryLogger.recordEvaluationPass(ctx, t0, loc0, listOf(obs0), emptyList())

        // 4 seconds later, car moved 1.2 km north but DeviceRegistry still holds the exact same frozen snapshot (obsTimestampMs == t0).
        val t1 = t0 + 4_000L
        val loc1 = makeLocation(32.2508, -110.9400, 12.0f, t1)
        FieldTelemetryLogger.recordEvaluationPass(ctx, t1, loc1, listOf(obs0), emptyList())

        // 10 seconds later, stale snapshot (age 10_000 ms > 5_000 ms) must also be dropped.
        val t2 = t0 + 10_000L
        val loc2 = makeLocation(32.2600, -110.9400, 12.0f, t2)
        FieldTelemetryLogger.recordEvaluationPass(ctx, t2, loc2, listOf(obs0.copy(obsTimestampMs = t0 + 1_000L)), emptyList())

        Thread.sleep(200L)
        val files = File(ctx.filesDir, "field_telemetry").listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty()
        assertTrue("Expected telemetry JSONL output", files.isNotEmpty())
        val evalLines = files.flatMap { it.readLines() }.filter { it.contains("\"EVAL_PASS\"") }
        assertEquals("Only the initial fresh non-frozen EVAL_PASS should be emitted", 1, evalLines.size)

        val evalJson = JSONObject(evalLines.single())
        val obsArr = evalJson.getJSONArray("raw_observations")
        assertEquals(1, obsArr.length())
        val logged = obsArr.getJSONObject(0)
        assertEquals(32.2400, logged.getDouble("raw_lat"), 1e-6)
        assertEquals(-110.9400, logged.getDouble("raw_lon"), 1e-6)
        assertEquals(t0, logged.getLong("obs_ts_ms"))
    }

    @Test
    fun dec10To13CommercialRoutersAndPairlinkSofaAreSuppressedWhilePatrolRoutersSurvive() {
        // Pairlink / SOFA3544654BDEN (named, embedded, vendor-only, and bare EC:C5:7F OUI)
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("EC:C5:7F:98:31:CD", "SOFA3544654BDEN", "Suzhou Pairlink"))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("EC:C5:7F:98:31:CD", null, null))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("AA:BB:CC:DD:EE:01", "Room SOFA3544654BDEN", null))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("AA:BB:CC:DD:EE:02", null, "Suzhou Pairlink"))

        // Commercial / office / Red Cross / branch routers aligned with Hub reconsider_v3
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:99:11:20", "Job Air CP", "Cradlepoint, Inc."))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("74:AC:B9:11:22:33", "PPCSec", "Ubiquiti Inc."))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:AA:11:22", "AMRED-COLLECTIONS.2-2018", "Cradlepoint, Inc."))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:AA:11:33", "S700-9B2C", "Cradlepoint, Inc."))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:AA:11:44", "G5-4812", "Cradlepoint, Inc."))

        // Ledger scrubbing parity
        assertTrue(KokohoEntityLedger.isSuppressedFalsePositiveRow("u1", "hw:mac:EC:C5:7F:98:31:CD", "Suspicious Unknown Vehicle"))
        assertTrue(KokohoEntityLedger.isSuppressedFalsePositiveRow("u2", "hw:mac:00:30:44:99:11:20", "Suspicious Unknown Vehicle · Job Air CP"))
        assertTrue(KokohoEntityLedger.isSuppressedFalsePositiveRow("u3", "hw:mac:74:AC:B9:11:22:33", "Suspicious Unknown Vehicle · PPCSec"))
        assertTrue(KokohoEntityLedger.isSuppressedFalsePositiveRow("u4", "hw:mac:00:30:44:AA:11:33", "Suspicious Unknown Vehicle · S700-9B2C"))
        assertTrue(KokohoEntityLedger.isSuppressedFalsePositiveRow("u5", "hw:mac:00:30:44:AA:11:44", "Suspicious Unknown Vehicle · G5-4812"))

        // Genuine ruggedized patrol routers must NEVER be suppressed
        assertFalse(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:74:AD:37", "R1900-74AD", "Cradlepoint, Inc."))
        assertFalse(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:30:44:74:AD:39", "IBR900-8812", "Cradlepoint, Inc."))
        assertFalse(KokohoSignatures.isIgnoredInfrastructureOrRetail("D4:13:F8:61:29:68", "Unit 20", "Peplink International Ltd."))
    }

    @Test
    fun bleBodycamCapsRadiusAtMost60mAndUnifiesKitBwcAndBareMacKeys() {
        // 1 mW BLE path loss cap must stay <= 60 m even at -98 dBm
        assertTrue(KokohoSpatialLocalization.estimateBleRssiDistanceMeters(-98) <= 60)
        assertTrue(KokohoSpatialLocalization.estimateBleRssiDistanceMeters(-86) <= 60)

        // Unification keys across bare MAC, hw:mac:<mac>, and hw:kit:bwc:<mac> must share kitmac:<mac>
        val mac = "F2:31:AA:BB:CC:DD"
        val bareKeys = KokohoThreatFusionHelpers.canonicalUnificationKeys(facets = listOf(mac))
        val hwMacKeys = KokohoThreatFusionHelpers.canonicalUnificationKeys(facets = listOf("hw:mac:$mac"))
        val kitBwcKeys = KokohoThreatFusionHelpers.canonicalUnificationKeys(facets = listOf("hw:kit:bwc:$mac"))
        assertTrue("kitmac:$mac" in bareKeys)
        assertTrue("kitmac:$mac" in hwMacKeys)
        assertTrue("kitmac:$mac" in kitBwcKeys)

        // Ingest adapter emits canonical hw:kit:bwc:<mac> and <= 60 m uncertainty for BLE Axon bodycam
        val now = 1_797_120_000_000L
        val loc = makeLocation(32.2921, -110.9779, 0.0f, now)
        val geo = DeviceRegistry.GeoSample(now, 32.2921, -110.9779)
        val bwcAdv = Advert(
            mac = "00:25:DF:AA:BB:11",
            source = Advert.Source.BLE,
            rssi = -96,
            name = "Axon Body 4",
            manufacturerData = mapOf(0x067C to byteArrayOf(0x01, 0x02)),
            timestamp = now
        )
        DeviceRegistry.report(bwcAdv, emptyList(), DeviceIntel.Identity("Axon Bodycam", emptyList()), "Axon Enterprise", null, geo, now, here = geo)
        val snap = DeviceRegistry.get("00:25:DF:AA:BB:11")!!
        val batch = ArrayList<KokohoGraphBridge.Observation>()
        val bwcNorm = KokohoSignatures.normalizeMac(snap.mac)
        val bwcGroup = KokohoSignatures.routerRadioGroupKey(bwcNorm)
        KokohoGraphIngestAdapter.collectWifiBleGraphObservations(
            context = ctx,
            nowMs = now,
            userLoc = loc,
            observerSpeedMps = 0.0,
            localDevices = listOf(snap),
            snapshotsByGroup = mapOf(bwcGroup to listOf(snap)),
            snapshotsByNormMac = mapOf(bwcNorm to snap),
            preindexedTacticalKits = emptyList(),
            explicitDhsRfScene = false,
            defaultLocalLeAgency = KokohoAgency.POLICE,
            facilityFallbacksByGroupKey = HashMap(),
            obsBatch = batch
        )
        val bwcObs = batch.single()
        assertEquals("hw:kit:bwc:00:25:DF:AA:BB:11", bwcObs.emitterKey)
        assertEquals(KokohoGraphBridge.EmitterKind.BODYCAM, bwcObs.emitterKind)
        assertTrue(
            "BLE bodycam observation uncertainty must stay <= 60 m (got ${bwcObs.uncertaintyM})",
            (bwcObs.uncertaintyM ?: 0.0) <= 60.0
        )

        // End-to-end posture evaluation must cap BLE bodycam uncertainty radius <= 60 m (never 266 m)
        ScanForegroundService.setLastFixForTest(loc)
        val posture = KokohoPostureEngine.evaluate(ctx, now)
        val bwcThreats = (posture.mapThreats + posture.activeThreats).distinctBy { it.uuid }.filter {
            it.whatCode.equals("AGENT", ignoreCase = true) ||
                it.evidenceSources.any { b -> b.kind == "COMPANION_BODY_CAM" || b.facetKey.contains("00:25:DF:AA:BB:11", ignoreCase = true) }
        }
        assertEquals("Bodycam must resolve to a single unified entity (no bare-MAC/hw:kit:bwc duplicate)", 1, bwcThreats.size)
        assertTrue(
            "BLE bodycam uncertainty radius must be <= 60 m, never 266 m (got ${bwcThreats.single().uncertaintyRadiusM} m)",
            bwcThreats.single().uncertaintyRadiusM <= 60
        )
    }

    @Test
    fun distantHelicopterWitnessN822azNeverFormatsAsVehOrAlertsAt10Km() {
        val now = 1_797_130_000_000L
        // User at 32.2226, -110.9747; DPS helicopter N822AZ witnessed ~10.0 km north (32.3126, -110.9747).
        val userLoc = makeLocation(32.2226, -110.9747, 0.0f, now)
        ScanForegroundService.setLastFixForTest(userLoc)
        Prefs.setAircraftAlertMilesFloat(ctx, 1.5f)
        Prefs.setFlightCautionLevel(ctx, Prefs.FlightCautionLevel.ATTENTIVE)

        // Even when a witness report arrives with legacy default subjectKind="VEHICLE" and vehicleNumber="N822AZ",
        // Android must recognize it as an aircraft, never format "Veh #N822AZ", and gate it off activeThreats at 10 km!
        val legacyHeliWitness = WitnessReportRecord(
            targetKey = "adsb:icao:ab3872",
            entityUuid = "11111111-2222-5333-8444-555555555555",
            agencyCode = "STATE_POLICE",
            department = "Arizona DPS Ranger",
            vehicleNumber = "N822AZ",
            notes = "AZ DPS Bell 429 helicopter",
            updatedAtMs = now - 5_000L,
            status = "APPROVED",
            reportKind = "SIGHTING",
            subjectKind = "VEHICLE",
            lat = 32.3126,
            lon = -110.9747
        )
        assertTrue("FAA tail N822AZ witness must be detected as aircraft", KokohoEntityLedger.isAircraftWitnessRecord(legacyHeliWitness))

        KokohoSignatures.mergeRemoteWitnessReports(ctx, listOf(legacyHeliWitness))
        val snapshot = KokohoPostureEngine.evaluate(ctx, now)

        val n822Active = snapshot.activeThreats.filter {
            it.label.contains("N822AZ", ignoreCase = true) || it.recurrenceSummary.contains("N822AZ", ignoreCase = true)
        }
        assertTrue(
            "Helicopter N822AZ 10 km away must NEVER enter activeThreats (got: ${n822Active.map { it.label }})",
            n822Active.isEmpty()
        )

        val n822Map = snapshot.mapThreats.firstOrNull {
            it.label.contains("N822AZ", ignoreCase = true) || it.recurrenceSummary.contains("N822AZ", ignoreCase = true)
        }
        assertNotNull("Confirmed DPS helicopter N822AZ should remain visible on map", n822Map)
        assertTrue("N822AZ must be flagged isAircraft=true", n822Map!!.isAircraft)
        assertFalse(
            "Aircraft title must NEVER contain 'Veh #' (got: ${n822Map.label})",
            n822Map.label.contains("Veh #", ignoreCase = true)
        )
        assertEquals("Confirmed State Police: N822AZ", n822Map.label)
    }
}
