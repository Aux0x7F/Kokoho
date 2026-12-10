package org.tucsoncommunity.kokoho.posture

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.tucsoncommunity.kokoho.ui.RfMap
import org.tucsoncommunity.kokoho.usb.WifiAdapterCalibrator

class WifiAdapterCalibratorAndFacilityAgentsTest {

    @Before
    fun setUp() {
        WifiAdapterCalibrator.resetForTest()
    }

    @After
    fun tearDown() {
        WifiAdapterCalibrator.resetForTest()
    }

    @Test
    fun wifiCalibratorConvergesPerBandRejectsClippedPairsAndAvoidsDoubleSubtraction() {
        WifiAdapterCalibrator.setActiveUsbAdapter("0bda:8813")
        val t0 = 1_796_800_000_000L

        // Feed 8 linear co-observed 2.4 GHz pairs with true +20 dB USB gain
        for (i in 0 until 8) {
            val mac = "AA:BB:CC:00:24:%02X".format(i)
            WifiAdapterCalibrator.recordInternalWifi(mac, 2437, -75, t0 + i * 500L)
            WifiAdapterCalibrator.recordUsbWifi(mac, 2437, -55, t0 + i * 500L + 200L)
        }
        // Feed 8 linear co-observed 5 GHz pairs with true +14 dB USB gain
        for (i in 0 until 8) {
            val mac = "AA:BB:CC:00:50:%02X".format(i)
            WifiAdapterCalibrator.recordInternalWifi(mac, 5180, -74, t0 + i * 500L)
            WifiAdapterCalibrator.recordUsbWifi(mac, 5180, -60, t0 + i * 500L + 200L)
        }
        // Feed clipped / noise-floor pairs (-92 dBm internal, -28 dBm USB) that MUST be ignored
        for (i in 0 until 10) {
            val mac = "AA:BB:CC:00:FF:%02X".format(i)
            WifiAdapterCalibrator.recordInternalWifi(mac, 2437, -92, t0 + 10_000L + i * 200L)
            WifiAdapterCalibrator.recordUsbWifi(mac, 2437, -28, t0 + 10_000L + i * 200L + 100L)
        }

        val snap = WifiAdapterCalibrator.snapshot(t0 + 15_000L)
        assertTrue("2.4 GHz bucket should be calibrated", snap.isCalibrated24)
        assertTrue("5 GHz bucket should be calibrated", snap.isCalibrated5)
        assertEquals(20.0, snap.offset24Db, 0.5)
        assertEquals(14.0, snap.offset5Db, 0.5)

        // USB-only target at -52 dBm on 2.4 GHz maps to -72 dBm phone-equivalent (single subtraction)
        val norm24 = KokohoThreatFusionHelpers.normalizeWifiSignalDbForAdapter(
            rawRssiDbm = -52,
            adapterSource = "USB_WIFI",
            freqMhz = 2437,
            mac = "00:30:44:74:AB:A0",
            nowMs = t0 + 15_000L
        )
        assertEquals(-72, norm24)

        // Co-observed target heard directly on internal Wi-Fi prefers direct internal RSSI (-69 dBm)
        WifiAdapterCalibrator.recordInternalWifi("00:30:44:74:AB:C0", 2437, -69, t0 + 14_500L)
        val directPref = KokohoThreatFusionHelpers.normalizeWifiSignalDbForAdapter(
            rawRssiDbm = -45,
            adapterSource = "USB_WIFI",
            freqMhz = 2437,
            mac = "00:30:44:74:AB:C0",
            nowMs = t0 + 15_000L
        )
        assertEquals(-69, directPref)
        assertEquals(
            WifiAdapterCalibrator.RadioSource.INTERNAL_WIFI,
            WifiAdapterCalibrator.latestRadioSource("00:30:44:74:AB:C0", t0 + 15_000L)
        )

        // Graph adapter tag flips USB_WIFI -> CALIBRATED_WIFI so kokoho-graph NEVER subtracts -10 dB twice
        assertEquals("CALIBRATED_WIFI", KokohoThreatFusionHelpers.calibratedGraphAdapterSource("USB_WIFI"))
        assertEquals("INTERNAL_WIFI", KokohoThreatFusionHelpers.calibratedGraphAdapterSource("INTERNAL_WIFI"))
        assertEquals("BLE", KokohoThreatFusionHelpers.calibratedGraphAdapterSource("BLE"))
    }

    @Test
    fun facilityPresentAgentsHonorsPrecisionPreservesCentroidRingAndUnmergesOnDeparture() {
        val nowMs = 1_796_800_060_000L
        val facility = KokohoDirectory.FacilityLocation(
            id = "loc-hsi-7400",
            title = "CBP Tucson Sector Office",
            agencyCode = "DHS_CBP",
            lat = 32.34140,
            lon = -110.97650,
            address = "7400 N Oracle Rd",
            description = "Confirmed federal office facility",
            locationGroup = "FEDERAL",
            epistemicStatus = "CONFIRMED"
        )

        fun makeRadio(uuid: String, lat: Double, lon: Double, uncM: Int): EvaluatedThreat = EvaluatedThreat(
            uuid = uuid,
            trackUuid = uuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Tactical Radio (Bluetooth)",
            posture = PostureColor.YELLOW,
            overallConfidence = 72,
            classificationConfidence = 78,
            spatialConfidence = 66,
            estimatedDistanceM = 40,
            uncertaintyRadiusM = uncM,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Motorola Solutions APX BLE Radio (0xFD8E · -87 dBm)",
            evidenceSources = listOf(
                EvidenceBadge(
                    kind = "COMPANION_RADIO",
                    facetKey = "hw:kit:radio:B8:E2:8C:46:0E:6C",
                    detail = "Motorola Solutions Tactical Radio (0xFD8E · B8:E2:8C:46:0E:6C · -87 dBm)",
                    weight = 0.85,
                    lastSeenMs = nowMs
                )
            ),
            updatedAtMs = nowMs,
            lat = lat,
            lon = lon,
            isApproximatedPosition = true,
            isPinpointed = false,
            hardwareIdentifier = "B8:E2:8C:46:0E:6C",
            sightingCount = 5,
            capabilities = listOf("Tactical Radio (Bluetooth)"),
            whatCode = "TACTICAL_RADIO"
        )

        // 1. Imprecise 160m blob near the office must NOT be claimed inside the building
        val impreciseRadio = makeRadio("radio-imprecise", 32.3417, -110.9767, uncM = 160)
        val pImprecise = RfMap.partitionFacilityPresentAgents(listOf(impreciseRadio), listOf(facility), zoom = 15.0)
        assertTrue("Imprecise 160m blob must stay standalone", pImprecise.presentAgentsByFacilityId.isEmpty())
        assertEquals(1, pImprecise.visibleGroundThreats.size)
        assertTrue(pImprecise.mergedAgentRings.isEmpty())

        // 2. Honest 45m BLE radio within 45m of the building merges into Present Agents (1)
        //    AND stays in mergedAgentRings so its honest accuracy centroid ring remains rendered!
        val honestInside = makeRadio("radio-inside", 32.3417, -110.9767, uncM = 45)
        val pInside = RfMap.partitionFacilityPresentAgents(listOf(honestInside), listOf(facility), zoom = 15.0)
        assertEquals(1, pInside.presentAgentsByFacilityId[facility.id]?.size)
        assertTrue("Merged radio puck rolls into facility below split zoom", pInside.visibleGroundThreats.isEmpty())
        assertEquals(
            "Honest accuracy centroid ring MUST remain rendered while merged",
            listOf("radio-inside"),
            pInside.mergedAgentRings.map { it.uuid }
        )

        // 3. At high zoom (>= 16.5), precise radio splits out as a distinct puck (not duplicated in mergedAgentRings)
        val pHighZoom = RfMap.partitionFacilityPresentAgents(listOf(honestInside), listOf(facility), zoom = 17.0)
        assertEquals(1, pHighZoom.presentAgentsByFacilityId[facility.id]?.size)
        assertEquals(listOf("radio-inside"), pHighZoom.visibleGroundThreats.map { it.uuid })
        assertTrue(pHighZoom.mergedAgentRings.isEmpty())

        // 4. When the radio moves > 110m north (leaving the building), it cleanly unmerges!
        val departed = makeRadio("radio-departed", 32.3426, -110.9765, uncM = 45)
        val pDeparted = RfMap.partitionFacilityPresentAgents(listOf(departed), listOf(facility), zoom = 15.0)
        assertTrue("Departed radio must unmerge from Present Agents", pDeparted.presentAgentsByFacilityId.isEmpty())
        assertEquals(listOf("radio-departed"), pDeparted.visibleGroundThreats.map { it.uuid })
        assertTrue(pDeparted.mergedAgentRings.isEmpty())
    }
}
