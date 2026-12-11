package org.tucsoncommunity.kokoho.posture

import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView
import org.tucsoncommunity.kokoho.ui.KokohoCaptureView
import java.io.File

/**
 * End-to-end 3-journey Capture harness proving the full camera reel -> CV -> single-source Rust
 * `kokoho-graph::visual_fusion` -> `KokohoReportWizard` UI -> persisted `WitnessReportRecord`
 * across:
 *   - Journey A: One-tap "Skip details & submit"
 *   - Journey B: Prefilled form inspection & submit as-is
 *   - Journey C: User override/modify form + LOS detach ("New Sighting")
 *   - Journey D: Telephoto zoom HFOV math & sky-projected ADS-B aircraft HUD callouts
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KokohoCaptureJourneyHarnessTest {

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun collectViews(root: View, out: MutableList<View>) {
        out += root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectViews(root.getChildAt(i), out)
            }
        }
    }

    private fun buildMultiEntityReelShots(
        activity: AppCompatActivity,
        los: CaptureLosMatcher.LosCandidate?
    ): List<KokohoCaptureView.CapturedShot> {
        val thumb = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val dummyFile = File(activity.cacheDir, "harness_shot.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val embCar1 = FloatArray(128) { i -> if (i == 0) 0.8f else if (i == 1) 0.6f else 0f }
        val embCar2 = FloatArray(128) { i -> if (i == 2) 0.8f else if (i == 3) 0.6f else 0f }
        val periAgent = FloatArray(128) { i -> if (i == 4) 0.9f else if (i == 5) 0.435f else 0f }

        // Shot 1 (1x wide): Approach view capturing Ford Explorer + second Chevrolet Tahoe + masked person
        val shot1 = KokohoCaptureView.CapturedShot(
            shotId = "reel-approach-1",
            capturedAtMs = 1_700_000_010_000L,
            photoFile = dummyFile,
            jpegDataUrl = "data:image/jpeg;base64,AAAA",
            thumbnail = thumb,
            lat = 32.23600,
            lon = -110.90300,
            accuracyM = 4.0f,
            azimuthDeg = 0.0f,
            pitchDeg = 0.0f,
            hfovDeg = 62.0f,
            zoomRatio = 1.0f,
            imageWidthPx = 1600,
            imageHeightPx = 1200,
            losMatch = los,
            cvResult = CaptureCvAnalyzer.CaptureCvResult(
                dominantColor = "White",
                vehicleMake = "Ford",
                vehicleModel = "Explorer",
                vehicleYear = "2020-2026",
                vehicleBodyType = "SUV",
                mmrConfidence = 0.91f,
                makeConfidence = 0.95f,
                estimatedDistanceM = 18.0,
                estimatedDistanceSigmaM = 2.6,
                embedding128 = embCar1,
                usedOnnxPack = true,
                detectedEntities = listOf(
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "veh-0",
                        kind = "VEHICLE",
                        x1Norm = 0.12f, y1Norm = 0.30f, x2Norm = 0.46f, y2Norm = 0.72f,
                        confidence = 0.93f,
                        rangefinderM = 18.0,
                        rangefinderSigmaM = 2.6,
                        vehicleMake = "Ford",
                        vehicleModel = "Explorer",
                        vehicleYearRange = "2020-2026",
                        vehicleBodyType = "SUV",
                        vehicleColor = "White",
                        vehicleWidthM = 2.00,
                        mmrConfidence = 0.91f,
                        makeConfidence = 0.95f,
                        embedding128 = embCar1
                    ),
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "veh-1",
                        kind = "VEHICLE",
                        x1Norm = 0.58f, y1Norm = 0.32f, x2Norm = 0.92f, y2Norm = 0.70f,
                        confidence = 0.89f,
                        rangefinderM = 24.0,
                        rangefinderSigmaM = 3.2,
                        vehicleMake = "Chevrolet",
                        vehicleModel = "Tahoe",
                        vehicleYearRange = "2021-2026",
                        vehicleBodyType = "SUV",
                        vehicleColor = "Black",
                        vehicleWidthM = 2.06,
                        mmrConfidence = 0.87f,
                        makeConfidence = 0.92f,
                        embedding128 = embCar2
                    ),
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "per-0",
                        kind = "PERSON",
                        x1Norm = 0.47f, y1Norm = 0.36f, x2Norm = 0.56f, y2Norm = 0.76f,
                        confidence = 0.86f,
                        rangefinderM = 14.0,
                        rangefinderSigmaM = 2.0,
                        periocularEmbedding128 = periAgent,
                        isMaskedFace = true
                    )
                )
            )
        )

        // Shot 2 (3x telephoto zoom): Tight rear plate shot of Ford Explorer (low MMR conf -> must NOT degrade Ford Explorer!)
        val shot2 = KokohoCaptureView.CapturedShot(
            shotId = "reel-plate-2",
            capturedAtMs = 1_700_000_013_000L,
            photoFile = dummyFile,
            jpegDataUrl = "data:image/jpeg;base64,BBBB",
            thumbnail = thumb,
            lat = 32.23600,
            lon = -110.90300,
            accuracyM = 4.0f,
            azimuthDeg = 349.0f,
            pitchDeg = 0.0f,
            hfovDeg = 22.6f,
            zoomRatio = 3.0f,
            imageWidthPx = 1600,
            imageHeightPx = 1200,
            losMatch = los,
            cvResult = CaptureCvAnalyzer.CaptureCvResult(
                dominantColor = "White",
                plateText = "AZX4921",
                plateConfidence = 0.95f,
                plateWidthPx = 74.0,
                mmrConfidence = 0.14f,
                usedOnnxPack = true,
                detectedEntities = listOf(
                    CaptureCvAnalyzer.DetectedFrameEntity(
                        detId = "pl-0",
                        kind = "PLATE",
                        x1Norm = 0.42f, y1Norm = 0.45f, x2Norm = 0.58f, y2Norm = 0.55f,
                        confidence = 0.96f,
                        plateWidthPx = 74.0,
                        plateText = "AZX4921",
                        plateConfidence = 0.95f,
                        mmrConfidence = 0.14f
                    )
                )
            )
        )
        return listOf(shot1, shot2)
    }

    @Test
    fun journeyA_skipDetailsAndSubmitPersistsCorroboratedMultiEntityReelAndTightVisualFix() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        var submittedKey: String? = null
        val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {}, onSubmittedReport = {})
        try {
            val los = CaptureLosMatcher.LosCandidate(
                entityUuid = "f9cae6a5-0000-0000-0000-000000000020",
                label = "DHS Unit 20",
                agency = KokohoAgency.DHS_HSI,
                isAirborne = false,
                isDrone = false,
                distanceM = 18.0,
                bearingDeg = 0.0,
                angularErrorDeg = 2.0,
                elevationErrorDeg = 0.0,
                score = 3.0,
                lat = 32.23616,
                lon = -110.90300
            )
            for (s in buildMultiEntityReelShots(activity, los)) {
                captureView.addProcessedShotForTest(s)
            }
            assertEquals(2, captureView.capturedShots.size)

            val dialog = captureView.openReportWizardWithCaptures()
            assertNotNull("Wizard must open from reel", dialog)
            val allViews = ArrayList<View>()
            collectViews(dialog!!.window!!.decorView, allViews)

            val skipBtn = allViews.filterIsInstance<Button>()
                .firstOrNull { it.text.toString().contains("Skip details & submit", ignoreCase = true) }
            assertNotNull("Fast-skip button must render for Capture reel", skipBtn)
            skipBtn!!.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertEquals("Reel strip should clear after submission", 0, captureView.capturedShots.size)
            val saved = KokohoSignatures.getWitnessReport(activity, "f9cae6a5-0000-0000-0000-000000000020")
            assertNotNull("Saved WitnessReportRecord must exist", saved)
            submittedKey = saved!!.targetKey
            assertNotNull(submittedKey)
            assertEquals("AZX4921", saved.plateNumber)
            assertEquals("Ford", saved.vehicleMake)
            assertEquals("Explorer", saved.vehicleModel)
            assertEquals("2020-2026", saved.vehicleYear)
            assertEquals("White", saved.vehicleColor)
            assertEquals(2, saved.photoDataUrls?.size)

            val snap = JSONObject(saved.packetSnapshotJson!!)
            val capMeta = snap.getJSONObject("capture_metadata")
            assertEquals("kokoho_capture_v2", capMeta.getString("schema"))
            assertEquals(2, capMeta.getInt("shot_count"))
            assertEquals("AZX4921", capMeta.getString("cv_plate"))
            assertEquals("Ford", capMeta.getString("cv_make"))
            if (KokohoGraphNative.isAvailable) {
                val tracks = capMeta.getJSONArray("corroborated_tracks")
                assertEquals("Rust visual_fusion must corroborate 2 cars + 1 masked person", 3, tracks.length())
                assertTrue("Tight visual sigma expected", capMeta.getDouble("est_sigma_m") < 12.0)
            }
        } finally {
            captureView.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun journeyB_prefilledFormRendersCorroboratedFieldsInActualEditTextsAndSubmitsAsIs() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
        try {
            for (s in buildMultiEntityReelShots(activity, los = null)) {
                captureView.addProcessedShotForTest(s)
            }
            val dialog = captureView.openReportWizardWithCaptures()!!
            val allViews = ArrayList<View>()
            collectViews(dialog.window!!.decorView, allViews)

            val editValues = allViews.filterIsInstance<EditText>().map { it.text.toString().trim() }
            val allTexts = allViews.filterIsInstance<TextView>().map { it.text.toString().trim() }

            assertTrue("Plate EditText must be prefilled with AZX4921 (found=$editValues)", editValues.any { it.equals("AZX4921", ignoreCase = true) })
            assertTrue("Year EditText must be prefilled with 2020-2026 (found=$editValues)", editValues.any { it.contains("2020-2026") })
            assertTrue("Color EditText must be prefilled with White (found=$editValues)", editValues.any { it.equals("White", ignoreCase = true) })
            assertTrue("Rendered wizard must surface Ford Explorer", allTexts.any { it.contains("Ford", ignoreCase = true) })

            val submitBtn = allViews.filterIsInstance<Button>()
                .firstOrNull { it.text.toString().contains("Submit", ignoreCase = true) && !it.text.toString().contains("Skip", ignoreCase = true) }
            assertNotNull("Primary Submit button must exist", submitBtn)
            submitBtn!!.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val reports = KokohoSignatures.getAllWitnessReports(activity)
            assertTrue("Prefilled submit must persist WitnessReportRecord", reports.isNotEmpty())
            val saved = reports.first()
            assertEquals("AZX4921", saved.plateNumber)
            assertEquals("Ford", saved.vehicleMake)
            assertEquals("Explorer", saved.vehicleModel)
            assertEquals("White", saved.vehicleColor)
        } finally {
            captureView.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun journeyC_userFormEditsAndLosDetachOverrideCvWhilePreservingRawCvTelemetry() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
        try {
            val los = CaptureLosMatcher.LosCandidate(
                entityUuid = "f9cae6a5-0000-0000-0000-000000000020",
                label = "DHS Unit 20",
                agency = KokohoAgency.DHS_HSI,
                isAirborne = false,
                isDrone = false,
                distanceM = 18.0,
                bearingDeg = 0.0,
                angularErrorDeg = 2.0,
                elevationErrorDeg = 0.0,
                score = 3.0,
                lat = 32.23616,
                lon = -110.90300
            )
            // Detach from LOS match via the actual LOS chip!
            captureView.losMatchPill.performClick()
            for (s in buildMultiEntityReelShots(activity, los)) {
                captureView.addProcessedShotForTest(s)
            }
            val dialog = captureView.openReportWizardWithCaptures()!!
            val allViews = ArrayList<View>()
            collectViews(dialog.window!!.decorView, allViews)

            val plateEt = allViews.filterIsInstance<EditText>().first { it.text.toString().trim().equals("AZX4921", ignoreCase = true) }
            val colorEt = allViews.filterIsInstance<EditText>().first { it.text.toString().trim().equals("White", ignoreCase = true) }
            plateEt.setText("G99881")
            colorEt.setText("Silver")

            val submitBtn = allViews.filterIsInstance<Button>()
                .first { it.text.toString().contains("Submit", ignoreCase = true) && !it.text.toString().contains("Skip", ignoreCase = true) }
            submitBtn.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val reports = KokohoSignatures.getAllWitnessReports(activity)
            val saved = reports.firstOrNull { it.plateNumber == "G99881" }
            assertNotNull("Expected user-edited witness report with plate G99881 (found=${reports.map { it.plateNumber }})", saved)
            assertNull("Detached New Sighting must NOT inherit prior entityUuid", saved!!.entityUuid)
            assertEquals("User plate edit must override CV", "G99881", saved.plateNumber)
            assertEquals("User color edit must override CV", "Silver", saved.vehicleColor)

            // Raw CV telemetry must remain intact inside capture_metadata for World Lake accuracy tracking
            val capMeta = JSONObject(saved.packetSnapshotJson!!).getJSONObject("capture_metadata")
            assertEquals("AZX4921", capMeta.getString("cv_plate"))
            assertEquals("White", capMeta.getString("cv_color"))
        } finally {
            captureView.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun journeyD_telephotoZoomAdjustsEffectiveHfovAndProjectsSkyAircraftCallouts() {
        val base = 62.0f
        val z1 = KokohoCaptureView.computeEffectiveHfovDeg(base, 1.0f)
        val z3 = KokohoCaptureView.computeEffectiveHfovDeg(base, 3.0f)
        assertEquals(62.0f, z1, 0.2f)
        assertTrue("3x telephoto must narrow HFOV to ~22-23 deg (got $z3)", z3 in 21.0f..24.0f)

        val ac = CaptureLosMatcher.LosCandidate(
            entityUuid = "ent-air-cbp",
            label = "CBP Airbus H125",
            agency = KokohoAgency.DHS_AMO,
            isAirborne = true,
            isDrone = false,
            distanceM = 1400.0,
            bearingDeg = 45.0,
            angularErrorDeg = 1.0,
            elevationErrorDeg = 2.0,
            score = 3.0,
            lat = 32.244,
            lon = -110.892,
            aircraftTail = "N441CB",
            aircraftOwner = "U.S. Customs and Border Protection",
            altitudeFtAgl = 1500.0
        )
        val callouts = CaptureHudOverlayView.projectAircraftCallouts(
            observerLat = 32.236,
            observerLon = -110.903,
            cameraAzimuthDeg = 46.0f,
            cameraPitchDeg = 18.0f,
            effectiveHfovDeg = z3,
            aspectRatioHOverW = 1.5f,
            candidates = listOf(ac)
        )
        assertEquals(1, callouts.size)
        assertEquals("N441CB", callouts.first().label)
        assertTrue("Callout should sit near center of 3x telephoto frame", callouts.first().xNorm in 0.35f..0.65f)
    }

    @Test
    fun journeyE_blankOrDarkFrameDoesNotHallucinateVehicleOrColor() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        try {
            val pitchBlack = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(2, 2, 2))
            }
            val litScene = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(180, 190, 200))
                setPixel(20, 20, Color.rgb(30, 30, 30))
            }
            assertFalse("Pitch-black frame must be flagged as lacking visual signal", CaptureCvAnalyzer.hasUsableVisualSignal(pitchBlack))
            assertTrue("Lit scene must pass visual signal check", CaptureCvAnalyzer.hasUsableVisualSignal(litScene))

            val res = CaptureCvAnalyzer.analyzeBitmap(activity, pitchBlack)
            assertEquals("Blank/dark frame must not invent a vehicle color", "", res.dominantColor)
            assertEquals("Blank/dark frame must not invent a make", "", res.vehicleMake)
            assertEquals("Blank/dark frame must not invent a model", "", res.vehicleModel)
            assertTrue("Blank/dark frame must emit zero detectedEntities", res.detectedEntities.isEmpty())
            pitchBlack.recycle()
            litScene.recycle()
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
