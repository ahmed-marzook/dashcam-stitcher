package com.dashcam.stitcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Path
import android.graphics.SweepGradient
import androidx.media3.common.OverlaySettings
import androidx.media3.effect.StaticOverlaySettings
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Speed data to draw onto an exported video. */
data class DrivingMarks(
    val speed: TripSpeed,
    val unit: SpeedUnit,
    val dial: Boolean = true,
    val graph: Boolean = true,
    val circle: Boolean = true,
    val tripStart: java.time.LocalDateTime? = null,
    val clock: Boolean = true,   // date and time (in the phone's time zone)
)

/**
 * Where each joined clip lands in the finished video: output time [outStartUs] shows
 * the trip at [tripStartMs]. Built from the real clip lengths, so marks stay in sync
 * even though dashcam minutes are never exactly 60 s.
 */
data class TimePiece(val outStartUs: Long, val tripStartMs: Long, val rate: Float = 1f) {
    /** Trip time shown at output time [outUs], for an output time within this piece. */
    fun tripMsAt(outUs: Long): Long = tripStartMs + ((outUs - outStartUs) / 1000.0 * rate).toLong()
}

/** Trip time (ms) shown at output time [outUs], from the pieces of a made video. */
fun List<TimePiece>.tripMsAt(outUs: Long): Long {
    val p = lastOrNull { it.outStartUs <= outUs } ?: firstOrNull() ?: return outUs / 1000
    return p.tripMsAt(outUs)
}


private const val G = 9.81
private const val GRAPH_WINDOW_MS = 60_000L
private const val CIRCLE_MAX_G = 0.4      // edge of the G circle
private const val HARSH_G = 0.3           // dashed red ring ≈ the harsh-braking threshold
private const val PIN_LINGER_MS = 2_000L

private val BRAKE = Color.rgb(0xFF, 0x5A, 0x4E)
private val ACCEL = Color.rgb(0xFF, 0xA9, 0x4D)
private val CORNER = Color.rgb(0xCE, 0x93, 0xD8)
private val LINE = Color.rgb(0xFF, 0xD5, 0x4F)
private val BLUE = Color.rgb(0x3D, 0x8B, 0xFF)
private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
private val DATE_TIME = DateTimeFormatter.ofPattern("EEE d MMM · HH:mm:ss")

/**
 * A slim, see-through HUD low along the bottom of the picture (over the dashcam's own
 * date/speed line): a speed dial (left), a rolling 60-second speed graph with pins at harsh
 * braking / hard acceleration (middle) and a G-force circle (right). Each part can be off.
 * Keeps clear of a picture-in-picture box in a bottom corner ([avoidCorner], [pipFraction]).
 */
@OptIn(UnstableApi::class)
class DrivingMarksOverlay(
    private val marks: DrivingMarks,
    private val pieces: List<TimePiece>,
    private val avoidCorner: PipCorner?,
    private val pipFraction: Float = 0.3f,
    /** Stacked combined video: the bottom is the second camera, so sit right down near the bottom edge. */
    private val nearBottom: Boolean = false,
) : BitmapOverlay() {

    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var lastKey: Long = Long.MIN_VALUE
    private var k = 1f
    private var stripH = 0
    private var settings: OverlaySettings = StaticOverlaySettings.Builder().build()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val regular = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }

    // Per-sample smoothed speed, forward and sideways acceleration (m/s²).
    private val samples = marks.speed.samples
    private val tArr = LongArray(samples.size) { samples[it].tMs }
    private val vArr: DoubleArray
    private val lonArr: DoubleArray
    private val latArr: DoubleArray
    private val dialMax: Int
    private val graphStep: Int
    private val graphMax: Int

    init {
        val n = samples.size
        fun avg(src: DoubleArray, i: Int): Double {
            var sum = 0.0; var c = 0
            var j = i
            while (j >= 0 && tArr[i] - tArr[j] <= 750) { sum += src[j]; c++; j-- }
            j = i + 1
            while (j < n && tArr[j] - tArr[i] <= 750) { sum += src[j]; c++; j++ }
            return sum / c
        }
        val raw = DoubleArray(n) { samples[it].mps }
        vArr = DoubleArray(n) { avg(raw, it) }
        val lon = DoubleArray(n)
        val lat = DoubleArray(n)
        for (i in 1 until n - 1) {
            val dt = (tArr[i + 1] - tArr[i - 1]) / 1000.0
            if (dt <= 0 || dt > 3) continue
            lon[i] = (vArr[i + 1] - vArr[i - 1]) / dt
            val c0 = samples[i - 1].course
            val c1 = samples[i + 1].course
            if (!c0.isNaN() && !c1.isNaN() && vArr[i] > 3.0) {
                var d = c1 - c0
                if (d > 180) d -= 360 else if (d < -180) d += 360
                lat[i] = (d * PI / 180 / dt * vArr[i]).coerceIn(-6.0, 6.0)
            }
        }
        lonArr = DoubleArray(n) { avg(lon, it) }
        latArr = DoubleArray(n) { avg(lat, it) }

        val unitPerMps = marks.unit.perMps
        val dialStep = if (marks.unit == SpeedUnit.MPH) 20 else 40
        val top = marks.speed.maxMps * unitPerMps
        dialMax = max(if (marks.unit == SpeedUnit.MPH) 100 else 160, ((top / dialStep).toInt() + 1) * dialStep)
        graphStep = if (marks.unit == SpeedUnit.MPH) 20 else 30
        graphMax = max(graphStep * 2, ((top / graphStep).toInt() + 1) * graphStep)
    }

    override fun configure(videoSize: Size) {
        super.configure(videoSize)
        bitmap?.recycle()
        // Designed for 1920 x 1080; never below 60 % so it stays readable in 480p copies.
        k = maxOf(0.6f, min(videoSize.width / 1920f, videoSize.height / 1080f))
        stripH = (178 * k).roundToInt().coerceAtMost(videoSize.height / 3)
        bitmap = Bitmap.createBitmap(videoSize.width, stripH, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap!!)
        // Sits low, near the bottom edge (over the dashcam's own date/speed line, which the HUD mostly
        // replaces), so it covers as little of the road as possible. Stacked videos sit lowest.
        val bottomGap = 0f  // right at the bottom: the dashcam's own text there matters less than the HUD
        settings = StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(0f, -1f)
            .setBackgroundFrameAnchor(0f, -1f + 2f * bottomGap / videoSize.height)
            .build()
        lastKey = Long.MIN_VALUE
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

    private fun tripMs(presentationTimeUs: Long): Long {
        return pieces.tripMsAt(presentationTimeUs)
    }

    /** Index i with tArr[i] <= t < tArr[i+1], or -1. */
    private fun indexAt(t: Long): Int {
        var lo = 0; var hi = tArr.size - 1
        if (hi < 0 || t < tArr[0]) return -1
        if (t >= tArr[hi]) return hi
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (tArr[m] <= t) lo = m else hi = m }
        return lo
    }

    private fun interp(arr: DoubleArray, t: Long): Double? {
        val i = indexAt(t)
        if (i < 0) return null
        if (i == tArr.size - 1) return if (t - tArr[i] <= 3000) arr[i] else null
        val span = tArr[i + 1] - tArr[i]
        if (span > 3000) return null
        return arr[i] + (arr[i + 1] - arr[i]) * ((t - tArr[i]).toDouble() / span)
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val bmp = bitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also { bitmap = it; canvas = Canvas(it) }
        val t = tripMs(presentationTimeUs)
        // Redraw 10 times a second: smooth enough, and the frame is only re-uploaded when it changes.
        val key = t / 100
        if (key == lastKey) return bmp
        lastKey = key
        val c = canvas!!
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        draw(c, bmp.width.toFloat(), bmp.height.toFloat(), t)
        return bmp
    }

    private fun draw(c: Canvas, w: Float, fullH: Float, t: Long) {
        val margin = 40 * k
        val gap = 24 * k
        // Usable width, keeping clear of a picture-in-picture box in a bottom corner.
        var left = margin
        var right = w - margin
        var bandL = 0f
        var bandR = w
        when (avoidCorner) {
            PipCorner.BOTTOM_RIGHT -> { right = w * (0.98f - pipFraction) - gap; bandR = w * (0.98f - pipFraction) }
            PipCorner.BOTTOM_LEFT -> { left = w * (0.02f + pipFraction) + gap; bandL = w * (0.02f + pipFraction) }
            else -> {}
        }
        // A soft dark band along the very bottom hides the dashcam's own date/speed text, which would
        // otherwise show through the see-through panels. Fades out upwards so there's no hard edge.
        val bandTop = fullH - 74 * k
        fill.shader = LinearGradient(0f, bandTop, 0f, fullH, Color.argb(0, 0, 0, 0), Color.argb(215, 0, 0, 0), Shader.TileMode.CLAMP)
        c.drawRect(bandL, bandTop, bandR, fullH, fill)
        fill.shader = null
        val h = fullH - 8 * k  // panels keep a small gap from the bottom edge
        val dialD = h
        val circleD = h * 0.92f
        val speed = interp(vArr, t)
        if (marks.dial) {
            drawDial(c, left + dialD / 2, h / 2, dialD / 2, speed)
            left += dialD + gap
        }
        if (marks.circle) {
            drawCircle(c, right - circleD / 2, h / 2, circleD / 2, t)
            right -= circleD + gap
        }
        val dateTime = marks.tripStart?.takeIf { marks.clock }?.plusNanos(t * 1_000_000)?.format(DATE_TIME)
        if (marks.graph && right - left > 200 * k) {
            // Don't let the graph sprawl across the whole road on wide frames.
            val maxW = 760 * k
            val gw = min(right - left, maxW)
            val gx = if (right - left > maxW) (left + right - gw) / 2 else left
            val gh = h * 0.86f
            drawGraph(c, RectF(gx, (h - gh) / 2, gx + gw, (h + gh) / 2), t, dateTime)
        } else if (dateTime != null && right - left > 160 * k) {
            // No graph: the date and time on their own small see-through pill.
            bold.textSize = 22 * k
            bold.textAlign = Paint.Align.CENTER
            bold.color = Color.WHITE
            val tw = bold.measureText(dateTime) + 32 * k
            val cx = (left + right) / 2
            fill.shader = null
            fill.color = Color.argb(95, 0, 0, 0)
            c.drawRoundRect(RectF(cx - tw / 2, h - 52 * k, cx + tw / 2, h - 10 * k), 12 * k, 12 * k, fill)
            c.drawText(dateTime, cx, h - 23 * k, bold)
        }
    }

    // ---- Speed dial ------------------------------------------------------------------------------

    private fun drawDial(c: Canvas, cx: Float, cy: Float, r: Float, mps: Double?) {
        fill.shader = null
        fill.color = Color.argb(95, 0, 0, 0)
        c.drawCircle(cx, cy, r, fill)
        val ar = r - 14 * k
        val oval = RectF(cx - ar, cy - ar, cx + ar, cy + ar)
        val startDeg = 135f
        val sweep = 270f
        stroke.shader = null
        stroke.strokeWidth = 9 * k
        stroke.color = Color.argb(70, 255, 255, 255)
        c.drawArc(oval, startDeg, sweep, false, stroke)
        val value = mps?.let { it * marks.unit.perMps } ?: 0.0
        val frac = (value / dialMax).coerceIn(0.0, 1.0).toFloat()
        if (frac > 0f) {
            stroke.color = BLUE
            c.drawArc(oval, startDeg, sweep * frac, false, stroke)
        }
        // Ticks and a few labels.
        val step = if (marks.unit == SpeedUnit.MPH) 20 else 40
        regular.textSize = 15 * k
        regular.textAlign = Paint.Align.CENTER
        regular.color = Color.argb(200, 255, 255, 255)
        stroke.strokeWidth = 2 * k
        stroke.color = Color.argb(170, 255, 255, 255)
        var v = 0
        while (v <= dialMax) {
            val a = Math.toRadians((startDeg + sweep * v / dialMax).toDouble())
            val r1 = ar - 9 * k; val r2 = ar - 17 * k
            c.drawLine(cx + (r1 * cos(a)).toFloat(), cy + (r1 * sin(a)).toFloat(),
                cx + (r2 * cos(a)).toFloat(), cy + (r2 * sin(a)).toFloat(), stroke)
            // Only the two ends are numbered, so the big speed reading stays clear.
            if (v == 0 || v + step > dialMax) {
                val rl = ar - 30 * k
                c.drawText("$v", cx + (rl * cos(a)).toFloat(), cy + (rl * sin(a)).toFloat() + 5 * k, regular)
            }
            v += step
        }
        bold.color = Color.WHITE
        bold.textAlign = Paint.Align.CENTER
        bold.textSize = 46 * k
        c.drawText(mps?.let { "${(it * marks.unit.perMps).roundToInt()}" } ?: "–", cx, cy + 14 * k, bold)
        regular.textSize = 17 * k
        regular.color = Color.argb(220, 255, 255, 255)
        c.drawText(marks.unit.label, cx, cy + r * 0.62f, regular)
    }

    // ---- Rolling speed graph ---------------------------------------------------------------------

    private fun drawGraph(c: Canvas, box: RectF, t: Long, dateTime: String?) {
        fill.shader = null
        fill.color = Color.argb(85, 0, 0, 0)
        val rr = 14 * k
        c.drawRoundRect(box, rr, rr, fill)
        val plot = RectF(box.left + 40 * k, box.top + (if (dateTime != null) 40 else 30) * k, box.right - 16 * k, box.bottom - 24 * k)
        val t0 = t - GRAPH_WINDOW_MS
        fun x(tt: Long) = plot.left + plot.width() * ((tt - t0).toFloat() / GRAPH_WINDOW_MS)
        fun y(mps: Double) = plot.bottom - plot.height() * ((mps * marks.unit.perMps) / graphMax).toFloat().coerceIn(0f, 1.05f)

        // Grid and speed labels.
        regular.textSize = 14 * k
        regular.textAlign = Paint.Align.RIGHT
        regular.color = Color.argb(190, 255, 255, 255)
        stroke.shader = null
        stroke.strokeWidth = 1.5f * k
        stroke.color = Color.argb(55, 255, 255, 255)
        stroke.pathEffect = DashPathEffect(floatArrayOf(6 * k, 6 * k), 0f)
        var g = 0
        while (g <= graphMax) {
            val gy = plot.bottom - plot.height() * g / graphMax
            if (g > 0) c.drawLine(plot.left, gy, plot.right, gy, stroke)
            c.drawText("$g", plot.left - 8 * k, gy + 5 * k, regular)
            g += graphStep
        }
        stroke.pathEffect = null
        // Clock times along the bottom.
        regular.textAlign = Paint.Align.CENTER
        listOf(t0 to 0f, t0 + GRAPH_WINDOW_MS / 2 to 0.5f).forEach { (tt, f) ->
            val label = marks.tripStart?.plusNanos(tt * 1_000_000)?.format(CLOCK) ?: "−${(t - tt) / 1000} s"
            c.drawText(label, plot.left + plot.width() * f, box.bottom - 6 * k, regular)
        }
        regular.textAlign = Paint.Align.RIGHT
        c.drawText("now", plot.right, box.bottom - 6 * k, regular)

        // The speed line: yellow, red while braking hard, orange while speeding up hard.
        val from = max(0, indexAt(t0))
        val to = indexAt(t)
        if (to >= 0 && samples.isNotEmpty()) {
            val area = Path()
            var started = false
            stroke.strokeWidth = 4 * k
            var px = 0f; var py = 0f
            for (i in from..to) {
                if (tArr[i] < t0) continue
                val xi = x(tArr[i]); val yi = y(vArr[i])
                if (!started) { area.moveTo(xi, plot.bottom); area.lineTo(xi, yi); started = true }
                else {
                    val gap = tArr[i] - tArr[i - 1] > 3000
                    if (!gap) {
                        stroke.color = when {
                            lonArr[i] <= -2.0 -> BRAKE
                            lonArr[i] >= 2.0 -> ACCEL
                            else -> LINE
                        }
                        c.drawLine(px, py, xi, yi, stroke)
                    }
                    area.lineTo(xi, yi)
                }
                px = xi; py = yi
            }
            val now = interp(vArr, t)
            if (started) {
                if (now != null) {
                    val nx = x(t); val ny = y(now)
                    c.drawLine(px, py, nx, ny, stroke)
                    area.lineTo(nx, ny); area.lineTo(nx, plot.bottom)
                    fill.color = Color.argb(45, 0xFF, 0xD5, 0x4F)
                    area.close()
                    c.drawPath(area, fill)
                    fill.color = Color.WHITE
                    c.drawCircle(nx, ny, 6 * k, fill)
                } else {
                    area.lineTo(px, plot.bottom); area.close()
                    fill.color = Color.argb(45, 0xFF, 0xD5, 0x4F)
                    c.drawPath(area, fill)
                }
            }
        }

        // Date and time, top left; event labels keep clear of it.
        var labelMinX = box.left + 12 * k
        if (dateTime != null) {
            bold.textSize = 17 * k
            bold.textAlign = Paint.Align.LEFT
            bold.color = Color.argb(235, 255, 255, 255)
            c.drawText(dateTime, box.left + 14 * k, box.top + 22 * k, bold)
            labelMinX = box.left + 14 * k + bold.measureText(dateTime) + 18 * k
        }

        // Pin at the latest harsh braking / hard acceleration still on screen.
        val e = marks.speed.events.lastOrNull { it.startMs <= t && it.endMs + PIN_LINGER_MS >= t0 && it.startMs >= t0 - 5_000 }
        if (e != null) {
            val ex = x(max(e.startMs, t0))
            val ey = interp(vArr, e.startMs)?.let { y(it) } ?: plot.top
            val colour = when (e.kind) {
                EventKind.HARSH_BRAKING -> BRAKE
                EventKind.HARD_ACCELERATION -> ACCEL
                EventKind.HARD_CORNERING -> CORNER
            }
            stroke.strokeWidth = 2 * k
            stroke.color = Color.argb(200, 255, 255, 255)
            c.drawLine(ex, box.top + 24 * k, ex, ey, stroke)
            fill.color = colour
            c.drawCircle(ex, ey, 7 * k, fill)
            fill.color = Color.WHITE
            c.drawCircle(ex, ey, 3 * k, fill)
            val fromV = (e.fromMps * marks.unit.perMps).roundToInt()
            val toV = (e.toMps * marks.unit.perMps).roundToInt()
            val detail = if (e.kind == EventKind.HARD_CORNERING) "  ${"%.2f".format(e.peakMps2 / 9.81)} g at $fromV ${marks.unit.label}"
            else "  $fromV → $toV ${marks.unit.label}"
            bold.textSize = 17 * k
            bold.textAlign = Paint.Align.LEFT
            bold.color = colour
            regular.textSize = 17 * k
            regular.textAlign = Paint.Align.LEFT
            regular.color = Color.WHITE
            val tw = bold.measureText(e.kind.label) + regular.measureText(detail)
            val lx = (ex + 8 * k).coerceAtMost(box.right - 12 * k - tw).coerceAtLeast(labelMinX)
            val ly = box.top + 22 * k
            c.drawText(e.kind.label, lx, ly, bold)
            c.drawText(detail, lx + bold.measureText(e.kind.label), ly, regular)
        }
    }

    // ---- G-force circle --------------------------------------------------------------------------

    private fun drawCircle(c: Canvas, cx: Float, cy: Float, r: Float, t: Long) {
        fill.shader = null
        fill.color = Color.argb(95, 0, 0, 0)
        c.drawCircle(cx, cy, r, fill)
        stroke.shader = null
        stroke.pathEffect = null
        stroke.strokeWidth = 1.5f * k
        stroke.color = Color.argb(70, 255, 255, 255)
        c.drawLine(cx - r, cy, cx + r, cy, stroke)
        c.drawLine(cx, cy - r, cx, cy + r, stroke)
        for (gRing in listOf(0.1, 0.2)) c.drawCircle(cx, cy, (r * gRing / CIRCLE_MAX_G).toFloat(), stroke)
        stroke.color = Color.argb(170, 0xFF, 0x5A, 0x4E)
        stroke.strokeWidth = 2 * k
        stroke.pathEffect = DashPathEffect(floatArrayOf(5 * k, 5 * k), 0f)
        c.drawCircle(cx, cy, (r * HARSH_G / CIRCLE_MAX_G).toFloat(), stroke)
        stroke.pathEffect = null

        regular.textSize = 12 * k
        regular.textAlign = Paint.Align.CENTER
        regular.color = Color.argb(170, 255, 255, 255)
        c.drawText("ACCEL", cx, cy - r + 15 * k, regular)
        c.drawText("BRAKE", cx, cy + r - 6 * k, regular)

        val lon = (interp(lonArr, t) ?: 0.0) / G
        val lat = (interp(latArr, t) ?: 0.0) / G
        val mag = hypot(lon, lat)
        val s = if (mag > CIRCLE_MAX_G) CIRCLE_MAX_G / mag else 1.0
        val dx = (lat * s / CIRCLE_MAX_G * (r - 8 * k)).toFloat()
        val dy = (-lon * s / CIRCLE_MAX_G * (r - 8 * k)).toFloat()
        val colour = when {
            mag >= HARSH_G -> BRAKE.takeIf { lon < 0 } ?: ACCEL
            mag >= 0.15 -> LINE
            else -> Color.rgb(0x7C, 0xE0, 0x9A)
        }
        stroke.color = colour
        stroke.strokeWidth = 6 * k
        if (abs(dx) + abs(dy) > 2 * k) c.drawLine(cx, cy, cx + dx, cy + dy, stroke)
        fill.color = Color.WHITE
        c.drawCircle(cx + dx, cy + dy, 8 * k, fill)
        fill.color = colour
        c.drawCircle(cx + dx, cy + dy, 5 * k, fill)
        bold.textSize = 14 * k
        bold.textAlign = Paint.Align.LEFT
        bold.color = Color.argb(220, 255, 255, 255)
        c.drawText(String.format("%.2f g", mag), cx + r * 0.38f, cy + r * 0.72f, bold)
    }

    override fun release() {
        super.release()
        bitmap?.recycle()
        bitmap = null
    }

    companion object {
        fun effect(marks: DrivingMarks, pieces: List<TimePiece>, avoidCorner: PipCorner?, pipFraction: Float = 0.3f, nearBottom: Boolean = false) =
            OverlayEffect(listOf(DrivingMarksOverlay(marks, pieces, avoidCorner, pipFraction, nearBottom)))
    }
}
