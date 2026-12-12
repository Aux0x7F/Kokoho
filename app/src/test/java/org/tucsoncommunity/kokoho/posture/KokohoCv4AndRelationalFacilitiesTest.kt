package org.tucsoncommunity.kokoho.posture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.location.Location
import android.text.TextUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.GraphicsMode
import org.tucsoncommunity.kokoho.detect.Advert
import org.tucsoncommunity.kokoho.detect.DeviceIntel
import org.tucsoncommunity.kokoho.service.DeviceRegistry
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView
import org.tucsoncommunity.kokoho.ui.KokohoCaptureView
import java.io.File
import kotlin.math.abs

/**
 * Verification suite for Android v1.6.0-next.5 (1487):
 * - Component 1: Relational facility emergence (CBP_Home / CBP_GUEST_M Meraki !nearKnown) and
 *   derived associated-device counts (FIXTURE / RECURRING / TRANSIENT) with non-alerting fixtures.
 * - Component 2: Pairlink vs AirLink word boundary + SOFA* smart-furniture rejection, Meraki VAP
 *   canonicalization, and standalone Zebra/TI BLE printer colocated corroboration gate (<= 80 m, <= 60 s).
 * - Component 4: CapturePrototypeBank FP16 KPR4 decode/dot-product/abstention, cv4 D-FINE 6-class
 *   & manifest download support (100% backward compatible with cv3), live HUD badge strings &
 *   hysteresis, HUD accent colors & narrow-viewport ellipsization, and thumbnail top-right x badge
 *   + single-token compactThumbnailLabel with zero dangling separators.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KokohoCv4AndRelationalFacilitiesTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoSignatures.invalidateSignatureMemoCaches()
        DeviceRegistry.clear()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoPostureEngine.clearLocalState()
        CaptureCvAnalyzer.resetCachedSessions()
    }

    @After
    fun tearDown() {
        DeviceRegistry.clear()
        KokohoPostureEngine.clearLocalState()
        KokohoEntityLedger.clearAll(ctx, synchronous = true)
        KokohoDatabaseV2.closeAndResetForTest()
        CaptureCvAnalyzer.resetCachedSessions()
    }

    private fun gpsAt(lat: Double, lon: Double, tsMs: Long): Location = Location("test").apply {
        latitude = lat
        longitude = lon
        accuracy = 5f
        time = tsMs
    }

    @Test
    fun pairlinkWordBoundaryAndSofaSmartFurnitureRejectionAndMerakiVapNormalization() {
        // 1. "Suzhou Pairlink" MUST NOT match "AirLink" substring, and SOFA3544654BDEN is ignored
        assertTrue(
            "SOFA3544654BDEN must be rejected by isIgnoredInfrastructureOrRetail",
            KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail("EC:C5:7F:98:31:CD", "SOFA3544654BDEN")
        )
        assertTrue(
            "Suzhou Pairlink vendor must be rejected by isIgnoredInfrastructureOrRetail",
            KokohoHardwareSignatures.isIgnoredInfrastructureOrRetail("EC:C5:7F:98:31:CD", null, "Suzhou Pairlink")
        )
        assertNull(
            "SOFA3544654BDEN with Suzhou Pairlink vendor must NEVER match Sierra Wireless AirLink",
            KokohoHardwareSignatures.matchOuiOrSsid("EC:C5:7F:98:31:CD", "SOFA3544654BDEN", "Suzhou Pairlink")
        )
        assertNull(
            "Generic BLE device with Suzhou Pairlink vendor must NEVER match AirLink",
            KokohoHardwareSignatures.matchOuiOrSsid("EC:C5:7F:98:31:CE", "Recliner01", "Suzhou Pairlink Technology")
        )
        assertTrue(
            "Cached SOFA3544654BDEN ledger row must be auto-evicted",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "53befb28-7410-59f6-87c3-67adbe6cd985",
                hwRaw = "hw:mac:EC:C5:7F:98:31:CD",
                summaryRaw = "SOFA3544654BDEN",
                extraText = "Suzhou Pairlink"
            )
        )

        // 2. Genuine Sierra Wireless / AirLink fleet routers MUST still match cleanly
        val sierraMatch = KokohoHardwareSignatures.matchOuiOrSsid("AA:BB:CC:11:22:33", "AirLink-MP70", "Sierra Wireless")
        assertNotNull("Genuine AirLink MP70 must still match", sierraMatch)
        assertEquals(KokohoAgency.SUSPICIOUS, sierraMatch!!.first)
        val airlinkOnlyMatch = KokohoHardwareSignatures.matchOuiOrSsid("AA:BB:CC:11:22:34", null, "AirLink RX55")
        assertNotNull("Word-bounded AirLink vendor must match", airlinkOnlyMatch)

        // 3. Cisco Meraki E4:55:A8 and derived virtual VAPs unify cleanly and are recognized as enterprise facility APs
        assertEquals("E4:55:A8:52:2C:10", KokohoHardwareSignatures.canonicalHardwareOuiMac("E4:55:A8:52:2C:10"))
        assertEquals("E4:55:A8:52:2C:10", KokohoHardwareSignatures.canonicalHardwareOuiMac("E6:55:B8:52:2C:10"))
        assertEquals("E4:55:A8:52:2C:10", KokohoHardwareSignatures.canonicalHardwareOuiMac("F6:55:A8:52:2C:10"))
        assertEquals("E4:55:A8:52:2C:10", KokohoHardwareSignatures.canonicalHardwareOuiMac("F6:55:B8:52:2C:10"))
        assertTrue(KokohoHardwareSignatures.isEnterpriseFacilityAp("E4:55:A8:99:11:22"))
        assertTrue(KokohoHardwareSignatures.isEnterpriseFacilityAp("E6:55:B8:99:11:22"))
        assertTrue(KokohoHardwareSignatures.isEnterpriseFacilityAp("F6:55:A8:99:11:22"))
        assertTrue(KokohoHardwareSignatures.isEnterpriseFacilityAp("F6:55:B8:99:11:22"))
    }

    @Test
    fun standaloneRetailZebraAndTiPrinterRequireColocatedCorroborationWithin80mAnd60s() {
        val now = 1_796_800_000_000L
        val lat = 32.2850
        val lon = -110.9780
        val geo = DeviceRegistry.GeoSample(now, lat, lon)
        ScanForegroundService.setLastFixForTest(gpsAt(lat, lon, now))
        val bleId = DeviceIntel.Identity("BLE printer", emptyList())

        // 1. Standalone retail Zebra DFN252301895 and TI BLE 61N235200219 with zero corroboration -> blocked
        val retailZebra = Advert(
            mac = "60:95:32:12:34:56",
            source = Advert.Source.BLE,
            rssi = -64,
            name = "DFN252301895",
            serviceUuids = listOf(Advert.uuid16(0xFE79)),
            timestamp = now
        )
        val retailTi = Advert(
            mac = "F4:60:77:AA:BB:CC",
            source = Advert.Source.BLE,
            rssi = -66,
            name = "61N235200219",
            serviceUuids = listOf(Advert.uuid16(0x544B)),
            timestamp = now
        )
        DeviceRegistry.report(retailZebra, emptyList(), bleId, "Zebra Technologies", null, geo, now, here = geo)
        DeviceRegistry.report(retailTi, emptyList(), bleId, "Texas Instruments", null, geo, now, here = geo)

        KokohoPostureEngine.evaluate(ctx, now)
        assertTrue(
            "Uncorroborated standalone Zebra/TI BLE printers must NOT emit hw:kit:printer:* observations",
            KokohoGraphBridge.lastIngestedBatchForTest.none { it.emitterKey.startsWith("hw:kit:printer:", ignoreCase = true) }
        )

        // 2. Distant (> 80 m) or stale (> 60 s) router must NOT corroborate the printer
        assertFalse(
            "Router 150 m away must not corroborate printer",
            KokohoGraphIngestAdapter.hasColocatedPrinterCorroboration(
                printerLat = lat,
                printerLon = lon,
                printerTsMs = now,
                anchors = listOf(Triple(lat + 0.0015, lon, now))
            )
        )
        assertFalse(
            "Router 75 s old must not corroborate printer",
            KokohoGraphIngestAdapter.hasColocatedPrinterCorroboration(
                printerLat = lat,
                printerLon = lon,
                printerTsMs = now,
                anchors = listOf(Triple(lat, lon, now - 75_000L))
            )
        )

        // 3. Adding a colocated fleet router within <= 80 m and <= 60 s DOES promote hw:kit:printer:*
        val routerAdvert = Advert(
            mac = "00:30:44:74:AB:80",
            source = Advert.Source.WIFI,
            rssi = -58,
            name = "PCSD-Vehicle",
            wifi = Advert.WifiInfo(2412, "[WPA2-PSK-CCMP][ESS]", null, emptyList(), client = false, upSince = now - 60_000L),
            timestamp = now
        )
        DeviceRegistry.report(routerAdvert, emptyList(), DeviceIntel.Identity("WiFi AP", emptyList()), "Cradlepoint", null, geo, now, here = geo)

        KokohoPostureEngine.evaluate(ctx, now)
        assertTrue(
            "Zebra BLE printer colocated with fleet router (<= 80 m, <= 60 s) must emit hw:kit:printer:*",
            KokohoGraphBridge.lastIngestedBatchForTest.any {
                it.emitterKey.equals("hw:kit:printer:60:95:32:12:34:56", ignoreCase = true)
            }
        )
    }

    @Test
    fun cbpHomeMerakiSuspectedFacilityEmergesWhilePermanentFixturesStayNonAlertingAndAssociatedCountsDerive() {
        // 1. Uncataloged Cisco Meraki CBP_Home / CBP_GUEST_M (!nearKnown) with whatCode == "FACILITY" MUST NOT be suppressed
        assertFalse(
            "Uncataloged Meraki CBP_Home Suspected Facility (!nearKnown) must NOT be suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "fac-oracle-4760",
                hwRaw = "hw:mac:E4:55:A8:99:11:22",
                summaryRaw = "CBP Suspected Facility · CBP_Home",
                extraText = "what:FACILITY ssid:CBP_Home ssid:CBP_GUEST_M Cisco Meraki",
                whatCode = "FACILITY",
                isIntelligenceOnly = true
            )
        )
        assertFalse(
            "Uncataloged Meraki virtual VAP F6:55:B8 CBP_GUEST_M (!nearKnown) must NOT be suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "fac-oracle-4760-vap",
                hwRaw = "hw:mac:F6:55:B8:99:11:22",
                summaryRaw = "CBP Suspected Facility · CBP_GUEST_M",
                extraText = "what:FACILITY ssid:CBP_GUEST_M",
                whatCode = "FACILITY",
                isIntelligenceOnly = false
            )
        )
        // Generic non-enterprise guest Wi-Fi remains suppressed
        assertTrue(
            "Generic consumer Hotel Guest AP must stay suppressed",
            KokohoEntityLedger.isSuppressedFalsePositiveRow(
                uuid = "fac-hotel-guest",
                hwRaw = "hw:mac:AA:BB:CC:DD:EE:FF",
                summaryRaw = "Hotel Guest Facility",
                extraText = "what:FACILITY ssid:Hotel_Guest",
                whatCode = "FACILITY",
                isIntelligenceOnly = true
            )
        )

        // 2. Relational facility anchored entities derive per-window FIXTURE / RECURRING / TRANSIENT counts
        val now = 1_796_810_000_000L
        val facId = "loc:intel:cbp-oracle-4760"
        fun mkAnchored(uid: String, role: String, ageMs: Long): EvaluatedThreat = EvaluatedThreat(
            uuid = uid,
            trackUuid = uid,
            agency = KokohoAgency.DHS_CBP,
            label = "CBP Emitter $uid",
            posture = PostureColor.YELLOW,
            overallConfidence = 88,
            classificationConfidence = 88,
            spatialConfidence = 85,
            estimatedDistanceM = 40,
            uncertaintyRadiusM = 20,
            bearingDeg = null,
            closingVelocityMps = null,
            recurrenceSummary = "CBP_Home",
            evidenceSources = listOf(
                EvidenceBadge("FACILITY_LINK", "fac:anchor:$facId", "Anchored to $facId", 0.9, now - ageMs),
                EvidenceBadge("FACILITY_ROLE", "fac:role:$role", role, 0.9, now - ageMs)
            ),
            updatedAtMs = now - ageMs,
            lat = 32.2935,
            lon = -110.9785,
            whatCode = if (role == "FIXTURE") "FACILITY" else "EQUIPPED_VEHICLE"
        )

        val fixture = mkAnchored("ent-fix-1", "FIXTURE", 48L * 3_600_000L)
        val recurring = mkAnchored("ent-rec-1", "RECURRING", 2L * 3_600_000L)
        val visiting = mkAnchored("ent-vis-1", "TRANSIENT", 30L * 60_000L)
        val staleVisiting = mkAnchored("ent-vis-old", "TRANSIENT", 72L * 3_600_000L)

        assertTrue("FIXTURE entity must be non-alerting permanent facility fixture", KokohoEntityLedger.isPermanentFacilityFixture(fixture))
        assertFalse("RECURRING mobile entity is not a permanent fixture", KokohoEntityLedger.isPermanentFacilityFixture(recurring))
        assertFalse("TRANSIENT visiting entity is not a permanent fixture", KokohoEntityLedger.isPermanentFacilityFixture(visiting))

        val counts = KokohoEntityLedger.deriveFacilityAssociatedDeviceCounts(
            threats = listOf(fixture, recurring, visiting, staleVisiting),
            facilityId = facId,
            nowMs = now,
            windowMs = 24L * 3_600_000L
        )
        assertEquals(1, counts.fixtureCount)
        assertEquals(1, counts.recurringCount)
        assertEquals(1, counts.transientCount)
        assertEquals(3, counts.totalCount)
    }

    @Test
    fun capturePrototypeBankFp16RoundTripDotProductAndOpenSetAbstentionAndCv4Manifest() {
        // 1. IEEE-754 float16 exact encode/decode round-trip (normal, negative, zero, subnormal)
        for (v in floatArrayOf(0f, 1f, -1f, 0.5f, -0.25f, 0.125f, 3.5f, 0.00003f)) {
            val h = CapturePrototypeBank.floatToHalf(v)
            val decoded = CapturePrototypeBank.halfToFloat(h.toInt() and 0xFFFF)
            assertEquals("FP16 round-trip failed for $v", v, decoded, if (abs(v) < 1e-3f) 1e-4f else 1e-2f)
        }

        // 2. Binary "KPR4" bank with 3 classes x 2 sub-centers x 4 dims
        val weights = floatArrayOf(
            // Class 0 (Mazda CX-5): subcenter 0 = [1, 0, 0, 0], subcenter 1 = [0.9, 0, 0.43589, 0]
            1f, 0f, 0f, 0f,
            0.9f, 0f, 0.43589f, 0f,
            // Class 1 (Ford Explorer): subcenter 0 = [0, 1, 0, 0], subcenter 1 = [0, 0.9, 0.43589, 0]
            0f, 1f, 0f, 0f,
            0f, 0.9f, 0.43589f, 0f,
            // Class 2 (Lenco BearCat): subcenter 0 = [0, 0, 0, 1], subcenter 1 = [0, 0, -1, 0]
            0f, 0f, 0f, 1f,
            0f, 0f, -1f, 0f
        )
        val rawBytes = CapturePrototypeBank.encodeToBytes(numClasses = 3, subCenters = 2, dim = 4, weights = weights)
        assertEquals("KPR4", String(rawBytes, 0, 4, Charsets.US_ASCII))
        val bank = CapturePrototypeBank.fromBytes(rawBytes)
        assertEquals(3, bank.numClasses)
        assertEquals(2, bank.subCenters)
        assertEquals(4, bank.dim)

        // Confident match on sub-center 1 of class 0
        val res0 = bank.match(floatArrayOf(0.92f, 0f, 0.39f, 0f))
        assertEquals(0, res0.classIdx)
        assertEquals(1, res0.secondClassIdx)
        assertTrue("Expected topCosine > 0.98, got ${res0.topCosine}", res0.topCosine > 0.98f)
        assertTrue("Expected positive margin > 0.50, got ${res0.margin}", res0.margin > 0.50f)
        assertTrue(CapturePrototypeBank.acceptsOpenSet(res0, minCosine = 0.55f, minMargin = 0.08f))

        // Ambiguous vector halfway between class 0 and class 1 -> margin ~0 -> open-set abstains!
        val resAmbig = bank.match(floatArrayOf(0.7071f, 0.7071f, 0f, 0f))
        assertFalse(
            "Low-margin ambiguous match must abstain (margin=${resAmbig.margin})",
            CapturePrototypeBank.acceptsOpenSet(resAmbig, minCosine = 0.55f, minMargin = 0.08f)
        )

        // Orthogonal/low-cosine vector -> abstains!
        val resLow = bank.match(floatArrayOf(-1f, 0f, 0f, 0f))
        assertFalse(
            "Negative cosine out-of-distribution vector must abstain",
            CapturePrototypeBank.acceptsOpenSet(resLow, minCosine = 0.48f, minMargin = 0.05f)
        )

        // 3. D-FINE Nano 6-class row decoder handles BOTH normalized [0..1] and pixel coordinates
        val normRows = listOf(
            floatArrayOf(0.10f, 0.20f, 0.60f, 0.80f, 0.88f, 0f), // VEHICLE
            floatArrayOf(0.62f, 0.25f, 0.95f, 0.75f, 0.84f, 1f), // TACTICAL_APC
            floatArrayOf(0.40f, 0.05f, 0.55f, 0.18f, 0.79f, 3f)  // HELICOPTER
        )
        val decodedNorm = CaptureCvOnnxRunners.decodeSceneV4Rows(
            rows = normRows, imgW = 640, imgH = 640, inputW = 640, inputH = 640, scale = 1f, padX = 0, padY = 0
        )
        assertEquals(3, decodedNorm.size)
        assertEquals("VEHICLE", decodedNorm[0].kind)
        assertEquals("TACTICAL_APC", decodedNorm[1].kind)
        assertEquals("HELICOPTER", decodedNorm[2].kind)
        assertEquals(64f, decodedNorm[0].x1, 1f)

        // 4. Manifest download collector extracts prototypes_file / prototypes_sha256 for cv4
        val manifest = JSONObject(
            """
            {
              "pack_version": "1.6.0-cv4",
              "models": {
                "scene_detector": { "file": "scene_detector_v4_int8.onnx", "sha256": "aaa" },
                "ground_vmmr": {
                  "file": "ground_vmmr_v4_int8.onnx", "sha256": "bbb",
                  "prototypes_file": "ground_prototypes_v4.fp16", "prototypes_sha256": "ccc",
                  "classes_file": "ground_classes_v4.txt", "classes_sha256": "ddd"
                },
                "aircraft_v4": {
                  "file": "aircraft_v4_int8.onnx", "sha256": "eee",
                  "prototypes_file": "aircraft_prototypes_v4.fp16", "prototypes_sha256": "fff",
                  "classes_file": "aircraft_classes_v4.txt", "classes_sha256": "ggg"
                }
              }
            }
            """.trimIndent()
        )
        val items = CaptureCvAnalyzer.collectManifestDownloadItems(manifest)
        assertTrue(items.contains("ground_prototypes_v4.fp16" to "ccc"))
        assertTrue(items.contains("aircraft_prototypes_v4.fp16" to "fff"))
        assertTrue(items.contains("scene_detector_v4_int8.onnx" to "aaa"))

        // 5. isPackInstalled supports 1.6.0-cv4 pack layout without breaking 1.6.0-cv3
        val dir = CaptureCvAnalyzer.modelDir(ctx)
        dir.deleteRecursively()
        try {
            dir.mkdirs()
            File(dir, "manifest.json").writeText(manifest.toString())
            File(dir, "plate_detector_v3_int8.onnx").writeBytes(byteArrayOf(1))
            File(dir, "plate_ocr.onnx").writeBytes(byteArrayOf(1))
            File(dir, "plate_ocr_config.json").writeText("{}")
            File(dir, "ground_vmmr_v4_int8.onnx").writeBytes(byteArrayOf(1))
            File(dir, "ground_prototypes_v4.fp16").writeBytes(rawBytes)
            File(dir, "ground_classes_v4.txt").writeText("Mazda|CX-5|2014|SUV")
            assertTrue("1.6.0-cv4 pack files must satisfy isPackInstalled", CaptureCvAnalyzer.isPackInstalled(ctx))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exactLiveHudBadgeStringsHysteresisAccentColorsAndEllipsization() {
        // 1. Exact vehicle, APC, and aircraft live badge formatting
        assertEquals(
            "Vehicle · 2014 Mazda CX-5",
            CaptureCvPolicy.formatLiveVehicleBadgeLabel("VEHICLE", "Mazda", "CX-5", "2014", "SUV")
        )
        assertEquals(
            "APC · Lenco BearCat",
            CaptureCvPolicy.formatLiveVehicleBadgeLabel("TACTICAL_APC", "Lenco", "BearCat", "", "APC")
        )
        assertEquals(
            "Military · Oshkosh JLTV",
            CaptureCvPolicy.formatLiveVehicleBadgeLabel("TACTICAL_APC", "Oshkosh", "JLTV", "", "Military")
        )
        assertEquals(
            "Vehicle",
            CaptureCvPolicy.formatLiveVehicleBadgeLabel("VEHICLE", "", "", "", "")
        )
        assertEquals(
            "White Van",
            CaptureCvPolicy.formatLiveVehicleBadgeLabel("VEHICLE", "", "", "", "Van", color = "White")
        )
        assertEquals(
            "Helicopter · AS350",
            CaptureCvPolicy.formatLiveAircraftBadgeLabel("HELICOPTER", "Helicopter", "AS350")
        )
        assertEquals(
            "Military Jet · A-10",
            CaptureCvPolicy.formatLiveAircraftBadgeLabel("AIRCRAFT", "Military Jet", "A-10")
        )
        assertEquals(
            "Helicopter",
            CaptureCvPolicy.formatLiveAircraftBadgeLabel("HELICOPTER", "", "")
        )
        assertEquals(
            "Aircraft",
            CaptureCvPolicy.formatLiveAircraftBadgeLabel("AIRCRAFT", "", "")
        )
        assertEquals(
            "Drone",
            CaptureCvPolicy.formatLiveAircraftBadgeLabel("DRONE", "", "")
        )

        // 2. 2-frame temporal hysteresis prevents 1-frame flicker
        val tracker = CaptureCvPolicy.LiveLabelHysteresisTracker(minHitsToCommit = 2)
        val box = CaptureCvPolicy.NormBox(0.2f, 0.2f, 0.7f, 0.7f)
        val f1 = tracker.nextFrameIndex(1000L)
        assertEquals("Vehicle", tracker.observeClassification(box, "VEHICLE", "Vehicle · 2014 Mazda CX-5", "Vehicle", f1, 1000L))
        val f2 = tracker.nextFrameIndex(1250L)
        assertEquals("Vehicle · 2014 Mazda CX-5", tracker.observeClassification(box, "VEHICLE", "Vehicle · 2014 Mazda CX-5", "Vehicle", f2, 1250L))

        // 3. HUD overlay accent colors & exact full rendered labels + narrow-viewport containment
        assertEquals(0xFFFB7185.toInt(), CaptureHudOverlayView.accentColorForKind("TACTICAL_APC"))
        assertEquals(0xFF38BDF8.toInt(), CaptureHudOverlayView.accentColorForKind("HELICOPTER"))
        assertEquals(0xFF38BDF8.toInt(), CaptureHudOverlayView.accentColorForKind("AIRCRAFT"))
        assertEquals(0xFF38BDF8.toInt(), CaptureHudOverlayView.accentColorForKind("DRONE"))

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        try {
            KokohoLocale.setMetric(activity, false)
            val hud = CaptureHudOverlayView(activity)
            hud.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            hud.layout(0, 0, 1080, 1920)
            hud.updateLiveBoxes(
                boxes = listOf(
                    CaptureHudOverlayView.LiveBox(0.10f, 0.25f, 0.60f, 0.65f, "VEHICLE", "Vehicle · 2014 Mazda CX-5", 2.44),
                    CaptureHudOverlayView.LiveBox(0.50f, 0.40f, 0.90f, 0.75f, "TACTICAL_APC", "APC · Lenco BearCat", 13.72),
                    CaptureHudOverlayView.LiveBox(0.30f, 0.08f, 0.55f, 0.22f, "HELICOPTER", "Helicopter · AS350", 128.02)
                ),
                frameWidth = 480,
                frameHeight = 640
            )
            val bmp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
            hud.draw(Canvas(bmp))
            assertTrue("Expected 'Vehicle · 2014 Mazda CX-5 · 8 ft', got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("Vehicle · 2014 Mazda CX-5 · 8 ft"))
            assertTrue("Expected 'APC · Lenco BearCat · 45 ft', got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("APC · Lenco BearCat · 45 ft"))
            assertTrue("Expected 'Helicopter · AS350 · 420 ft', got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("Helicopter · AS350 · 420 ft"))
            bmp.recycle()

            // Narrow viewport: overly wide pill must stay strictly inside [0, viewW]
            val narrowHud = CaptureHudOverlayView(activity)
            narrowHud.measure(
                View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
            )
            narrowHud.layout(0, 0, 180, 320)
            narrowHud.updateLiveBoxes(
                boxes = listOf(
                    CaptureHudOverlayView.LiveBox(0.05f, 0.20f, 0.95f, 0.80f, "VEHICLE", "Vehicle · 2012-2017 Dodge Grand Caravan", 2.44)
                ),
                frameWidth = 180,
                frameHeight = 320
            )
            val narrowBmp = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888)
            narrowHud.draw(Canvas(narrowBmp))
            assertEquals(1, narrowHud.lastRenderedBoxPillRects.size)
            val pr = narrowHud.lastRenderedBoxPillRects[0]
            assertTrue("Pill left ${pr.left} must stay inside viewport", pr.left >= 0f)
            assertTrue("Pill right ${pr.right} must stay inside narrow viewport 180", pr.right <= 180f)
            narrowBmp.recycle()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun thumbnailStripTopRightXBadgeRemovesShotAndCompactLabelHasZeroDanglingSeparator() {
        // 1. compactThumbnailLabel priority and zero dangling "·" separators
        assertEquals(
            "CPA355",
            CaptureCvAnalyzer.CaptureCvResult(
                plateText = "CPA355",
                vehicleMake = "Hyundai",
                vehicleModel = "Santa Fe",
                estimatedDistanceM = 3.35
            ).compactThumbnailLabel(useMetric = false, shotIndex = 1)
        )
        assertEquals(
            "Mazda CX-5",
            CaptureCvAnalyzer.CaptureCvResult(
                vehicleMake = "Mazda",
                vehicleModel = "CX-5",
                vehicleYear = "2014",
                estimatedDistanceM = 2.44
            ).compactThumbnailLabel(useMetric = false, shotIndex = 1)
        )
        assertEquals(
            "AS350",
            CaptureCvAnalyzer.CaptureCvResult(
                aircraftType = "Helicopter",
                aircraftModel = "AS350",
                estimatedDistanceM = 128.0
            ).compactThumbnailLabel(useMetric = false, shotIndex = 1)
        )
        assertEquals(
            "2014",
            CaptureCvAnalyzer.CaptureCvResult(vehicleYear = "2014", estimatedDistanceM = 3.0)
                .compactThumbnailLabel(useMetric = false, shotIndex = 1)
        )
        assertEquals(
            "11 ft",
            CaptureCvAnalyzer.CaptureCvResult(estimatedDistanceM = 3.35)
                .compactThumbnailLabel(useMetric = false, shotIndex = 1)
        )
        assertEquals(
            "Shot 2",
            CaptureCvAnalyzer.CaptureCvResult().compactThumbnailLabel(useMetric = false, shotIndex = 2)
        )

        // 2. Rendered thumbnail card has FrameLayout + top-right circular "x" badge that removes the shot
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val thumb = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.DKGRAY) }
        val dummyFile = File.createTempFile("thumb_x_test", ".jpg").apply { deleteOnExit() }
        try {
            KokohoLocale.setMetric(activity, false)
            val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
            captureView.addProcessedShotForTest(
                KokohoCaptureView.CapturedShot(
                    shotId = "shot-1",
                    capturedAtMs = 1000L,
                    photoFile = dummyFile,
                    jpegDataUrl = "data:image/jpeg;base64,AA",
                    thumbnail = thumb,
                    lat = null, lon = null, accuracyM = null,
                    azimuthDeg = 0f, pitchDeg = 0f, hfovDeg = 56f,
                    losMatch = null,
                    cvResult = CaptureCvAnalyzer.CaptureCvResult(
                        plateText = "CPA355",
                        vehicleMake = "Hyundai",
                        estimatedDistanceM = 3.35
                    )
                )
            )
            assertEquals(1, captureView.thumbnailStripRow.childCount)
            val card = captureView.thumbnailStripRow.getChildAt(0) as LinearLayout
            val thumbFrame = card.getChildAt(0) as FrameLayout
            assertTrue("First child of FrameLayout must be thumbnail ImageView", thumbFrame.getChildAt(0) is ImageView)
            val removeBadge = thumbFrame.findViewWithTag<TextView>("thumb_remove_badge")
            assertNotNull("Thumbnail must display top-right circular x remove badge", removeBadge)
            assertEquals("x", removeBadge.text.toString())

            val footerLbl = card.findViewWithTag<TextView>("thumb_footer_label")
            assertNotNull("Thumbnail must display compact footer label", footerLbl)
            assertEquals("CPA355", footerLbl.text.toString())
            assertFalse("Compact thumbnail footer must never contain dangling middot separator", footerLbl.text.toString().contains("·"))
            assertEquals(TextUtils.TruncateAt.END, footerLbl.ellipsize)

            // Clicking the top-right x badge removes the shot cleanly
            removeBadge.performClick()
            assertEquals(0, captureView.thumbnailStripRow.childCount)
            assertFalse(captureView.submitArrowButton.isEnabled)
            captureView.destroy()
        } finally {
            thumb.recycle()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun resetCachedSessionsWaitsForInFlightInferenceReadLockWithoutDeadlock() {
        val readerEntered = java.util.concurrent.CountDownLatch(1)
        val allowReaderExit = java.util.concurrent.CountDownLatch(1)
        val writerCompleted = java.util.concurrent.CountDownLatch(1)
        val writerFinishedWhileReaderActive = java.util.concurrent.atomic.AtomicBoolean(false)

        val readerThread = Thread {
            CaptureCvAnalyzer.withSessionReadLock {
                readerEntered.countDown()
                allowReaderExit.await(2, java.util.concurrent.TimeUnit.SECONDS)
                if (writerCompleted.count == 0L) {
                    writerFinishedWhileReaderActive.set(true)
                }
            }
        }
        val writerThread = Thread {
            assertTrue(readerEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            CaptureCvAnalyzer.resetCachedSessions()
            writerCompleted.countDown()
        }

        readerThread.start()
        writerThread.start()
        assertTrue("Reader must acquire session read lock", readerEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        // Writer MUST remain blocked while inference read lock is held
        assertFalse(
            "resetCachedSessions() must NOT close sessions while inference holds readLock",
            writerCompleted.await(120, java.util.concurrent.TimeUnit.MILLISECONDS)
        )
        allowReaderExit.countDown()
        assertTrue(
            "resetCachedSessions() must complete promptly once inference releases readLock",
            writerCompleted.await(2, java.util.concurrent.TimeUnit.SECONDS)
        )
        readerThread.join(2_000)
        writerThread.join(2_000)
        assertFalse("Writer must never finish before reader exits", writerFinishedWhileReaderActive.get())
    }
}
