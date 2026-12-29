package com.dashcam.stitcher

import kotlin.math.abs
import kotlin.math.roundToInt

/** How speeds are shown. [perMps] converts metres per second to this unit. */
enum class SpeedUnit(val label: String, val perMps: Double) {
    MPH("mph", 2.2369363),
    KMH("km/h", 3.6);

    /** e.g. "38 mph". */
    fun format(mps: Double): String = "${(mps * perMps).roundToInt()} $label"
}

/** One GPS speed reading; [tMs] is milliseconds from the trip's start. */
/**
 * One GPS reading. [course] is the heading in degrees; [lat]/[lon] the position in decimal degrees
 * (north/east positive). Each is NaN when unknown. Positions are only used to draw the minimap.
 */
data class SpeedSample(
    val tMs: Long,
    val mps: Double,
    val course: Double = Double.NaN,
    val lat: Double = Double.NaN,
    val lon: Double = Double.NaN,
) {
    val hasPosition: Boolean get() = !lat.isNaN() && !lon.isNaN()
}

enum class EventKind(val label: String) {
    HARSH_BRAKING("Harsh braking"),
    HARD_ACCELERATION("Hard acceleration"),
    HARD_CORNERING("Hard cornering"),
}

/**
 * A harsh braking, hard acceleration or hard cornering moment. Times are from the trip's start; speeds are
 * smoothed; [peakMps2] is the strongest (smoothed) acceleration in the event, as a positive number (sideways
 * acceleration for [EventKind.HARD_CORNERING]).
 */
data class DrivingEvent(
    val kind: EventKind,
    val startMs: Long,
    val endMs: Long,
    val fromMps: Double,
    val toMps: Double,
    val peakMps2: Double,
)

/** Kinds of turn found from the GPS heading. These are moments to review, not faults. */
enum class TurnKind(val label: String) {
    LEFT("Left turn"),
    RIGHT("Right turn"),
    ROUNDABOUT("Roundabout"),
    U_TURN("U-turn"),
}

/**
 * A turn, roundabout or U-turn. Times are from the trip's start. [entryMps] is the (smoothed) speed about
 * 3 s before [startMs], [minMps] the slowest during it, [exitMps] the speed about 3 s after [endMs].
 * [degrees] is the net heading change, + = clockwise (right), - = anticlockwise (left); for a roundabout it
 * tells the exit: ≈ -90 first exit left, ≈ 0 straight on, ≈ +90 right, ≈ +180 back the way you came.
 */
data class Turn(
    val kind: TurnKind,
    val startMs: Long,
    val endMs: Long,
    val entryMps: Double,
    val minMps: Double,
    val exitMps: Double,
    val degrees: Double,
)

/** GPS speed for a whole trip plus the driving events found in it. Samples are sorted, strictly increasing in time. */
data class TripSpeed(val samples: List<SpeedSample>, val events: List<DrivingEvent>) {

    /** Turns, roundabouts and U-turns, worked out from the GPS heading the first time they're asked for. */
    val turns: List<Turn> by lazy { detectTurns(samples) }

    /** Top speed, using a 3-sample median so a single GPS glitch doesn't count. */
    val maxMps: Double = robustMax(samples)

    val hasData: Boolean get() = samples.isNotEmpty()

    /** Speed at [tMs] (from trip start) by linear interpolation; null if no sample within 3 s. */
    fun speedAt(tMs: Long): Double? {
        if (samples.isEmpty()) return null
        val first = samples.first()
        val last = samples.last()
        if (tMs <= first.tMs) return if (first.tMs - tMs <= NEAR_SAMPLE_MS) first.mps else null
        if (tMs >= last.tMs) return if (tMs - last.tMs <= NEAR_SAMPLE_MS) last.mps else null
        // Binary search: a.tMs <= tMs < b.tMs
        var lo = 0
        var hi = samples.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (samples[mid].tMs <= tMs) lo = mid else hi = mid
        }
        val a = samples[lo]
        val b = samples[hi]
        val da = tMs - a.tMs
        val db = b.tMs - tMs
        if (da > NEAR_SAMPLE_MS && db > NEAR_SAMPLE_MS) return null
        val span = b.tMs - a.tMs
        if (span <= 0) return a.mps
        // Across a long gap, don't draw a line through it: use the nearer sample.
        if (span > 2 * NEAR_SAMPLE_MS) return if (da <= db) a.mps else b.mps
        return a.mps + (b.mps - a.mps) * (da.toDouble() / span)
    }

    /** e.g. "Top 43 mph · 2 harsh brakes · 1 hard acceleration · 1 hard corner" or "Top 43 mph · smooth driving". */
    fun summary(unit: SpeedUnit): String {
        if (!hasData) return "No GPS data"
        val brakes = events.count { it.kind == EventKind.HARSH_BRAKING }
        val accels = events.count { it.kind == EventKind.HARD_ACCELERATION }
        val corners = events.count { it.kind == EventKind.HARD_CORNERING }
        val parts = mutableListOf("Top ${unit.format(maxMps)}")
        if (brakes == 0 && accels == 0 && corners == 0) {
            parts += "smooth driving"
        } else {
            if (brakes > 0) parts += "$brakes harsh brake" + (if (brakes == 1) "" else "s")
            if (accels > 0) parts += "$accels hard acceleration" + (if (accels == 1) "" else "s")
            if (corners > 0) parts += "$corners hard corner" + (if (corners == 1) "" else "s")
        }
        return parts.joinToString(" · ")
    }

    companion object {
        val EMPTY = TripSpeed(emptyList(), emptyList())
    }
}

// ---- Tuning ---------------------------------------------------------------------------------------
// GPS speed is noisy (≈ ±0.5 m/s per reading; this dashcam logs RMC at 2 Hz), so thresholds are applied
// to smoothed speed and need both a sustained acceleration and a real change in speed before flagging.
// All windows are in time, not sample counts, so 1 Hz and 2 Hz logs behave the same.

/** speedAt() returns null when the nearest sample is further away than this. */
private const val NEAR_SAMPLE_MS = 3_000L

/** Consecutive samples further apart than this are a gap: no smoothing or acceleration across it. */
private const val MAX_GAP_MS = 3_000L

/** Smoothing: centred moving average over samples within ±0.75 s (≈1.5 s window; 3 samples at 2 Hz). */
private const val SMOOTH_HALF_WINDOW_MS = 750L

/** Smoothed speeds below this are treated as stopped (GPS jitter while parked). */
private const val MIN_MOVING_MPS = 1.0

/** Harsh braking: deceleration of at least 3.0 m/s² (≈0.3 g) ... */
private const val HARSH_BRAKE_MPS2 = 3.0

/** Hard acceleration: at least 2.7 m/s² (≈0.28 g; 0–60 mph in about 10 s) ... */
private const val HARD_ACCEL_MPS2 = 2.7

/** ... held for at least 1 s of time (summed interval durations, whatever the sample rate) ... */
private const val MIN_SUSTAIN_MS = 1_000L

/** ... (allowing a little GPS timestamp jitter) ... */
private const val SUSTAIN_TOLERANCE_MS = 100L

/** ... and the whole manoeuvre changes speed by at least 4 m/s (≈9 mph). */
private const val MIN_SPEED_CHANGE_MPS = 4.0

/**
 * An event's extent is the whole run of same-direction acceleration of at least this much around the
 * harsh part, so [DrivingEvent.fromMps]/[DrivingEvent.toMps] describe the full manoeuvre (e.g. 30 → 0 mph).
 */
private const val EXTEND_MPS2 = 0.5

/**
 * Finds harsh braking and hard acceleration in [samples] (sorted by time).
 * Speed is smoothed with a centred moving average over ±0.75 s, acceleration is taken between consecutive
 * samples (not across gaps > 3 s), and a run of same-direction acceleration becomes an event when it
 * contains ≥ 1 s at or above the threshold and changes speed by ≥ 4 m/s.
 */
fun detectEvents(samples: List<SpeedSample>): List<DrivingEvent> {
    val n = samples.size
    if (n < 2) return emptyList()
    val t = LongArray(n) { samples[it].tMs }

    fun linked(i: Int): Boolean { // sample i and i+1 are close enough to compare
        val dt = t[i + 1] - t[i]
        return dt in 1..MAX_GAP_MS
    }

    val v = smoothedSpeeds(samples)

    // Acceleration of interval i (sample i → i+1), or NaN across a gap.
    val acc = DoubleArray(n - 1) { i ->
        if (linked(i)) (v[i + 1] - v[i]) / ((t[i + 1] - t[i]) / 1000.0) else Double.NaN
    }
    fun direction(i: Int): Int {
        val a = acc[i]
        return when {
            a.isNaN() -> 0
            a >= EXTEND_MPS2 -> 1
            a <= -EXTEND_MPS2 -> -1
            else -> 0
        }
    }

    val events = mutableListOf<DrivingEvent>()
    var i = 0
    while (i < n - 1) {
        val dir = direction(i)
        if (dir == 0) { i++; continue }
        var j = i
        while (j + 1 < n - 1 && direction(j + 1) == dir) j++
        // Run of intervals i..j (samples i..j+1), all accelerating in direction dir.
        val threshold = if (dir < 0) HARSH_BRAKE_MPS2 else HARD_ACCEL_MPS2
        var longest = 0L
        var current = 0L
        var peak = 0.0
        for (k in i..j) {
            val mag = abs(acc[k])
            if (mag > peak) peak = mag
            if (mag >= threshold) {
                current += t[k + 1] - t[k]
                if (current > longest) longest = current
            } else {
                current = 0L
            }
        }
        val change = abs(v[j + 1] - v[i])
        if (longest >= MIN_SUSTAIN_MS - SUSTAIN_TOLERANCE_MS && change >= MIN_SPEED_CHANGE_MPS) {
            events += DrivingEvent(
                kind = if (dir < 0) EventKind.HARSH_BRAKING else EventKind.HARD_ACCELERATION,
                startMs = t[i],
                endMs = t[j + 1],
                fromMps = v[i],
                toMps = v[j + 1],
                peakMps2 = peak,
            )
        }
        i = j + 1
    }
    val corners = detectCornering(samples, v)
    if (corners.isEmpty()) return events
    // Braking/acceleration keep their order; cornering is slotted in by start time (stable sort).
    return (events + corners).sortedBy { it.startMs }
}

/**
 * Speed smoothed with a centred moving average over ±[SMOOTH_HALF_WINDOW_MS], never crossing a gap > 3 s.
 * Below [MIN_MOVING_MPS] counts as stopped (0).
 */
private fun smoothedSpeeds(samples: List<SpeedSample>): DoubleArray {
    val n = samples.size
    val t = LongArray(n) { samples[it].tMs }
    fun linked(i: Int): Boolean = (t[i + 1] - t[i]) in 1..MAX_GAP_MS
    val v = DoubleArray(n)
    for (i in 0 until n) {
        var sum = samples[i].mps
        var count = 1
        var k = i - 1
        while (k >= 0 && linked(k) && t[i] - t[k] <= SMOOTH_HALF_WINDOW_MS) { sum += samples[k].mps; count++; k-- }
        k = i + 1
        while (k < n && linked(k - 1) && t[k] - t[i] <= SMOOTH_HALF_WINDOW_MS) { sum += samples[k].mps; count++; k++ }
        val avg = sum / count
        v[i] = if (avg < MIN_MOVING_MPS) 0.0 else avg
    }
    return v
}

// ---- Heading: hard cornering, turns and roundabouts -----------------------------------------------
// GPS course (RMC field 8) is only meaningful while moving: below ~3 m/s it wanders, so slow samples are
// dropped. Heading is unwrapped (359° → 0° continues to 360°), a 3-sample median removes single-reading
// glitches, then a centred average smooths it. + = clockwise = turning right.

private const val G_MPS2 = 9.81

/** Heading is ignored below this smoothed speed for cornering (GPS course is noise when slow). */
private const val CORNER_MIN_MPS = 3.0

/**
 * Hard cornering: sideways acceleration (speed × yaw rate) of at least 0.35 g ... Telematics/insurance boxes
 * typically flag harsh cornering between 0.3 and 0.4 g; 0.35 g sits in the middle, just above the 0.3 g used
 * for harsh braking (a car tolerates less sideways than forward-back before it feels rough), and a normal
 * 30 mph junction turn or roundabout lap stays well under it.
 */
private const val CORNER_MPS2 = 0.35 * G_MPS2

/** ... held for at least 1 s (like braking; [SUSTAIN_TOLERANCE_MS] allowed) ... */
private const val CORNER_SUSTAIN_MS = 1_000L

/** ... with the heading actually changing by at least this much (rejects high-speed course jitter). */
private const val CORNER_MIN_DEGREES = 10.0

/** An event's extent: the whole same-side run of sideways acceleration at least this strong. */
private const val CORNER_EXTEND_MPS2 = 1.5

/**
 * Heading smoothing half-window for cornering: ±1 s, i.e. 5 readings at 2 Hz and 3 at 1 Hz. (The HUD's G
 * circle uses ±0.75 s, which at 1 Hz is no smoothing at all; real logs alternate ±10° reading to reading on
 * a roundabout, which unsmoothed reads as a false 0.45 g.)
 */
private const val CORNER_SMOOTH_HALF_MS = 1_000L

/** For turns heading is kept down to this speed (junction turns are often taken slowly). */
private const val TURN_MIN_MPS = 2.5

/** Heading smoothing half-window for turns. */
private const val TURN_SMOOTH_HALF_MS = 1_000L

/** Stopped (slow) stretches up to this long are bridged, so a turn with a pause in it is still one turn. */
private const val TURN_BRIDGE_MS = 90_000L

/** A bridged (stopped) stretch counts as this much "moving time" at most. */
private const val TURN_BRIDGE_COUNTS_MS = 1_000L

/** Turning means a heading rate of at least this (deg/s, moving time); a 90° junction turn is ≈ 10–30 °/s. */
private const val TURN_RATE_DPS = 4.0

/** An arc extends outwards while the heading rate stays on the same side and at least this strong. */
private const val TURN_EXTEND_DPS = 1.5

/** Same-direction arcs separated by less than this (moving time) are one arc. */
private const val TURN_MERGE_GAP_MS = 2_000L

/** A left or right turn: net heading change at least this ... */
private const val TURN_MIN_DEGREES = 60.0

/** ... within this much moving time ... */
private const val TURN_MAX_MS = 15_000L

/** ... and this distance (longer sweeps are bends in the road, not turns). */
private const val TURN_MAX_M = 150.0

/** Roundabout: the clockwise lap and its left-hand entry/exit veers are at most this far apart (moving time). */
private const val RB_LINK_MS = 4_000L

/** Smallest left-hand veer on entering or leaving a roundabout. */
private const val RB_VEER_DEGREES = 15.0

/** Clockwise lap needed when there's a left veer both in and out (e.g. straight on at a small roundabout). */
private const val RB_LAP_BOTH_DEGREES = 60.0

/** Clockwise lap needed when only one left veer is seen. */
private const val RB_LAP_ONE_DEGREES = 150.0

/** Clockwise rotation this large is a roundabout even with no veers seen. */
private const val RB_LAP_ALONE_DEGREES = 240.0

/** The clockwise lap takes at most this much moving time ... */
private const val RB_MAX_MS = 25_000L

/** A roundabout's reported span includes at most this much (moving time) of the entry/exit veers. */
private const val RB_VEER_MAX_MS = 5_000L

/** ... and never faster than this round the lap (≈ 34 mph). */
private const val RB_MAX_MPS = 15.0

/** U-turn: net heading change between these ... */
private const val UTURN_MIN_DEGREES = 150.0
private const val UTURN_MAX_DEGREES = 220.0

/** ... within this distance ... */
private const val UTURN_MAX_M = 80.0

/** ... at no more than this speed (≈ 18 mph). */
private const val UTURN_MAX_MPS = 8.0

/** Entry/exit speed is taken this long before the start / after the end. */
private const val TURN_ENTRY_EXIT_MS = 3_000L

/** Wraps a heading difference into -180..180. */
private fun wrapDegrees(d: Double): Double {
    var x = d % 360.0
    if (x > 180.0) x -= 360.0 else if (x < -180.0) x += 360.0
    return x
}

/**
 * A stretch of trip where heading is usable: [idx] are sample indices, [t] their times, [mt] a "moving
 * clock" (bridged slow stretches count at most [TURN_BRIDGE_COUNTS_MS]), [h] the smoothed unwrapped heading
 * in degrees, [hm] the unwrapped heading as logged (sharp, for measuring how far a turn went: a median
 * or average would shave the ends off short veers at 1 Hz), [v] smoothed speed and [d] distance in metres from the trip start.
 */
private class HeadingTrack(
    val idx: IntArray,
    val t: LongArray,
    val mt: LongArray,
    val h: DoubleArray,
    val hm: DoubleArray,
    val v: DoubleArray,
    val d: DoubleArray,
) {
    val size: Int get() = idx.size
}

/**
 * Splits the trip into [HeadingTrack]s. Samples are used when their course is known and smoothed speed
 * is at least [minMps]. A GPS gap > 3 s always starts a new track; slow stretches up to [bridgeMs] are
 * bridged (the heading is unwrapped straight across them).
 */
private fun headingTracks(
    samples: List<SpeedSample>,
    v: DoubleArray,
    minMps: Double,
    bridgeMs: Long,
    smoothHalfMs: Long,
): List<HeadingTrack> {
    val n = samples.size
    val dist = DoubleArray(n)
    for (i in 1 until n) {
        val dt = samples[i].tMs - samples[i - 1].tMs
        dist[i] = dist[i - 1] + if (dt in 1..MAX_GAP_MS) dt / 1000.0 * (v[i] + v[i - 1]) / 2.0 else 0.0
    }
    val tracks = mutableListOf<HeadingTrack>()
    val cur = mutableListOf<Int>()
    val raw = mutableListOf<Double>()
    val mtList = mutableListOf<Long>()
    fun flush() {
        if (cur.size >= 3) {
            val m = cur.size
            // 3-point median of the unwrapped heading kills single-reading glitches.
            val med = DoubleArray(m) { k ->
                if (k == 0 || k == m - 1) raw[k] else {
                    val a = raw[k - 1]; val b = raw[k]; val c = raw[k + 1]
                    maxOf(minOf(a, b), minOf(maxOf(a, b), c))
                }
            }
            val mt = mtList.toLongArray()
            val h = DoubleArray(m) { k ->
                var sum = med[k]; var c = 1
                var j = k - 1
                while (j >= 0 && mt[k] - mt[j] <= smoothHalfMs) { sum += med[j]; c++; j-- }
                j = k + 1
                while (j < m && mt[j] - mt[k] <= smoothHalfMs) { sum += med[j]; c++; j++ }
                sum / c
            }
            val idx = cur.toIntArray()
            tracks += HeadingTrack(
                idx = idx,
                t = LongArray(m) { samples[idx[it]].tMs },
                mt = mt,
                h = h,
                hm = raw.toDoubleArray(),
                v = DoubleArray(m) { v[idx[it]] },
                d = DoubleArray(m) { dist[idx[it]] },
            )
        }
        cur.clear(); raw.clear(); mtList.clear()
    }
    var gapSinceLast = false
    for (i in 0 until n) {
        if (i > 0 && (samples[i].tMs - samples[i - 1].tMs) !in 1..MAX_GAP_MS) gapSinceLast = true
        val c = samples[i].course
        if (c.isNaN() || v[i] < minMps) continue
        val last = cur.lastOrNull()
        if (last != null) {
            val dt = samples[i].tMs - samples[last].tMs
            if (gapSinceLast || dt > bridgeMs) flush()
        }
        gapSinceLast = false
        val prev = cur.lastOrNull()
        if (prev == null) {
            cur += i; raw += c; mtList += 0L
        } else {
            val dt = samples[i].tMs - samples[prev].tMs
            val bridged = i - prev > 1
            cur += i
            raw += raw.last() + wrapDegrees(c - samples[prev].course)
            mtList += mtList.last() + if (bridged) minOf(dt, TURN_BRIDGE_COUNTS_MS) else dt
        }
    }
    flush()
    return tracks
}

/**
 * Hard cornering from the GPS heading: sideways acceleration = speed × yaw rate, per interval between
 * consecutive usable samples (no bridging). A same-side run of ≥ [CORNER_EXTEND_MPS2] becomes an event when
 * it holds ≥ [CORNER_MPS2] for ≥ 1 s and turns the car by ≥ [CORNER_MIN_DEGREES]. [v] is [smoothedSpeeds].
 */
private fun detectCornering(samples: List<SpeedSample>, v: DoubleArray): List<DrivingEvent> {
    val out = mutableListOf<DrivingEvent>()
    for (tr in headingTracks(samples, v, CORNER_MIN_MPS, MAX_GAP_MS, CORNER_SMOOTH_HALF_MS)) {
        val m = tr.size
        // Sideways acceleration of interval k (point k → k+1); NaN where the points weren't adjacent samples.
        val lat = DoubleArray(m - 1) { k ->
            if (tr.idx[k + 1] - tr.idx[k] != 1) Double.NaN else {
                val dt = (tr.t[k + 1] - tr.t[k]) / 1000.0
                val yaw = Math.toRadians(tr.h[k + 1] - tr.h[k]) / dt
                yaw * (tr.v[k] + tr.v[k + 1]) / 2.0
            }
        }
        fun side(k: Int): Int {
            val a = lat[k]
            return when {
                a.isNaN() -> 0
                a >= CORNER_EXTEND_MPS2 -> 1
                a <= -CORNER_EXTEND_MPS2 -> -1
                else -> 0
            }
        }
        var i = 0
        while (i < m - 1) {
            val s = side(i)
            if (s == 0) { i++; continue }
            var j = i
            while (j + 1 < m - 1 && side(j + 1) == s) j++
            var longest = 0L
            var current = 0L
            var peak = 0.0
            for (k in i..j) {
                val mag = abs(lat[k])
                if (mag > peak) peak = mag
                if (mag >= CORNER_MPS2) {
                    current += tr.t[k + 1] - tr.t[k]
                    if (current > longest) longest = current
                } else {
                    current = 0L
                }
            }
            val swept = abs(tr.h[j + 1] - tr.h[i])
            if (longest >= CORNER_SUSTAIN_MS - SUSTAIN_TOLERANCE_MS && swept >= CORNER_MIN_DEGREES) {
                out += DrivingEvent(
                    kind = EventKind.HARD_CORNERING,
                    startMs = tr.t[i],
                    endMs = tr.t[j + 1],
                    fromMps = tr.v[i],
                    toMps = tr.v[j + 1],
                    peakMps2 = peak,
                )
            }
            i = j + 1
        }
    }
    return out
}

/** A same-direction stretch of turning within one [HeadingTrack]: points [a]..[b]. */
private class Arc(val a: Int, val b: Int, val net: Double)

/**
 * Finds left/right turns, roundabouts and U-turns in [samples] (sorted by time) from the GPS heading.
 *
 * Heading (smoothed, unwrapped, only while moving ≥ 2.5 m/s, bridging stops) is split into arcs of
 * same-direction turning (≥ 4 °/s, extended while ≥ 1.5 °/s). Then, in order:
 *  - Roundabout (UK, driven clockwise): a clockwise lap arc with a left-hand veer just before and/or after
 *    (lap ≥ 60° with both veers, ≥ 150° with one, or ≥ 240° alone), lap within 25 s, never above 15 m/s.
 *  - U-turn: 150–220° net within 80 m at ≤ 8 m/s.
 *  - Left/right turn: ≥ 60° net within 15 s of moving time and 150 m.
 * Gentler or longer sweeps (bends in the road) aren't reported.
 */
fun detectTurns(samples: List<SpeedSample>): List<Turn> {
    if (samples.size < 3) return emptyList()
    val v = smoothedSpeeds(samples)
    val t = LongArray(samples.size) { samples[it].tMs }

    // Smoothed speed at trip time [ms], from the nearest samples (within 3 s), else null.
    fun speedNear(ms: Long): Double? {
        var lo = 0
        var hi = t.size - 1
        if (ms <= t[0]) return if (t[0] - ms <= NEAR_SAMPLE_MS) v[0] else null
        if (ms >= t[hi]) return if (ms - t[hi] <= NEAR_SAMPLE_MS) v[hi] else null
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (t[mid] <= ms) lo = mid else hi = mid
        }
        val da = ms - t[lo]
        val db = t[hi] - ms
        if (da > NEAR_SAMPLE_MS && db > NEAR_SAMPLE_MS) return null
        if (t[hi] - t[lo] > 2 * NEAR_SAMPLE_MS) return if (da <= db) v[lo] else v[hi]
        return v[lo] + (v[hi] - v[lo]) * (da.toDouble() / (t[hi] - t[lo]))
    }

    val turns = mutableListOf<Turn>()
    for (tr in headingTracks(samples, v, TURN_MIN_MPS, TURN_BRIDGE_MS, TURN_SMOOTH_HALF_MS)) {
        val m = tr.size
        // Heading rate at each point (deg/s of moving time), central difference.
        val rate = DoubleArray(m) { k ->
            val a = maxOf(0, k - 1)
            val b = minOf(m - 1, k + 1)
            val dt = (tr.mt[b] - tr.mt[a]) / 1000.0
            if (dt <= 0) 0.0 else (tr.h[b] - tr.h[a]) / dt
        }
        fun sideOf(k: Int, min: Double): Int = when {
            rate[k] >= min -> 1
            rate[k] <= -min -> -1
            else -> 0
        }
        // Arcs: runs of strong same-side turning, extended through weaker same-side turning.
        val raw = mutableListOf<IntArray>() // [a, b, side]
        var k = 0
        while (k < m) {
            val s = sideOf(k, TURN_RATE_DPS)
            if (s == 0) { k++; continue }
            var b = k
            while (b + 1 < m && sideOf(b + 1, TURN_RATE_DPS) == s) b++
            var a = k
            while (a - 1 >= 0 && sideOf(a - 1, TURN_EXTEND_DPS) == s) a--
            while (b + 1 < m && sideOf(b + 1, TURN_EXTEND_DPS) == s) b++
            val last = raw.lastOrNull()
            if (last != null && a <= last[1]) {
                // Overlaps the previous arc (same side, joined through weak turning): merge.
                last[1] = maxOf(last[1], b)
            } else {
                raw += intArrayOf(a, b, s)
            }
            k = b + 1
        }
        // Merge same-side arcs separated by a short pause in turning.
        val merged = mutableListOf<IntArray>()
        for (r in raw) {
            val last = merged.lastOrNull()
            if (last != null && last[2] == r[2] && tr.mt[r[0]] - tr.mt[last[1]] <= TURN_MERGE_GAP_MS) {
                last[1] = r[1]
            } else {
                merged += r.copyOf()
            }
        }
        // Net change measured from the point before the arc to the point after, so the whole sweep counts.
        val arcs = merged.map { r ->
            val a = maxOf(0, r[0] - 1)
            val b = minOf(m - 1, r[1] + 1)
            Arc(a, b, tr.hm[b] - tr.hm[a])
        }

        fun maxV(a: Int, b: Int): Double { var x = 0.0; for (q in a..b) x = maxOf(x, tr.v[q]); return x }
        fun movingMs(a: Int, b: Int): Long = tr.mt[b] - tr.mt[a]
        fun meters(a: Int, b: Int): Double = tr.d[b] - tr.d[a]
        fun add(kind: TurnKind, a: Int, b: Int, degrees: Double = tr.hm[b] - tr.hm[a]) {
            val start = tr.t[a]
            val end = tr.t[b]
            var minV = Double.MAX_VALUE
            for (q in tr.idx[a]..tr.idx[b]) minV = minOf(minV, v[q])
            turns += Turn(
                kind = kind,
                startMs = start,
                endMs = end,
                entryMps = speedNear(start - TURN_ENTRY_EXIT_MS) ?: tr.v[a],
                minMps = minV,
                exitMps = speedNear(end + TURN_ENTRY_EXIT_MS) ?: tr.v[b],
                degrees = degrees,
            )
        }

        val used = BooleanArray(arcs.size)
        // 1. Roundabouts: clockwise lap with left-hand veers in/out.
        for (q in arcs.indices) {
            val lap = arcs[q]
            if (lap.net < RB_LAP_BOTH_DEGREES || used[q]) continue
            fun veer(o: Int, before: Boolean): Boolean {
                if (o !in arcs.indices || used[o]) return false
                val x = arcs[o]
                if (x.net > -RB_VEER_DEGREES) return false
                val gap = if (before) tr.mt[lap.a] - tr.mt[x.b] else tr.mt[x.a] - tr.mt[lap.b]
                return gap <= RB_LINK_MS
            }
            val vin = veer(q - 1, true)
            val vout = veer(q + 1, false)
            val isRb = (vin && vout) ||
                (lap.net >= RB_LAP_ONE_DEGREES && (vin || vout)) ||
                lap.net >= RB_LAP_ALONE_DEGREES
            if (!isRb) continue
            if (movingMs(lap.a, lap.b) > RB_MAX_MS || maxV(lap.a, lap.b) > RB_MAX_MPS) continue
            // Span: the lap plus up to 5 s of each veer (an entry veer can start well back on the approach).
            var a = if (vin) arcs[q - 1].a else lap.a
            while (a < lap.a && tr.mt[lap.a] - tr.mt[a] > RB_VEER_MAX_MS) a++
            var b = if (vout) arcs[q + 1].b else lap.b
            while (b > lap.b && tr.mt[b] - tr.mt[lap.b] > RB_VEER_MAX_MS) b--
            used[q] = true
            if (vin) used[q - 1] = true
            if (vout) used[q + 1] = true
            // Exit direction from the whole manoeuvre (untrimmed veers): approach heading → leaving heading.
            val fullA = if (vin) arcs[q - 1].a else lap.a
            val fullB = if (vout) arcs[q + 1].b else lap.b
            add(TurnKind.ROUNDABOUT, a, b, tr.hm[fullB] - tr.hm[fullA])
        }
        // 2. U-turns and 3. left/right turns from the remaining arcs.
        for (q in arcs.indices) {
            if (used[q]) continue
            val x = arcs[q]
            val deg = abs(x.net)
            if (deg < TURN_MIN_DEGREES) continue
            val dist = meters(x.a, x.b)
            val kind = when {
                deg in UTURN_MIN_DEGREES..UTURN_MAX_DEGREES && dist <= UTURN_MAX_M &&
                    maxV(x.a, x.b) <= UTURN_MAX_MPS -> TurnKind.U_TURN
                movingMs(x.a, x.b) > TURN_MAX_MS || dist > TURN_MAX_M -> null
                x.net > 0 -> TurnKind.RIGHT
                else -> TurnKind.LEFT
            } ?: continue
            used[q] = true
            add(kind, x.a, x.b)
        }
    }
    // Never report two overlapping moments: keep the earlier (arcs are disjoint, so this is a safety net).
    val sorted = turns.sortedBy { it.startMs }
    val out = mutableListOf<Turn>()
    for (x in sorted) {
        val last = out.lastOrNull()
        if (last != null && x.startMs < last.endMs) {
            val rank = { k: TurnKind -> when (k) { TurnKind.ROUNDABOUT -> 3; TurnKind.U_TURN -> 2; else -> 1 } }
            if (rank(x.kind) > rank(last.kind)) out[out.size - 1] = x
        } else {
            out += x
        }
    }
    return out
}

/** Max of the 3-sample running median, so one bad GPS reading can't set the top speed. */
private fun robustMax(samples: List<SpeedSample>): Double {
    if (samples.isEmpty()) return 0.0
    if (samples.size < 3) return samples.maxOf { it.mps }
    var best = 0.0
    for (i in 1 until samples.size - 1) {
        val a = samples[i - 1].mps
        val b = samples[i].mps
        val c = samples[i + 1].mps
        val median = maxOf(minOf(a, b), minOf(maxOf(a, b), c))
        if (median > best) best = median
    }
    return best
}

// ---- NMEA parsing (pure Kotlin; the card I/O lives in CardScanner.speed) -------------------------
// Real card: NMEA/NORMAL/<clip>/<clip>.NMEA, ASCII, a "$GTRIP" header then every 0.5 s $GPRMC, $GPGGA,
// $GPGSV, $GSENS (accelerometer, ignored), $JK... (ignored). No fix = "$GPRMC,,V,,,,,,,,,,N*53".

/** A speed fix from one NMEA sentence. [utcMs] is milliseconds of the UTC day (or a 1 Hz index if no time). */
internal data class NmeaFix(
    val utcMs: Long,
    val mps: Double,
    val course: Double = Double.NaN,
    val lat: Double = Double.NaN,   // decimal degrees, north positive; NaN if unknown
    val lon: Double = Double.NaN,   // decimal degrees, east positive; NaN if unknown
)

/** Fixes from one log file: RMC is preferred; VTG is the fallback when a log has no valid RMC. */
internal class NmeaParse(val rmc: List<NmeaFix>, val vtg: List<NmeaFix>)

private const val KNOT_MPS = 0.514444
private const val MAX_PLAUSIBLE_MPS = 90.0 // ≈200 mph; anything faster is garbage
private const val DAY_MS = 86_400_000L

/** Ignore log lines that put a sample more than this after the clip's first fix. */
private const val MAX_CLIP_LOG_MS = 10 * 60_000L

/** Parses NMEA 0183 text. Garbage lines, bad checksums and no-fix sentences are skipped. */
internal fun parseNmea(lines: Sequence<String>): NmeaParse {
    val rmc = mutableListOf<NmeaFix>()
    val vtg = mutableListOf<NmeaFix>()
    var lastTime: Long? = null
    var vtgIndex = 0L
    for (line in lines) {
        // A line may hold several sentences if the logger skipped newlines.
        for (chunk in line.split('$')) {
            val fields = sentenceFields(chunk) ?: continue
            val type = fields[0].uppercase()
            if (type.length < 3) continue
            when (type.takeLast(3)) {
                "RMC" -> {
                    val time = fields.getOrNull(1)?.let(::parseUtcMs) ?: continue
                    lastTime = time
                    if (fields.getOrNull(2)?.trim()?.uppercase() != "A") continue
                    // NMEA 2.3+ mode indicator: N = data not valid.
                    if (fields.getOrNull(12)?.trim()?.uppercase()?.startsWith("N") == true) continue
                    val knots = fields.getOrNull(7)?.trim()?.toDoubleOrNull() ?: continue
                    val mps = knots * KNOT_MPS
                    if (mps < 0 || mps > MAX_PLAUSIBLE_MPS) continue
                    val course = fields.getOrNull(8)?.trim()?.toDoubleOrNull()?.takeIf { it in 0.0..360.0 } ?: Double.NaN
                    val lat = nmeaDegrees(fields.getOrNull(3), fields.getOrNull(4), "N", "S", 90.0)
                    val lon = nmeaDegrees(fields.getOrNull(5), fields.getOrNull(6), "E", "W", 180.0)
                    rmc += NmeaFix(time, mps, course, lat, lon)
                }
                "GGA", "GLL", "ZDA" -> {
                    // Only used to time VTG sentences, which carry no time of their own.
                    val idx = if (type.endsWith("GLL")) 5 else 1
                    fields.getOrNull(idx)?.let(::parseUtcMs)?.let { lastTime = it }
                }
                "VTG" -> {
                    if (fields.getOrNull(9)?.trim()?.uppercase()?.startsWith("N") == true) continue
                    val kmh = fields.getOrNull(7)?.trim()?.toDoubleOrNull() ?: continue
                    val mps = kmh / 3.6
                    if (mps < 0 || mps > MAX_PLAUSIBLE_MPS) continue
                    vtg += NmeaFix(lastTime ?: (vtgIndex * 1000L), mps)
                    vtgIndex++
                }
            }
        }
    }
    return NmeaParse(rmc, vtg)
}

/** Splits one sentence (text after '$') into fields, or null if it is garbage or its checksum is wrong. */
private fun sentenceFields(chunk: String): List<String>? {
    val s = chunk.trim()
    if (s.length < 6) return null
    val star = s.indexOf('*')
    val body = if (star >= 0) s.substring(0, star) else s
    if (star >= 0 && s.length >= star + 3) {
        val expected = s.substring(star + 1, star + 3).toIntOrNull(16)
        if (expected != null) {
            var sum = 0
            for (ch in body) sum = sum xor ch.code
            if ((sum and 0xFF) != expected) return null
        }
    }
    val fields = body.split(',')
    if (fields.size < 2) return null
    val talker = fields[0]
    if (talker.length !in 3..6 || !talker.all { it.isLetterOrDigit() }) return null
    return fields
}

/** NMEA "ddmm.mmmm" / "dddmm.mmmm" plus hemisphere → decimal degrees, or NaN. */
internal fun nmeaDegrees(value: String?, hemi: String?, pos: String, neg: String, max: Double): Double {
    val v = value?.trim()?.toDoubleOrNull() ?: return Double.NaN
    val deg = kotlin.math.floor(v / 100)
    val d = deg + (v - deg * 100) / 60.0
    if (d > max) return Double.NaN
    return when (hemi?.trim()?.uppercase()) { pos -> d; neg -> -d; else -> Double.NaN }
}

/** "hhmmss" or "hhmmss.sss" → ms of day, or null. */
private fun parseUtcMs(field: String): Long? {
    val f = field.trim()
    if (f.length < 6) return null
    val h = f.substring(0, 2).toIntOrNull() ?: return null
    val m = f.substring(2, 4).toIntOrNull() ?: return null
    val sec = f.substring(4).toDoubleOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59 || sec < 0 || sec >= 61) return null
    return (h * 3_600_000L) + (m * 60_000L) + (sec * 1000).roundToInt()
}

/**
 * Turns one clip's fixes into trip-relative samples: [offsetMs] (the clip's offset in the trip) plus the
 * time since the clip log's first fix, with midnight wrap handled. Sorted by time.
 */
internal fun fixesToSamples(fixes: List<NmeaFix>, offsetMs: Long): List<SpeedSample> {
    if (fixes.isEmpty()) return emptyList()
    val first = fixes.first().utcMs
    val rel = fixes.map { f ->
        var d = f.utcMs - first
        if (d < -DAY_MS / 2) d += DAY_MS else if (d > DAY_MS / 2) d -= DAY_MS
        d to f
    }
    val min = rel.minOf { it.first }
    return rel.asSequence()
        .map { (d, f) -> d - min to f }
        .filter { it.first in 0..MAX_CLIP_LOG_MS }
        .map { (d, f) -> SpeedSample(offsetMs + d, f.mps, f.course, f.lat, f.lon) }
        .sortedBy { it.tMs }
        .toList()
}

/** Joins per-clip sample lists (in clip order), keeping only strictly increasing times. */
internal fun mergeClipSamples(perClip: List<List<SpeedSample>>): List<SpeedSample> {
    val out = ArrayList<SpeedSample>()
    for (list in perClip) for (s in list) {
        if (out.isEmpty() || s.tMs > out[out.size - 1].tMs) out += s
    }
    return out
}

/**
 * Self-check with synthetic 2 Hz data (like the real dashcam), runnable without Android: cruise at
 * 13 m/s, brake to 0 over 3 s, stop, accelerate 0 → 12 m/s over 4 s, cruise. Expects exactly 1 harsh
 * brake and 1 hard acceleration, plus a round trip through the NMEA parser (2 Hz, crossing midnight,
 * with a no-fix line, a bad checksum and garbage that must all be ignored).
 */
internal fun selfTestSpeed(): String {
    // Speed as a function of time in seconds.
    fun speedAt(s: Double): Double = when {
        s <= 10.0 -> 13.0                               // cruise
        s <= 13.0 -> 13.0 * (13.0 - s) / 3.0            // brake 13 → 0 over 3 s (≈4.3 m/s²)
        s <= 18.0 -> 0.0                                // stopped
        s <= 22.0 -> 3.0 * (s - 18.0)                   // accelerate 0 → 12 over 4 s (3 m/s²)
        else -> 12.0                                    // cruise
    }
    val samples = (0..64).map { k -> SpeedSample(k * 500L, speedAt(k * 0.5)) } // 0..32 s at 2 Hz
    val events = detectEvents(samples)
    val trip = TripSpeed(samples, events)
    val brakes = events.count { it.kind == EventKind.HARSH_BRAKING }
    val accels = events.count { it.kind == EventKind.HARD_ACCELERATION }

    // NMEA round trip: RMC sentences with valid checksums at 2 Hz, crossing midnight.
    fun withChecksum(body: String): String {
        var sum = 0
        for (ch in body) sum = sum xor ch.code
        return "$" + body + "*" + "%02X".format(sum)
    }
    val stamps = listOf("235959.20", "235959.70", "000000.20", "000000.70")
    val lines = listOf("\$GTRIP,1234ABCD,2") + stamps.mapIndexed { k, hms ->
        withChecksum("GPRMC,$hms,A,5130.000000,N,00010.000000,W,${10 + k}.0,318.3,271226,3.7,W,A")
    } + listOf(
        "\$GSENS,-2.949,0.454,10.275",
        "garbage line",
        "\$GPRMC,,V,,,,,,,,,,N*53",
        "\$GPRMC,000003.00,A,1,N,1,W,5.0,0,271226,,,A*00", // bad checksum
    )
    val parsed = parseNmea(lines.asSequence())
    val nmeaSamples = fixesToSamples(parsed.rmc, 60_000L)
    val nmeaOk = nmeaSamples.map { it.tMs } == listOf(60_000L, 60_500L, 61_000L, 61_500L) &&
        abs(nmeaSamples[0].mps - 10 * KNOT_MPS) < 1e-6

    val ok = brakes == 1 && accels == 1 && nmeaOk
    return buildString {
        append(if (ok) "PASS: " else "FAIL: ")
        append("$brakes harsh brake(s), $accels hard acceleration(s), NMEA ${if (nmeaOk) "ok" else "wrong: $nmeaSamples"}. ")
        append(trip.summary(SpeedUnit.MPH))
        for (e in events) {
            append("\n  ${e.kind.label} ${e.startMs / 1000.0}–${e.endMs / 1000.0} s: ")
            append("${SpeedUnit.MPH.format(e.fromMps)} → ${SpeedUnit.MPH.format(e.toMps)}, peak ${"%.1f".format(e.peakMps2)} m/s²")
        }
    }
}

/**
 * Self-check for [detectTurns] and hard cornering with made-up drives (no real data). Null = pass, else
 * what went wrong. Covers a left turn, a right turn, a roundabout taking the right exit, one going straight
 * on, a slow U-turn, a straight road with GPS heading jitter (must find nothing), a hard corner, the
 * 359° → 0° wrap, and the same drive logged at 1 Hz instead of 2 Hz.
 */
internal fun selfTestTurns(): String? {
    // One leg of a made-up drive: over [secs], speed goes linearly to [toMps] and heading turns by [turnDeg].
    data class Leg(val secs: Double, val toMps: Double, val turnDeg: Double = 0.0)

    fun drive(legs: List<Leg>, hz: Int, startMps: Double, startDeg: Double, jitterDeg: Double): List<SpeedSample> {
        var seed = 12345L
        fun noise(): Double { // deterministic, -1..1
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            return ((seed ushr 11).toDouble() / (1L shl 53).toDouble()) * 2.0 - 1.0
        }
        val out = mutableListOf<SpeedSample>()
        val step = 1.0 / hz
        var tS = 0.0
        var legStart = 0.0
        var v0 = startMps
        var h0 = startDeg
        for (leg in legs) {
            while (tS < legStart + leg.secs - 1e-9) {
                val f = (tS - legStart) / leg.secs
                val v = v0 + (leg.toMps - v0) * f
                var h = (h0 + leg.turnDeg * f + jitterDeg * noise()) % 360.0
                if (h < 0) h += 360.0
                out += SpeedSample((tS * 1000).roundToInt().toLong(), maxOf(0.0, v + 0.1 * noise()), h)
                tS += step
            }
            legStart += leg.secs
            v0 = leg.toMps
            h0 += leg.turnDeg
        }
        return out
    }

    fun straight(s: Double, v: Double) = Leg(s, v)
    val left = listOf(Leg(4.0, 5.0), Leg(5.0, 5.0, -90.0), Leg(5.0, 10.0))
    val right = listOf(Leg(4.0, 5.0), Leg(5.0, 5.0, 90.0), Leg(5.0, 10.0))
    val rbRight = listOf(Leg(3.0, 7.0), Leg(2.0, 7.0, -40.0), Leg(8.0, 7.0, 170.0), Leg(2.0, 7.0, -40.0), Leg(4.0, 10.0))
    val rbAhead = listOf(Leg(3.0, 7.0), Leg(2.0, 7.0, -45.0), Leg(5.0, 7.0, 90.0), Leg(2.0, 7.0, -45.0), Leg(4.0, 10.0))
    val uTurn = listOf(Leg(5.0, 4.0), Leg(8.0, 4.0, 180.0), Leg(5.0, 10.0))
    val legs = listOf(straight(10.0, 10.0)) + left + straight(15.0, 10.0) + right + straight(15.0, 10.0) +
        rbRight + straight(15.0, 10.0) + rbAhead + straight(15.0, 10.0) + uTurn + straight(10.0, 10.0)
    val want = listOf(TurnKind.LEFT, TurnKind.RIGHT, TurnKind.ROUNDABOUT, TurnKind.ROUNDABOUT, TurnKind.U_TURN)

    val problems = mutableListOf<String>()
    fun describe(ts: List<Turn>) = ts.joinToString { "${it.kind} ${it.startMs / 1000}-${it.endMs / 1000}s ${it.degrees.roundToInt()}°" }
    // Start heading 350° so the drive crosses 359 → 0 straight away.
    for (hz in listOf(2, 1)) {
        val s = drive(legs, hz, 10.0, 350.0, 2.0)
        val turns = detectTurns(s)
        if (turns.map { it.kind } != want) problems += "$hz Hz: wanted $want, got ${describe(turns)}"
        val rb = turns.filter { it.kind == TurnKind.ROUNDABOUT }
        if (rb.size == 2 && (abs(rb[0].degrees - 90) > 25 || abs(rb[1].degrees) > 25)) {
            problems += "$hz Hz: roundabout exits wrong: ${describe(rb)}"
        }
        turns.firstOrNull()?.let {
            if (abs(it.entryMps - 10.0) > 2.5 || abs(it.minMps - 5.0) > 1.0) {
                problems += "$hz Hz: left turn speeds in/min ${it.entryMps}/${it.minMps}"
            }
        }
        val corners = detectEvents(s).count { it.kind == EventKind.HARD_CORNERING }
        if (corners != 0) problems += "$hz Hz: $corners hard cornering on a gentle drive"
    }
    // Straight road, 12 m/s, ±4° heading jitter: nothing at all.
    for (hz in listOf(2, 1)) {
        val s = drive(listOf(straight(60.0, 12.0)), hz, 12.0, 0.0, 4.0)
        val turns = detectTurns(s)
        val ev = detectEvents(s)
        if (turns.isNotEmpty() || ev.isNotEmpty()) problems += "$hz Hz straight: ${describe(turns)} $ev"
    }
    // Hard corner: 90° right in 3 s at 13 m/s (≈ 0.7 g): one hard cornering event, and still a right turn.
    for (hz in listOf(2, 1)) {
        val s = drive(listOf(straight(10.0, 13.0), Leg(3.0, 13.0, 90.0), straight(10.0, 13.0)), hz, 13.0, 0.0, 1.0)
        val ev = detectEvents(s).filter { it.kind == EventKind.HARD_CORNERING }
        val turns = detectTurns(s)
        if (ev.size != 1 || ev[0].peakMps2 < 0.35 * G_MPS2) problems += "$hz Hz hard corner: $ev"
        if (turns.map { it.kind } != listOf(TurnKind.RIGHT)) problems += "$hz Hz hard corner turns: ${describe(turns)}"
    }
    // Braking/acceleration results unchanged by heading (selfTestSpeed's drive has no course at all).
    if (!selfTestSpeed().startsWith("PASS")) problems += "selfTestSpeed: ${selfTestSpeed()}"
    return if (problems.isEmpty()) null else problems.joinToString("\n")
}
