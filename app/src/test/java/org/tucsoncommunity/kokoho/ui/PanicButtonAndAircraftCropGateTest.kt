package org.tucsoncommunity.kokoho.ui

import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.tucsoncommunity.kokoho.databinding.ActivityMainBinding
import org.tucsoncommunity.kokoho.posture.CaptureCvPolicy
import org.tucsoncommunity.kokoho.posture.KokohoDatabaseV2
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.KokohoViews

/**
 * Verifies:
 * 1. Persistent "Hold to Panic" UX on the Monitor tab (full-time descriptive subtext directly
 *    beneath the button, locked width during 5s countdown, left-aligned countdown away from
 *    the pressing thumb, clean EN/ES localization, and portrait/landscape layout without clipping).
 * 2. Non-rebake distant-aircraft crop-size floor in [CaptureCvPolicy.resolveAircraftCropGate].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanicButtonAndAircraftCropGateTest {

    @Before
    fun setUp() {
        KokohoDatabaseV2.closeAndResetForTest()
        KokohoCaptureView.resetCvManifestCheckThrottleForTest()
    }

    @After
    fun tearDown() {
        KokohoDatabaseV2.closeAndResetForTest()
    }

    private fun layoutRoot(root: View, widthPx: Int, heightPx: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)
    }

    @Test
    fun monitorPanicHoldButtonUXCountdownWidthLockLocaleAndLandscape() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = controller.get()
        try {
            KokohoLocale.setLocaleOverride(activity, "en")
            KokohoSignatures.ensureLoaded(activity)

            val binding = ActivityMainBinding.inflate(LayoutInflater.from(activity))
            activity.setContentView(binding.root)
            val views = KokohoViews(
                activity = activity,
                binding = binding,
                onSwitchPanes = {},
                onFilterChanged = {}
            )

            val panicBtn = views.panicHoldButtonForTest()
            val panicSubtext = views.panicSubtextForTest()

            // 1. Idle EN state: "Hold to Panic", centered, and full-time descriptive subtext directly beneath
            assertEquals("Hold to Panic", panicBtn.text.toString())
            assertEquals(View.VISIBLE, panicBtn.visibility)
            assertEquals(View.VISIBLE, panicSubtext.visibility)
            assertEquals(
                "Hold 5 seconds to send an alert to nearby devices within 150 ft and mark your location on the public map.",
                panicSubtext.text.toString()
            )
            assertEquals(Gravity.CENTER, panicBtn.gravity)

            val footerParent = panicBtn.parent as ViewGroup
            val btnIdx = footerParent.indexOfChild(panicBtn)
            val subIdx = footerParent.indexOfChild(panicSubtext)
            assertEquals("panicSubtext must sit directly beneath panicHoldButton", btnIdx + 1, subIdx)

            // Measure and layout in portrait (1080x2340) to establish idle button width
            layoutRoot(binding.root, 1080, 2340)
            val idleWidth = panicBtn.width
            assertTrue("Idle Hold to Panic button must have positive width, got $idleWidth", idleWidth > 0)
            assertTrue(
                "panicSubtext must render below panicHoldButton (subTop=${panicSubtext.top}, btnBottom=${panicBtn.bottom})",
                panicSubtext.top >= panicBtn.bottom
            )

            // 2. ACTION_DOWN: left-aligned countdown "5s...", width locked >= idleWidth, subtext stays VISIBLE
            val downTime = SystemClock.uptimeMillis()
            val downEvent = MotionEvent.obtain(
                downTime,
                downTime,
                MotionEvent.ACTION_DOWN,
                panicBtn.width * 0.5f,
                panicBtn.height * 0.5f,
                0
            )
            try {
                panicBtn.dispatchTouchEvent(downEvent)
            } finally {
                downEvent.recycle()
            }

            assertEquals("5s...", panicBtn.text.toString())
            assertEquals(
                "Countdown must left-align via Gravity.START",
                Gravity.START,
                panicBtn.gravity and Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK
            )
            assertEquals(
                "Countdown must remain vertically centered",
                Gravity.CENTER_VERTICAL,
                panicBtn.gravity and Gravity.VERTICAL_GRAVITY_MASK
            )
            assertEquals(View.VISIBLE, panicSubtext.visibility)

            // Re-layout while holding to verify width never shrinks when label shortens to "5s..."
            layoutRoot(binding.root, 1080, 2340)
            assertTrue(
                "Button width during countdown (${panicBtn.width}) must stay >= idle width ($idleWidth)",
                panicBtn.width >= idleWidth
            )
            assertTrue(
                "Button measuredWidth during countdown (${panicBtn.measuredWidth}) must stay >= idle width ($idleWidth)",
                panicBtn.measuredWidth >= idleWidth
            )

            // 3. ACTION_UP: restores "Hold to Panic" and centered gravity while subtext remains VISIBLE
            val upEvent = MotionEvent.obtain(
                downTime,
                downTime + 150L,
                MotionEvent.ACTION_UP,
                panicBtn.width * 0.5f,
                panicBtn.height * 0.5f,
                0
            )
            try {
                panicBtn.dispatchTouchEvent(upEvent)
            } finally {
                upEvent.recycle()
            }

            assertEquals("Hold to Panic", panicBtn.text.toString())
            assertEquals(Gravity.CENTER, panicBtn.gravity)
            assertEquals(View.VISIBLE, panicSubtext.visibility)

            // 4. Switching locale to Spanish updates both button and persistent subtext
            KokohoLocale.setLocaleOverride(activity, "es")
            views.refreshLocalization()
            assertEquals("Manten para Panico", panicBtn.text.toString())
            assertEquals(
                "Manten presionado 5 segundos para enviar alerta a dispositivos cercanos en 150 pies y marcar tu ubicacion en el mapa publico.",
                panicSubtext.text.toString()
            )
            assertEquals(View.VISIBLE, panicSubtext.visibility)

            // 5. Landscape orientation keeps both Hold to Panic and subtext visible without clipping
            views.applyOrientationLayout(landscape = true)
            layoutRoot(binding.root, 2400, 1080)
            assertEquals(View.VISIBLE, panicBtn.visibility)
            assertEquals(View.VISIBLE, panicSubtext.visibility)
            assertTrue("Landscape panic button must have positive width", panicBtn.width > 0)
            assertTrue("Landscape panic button must have positive height", panicBtn.height > 0)
            assertTrue("Landscape panic subtext must have positive width", panicSubtext.width > 0)
            assertTrue("Landscape panic subtext must have positive height", panicSubtext.height > 0)
            assertTrue(
                "Landscape subtext must sit below panic button (subTop=${panicSubtext.top}, btnBottom=${panicBtn.bottom})",
                panicSubtext.top >= panicBtn.bottom
            )
            val footerHeight = footerParent.height
            assertTrue(
                "Landscape subtext must not clip past footer bottom (subBottom=${panicSubtext.bottom}, footerH=$footerHeight)",
                panicSubtext.bottom <= footerHeight
            )

            KokohoLocale.setLocaleOverride(activity, "en")
            views.destroy()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aircraftCropGateSkipsTinySkySpecksTightensDistantJetsAndKeepsNormalCloseCrops() {
        val normalCosine = 0.38f
        val normalMargin = 0.05f

        // 1. 20x16 px sky speck -> skip fine-grained aircraft_v4 completely
        val tinySpeck = CaptureCvPolicy.resolveAircraftCropGate(
            cropWidthPx = 20,
            cropHeightPx = 16,
            normalMinCosine = normalCosine,
            normalMinMargin = normalMargin
        )
        assertFalse("20x16 px sky speck must skip fine-grained classification", tinySpeck.shouldRunFineGrained)

        // Asymmetric sliver (short edge 31 < 32) also skips
        val thinSliver = CaptureCvPolicy.resolveAircraftCropGate(
            cropWidthPx = 80,
            cropHeightPx = 31,
            normalMinCosine = normalCosine,
            normalMinMargin = normalMargin
        )
        assertFalse("80x31 px sliver (short edge < 32) must skip fine-grained classification", thinSliver.shouldRunFineGrained)

        // 2. 40x36 px distant jet -> run with stricter thresholds (>= 0.60 cosine, >= 0.12 margin)
        val distantJet = CaptureCvPolicy.resolveAircraftCropGate(
            cropWidthPx = 40,
            cropHeightPx = 36,
            normalMinCosine = normalCosine,
            normalMinMargin = normalMargin
        )
        assertTrue("40x36 px distant jet should run fine-grained with stricter gate", distantJet.shouldRunFineGrained)
        assertTrue("Distant jet effectiveMinCosine must be >= 0.60", distantJet.effectiveMinCosine >= 0.60f)
        assertTrue("Distant jet effectiveMinMargin must be >= 0.12", distantJet.effectiveMinMargin >= 0.12f)
        assertEquals(CaptureCvPolicy.AIRCRAFT_SMALL_CROP_MIN_COSINE, distantJet.effectiveMinCosine, 1e-6f)
        assertEquals(CaptureCvPolicy.AIRCRAFT_SMALL_CROP_MIN_MARGIN, distantJet.effectiveMinMargin, 1e-6f)

        // Small crop lower boundary (32x32) and upper boundary (43x60) both tighten thresholds
        val lowerSmall = CaptureCvPolicy.resolveAircraftCropGate(32, 32, normalCosine, normalMargin)
        assertTrue(lowerSmall.shouldRunFineGrained)
        assertEquals(0.60f, lowerSmall.effectiveMinCosine, 1e-6f)
        assertEquals(0.12f, lowerSmall.effectiveMinMargin, 1e-6f)

        val upperSmall = CaptureCvPolicy.resolveAircraftCropGate(43, 60, 0.72f, 0.18f)
        assertTrue(upperSmall.shouldRunFineGrained)
        assertEquals("Never weaken stricter caller cosine threshold", 0.72f, upperSmall.effectiveMinCosine, 1e-6f)
        assertEquals("Never weaken stricter caller margin threshold", 0.18f, upperSmall.effectiveMinMargin, 1e-6f)

        // 3. 96x64 px close/medium aircraft -> normal thresholds preserved
        val closeAircraft = CaptureCvPolicy.resolveAircraftCropGate(
            cropWidthPx = 96,
            cropHeightPx = 64,
            normalMinCosine = normalCosine,
            normalMinMargin = normalMargin
        )
        assertTrue("96x64 px aircraft must run fine-grained", closeAircraft.shouldRunFineGrained)
        assertEquals(0.38f, closeAircraft.effectiveMinCosine, 1e-6f)
        assertEquals(0.05f, closeAircraft.effectiveMinMargin, 1e-6f)

        // Exact full-detail threshold boundary (44x44) uses normal thresholds
        val fullDetailBoundary = CaptureCvPolicy.resolveAircraftCropGate(44, 44, normalCosine, normalMargin)
        assertTrue(fullDetailBoundary.shouldRunFineGrained)
        assertEquals(normalCosine, fullDetailBoundary.effectiveMinCosine, 1e-6f)
        assertEquals(normalMargin, fullDetailBoundary.effectiveMinMargin, 1e-6f)
    }
}
