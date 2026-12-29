package com.dashcam.stitcher

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Colour used for each kind of driving event: braking = red, acceleration = orange, cornering = purple. */
val EventKind.color: Color
    get() = when (this) {
        EventKind.HARSH_BRAKING -> Color(0xFFD32F2F)
        EventKind.HARD_ACCELERATION -> Color(0xFFF57C00)
        EventKind.HARD_CORNERING -> Color(0xFF8E24AA)
    }

/** Colour for turn moments (review points, not faults): a calm blue-grey; roundabouts a little stronger. */
val TurnKind.color: Color
    get() = when (this) {
        TurnKind.ROUNDABOUT -> Color(0xFF00897B)
        else -> Color(0xFF607D8B)
    }

/** Samples further apart than this are treated as a GPS gap and the line is broken. */
private const val GAP_MS = 3_000L

/** Rounds [maxMps] (converted to [unit]) up to a multiple of 10 units, at least 30. */
private fun niceMaxUnits(maxMps: Double, unit: SpeedUnit): Double {
    val inUnit = maxMps * unit.perMps
    val rounded = ceil(inUnit / 10.0) * 10.0
    return rounded.coerceAtLeast(30.0)
}

/**
 * Speed-over-time graph for the whole trip, with harsh braking / hard acceleration
 * bands, a playhead at [positionMs] and tap/drag-to-seek. [keep] (trip-relative ms)
 * dims the parts of the trip outside the range that will be exported.
 */
@Composable
fun SpeedGraph(
    speed: TripSpeed,
    unit: SpeedUnit,
    lengthMs: Long,
    positionMs: Long,
    keep: LongRange?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!speed.hasData) {
        Text(
            "No GPS speed for this trip (the dashcam had no satellite signal).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        return
    }

    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentLength by rememberUpdatedState(lengthMs)
    val textMeasurer = rememberTextMeasurer()

    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val surface = MaterialTheme.colorScheme.surface
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelStyle = TextStyle(
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 9.sp,
    )

    // Break the line into continuous segments wherever there is a gap > 3 s.
    val segments = remember(speed.samples) {
        val sorted = speed.samples.sortedBy { it.tMs }
        val out = mutableListOf<List<SpeedSample>>()
        var cur = mutableListOf<SpeedSample>()
        for (s in sorted) {
            val last = cur.lastOrNull()
            if (last != null && s.tMs - last.tMs > GAP_MS) {
                out += cur
                cur = mutableListOf()
            }
            cur += s
        }
        if (cur.isNotEmpty()) out += cur
        out.toList()
    }

    val niceMax = niceMaxUnits(speed.maxMps, unit)
    val description = speed.summary(unit)

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                speed.speedAt(positionMs)?.let(unit::format) ?: "– ${unit.label}",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Column(horizontalAlignment = Alignment.End) {
                LegendEntry(EventKind.HARSH_BRAKING)
                LegendEntry(EventKind.HARD_ACCELERATION)
                if (speed.events.any { it.kind == EventKind.HARD_CORNERING }) LegendEntry(EventKind.HARD_CORNERING)
            }
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(96.dp)
                .padding(top = 4.dp)
                .semantics { contentDescription = description }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val w = size.width.toFloat()
                        if (w > 0f && currentLength > 0) {
                            val frac = (offset.x / w).coerceIn(0f, 1f)
                            currentOnSeek((frac * currentLength).toLong())
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val w = size.width.toFloat()
                        if (w > 0f && currentLength > 0) {
                            val frac = (change.position.x / w).coerceIn(0f, 1f)
                            currentOnSeek((frac * currentLength).toLong())
                        }
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            val len = lengthMs.coerceAtLeast(1L).toFloat()
            fun xOf(tMs: Long): Float = (tMs / len).coerceIn(0f, 1f) * w
            fun yOf(mps: Double): Float {
                val frac = (mps * unit.perMps / niceMax).toFloat().coerceIn(0f, 1f)
                return h - frac * h
            }

            // Grid lines every 10 units, labels at 20/30/... on the left.
            var g = 10.0
            while (g < niceMax + 0.001) {
                val y = h - (g / niceMax).toFloat() * h
                drawLine(gridColor.copy(alpha = 0.5f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                // Label every other line (20, 40, 60…) so they never crowd; draw just below the line.
                if (g >= 20.0 && g.roundToInt() % 20 == 0) {
                    val layout = textMeasurer.measure("${g.roundToInt()}", labelStyle)
                    val top = (y + 1f).coerceIn(0f, (h - layout.size.height).coerceAtLeast(0f))
                    drawText(layout, topLeft = Offset(2f, top))
                }
                g += 10.0
            }

            // Turns: small faint ticks at the bottom edge (review moments, not faults).
            val tickH = 6.dp.toPx()
            for (tn in speed.turns) {
                val tx = xOf((tn.startMs + tn.endMs) / 2)
                drawLine(
                    tn.kind.color.copy(alpha = 0.55f),
                    Offset(tx, h - tickH),
                    Offset(tx, h),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            // Event bands with a marker at the top.
            val markerHalf = 5.dp.toPx()
            val markerH = 7.dp.toPx()
            for (e in speed.events) {
                val x0 = xOf(e.startMs)
                val x1 = xOf(e.endMs).coerceAtLeast(x0 + 2f)
                val c = e.kind.color
                drawRect(c.copy(alpha = 0.22f), topLeft = Offset(x0, 0f), size = Size(x1 - x0, h))
                val cx = (x0 + x1) / 2f
                val tri = Path().apply {
                    moveTo(cx - markerHalf, 0f)
                    lineTo(cx + markerHalf, 0f)
                    lineTo(cx, markerH)
                    close()
                }
                drawPath(tri, c)
            }

            // Speed line + light shaded area underneath.
            val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            for (seg in segments) {
                if (seg.isEmpty()) continue
                val line = Path()
                val area = Path()
                seg.forEachIndexed { i, s ->
                    val x = xOf(s.tMs)
                    val y = yOf(s.mps)
                    if (i == 0) {
                        line.moveTo(x, y)
                        area.moveTo(x, h)
                        area.lineTo(x, y)
                    } else {
                        line.lineTo(x, y)
                        area.lineTo(x, y)
                    }
                }
                area.lineTo(xOf(seg.last().tMs), h)
                area.close()
                drawPath(area, primary.copy(alpha = 0.12f))
                if (seg.size == 1) {
                    drawCircle(primary, radius = 2.dp.toPx(), center = Offset(xOf(seg[0].tMs), yOf(seg[0].mps)))
                } else {
                    drawPath(line, primary, style = stroke)
                }
            }

            // Dim everything outside the kept range.
            if (keep != null) {
                val dim = surface.copy(alpha = 0.6f)
                val kx0 = xOf(keep.first)
                val kx1 = xOf(keep.last)
                if (kx0 > 0f) drawRect(dim, topLeft = Offset(0f, 0f), size = Size(kx0, h))
                if (kx1 < w) drawRect(dim, topLeft = Offset(kx1, 0f), size = Size(w - kx1, h))
            }

            // Playhead.
            val px = xOf(positionMs)
            drawLine(onSurface, Offset(px, 0f), Offset(px, h), strokeWidth = 2.dp.toPx())
        }
    }
}

@Composable
private fun LegendEntry(kind: EventKind) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(kind.color, CircleShape))
        Box(Modifier.width(4.dp))
        Text(kind.label, style = MaterialTheme.typography.labelSmall)
    }
}

private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * Plain (non-lazy) list of driving events, safe to place inside a scrolling Column.
 * Tapping an event seeks to 3 s before it starts.
 */
@Composable
fun DrivingEventList(
    events: List<DrivingEvent>,
    unit: SpeedUnit,
    tripStart: LocalDateTime,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            "Driving events (${events.size})",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (events.isEmpty()) {
            Text(
                "No harsh braking, hard acceleration or hard cornering – smooth driving!",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            return@Column
        }
        for (e in events.sortedBy { it.startMs }) {
            val from = (e.fromMps * unit.perMps).roundToInt()
            val to = (e.toMps * unit.perMps).roundToInt()
            val secs = (e.endMs - e.startMs).coerceAtLeast(0L) / 1000.0
            val detail = if (e.kind == EventKind.HARD_CORNERING) {
                String.format(
                    Locale.getDefault(), "%.2f g sideways at %d %s, for %.1f s",
                    e.peakMps2 / 9.81, ((e.fromMps + e.toMps) / 2 * unit.perMps).roundToInt(), unit.label, secs,
                )
            } else {
                String.format(Locale.getDefault(), "%d → %d %s in %.1f s", from, to, unit.label, secs)
            }
            val clock = tripStart.plus(Duration.ofMillis(e.startMs)).format(CLOCK)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onSeek((e.startMs - 3000L).coerceAtLeast(0L)) }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(10.dp).background(e.kind.color, CircleShape))
                Box(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.kind.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(clock, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Which way a roundabout was left, from its net heading change, e.g. "straight on". */
private fun roundaboutExit(degrees: Double): String = when {
    degrees < -45 -> "turned left"
    degrees <= 45 -> "straight on"
    degrees <= 135 -> "turned right"
    else -> "went back"
}

/**
 * Plain (non-lazy) list of turns, roundabouts and U-turns with the speed going in, the slowest point and
 * the speed coming out, e.g. "Roundabout · in at 18 mph, slowest 12 mph, out at 20 mph". These are moments
 * to review, not faults. Tapping one seeks to 3 s before it starts. Safe inside a scrolling Column.
 */
@Composable
fun TurnList(
    turns: List<Turn>,
    unit: SpeedUnit,
    tripStart: LocalDateTime,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        val rb = turns.count { it.kind == TurnKind.ROUNDABOUT }
        Text(
            if (rb > 0) "Turns & roundabouts (${turns.size})" else "Turns (${turns.size})",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (turns.isEmpty()) {
            Text(
                "No turns or roundabouts found in the GPS heading.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            return@Column
        }
        for (tn in turns.sortedBy { it.startMs }) {
            fun sp(mps: Double) = (mps * unit.perMps).roundToInt()
            val title = if (tn.kind == TurnKind.ROUNDABOUT) "${tn.kind.label} · ${roundaboutExit(tn.degrees)}" else tn.kind.label
            val detail = "in at ${sp(tn.entryMps)} ${unit.label}, slowest ${sp(tn.minMps)} ${unit.label}, " +
                "out at ${sp(tn.exitMps)} ${unit.label}"
            val clock = tripStart.plus(Duration.ofMillis(tn.startMs)).format(CLOCK)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) { onSeek((tn.startMs - 3000L).coerceAtLeast(0L)) }
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(10.dp).background(tn.kind.color, CircleShape))
                Box(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(clock, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}
