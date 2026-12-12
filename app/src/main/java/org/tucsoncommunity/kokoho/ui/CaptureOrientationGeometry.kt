package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.view.Surface
import android.view.WindowManager
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Pure, unit-testable multi-orientation camera sensor, FOV, and coordinate-remapping math
 * shared across portrait (`ROTATION_0`, `ROTATION_180`) and landscape (`ROTATION_90`, `ROTATION_270`).
 */
object CaptureOrientationGeometry {

    /**
     * Maps Android [Surface] display rotation constants to the `(axisX, axisY)` pair for
     * [SensorManager.remapCoordinateSystem] so the rear camera optical axis (`-Z_dev`)
     * aligns with remapped `+Y` and compass heading (`0..360 deg`) + elevation pitch remain
     * accurate in portrait, landscape-left, upside-down portrait, and landscape-right.
     */
    fun remapAxesForDisplayRotation(displayRotation: Int): Pair<Int, Int> = when (displayRotation) {
        Surface.ROTATION_0 -> SensorManager.AXIS_X to SensorManager.AXIS_Z
        Surface.ROTATION_90 -> SensorManager.AXIS_Z to SensorManager.AXIS_MINUS_X
        Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Z
        Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Z to SensorManager.AXIS_X
        else -> SensorManager.AXIS_X to SensorManager.AXIS_Z
    }

    /**
     * Resolves the current display rotation (`Surface.ROTATION_0/90/180/270`) safely across
     * API 30+ (`context.display`) and API < 30 (`WindowManager.defaultDisplay`).
     */
    fun resolveDisplayRotation(context: Context): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
        }
    }.getOrNull() ?: Surface.ROTATION_0

    /**
     * Computes `(magneticAzimuthDeg [0..360), elevationPitchDeg [-89..+89])` from a 3x3
     * world-from-device [rotationMatrix] and [displayRotation] using [remapAxesForDisplayRotation].
     */
    fun computeCameraAzimuthAndPitchDeg(
        rotationMatrix: FloatArray,
        displayRotation: Int,
        remappedScratch: FloatArray = FloatArray(9),
        anglesScratch: FloatArray = FloatArray(3)
    ): Pair<Float, Float> {
        val (axisX, axisY) = remapAxesForDisplayRotation(displayRotation)
        SensorManager.remapCoordinateSystem(rotationMatrix, axisX, axisY, remappedScratch)
        SensorManager.getOrientation(remappedScratch, anglesScratch)
        val magAz = CaptureLosMatcher.normalizeDeg(Math.toDegrees(anglesScratch[0].toDouble()).toFloat())
        val pitch = (-Math.toDegrees(anglesScratch[1].toDouble())).toFloat().coerceIn(-89f, 89f)
        return magAz to pitch
    }

    /** Rotates a camera preview bitmap upright by 0/90/180/270 degrees before CV analysis. */
    fun rotateBitmapUpright(src: Bitmap, rotationDegrees: Int): Bitmap {
        val norm = ((rotationDegrees % 360) + 360) % 360
        if (norm == 0) return src
        val m = Matrix().apply { postRotate(norm.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /**
     * Uniformly center-crops [src] to match the aspect ratio of `targetW x targetH` and scales
     * uniformly to `(targetW, targetH)` with zero aspect-ratio stretching.
     */
    fun centerCropToFill(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val tw = targetW.coerceAtLeast(1)
        val th = targetH.coerceAtLeast(1)
        val sw = src.width
        val sh = src.height
        if (sw <= 0 || sh <= 0) return src
        val srcAspect = sw.toDouble() / sh.toDouble()
        val dstAspect = tw.toDouble() / th.toDouble()
        val cropW: Int
        val cropH: Int
        val cropX: Int
        val cropY: Int
        if (srcAspect > dstAspect) {
            cropH = sh
            cropW = (sh * dstAspect).toInt().coerceIn(1, sw)
            cropX = ((sw - cropW) / 2).coerceAtLeast(0)
            cropY = 0
        } else {
            cropW = sw
            cropH = (sw / dstAspect).toInt().coerceIn(1, sh)
            cropX = 0
            cropY = ((sh - cropH) / 2).coerceAtLeast(0)
        }
        val cropped = if (cropX == 0 && cropY == 0 && cropW == sw && cropH == sh) {
            src
        } else {
            Bitmap.createBitmap(src, cropX, cropY, cropW, cropH)
        }
        if (cropped.width == tw && cropped.height == th) return cropped
        val scaled = Bitmap.createScaledBitmap(cropped, tw, th, true)
        if (cropped !== src && cropped !== scaled && !cropped.isRecycled) {
            cropped.recycle()
        }
        return scaled
    }

    fun computeEffectiveHfovDeg(baseHfovDeg: Float, zoomRatio: Float): Float {
        val halfTan = tan(Math.toRadians(baseHfovDeg.toDouble().coerceIn(15.0, 120.0) * 0.5))
        val eff = Math.toDegrees(2.0 * atan(halfTan / zoomRatio.toDouble().coerceAtLeast(0.5)))
        return eff.toFloat().coerceIn(4.0f, 125.0f)
    }

    /**
     * Computes sensor horizontal FOV along the short axis in portrait mode (`min(w, h)`)
     * and the long axis in landscape mode (`max(w, h)`).
     */
    fun computeSensorHfovDeg(
        sensorWidthMm: Float,
        sensorHeightMm: Float,
        focalLengthMm: Float,
        isPortrait: Boolean = true
    ): Float {
        if (sensorWidthMm <= 0.1f || sensorHeightMm <= 0.1f || focalLengthMm <= 0.5f) {
            return if (isPortrait) 50f else 62f
        }
        val axisMm = if (isPortrait) {
            min(sensorWidthMm, sensorHeightMm)
        } else {
            max(sensorWidthMm, sensorHeightMm)
        }
        val hfovRad = 2.0 * atan((axisMm / (2.0 * focalLengthMm)).toDouble())
        return Math.toDegrees(hfovRad).toFloat().coerceIn(25f, 115f)
    }

    /**
     * Adjusts effective visible HFOV when `PreviewView.ScaleType.FILL_CENTER` crops horizontal edges
     * (e.g., 3:4 upright sensor displayed in a tall 9:20 portrait viewport crops horizontally by `viewAspect / imgAspect`,
     * while a 4:3 sensor displayed in a wider 16:9 landscape viewport preserves full horizontal FOV and crops vertically).
     */
    fun computeFillCenterVisibleHfovDeg(
        sensorHfovDeg: Float,
        imgW: Int,
        imgH: Int,
        viewW: Int,
        viewH: Int
    ): Float {
        if (imgW <= 0 || imgH <= 0 || viewW <= 0 || viewH <= 0) return sensorHfovDeg
        val imgAspect = imgW.toDouble() / imgH.toDouble()
        val viewAspect = viewW.toDouble() / viewH.toDouble()
        if (viewAspect >= imgAspect) return sensorHfovDeg
        val visibleFrac = (viewAspect / imgAspect).coerceIn(0.25, 1.0)
        val halfTan = tan(Math.toRadians(sensorHfovDeg.toDouble().coerceIn(4.0, 125.0) * 0.5)) * visibleFrac
        return Math.toDegrees(2.0 * atan(halfTan)).toFloat().coerceIn(4.0f, 125.0f)
    }

    fun resolveRearCameraBaseHfovDeg(context: Context, isPortrait: Boolean = true): Float = runCatching {
        val fallback = if (isPortrait) 50f else 62f
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@runCatching fallback
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
            val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: continue
            val focal = focals.firstOrNull()?.takeIf { it > 0.5f } ?: continue
            return@runCatching computeSensorHfovDeg(sensor.width, sensor.height, focal, isPortrait)
        }
        fallback
    }.getOrDefault(if (isPortrait) 50f else 62f)
}
