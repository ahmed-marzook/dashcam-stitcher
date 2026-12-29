package com.dashcam.stitcher

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** One scored trip shown on the Progress screen. [driver] is null when nobody tagged who was driving. */
data class Session(val trip: Trip, val score: TripScore, val driver: Driver?)

private const val METERS_PER_MILE_P = 1609.344
private const val METERS_PER_KM = 1000.0

private const val HOW_SCORE_WORKS =
    "Every trip starts at 100. Each harsh brake costs 12 points (18 if very hard), each hard " +
        "acceleration or hard corner 8, scaled by distance so long drives aren't punished more than short ones " +
        "(trips under 10 miles count as 10). Trips under 1 mile aren't scored. Harsh braking = slowing " +
        "at about 0.3 g or more for a second; hard acceleration = speeding up at about 0.28 g or more; " +
        "hard cornering = turning hard enough to push sideways at about 0.35 g or more for a second."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProgressScreen(
    sessions: List<Session>?,     // null while loading
    unit: SpeedUnit,
    filter: Driver?,              // null = everyone
    onFilter: (Driver?) -> Unit,
    onOpenTrip: (Trip) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Driving progress") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                },
            )
        }
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (sessions == null) {
                Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Reading GPS logs…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                ProgressList(sessions, unit, filter, onFilter, onOpenTrip)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProgressList(
    sessions: List<Session>,
    unit: SpeedUnit,
    filter: Driver?,
    onFilter: (Driver?) -> Unit,
    onOpenTrip: (Trip) -> Unit,
) {
    val filtered = if (filter == null) sessions else sessions.filter { it.driver == filter }
    val newestFirst = filtered.sortedByDescending { it.trip.start }
    val anyTagged = sessions.any { it.driver != null }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "filters") {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = filter == null,
                        onClick = { onFilter(null) },
                        label = { Text("Everyone") },
                    )
                    for (d in Driver.values()) {
                        FilterChip(
                            selected = filter == d,
                            onClick = { onFilter(d) },
                            label = { Text(d.label) },
                        )
                    }
                }
                if (filter != null && !anyTagged) {
                    Text(
                        "Tag who was driving by tapping the inside picture on a trip.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            item(key = "empty") {
                Text(
                    if (sessions.isEmpty()) "No trips with GPS data yet."
                    else "No trips for ${filter?.label?.lowercase() ?: "this filter"} yet.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        } else {
            item(key = "summary") { SummaryCard(filtered, unit) }

            val chartPoints = filtered
                .filter { it.score.score != null }
                .sortedBy { it.trip.start }
            if (chartPoints.size >= 2) {
                item(key = "chart") { ScoreChart(chartPoints) }
            }

            items(newestFirst) { s ->
                SessionRow(s, unit, onClick = { onOpenTrip(s.trip) })
            }
        }

        item(key = "how") {
            Column(Modifier.padding(top = 8.dp)) {
                Text(
                    "How the score works",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    HOW_SCORE_WORKS,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ---- Summary ---------------------------------------------------------------------------------------

@Composable
private fun SummaryCard(sessions: List<Session>, unit: SpeedUnit) {
    val metersPerUnit = if (unit == SpeedUnit.MPH) METERS_PER_MILE_P else METERS_PER_KM
    val distLabel = if (unit == SpeedUnit.MPH) "mi" else "km"
    val rateLabel = if (unit == SpeedUnit.MPH) "per 10 miles" else "per 10 km"

    val totalMeters = sessions.sumOf { it.score.distanceMeters }
    val totalDrivingMs = sessions.sumOf { it.score.drivingMs }
    val brakes = sessions.sumOf { it.score.harshBrakes }
    val accels = sessions.sumOf { it.score.hardAccels }
    val corners = sessions.sumOf { it.score.hardCorners }
    val distUnits = totalMeters / metersPerUnit
    fun rate(count: Int): Double = if (distUnits <= 0.0) 0.0 else count / distUnits * 10.0

    val scored = sessions.filter { it.score.score != null }.sortedBy { it.trip.start }
    val scores = scored.map { it.score.score!! }
    val average: Int? = if (scores.isEmpty()) null else scores.average().roundToInt()

    val trend: Pair<String, Color>? = if (scores.size < 4) null else {
        val latest = scores.takeLast(3).average()
        val before = scores.dropLast(3).takeLast(3).average()
        val diff = (latest - before).roundToInt()
        when {
            abs(diff) < 3 -> "Steady" to Color(0xFF757575)
            diff > 0 -> "Improving ↑ +$diff" to Color(0xFF2E7D32)
            else -> "Getting worse ↓ −${-diff}" to Color(0xFFD32F2F)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                val noun = if (sessions.size == 1) "session" else "sessions"
                Text("${sessions.size} $noun", style = MaterialTheme.typography.titleMedium)
                Text(
                    "${fmt1(distUnits)} $distLabel · ${formatDrivingTime(totalDrivingMs)} driving",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "${plural(brakes, "harsh brake", "harsh brakes")} (${fmt1(rate(brakes))} $rateLabel)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${plural(accels, "hard acceleration", "hard accelerations")} (${fmt1(rate(accels))} $rateLabel)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${plural(corners, "hard corner", "hard corners")} (${fmt1(rate(corners))} $rateLabel)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (trend != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        trend.first,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = trend.second,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    average?.toString() ?: "–",
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Bold,
                    color = average?.let { colorForScore(it) } ?: Color(0xFF757575),
                )
                Text(
                    if (average == null) "No scored trips" else "Average score",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// ---- Chart -----------------------------------------------------------------------------------------

/** Score per session, oldest on the left. [points] are scored sessions sorted by time (at least 2). */
@Composable
private fun ScoreChart(points: List<Session>) {
    val measurer = rememberTextMeasurer()
    val guideColor = MaterialTheme.colorScheme.onSurfaceVariant
    val lineColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    val labelStyle = TextStyle(fontSize = 9.sp, color = guideColor.copy(alpha = 0.7f))
    val scores = remember(points) { points.map { it.score.score ?: 0 } }
    val colors = remember(points) { points.map { it.score.ratingColor } }
    // Lower bound: at most 50, rounded down to a multiple of 10, so the 60/75/90 guides are always visible.
    val yMin = remember(scores) { (floor(minOf(scores.min(), 50) / 10.0) * 10.0).toFloat() }
    val yMax = 100f

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text("Score per session", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .semantics {
                        contentDescription = "Chart of scores per session, oldest to newest: " +
                            scores.joinToString(", ")
                    }
            ) {
                val left = 24.dp.toPx()
                val right = size.width - 8.dp.toPx()
                val top = 8.dp.toPx()
                val bottom = size.height - 8.dp.toPx()
                fun y(score: Float) = bottom - (score - yMin) / (yMax - yMin) * (bottom - top)
                fun x(i: Int) = if (scores.size == 1) (left + right) / 2f
                else left + (right - left) * i / (scores.size - 1)

                for (g in listOf(60, 75, 90)) {
                    val gy = y(g.toFloat())
                    drawLine(
                        color = guideColor.copy(alpha = 0.2f),
                        start = Offset(left, gy),
                        end = Offset(right, gy),
                        strokeWidth = 1.dp.toPx(),
                    )
                    val layout = measurer.measure(g.toString(), labelStyle)
                    drawText(
                        layout,
                        topLeft = Offset(0f, gy - layout.size.height / 2f),
                    )
                }

                val path = Path()
                scores.forEachIndexed { i, s ->
                    val px = x(i)
                    val py = y(s.toFloat())
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                drawPath(
                    path,
                    color = lineColor,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                scores.forEachIndexed { i, s ->
                    drawCircle(
                        color = colors[i],
                        radius = 4.5.dp.toPx(),
                        center = Offset(x(i), y(s.toFloat())),
                    )
                }
            }
        }
    }
}

// ---- Session rows ----------------------------------------------------------------------------------

private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault())
private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

@Composable
private fun SessionRow(session: Session, unit: SpeedUnit, onClick: () -> Unit) {
    val trip = session.trip
    val score = session.score
    val distance = if (unit == SpeedUnit.MPH) {
        "${fmt1(score.distanceMeters / METERS_PER_MILE_P)} mi"
    } else {
        "${fmt1(score.distanceMeters / METERS_PER_KM)} km"
    }
    val events = if (score.harshBrakes == 0 && score.hardAccels == 0 && score.hardCorners == 0) {
        "No harsh braking, hard acceleration or hard cornering"
    } else {
        "${plural(score.harshBrakes, "harsh brake", "harsh brakes")} · " +
            plural(score.hardAccels, "hard acceleration", "hard accelerations") +
            (if (score.hardCorners > 0) " · " + plural(score.hardCorners, "hard corner", "hard corners") else "")
    }

    Card(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${trip.start.format(DAY_FORMAT)}  ${trip.start.format(TIME_FORMAT)}–${trip.end.format(TIME_FORMAT)}",
                    style = MaterialTheme.typography.titleSmall,
                )
                session.driver?.let {
                    Text(
                        it.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    "$distance · ${trip.minutes} min",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    events,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            ScoreBadge(score)
        }
    }
}

@Composable
private fun ScoreBadge(score: TripScore) {
    Box(
        Modifier
            .size(width = 72.dp, height = 56.dp)
            .background(score.ratingColor, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                score.score?.toString() ?: "–",
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                if (score.score == null) "Too short" else score.rating,
                color = Color.White,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
        }
    }
}

// ---- Helpers ---------------------------------------------------------------------------------------

private fun colorForScore(score: Int): Color =
    TripScore(score, "", 0.0, 0L, 0, 0, 0, 0.0).ratingColor

private fun plural(n: Int, one: String, many: String): String = "$n ${if (n == 1) one else many}"

private fun fmt1(value: Double): String = String.format(Locale.getDefault(), "%.1f", value)

/** e.g. "3 h 12 min" or "45 min". */
private fun formatDrivingTime(ms: Long): String {
    val totalMin = (ms / 60_000L).toInt()
    val h = totalMin / 60
    val m = totalMin % 60
    return if (h > 0) "$h h $m min" else "$m min"
}
