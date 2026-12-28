package com.dashcam.stitcher

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Three tappable pictures showing how the combined video will be laid out.
 * For picture-in-picture, also lets the user pick the interior box's corner and size.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LayoutPicker(
    selected: Layout,
    onSelect: (Layout) -> Unit,
    pipCorner: PipCorner,
    pipSize: PipSize,
    onPipCorner: (PipCorner) -> Unit,
    onPipSize: (PipSize) -> Unit,
) {
  Column(Modifier.fillMaxWidth()) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Layout.entries.forEach { layout ->
            val isSelected = layout == selected
            OutlinedCard(
                modifier = Modifier
                    .weight(1f)
                    .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(layout) }),
                border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    LayoutPicture(layout, Modifier.fillMaxWidth().height(84.dp), pipCorner, pipSize)
                    Text(
                        when (layout) {
                            Layout.PIP -> "In corner"
                            Layout.SIDE_BY_SIDE -> "Side by side"
                            Layout.STACKED -> "Stacked"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        when (layout) {
                            Layout.PIP -> "Best for TV/PC"
                            Layout.SIDE_BY_SIDE -> "Wide screens"
                            Layout.STACKED -> "Phone upright"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }

    if (selected == Layout.PIP) {
        Text("Interior box", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PipCorner.entries.forEach { corner ->
                CornerChoice(
                    corner = corner,
                    isSelected = corner == pipCorner,
                    onClick = { onPipCorner(corner) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            PipSize.entries.forEachIndexed { i, s ->
                SegmentedButton(
                    selected = pipSize == s,
                    onClick = { onPipSize(s) },
                    shape = SegmentedButtonDefaults.itemShape(i, PipSize.entries.size),
                ) { Text(s.label, maxLines = 1) }
            }
        }
    }
  }
}

/** One small tappable 16:9 outline with a filled box in [corner]. */
@Composable
private fun CornerChoice(corner: PipCorner, isSelected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val accent = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier
            .height(44.dp)
            .clip(shape)
            .background(if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .border(
                if (isSelected) 2.dp else 1.dp,
                if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape,
            )
            .selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = corner.label },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 7.dp)) {
            val aspect = 16f / 9f
            val w = minOf(size.width, size.height * aspect)
            val h = w / aspect
            val frame = Rect(Offset((size.width - w) / 2, (size.height - h) / 2), Size(w, h))
            drawRect(accent, frame.topLeft, frame.size, style = Stroke(1.5.dp.toPx()))
            val bw = frame.width * 0.38f
            val bh = bw * 9f / 16f
            val m = frame.width * 0.08f
            drawRect(accent, insetTopLeft(frame, corner, bw, bh, m), Size(bw, bh))
        }
    }
}

/** Top-left point of a [boxW] x [boxH] box placed in [corner] of [frame], [margin] in from the edges. */
private fun insetTopLeft(frame: Rect, corner: PipCorner, boxW: Float, boxH: Float, margin: Float): Offset {
    val left = when (corner) {
        PipCorner.TOP_LEFT, PipCorner.BOTTOM_LEFT -> frame.left + margin
        PipCorner.TOP_RIGHT, PipCorner.BOTTOM_RIGHT -> frame.right - margin - boxW
    }
    val top = when (corner) {
        PipCorner.TOP_LEFT, PipCorner.TOP_RIGHT -> frame.top + margin
        PipCorner.BOTTOM_LEFT, PipCorner.BOTTOM_RIGHT -> frame.bottom - margin - boxH
    }
    return Offset(left, top)
}

/** A drawn picture of [layout]: road scene = front camera, cabin scene = interior camera. */
@Composable
fun LayoutPicture(
    layout: Layout,
    modifier: Modifier = Modifier,
    pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    pipSize: PipSize = PipSize.MEDIUM,
) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        // Shape of the finished video: 16:9, two 16:9 side by side, or two stacked.
        val aspect = when (layout) {
            Layout.PIP -> 16f / 9f
            Layout.SIDE_BY_SIDE -> 32f / 9f
            Layout.STACKED -> 16f / 18f
        }
        val w = minOf(size.width, size.height * aspect)
        val h = w / aspect
        val frame = Rect(Offset((size.width - w) / 2, (size.height - h) / 2), Size(w, h))

        when (layout) {
            Layout.PIP -> {
                drawFront(frame, measurer)
                // Drawn a little bigger than the real fraction so the box stays readable (Medium ≈ 0.38).
                val iw = frame.width * pipSize.fraction * 1.27f
                val ih = iw * 9f / 16f
                val m = frame.width * 0.04f
                val inset = Rect(insetTopLeft(frame, pipCorner, iw, ih, m), Size(iw, ih))
                drawInterior(inset, measurer)
                drawRect(Color.White, inset.topLeft, inset.size, style = Stroke(1.5.dp.toPx()))
            }
            Layout.SIDE_BY_SIDE -> {
                val half = frame.width / 2
                drawFront(Rect(frame.topLeft, Size(half, frame.height)), measurer)
                drawInterior(Rect(Offset(frame.left + half, frame.top), Size(half, frame.height)), measurer)
            }
            Layout.STACKED -> {
                val half = frame.height / 2
                drawFront(Rect(frame.topLeft, Size(frame.width, half)), measurer)
                drawInterior(Rect(Offset(frame.left, frame.top + half), Size(frame.width, half)), measurer)
            }
        }
        drawRoundRect(
            Color.Black.copy(alpha = 0.5f), frame.topLeft, frame.size,
            CornerRadius(3.dp.toPx()), style = Stroke(1.dp.toPx()),
        )
    }
}

private fun DrawScope.label(text: String, area: Rect, measurer: TextMeasurer) {
    val fontSize = (area.height * 0.17f).coerceIn(6f, 14f * density) / density
    val layout = measurer.measure(text, TextStyle(color = Color.White, fontSize = fontSize.sp, fontWeight = FontWeight.Bold))
    val pad = area.height * 0.06f
    drawRoundRect(
        Color.Black.copy(alpha = 0.45f),
        Offset(area.left + pad, area.top + pad),
        Size(layout.size.width + pad * 1.6f, layout.size.height.toFloat()),
        CornerRadius(pad / 2),
    )
    drawText(layout, topLeft = Offset(area.left + pad * 1.8f, area.top + pad))
}

/** Front camera: sky, fields, road with centre line, dashboard edge. */
private fun DrawScope.drawFront(r: Rect, measurer: TextMeasurer) = clipRect(r.left, r.top, r.right, r.bottom) {
    val horizon = r.top + r.height * 0.52f
    drawRect(
        Brush.verticalGradient(listOf(Color(0xFF6FB7E8), Color(0xFFCFE6F5)), r.top, horizon),
        Offset(r.left, r.top), Size(r.width, horizon - r.top),
    )
    drawRect(Color(0xFF7DB36A), Offset(r.left, horizon), Size(r.width, r.bottom - horizon))
    // Houses on the horizon
    val hw = r.width * 0.09f
    listOf(0.12f, 0.24f, 0.70f, 0.82f).forEach { x ->
        val hx = r.left + r.width * x
        drawRect(Color(0xFFB5654A), Offset(hx, horizon - hw * 0.7f), Size(hw, hw * 0.7f))
        val roof = Path().apply {
            moveTo(hx - hw * 0.1f, horizon - hw * 0.7f); lineTo(hx + hw / 2, horizon - hw * 1.15f)
            lineTo(hx + hw * 1.1f, horizon - hw * 0.7f); close()
        }
        drawPath(roof, Color(0xFF6B4A3F))
    }
    // Road
    val cx = r.left + r.width / 2
    val road = Path().apply {
        moveTo(cx - r.width * 0.03f, horizon); lineTo(cx + r.width * 0.03f, horizon)
        lineTo(cx + r.width * 0.42f, r.bottom); lineTo(cx - r.width * 0.42f, r.bottom); close()
    }
    drawPath(road, Color(0xFF6E6E6E))
    drawLine(
        Color.White, Offset(cx, horizon + 2f), Offset(cx, r.bottom), strokeWidth = r.width * 0.012f,
        pathEffect = PathEffect.dashPathEffect(floatArrayOf(r.height * 0.06f, r.height * 0.05f)),
    )
    // Dashboard
    drawRect(Color(0xFF2B2B2B), Offset(r.left, r.bottom - r.height * 0.12f), Size(r.width, r.height * 0.12f))
    label("FRONT", r, measurer)
}

/** Interior camera: dark cabin, side window, driver with steering wheel. */
private fun DrawScope.drawInterior(r: Rect, measurer: TextMeasurer) = clipRect(r.left, r.top, r.right, r.bottom) {
    drawRect(Color(0xFF3A3F4B), r.topLeft, r.size)
    // Side windows
    drawRect(Color(0xFF8FB3C9), Offset(r.left, r.top + r.height * 0.15f), Size(r.width * 0.16f, r.height * 0.45f))
    drawRect(Color(0xFF8FB3C9), Offset(r.right - r.width * 0.16f, r.top + r.height * 0.15f), Size(r.width * 0.16f, r.height * 0.45f))
    // Seat
    val seatW = r.width * 0.22f
    val seatX = r.left + r.width * 0.30f
    drawRoundRect(Color(0xFF23262D), Offset(seatX, r.top + r.height * 0.22f), Size(seatW, r.height * 0.85f), CornerRadius(seatW * 0.25f))
    // Driver
    val headR = r.height * 0.11f
    val headC = Offset(seatX + seatW / 2, r.top + r.height * 0.40f)
    drawRoundRect(
        Color(0xFFE8893A), Offset(headC.x - seatW * 0.62f, headC.y + headR * 1.1f),
        Size(seatW * 1.24f, r.height * 0.6f), CornerRadius(seatW * 0.35f),
    )
    drawCircle(Color(0xFFF1C9A5), headR, headC)
    // Passenger seat
    drawRoundRect(Color(0xFF23262D), Offset(r.left + r.width * 0.58f, r.top + r.height * 0.30f), Size(seatW, r.height * 0.8f), CornerRadius(seatW * 0.25f))
    // Steering wheel
    drawCircle(
        Color(0xFF111111), r.height * 0.20f, Offset(headC.x - seatW * 0.15f, r.bottom - r.height * 0.05f),
        style = Stroke(r.height * 0.05f),
    )
    label("INSIDE", r, measurer)
}
