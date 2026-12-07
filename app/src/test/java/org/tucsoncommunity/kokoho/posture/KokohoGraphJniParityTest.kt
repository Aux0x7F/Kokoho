package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.tucsoncommunity.kokoho.R
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.sdr.RadioLog
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.ui.DeviceDetailActivity
import org.tucsoncommunity.kokoho.ui.KokohoReportWizard

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class KokohoGraphJniParityTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoHubClient.clearCachedObjects()
        org.tucsoncommunity.kokoho.online.PoliceAircraft.clearTrailsForTest()
        org.tucsoncommunity.kokoho.online.PoliceAircraft.shared.clear()
        org.tucsoncommunity.kokoho.online.PoliceAircraft.latest = emptyList()
        org.tucsoncommunity.kokoho.online.PoliceAircraft.latestAt = 0L
        org.tucsoncommunity.kokoho.online.PoliceAircraft.local = emptyList()
        org.tucsoncommunity.kokoho.online.PoliceAircraft.localAt = 0L
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        DeviceRegistry.clear()
        RadioLog.clear()
    }

    @After
    fun tearDown() {
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx)
        DeviceRegistry.clear()
        RadioLog.clear()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun gate1_bareTpmsAndCommercialCoxWifiProduceZeroEntities() {
        assertTrue(
            "Compiled Rust kokoho_graph host DLL must load in JVM unit tests",
            KokohoGraphBridge.isNativeAvailable
        )
        val ontology = KokohoGraphBridge.ontologyJson()
        assertTrue(ontology.contains("EQUIPPED_VEHICLE"))
        assertTrue(ontology.contains("PRIVATE_MILITARY_CONTRACTOR"))

        KokohoGraphBridge.newSession().use { session ->
            val nowMs = 1_700_000_000_000L
            val delta = session.ingestBatch(
                listOf(
                    KokohoGraphBridge.Observation(
                        timestampMs = nowMs,
                        emitterKey = "hw:kit:tpms:schrader:aa11bb22",
                        emitterKind = KokohoGraphBridge.EmitterKind.TPMS_SENSOR,
                        lat = 32.2226,
                        lon = -110.9747,
                        rssiDbm = 22
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = nowMs,
                        emitterKey = "hw:mac:00:30:44:CC:DD:EE",
                        emitterKind = KokohoGraphBridge.EmitterKind.WIFI_AP,
                        lat = 32.2228,
                        lon = -110.9749,
                        rssiDbm = -64,
                        ssid = "CoxWiFi"
                    )
                ),
                nowMs = nowMs
            )
            val snap = session.snapshot(nowMs, "en")
            assertEquals("Bare TPMS + CoxWiFi AP must produce 0 surfaced entities", 0, snap.entities.size)
            assertTrue("Submerged emitters are tracked internally without surfacing", snap.submergedEmitterCount >= 1)
            assertTrue(delta.sealedEncounters.isEmpty())
        }
    }

    @Test
    fun gate2_cradlepointSurfacesInOneTickUpgradesInPlaceAndRetractsCleanly() {
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_100_000L
            // 1. Mobile unattributed Cradlepoint surfaces in 1 tick as "Suspicious Unknown Vehicle"
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0,
                    emitterKey = "hw:mac:00:30:44:AA:BB:CC",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.2217,
                    lon = -110.9747,
                    rssiDbm = -63
                ),
                nowMs = t0
            )
            val snap1 = session.snapshot(t0, "en")
            assertEquals(1, snap1.entities.size)
            val susp = snap1.entities.single()
            assertEquals("Suspicious Unknown Vehicle", susp.displayTitle)
            assertEquals("SUSPICIOUS", susp.agencyCode)
            assertFalse("Unattributed single-router vehicle must not persist to ledger", susp.shouldPersistLedger)
            assertTrue("agencyPillsHint must be empty when unattributed", susp.derivedCard.agencyPillsHint.isEmpty())
            assertEquals("Equipped Vehicle", susp.derivedCard.whatResolution)
            assertEquals("VEHICLE", susp.derivedCard.subjectKindHint)

            // 2. Colocated 172.7625 MHz CBP P25 upgrades the SAME entity in-place to "CBP Equipped Vehicle"
            val t1 = t0 + 4_000L
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t1,
                    emitterKey = "rf:chan:172.7625:293",
                    emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                    lat = 32.22175,
                    lon = -110.97472,
                    rssiDbm = 42,
                    labelHint = "CBP 172.7625 MHz"
                ),
                nowMs = t1
            )
            val snap2 = session.snapshot(t1, "en")
            assertEquals("Portable radio within 45m must embark onto vehicle rather than duplicating", 1, snap2.entities.size)
            val upgraded = snap2.entities.single()
            assertEquals("Entity UUID must upgrade in-place", susp.entityUuid, upgraded.entityUuid)
            assertEquals("CBP Equipped Vehicle", upgraded.displayTitle)
            assertEquals("DHS_CBP", upgraded.agencyCode)
            assertTrue("Corroborated multi-signal CBP vehicle must persist to ledger", upgraded.shouldPersistLedger)
            assertTrue("agencyPillsHint must populate once attributed", upgraded.derivedCard.agencyPillsHint.isNotEmpty())
            assertEquals(2, upgraded.derivedCard.affirmingEmittersCount)
        }

        // 3a. Clean retraction on "CoxWiFi" SSID reveal
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_200_000L
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0,
                    emitterKey = "hw:mac:00:30:44:DE:AD:01",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.2300,
                    lon = -110.9600,
                    rssiDbm = -68
                ),
                nowMs = t0
            )
            val initialUuid = session.snapshot(t0, "en").entities.single().entityUuid
            val disconfirmDelta = session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 2_000L,
                    emitterKey = "hw:mac:00:30:44:DE:AD:02",
                    emitterKind = KokohoGraphBridge.EmitterKind.WIFI_AP,
                    lat = 32.2300,
                    lon = -110.9600,
                    rssiDbm = -67,
                    ssid = "CoxWiFi"
                ),
                nowMs = t0 + 2_000L
            )
            assertTrue(
                "CoxWiFi sibling VAP must emit disconfirmed_entity_uuids",
                initialUuid in disconfirmDelta.disconfirmedEntityUuids
            )
            assertEquals(0, session.snapshot(t0 + 2_000L, "en").entities.size)
        }

        // 3b. Clean retraction on explicit is_false_positive = true
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_300_000L
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0,
                    emitterKey = "hw:mac:00:30:44:FE:ED:10",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.2400,
                    lon = -110.9500,
                    rssiDbm = -65
                ),
                nowMs = t0
            )
            val initialUuid = session.snapshot(t0, "en").entities.single().entityUuid
            val fpDelta = session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 3_000L,
                    emitterKey = "hw:mac:00:30:44:FE:ED:10",
                    emitterKind = KokohoGraphBridge.EmitterKind.WITNESS_REPORT,
                    lat = 32.2400,
                    lon = -110.9500,
                    isFalsePositive = true
                ),
                nowMs = t0 + 3_000L
            )
            assertTrue(initialUuid in fpDelta.disconfirmedEntityUuids)
            assertEquals(0, session.snapshot(t0 + 3_000L, "en").entities.size)
        }
    }

    @Test
    fun gate3And4_coMovingTpmsMultiUnitOperationRollupAndPlateSwap() {
        // Gate 3a: FleetRouter + 4x co-moving TPMS -> 1 EQUIPPED_VEHICLE with 5 submerged signals
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_400_000L
            val batch = mutableListOf(
                KokohoGraphBridge.Observation(
                    timestampMs = t0,
                    emitterKey = "hw:mac:00:30:44:55:66:70",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.2250,
                    lon = -110.9700,
                    rssiDbm = -61,
                    exactAgencyCode = "DHS_ICE"
                )
            )
            for (i in 1..4) {
                batch += KokohoGraphBridge.Observation(
                    timestampMs = t0 + 500L,
                    emitterKey = "hw:kit:tpms:schrader:wheel0$i",
                    emitterKind = KokohoGraphBridge.EmitterKind.TPMS_SENSOR,
                    lat = 32.22502,
                    lon = -110.97002,
                    rssiDbm = 25
                )
            }
            session.ingestBatch(batch, t0 + 500L)
            val snap1 = session.snapshot(t0 + 500L, "en")
            assertEquals("Fleet router + 4x TPMS must stay 1 EQUIPPED_VEHICLE", 1, snap1.entities.size)
            assertEquals(
                "Single-pass arterial TPMS must stay candidate until a second disambiguated slice",
                1,
                snap1.entities.single().derivedCard.affirmingEmittersCount
            )
            // Second separated co-moving slice (+25s): all 4 wheels disambiguate (w >= 0.70) and attach
            val batch2 = mutableListOf(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 25_000L,
                    emitterKey = "hw:mac:00:30:44:55:66:70",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.2275,
                    lon = -110.9700,
                    rssiDbm = -60,
                    exactAgencyCode = "DHS_ICE"
                )
            )
            for (i in 1..4) {
                batch2 += KokohoGraphBridge.Observation(
                    timestampMs = t0 + 25_500L,
                    emitterKey = "hw:kit:tpms:schrader:wheel0$i",
                    emitterKind = KokohoGraphBridge.EmitterKind.TPMS_SENSOR,
                    lat = 32.22752,
                    lon = -110.97002,
                    rssiDbm = 25
                )
            }
            session.ingestBatch(batch2, t0 + 25_500L)
            val snap = session.snapshot(t0 + 25_500L, "en")
            assertEquals("Fleet router + 4x TPMS must fuse into 1 EQUIPPED_VEHICLE", 1, snap.entities.size)
            val veh = snap.entities.single()
            assertEquals("EQUIPPED_VEHICLE", veh.whatCode)
            assertEquals("DHS_ICE", veh.agencyCode)
            assertEquals(5, veh.derivedCard.affirmingEmittersCount)
            assertTrue(veh.derivedCard.affirmingSummary.contains("1 Fleet Router"))
            assertTrue(veh.derivedCard.affirmingSummary.contains("4 TPMS Sensors"))
        }

        // Gate 3b: Multi-unit Federal Operation rollup
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_500_000L
            session.ingestBatch(
                listOf(
                    KokohoGraphBridge.Observation(
                        timestampMs = t0,
                        emitterKey = "hw:mac:00:30:44:11:22:10",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2100,
                        lon = -110.9800,
                        rssiDbm = -62,
                        exactAgencyCode = "DHS_ICE"
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = t0 + 1_000L,
                        emitterKey = "hw:mac:00:30:44:33:44:20",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2108,
                        lon = -110.9806,
                        rssiDbm = -65,
                        exactAgencyCode = "DHS_CBP"
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = t0 + 2_000L,
                        emitterKey = "adsb:icao:A022E9",
                        emitterKind = KokohoGraphBridge.EmitterKind.AIRCRAFT_TRANSPONDER,
                        lat = 32.2115,
                        lon = -110.9810,
                        altM = 450.0,
                        isCircling = true,
                        claimedWhat = "HELICOPTER",
                        exactAgencyCode = "DHS_AMO",
                        identifier = "N142CS"
                    )
                ),
                nowMs = t0 + 2_000L
            )
            val snap = session.snapshot(t0 + 2_000L, "en")
            assertEquals(3, snap.entities.size)
            assertEquals("Multi-unit scene must synthesize 1 Operation rollup", 1, snap.activeOperations.size)
            val op = snap.activeOperations.single()
            assertTrue("Operation headline expected Federal Operation, got '${op.headline}'", op.headline.contains("Operation"))
            assertTrue("Operation tally line expected Equipped Vehicles, got '${op.tallyLine}'", op.tallyLine.contains("Equipped Vehicles"))
            assertEquals(3, op.entityUuids.size)
        }

        // Gate 4: Bidirectional LICENSE_PLATE swap (MintedPlateAsset + activePlate + priorPlates)
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_700_000_600_000L
            // Vehicle 1: Chevrolet Tahoe at Spot A with plate AZ 777XYZ
            session.ingestBatch(
                listOf(
                    KokohoGraphBridge.Observation(
                        timestampMs = t0,
                        emitterKey = "hw:mac:00:30:44:70:80:90",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2000,
                        lon = -110.9900,
                        rssiDbm = -60,
                        exactAgencyCode = "DHS_ICE",
                        makeModel = "Chevrolet Tahoe"
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = t0 + 500L,
                        emitterKey = "plate:AZ 777XYZ",
                        emitterKind = KokohoGraphBridge.EmitterKind.LICENSE_PLATE,
                        lat = 32.2000,
                        lon = -110.9900,
                        exactAgencyCode = "DHS_ICE",
                        makeModel = "Chevrolet Tahoe"
                    )
                ),
                nowMs = t0 + 500L
            )
            val snapA = session.snapshot(t0 + 500L, "en")
            assertEquals(1, snapA.entities.size)
            val tahoe = snapA.entities.single()
            assertEquals("AZ 777XYZ", tahoe.activePlate)
            assertEquals("Chevrolet", tahoe.derivedCard.derivedMake)
            assertEquals("Tahoe", tahoe.derivedCard.derivedModel)

            // Vehicle 2: Ford Explorer 3 km away at Spot B now wearing the swapped plate AZ 777XYZ
            val t1 = t0 + 120_000L
            val swapDelta = session.ingestBatch(
                listOf(
                    KokohoGraphBridge.Observation(
                        timestampMs = t1,
                        emitterKey = "hw:mac:00:30:44:91:92:93",
                        emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                        lat = 32.2300,
                        lon = -110.9500,
                        rssiDbm = -59,
                        exactAgencyCode = "DHS_ICE",
                        makeModel = "Ford Explorer"
                    ),
                    KokohoGraphBridge.Observation(
                        timestampMs = t1 + 500L,
                        emitterKey = "plate:AZ 777XYZ",
                        emitterKind = KokohoGraphBridge.EmitterKind.LICENSE_PLATE,
                        lat = 32.2300,
                        lon = -110.9500,
                        exactAgencyCode = "DHS_ICE",
                        makeModel = "Ford Explorer"
                    )
                ),
                nowMs = t1 + 500L
            )
            assertTrue(
                "Swapping plate across vehicles must emit plate_swapped event (got ${swapDelta.events.map { it.kind }})",
                swapDelta.events.any { it.kind.equals("plate_swapped", ignoreCase = true) || it.kind.equals("PlateSwapped", ignoreCase = true) }
            )
            val snapB = session.snapshot(t1 + 500L, "en")
            assertEquals(2, snapB.entities.size)
            val tahoeAfter = snapB.entities.first { it.entityUuid == tahoe.entityUuid }
            val explorerAfter = snapB.entities.first { it.entityUuid != tahoe.entityUuid }
            assertNull("Prior vehicle must release activePlate after swap", tahoeAfter.activePlate)
            assertTrue("Prior vehicle must retain swapped plate in priorPlates", "AZ 777XYZ" in tahoeAfter.priorPlates)
            assertEquals("AZ 777XYZ", explorerAfter.activePlate)
            assertEquals(1, snapB.plateAssets.size)
            assertEquals(2, snapB.plateAssets.single().mountSpans.size)
        }
    }

    @Test
    fun androidEngineLedgerDetailCardReportWizardAndMilitaryPmcParity() {
        val nowMs = System.currentTimeMillis()
        val geo = DeviceRegistry.GeoSample(nowMs, 32.2217, -110.9747)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        DeviceRegistry.report(
            Advert(
                mac = "00:30:44:AA:BB:CC",
                source = Advert.Source.WIFI,
                rssi = -62,
                name = null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false),
                timestamp = nowMs
            ),
            emptyList(),
            idWifi,
            "Cradlepoint",
            null,
            geo,
            nowMs,
            here = geo
        )

        val snap = KokohoPostureEngine.evaluate(ctx, nowMs)
        val susp = snap.mapThreats.firstOrNull { it.hardwareIdentifier?.startsWith("00:30:44:AA:BB") == true }
        assertNotNull("Mobile unattributed 00:30:44 router must surface immediately in mapThreats", susp)
        assertEquals(KokohoAgency.SUSPICIOUS, susp!!.agency)
        assertEquals("Suspicious Unknown Vehicle", susp.label)
        assertFalse("Unattributed Suspicious Unknown Vehicle must NOT write to SQLite ledger", susp.shouldPersistLedger)
        assertNull("SQLite ledger must remain empty for shouldPersistLedger == false", KokohoEntityLedger.findByUuid(ctx, susp.uuid))
        assertNotNull("DerivedEntityCardInfo must be attached to EvaluatedThreat", susp.derivedCard)
        assertEquals("Equipped Vehicle", susp.derivedCard!!.whatResolution)
        assertTrue(susp.derivedCard!!.agencyPillsHint.isEmpty())

        // Verify DeviceDetailActivity renders DERIVED ENTITY RESOLUTION directly above Submit Report (even with witness == null)
        val detailIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:${susp.uuid}")
        val detailCtrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, detailIntent).setup()
        try {
            val detailAct = detailCtrl.get()
            val allText = collectAllTexts(detailAct.window.decorView)
            val derivedIdx = allText.indexOfFirst {
                it.contains("ENTITY SUMMARY", ignoreCase = true) ||
                    it.contains("DERIVED ENTITY RESOLUTION", ignoreCase = true)
            }
            val submitIdx = allText.indexOfFirst { it.equals("Submit Report", ignoreCase = true) }
            assertTrue("ENTITY SUMMARY card must be rendered", derivedIdx >= 0)
            assertTrue("Submit Report button must be rendered", submitIdx > derivedIdx)
            assertTrue(allText.any { it.contains("Equipped Vehicle") })
            assertTrue(allText.any {
                it.contains("Cradlepoint", ignoreCase = true) ||
                    it.contains("CONTRIBUTING EVIDENCE", ignoreCase = true) ||
                    it.contains("signal", ignoreCase = true)
            })
        } finally {
            detailCtrl.pause().stop().destroy()
        }

        // Verify KokohoReportWizard does NOT pre-select DHS/ICE/CBP pills for unattributed/suspicious entities
        val hostCtrl = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        try {
            val hostAct = hostCtrl.get()
            hostAct.setTheme(R.style.Theme_Kokoho)
            KokohoReportWizard.open(
                activity = hostAct,
                mode = KokohoReportWizard.Mode.CONFIRM_ADJUST,
                existingEntityUuid = susp.uuid,
                initialAgency = susp.agency,
                droppedLat = 32.2217,
                droppedLon = -110.9747
            ) {}
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val dialogDecor = ShadowDialog.getLatestDialog().window!!.decorView
            val dialogTexts = collectAllTexts(dialogDecor)
            assertFalse("Unattributed wizard must NEVER pre-select 'DHS  ×' pill", dialogTexts.any { it == "DHS  ×" })
            assertFalse("Unattributed wizard must NEVER pre-select 'ICE  ×' pill", dialogTexts.any { it == "ICE  ×" })
            assertFalse("Unattributed wizard must NEVER pre-select 'CBP  ×' pill", dialogTexts.any { it == "CBP  ×" })
            ShadowDialog.getLatestDialog().dismiss()
        } finally {
            hostCtrl.pause().stop().destroy()
        }

        // Verify ATAC / adversary-air contractor classifies as MILITARY (never DHS_AMO) and PCSD display naming
        assertEquals(
            KokohoAgency.MILITARY,
            KokohoSignatures.classifyAircraftAgency(
                owner = "AIRBORNE TACTICAL ADVANTAGE COMPANY",
                registration = "N404AX",
                callsign = "MRF1",
                hitLabel = null,
                type = "KFIR",
                hex = "a4bc99",
                speedKt = 310.0,
                isCircling = false
            )
        )
        assertEquals(KokohoAgency.MILITARY, KokohoAgency.fromCode("PRIVATE_MILITARY_CONTRACTOR"))
        val countyNode = KokohoSignatures.ORG_UNIT_TREE.first { it.id == "COUNTY" }
        val sheriffNode = countyNode.children.first { it.id == "COUNTY_SHERIFF" }
        assertEquals("County Sheriff", sheriffNode.displayLabel("AZ"))

        // Verify DeviceRegistry O(1) sibling-AP name lookup
        DeviceRegistry.report(
            Advert(mac = "00:30:44:74:AB:83", source = Advert.Source.WIFI, rssi = -64, name = "PCSD-Vehicle", timestamp = nowMs),
            emptyList(),
            idWifi,
            "Cradlepoint",
            null,
            geo,
            nowMs
        )
        assertEquals("PCSD-Vehicle", DeviceRegistry.knownNameOf("06:30:44:74:AB:84"))
    }

    @Test
    fun v140SingleBrainZebraCradlepointAirHexesAirborneCueAndVerificationBasis() {
        val nowMs = 1_795_800_000_000L
        KokohoSignatures.setEnabledAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setMapVisibleAgencies(ctx, KokohoAgency.entries.toSet())
        KokohoSignatures.setAdsbEnabled(ctx, true)

        val userLoc = android.location.Location("gps").apply {
            latitude = 32.2226
            longitude = -110.9747
            accuracy = 6.0f
            speed = 0.0f
            time = nowMs
        }
        org.tucsoncommunity.kokoho.service.ScanForegroundService.setLastFixForTest(userLoc)

        // 1. Unclamped /v1/trends request loads all flights in sector view (alerts stay gated separately)
        val trendsPath = KokohoHubClient.buildTrendsRequestPath(ctx, userLoc)
        assertFalse("Map /v1/trends must not clip visible flights by air_hexes, got $trendsPath", trendsPath.contains("&air_hexes="))
        val hexCsv = KokohoGraphBridge.hexRes5DiskCsv(userLoc.latitude, userLoc.longitude, 45_000.0).trim()
        assertTrue(hexCsv.isNotEmpty() && hexCsv.split(',').all { it.toLongOrNull() != null })

        // 2. Single-brain Zebra + Cradlepoint fusion WITHOUT legacy v5 duplicate minting!
        val geo = DeviceRegistry.GeoSample(nowMs, 32.2228, -110.9745)
        val idWifi = DeviceIntel.Identity("WiFi access point", emptyList())
        val idBle = DeviceIntel.Identity("BLE peripheral", emptyList())
        val routerMac = "00:30:44:77:88:90"
        val zebraMac = "94:FB:29:44:55:66"
        val legacyV5RouterUuid = KokohoPostureEngine.deterministicUuidV5("hw:mac:$routerMac")
        val legacyV5ZebraUuid = KokohoPostureEngine.deterministicUuidV5("hw:kit:printer:$zebraMac")

        DeviceRegistry.report(
            Advert(
                mac = routerMac,
                source = Advert.Source.WIFI,
                rssi = -64,
                name = null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = nowMs - 1_800_000L),
                timestamp = nowMs
            ),
            emptyList(),
            idWifi,
            "Cradlepoint",
            null,
            geo,
            nowMs,
            here = geo
        )
        DeviceRegistry.report(
            Advert(
                mac = zebraMac,
                source = Advert.Source.BLE,
                rssi = -66,
                name = "ZEBRA ZQ521",
                timestamp = nowMs
            ),
            emptyList(),
            idBle,
            "Zebra Technologies",
            null,
            geo,
            nowMs,
            here = geo
        )

        // Also feed solo unverified 806.9875 MHz :ANY (must be suppressed) and 169.1625 MHz AIR 4 + aircraft without hex (zero adsb:icao:<uuid>!)
        val band800 = org.tucsoncommunity.kokoho.sdr.RadioWatch.Band("800", 806_000_000L, 814_000_000L, org.tucsoncommunity.kokoho.sdr.RadioWatch.Kind.SHARED)
        val bandVhf = org.tucsoncommunity.kokoho.sdr.RadioWatch.Band("VHF", 162_000_000L, 174_000_000L, org.tucsoncommunity.kokoho.sdr.RadioWatch.Kind.SHARED)
        DeviceRegistry.clear() // First verify solo 806.9875 MHz with NO vehicle is suppressed
        RadioLog.observe(
            org.tucsoncommunity.kokoho.sdr.RadioWatch.Event(806_987_500L, 38, band800, 82, p25Nac = null),
            "PS-800-IN",
            3,
            nowMs,
            32.2226,
            -110.9747
        )
        val soloRfSnap = KokohoPostureEngine.evaluate(ctx, nowMs)
        assertTrue(
            "Solo unverified 806.9875 MHz :ANY must NOT mint a standalone threat",
            soloRfSnap.activeThreats.none { it.evidenceSources.any { b -> b.facetKey.contains("806987500") } }
        )
        assertTrue(
            "Solo unverified 806.9875 MHz :ANY must NOT queue for Hub upload",
            KokohoPostureEngine.latestRawObservationsForTest().none { it.facetKey.contains("806987500") }
        )

        // Now report Cradlepoint + Zebra + Hub aircraft (with blank aircraftHex) + 169.1625 MHz AIR 4 cue
        RadioLog.clear()
        KokohoPostureEngine.clearLocalState()
        org.tucsoncommunity.kokoho.service.ScanForegroundService.setLastFixForTest(userLoc)
        DeviceRegistry.report(
            Advert(
                mac = routerMac,
                source = Advert.Source.WIFI,
                rssi = -64,
                name = null,
                wifi = Advert.WifiInfo(5180, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = nowMs - 1_800_000L),
                timestamp = nowMs
            ),
            emptyList(),
            idWifi,
            "Cradlepoint",
            null,
            geo,
            nowMs,
            here = geo
        )
        DeviceRegistry.report(
            Advert(mac = zebraMac, source = Advert.Source.BLE, rssi = -66, name = "ZEBRA ZQ521", timestamp = nowMs),
            emptyList(),
            idBle,
            "Zebra Technologies",
            null,
            geo,
            nowMs,
            here = geo
        )
        KokohoHubClient.ingestThreatObjectJson(
            """
            {
              "uuid": "01966a10-9999-7000-8000-abcdef012345",
              "track_uuid": "01966a10-9999-7000-8000-abcdef012345",
              "updated_at_ms": $nowMs,
              "what_code": "HELICOPTER",
              "should_persist_ledger": false,
              "confidence": { "overall": 0.90, "classification": 0.92, "spatial": 0.90, "temporal_freshness": 1.0 },
              "location": { "lat": 32.2260, "lon": -110.9720, "uncertainty_radius_m": 35.0, "h3_res8": 614259430555648001, "propagation_class": "AIRBORNE" },
              "classification": {
                "master_group": "DHS",
                "category": "DHS_AMO",
                "label": "CBP Air & Marine AS350 (N63LU)",
                "recurrence_summary": "CBP Air & Marine AS350 (N63LU)",
                "evidence_sources": [{ "kind": "ADSB_AIR", "facet_key": "CALL:N63LU", "detail": "N63LU", "weight": 0.95, "last_seen_ms": $nowMs }]
              }
            }
            """.trimIndent()
        )
        RadioLog.observe(
            org.tucsoncommunity.kokoho.sdr.RadioWatch.Event(169_162_500L, 34, bandVhf, 80, p25Nac = 0x293),
            "AIR 4",
            3,
            nowMs,
            32.2226,
            -110.9747
        )

        val fusedSnap = KokohoPostureEngine.evaluate(ctx, nowMs)
        val groundVehicles = fusedSnap.activeThreats.filter { !it.isAircraft }
        assertEquals("Zebra + Cradlepoint must fuse into strictly 1 single-brain ground entity (no v5 duplicate)", 1, groundVehicles.size)
        val singleVehicle = groundVehicles.single()
        assertFalse("Must use v7 KokohoGraphBridge entity UUID, never legacy v5 router UUID", singleVehicle.uuid == legacyV5RouterUuid)
        assertFalse("Must never mint legacy v5 Zebra kit UUID", fusedSnap.mapThreats.any { it.uuid == legacyV5ZebraUuid })
        assertEquals(KokohoAgency.POLICE, singleVehicle.agency)
        assertTrue("Citation Printer capability must be attached", "Citation Printer" in singleVehicle.capabilities)
        assertTrue("Entity uncertainty must come from KokohoGraphBridge (>= 20m), never 6m phone GPS accuracy", singleVehicle.uncertaintyRadiusM >= 20)

        // Verify zero adsb:icao:<uuid> fabrication and zero aircraft rows in KokohoEntityLedger!
        val airThreats = fusedSnap.mapThreats.filter { it.isAircraft }
        assertEquals(1, airThreats.size)
        val amoHeli = airThreats.single()
        assertTrue(
            "Must NEVER fabricate adsb:icao:<uuid> when aircraftHex is null",
            amoHeli.evidenceSources.none { it.facetKey.contains("01966a10-9999", ignoreCase = true) }
        )
        assertTrue(
            "169.1625 MHz AIR 4 cue must attach onto in-range aircraft rather than dropping a ground pin",
            amoHeli.evidenceSources.any { it.kind == "RF_AIRBAND" || it.facetKey.contains("169162500") || it.detail.contains("169.1625") }
        )
        assertTrue(
            "KokohoEntityLedger must contain 0 aircraft rows",
            KokohoEntityLedger.getWithinRollingWindow(ctx, nowMs, 86_400_000L).none { it.isAircraft }
        )

        // 3. Immediate < 50ms cached map snapshot check
        val immediateSnap = KokohoPostureEngine.peekImmediateMapSnapshot(ctx, nowMs)
        assertNotNull("peekImmediateMapSnapshot must return immediately from RAM", immediateSnap)
        assertTrue(immediateSnap!!.mapThreats.any { it.uuid == singleVehicle.uuid })

        // 4. Converged Report Wizard normalized fields serialization
        val serializedWitness = KokohoHubClient.serializeWitnessReportJson(
            WitnessReportRecord(
                targetKey = singleVehicle.uuid,
                entityUuid = singleVehicle.uuid,
                agencyCode = "CITY_POLICE",
                agencyPills = listOf("Local LE", "Police"),
                suspicionRating = 1.0,
                reportKind = "SIGHTING",
                subjectKind = "VEHICLE",
                locationMode = "COORDS",
                lat = 32.2226,
                lon = -110.9747
            )
        )
        assertTrue(serializedWitness.contains("\"suspicion_rating\":1.0"))
        assertTrue(serializedWitness.contains("\"location_mode\":\"COORDS\""))
        assertTrue(serializedWitness.contains("\"agency_pills\":[\"Local LE\",\"Police\"]"))

        org.tucsoncommunity.kokoho.service.ScanForegroundService.setLastFixForTest(null)
        KokohoHubClient.clearCachedObjects()
    }

    @Test
    fun v053_directedWeightedCorrelationJniAndEncounterSliceSerialization() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        // 1. Real JNI parity check: Vehicle A (DHS_CBP) -> Agent 1 (1-hop promotion) does NOT drag
        // nearby Vehicle B (SUSPICIOUS) into DHS_CBP, while emitting weighted VehicleToVehicle edge + contextual_affinities.
        KokohoGraphBridge.newSession().use { session ->
            val t0 = 1_796_431_000_000L
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0,
                    emitterKey = "00:30:44:AA:21:01",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.22100,
                    lon = -110.97100,
                    observerLat = 32.22100,
                    observerLon = -110.97100,
                    rssiDbm = -55
                ),
                nowMs = t0
            )
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 500L,
                    emitterKey = "RADIO 163.7000 MHz",
                    emitterKind = KokohoGraphBridge.EmitterKind.PORTABLE_RADIO,
                    lat = 32.22100,
                    lon = -110.97100,
                    observerLat = 32.22100,
                    observerLon = -110.97100,
                    rssiDbm = 30,
                    claimedWho = "DHS_CBP",
                    rfP25Verified = true
                ),
                nowMs = t0 + 500L
            )
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 1_000L,
                    emitterKey = "00:25:DF:AA:21:02",
                    emitterKind = KokohoGraphBridge.EmitterKind.BODYCAM,
                    lat = 32.22107,
                    lon = -110.97100,
                    observerLat = 32.22107,
                    observerLon = -110.97100,
                    rssiDbm = -58,
                    deviceTypeHint = "Axon BLE 0x034D"
                ),
                nowMs = t0 + 1_000L
            )
            session.ingest(
                KokohoGraphBridge.Observation(
                    timestampMs = t0 + 1_500L,
                    emitterKey = "00:30:44:BB:31:01",
                    emitterKind = KokohoGraphBridge.EmitterKind.FLEET_ROUTER,
                    lat = 32.22130,
                    lon = -110.97100,
                    observerLat = 32.22130,
                    observerLon = -110.97100,
                    rssiDbm = -60
                ),
                nowMs = t0 + 1_500L
            )
            val snap = session.snapshot(t0 + 2_000L, "en")
            val vehA = snap.entities.first { it.derivedCard.constituentEmitterKeys.any { k -> k.contains("AA:21:01") } }
            val ag1 = snap.entities.first { it.derivedCard.constituentEmitterKeys.any { k -> k.contains("AA:21:02") } }
            val vehB = snap.entities.first { it.derivedCard.constituentEmitterKeys.any { k -> k.contains("BB:31:01") } }

            assertEquals("DHS_CBP", vehA.agencyCode)
            assertEquals("DHS_CBP", vehA.intrinsicAgencyCode)
            assertEquals("DHS_CBP", ag1.agencyCode)
            assertEquals("SUSPICIOUS", ag1.intrinsicAgencyCode)
            assertEquals("SUSPICIOUS", vehB.agencyCode)
            assertEquals("SUSPICIOUS", vehB.intrinsicAgencyCode)
            assertTrue(
                "Vehicle B must carry weighted VehicleToVehicle contextual affinity to DHS_CBP",
                vehB.contextualAffinities.any { it.agencyCode == "DHS_CBP" && it.edgeKind == "VEHICLE_TO_VEHICLE" && it.weight > 0.4f }
            )
            assertTrue(
                "GraphSnapshot must expose weighted directed edges over JNI",
                snap.directedEdges.any { it.edgeKind == "VEHICLE_TO_VEHICLE" && !it.promotesAgency }
            )
        }

        // 2. Tier-2 Encounter Slice wire JSON builder verification
        val sliceJson = KokohoHubClient.buildEncounterSlicePayloadJson(
            context = ctx,
            observerLat = 32.2211,
            observerLon = -110.9711,
            observations = listOf(
                KokohoHubClient.EncounterSliceObsWire(
                    modality = "WIFI",
                    primaryFacet = "00:30:44:77:88:01",
                    agency = KokohoAgency.SUSPICIOUS,
                    label = "Equipped Vehicle",
                    signalDb = -56
                ),
                KokohoHubClient.EncounterSliceObsWire(
                    modality = "TPMS",
                    primaryFacet = "tpms:FORD:77880011",
                    agency = KokohoAgency.UNKNOWN,
                    label = "Ford TPMS",
                    signalDb = -62,
                    isSubmergedContext = true
                )
            ),
            localLinks = listOf(
                KokohoHubClient.EncounterSliceLocalLinkWire(
                    fromEmitterKey = "00:30:44:77:88:01",
                    toEmitterKey = "tpms:FORD:77880011",
                    linkKind = "CO_MOVING",
                    weight = 0.88f
                )
            ),
            adapterClass = "INTERNAL_WIFI",
            sliceEpochMs = 1_796_431_000_000L
        )
        assertTrue(sliceJson.contains("\"observations\""))
        assertTrue(sliceJson.contains("\"local_links\""))
        assertTrue(sliceJson.contains("\"is_submerged_context\":true"))
        assertTrue(sliceJson.contains("\"adapter_class\":\"INTERNAL_WIFI\""))
    }

    private fun collectAllTexts(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) out += t
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }
}
