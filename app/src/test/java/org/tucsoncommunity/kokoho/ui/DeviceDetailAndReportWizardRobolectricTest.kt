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
}
