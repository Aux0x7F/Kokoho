package org.tucsoncommunity.kokoho.posture

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.SensorManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tucsoncommunity.kokoho.MainActivity
import org.tucsoncommunity.kokoho.databinding.ActivityMainBinding
import org.tucsoncommunity.kokoho.ui.CaptureHudOverlayView
import org.tucsoncommunity.kokoho.ui.CaptureOrientationGeometry
import org.tucsoncommunity.kokoho.ui.KokohoCaptureView
import org.tucsoncommunity.kokoho.ui.KokohoJourneyUi
import org.tucsoncommunity.kokoho.ui.KokohoRootMenuBuilder
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Verifies Kokoho Android's responsive Portrait + Landscape mobile architecture:
 *  - App shell orientation twist (portrait top bar + tabs vs landscape left rail + collapsible
 *    inline single-source nav menu submenu + collapse/expand handle + sharing sync)
 *  - Capture camera in-place right-side vertical rail (shutter, submit, vertical zoom pills,
 *    vertical thumbnail reel)
 *  - All 4 display rotations (`ROTATION_0/90/180/270`) sensor axis remapping & heading/pitch math
 *  - Portrait (`3:4`, `9:16`) and landscape (`4:3`, `16:9`) HFOV, `FILL_CENTER` box mapping,
 *    and ADS-B sky projection math
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KokohoLandscapeOrientationTest {

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoCaptureView.resetCvManifestCheckThrottleForTest()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun isDescendantOf(child: View, ancestor: ViewGroup): Boolean {
        var cur = child.parent
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun collectAllTexts(root: View): List<String> {
        val out = ArrayList<String>()
        fun walk(v: View) {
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

    @Test
    fun portraitAndLandscapeAppShellLayoutNavSubmenuRailCollapseAndSharingSync() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        try {
            KokohoSignatures.ensureLoaded(activity)
            KokohoSignatures.setContributionAllowedInSettings(activity, true)
            KokohoSignatures.setSharingActive(activity, false)

            val binding = ActivityMainBinding.inflate(LayoutInflater.from(activity))
            activity.setContentView(binding.root)
            val views = KokohoViews(
                activity = activity,
                binding = binding,
                onSwitchPanes = {},
                onFilterChanged = {}
            )

            // 1. Portrait defaults: topHeaderBar + horizontal tabRow visible, landscapeRail GONE
            assertFalse("Default portrait launch must not activate landscape shell", views.isLandscapeShellActive)
            assertEquals(View.VISIBLE, views.topHeaderBar.visibility)
            assertEquals(View.VISIBLE, views.tabRow.visibility)
            assertEquals(View.GONE, views.landscapeRail.root.visibility)
            assertEquals(LinearLayout.VERTICAL, (binding.root as LinearLayout).orientation)

            // 2. Twist to Landscape: topHeaderBar & horizontal tabRow vanish, left side pane appears
            views.applyOrientationLayout(landscape = true)
            assertTrue("Landscape shell must be active", views.isLandscapeShellActive)
            assertEquals("topHeaderBar must be GONE in landscape", View.GONE, views.topHeaderBar.visibility)
            assertEquals("Horizontal tabRow must be GONE in landscape", View.GONE, views.tabRow.visibility)
            assertEquals("Left side pane must be VISIBLE in landscape", View.VISIBLE, views.landscapeRail.root.visibility)
            assertEquals(LinearLayout.HORIZONTAL, (binding.root as LinearLayout).orientation)
            assertEquals(LinearLayout.VERTICAL, views.landscapeRail.tabsContainer.orientation)

            // Verify all 4 stacked tabs exist and switch active tab cleanly
            for (tab in listOf(KokohoViews.Tab.MONITOR, KokohoViews.Tab.MAP, KokohoViews.Tab.CAPTURE, KokohoViews.Tab.SEARCH)) {
                val railBtn = views.landscapeRail.tabButton(tab)
                assertNotNull("Landscape rail must render stacked tab $tab", railBtn)
                assertEquals(View.VISIBLE, railBtn!!.visibility)
                railBtn.performClick()
                assertEquals(tab, views.currentTab)
            }

            // 3. Single-source Sharing toggle in landscape rail stays synchronized with portrait shareToggleButton
            assertEquals("Share", views.landscapeRail.shareToggleButton.text.toString())
            assertEquals("Share", views.shareToggleButton.text.toString())
            assertFalse(views.isSharingPulsingRed)
            views.landscapeRail.shareToggleButton.performClick()
            assertEquals("Stop", views.landscapeRail.shareToggleButton.text.toString())
            assertEquals("Stop", views.shareToggleButton.text.toString())
            assertTrue("Tapping landscape rail share button must pulse red", views.isSharingPulsingRed)
            views.landscapeRail.shareToggleButton.performClick()
            assertEquals("Share", views.landscapeRail.shareToggleButton.text.toString())
            assertEquals("Share", views.shareToggleButton.text.toString())
            assertFalse(views.isSharingPulsingRed)

            // 4. Inline collapsible Nav Menu submenu under tabs matches single-source sandwich menu entries 1:1
            assertFalse("Inline Nav Menu must be collapsed by default", views.landscapeRail.isNavMenuExpanded)
            assertEquals(View.GONE, views.landscapeRail.navMenuSubmenuContainer.visibility)
            assertEquals("Menu v", views.landscapeRail.navMenuToggleButton.text.toString())

            views.landscapeRail.navMenuToggleButton.performClick()
            assertTrue("Tapping Menu toggle must expand inline submenu", views.landscapeRail.isNavMenuExpanded)
            assertEquals(View.VISIBLE, views.landscapeRail.navMenuSubmenuContainer.visibility)
            assertEquals("Menu ^", views.landscapeRail.navMenuToggleButton.text.toString())

            val canonicalEntries = KokohoJourneyUi.buildRootMenuEntries(activity, onFiltersChanged = {})
            val canonicalIds = canonicalEntries.map { it.id }
            val settingsIdx = canonicalIds.indexOf(KokohoRootMenuBuilder.ENTRY_SETTINGS)
            val guideIdx = canonicalIds.indexOf(KokohoRootMenuBuilder.ENTRY_GUIDE)
            val bugIdx = canonicalIds.indexOf(KokohoRootMenuBuilder.ENTRY_BUG_REPORT)
            assertTrue("Guide entry must appear immediately below Settings", settingsIdx >= 0 && guideIdx == settingsIdx + 1)
            assertTrue("Guide entry must appear immediately above Bug Report", bugIdx == guideIdx + 1)
            assertEquals(
                "Landscape inline menu items must match single-source RootMenuEntries 1:1",
                canonicalEntries.map { it.label },
                views.landscapeRail.renderedNavMenuLabels
            )
            // Verify portrait sandwich dialog renders the exact same single-source labels
            val sandwichDialog = KokohoJourneyUi.showRootSandwichMenu(activity, onFiltersChanged = {})
            val sandwichTexts = collectAllTexts(sandwichDialog.window!!.decorView)
            for (entry in canonicalEntries) {
                assertTrue(
                    "Portrait sandwich dialog missing single-source entry '${entry.label}'",
                    sandwichTexts.contains(entry.label)
                )
                assertNotNull(
                    "Landscape rail missing view for entry '${entry.id}'",
                    views.landscapeRail.navMenuItemView(entry.id)
                )
            }
            sandwichDialog.dismiss()

            // Verify tapping Filters in the landscape rail opens the shared Filters modal cleanly
            val filtersDialog = KokohoJourneyUi.showFiltersModal(activity, onFiltersChanged = {})
            assertTrue(filtersDialog.isShowing)
            assertTrue(collectAllTexts(filtersDialog.window!!.decorView).contains("Locations (Stations & Facilities)"))
            filtersDialog.dismiss()

            // Collapse inline menu again
            views.landscapeRail.navMenuToggleButton.performClick()
            assertFalse(views.landscapeRail.isNavMenuExpanded)
            assertEquals(View.GONE, views.landscapeRail.navMenuSubmenuContainer.visibility)
            assertEquals("Menu v", views.landscapeRail.navMenuToggleButton.text.toString())

            // 5. Left side rail collapse (`<`) & expand (`>`) handle
            assertFalse(views.isLandscapeRailCollapsed)
            assertEquals(View.VISIBLE, views.landscapeRail.railContentScroll.visibility)
            assertEquals(View.GONE, views.landscapeRail.collapsedHandleStrip.visibility)

            views.landscapeRail.collapseButton.performClick()
            assertTrue(views.isLandscapeRailCollapsed)
            assertEquals(View.GONE, views.landscapeRail.railContentScroll.visibility)
            assertEquals(View.VISIBLE, views.landscapeRail.collapsedHandleStrip.visibility)

            views.landscapeRail.expandButton.performClick()
            assertFalse(views.isLandscapeRailCollapsed)
            assertEquals(View.VISIBLE, views.landscapeRail.railContentScroll.visibility)
            assertEquals(View.GONE, views.landscapeRail.collapsedHandleStrip.visibility)

            // 6. Twisting back to Portrait restores topHeaderBar + horizontal tabRow and hides left rail
            views.applyOrientationLayout(landscape = false)
            assertFalse(views.isLandscapeShellActive)
            assertEquals(View.VISIBLE, views.topHeaderBar.visibility)
            assertEquals(View.VISIBLE, views.tabRow.visibility)
            assertEquals(View.GONE, views.landscapeRail.root.visibility)

            views.destroy()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [34], qualifiers = "w844dp-h390dp-land")
    fun landscapeResourceQualifierLaunchesMainActivityDirectlyIntoLandscapeShellAndPreservesState() {
        val ctrl1 = Robolectric.buildActivity(MainActivity::class.java).setup()
        val act1 = ctrl1.get()
        try {
            assertTrue(
                "MainActivity created under landscape qualifiers must activate landscape shell immediately",
                act1.kokohoViews.isLandscapeShellActive
            )
            assertEquals(View.GONE, act1.kokohoViews.topHeaderBar.visibility)
            assertEquals(View.VISIBLE, act1.kokohoViews.landscapeRail.root.visibility)

            // Prove real landscape measure+layout gives rightMainColumn and active Capture full width/height
            // (regression guard against hidden legacy XML FrameLayout wrappers stealing MATCH_PARENT width).
            val rootLinear = act1.kokohoViews.landscapeRail.root.parent as LinearLayout
            val visibleRootChildren = (0 until rootLinear.childCount)
                .map { rootLinear.getChildAt(it) }
                .filter { it.visibility == View.VISIBLE }
            assertEquals(
                "Only landscapeRail and rightMainColumn may be VISIBLE in rootLinear during landscape",
                2,
                visibleRootChildren.size
            )
            act1.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
            rootLinear.measure(
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
            )
            rootLinear.layout(0, 0, 2400, 1080)
            val rightCol = visibleRootChildren[1]
            assertTrue(
                "rightMainColumn must receive non-zero width in landscape, got ${rightCol.measuredWidth}",
                rightCol.measuredWidth > 1800
            )
            val cvMeasured = act1.kokohoViews.captureView!!.root
            assertTrue(
                "Capture root must receive full landscape width, got ${cvMeasured.measuredWidth}",
                cvMeasured.measuredWidth > 1800
            )
            assertTrue(
                "Capture root must receive full landscape height, got ${cvMeasured.measuredHeight}",
                cvMeasured.measuredHeight > 900
            )

            // Switch to Capture, collapse rail, and add a captured shot
            act1.kokohoViews.selectTab(KokohoViews.Tab.CAPTURE)
            act1.kokohoViews.setLandscapeRailCollapsed(true)
            val cv1 = act1.kokohoViews.captureView!!
            assertTrue("Capture view created under landscape qualifiers must activate right rail", cv1.isLandscapeControlsActive)
            assertEquals(View.GONE, cv1.portraitBottomDock.visibility)
            assertEquals(View.VISIBLE, cv1.landscapeRightRail.visibility)

            val thumb = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val dummyFile = File.createTempFile("land_rot_shot", ".jpg").apply { deleteOnExit() }
            cv1.addProcessedShotForTest(
                KokohoCaptureView.CapturedShot(
                    shotId = "rot-shot-1",
                    capturedAtMs = 123456L,
                    photoFile = dummyFile,
                    jpegDataUrl = "data:image/jpeg;base64,AA",
                    thumbnail = thumb,
                    lat = 32.2226,
                    lon = -110.9747,
                    accuracyM = 5f,
                    azimuthDeg = 90f,
                    pitchDeg = 0f,
                    hfovDeg = 70f,
                    losMatch = null,
                    cvResult = CaptureCvAnalyzer.CaptureCvResult(plateText = "AZ9999", plateConfidence = 0.9f)
                )
            )

            // Save instance state and recreate MainActivity (simulating orientation/config change)
            val saved = Bundle()
            ctrl1.saveInstanceState(saved)
            assertEquals("CAPTURE", saved.getString(MainActivity.STATE_CURRENT_TAB))
            assertTrue(saved.getBoolean(MainActivity.STATE_LANDSCAPE_RAIL_COLLAPSED))
            assertNotNull(saved.getString(MainActivity.STATE_CAPTURE_REEL_TOKEN))

            val ctrl2 = Robolectric.buildActivity(MainActivity::class.java).setup(saved)
            val act2 = ctrl2.get()
            try {
                assertEquals(KokohoViews.Tab.CAPTURE, act2.kokohoViews.currentTab)
                assertTrue(act2.kokohoViews.isLandscapeShellActive)
                assertTrue(act2.kokohoViews.isLandscapeRailCollapsed)
                assertEquals(1, act2.kokohoViews.captureView!!.capturedShots.size)
                assertEquals("rot-shot-1", act2.kokohoViews.captureView!!.capturedShots.first().shotId)
            } finally {
                ctrl2.pause().stop().destroy()
            }
            thumb.recycle()
        } finally {
            ctrl1.pause().stop().destroy()
        }
    }

    @Test
    fun captureViewTwistsInPlaceBetweenPortraitBottomDockAndLandscapeRightRail() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        val thumb = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.LTGRAY) }
        val dummyFile = File.createTempFile("cap_twist_shot", ".jpg").apply { deleteOnExit() }
        try {
            val captureView = KokohoCaptureView(activity, onRequestCameraPermission = {})

            // 1. Portrait state
            assertFalse(captureView.isLandscapeControlsActive)
            assertEquals(
                "Camera PreviewView must always use crop-to-fill FILL_CENTER in portrait",
                PreviewView.ScaleType.FILL_CENTER,
                captureView.previewView.scaleType
            )
            assertEquals(View.VISIBLE, captureView.portraitBottomDock.visibility)
            assertEquals(View.GONE, captureView.landscapeRightRail.visibility)
            assertEquals(LinearLayout.HORIZONTAL, captureView.zoomPillsRow.orientation)
            assertTrue(isDescendantOf(captureView.shutterButton, captureView.portraitBottomDock))
            assertTrue(isDescendantOf(captureView.submitArrowButton, captureView.portraitBottomDock))
            assertTrue(isDescendantOf(captureView.zoomPillsRow, captureView.portraitBottomDock))

            // 2. Twist in place to Landscape
            captureView.applyOrientationLayout(landscape = true)
            assertTrue(captureView.isLandscapeControlsActive)
            assertEquals(
                "Camera PreviewView must always use crop-to-fill FILL_CENTER in landscape",
                PreviewView.ScaleType.FILL_CENTER,
                captureView.previewView.scaleType
            )
            assertEquals(View.GONE, captureView.portraitBottomDock.visibility)
            assertEquals(View.VISIBLE, captureView.landscapeRightRail.visibility)
            assertEquals(LinearLayout.VERTICAL, captureView.zoomPillsRow.orientation)
            assertTrue("Shutter must move into landscapeRightRail", isDescendantOf(captureView.shutterButton, captureView.landscapeRightRail))
            assertTrue("Submit arrow must move into landscapeRightRail", isDescendantOf(captureView.submitArrowButton, captureView.landscapeRightRail))
            assertTrue("Vertical zoom pills must move into landscapeRightRail", isDescendantOf(captureView.zoomPillsRow, captureView.landscapeRightRail))
            assertEquals("Empty reel hides vertical thumbnail strip", View.GONE, captureView.thumbnailVerticalScroll.visibility)

            // Zoom pills still work while stacked vertically
            val pill3x = (0 until captureView.zoomPillsRow.childCount)
                .map { captureView.zoomPillsRow.getChildAt(it) as TextView }
                .first { it.text.toString() == "3x" }
            pill3x.performClick()
            assertEquals(3.0f, captureView.currentZoomRatio, 0.01f)

            // Capturing a shot reveals the vertical thumbnail rail and enables submit arrow
            captureView.addProcessedShotForTest(
                KokohoCaptureView.CapturedShot(
                    shotId = "shot-land-1",
                    capturedAtMs = 1000L,
                    photoFile = dummyFile,
                    jpegDataUrl = "data:image/jpeg;base64,AA",
                    thumbnail = thumb,
                    lat = 32.22,
                    lon = -110.97,
                    accuracyM = 4f,
                    azimuthDeg = 45f,
                    pitchDeg = -5f,
                    hfovDeg = 68f,
                    losMatch = null,
                    cvResult = CaptureCvAnalyzer.CaptureCvResult(plateText = "K0K0H0", plateConfidence = 0.92f)
                )
            )
            assertEquals(View.VISIBLE, captureView.thumbnailVerticalScroll.visibility)
            assertTrue(captureView.submitArrowButton.isEnabled)
            assertEquals("1 ->", captureView.submitArrowButton.text.toString())
            val landThumbCard = captureView.thumbnailStripRow.getChildAt(0) as LinearLayout
            val landThumbFrame = landThumbCard.getChildAt(0) as FrameLayout
            val landThumbIv = landThumbFrame.getChildAt(0) as ImageView
            assertEquals(
                "Landscape reel thumbnail must use crop-to-fill CENTER_CROP",
                ImageView.ScaleType.CENTER_CROP,
                landThumbIv.scaleType
            )

            // 3. Twist back to Portrait cleanly
            val cfgPortrait = Configuration(activity.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_PORTRAIT
            }
            captureView.onConfigurationChanged(cfgPortrait)
            assertFalse(captureView.isLandscapeControlsActive)
            assertEquals(PreviewView.ScaleType.FILL_CENTER, captureView.previewView.scaleType)
            assertEquals(View.VISIBLE, captureView.portraitBottomDock.visibility)
            assertEquals(View.GONE, captureView.landscapeRightRail.visibility)
            assertEquals(View.GONE, captureView.thumbnailVerticalScroll.visibility)
            assertEquals(LinearLayout.HORIZONTAL, captureView.zoomPillsRow.orientation)
            assertTrue(isDescendantOf(captureView.shutterButton, captureView.portraitBottomDock))
            val portThumbCard = captureView.thumbnailStripRow.getChildAt(0) as LinearLayout
            val portThumbFrame = portThumbCard.getChildAt(0) as FrameLayout
            val portThumbIv = portThumbFrame.getChildAt(0) as ImageView
            assertEquals(
                "Portrait reel thumbnail must use crop-to-fill CENTER_CROP",
                ImageView.ScaleType.CENTER_CROP,
                portThumbIv.scaleType
            )

            captureView.destroy()
        } finally {
            thumb.recycle()
            controller.pause().stop().destroy()
        }
    }

    /**
     * Builds a physically exact 3x3 world-from-device rotation matrix (row-major: rows are World
     * East, North, Up; columns are Device +X, +Y, +Z) when the rear camera (`-Z_dev`) aims at
     * [targetAzimuthDeg] (0=N, 90=E, 180=S, 270=W) and [targetPitchDeg] (+up, -down) while the
     * handset is held at [displayRotation] (`ROTATION_0`, `90`, `180`, `270`).
     */
    private fun buildSyntheticDeviceRotationMatrix(
        targetAzimuthDeg: Double,
        targetPitchDeg: Double,
        displayRotation: Int
    ): FloatArray {
        val az = Math.toRadians(targetAzimuthDeg)
        val el = Math.toRadians(targetPitchDeg)

        // World basis for the upright camera frame:
        // camForward (-Z_dev) points along (az, el)
        val fwdE = sin(az) * cos(el)
        val fwdN = cos(az) * cos(el)
        val fwdU = sin(el)

        // screenRight in world (horizontal, perpendicular to camForward)
        val rightE = cos(az)
        val rightN = -sin(az)
        val rightU = 0.0

        // screenUp = camForward x screenRight (wait: right x forward = up? Check N: right=(1,0,0), fwd=(0,1,0) => right x fwd = (0,0,1) = Up!)
        val upE = rightN * fwdU - rightU * fwdN
        val upN = rightU * fwdE - rightE * fwdU
        val upU = rightE * fwdN - rightN * fwdE

        // Device axes in world coords depending on displayRotation (CCW rotation of display relative to natural portrait):
        //  ROTATION_0:   X_dev = +right, Y_dev = +up,    Z_dev = -fwd
        //  ROTATION_90:  X_dev = +up,    Y_dev = -right, Z_dev = -fwd
        //  ROTATION_180: X_dev = -right, Y_dev = -up,    Z_dev = -fwd
        //  ROTATION_270: X_dev = -up,    Y_dev = +right, Z_dev = -fwd
        val (xE, xN, xU, yE, yN, yU) = when (displayRotation) {
            Surface.ROTATION_0 -> doubleArrayOf(rightE, rightN, rightU, upE, upN, upU)
            Surface.ROTATION_90 -> doubleArrayOf(upE, upN, upU, -rightE, -rightN, -rightU)
            Surface.ROTATION_180 -> doubleArrayOf(-rightE, -rightN, -rightU, -upE, -upN, -upU)
            Surface.ROTATION_270 -> doubleArrayOf(-upE, -upN, -upU, rightE, rightN, rightU)
            else -> error("Unsupported rotation $displayRotation")
        }
        val zE = -fwdE
        val zN = -fwdN
        val zU = -fwdU

        return floatArrayOf(
            xE.toFloat(), yE.toFloat(), zE.toFloat(),
            xN.toFloat(), yN.toFloat(), zN.toFloat(),
            xU.toFloat(), yU.toFloat(), zU.toFloat()
        )
    }

    private operator fun DoubleArray.component6(): Double = this[5]

    private fun angularErrorDeg(a: Float, b: Float): Float {
        var d = (a - b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return abs(d)
    }

    @Test
    fun allFourDisplayRotationsRemapAxesAndPreserveExactAzimuthAndPitch() {
        assertEquals(SensorManager.AXIS_X to SensorManager.AXIS_Z, KokohoCaptureView.remapAxesForDisplayRotation(Surface.ROTATION_0))
        assertEquals(SensorManager.AXIS_Z to SensorManager.AXIS_MINUS_X, KokohoCaptureView.remapAxesForDisplayRotation(Surface.ROTATION_90))
        assertEquals(SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Z, KokohoCaptureView.remapAxesForDisplayRotation(Surface.ROTATION_180))
        assertEquals(SensorManager.AXIS_MINUS_Z to SensorManager.AXIS_X, KokohoCaptureView.remapAxesForDisplayRotation(Surface.ROTATION_270))

        val rotations = listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270)
        val azimuths = listOf(0.0, 90.0, 180.0, 270.0)
        val pitches = listOf(0.0, 22.0, -15.0)

        for (rot in rotations) {
            for (az in azimuths) {
                for (pitch in pitches) {
                    val rotMat = buildSyntheticDeviceRotationMatrix(az, pitch, rot)
                    val (gotAz, gotPitch) = KokohoCaptureView.computeCameraAzimuthAndPitchDeg(rotMat, rot)
                    assertTrue(
                        "Rotation=$rot targetAz=$az targetPitch=$pitch: expected az~$az got $gotAz",
                        angularErrorDeg(gotAz, az.toFloat()) < 0.5f
                    )
                    assertEquals(
                        "Rotation=$rot targetAz=$az targetPitch=$pitch: pitch mismatch",
                        pitch.toFloat(),
                        gotPitch,
                        0.5f
                    )
                }
            }
        }
    }

    @Test
    fun portraitAndLandscapeHfovFillCenterAndSkyProjectionMath() {
        // 4:3 physical sensor: 6.4 mm x 4.8 mm, f = 4.5 mm
        val portraitHfov = KokohoCaptureView.computeSensorHfovDeg(6.4f, 4.8f, 4.5f, isPortrait = true)
        val landscapeHfov = KokohoCaptureView.computeSensorHfovDeg(6.4f, 4.8f, 4.5f, isPortrait = false)
        assertTrue(portraitHfov in 55.0f..57.5f)
        assertTrue(landscapeHfov in 69.5f..72.0f)

        // 1. Portrait 3:4 image in 3:4 viewport -> no horizontal crop
        assertEquals(
            portraitHfov,
            KokohoCaptureView.computeFillCenterVisibleHfovDeg(portraitHfov, 480, 640, 900, 1200),
            0.05f
        )
        // 2. Portrait 3:4 image in 9:16 viewport -> horizontal crop narrows visible HFOV
        val vis9x16 = KokohoCaptureView.computeFillCenterVisibleHfovDeg(portraitHfov, 480, 640, 1080, 1920)
        assertTrue("3:4 in 9:16 portrait must narrow HFOV, got $vis9x16", vis9x16 < portraitHfov - 8f)

        // 3. Landscape 4:3 image in 4:3 viewport -> full landscape HFOV preserved
        assertEquals(
            landscapeHfov,
            KokohoCaptureView.computeFillCenterVisibleHfovDeg(landscapeHfov, 640, 480, 1200, 900),
            0.05f
        )
        // 4. Landscape 4:3 image in 16:9 viewport -> FILL_CENTER crops top/bottom, preserving full horizontal HFOV!
        assertEquals(
            landscapeHfov,
            KokohoCaptureView.computeFillCenterVisibleHfovDeg(landscapeHfov, 640, 480, 1920, 1080),
            0.05f
        )
        // 5. Landscape 16:9 image in 4:3 viewport -> FILL_CENTER crops left/right, narrowing visible HFOV
        val vis16x9In4x3 = KokohoCaptureView.computeFillCenterVisibleHfovDeg(landscapeHfov, 1280, 720, 1200, 900)
        assertTrue("16:9 in 4:3 landscape must narrow HFOV, got $vis16x9In4x3", vis16x9In4x3 < landscapeHfov - 10f)

        // 6. FILL_CENTER box mapping across landscape 4:3 -> 16:9 (1920x1080):
        //    scale = max(1920/640=3.0, 1080/480=2.25) = 3.0 -> scaledW=1920, scaledH=1440, offsetX=0, offsetY=-180
        val landBox = CaptureHudOverlayView.mapNormalizedBoxFillCenter(
            0.25f, 0.25f, 0.75f, 0.75f,
            imgW = 640, imgH = 480,
            viewW = 1920f, viewH = 1080f
        )
        assertEquals(480f, landBox.left, 0.5f)
        assertEquals(1440f, landBox.right, 0.5f)
        assertEquals(180f, landBox.top, 0.5f)
        assertEquals(900f, landBox.bottom, 0.5f)
        assertEquals(960f, landBox.centerX(), 0.5f)
        assertEquals(540f, landBox.centerY(), 0.5f)

        // 7. Landscape 16:9 -> 16:9 exact 1:1 mapping
        val exact16x9 = CaptureHudOverlayView.mapNormalizedBoxFillCenter(
            0.2f, 0.3f, 0.8f, 0.7f,
            imgW = 1280, imgH = 720,
            viewW = 1920f, viewH = 1080f
        )
        assertEquals(384f, exact16x9.left, 0.5f)
        assertEquals(1536f, exact16x9.right, 0.5f)
        assertEquals(324f, exact16x9.top, 0.5f)
        assertEquals(756f, exact16x9.bottom, 0.5f)

        // 8. Portrait 9:16 -> 9:16 exact 1:1 mapping
        val exact9x16 = CaptureHudOverlayView.mapNormalizedBoxFillCenter(
            0.2f, 0.3f, 0.8f, 0.7f,
            imgW = 720, imgH = 1280,
            viewW = 1080f, viewH = 1920f
        )
        assertEquals(216f, exact9x16.left, 0.5f)
        assertEquals(864f, exact9x16.right, 0.5f)
        assertEquals(576f, exact9x16.top, 0.5f)
        assertEquals(1344f, exact9x16.bottom, 0.5f)

        // 9. Landscape 16:9 ADS-B sky projection projects centered airborne target directly to (0.5, 0.5)
        val airborneTarget = CaptureLosMatcher.LosCandidate(
            entityUuid = "air-land-1",
            label = "N123AB",
            agency = KokohoAgency.DHS_AMO,
            isAirborne = true,
            isDrone = false,
            distanceM = 1000.0,
            bearingDeg = 90.0,
            angularErrorDeg = 0.0,
            elevationErrorDeg = 0.0,
            score = 5.0,
            lat = 32.22,
            lon = -110.96,
            altitudeFtAgl = 1000.0, // 304.8 m -> elev ~16.95 deg
            aircraftTail = "N123AB"
        )
        val skyCallouts = CaptureHudOverlayView.projectAircraftCallouts(
            observerLat = 32.22,
            observerLon = -110.97,
            cameraAzimuthDeg = 90f,
            cameraPitchDeg = 16.95f,
            effectiveHfovDeg = landscapeHfov,
            aspectRatioHOverW = 9f / 16f,
            candidates = listOf(airborneTarget),
            useMetric = false
        )
        assertEquals(1, skyCallouts.size)
        assertEquals(0.5f, skyCallouts.first().xNorm, 0.02f)
        assertEquals(0.5f, skyCallouts.first().yNorm, 0.02f)

        // 10. Zero-stretch center-crop-to-fill thumbnailing preserves square geometry on 9:16 portrait & 16:9 landscape
        val tallPortrait = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
            // Centered 90x90 square (half of short edge 180)
            for (y in 115 until 205) {
                for (x in 45 until 135) setPixel(x, y, Color.RED)
            }
        }
        val portThumb = CaptureOrientationGeometry.centerCropToFill(tallPortrait, 140, 140)
        assertEquals(140, portThumb.width)
        assertEquals(140, portThumb.height)
        // Inside 140x140 center crop (180x180 -> 140x140), the 90x90 red square maps symmetrically to [35..105] on BOTH axes!
        assertTrue(Color.red(portThumb.getPixel(70, 70)) > 200)
        assertTrue(Color.red(portThumb.getPixel(40, 70)) > 200)
        assertTrue(Color.red(portThumb.getPixel(70, 40)) > 200)
        assertTrue(Color.red(portThumb.getPixel(20, 70)) < 40)
        assertTrue(Color.red(portThumb.getPixel(70, 20)) < 40)

        val wideLandscape = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLACK)
            for (y in 45 until 135) {
                for (x in 115 until 205) setPixel(x, y, Color.BLUE)
            }
        }
        val landThumb = CaptureOrientationGeometry.centerCropToFill(wideLandscape, 140, 140)
        assertEquals(140, landThumb.width)
        assertEquals(140, landThumb.height)
        assertTrue(Color.blue(landThumb.getPixel(70, 70)) > 200)
        assertTrue(Color.blue(landThumb.getPixel(40, 70)) > 200)
        assertTrue(Color.blue(landThumb.getPixel(70, 40)) > 200)
        assertTrue(Color.blue(landThumb.getPixel(20, 70)) < 40)
        assertTrue(Color.blue(landThumb.getPixel(70, 20)) < 40)

        tallPortrait.recycle()
        portThumb.recycle()
        wideLandscape.recycle()
        landThumb.recycle()
    }
}
