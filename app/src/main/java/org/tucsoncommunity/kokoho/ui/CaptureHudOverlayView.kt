package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import org.tucsoncommunity.kokoho.posture.CaptureLosMatcher
import org.tucsoncommunity.kokoho.posture.KokohoLocale
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Live Capture viewfinder HUD overlay drawing:
 * 1. Real-time bounding boxes + class/distance/plate rangefinder pills mapped pixel-exact
 *    over `PreviewView.ScaleType.FILL_CENTER`.
 * 2. Centerpoint rangefinder crosshair reticle with center distance readout pill.
 * 3. Live sky-projected ADS-B aircraft callout reticles calibrated to zoom-adjusted HFOV/VFOV.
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
    private val ellipsizeTextPaint = TextPaint(textPaint)
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE2E8F0.toInt()
        textSize = dp(10.0f)
    }
    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        color = 0xFF38BDF8.toInt()
    }
    private val crosshairHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3.0f)
        strokeCap = Paint.Cap.ROUND
        color = 0x880F172A.toInt()
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        strokeCap = Paint.Cap.ROUND
        color = 0xDDFFFFFF.toInt()
    }
    private val crosshairDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEEF59E0B.toInt()
    }

    @Volatile
    private var liveBoxes: List<LiveBox> = emptyList()

    @Volatile
    private var liveFrameWidth: Int = 0

    @Volatile
    private var liveFrameHeight: Int = 0

    @Volatile
    private var explicitCenterDistanceM: Double? = null

    @Volatile
    private var skyCallouts: List<SkyAircraftCallout> = emptyList()

    @Volatile
    var lastRenderedCenterLabel: String = ""
        private set

    @Volatile
    var lastRenderedBoxLabels: List<String> = emptyList()
        private set

    @Volatile
    var lastRenderedBoxPillRects: List<RectF> = emptyList()
        private set

    fun updateLiveBoxes(
        boxes: List<LiveBox>,
        frameWidth: Int = 0,
        frameHeight: Int = 0,
        centerDistanceM: Double? = null
    ) {
        liveBoxes = boxes
        liveFrameWidth = frameWidth
        liveFrameHeight = frameHeight
        explicitCenterDistanceM = centerDistanceM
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

        val useMetric = KokohoLocale.useMetricUnits(context)
        val boxesSnapshot = liveBoxes
        val imgW = liveFrameWidth
        val imgH = liveFrameHeight
        val renderedLabels = ArrayList<String>(boxesSnapshot.size)
        val renderedPillRects = ArrayList<RectF>(boxesSnapshot.size)

        for (b in boxesSnapshot) {
            boxPaint.color = accentColorForKind(b.kind)
            val mapped = mapNormalizedBoxFillCenter(
                b.x1Norm,
                b.y1Norm,
                b.x2Norm,
                b.y2Norm,
                imgW,
                imgH,
                w,
                h
            )
            // Skip boxes completely cropped outside the FILL_CENTER viewport
            if (mapped.right < 0f || mapped.left > w || mapped.bottom < 0f || mapped.top > h) {
                continue
            }
            val rect = RectF(
                mapped.left.coerceIn(2f, w - 2f),
                mapped.top.coerceIn(2f, h - 2f),
                mapped.right.coerceIn(4f, w - 2f),
                mapped.bottom.coerceIn(4f, h - 2f)
            )
            if (rect.width() < 4f || rect.height() < 4f) continue
            canvas.drawRoundRect(rect, dp(6f), dp(6f), boxPaint)

            val distTxt = b.distanceM?.takeIf { it.isFinite() && it > 0.25 }?.let { d ->
                " · ${formatHudDistance(d, useMetric)}"
            }.orEmpty()
            val fullLabel = (b.label + distTxt).trim()
            if (fullLabel.isNotEmpty()) {
                val padX = dp(6f)
                val marginX = dp(4f)
                val maxTextW = (w - padX * 2f - marginX * 2f).coerceAtLeast(dp(24f))
                val drawLabel = if (textPaint.measureText(fullLabel) > maxTextW) {
                    TextUtils.ellipsize(fullLabel, ellipsizeTextPaint, maxTextW, TextUtils.TruncateAt.END).toString()
                } else {
                    fullLabel
                }
                renderedLabels += drawLabel
                val tw = textPaint.measureText(drawLabel).coerceAtMost(maxTextW)
                val pillW = (tw + padX * 2f).coerceAtMost(w - marginX * 2f)
                val pillH = dp(19f)
                val topY = (rect.top - pillH - dp(3f)).coerceAtLeast(dp(4f))
                val pillLeft = rect.left.coerceIn(marginX, (w - pillW - marginX).coerceAtLeast(marginX))
                val pillRect = RectF(
                    pillLeft,
                    topY,
                    (pillLeft + pillW).coerceAtMost(w - marginX),
                    topY + pillH
                )
                renderedPillRects += pillRect
                pillBgPaint.color = 0xCC0F172A.toInt()
                canvas.drawRoundRect(pillRect, dp(5f), dp(5f), pillBgPaint)
                canvas.drawText(drawLabel, pillRect.left + padX, pillRect.bottom - dp(5f), textPaint)
            }
        }
        lastRenderedBoxLabels = renderedLabels
        lastRenderedBoxPillRects = renderedPillRects

        // Subtle crisp centerpoint rangefinder crosshair reticle at viewport center
        val cx = w * 0.5f
        val cy = h * 0.5f
        val gap = dp(6f)
        val arm = dp(11f)
        // Shadow halo underneath for contrast on both bright sky and dark asphalt
        canvas.drawLine(cx - gap - arm, cy, cx - gap, cy, crosshairHaloPaint)
        canvas.drawLine(cx + gap, cy, cx + gap + arm, cy, crosshairHaloPaint)
        canvas.drawLine(cx, cy - gap - arm, cx, cy - gap, crosshairHaloPaint)
        canvas.drawLine(cx, cy + gap, cx, cy + gap + arm, crosshairHaloPaint)
        // Foreground crisp ticks + tiny amber center dot
        canvas.drawLine(cx - gap - arm, cy, cx - gap, cy, crosshairPaint)
        canvas.drawLine(cx + gap, cy, cx + gap + arm, cy, crosshairPaint)
        canvas.drawLine(cx, cy - gap - arm, cx, cy - gap, crosshairPaint)
        canvas.drawLine(cx, cy + gap, cx, cy + gap + arm, crosshairPaint)
        canvas.drawCircle(cx, cy, dp(1.8f), crosshairDotPaint)

        val resolvedCenterM = resolveCenterDistanceM(
            explicitCenterDistanceM = explicitCenterDistanceM,
            boxes = boxesSnapshot,
            frameW = imgW,
            frameH = imgH,
            viewW = w,
            viewH = h
        )
        if (resolvedCenterM != null) {
            val centerLbl = formatHudDistance(resolvedCenterM, useMetric)
            lastRenderedCenterLabel = centerLbl
            val tw = textPaint.measureText(centerLbl)
            val padX = dp(7f)
            val pillH = dp(19f)
            val topY = (cy + gap + arm + dp(6f)).coerceAtMost(h - pillH - dp(8f))
            val leftX = (cx - (tw * 0.5f + padX)).coerceIn(dp(4f), (w - tw - padX * 2f - dp(4f)).coerceAtLeast(dp(4f)))
            val pillRect = RectF(leftX, topY, leftX + tw + padX * 2f, topY + pillH)
            pillBgPaint.color = 0xCC0F172A.toInt()
            canvas.drawRoundRect(pillRect, dp(999f), dp(999f), pillBgPaint)
            canvas.drawText(centerLbl, pillRect.left + padX, pillRect.bottom - dp(5f), textPaint)
        } else {
            lastRenderedCenterLabel = ""
        }

        for (ac in skyCallouts) {
            val acX = (ac.xNorm * w).coerceIn(dp(24f), w - dp(24f))
            val acY = (ac.yNorm * h).coerceIn(dp(24f), h - dp(24f))
            val r = dp(16f)
            canvas.drawCircle(acX, acY, r, reticlePaint)
            canvas.drawLine(acX - r - dp(6f), acY, acX - r + dp(4f), acY, reticlePaint)
            canvas.drawLine(acX + r - dp(4f), acY, acX + r + dp(6f), acY, reticlePaint)
            canvas.drawLine(acX, acY - r - dp(6f), acX, acY - r + dp(4f), reticlePaint)
            canvas.drawLine(acX, acY + r - dp(4f), acX, acY + r + dp(6f), reticlePaint)

            val tw = maxOf(textPaint.measureText(ac.label), subTextPaint.measureText(ac.sublabel))
            val pad = dp(6f)
            val boxW = tw + pad * 2f
            val boxH = dp(32f)
            val left = (acX + r + dp(6f)).let { if (it + boxW > w - dp(6f)) acX - r - dp(6f) - boxW else it }
                .coerceIn(dp(6f), (w - boxW - dp(6f)).coerceAtLeast(dp(6f)))
            val top = (acY - boxH * 0.5f).coerceIn(dp(6f), (h - boxH - dp(6f)).coerceAtLeast(dp(6f)))
            pillBgPaint.color = 0xCC0C4A6E.toInt()
            canvas.drawRoundRect(RectF(left, top, left + boxW, top + boxH), dp(6f), dp(6f), pillBgPaint)
            canvas.drawText(ac.label, left + pad, top + dp(13f), textPaint)
            canvas.drawText(ac.sublabel, left + pad, top + dp(26f), subTextPaint)
        }
    }

    companion object {
        fun accentColorForKind(kind: String): Int = when (kind.trim().uppercase(Locale.US)) {
            "PLATE" -> 0xFFFACC15.toInt()
            "PERSON", "FACE" -> 0xFFF97316.toInt()
            "TACTICAL_APC" -> 0xFFFB7185.toInt()
            "AIRCRAFT", "HELICOPTER", "DRONE" -> 0xFF38BDF8.toInt()
            else -> 0xFF34D399.toInt()
        }

        /**
         * Maps normalized `[0..1, 0..1]` image coordinates from an upright camera frame (`imgW x imgH`)
         * into pixel coordinates on a `PreviewView` using `ScaleType.FILL_CENTER`.
         */
        fun mapNormalizedBoxFillCenter(
            x1Norm: Float,
            y1Norm: Float,
            x2Norm: Float,
            y2Norm: Float,
            imgW: Int,
            imgH: Int,
            viewW: Float,
            viewH: Float
        ): RectF {
            if (imgW <= 0 || imgH <= 0 || viewW <= 0f || viewH <= 0f) {
                return RectF(x1Norm * viewW, y1Norm * viewH, x2Norm * viewW, y2Norm * viewH)
            }
            val scale = max(viewW / imgW.toFloat(), viewH / imgH.toFloat())
            val scaledW = imgW.toFloat() * scale
            val scaledH = imgH.toFloat() * scale
            val offsetX = (viewW - scaledW) * 0.5f
            val offsetY = (viewH - scaledH) * 0.5f
            return RectF(
                offsetX + x1Norm * scaledW,
                offsetY + y1Norm * scaledH,
                offsetX + x2Norm * scaledW,
                offsetY + y2Norm * scaledH
            )
        }

        /**
         * Formats rangefinder / HUD distances strictly in the user's selected unit system:
         * - Imperial (`useMetric = false`): `3 ft`, `42 ft`, `0.6 mi` (never dual-unit `2m (5ft)`).
         * - Metric (`useMetric = true`): `1 m`, `13 m`, `1.0 km`.
         */
        fun formatHudDistance(distanceM: Double, useMetric: Boolean): String {
            val safeM = distanceM.coerceAtLeast(0.0)
            return if (useMetric) {
                if (safeM >= 1000.0) {
                    String.format(Locale.US, "%.1f km", safeM / 1000.0)
                } else {
                    "${safeM.roundToInt().coerceAtLeast(1)} m"
                }
            } else {
                val ft = safeM * 3.28084
                if (ft >= 1320.0) {
                    String.format(Locale.US, "%.1f mi", safeM / 1609.344)
                } else {
                    "${ft.roundToInt().coerceAtLeast(1)} ft"
                }
            }
        }

        /**
         * Resolves centerpoint reticle distance: prefers explicit dense-depth center distance when
         * present, otherwise picks the tightest detected target box overlapping the center reticle.
         */
        fun resolveCenterDistanceM(
            explicitCenterDistanceM: Double?,
            boxes: List<LiveBox>,
            frameW: Int,
            frameH: Int,
            viewW: Float,
            viewH: Float
        ): Double? {
            explicitCenterDistanceM?.takeIf { it.isFinite() && it > 0.25 }?.let { return it }
            val cx = viewW * 0.5f
            val cy = viewH * 0.5f
            var bestArea = Float.POSITIVE_INFINITY
            var bestDist: Double? = null
            for (b in boxes) {
                val d = b.distanceM?.takeIf { it.isFinite() && it > 0.25 } ?: continue
                val rect = mapNormalizedBoxFillCenter(
                    b.x1Norm,
                    b.y1Norm,
                    b.x2Norm,
                    b.y2Norm,
                    frameW,
                    frameH,
                    viewW,
                    viewH
                )
                if (cx in rect.left..rect.right && cy in rect.top..rect.bottom) {
                    val area = rect.width().coerceAtLeast(1f) * rect.height().coerceAtLeast(1f)
                    if (area < bestArea) {
                        bestArea = area
                        bestDist = d
                    }
                }
            }
            return bestDist
        }

        /**
         * Projects active ADS-B / airborne LOS candidates into normalized screen `[0..1, 0..1]`
         * coordinates using exact zoom-adjusted visible horizontal and vertical FOV.
         */
        fun projectAircraftCallouts(
            observerLat: Double,
            observerLon: Double,
            cameraAzimuthDeg: Float,
            cameraPitchDeg: Float,
            effectiveHfovDeg: Float,
            aspectRatioHOverW: Float,
            candidates: List<CaptureLosMatcher.LosCandidate>,
            useMetric: Boolean = false
        ): List<SkyAircraftCallout> {
            val hfov = effectiveHfovDeg.toDouble().coerceIn(5.0, 120.0)
            val halfTanX = tan(Math.toRadians(hfov * 0.5))
            val halfTanY = halfTanX * aspectRatioHOverW.toDouble().coerceIn(0.35, 2.4)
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

                val distStr = formatHudDistance(c.distanceM, useMetric)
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
