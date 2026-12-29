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
}

/**
 * A harsh braking or hard acceleration moment. Times are from the trip's start; speeds are smoothed;
 * [peakMps2] is the strongest (smoothed) acceleration in the event, as a positive number.
 */
data class DrivingEvent(
    val kind: EventKind,
    val startMs: Long,
    val endMs: Long,
    val fromMps: Double,
    val toMps: Double,
    val peakMps2: Double,
)

/** GPS speed for a whole trip plus the driving events found in it. Samples are sorted, strictly increasing in time. */
data class TripSpeed(val samples: List<SpeedSample>, val events: List<DrivingEvent>) {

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

    /** e.g. "Top 43 mph · 2 harsh brakes · 1 hard acceleration" or "Top 43 mph · smooth driving". */
    fun summary(unit: SpeedUnit): String {
        if (!hasData) return "No GPS data"
        val brakes = events.count { it.kind == EventKind.HARSH_BRAKING }
        val accels = events.count { it.kind == EventKind.HARD_ACCELERATION }
        val parts = mutableListOf("Top ${unit.format(maxMps)}")
        if (brakes == 0 && accels == 0) {
            parts += "smooth driving"
        } else {
            if (brakes > 0) parts += "$brakes harsh brake" + (if (brakes == 1) "" else "s")
            if (accels > 0) parts += "$accels hard acceleration" + (if (accels == 1) "" else "s")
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

    // Centred moving average over ±SMOOTH_HALF_WINDOW_MS, never crossing a gap.
    // Below MIN_MOVING_MPS counts as stopped.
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
    return events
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
