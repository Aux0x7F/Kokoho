package org.tucsoncommunity.kokoho.posture

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorLivenessAndDroneV141Test {

    @After
    fun tearDown() {
        KokohoPostureEngine.clearExternalSensorDisconnectStateForTests()
    }

    private fun sampleThreat(
        uuid: String,
        updatedAtMs: Long,
        distM: Int = 300,
        uncertM: Int = 50,
        evidenceKind: String = "RF_P25_CONTROL",
        facetKey: String = "rf:p25:1",
        hwId: String? = null,
        lat: Double? = 32.2226,
        lon: Double? = -110.9747,
        isDrone: Boolean = false,
        threatLevel: Int = CautionPolicy.THREAT_MEDIUM
    ): EvaluatedThreat = EvaluatedThreat(
        uuid = uuid,
        trackUuid = uuid,
        agency = if (isDrone) KokohoAgency.DRONE else KokohoAgency.DHS_ICE,
        label = if (isDrone) "DJI Matrice 30T" else "Radio Detection",
        posture = PostureColor.ORANGE,
        overallConfidence = 85,
        classificationConfidence = 85,
        spatialConfidence = 80,
        estimatedDistanceM = distM,
        uncertaintyRadiusM = uncertM,
        bearingDeg = null,
        closingVelocityMps = null,
        recurrenceSummary = "test",
        evidenceSources = listOf(
            EvidenceBadge(
                kind = evidenceKind,
                facetKey = facetKey,
                detail = "test",
                weight = 0.85,
                lastSeenMs = updatedAtMs
            )
        ),
        updatedAtMs = updatedAtMs,
        lat = lat,
        lon = lon,
        isDrone = isDrone,
        hardwareIdentifier = hwId,
        threatLevel = threatLevel
    )

    @Test
    fun sdrDisconnectSuppressesSdrOnlyThreatsWithoutAffectingOtherSensors() {
        val t0 = 1_796_200_000_000L
        val sdrThreat = sampleThreat("sdr-1", updatedAtMs = t0, evidenceKind = "RF_P25_CONTROL", facetKey = "rf:p25:1")
        val bleThreat = sampleThreat("ble-1", updatedAtMs = t0, evidenceKind = "BLE_BODY_CAM", facetKey = "hw:mac:AA:BB:CC:DD:EE:01")

        assertFalse(KokohoPostureEngine.isDisconnectedExternalSensorThreat(sdrThreat))
        KokohoPostureEngine.onSdrDisconnected(nowMs = t0 + 1_000L)

        assertTrue(KokohoPostureEngine.isDisconnectedExternalSensorThreat(sdrThreat))
        assertFalse(KokohoPostureEngine.isDisconnectedExternalSensorThreat(bleThreat))

        // Fresh SDR detection AFTER reconnect/disconnect timestamp is NOT suppressed
        val freshSdrThreat = sampleThreat("sdr-2", updatedAtMs = t0 + 5_000L, evidenceKind = "RF_P25_CONTROL", facetKey = "rf:p25:2")
        assertFalse(KokohoPostureEngine.isDisconnectedExternalSensorThreat(freshSdrThreat))
    }

    @Test
    fun usbWifiDisconnectSuppressesOnlyUsbExclusiveMacs() {
        val t0 = 1_796_200_000_000L
        val usbMac = "AA:BB:CC:11:22:33"
        val onboardMac = "AA:BB:CC:44:55:66"
        val usbDrone = sampleThreat(
            uuid = "usb-drone-1",
            updatedAtMs = t0,
            evidenceKind = "REMOTE_ID_UAS",
            facetKey = "uas:mac:$usbMac",
            hwId = usbMac,
            isDrone = true
        )
        val onboardWifi = sampleThreat(
            uuid = "onboard-wifi-1",
            updatedAtMs = t0,
            evidenceKind = "WIFI_FLEET_ROUTER",
            facetKey = "hw:mac:$onboardMac",
            hwId = onboardMac
        )

        KokohoPostureEngine.onUsbWifiDisconnected(setOf(usbMac), nowMs = t0 + 500L)
        assertTrue(KokohoPostureEngine.isDisconnectedExternalSensorThreat(usbDrone))
        assertFalse(KokohoPostureEngine.isDisconnectedExternalSensorThreat(onboardWifi))
    }

    @Test
    fun monitorNearbyUsesConfiguredRadiusAndOneMinuteLocalCutoff() {
        val now = 1_796_200_060_000L
        val at900m = sampleThreat("t-900m", updatedAtMs = now - 15_000L, distM = 900, uncertM = 30)

        // Outside a 0.5 mi (805 m) configured radius -> false; inside 1.5 mi (2414 m) -> true
        assertFalse(
            KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
                threat = at900m,
                hasUserLoc = true,
                nowMs = now,
                heardLocallyLive = true,
                maxRadiusM = 805.0
            )
        )
        assertTrue(
            KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
                threat = at900m,
                hasUserLoc = true,
                nowMs = now,
                heardLocallyLive = true,
                maxRadiusM = 2_414.0
            )
        )

        // Without GPS fix, uncorroborated local hardware must drop after 1 minute (60_000 ms)
        val staleNoGps = sampleThreat("t-stale", updatedAtMs = now - 65_000L, distM = 120, lat = null, lon = null)
        assertFalse(
            KokohoPostureEngine.isGroundOrDroneNearbyForMonitor(
                threat = staleNoGps,
                hasUserLoc = false,
                nowMs = now,
                heardLocallyLive = true,
                maxRadiusM = 2_414.0
            )
        )
    }

    @Test
    fun enterpriseDroneCategoryDefaultsAndRecognitionMatchT3MediumSuspicion() {
        assertEquals("Consumer Drone", KokohoPostureEngine.defaultDroneLabelForThreatLevel(CautionPolicy.THREAT_LOW))
        assertEquals("Enterprise Drone", KokohoPostureEngine.defaultDroneLabelForThreatLevel(CautionPolicy.THREAT_MEDIUM))
        assertTrue(KokohoPostureEngine.isEnterpriseDroneLabel("DJI Matrice 30T"))
        assertTrue(KokohoPostureEngine.isEnterpriseDroneLabel("DJI Mavic 3TA"))
        assertTrue(KokohoPostureEngine.isEnterpriseDroneLabel("DJI Matrice 4TD"))
        assertTrue(KokohoPostureEngine.isEnterpriseDroneLabel("Skydio X2E"))
        assertFalse(KokohoPostureEngine.isEnterpriseDroneLabel("DJI Air 3S"))
        assertFalse(KokohoPostureEngine.isEnterpriseDroneLabel("DJI Mini 4 Pro"))
    }
}
