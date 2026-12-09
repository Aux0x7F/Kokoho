package org.tucsoncommunity.kokoho.ui

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.tucsoncommunity.kokoho.posture.DerivedEntityCardInfo
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.EvidenceBadge
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer
import org.tucsoncommunity.kokoho.posture.WitnessReportRecord

class WitnessPrefillAndAmbientContextTest {

    @Before
    fun setUp() {
        RecentSignalRingBuffer.clear()
    }

    @Test
    fun ambientSnapshotMasksGlobalMacsTrustsRandomMacsAndRedactsConsumerSsids() {
        val now = 1_796_780_000_000L
        RecentSignalRingBuffer.updateSensorPosture(
            internalWifiActive = true,
            usbWifiActive = false,
            bleActive = true,
            rtlSdrActive = false,
            wifiThrottled = false,
            gpsAccuracyM = 6.5,
            nowMs = now
        )
        // Watchlist fleet router (full key preserved)
        RecentSignalRingBuffer.record(
            context = null,
            facetKey = "hw:mac:00:30:44:A2:D9:47",
            tier = KokohoSignatures.WatchlistTier.TIER_A,
            modality = "INTERNAL_WIFI",
            signalDb = -87.0,
            label = "R1900-2d4-5g",
            timestampMs = now - 5_000L,
            freqMhz = 5180
        )
        // Globally-administered ambient OEM vehicle hotspot (NIC masked to OUI + ephemeral salt, SSID preserved)
        RecentSignalRingBuffer.record(
            context = null,
            facetKey = "hw:mac:00:54:AF:15:37:EF",
            tier = KokohoSignatures.WatchlistTier.AMBIENT,
            modality = "INTERNAL_WIFI",
            signalDb = -66.0,
            label = "Hotspot37EF",
            timestampMs = now - 4_000L,
            freqMhz = 2437
        )
        // Globally-administered ambient consumer ISP AP (NIC masked + SSID redacted)
        RecentSignalRingBuffer.record(
            context = null,
            facetKey = "hw:mac:20:4E:7F:99:AA:BB",
            tier = KokohoSignatures.WatchlistTier.AMBIENT,
            modality = "INTERNAL_WIFI",
            signalDb = -72.0,
            label = "MySpectrumWiFi-2G",
            timestampMs = now - 3_000L,
            freqMhz = 2412
        )
        // Personal hotspot + locally-administered MAC (trusted as rand: + SSID redacted)
        RecentSignalRingBuffer.record(
            context = null,
            facetKey = "hw:mac:EA:CB:AC:8B:11:66",
            tier = KokohoSignatures.WatchlistTier.AMBIENT,
            modality = "INTERNAL_WIFI",
            signalDb = -60.0,
            label = "Jane's iPhone",
            timestampMs = now - 2_000L,
            freqMhz = 2462
        )
        // Random BLE advertisement with manufacturer ID & service UUID (trusted)
        RecentSignalRingBuffer.record(
            context = null,
            facetKey = "hw:mac:5A:11:22:33:44:55",
            tier = KokohoSignatures.WatchlistTier.AMBIENT,
            modality = "BLE",
            signalDb = -74.0,
            label = null,
            timestampMs = now - 1_000L,
            isRandomMac = true,
            bleManufacturerId = 0x004C,
            bleServiceUuid = "0000fe9f-0000-1000-8000-00805f9b34fb"
        )

        val json1 = RecentSignalRingBuffer.buildWitnessContextSnapshotJson(
            context = null,
            includeAmbient = true,
            nowMs = now,
            saltOverride = byteArrayOf(1, 2, 3, 4)
        )
        val json2 = RecentSignalRingBuffer.buildWitnessContextSnapshotJson(
            context = null,
            includeAmbient = true,
            nowMs = now,
            saltOverride = byteArrayOf(9, 8, 7, 6)
        )

        assertTrue(json1.toByteArray(Charsets.UTF_8).size <= RecentSignalRingBuffer.MAX_WITNESS_SNAPSHOT_BYTES)
        assertTrue("Watchlist MAC must stay intact", json1.contains("hw:mac:00:30:44:A2:D9:47"))
        assertFalse("Ambient global NIC must never leak", json1.contains("15:37:EF"))
        assertFalse("Ambient consumer NIC must never leak", json1.contains("99:AA:BB"))
        assertTrue("Ambient vehicle OUI prefix must remain", json1.contains("oui:00:54:AF#"))
        assertTrue("Non-consumer vehicle SSID must remain", json1.contains("Hotspot37EF"))
        assertFalse("Consumer ISP SSID must be redacted", json1.contains("MySpectrumWiFi"))
        assertTrue(json1.contains("<consumer_isp>"))
        assertFalse("Personal hotspot name must be redacted", json1.contains("Jane's iPhone"))
        assertTrue(json1.contains("<personal_hotspot>"))
        assertTrue("Randomized MAC must be trusted", json1.contains("rand:EA:CB:AC:8B:11:66"))
        assertTrue("Random BLE MAC must be trusted", json1.contains("rand:5A:11:22:33:44:55"))

        // Verify per-report ephemeral salt produces unlinkable hashes across reports
        val root1 = JsonParser.parseString(json1).asJsonObject
        val root2 = JsonParser.parseString(json2).asJsonObject
        val key1 = root1.getAsJsonArray("signals").first { it.asJsonObject.get("key").asString.startsWith("oui:00:54:AF#") }.asJsonObject.get("key").asString
        val key2 = root2.getAsJsonArray("signals").first { it.asJsonObject.get("key").asString.startsWith("oui:00:54:AF#") }.asJsonObject.get("key").asString
        assertNotEquals("Ephemeral per-report NIC hashes must differ across reports", key1, key2)

        // Verify opt-out excludes all ambient entries while keeping sensor posture + watchlist
        val optOutJson = RecentSignalRingBuffer.buildWitnessContextSnapshotJson(
            context = null,
            includeAmbient = false,
            nowMs = now
        )
        val optRoot = JsonParser.parseString(optOutJson).asJsonObject
        assertFalse(optRoot.get("ambient_included").asBoolean)
        assertTrue(optRoot.get("ambient_opted_out").asBoolean)
        assertEquals(1, optRoot.getAsJsonArray("signals").size())
        assertEquals("hw:mac:00:30:44:A2:D9:47", optRoot.getAsJsonArray("signals")[0].asJsonObject.get("key").asString)
    }

    @Test
    fun flightPrefillDefaultsToAircraftAndPopulatesOwnerCallsignTailAndIcao() {
        val validIds = setOf("VEHICLE", "AIRCRAFT", "DRONE", "AGENT", "ACCESSORY", "FACILITY")
        val flightThreat = EvaluatedThreat(
            uuid = "ent-air-a66b41",
            trackUuid = "trk-air-1",
            agency = KokohoAgency.CITY_POLICE,
            label = "TPD Helicopter",
            posture = PostureColor.YELLOW,
            overallConfidence = 88,
            classificationConfidence = 88,
            spatialConfidence = 95,
            estimatedDistanceM = 1200,
            uncertaintyRadiusM = 50,
            bearingDeg = 90,
            closingVelocityMps = null,
            recurrenceSummary = "Orbiting",
            evidenceSources = listOf(
                EvidenceBadge(
                    kind = "ADSB",
                    facetKey = "adsb:icao:A66B41",
                    detail = "ADS-B",
                    weight = 90.0,
                    lastSeenMs = 1_796_780_000_000L
                )
            ),
            updatedAtMs = 1_796_780_000_000L,
            lat = 32.225,
            lon = -110.972,
            isAircraft = true,
            isHelicopter = true,
            aircraftHex = "A66B41",
            whatCode = "HELICOPTER"
        )
        // Even if an older cached DerivedEntityCardInfo had fallback subjectKindHint = "VEHICLE",
        // flight prefill must still select AIRCRAFT and hydrate all known fields.
        val staleCard = DerivedEntityCardInfo(
            subjectKindHint = "VEHICLE",
            derivedMake = "Airbus",
            derivedModel = "AS350 B3",
            derivedIdentifier = "N512TP",
            derivedCallsign = "TUCSON1",
            derivedIcaoType = "AS50",
            derivedOwner = "CITY OF TUCSON POLICE DEPT"
        )
        val prefill = KokohoReportWizard.resolveEntityPrefill(
            validSubjIds = validIds,
            existing = null,
            threat = flightThreat,
            derivedCard = staleCard,
            ambientAir = null,
            isAirborneHint = true,
            droppedLat = 32.225,
            droppedLon = -110.972
        )
        assertEquals("AIRCRAFT", prefill.subjectKind)
        assertEquals("N512TP", prefill.aircraftTail)
        assertEquals("TUCSON1", prefill.aircraftCallsign)
        assertEquals("CITY OF TUCSON POLICE DEPT", prefill.ownerName)
        assertEquals("AS50", prefill.catalogIcao)
        assertEquals("Airbus", prefill.catalogMake)
        assertEquals("AS350 B3", prefill.catalogModel)

        // Existing witness edits take precedence over derived card defaults
        val existingWitness = WitnessReportRecord(
            targetKey = "ent-air-a66b41",
            subjectKind = "AIRCRAFT",
            vehicleNumber = "N512TP",
            callsign = "AIR1",
            ownerName = "PIMA COUNTY SHERIFF DEPT",
            icaoType = "B407"
        )
        val prefillWithWitness = KokohoReportWizard.resolveEntityPrefill(
            validSubjIds = validIds,
            existing = existingWitness,
            threat = flightThreat,
            derivedCard = staleCard,
            ambientAir = KokohoHubClient.AmbientAircraftRecord(
                hex = "A66B41",
                tail = "N512TP",
                owner = "OLD OWNER"
            )
        )
        assertEquals("AIRCRAFT", prefillWithWitness.subjectKind)
        assertEquals("AIR1", prefillWithWitness.aircraftCallsign)
        assertEquals("PIMA COUNTY SHERIFF DEPT", prefillWithWitness.ownerName)
        assertEquals("B407", prefillWithWitness.catalogIcao)
    }
}
