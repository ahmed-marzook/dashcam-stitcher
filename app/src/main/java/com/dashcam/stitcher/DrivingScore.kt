package com.dashcam.stitcher

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.roundToInt

/** Who was driving a trip (tagged by the user from the inside camera picture). */
enum class Driver(val label: String) { LEARNER("Learner"), OTHER("Someone else") }

/** A 0..100 driving score for one trip plus the numbers it was worked out from. */
data class TripScore(
    val score: Int?,            // 0..100, null when the trip is too short to score (< 1 mile)
    val rating: String,         // "Excellent" (90+), "Good" (75-89), "Fair" (60-74), "Needs work" (<60), or "Too short to score"
    val distanceMeters: Double,
    val drivingMs: Long,        // time spent moving (speed >= 1 m/s), summing sample gaps <= 3 s
    val harshBrakes: Int,
    val hardAccels: Int,
    val strongBrakes: Int,      // harsh brakes with peakMps2 >= 4.0
    val topMps: Double,         // speed.maxMps
    val hardCorners: Int = 0,   // hard cornering events (sideways ≥ ≈0.35 g for 1 s)
)

// ---- How the score works --------------------------------------------------------------------------
// Every trip starts at 100. Each harsh brake costs 12 points, plus 6 more if it was very hard (≥ 4 m/s²),
// and each hard acceleration or hard corner costs 8. The total is divided by (miles / 10), so the score reflects events
// per 10 miles and long drives aren't punished more than short ones; trips under 10 miles count as 10 so
// one event on a short trip isn't magnified. Trips under 1 mile aren't scored. Result is clamped 0..100.

private const val HARSH_BRAKE_PENALTY = 12.0
private const val HARD_ACCEL_PENALTY = 8.0
/** Hard cornering weighs the same as hard acceleration. */
private const val HARD_CORNER_PENALTY = 8.0
/** Extra penalty for a very hard brake (on top of [HARSH_BRAKE_PENALTY]). */
private const val STRONG_BRAKE_PENALTY = 6.0
/** A harsh brake at or above this peak deceleration (≈0.4 g) is "very hard". */
private const val STRONG_BRAKE_MPS2 = 4.0
/** Penalties are per this many miles. */
private const val SCORE_PER_MILES = 10.0
/** Shortest distance (in units of [SCORE_PER_MILES]) used for scaling: 1.0 → trips under 10 miles count as 10 (gentler on short lessons). */
private const val MIN_DISTANCE_FACTOR = 1.0
/** Trips shorter than this aren't scored. */
private const val MIN_SCORED_MILES = 1.0

/** Samples further apart than this are a GPS gap: no distance or driving time is counted across it. */
private const val SCORE_MAX_GAP_MS = 3_000L
/** Below this speed the car counts as stopped for driving time. */
private const val MOVING_MPS = 1.0

private const val METERS_PER_MILE = 1609.344

/** Scores a trip from its GPS speed; null when there's no GPS data. */
fun scoreTrip(speed: TripSpeed): TripScore? {
    if (!speed.hasData) return null
    val samples = speed.samples
    var meters = 0.0
    var drivingMs = 0L
    for (i in 0 until samples.size - 1) {
        val a = samples[i]
        val b = samples[i + 1]
        val gap = b.tMs - a.tMs
        if (gap <= 0 || gap > SCORE_MAX_GAP_MS) continue
        meters += (gap / 1000.0) * a.mps
        if (a.mps >= MOVING_MPS) drivingMs += gap
    }

    val brakes = speed.events.filter { it.kind == EventKind.HARSH_BRAKING }
    val harshBrakes = brakes.size
    val strongBrakes = brakes.count { it.peakMps2 >= STRONG_BRAKE_MPS2 }
    val hardAccels = speed.events.count { it.kind == EventKind.HARD_ACCELERATION }
    val hardCorners = speed.events.count { it.kind == EventKind.HARD_CORNERING }

    val miles = meters / METERS_PER_MILE
    val score: Int? = if (miles < MIN_SCORED_MILES) {
        null
    } else {
        val penalty = HARSH_BRAKE_PENALTY * harshBrakes +
            HARD_ACCEL_PENALTY * hardAccels +
            HARD_CORNER_PENALTY * hardCorners +
            STRONG_BRAKE_PENALTY * strongBrakes
        val scale = max(miles / SCORE_PER_MILES, MIN_DISTANCE_FACTOR)
        (100.0 - penalty / scale).roundToInt().coerceIn(0, 100)
    }

    return TripScore(
        score = score,
        rating = ratingFor(score),
        distanceMeters = meters,
        drivingMs = drivingMs,
        harshBrakes = harshBrakes,
        hardAccels = hardAccels,
        strongBrakes = strongBrakes,
        topMps = speed.maxMps,
        hardCorners = hardCorners,
    )
}

private fun ratingFor(score: Int?): String = when {
    score == null -> "Too short to score"
    score >= 90 -> "Excellent"
    score >= 75 -> "Good"
    score >= 60 -> "Fair"
    else -> "Needs work"
}

/** [count] events expressed per 10 miles of this trip (0 if the trip has no distance). */
fun TripScore.per10Miles(count: Int): Double {
    val miles = distanceMeters / METERS_PER_MILE
    return if (miles <= 0.0) 0.0 else count / miles * 10.0
}

/** Colour for the rating: green → orange → red; grey when too short to score. */
val TripScore.ratingColor: Color
    get() = when {
        score == null -> Color(0xFF757575)
        score >= 90 -> Color(0xFF2E7D32)
        score >= 75 -> Color(0xFF558B2F)
        score >= 60 -> Color(0xFFF57C00)
        else -> Color(0xFFD32F2F)
    }
