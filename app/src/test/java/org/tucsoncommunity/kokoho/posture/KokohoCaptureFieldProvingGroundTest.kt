package org.tucsoncommunity.kokoho.posture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.appcompat.app.AppCompatActivity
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
import org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView
import org.tucsoncommunity.kokoho.ui.KokohoCaptureView
import java.io.File

/**
 * Field-return 2026-12-11 proving ground verifying every Capture Live-HUD, geometry,
 * ALPR cascade, MMR abstention, shade-aware color, and clean-UX invariant.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KokohoCaptureFieldProvingGroundTest {

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoCaptureView.resetCvManifestCheckThrottleForTest()
        CaptureCvAnalyzer.resetLivePlateTemporalGate()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    @Test
    fun fillCenterCoordinateMappingAnd90DegreeUprightRotationArePixelExact() {
        // 1. 90-degree upright rotation turns landscape sensor frame (640x480) into upright portrait (480x640)
        //    and moves a top-left red block [8..16, 4..12] to top-right [468..476, 8..16]
        val rawLandscape = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        rawLandscape.eraseColor(Color.BLACK)
        for (y in 4 until 12) {
            for (x in 8 until 16) {
                rawLandscape.setPixel(x, y, Color.RED)
            }
        }

        val upright90 = KokohoCaptureView.rotateBitmapUpright(rawLandscape, 90)
        assertEquals(480, upright90.width)
        assertEquals(640, upright90.height)
        val rot90Px = upright90.getPixel(480 - 1 - 8, 12)
        assertTrue("Expected red marker at top-right after 90-deg rotation, got ${Integer.toHexString(rot90Px)}", Color.red(rot90Px) > 200 && Color.blue(rot90Px) < 40)

        val same0 = KokohoCaptureView.rotateBitmapUpright(rawLandscape, 0)
        assertTrue("0-deg rotation must return original bitmap without copy", same0 === rawLandscape)

        val rot180 = KokohoCaptureView.rotateBitmapUpright(rawLandscape, 180)
        assertEquals(640, rot180.width)
        assertEquals(480, rot180.height)
        val rot180Px = rot180.getPixel(640 - 1 - 12, 480 - 1 - 8)
        assertTrue("Expected red marker at bottom-right after 180-deg rotation, got ${Integer.toHexString(rot180Px)}", Color.red(rot180Px) > 200 && Color.blue(rot180Px) < 40)

        val rot270 = KokohoCaptureView.rotateBitmapUpright(rawLandscape, 270)
        assertEquals(480, rot270.width)
        assertEquals(640, rot270.height)

        rawLandscape.recycle()
        upright90.recycle()
        rot180.recycle()
        rot270.recycle()

        // 2. FILL_CENTER mapping: upright 480x640 (aspect 0.75) in tall portrait viewport 1080x2160 (aspect 0.50)
        //    scale = max(1080/480=2.25, 2160/640=3.375) = 3.375 -> scaledW=1620, offsetX=-270, offsetY=0
        val centerBox = CaptureHudOverlayView.mapNormalizedBoxFillCenter(
            0.25f, 0.25f, 0.75f, 0.75f,
            imgW = 480, imgH = 640,
            viewW = 1080f, viewH = 2160f
        )
        assertEquals(135f, centerBox.left, 0.5f)
        assertEquals(945f, centerBox.right, 0.5f)
        assertEquals(540f, centerBox.top, 0.5f)
        assertEquals(1620f, centerBox.bottom, 0.5f)
        assertEquals(540f, centerBox.centerX(), 0.5f)
        assertEquals(1080f, centerBox.centerY(), 0.5f)

        // 3. Wider viewport (1000x1000) crops top/bottom instead of left/right
        val squareViewBox = CaptureHudOverlayView.mapNormalizedBoxFillCenter(
            0.0f, 0.5f, 1.0f, 0.5f,
            imgW = 480, imgH = 640,
            viewW = 1000f, viewH = 1000f
        )
        assertEquals(0f, squareViewBox.left, 0.5f)
        assertEquals(1000f, squareViewBox.right, 0.5f)
        assertEquals(500f, squareViewBox.centerY(), 0.5f)
    }

    @Test
    fun portraitVsLandscapeHfovFillCenterCropAndPointBlank3FtPlateDistance() {
        // Typical phone 4:3 rear sensor: 6.4 mm x 4.8 mm, focal length 4.5 mm
        val portraitHfov = KokohoCaptureView.computeSensorHfovDeg(6.4f, 4.8f, 4.5f, isPortrait = true)
        val landscapeHfov = KokohoCaptureView.computeSensorHfovDeg(6.4f, 4.8f, 4.5f, isPortrait = false)
        assertTrue("Portrait HFOV must use short axis (~56 deg), got $portraitHfov", portraitHfov in 55.0f..57.5f)
        assertTrue("Landscape HFOV must use long axis (~70.8 deg), got $landscapeHfov", landscapeHfov in 69.5f..72.0f)
        assertTrue("Portrait HFOV must be narrower than landscape HFOV", portraitHfov < landscapeHfov - 10f)

        // FILL_CENTER visible HFOV in a tall 9:20 viewport crops horizontal edges by viewAspect/imgAspect
        val visiblePortraitHfov = KokohoCaptureView.computeFillCenterVisibleHfovDeg(
            sensorHfovDeg = portraitHfov,
            imgW = 480,
            imgH = 640,
            viewW = 1080,
            viewH = 2160
        )
        assertTrue(
            "FILL_CENTER tall viewport must narrow visible HFOV (~39 deg), got $visiblePortraitHfov",
            visiblePortraitHfov in 37.5f..41.0f
        )

        // Point-blank 3 ft (0.9144 m) US plate (0.3048 m wide) in upright 480x640 portrait frame:
        // fPx = 480 / (2 * tan(56.14/2)) = 450 px -> plate width at 0.9144 m is ~150 px -> d = 0.9144 m (~3 ft)
        val fPx = CaptureCvAnalyzer.focalLengthPx(480, portraitHfov)
        val plateWidthAt3FtPx = (0.3048 * fPx) / 0.9144
        val distM = CaptureCvAnalyzer.estimatePlateDistanceM(plateWidthAt3FtPx, fPx)
        assertEquals("Point-blank 3 ft plate must NOT clamp at 1.5 m floor", 0.9144, distM, 0.03)
        assertEquals("3 ft", CaptureHudOverlayView.formatHudDistance(distM, useMetric = false))
    }

    @Test
    fun hudOverlayFormatsStrictImperialOrMetricNeverDualUnits() {
        // Direct formatter verification
        assertEquals("3 ft", CaptureHudOverlayView.formatHudDistance(0.91, useMetric = false))
        assertEquals("42 ft", CaptureHudOverlayView.formatHudDistance(12.80, useMetric = false))
        assertEquals("0.8 mi", CaptureHudOverlayView.formatHudDistance(1287.5, useMetric = false))

        assertEquals("1 m", CaptureHudOverlayView.formatHudDistance(0.91, useMetric = true))
        assertEquals("13 m", CaptureHudOverlayView.formatHudDistance(12.80, useMetric = true))
        assertEquals("1.3 km", CaptureHudOverlayView.formatHudDistance(1287.5, useMetric = true))

        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        try {
            val hud = CaptureHudOverlayView(activity)
            hud.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            hud.layout(0, 0, 1080, 1920)
            hud.updateLiveBoxes(
                boxes = listOf(
                    CaptureHudOverlayView.LiveBox(
                        x1Norm = 0.35f, y1Norm = 0.42f, x2Norm = 0.65f, y2Norm = 0.56f,
                        kind = "PLATE", label = "T7AOHZ", distanceM = 0.91
                    ),
                    CaptureHudOverlayView.LiveBox(
                        x1Norm = 0.10f, y1Norm = 0.20f, x2Norm = 0.40f, y2Norm = 0.40f,
                        kind = "VEHICLE", label = "Vehicle", distanceM = 12.8
                    )
                ),
                frameWidth = 480,
                frameHeight = 640
            )

            // Imperial mode -> ONLY ft/mi, NEVER "2m (5ft)"
            KokohoLocale.setMetric(activity, false)
            val bmpImp = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
            hud.draw(Canvas(bmpImp))
            assertTrue("Expected 'T7AOHZ · 3 ft' in Imperial HUD, got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("T7AOHZ · 3 ft"))
            assertTrue("Expected 'Vehicle · 42 ft' in Imperial HUD, got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("Vehicle · 42 ft"))
            assertTrue("Imperial HUD must never show dual-unit '(ft)' format", hud.lastRenderedBoxLabels.none { it.contains("(") })
            assertEquals("3 ft", hud.lastRenderedCenterLabel)
            bmpImp.recycle()

            // Metric mode -> ONLY m/km
            KokohoLocale.setMetric(activity, true)
            val bmpMet = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
            hud.draw(Canvas(bmpMet))
            assertTrue("Expected 'T7AOHZ · 1 m' in Metric HUD, got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("T7AOHZ · 1 m"))
            assertTrue("Expected 'Vehicle · 13 m' in Metric HUD, got ${hud.lastRenderedBoxLabels}", hud.lastRenderedBoxLabels.contains("Vehicle · 13 m"))
            assertEquals("1 m", hud.lastRenderedCenterLabel)
            bmpMet.recycle()
        } finally {
            KokohoLocale.setMetric(activity, false)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun centerpointReticleResolvesTargetOverlapAndDenseDepthPatches() {
        // 1. Target box overlapping (0.5, 0.5) populates center distance when depth model is absent
        val overlappingVeh = CaptureHudOverlayView.LiveBox(
            x1Norm = 0.30f, y1Norm = 0.30f, x2Norm = 0.70f, y2Norm = 0.70f,
            kind = "VEHICLE", label = "Vehicle", distanceM = 12.5
        )
        val offCenterVeh = CaptureHudOverlayView.LiveBox(
            x1Norm = 0.05f, y1Norm = 0.05f, x2Norm = 0.25f, y2Norm = 0.25f,
            kind = "VEHICLE", label = "Vehicle", distanceM = 6.0
        )
        assertNull(
            "Off-center box alone must not populate center reticle distance",
            CaptureHudOverlayView.resolveCenterDistanceM(null, listOf(offCenterVeh), 480, 640, 1080f, 1920f)
        )
        assertEquals(
            12.5,
            CaptureHudOverlayView.resolveCenterDistanceM(null, listOf(offCenterVeh, overlappingVeh), 480, 640, 1080f, 1920f)!!,
            0.01
        )
        // Explicit dense-depth center distance takes precedence over box fallback
        assertEquals(
            4.2,
            CaptureHudOverlayView.resolveCenterDistanceM(4.2, listOf(overlappingVeh), 480, 640, 1080f, 1920f)!!,
            0.01
        )

        // 2. Dense depth patch sampling: center 8% median & lower-30% box median + focal scaling
        val w = 100
        val h = 100
        val depthMap = FloatArray(w * h) { 25.0f }
        // Place center target at 3.2 m inside center 8% patch [46..54]
        for (y in 46 until 54) {
            for (x in 46 until 54) {
                depthMap[y * w + x] = 3.2f
            }
        }
        // Place lower 30% of a vehicle box [0.10..0.40, 0.20..0.80] (y in 62..80) at 8.5 m
        for (y in 62 until 80) {
            for (x in 16 until 34) {
                depthMap[y * w + x] = 8.5f
            }
        }
        val centerM = CaptureCvPolicy.sampleCenterPatchMedianM(depthMap, w, h, depthScale = 1.0)
        assertNotNull(centerM)
        assertEquals(3.2, centerM!!, 0.01)

        val boxM = CaptureCvPolicy.sampleBoxLower30MedianM(depthMap, w, h, 0.10f, 0.20f, 0.40f, 0.80f, depthScale = 1.0)
        assertNotNull(boxM)
        assertEquals(8.5, boxM!!, 0.01)

        // 3x telephoto narrowing HFOV scales depth linearly (~3x)
        val scale3x = CaptureCvPolicy.computeIntrinsicsDepthScale(
            effectiveHfovDeg = KokohoCaptureView.computeEffectiveHfovDeg(62f, 3.0f),
            refHfovDeg = 62f
        )
        assertEquals(3.0, scale3x, 0.05)

        // Zero-stretch center-crop short-edge FOV is identical between portrait 3:4 (HFOV=55) and landscape 4:3 (HFOV=69.53)
        val portShort = CaptureCvPolicy.computeShortEdgeFovDeg(55.0f, 3000, 4000)
        val landShort = CaptureCvPolicy.computeShortEdgeFovDeg(69.53f, 4000, 3000)
        assertEquals(55.0f, portShort, 0.05f)
        assertEquals(55.0f, landShort, 0.25f)

        // Box outside center-crop square returns null so caller falls back cleanly to focal rangefinder
        val farLeftOut = CaptureCvPolicy.sampleBoxInteriorMedianM(
            depthMap, w, h,
            x1Norm = 0.01f, y1Norm = 0.30f, x2Norm = 0.10f, y2Norm = 0.70f,
            cropX0Norm = 0.22f, cropY0Norm = 0f, cropWNorm = 0.56f, cropHNorm = 1f
        )
        assertEquals(null, farLeftOut)
    }

    @Test
    fun twoStageVehiclePlateGateAspectFilterPersonVetoAndTemporalPersistence() {
        // 1. Inside-vehicle plate gate: aspect 1.20..3.80, score >= 0.40
        assertTrue(CaptureCvPolicy.isValidVehicleRoiPlate(100, 100, 220, 160, 0.52f)) // aspect 2.0
        assertFalse("Square blob (aspect 1.0) must be rejected", CaptureCvPolicy.isValidVehicleRoiPlate(100, 100, 160, 160, 0.85f))
        assertFalse("Ultra-thin stripe (aspect 5.0) must be rejected", CaptureCvPolicy.isValidVehicleRoiPlate(100, 100, 300, 140, 0.85f))
        assertFalse("Low score < 0.40 must be rejected", CaptureCvPolicy.isValidVehicleRoiPlate(100, 100, 220, 160, 0.36f))

        // 2. Close-up tailgate exception: rejects bathroom mirror / selfie scenes whenever PERSON is present
        assertFalse(
            "Mirror/person scene must veto full-frame close-up plate fallback",
            CaptureCvPolicy.isValidCloseUpTailgatePlate(
                x1 = 150, y1 = 200, x2 = 310, y2 = 280, score = 0.82f,
                imgW = 480, hasAnyVehicle = false, hasAnyPerson = true,
                ocrText = "T7AOHZ", ocrConf = 0.88f
            )
        )
        // Rejects tiny background rectangles (< 12% width) or weak OCR (< 0.55)
        assertFalse(
            "Small non-tailgate box (< 12% width) must be rejected",
            CaptureCvPolicy.isValidCloseUpTailgatePlate(
                x1 = 200, y1 = 200, x2 = 240, y2 = 220, score = 0.78f,
                imgW = 480, hasAnyVehicle = false, hasAnyPerson = false,
                ocrText = "T7AOHZ", ocrConf = 0.82f
            )
        )
        assertFalse(
            "Unconfirmed OCR (< 0.55) must be rejected on close-up tailgate",
            CaptureCvPolicy.isValidCloseUpTailgatePlate(
                x1 = 150, y1 = 200, x2 = 310, y2 = 280, score = 0.78f,
                imgW = 480, hasAnyVehicle = false, hasAnyPerson = false,
                ocrText = "T7AOHZ", ocrConf = 0.41f
            )
        )
        // Accepts genuine 3 ft bumper tailgate plate with zero persons & strong OCR
        assertTrue(
            "Genuine point-blank tailgate plate with OCR >= 0.55 must pass",
            CaptureCvPolicy.isValidCloseUpTailgatePlate(
                x1 = 150, y1 = 200, x2 = 310, y2 = 280, score = 0.72f,
                imgW = 480, hasAnyVehicle = false, hasAnyPerson = false,
                ocrText = "T7AOHZ", ocrConf = 0.84f
            )
        )

        // 3. Live 2-frame temporal persistence gate
        val gate = CaptureCvPolicy.LivePlateTemporalGate()
        val unconfirmedCand = CaptureCvPolicy.LivePlateCandidate(
            x1Norm = 0.35f, y1Norm = 0.50f, x2Norm = 0.65f, y2Norm = 0.60f,
            score = 0.60f, plateText = "", ocrConfidence = 0.0f, distanceM = 1.0
        )
        assertTrue("Single-frame unconfirmed flicker must be suppressed", gate.filter(listOf(unconfirmedCand), nowMs = 1000L).isEmpty())
        val frame2 = gate.filter(listOf(unconfirmedCand.copy(x1Norm = 0.36f, x2Norm = 0.66f)), nowMs = 1350L)
        assertEquals("Second consecutive overlapping frame (IoU >= 0.35) must pass", 1, frame2.size)

        // High-confidence OCR >= 0.65 passes immediately on frame 1 even after reset
        gate.reset()
        val confirmedCand = unconfirmedCand.copy(plateText = "T7AOHZ", ocrConfidence = 0.82f)
        val frame1Confirmed = gate.filter(listOf(confirmedCand), nowMs = 2000L)
        assertEquals("OCR-confirmed plate (>= 0.65) must pass immediately", 1, frame1Confirmed.size)
    }

    @Test
    fun hierarchicalMmrAbstentionLetterboxAndShadeAwareColor() {
        // 1. Low-confidence guesses (0.27-0.43) must leave Make/Model/Year honestly blank
        val lowGuess = CaptureCvPolicy.resolveHierarchicalMmrDecision(
            preds = listOf(
                CaptureCvAnalyzer.MmrPrediction("Chevrolet", "Malibu", "2016-2025", "Sedan", 0.39f),
                CaptureCvAnalyzer.MmrPrediction("Ford", "Fusion", "2013-2020", "Sedan", 0.27f)
            ),
            makeConf = 0.43f,
            bestMake = "Chevrolet",
            bodyConf = 0.48f,
            bestBodyType = "Sedan",
            yoloxCocoClass = 2
        )
        assertFalse(lowGuess.rejectedAsBackground)
        assertEquals("", lowGuess.make)
        assertEquals("", lowGuess.model)
        assertEquals("", lowGuess.year)
        assertEquals("", lowGuess.bodyType)

        // 2. Low-confidence guess on YOLOX truck/bus keeps honest "Truck/Van" bodyType with blank Make/Model/Year
        val lowTruck = CaptureCvPolicy.resolveHierarchicalMmrDecision(
            preds = listOf(CaptureCvAnalyzer.MmrPrediction("Ford", "E-Series", "2015-2025", "Van", 0.34f)),
            makeConf = 0.41f,
            bestMake = "Ford",
            bodyConf = 0.42f,
            bestBodyType = "Van",
            yoloxCocoClass = 7 // COCO truck
        )
        assertEquals("", lowTruck.make)
        assertEquals("", lowTruck.model)
        assertEquals("", lowTruck.year)
        assertEquals("Truck/Van", lowTruck.bodyType)

        // 3. Moderate class conf (< 0.55) with strong makeConf >= 0.62 populates Make + BodyType ONLY
        val makeOnly = CaptureCvPolicy.resolveHierarchicalMmrDecision(
            preds = listOf(
                CaptureCvAnalyzer.MmrPrediction("Ford", "Transit", "2015-2025", "Van", 0.44f),
                CaptureCvAnalyzer.MmrPrediction("Ford", "E-Series", "2015-2025", "Van", 0.32f)
            ),
            makeConf = 0.76f,
            bestMake = "Ford",
            bodyConf = 0.76f,
            bestBodyType = "Van"
        )
        assertEquals("Ford", makeOnly.make)
        assertEquals("", makeOnly.model)
        assertEquals("", makeOnly.year)
        assertEquals("Van", makeOnly.bodyType)

        // 4. Calibrated high-confidence prediction populates full Make + Model + Year
        val fullHit = CaptureCvPolicy.resolveHierarchicalMmrDecision(
            preds = listOf(
                CaptureCvAnalyzer.MmrPrediction("Ford", "Explorer", "2020-2026", "SUV", 0.72f),
                CaptureCvAnalyzer.MmrPrediction("Chevrolet", "Tahoe", "2021-2026", "SUV", 0.14f)
            ),
            makeConf = 0.78f,
            bestMake = "Ford",
            bodyConf = 0.85f,
            bestBodyType = "SUV"
        )
        assertEquals("Ford", fullHit.make)
        assertEquals("Explorer", fullHit.model)
        assertEquals("2020-2026", fullHit.year)
        assertEquals("SUV", fullHit.bodyType)

        // 5. Explicit NOT_A_VEHICLE / BACKGROUND class rejects immediately
        val bgReject = CaptureCvPolicy.resolveHierarchicalMmrDecision(
            preds = listOf(CaptureCvAnalyzer.MmrPrediction("NOT_A_VEHICLE", "BACKGROUND", "", "NONE", 0.91f)),
            makeConf = 0.91f
        )
        assertTrue(bgReject.rejectedAsBackground)
        assertEquals("", bgReject.make)

        // 6. Aspect-preserving letterbox keeps wide van edges intact and pads top/bottom with ImageNet mean (124,116,104)
        val wideVan = Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888)
        wideVan.eraseColor(Color.WHITE)
        for (y in 20 until 80) {
            for (x in 0 until 24) wideVan.setPixel(x, y, Color.RED)        // far-left headlight
            for (x in 376 until 400) wideVan.setPixel(x, y, Color.BLUE)    // far-right taillight
        }
        val lb = CaptureCvPolicy.letterboxBitmap(wideVan, 224)
        assertEquals(224, lb.width)
        assertEquals(224, lb.height)
        val topPad = lb.getPixel(112, 5)
        assertEquals(124, Color.red(topPad))
        assertEquals(116, Color.green(topPad))
        assertEquals(104, Color.blue(topPad))
        // Both extreme left and right edges remain inside the 224x224 frame (not cropped out!)
        val leftCenter = lb.getPixel(6, 112)
        val rightCenter = lb.getPixel(218, 112)
        assertTrue("Left headlight must be preserved in letterbox", Color.red(leftCenter) > 180 && Color.green(leftCenter) < 60)
        assertTrue("Right taillight must be preserved in letterbox", Color.blue(rightCenter) > 180 && Color.red(rightCenter) < 60)
        wideVan.recycle()
        lb.recycle()

        // 7. Shade-aware color: shaded white under cool sky -> White; darker metallic -> Silver
        val shadedWhite = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(152, 162, 178)) // cool shadow tint over white van
        }
        val metallicSilver = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(126, 129, 134))
        }
        assertEquals("White", CaptureCvAnalyzer.estimateDominantBodyColor(shadedWhite))
        assertEquals("Silver", CaptureCvAnalyzer.estimateDominantBodyColor(metallicSilver))
        shadedWhite.recycle()
        metallicSilver.recycle()

        // 8. Reel color selection prefers largest VEHICLE box shot over shaded close-up plate shot
        val darkThumb = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(70, 70, 75)) }
        val litThumb = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(220, 220, 224)) }
        val dummyFile = File.createTempFile("proving_shot", ".jpg").apply { deleteOnExit() }
        val plateCloseUp = KokohoCaptureView.CapturedShot(
            shotId = "s-plate", capturedAtMs = 1000L, photoFile = dummyFile,
            jpegDataUrl = "data:image/jpeg;base64,AA", thumbnail = darkThumb,
            lat = null, lon = null, accuracyM = null, azimuthDeg = 0f, pitchDeg = 0f, hfovDeg = 56f,
            losMatch = null,
            cvResult = CaptureCvAnalyzer.CaptureCvResult(
                dominantColor = "Gray",
                plateText = "T7AOHZ",
                plateConfidence = 0.91f,
                detectedEntities = listOf(
                    CaptureCvAnalyzer.DetectedFrameEntity("pl-0", "PLATE", 0.3f, 0.4f, 0.7f, 0.6f, 0.9f, plateText = "T7AOHZ")
                )
            )
        )
        val fullVehicleShot = KokohoCaptureView.CapturedShot(
            shotId = "s-veh", capturedAtMs = 2000L, photoFile = dummyFile,
            jpegDataUrl = "data:image/jpeg;base64,BB", thumbnail = litThumb,
            lat = null, lon = null, accuracyM = null, azimuthDeg = 0f, pitchDeg = 0f, hfovDeg = 56f,
            losMatch = null,
            cvResult = CaptureCvAnalyzer.CaptureCvResult(
                dominantColor = "White",
                detectedEntities = listOf(
                    CaptureCvAnalyzer.DetectedFrameEntity("veh-0", "VEHICLE", 0.1f, 0.2f, 0.9f, 0.85f, 0.92f, vehicleColor = "White")
                )
            )
        )
        assertEquals("White", KokohoCaptureView.selectBestReelColor(listOf(plateCloseUp, fullVehicleShot)))
        darkThumb.recycle()
        litThumb.recycle()
    }

    @Test
    fun cleanViewfinderUxHidesCvPackPillWhenInstalledAndHidesLosPillWhenNoCandidate() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val modelDir = CaptureCvAnalyzer.modelDir(activity)
        try {
            // 1. Clean state with no LOS candidate -> losMatchPill MUST be View.GONE (no constant "New Sighting")
            val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})
            assertEquals("losMatchPill must be GONE when activeLosCandidate == null", View.GONE, captureView.losMatchPill.visibility)

            // 2. When CV pack IS installed -> cvPackPill MUST be View.GONE (no perpetual "Offline CV Ready")
            modelDir.mkdirs()
            File(modelDir, "manifest.json").writeText("""{"pack_version":"1.6.0-cv2","models":{}}""")
            File(modelDir, "plate_detector.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "plate_ocr.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "plate_ocr_config.json").writeText("{}")
            File(modelDir, "vehicle_mmr_v2_int8.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "vehicle_classes.txt").writeText("Ford|Explorer|2020-2026|SUV")
            assertTrue(CaptureCvAnalyzer.isPackInstalled(activity))

            captureView.syncCvPackBadge()
            assertEquals("cvPackPill must be GONE when pack is installed", View.GONE, captureView.cvPackPill.visibility)

            // 3. When an actual LOS entity enters frame -> losMatchPill shows with unit-aware distance
            KokohoLocale.setMetric(activity, false)
            val los = CaptureLosMatcher.LosCandidate(
                entityUuid = "ent-los-1",
                label = "DHS Unit 20",
                agency = KokohoAgency.DHS_HSI,
                isAirborne = false,
                isDrone = false,
                distanceM = 12.8,
                bearingDeg = 0.0,
                angularErrorDeg = 1.0,
                elevationErrorDeg = 0.0,
                score = 3.0,
                lat = 32.236,
                lon = -110.903
            )
            captureView.setActiveLosCandidateForTest(los)
            assertEquals(View.VISIBLE, captureView.losMatchPill.visibility)
            assertTrue(
                "LOS pill must show 'In line: DHS Unit 20 · 42 ft (tap to detach)', got ${captureView.losMatchPill.text}",
                captureView.losMatchPill.text.toString().contains("In line: DHS Unit 20 · 42 ft")
            )

            // Switching to Metric updates LOS pill to metric-only
            KokohoLocale.setMetric(activity, true)
            captureView.applyTheme()
            assertTrue(
                "Metric LOS pill must show '13 m', got ${captureView.losMatchPill.text}",
                captureView.losMatchPill.text.toString().contains("13 m")
            )

            // Tapping LOS pill while entity is in frame shows "Detached · tap to re-link"
            captureView.losMatchPill.performClick()
            assertEquals(View.VISIBLE, captureView.losMatchPill.visibility)
            assertEquals("Detached · tap to re-link", captureView.losMatchPill.text.toString())

            // As soon as LOS entity leaves frame -> losMatchPill hides completely (View.GONE)
            captureView.setActiveLosCandidateForTest(null)
            assertEquals(View.GONE, captureView.losMatchPill.visibility)

            captureView.destroy()
        } finally {
            KokohoLocale.setMetric(activity, false)
            modelDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun test8_cv3SmartphoneMetricDepthPowerLawCalibrationAndV3PackDetection() {
        // Verify Track B's exact Depth-Anything-V2-Metric-Outdoor-Small smartphone transfer curve
        val closePlateM = CaptureCvPolicy.calibrateSmartphoneMetricDepthM(5.72, 1.0, 0.0514, 1.610)
        val midVanM = CaptureCvPolicy.calibrateSmartphoneMetricDepthM(14.33, 1.0, 0.0514, 1.610)
        val acrossStreetM = CaptureCvPolicy.calibrateSmartphoneMetricDepthM(27.85, 1.0, 0.0514, 1.610)
        assertEquals(0.85, closePlateM, 0.05)
        assertEquals(3.73, midVanM, 0.15)
        assertEquals(10.88, acrossStreetM, 0.30)

        // Verify v3 pack files (`plate_detector_v3_int8.onnx` + `vehicle_mmr_v3_int8.onnx`) pass isPackInstalled
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val modelDir = CaptureCvAnalyzer.modelDir(activity)
        modelDir.deleteRecursively()
        try {
            modelDir.mkdirs()
            File(modelDir, "manifest.json").writeText("""{"pack_version":"1.6.0-cv3","models":{}}""")
            File(modelDir, "plate_detector_v3_int8.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "plate_ocr.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "plate_ocr_config.json").writeText("{}")
            File(modelDir, "vehicle_mmr_v3_int8.onnx").writeBytes(byteArrayOf(1))
            File(modelDir, "vehicle_classes.txt").writeText("Ford|E-Series|1995-2007|Van")
            assertTrue("v3 ONNX pack filenames must satisfy isPackInstalled", CaptureCvAnalyzer.isPackInstalled(activity))
        } finally {
            modelDir.deleteRecursively()
            controller.pause().stop().destroy()
        }
    }
}
