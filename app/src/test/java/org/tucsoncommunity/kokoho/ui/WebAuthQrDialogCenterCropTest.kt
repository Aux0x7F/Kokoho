package org.tucsoncommunity.kokoho.ui

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebAuthQrDialogCenterCropTest {

    @Test
    fun portraitCenterCropTransformPreservesCameraAspectAndFillsWithoutStretch() {
        val m = WebAuthQrDialog.computeCenterCropTransform(
            viewWidth = 900,
            viewHeight = 750,
            bufferWidth = 640,
            bufferHeight = 480,
            sensorOrientationDeg = 90,
            displayRotation = Surface.ROTATION_0
        )
        val vals = FloatArray(9)
        m.getValues(vals)
        val sx = vals[0]
        val sy = vals[4]
        // Natural portrait camera is 480x640 (aspect 0.75). On 900x750 box, width matches 1.0x
        // and height scales to 1.6x (900 / 1200 = 0.75) so center-crop fills with zero stretch.
        assertEquals(1.0f, sx, 0.001f)
        assertEquals(1.6f, sy, 0.001f)
        assertTrue(sx >= 1.0f && sy >= 1.0f)
    }

    @Test
    fun tallPortraitBoxCropsHorizontallyToFill() {
        val m = WebAuthQrDialog.computeCenterCropTransform(
            viewWidth = 400,
            viewHeight = 800,
            bufferWidth = 640,
            bufferHeight = 480,
            sensorOrientationDeg = 90,
            displayRotation = Surface.ROTATION_0
        )
        val vals = FloatArray(9)
        m.getValues(vals)
        val sx = vals[0]
        val sy = vals[4]
        // 480x640 scaled to height 800 -> width 600 => sx = 600/400 = 1.5, sy = 1.0
        assertEquals(1.5f, sx, 0.001f)
        assertEquals(1.0f, sy, 0.001f)
    }

    @Test
    fun landscapeDisplayRotatesAndFillsWithoutZeroScale() {
        val m = WebAuthQrDialog.computeCenterCropTransform(
            viewWidth = 1000,
            viewHeight = 600,
            bufferWidth = 640,
            bufferHeight = 480,
            sensorOrientationDeg = 90,
            displayRotation = Surface.ROTATION_90
        )
        val vals = FloatArray(9)
        m.getValues(vals)
        // Rotated -90 deg -> skew components hold the non-zero scale
        assertTrue(kotlin.math.abs(vals[1]) > 0.5f && kotlin.math.abs(vals[3]) > 0.5f)
    }
}
