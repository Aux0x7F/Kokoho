package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.tan

/**
 * Live Capture viewfinder HUD overlay drawing:
 * 1. Real-time bounding boxes + class/distance/plate rangefinder pills from `ImageAnalysis` CV.
 * 2. Live sky-projected ADS-B aircraft callout reticles calibrated to zoom-adjusted HFOV/VFOV.
 */
class CaptureHudOverlayView(context: Context) : View(context) {

    data class LiveBox(
        val x1Norm: Float,
        val y1Norm: Float,
        val x2Norm: Float,
        val y2Norm: Float,
        val kind: String, // VEHICLE, PERSON, AIRCRAFT, PLATE, FACE
        val label: String,
        val distanceM: Double? = null
    )

    data class SkyAircraftCallout(
        val xNorm: Float,
        val yNorm: Float,
        val label: String,
        val sublabel: String
    )

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11.5f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE2E8F0.toInt()
        textSize = dp(10.0f)
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        color = 0xFF38BDF8.toInt()
    }

    @Volatile
    private var liveBoxes: List<LiveBox> = emptyList()

    @Volatile
    private var skyCallouts: List<SkyAircraftCallout> = emptyList()

    fun updateLiveBoxes(boxes: List<LiveBox>) {
        liveBoxes = boxes
        postInvalidateOnAnimation()
    }

    fun updateSkyCallouts(callouts: List<SkyAircraftCallout>) {
        skyCallouts = callouts
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return

        for (b in liveBoxes) {
            val col = when (b.kind.uppercase(Locale.US)) {
                "PLATE" -> 0xFFFACC15.toInt()
                "PERSON", "FACE" -> 0xFFF97316.toInt()
                "AIRCRAFT" -> 0xFF38BDF8.toInt()
                else -> 0xFF34D399.toInt()
            }
            boxPaint.color = col
            val rect = RectF(
                (b.x1Norm * w).coerceIn(2f, w - 2f),
                (b.y1Norm * h).coerceIn(2f, h - 2f),
                (b.x2Norm * w).coerceIn(4f, w - 2f),
                (b.y2Norm * h).coerceIn(4f, h - 2f)
            )
            canvas.drawRoundRect(rect, dp(6f), dp(6f), boxPaint)

            val distTxt = b.distanceM?.takeIf { it.isFinite() && it > 0.5 }?.let { d ->
                val ft = (d * 3.28084).toInt()
                if (ft >= 2640) String.format(Locale.US, " · %.1f mi", d / 1609.344)
                else String.format(Locale.US, " · %.0fm (%dft)", d, ft)
            }.orEmpty()
            val fullLabel = (b.label + distTxt).trim()
            if (fullLabel.isNotEmpty()) {
                val tw = textPaint.measureText(fullLabel)
                val padX = dp(6f)
                val pillH = dp(19f)
                val topY = (rect.top - pillH - dp(3f)).coerceAtLeast(dp(4f))
                val pillRect = RectF(
                    rect.left.coerceAtMost(w - tw - padX * 2f - dp(4f)).coerceAtLeast(dp(4f)),
                    topY,
                    (rect.left + tw + padX * 2f).coerceAtMost(w - dp(4f)),
                    topY + pillH
                )
                pillBgPaint.color = 0xCC0F172A.toInt()
                canvas.drawRoundRect(pillRect, dp(5f), dp(5f), pillBgPaint)
                canvas.drawText(fullLabel, pillRect.left + padX, pillRect.bottom - dp(5f), textPaint)
            }
        }

        for (ac in skyCallouts) {
            val cx = (ac.xNorm * w).coerceIn(dp(24f), w - dp(24f))
            val cy = (ac.yNorm * h).coerceIn(dp(24f), h - dp(24f))
            val r = dp(16f)
            canvas.drawCircle(cx, cy, r, reticlePaint)
            canvas.drawLine(cx - r - dp(6f), cy, cx - r + dp(4f), cy, reticlePaint)
            canvas.drawLine(cx + r - dp(4f), cy, cx + r + dp(6f), cy, reticlePaint)
            canvas.drawLine(cx, cy - r - dp(6f), cx, cy - r + dp(4f), reticlePaint)
            canvas.drawLine(cx, cy + r - dp(4f), cx, cy + r + dp(6f), reticlePaint)

            val tw = maxOf(textPaint.measureText(ac.label), subTextPaint.measureText(ac.sublabel))
            val pad = dp(6f)
            val boxW = tw + pad * 2f
            val boxH = dp(32f)
            val left = (cx + r + dp(6f)).let { if (it + boxW > w - dp(6f)) cx - r - dp(6f) - boxW else it }
                .coerceIn(dp(6f), (w - boxW - dp(6f)).coerceAtLeast(dp(6f)))
            val top = (cy - boxH * 0.5f).coerceIn(dp(6f), (h - boxH - dp(6f)).coerceAtLeast(dp(6f)))
            pillBgPaint.color = 0xCC0C4A6E.toInt()
            canvas.drawRoundRect(RectF(left, top, left + boxW, top + boxH), dp(6f), dp(6f), pillBgPaint)
            canvas.drawText(ac.label, left + pad, top + dp(13f), textPaint)
            canvas.drawText(ac.sublabel, left + pad, top + dp(26f), subTextPaint)
        }
    }

    companion object {
        /**
         * Projects active ADS-B / airborne LOS candidates into normalized screen `[0..1, 0..1]`
         * coordinates using exact zoom-adjusted horizontal and vertical FOV.
         */
        fun projectAircraftCallouts(
            observerLat: Double,
            observerLon: Double,
            cameraAzimuthDeg: Float,
            cameraPitchDeg: Float,
            effectiveHfovDeg: Float,
            aspectRatioHOverW: Float,
            candidates: List<CaptureLosMatcher.LosCandidate>
        ): List<SkyAircraftCallout> {
            val hfov = effectiveHfovDeg.toDouble().coerceIn(5.0, 120.0)
            val halfTanX = tan(Math.toRadians(hfov * 0.5))
            val halfTanY = halfTanX * aspectRatioHOverW.toDouble().coerceIn(0.6, 2.2)
            val out = ArrayList<SkyAircraftCallout>()
            for (c in candidates) {
                if (!c.isAirborne && !c.isDrone) continue
                var dAz = (c.bearingDeg - cameraAzimuthDeg.toDouble()) % 360.0
                if (dAz > 180.0) dAz -= 360.0
                if (dAz < -180.0) dAz += 360.0
                if (kotlin.math.abs(dAz) > hfov * 0.58) continue

                val altM = ((c.altitudeFtAgl ?: if (c.isDrone) 260.0 else 1500.0).coerceAtLeast(30.0)) * 0.3048
                val targetElev = Math.toDegrees(atan2(altM, c.distanceM.coerceAtLeast(15.0)))
                val dEl = targetElev - cameraPitchDeg.toDouble()
                val xNorm = (0.5 + tan(Math.toRadians(dAz)) / (2.0 * halfTanX)).toFloat()
                val yNorm = (0.5 - tan(Math.toRadians(dEl)) / (2.0 * halfTanY)).toFloat()
                if (xNorm !in -0.05f..1.05f || yNorm !in -0.05f..1.05f) continue

                val distMi = c.distanceM / 1609.344
                val distStr = if (distMi >= 0.4) String.format(Locale.US, "%.1f mi", distMi)
                else "${(c.distanceM * 3.28084).toInt()} ft"
                val idLbl = c.aircraftTail.ifBlank { c.aircraftCallsign }.ifBlank { c.label }
                val sub = listOf(c.agency?.shortName.orEmpty(), distStr, c.aircraftOwner.take(18))
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                out += SkyAircraftCallout(
                    xNorm = xNorm.coerceIn(0.05f, 0.95f),
                    yNorm = yNorm.coerceIn(0.08f, 0.90f),
                    label = idLbl,
                    sublabel = sub
                )
            }
            return out.take(6)
        }
    }
}
