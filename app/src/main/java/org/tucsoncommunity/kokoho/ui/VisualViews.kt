package org.tucsoncommunity.kokoho.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Shared bits of the visual-style views. */
private val View.dp get() = resources.displayMetrics.density
private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

/** Four signal bars, filled up to the level of [dbm], for list rows. */
class SignalBarsView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var level = 0f
    private var color = ChipStyle.accent(context).first
    private val ink = ChipStyle.onSurface(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun set(dbm: Int?, color: Int? = null) {
        level = VisualMode.dbmLevel(dbm)
        this.color = color ?: VisualMode.levelColor(level)
        contentDescription = dbm?.let { "$it dBm" } ?: "no signal"
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(resolveSize((26 * dp).toInt(), w), resolveSize((20 * dp).toInt(), h))

    override fun onDraw(canvas: Canvas) {
        val n = 4
        val gap = 2.5f * dp
        val bw = (width - gap * (n - 1)) / n
        val lit = if (level <= 0f) 0 else (level * n + 0.5f).toInt().coerceIn(1, n)
        for (i in 0 until n) {
            val h = height * (i + 1f) / n
            rect.set(i * (bw + gap), height - h, i * (bw + gap) + bw, height.toFloat())
            paint.color = if (i < lit) color else alpha(ink, 0x30)
            canvas.drawRoundRect(rect, 1.5f * dp, 1.5f * dp, paint)
        }
    }
}

/** A thin horizontal bar filled to [fraction], for confidence on list rows. */
class LevelBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var fraction = 0f
    private var color = ChipStyle.accent(context).first
    private val ink = ChipStyle.onSurface(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    /** The empty part's colour, for a bar on a background of its own (the live read card); default a faint ink. */
    var track: Int? = null

    fun set(fraction: Float, color: Int) { this.fraction = fraction.coerceIn(0f, 1f); this.color = color; invalidate() }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), resolveSize((4 * dp).toInt(), h))

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        paint.color = track ?: alpha(ink, 0x22); canvas.drawRoundRect(rect, r, r, paint)
        if (fraction > 0f) {
            rect.right = width * fraction
            paint.color = color; canvas.drawRoundRect(rect, r, r, paint)
        }
    }
}

/** A ring filled to [percent] with the number in the middle and a caption under it. */
class ConfidenceRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var percent = 0
    private var caption = ""
    private var color = ChipStyle.accent(context).first
    private var center = ""
    private val ink = ChipStyle.onSurface(context)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val oval = RectF()
    private var shown = 0f

    /** [centerText] replaces "NN%" in the middle (a countdown "42 s"). */
    fun set(percent: Int, color: Int, caption: String, centerText: String? = null) {
        this.percent = percent.coerceIn(0, 100); this.color = color; this.caption = caption
        center = centerText ?: "${this.percent}%"
        contentDescription = "$center $caption"
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val s = resolveSize((112 * dp).toInt(), w)
        setMeasuredDimension(s, resolveSize(s, h))
    }

    override fun onDraw(canvas: Canvas) {
        val stroke = min(width, height) * 0.09f
        ring.strokeWidth = stroke
        val r = min(width, height) / 2f - stroke
        val cx = width / 2f; val cy = height / 2f
        oval.set(cx - r, cy - r, cx + r, cy + r)
        ring.color = alpha(ink, 0x22)
        canvas.drawArc(oval, 0f, 360f, false, ring)
        shown += (percent - shown) * 0.2f
        if (abs(percent - shown) > 0.3f) postInvalidateOnAnimation() else shown = percent.toFloat()
        ring.color = color
        if (shown > 0f) canvas.drawArc(oval, -90f, 360f * shown / 100f, false, ring)
        text.color = color
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = r * 0.55f
        if (text.measureText(center) > r * 1.6f) text.textSize *= r * 1.6f / text.measureText(center)
        canvas.drawText(center, cx, cy + text.textSize * 0.2f, text)
        text.typeface = Typeface.DEFAULT
        text.color = alpha(ink, 0xAA)
        text.textSize = r * 0.24f
        if (text.measureText(caption) > r * 1.5f) text.textSize *= r * 1.5f / text.measureText(caption)
        canvas.drawText(caption, cx, cy + r * 0.48f, text)
    }
}

/**
 * The device's signal as a half-dial (−100 to −30 dBm) that warms from blue to red as it gets
 * stronger, with the reading in the middle and whether you're getting closer: a hot / cold finder.
 */
class SignalGaugeView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var dbm: Int? = null
    private var best: Int? = null
    private var trend = 0
    private val ink = ChipStyle.onSurface(context)
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val oval = RectF()
    private var shown = 0f

    /** [trend]: 1 getting closer, -1 moving away, 0 steady. */
    fun set(dbm: Int?, best: Int?, trend: Int) {
        this.dbm = dbm; this.best = best; this.trend = trend
        contentDescription = dbm?.let { "$it dBm, " + trendText() } ?: "not heard"
        invalidate()
    }

    private fun trendText() = when (trend) { 1 -> "getting closer"; -1 -> "moving away"; else -> "steady" }

    private fun heat(level: Float) = VisualMode.heat(level)

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, resolveSize((width * 0.62f).toInt().coerceIn((150 * dp).toInt(), (230 * dp).toInt()), h))
    }

    override fun onDraw(canvas: Canvas) {
        val stroke = 16 * dp
        val r = min(width / 2f - stroke, height - stroke - 30 * dp)
        val cx = width / 2f; val cy = stroke / 2 + r + 4 * dp
        oval.set(cx - r, cy - r, cx + r, cy + r)
        arc.strokeWidth = stroke
        // The track, in ticks of colour so the scale reads at a glance.
        val steps = 28
        for (i in 0 until steps) {
            arc.color = alpha(heat(i / (steps - 1f)), 0x40)
            canvas.drawArc(oval, 180f + i * 180f / steps + 1f, 180f / steps - 2f, false, arc)
        }
        val target = VisualMode.dbmLevel(dbm)
        shown += (target - shown) * 0.2f
        if (abs(target - shown) > 0.003f) postInvalidateOnAnimation() else shown = target
        val lit = (shown * steps).toInt()
        for (i in 0 until lit) {
            arc.color = heat(i / (steps - 1f))
            canvas.drawArc(oval, 180f + i * 180f / steps + 1f, 180f / steps - 2f, false, arc)
        }
        // Best reading so far: a small notch.
        best?.let {
            val a = Math.toRadians(180.0 + 180.0 * VisualMode.dbmLevel(it))
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; strokeWidth = 2.5f * dp }
            canvas.drawLine(cx + ((r - stroke) * cos(a)).toFloat(), cy + ((r - stroke) * sin(a)).toFloat(),
                cx + ((r + stroke) * cos(a)).toFloat(), cy + ((r + stroke) * sin(a)).toFloat(), p)
        }
        val color = if (dbm == null) alpha(ink, 0x88) else heat(target)
        text.color = color
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = r * 0.42f
        canvas.drawText(dbm?.toString() ?: "--", cx, cy - r * 0.12f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 12 * dp
        text.color = alpha(ink, 0xAA)
        canvas.drawText("dBm", cx, cy + 8 * dp, text)
        if (dbm != null) {
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = 15 * dp
            text.color = when (trend) { 1 -> 0xFFD0503C.toInt(); -1 -> 0xFF3D7BD9.toInt(); else -> alpha(ink, 0xCC) }
            val label = when (trend) { 1 -> "▲ Getting closer"; -1 -> "▼ Moving away"; else -> "● Steady" }
            canvas.drawText(label, cx, cy + 28 * dp, text)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 10 * dp
        text.color = alpha(ink, 0x88)
        canvas.drawText("−100", cx - r, cy + 18 * dp, text)
        canvas.drawText("−30", cx + r, cy + 18 * dp, text)
    }
}

/** A line of recent values (NaN = gap), scaled to its own range, filled underneath. */
class SparklineView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var values = FloatArray(0)
    private var color = ChipStyle.accent(context).first
    private var minRange = 1f
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val area = Path()

    /** [minRange]: the smallest span the height covers, so a steady value stays a flat line. */
    fun set(values: FloatArray, color: Int, minRange: Float = 1f) {
        this.values = values; this.color = color; this.minRange = minRange; invalidate()
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), resolveSize((36 * dp).toInt(), h))

    override fun onDraw(canvas: Canvas) {
        line.strokeWidth = 1.8f * dp
        line.color = color
        val vals = values.filter { !it.isNaN() }
        val bottom = height - line.strokeWidth
        if (vals.size < 2) {
            line.alpha = 0x50
            canvas.drawLine(0f, bottom, width.toFloat(), bottom, line)
            return
        }
        var lo = vals.min(); var hi = vals.max()
        if (hi - lo < minRange) { val mid = (hi + lo) / 2; lo = mid - minRange / 2; hi = mid + minRange / 2 }
        val top = line.strokeWidth
        path.reset(); area.reset()
        var started = false; var lastX = 0f
        values.forEachIndexed { i, v ->
            if (v.isNaN()) return@forEachIndexed
            val x = width * i / (values.size - 1).coerceAtLeast(1).toFloat()
            val y = bottom - (bottom - top) * (v - lo) / (hi - lo)
            if (!started) { path.moveTo(x, y); area.moveTo(x, height.toFloat()); area.lineTo(x, y); started = true }
            else { path.lineTo(x, y); area.lineTo(x, y) }
            lastX = x
        }
        area.lineTo(lastX, height.toFloat()); area.close()
        fill.color = alpha(color, 0x30)
        canvas.drawPath(area, fill)
        line.alpha = 0xFF
        canvas.drawPath(path, line)
    }
}
