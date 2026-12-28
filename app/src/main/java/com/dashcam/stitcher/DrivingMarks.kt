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
import kotlin.math.min
import kotlin.math.roundToInt

/** Speed data to draw onto an exported video. */
data class DrivingMarks(val speed: TripSpeed, val unit: SpeedUnit)

/**
 * Where each joined clip lands in the finished video: output time [outStartUs] shows
 * the trip at [tripStartMs]. Built from the real clip lengths, so marks stay in sync
 * even though dashcam minutes are never exactly 60 s.
 */
data class TimePiece(val outStartUs: Long, val tripStartMs: Long)

/** How long a banner stays up after the event ends. */
private const val BANNER_LINGER_MS = 2_000L

private val BRAKE_TEXT = Color.rgb(0xFF, 0x6B, 0x6B)
private val ACCEL_TEXT = Color.rgb(0xFF, 0xA9, 0x4D)

/**
 * Draws a small speed box in a top corner, and a slim banner at the bottom during
 * harsh braking / hard acceleration, just above the dashcam's own date/speed strip.
 * [avoidCorner] keeps clear of the picture-in-picture box.
 */
@OptIn(UnstableApi::class)
class DrivingMarksOverlay(
    private val marks: DrivingMarks,
    private val pieces: List<TimePiece>,
    private val avoidCorner: PipCorner?,
) : BitmapOverlay() {

    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var lastKey: String? = null
    private var k = 1f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val regular = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }

    override fun configure(videoSize: Size) {
        super.configure(videoSize)
        bitmap?.recycle()
        bitmap = Bitmap.createBitmap(videoSize.width, videoSize.height, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap!!)
        // Designed for 1920 x 1080; scale to whatever the frame really is.
        // Never smaller than 60 %, so the marks stay readable in 480p copies.
        k = maxOf(0.6f, min(videoSize.width / 1920f, videoSize.height / 1080f))
        lastKey = null
    }

    private fun tripMs(presentationTimeUs: Long): Long {
        val p = pieces.lastOrNull { it.outStartUs <= presentationTimeUs } ?: pieces.firstOrNull()
            ?: return presentationTimeUs / 1000
        return p.tripStartMs + (presentationTimeUs - p.outStartUs) / 1000
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val bmp = bitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also { bitmap = it; canvas = Canvas(it) }
        val t = tripMs(presentationTimeUs)
        val speed = marks.speed.speedAt(t)?.let { (it * marks.unit.perMps).roundToInt() }
        val event = marks.speed.events.firstOrNull { t >= it.startMs && t <= it.endMs + BANNER_LINGER_MS }
        // Only redraw (and re-upload) when what's shown actually changes.
        val key = "$speed|${event?.startMs}"
        if (key == lastKey) return bmp
        lastKey = key
        val c = canvas!!
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (speed != null) drawSpeed(c, bmp.width, speed)
        if (event != null) drawBanner(c, bmp.width, bmp.height, event)
        return bmp
    }

    private fun drawSpeed(c: Canvas, w: Int, speed: Int) {
        val boxW = 290 * k
        val boxH = 150 * k
        val top = 40 * k
        val left = if (avoidCorner == PipCorner.TOP_RIGHT) 40 * k else w - 40 * k - boxW
        fill.color = Color.argb(140, 0, 0, 0)
        c.drawRect(left, top, left + boxW, top + boxH, fill)
        val cx = left + boxW / 2
        bold.color = Color.WHITE
        bold.textSize = 88 * k
        bold.textAlign = Paint.Align.CENTER
        c.drawText("$speed", cx, top + 100 * k, bold)
        regular.color = Color.argb(217, 255, 255, 255)
        regular.textSize = 36 * k
        regular.textAlign = Paint.Align.CENTER
        c.drawText(marks.unit.label, cx, top + 138 * k, regular)
    }

    private fun drawBanner(c: Canvas, w: Int, h: Int, e: DrivingEvent) {
        val title = e.kind.label
        val from = (e.fromMps * marks.unit.perMps).roundToInt()
        val to = (e.toMps * marks.unit.perMps).roundToInt()
        val secs = (e.endMs - e.startMs) / 1000.0
        val detail = String.format("%d → %d %s in %.1f s", from, to, marks.unit.label, secs)
        val colour = if (e.kind == EventKind.HARSH_BRAKING) BRAKE_TEXT else ACCEL_TEXT

        bold.textSize = 32 * k
        bold.textAlign = Paint.Align.LEFT
        regular.textSize = 32 * k
        regular.textAlign = Paint.Align.LEFT
        val pad = 28 * k
        val gap = 22 * k
        val boxW = pad + bold.measureText(title) + gap + regular.measureText(detail) + pad * 0.8f
        val boxH = 56 * k
        val top = h - 150 * k
        // Centred, unless a picture-in-picture box sits in a bottom corner: then go to the other side.
        val left = when (avoidCorner) {
            PipCorner.BOTTOM_RIGHT -> 40 * k
            PipCorner.BOTTOM_LEFT -> w - 40 * k - boxW
            else -> (w - boxW) / 2
        }
        fill.color = Color.argb(128, 0, 0, 0)
        c.drawRect(RectF(left, top, left + boxW, top + boxH), fill)
        fill.color = colour
        c.drawRect(left, top, left + 8 * k, top + boxH, fill)
        val baseline = top + boxH / 2 + 11 * k
        bold.color = colour
        c.drawText(title, left + pad, baseline, bold)
        regular.color = Color.argb(230, 255, 255, 255)
        c.drawText(detail, left + pad + bold.measureText(title) + gap, baseline, regular)
    }

    override fun release() {
        super.release()
        bitmap?.recycle()
        bitmap = null
    }

    companion object {
        fun effect(marks: DrivingMarks, pieces: List<TimePiece>, avoidCorner: PipCorner?) =
            OverlayEffect(listOf(DrivingMarksOverlay(marks, pieces, avoidCorner)))
    }
}
