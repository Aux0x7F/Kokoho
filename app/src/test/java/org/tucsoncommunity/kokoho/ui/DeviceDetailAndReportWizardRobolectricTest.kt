package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.tucsoncommunity.kokoho.posture.KokohoAgency
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoEntityLedger
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.RecentSignalRingBuffer

/**
 * End-to-end Robolectric UI surface verification for real Hub `/v1/trends` flight entities:
 *  1. Ingests real `N9257H` Hub `/v1/trends` JSON (3.5h old, so `threat == null` & `graphEntity == null`).
 *  2. Launches the real [DeviceDetailActivity] and verifies all rendered Aircraft Entity Summary rows
 *     (Tail, Registered Owner, Aircraft/ICAO Type, Callsign, ICAO Hex, Flight Profile, Attribution Basis)
 *     and real ADS-B Contributing Evidence (never the fallback "Point report..." stub).
 *  3. Clicks through to [KokohoReportWizard] and verifies the actual rendered [EditText], [TextView],
 *     and [CheckBox] widgets are prefilled from Hub metadata (both via [DeviceDetailActivity] and directly
 *     from map-footer launch without an explicit `initialDerivedCard`).
 *  4. Submits an edited Owner and verifies the outbound `/v1/witness` JSON carries `owner_name`, `callsign`,
 *     `icao_type`, and vendor-masked `packet_snapshot_json`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class DeviceDetailAndReportWizardRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoSignatures.ensureLoaded(ctx)
        KokohoSignatures.clearWitnessAndConfirmedCacheInMemory()
        KokohoDatabaseV2.replaceAllUserReports(ctx, emptyList(), synchronous = true)
        KokohoEntityLedger.clearAll(null)
        KokohoHubClient.clearCachedObjects()
        RecentSignalRingBuffer.clear()
        ShadowDialog.reset()
    }

    @After
    fun tearDown() {
        ShadowDialog.reset()
        KokohoHubClient.clearCachedObjects()
        RecentSignalRingBuffer.clear()
    }

    private fun collectViews(root: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return out
    }

    private fun findTextView(root: View, predicate: (TextView) -> Boolean): TextView? =
        collectViews(root).filterIsInstance<TextView>().firstOrNull(predicate)

    private fun findEditTextByHint(root: View, hintPart: String): EditText? =
        collectViews(root).filterIsInstance<EditText>().firstOrNull {
            it.hint?.toString()?.contains(hintPart, ignoreCase = true) == true
        }

    private fun seedRealN9257HTrends(nowMs: Long): String {
        val uuid = "2179e863-5ade-5dbc-ad68-e907fbc2a8e3"
        val endedAt = nowMs - (3 * 3_600_000L + 26 * 60_000L) // 3h 26m ago -> NOT an active live head
        val startedAt = endedAt - 40 * 60_000L
        val trendsJson = """
            {
              "server_time_ms": $nowMs,
              "catalog_revision": $nowMs,
              "tracks": [
                {
                  "track_uuid": "trk-n9257h-1",
                  "entity_uuid": "$uuid",
                  "category": "CITY_POLICE",
                  "label": "Police (N9257H · T182)",
                  "started_at_ms": $startedAt,
                  "ended_at_ms": $endedAt,
                  "avg_velocity_mps": 56.1,
                  "simplified_polyline": [
                    [33.4484, -112.0740, $startedAt, 1100.0],
                    [31.98949, -110.49835, $endedAt, 1065.0]
                  ],
                  "flight_phase": "LOW_PASS",
                  "alt_agl_ft": 1065.0,
                  "speed_mps": 56.1
                }
              ],
              "entities": [
                {
                  "entity_uuid": "$uuid",
                  "primary_facet_key": "adsb:icao:ACD412",
                  "category": "CITY_POLICE",
                  "label": "Police (N9257H · T182)",
                  "first_seen_ms": $startedAt,
                  "last_seen_ms": $endedAt,
                  "sighting_count": 154,
                  "estimated_lat": 31.98949,
                  "estimated_lon": -110.49835,
                  "uncertainty_radius_m": 25.0,
                  "corroboration_count": 1,
                  "what_code": "FIXED_WING",
                  "flight_phase": "LOW_PASS",
                  "alt_agl_ft": 1065.0,
                  "speed_mps": 56.1,
                  "facets": [
                    "adsb:icao:ACD412",
                    "adsb:tail:N9257H",
                    "air:gs_kt:109",
                    "CALL:N9257H",
                    "OUI:AIR",
                    "air:flight_phase:LOW_PASS",
                    "air:alt_ft_agl:1065",
                    "air:exact_agency:CITY_POLICE",
                    "air:model:C82S",
                    "air:owner:TAF AERIAL SERVICES LLC",
                    "air:callsign:N9257H",
                    "air:match_source:Airframe Catalog",
                    "air:make:Cessna",
                    "air:model_name:T182",
                    "air:reg_kind:CORPORATION",
                    "air:kind:FIXED_WING"
                  ],
                  "derived_card": {
                    "what_resolution": "Fixed-Wing Aircraft",
                    "who_resolution": "Police (82%)",
                    "what_ref": "what:fixed_wing",
                    "who_ref": "who:city_police",
                    "subject_kind_hint": "AIRCRAFT",
                    "agency_pills_hint": ["Local LE", "Police"],
                    "derived_make": "Cessna",
                    "derived_model": "T182",
                    "derived_identifier": "N9257H",
                    "derived_callsign": "N9257H",
                    "derived_icao_type": "C82S",
                    "derived_owner": "TAF AERIAL SERVICES LLC",
                    "kinematic_state": "Mobile",
                    "affirming_emitters_count": 2,
                    "affirming_summary": "1 Transponder",
                    "constituent_emitter_keys": ["adsb:icao:ACD412", "adsb:tail:N9257H"],
                    "evidence_descriptors": [
                      {
                        "facet_key": "adsb:icao:ACD412",
                        "headline": "ADS-B Transponder · N9257H",
                        "subtext": "ICAO ACD412 · 1090ES / UAT · Callsign N9257H · Match: Airframe Catalog",
                        "modality": "ADSB",
                        "tier": 1,
                        "vendor": "TAF AERIAL SERVICES LLC",
                        "ssid_or_alpha": "N9257H",
                        "make_model": "Cessna T182",
                        "agency_hint": "CITY_POLICE",
                        "weight": 0.95,
                        "last_seen_ms": $endedAt
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        KokohoHubClient.applyTrendsSnapshotBody(
            app = ctx,
            body = trendsJson,
            nowMs = nowMs,
            minThreat = 1,
            includeMilitary = true,
            explicitWindowMs = 24 * 3_600_000L
        )
        return uuid
    }

    @Test
    fun historicalFlightDetailsAndConfirmAdjustRenderAndPrefillAllKnownAircraftFields() {
        val nowMs = System.currentTimeMillis()
        val uuid = seedRealN9257HTrends(nowMs)

        // Seed an ambient vehicle TCU so we also verify opt-out ambient wireless snapshot on submit
        RecentSignalRingBuffer.updateSensorPosture(
            internalWifiActive = true,
            bleActive = true,
            gpsAccuracyM = 8.0,
            nowMs = nowMs
        )
        RecentSignalRingBuffer.record(
            context = ctx,
            facetKey = "hw:mac:00:54:AF:15:37:EF",
            tier = KokohoSignatures.WatchlistTier.AMBIENT,
            modality = "INTERNAL_WIFI",
            signalDb = -66.0,
            label = "Hotspot37EF",
            timestampMs = nowMs - 2_000L,
            freqMhz = 2437
        )

        val detailIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$uuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, detailIntent).setup()
        try {
            val act = ctrl.get()
            val detailTexts = collectViews(act.window.decorView)
                .filterIsInstance<TextView>()
                .map { it.text?.toString().orEmpty() }
                .filter { it.isNotBlank() }

            // 1. Verify Entity Summary renders rich human-readable aircraft fields
            assertTrue("Must render Tail / Registration row: $detailTexts", detailTexts.any { it == "Tail / Registration" })
            assertTrue("Must render N9257H value", detailTexts.any { it.contains("N9257H") })
            assertTrue("Must render Registered Owner row", detailTexts.any { it == "Registered Owner" })
            assertTrue("Must render TAF AERIAL SERVICES LLC", detailTexts.any { it.contains("TAF AERIAL SERVICES LLC") })
            assertTrue("Must render Aircraft row with Cessna T182 (C82S)", detailTexts.any { it.contains("Cessna T182 (C82S)") })
            assertTrue("Must render ICAO Hex ACD412", detailTexts.any { it == "ACD412" })
            assertTrue(
                "Must render Flight Profile (1,065 ft AGL, 109 kt, Low Pass)",
                detailTexts.any { it.contains("1,065 ft AGL") && it.contains("109 kt") && it.contains("Low Pass") }
            )
            assertTrue("Must render Attribution Basis Airframe Catalog", detailTexts.any { it == "Airframe Catalog" })

            // 2. Verify Contributing Evidence shows real ADS-B evidence, NOT the "Point report..." stub
            assertFalse(
                "Must NOT show empty point report fallback for ADS-B flight",
                detailTexts.any { it.contains("no passive RF/BLE/Wi-Fi constituent devices attached", ignoreCase = true) }
            )
            assertTrue(
                "Must render ADS-B evidence headline/descriptor",
                detailTexts.any { it.contains("ADS-B", ignoreCase = true) || it.contains("ACD412", ignoreCase = true) }
            )

            // 3. Open Confirm / Adjust directly via Map-footer style call (NO initialDerivedCard passed)
            //    to prove KokohoReportWizard hydrates directly from KokohoHubClient trends cache too!
            val dialog = KokohoReportWizard.open(
                activity = act,
                mode = KokohoReportWizard.Mode.CONFIRM_ADJUST,
                existingEntityUuid = uuid,
                initialAgency = KokohoAgency.CITY_POLICE,
                droppedLat = 31.98949,
                droppedLon = -110.49835,
                onSubmitted = {}
            )
            val dlgRoot = dialog.window?.decorView
            assertNotNull("Report wizard dialog must have decorView", dlgRoot)

            val tailInput = findEditTextByHint(dlgRoot!!, "Tail / N-Number")
            val callsignInput = findEditTextByHint(dlgRoot, "Callsign")
            val ownerInput = findEditTextByHint(dlgRoot, "Owner / Registered Operator")
            val coordsInput = findEditTextByHint(dlgRoot, "Latitude, Longitude")

            assertNotNull("Aircraft Tail input must be visible (Aircraft tab auto-selected)", tailInput)
            assertNotNull("Aircraft Callsign input must be visible", callsignInput)
            assertNotNull("Aircraft Owner input must be visible", ownerInput)
            assertEquals("N9257H", tailInput!!.text.toString())
            assertEquals("N9257H", callsignInput!!.text.toString())
            assertEquals("TAF AERIAL SERVICES LLC", ownerInput!!.text.toString())
            assertTrue(
                "Coords must be prefilled",
                coordsInput?.text?.toString()?.contains("31.98949") == true
            )

            val dlgTexts = collectViews(dlgRoot).filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("Must prefill Cessna chip: $dlgTexts", dlgTexts.any { it == "Cessna x" })
            assertTrue("Must prefill T182 chip: $dlgTexts", dlgTexts.any { it == "T182 x" })
            assertTrue("Must prefill ICAO C82S chip: $dlgTexts", dlgTexts.any { it == "ICAO C82S x" })

            val ambientChk = collectViews(dlgRoot).filterIsInstance<CheckBox>().firstOrNull {
                it.text?.toString()?.contains("Include nearby wireless context", ignoreCase = true) == true
            }
            assertNotNull("Opt-out ambient checkbox must be rendered", ambientChk)
            assertTrue("Opt-out ambient checkbox must be checked by default", ambientChk!!.isChecked)

            // 4. Edit Owner and click real Submit Report button -> verify outbound JSON payload
            ownerInput.setText("TUCSON POLICE AVIATION UNIT")
            val submitBtn = findTextView(dlgRoot) { it.text?.toString().equals("Submit Report", ignoreCase = true) }
            assertNotNull("Submit Report button must be present", submitBtn)
            submitBtn!!.performClick()

            val outbound = KokohoHubClient.lastSubmittedWitnessJsonForTest
            assertNotNull("Submitting report must serialize outbound witness JSON", outbound)
            assertTrue("Outbound JSON must carry edited owner_name", outbound!!.contains("TUCSON POLICE AVIATION UNIT"))
            assertTrue("Outbound JSON must carry callsign", outbound.contains("\"callsign\":\"N9257H\""))
            assertTrue("Outbound JSON must carry icao_type", outbound.contains("\"icao_type\":\"C82S\""))
            assertTrue("Outbound JSON must carry vendor-masked ambient snapshot", outbound.contains("witness_sensor_context_v1") && outbound.contains("oui:00:54:AF#"))
            assertFalse("Outbound JSON must never leak raw ambient NIC", outbound.contains("15:37:EF"))
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            ctrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun dec09BleTacticalRadioAtAGlanceDroneTitlesPresentAgentsAndFleetHygiene() {
        val nowMs = System.currentTimeMillis()
        val radioUuid = "c9c27690-9045-5b52-88aa-740000000001"
        val radioMac = "B8:E2:8C:46:0E:6C"
        val radioThreat = org.tucsoncommunity.kokoho.posture.EvaluatedThreat(
            uuid = radioUuid,
            trackUuid = radioUuid,
            agency = KokohoAgency.SUSPICIOUS,
            label = "Tactical Radio (Bluetooth)",
            posture = org.tucsoncommunity.kokoho.posture.PostureColor.YELLOW,
            overallConfidence = 72,
            classificationConfidence = 78,
            spatialConfidence = 66,
            estimatedDistanceM = 85,
            uncertaintyRadiusM = 65,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "Motorola Solutions APX BLE Radio (0xFD8E · -87 dBm)",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "COMPANION_RADIO",
                    facetKey = "hw:kit:radio:$radioMac",
                    detail = "Motorola Solutions Tactical Radio (0xFD8E · $radioMac · -87 dBm)",
                    weight = 0.85,
                    lastSeenMs = nowMs - 20_000L
                )
            ),
            updatedAtMs = nowMs - 20_000L,
            lat = 32.34175,
            lon = -110.97683,
            isApproximatedPosition = true,
            isPinpointed = false,
            hardwareIdentifier = radioMac,
            sightingCount = 212,
            capabilities = listOf("Tactical Radio (Bluetooth)"),
            whatCode = "TACTICAL_RADIO"
        )

        // 1. Exact title assertions (no vendor in unattributed title, no "Suspicious Unknown Vehicle", no bracket soup)
        val unattrTitle = KokohoSignatures.formatHighestOrderTitle(radioThreat, null)
        assertEquals("Tactical Radio (Bluetooth)", unattrTitle)
        assertEquals(
            "Tactical Radio (Bluetooth)",
            KokohoSignatures.formatIdentityWithCapabilities(
                baseLabel = unattrTitle,
                witness = null,
                capabilities = listOf("Tactical Radio (Bluetooth)", "Tactical RF", "Vehicle TPMS", "Mobile Vehicle (Co-Moving TPMS)")
            )
        )
        val sheriffRadioTitle = KokohoSignatures.formatHighestOrderTitle(
            radioThreat.copy(agency = KokohoAgency.COUNTY_SHERIFF),
            null
        )
        assertEquals("Sheriff Tactical Radio (Bluetooth)", sheriffRadioTitle)
        val pcsdRadioTitle = KokohoSignatures.formatHighestOrderTitle(
            radioThreat.copy(agency = KokohoAgency.COUNTY_SHERIFF, label = "PCSD Tactical Radio"),
            null
        )
        assertEquals("PCSD Tactical Radio (Bluetooth)", pcsdRadioTitle)

        // 2. Consumer vs Enterprise Drone titles (never hardcoded "Likely Tactical Drone")
        val consumerDrone = radioThreat.copy(
            uuid = "drone-air3s-1",
            agency = KokohoAgency.DRONE,
            label = "DJI Air 3S",
            recurrenceSummary = "Remote ID · DJI Air 3S",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "DRONE_RID",
                    facetKey = "uas:mac:60:60:1F:11:22:33",
                    detail = "DJI Air 3S (Remote ID)",
                    weight = 0.9,
                    lastSeenMs = nowMs - 10_000L
                )
            ),
            isDrone = true,
            threatLevel = 2,
            whatCode = "DRONE",
            capabilities = emptyList()
        )
        assertEquals("Consumer Drone · DJI Air 3S", KokohoSignatures.formatHighestOrderTitle(consumerDrone, null))
        val enterpriseDrone = consumerDrone.copy(
            uuid = "drone-m30t-1",
            label = "DJI Matrice 30T",
            recurrenceSummary = "Remote ID · DJI Matrice 30T",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "DRONE_RID",
                    facetKey = "uas:mac:60:60:1F:44:55:66",
                    detail = "DJI Matrice 30T (Remote ID)",
                    weight = 0.95,
                    lastSeenMs = nowMs - 10_000L
                )
            ),
            threatLevel = 4
        )
        assertEquals("Enterprise Drone · DJI Matrice 30T", KokohoSignatures.formatHighestOrderTitle(enterpriseDrone, null))

        // 3. Fleet nibble-rollover chassis fusion, TPMS disambig suppression, and TD-Wi-Fi transit filter
        assertTrue(KokohoSignatures.sameMultiRadioFleetChassis("00:30:44:74:AB:AF", "00:30:44:74:AB:B1"))
        assertTrue(KokohoSignatures.sameMultiRadioFleetChassis("00:30:44:74:AB:CF", "00:30:44:74:AB:D1"))
        assertTrue(KokohoSignatures.sameMultiRadioFleetChassis("00:30:44:74:AC:DF", "00:30:44:74:AC:E1"))
        assertFalse(KokohoSignatures.sameMultiRadioFleetChassis("00:30:44:74:AB:B1", "00:30:44:74:AB:CF"))
        assertTrue(KokohoSignatures.isIgnoredInfrastructureOrRetail("00:14:3E:35:05:17", "TD-Wi-Fi"))
        val fixedDisambig = org.tucsoncommunity.kokoho.posture.CoMovingTpmsTracker.EmitterDisambiguation(
            emitterKey = radioUuid,
            posture = org.tucsoncommunity.kokoho.posture.CoMovingTpmsTracker.ChassisPosture.FIXED_INFRA,
            coMovingMatches = emptyList(),
            spanMs = 60_000L,
            sampleCount = 6,
            rssiVarianceDb = 1.5
        )
        assertTrue("FIXED_INFRA must never emit synthetic tpms:disambig facets", fixedDisambig.toAdditionalFacets().isEmpty())

        // 4. Zoom-aware Present Agents (N) partition on Known Facility (vehicles stay distinct!)
        val knownFac = org.tucsoncommunity.kokoho.posture.KokohoDirectory.FacilityLocation(
            id = "loc-7400-oracle",
            title = "CBP Tucson Sector Office",
            agencyCode = "DHS_CBP",
            lat = 32.34140,
            lon = -110.97690,
            address = "7400 N Oracle Rd",
            description = "Confirmed federal office facility",
            locationGroup = "FEDERAL",
            epistemicStatus = "CONFIRMED"
        )
        val parkedCar = radioThreat.copy(
            uuid = "veh-pcsd-1",
            agency = KokohoAgency.COUNTY_SHERIFF,
            label = "PCSD Equipped Vehicle",
            evidenceSources = listOf(
                org.tucsoncommunity.kokoho.posture.EvidenceBadge(
                    kind = "WIFI_BLE_OUI",
                    facetKey = "hw:mac:00:30:44:74:AB:AF",
                    detail = "PCSD-Vehicle (00:30:44:74:AB:AF · -62 dBm)",
                    weight = 0.9,
                    lastSeenMs = nowMs - 15_000L
                )
            ),
            lat = 32.34160,
            lon = -110.97685,
            whatCode = "EQUIPPED_VEHICLE",
            capabilities = emptyList()
        )
        val lowZoomPart = RfMap.partitionFacilityPresentAgents(
            groundThreats = listOf(radioThreat, parkedCar),
            facilities = listOf(knownFac),
            zoom = 15.0
        )
        assertEquals(1, lowZoomPart.presentAgentsByFacilityId[knownFac.id]?.size)
        assertEquals(
            "Low zoom must roll BLE tactical radio into facility Present Agents (1) while keeping vehicle visible",
            listOf(parkedCar.uuid),
            lowZoomPart.visibleGroundThreats.map { it.uuid }
        )
        val highZoomPart = RfMap.partitionFacilityPresentAgents(
            groundThreats = listOf(radioThreat, parkedCar),
            facilities = listOf(knownFac),
            zoom = 17.0
        )
        assertEquals(
            "High zoom (>= 16.5) must surface precise BLE tactical radio distinctly alongside vehicle",
            setOf(radioThreat.uuid, parkedCar.uuid),
            highZoomPart.visibleGroundThreats.map { it.uuid }.toSet()
        )

        // 5. Real Robolectric DeviceDetailActivity UI verification for BLE Tactical Radio + At-a-Glance tap-to-scroll
        org.tucsoncommunity.kokoho.posture.KokohoPostureEngine.localThreatCache[radioUuid] = radioThreat
        val detailIntent = Intent(ctx, DeviceDetailActivity::class.java)
            .putExtra(DeviceDetailActivity.EXTRA_MAC, "kokoho:$radioUuid")
        val ctrl = Robolectric.buildActivity(DeviceDetailActivity::class.java, detailIntent).setup()
        try {
            val act = ctrl.get()
            assertEquals("Tactical Radio (Bluetooth)", act.classificationText.text.toString())
            val views = collectViews(act.window.decorView)
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }.filter { it.isNotBlank() }
            assertTrue("Must render AT A GLANCE header: $texts", texts.any { it == "AT A GLANCE" })
            assertTrue("At-a-Glance must show Bluetooth LE · Motorola Solutions · 0xFD8E: $texts", texts.any {
                it.contains("Bluetooth LE") && it.contains("Motorola Solutions") && it.contains("0xFD8E")
            })
            assertTrue("At-a-Glance must show radio MAC $radioMac: $texts", texts.any { it.contains(radioMac) })
            assertTrue("At-a-Glance must show -87 dBm peak and 212 sightings: $texts", texts.any {
                it.contains("-87 dBm peak") && it.contains("212 sightings")
            })
            assertFalse(
                "BLE tactical radio detail must never display Suspicious Unknown Vehicle",
                texts.any { it.contains("Suspicious Unknown Vehicle", ignoreCase = true) }
            )
            val signalRow = views.firstOrNull { it.tag == "at_a_glance_row:Signal" }
            assertNotNull("At-a-Glance Signal row must exist and be tappable", signalRow)
            signalRow!!.performClick()
            assertEquals("section_contributing_evidence", act.lastScrolledSectionTag)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            ctrl.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
