package com.dashcam.stitcher

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.SpeedParameters
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.SpeedProviderUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import kotlin.math.abs
import kotlin.math.floor

/** How fast the finished video plays, over time. */
enum class SpeedMode(val label: String) {
    NORMAL("Normal speed"),
    QUIET_FAST("Speed up quiet parts"),
    HIGHLIGHTS("Highlights reel"),
}

/** A plan: constant-rate stretches covering trip time, in trip ms. [rate] = trip ms shown per output ms. */
data class SpeedStretch(val tripStartMs: Long, val tripEndMs: Long, val rate: Float)

/**
 * Variable playback speed for exports (Media3 1.11.2 `EditedMediaItem.Builder.setSpeed(SpeedProvider)`).
 *
 * How Media3 applies it (checked in the 1.11.2 bytecode):
 *  - Video: `ExoPlayerAssetLoader` wraps the item's source in `SpeedChangingMediaSource(source, speedProvider,
 *    clippingConfiguration)`, which maps period time `t` to `clipStart + mapper.getAdjustedTimeUs(t - clipStart)`.
 *    So SpeedProvider time is **media time relative to the clip's start position, in input (pre-speed) µs**.
 *  - Audio: `Transformer.maybeAddSpeedChangingEffects` adds `SpeedChangingAudioProcessor(speedProvider, true,
 *    speedParameters.shouldMaintainPitch)` to the item's pre-processing audio, so audio and video use one provider.
 *  - The item's length in the sequence is `SpeedProviderUtil.getDurationAfterSpeedProviderApplied(provider, clippedDuration)`
 *    (`EditedMediaItem.getPresentationDurationUs`), so later items, other sequences and composition-level effects
 *    (Presentation, OverlayEffect) all see output (post-speed) timestamps.
 *  - Only the ExoPlayer asset loader honours it: an image item ignores it, so a still is just given the output length.
 *  - `setSpeed` can't be combined with SpeedChangeEffect/TimestampAdjustment in the same item (checkState), not
 *    allowed on gap items, and `Transformer.resume(...)` rejects compositions with speed changes.
 *  - With more than one item or sequence, `TransformerUtil.shouldTranscodeAudio/Video` returns `!composition.transmuxX`
 *    before looking at the speed, so **transmux must be off** or that track is copied at 1× and drifts out of sync.
 */
@OptIn(UnstableApi::class)
object VideoSpeed {

    // Speed up quiet parts
    const val QUIET_RATE = 4f
    private const val QUIET_MIN_MPS = 17.9            // ≈ 40 mph
    private const val QUIET_SPREAD_MPS = 7.15          // ±8 mph → max − min ≤ 16 mph
    private const val QUIET_WINDOW_HALF_MS = 10_000L   // 20 s window
    private const val QUIET_CLEAR_MS = 10_000L         // no events / keep moments within ±10 s
    private const val QUIET_MIN_MS = 30_000L
    private const val MERGE_MS = 5_000L
    private const val STEP_MS = 1_000L

    // Highlights reel
    const val HIGHLIGHT_MAX_RATE = 64f
    private const val PAD_BEFORE_MS = 4_000L
    private const val PAD_AFTER_MS = 3_000L
    private const val HIGHLIGHT_JOIN_MS = 3_000L       // fast gaps shorter than this play at 1× instead

    fun plan(
        mode: SpeedMode, speed: TripSpeed?, keep: List<LongRange>, tripFromMs: Long, tripToMs: Long, targetMs: Long = 60_000,
    ): List<SpeedStretch> {
        if (tripToMs <= tripFromMs) return emptyList()
        val normal = listOf(SpeedStretch(tripFromMs, tripToMs, 1f))
        return when (mode) {
            SpeedMode.NORMAL -> normal
            SpeedMode.QUIET_FAST -> if (speed == null || !speed.hasData) normal else quietPlan(speed, keep, tripFromMs, tripToMs)
            SpeedMode.HIGHLIGHTS -> highlightsPlan(speed, keep, tripFromMs, tripToMs, targetMs.coerceAtLeast(1_000))
        }
    }

    // ---------------------------------------------------------------- quiet parts

    private fun quietPlan(speed: TripSpeed, keep: List<LongRange>, from: Long, to: Long): List<SpeedStretch> {
        val busy = speed.events.map { it.startMs..it.endMs } + keep
        val samples = speed.samples
        // Per-second quiet flags.
        val n = ((to - from + STEP_MS - 1) / STEP_MS).toInt()
        val quiet = BooleanArray(n) { i ->
            val t = from + i * STEP_MS
            if (busy.any { t >= it.first - QUIET_CLEAR_MS && t <= it.last + QUIET_CLEAR_MS }) return@BooleanArray false
            var lo = lowerBound(samples, t - QUIET_WINDOW_HALF_MS)
            var min = Double.MAX_VALUE; var max = -Double.MAX_VALUE; var count = 0
            var prevT = t - QUIET_WINDOW_HALF_MS
            while (lo < samples.size && samples[lo].tMs <= t + QUIET_WINDOW_HALF_MS) {
                val s = samples[lo]
                if (s.tMs - prevT > 3_000) return@BooleanArray false   // GPS gap: not sure, keep 1×
                prevT = s.tMs
                min = minOf(min, s.mps); max = maxOf(max, s.mps); count++; lo++
            }
            count > 0 && t + QUIET_WINDOW_HALF_MS - prevT <= 3_000 && min >= QUIET_MIN_MPS && max - min <= 2 * QUIET_SPREAD_MPS
        }
        // Runs of quiet seconds → trip ranges.
        val runs = mutableListOf<LongRange>()
        var i = 0
        while (i < n) {
            if (!quiet[i]) { i++; continue }
            var j = i
            while (j < n && quiet[j]) j++
            runs += (from + i * STEP_MS)..minOf(to, from + j * STEP_MS)
            i = j
        }
        // Smooth: close 1× gaps under 5 s, then drop quiet runs under 30 s.
        val merged = mutableListOf<LongRange>()
        for (r in runs) {
            val last = merged.lastOrNull()
            if (last != null && r.first - last.last < MERGE_MS) merged[merged.lastIndex] = last.first..r.last else merged += r
        }
        val fast = merged.filter { it.last - it.first >= QUIET_MIN_MS }
        return fill(fast, QUIET_RATE, from, to)
    }

    // ---------------------------------------------------------------- highlights

    private fun highlightsPlan(speed: TripSpeed?, keep: List<LongRange>, from: Long, to: Long, target: Long): List<SpeedStretch> {
        val total = to - from
        if (total <= target) return listOf(SpeedStretch(from, to, 1f))
        val moments = (speed?.events.orEmpty().map { it.startMs..it.endMs } + keep)
            .filter { it.last >= from && it.first <= to }
        if (moments.isEmpty()) {
            val rate = (total.toDouble() / target).toFloat().coerceIn(1f, HIGHLIGHT_MAX_RATE)
            return listOf(SpeedStretch(from, to, rate))
        }
        // Shrink the padding until the moments fit in ~2/3 of the target (rest shows the drive in between);
        // with no padding left they all stay anyway.
        var scale = 1.0
        var slow: List<LongRange>
        while (true) {
            slow = padded(moments, (PAD_BEFORE_MS * scale).toLong(), (PAD_AFTER_MS * scale).toLong(), from, to)
            if (slow.sumOf { it.last - it.first } <= target * 2 / 3 || scale <= 0.0) break
            scale = if (scale < 0.05) 0.0 else scale * 0.8
        }
        val slowMs = slow.sumOf { it.last - it.first }
        val fastMs = total - slowMs
        val budget = target - slowMs
        val rate = if (fastMs <= 0) 1f
            else if (budget <= 0) HIGHLIGHT_MAX_RATE
            else (fastMs.toDouble() / budget).toFloat().coerceIn(1f, HIGHLIGHT_MAX_RATE)
        // fill() gives slow ranges 1× and the gaps [rate]; here the slow ranges are the "1×" ones.
        val out = mutableListOf<SpeedStretch>()
        var t = from
        for (r in slow) {
            if (r.first > t) out += SpeedStretch(t, r.first, rate)
            out += SpeedStretch(r.first, r.last, 1f)
            t = r.last
        }
        if (t < to) out += SpeedStretch(t, to, rate)
        return tidy(out)
    }

    private fun padded(moments: List<LongRange>, before: Long, after: Long, from: Long, to: Long): List<LongRange> {
        val rs = moments.map { maxOf(from, it.first - before)..minOf(to, maxOf(it.last, it.first + 1) + after) }.sortedBy { it.first }
        val out = mutableListOf<LongRange>()
        for (r in rs) {
            val last = out.lastOrNull()
            if (last != null && r.first - last.last < HIGHLIGHT_JOIN_MS) out[out.lastIndex] = last.first..maxOf(last.last, r.last)
            else out += r
        }
        return out
    }

    /** [fast] ranges at [rate], the rest of [from, to) at 1×. */
    private fun fill(fast: List<LongRange>, rate: Float, from: Long, to: Long): List<SpeedStretch> {
        val out = mutableListOf<SpeedStretch>()
        var t = from
        for (r in fast.sortedBy { it.first }) {
            val a = maxOf(t, r.first); val b = minOf(to, r.last)
            if (b <= a) continue
            if (a > t) out += SpeedStretch(t, a, 1f)
            out += SpeedStretch(a, b, rate)
            t = b
        }
        if (t < to) out += SpeedStretch(t, to, 1f)
        return tidy(out)
    }

    /** Drops empty stretches and joins neighbours with the same rate. */
    private fun tidy(list: List<SpeedStretch>): List<SpeedStretch> {
        val out = mutableListOf<SpeedStretch>()
        for (s in list) {
            if (s.tripEndMs <= s.tripStartMs) continue
            val last = out.lastOrNull()
            if (last != null && last.rate == s.rate && last.tripEndMs == s.tripStartMs) out[out.lastIndex] = last.copy(tripEndMs = s.tripEndMs)
            else out += s
        }
        return out
    }

    private fun lowerBound(samples: List<SpeedSample>, tMs: Long): Int {
        var lo = 0; var hi = samples.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (samples[mid].tMs < tMs) lo = mid + 1 else hi = mid }
        return lo
    }

    /** Constant-rate parts of trip range [a, b): the plan's stretches, with anything it doesn't cover at 1×. */
    private fun parts(plan: List<SpeedStretch>, a: Long, b: Long): List<SpeedStretch> {
        val out = mutableListOf<SpeedStretch>()
        var t = a
        for (s in plan) {
            if (s.tripEndMs <= t) continue
            if (s.tripStartMs >= b) break
            if (s.tripStartMs > t) { out += SpeedStretch(t, s.tripStartMs, 1f); t = s.tripStartMs }
            val e = minOf(b, s.tripEndMs)
            out += SpeedStretch(t, e, s.rate); t = e
            if (t >= b) break
        }
        if (t < b) out += SpeedStretch(t, b, 1f)
        return tidy(out)
    }

    /** Output length of [plan] over trip range [a, b), ms. */
    fun outputMs(plan: List<SpeedStretch>, a: Long, b: Long): Long =
        parts(plan, a, b).sumOf { (it.tripEndMs - it.tripStartMs) / it.rate.toDouble() }.toLong()

    // ---------------------------------------------------------------- Media3

    /**
     * Speed for one clip whose file position 0 is trip time [clipTripStartMs] and which is clipped to
     * [[clipStartMs], [clipEndMs]) of the file ([clipEndMs] null = to the end). Null when the clip plays at 1× throughout.
     * Provider time 0 = the clip start position (see the class doc).
     */
    fun providerFor(plan: List<SpeedStretch>, clipTripStartMs: Long, clipStartMs: Long, clipEndMs: Long?): SpeedProvider? {
        val a = clipTripStartMs + clipStartMs
        val b = if (clipEndMs != null) clipTripStartMs + maxOf(clipEndMs, clipStartMs + 1) else (plan.lastOrNull()?.tripEndMs ?: a).coerceAtLeast(a + 1)
        val ps = parts(plan, a, b)
        if (ps.all { it.rate == 1f }) {
            // Past the plan's end (open-ended clip) is 1× anyway.
            return null
        }
        val startsUs = LongArray(ps.size) { (ps[it].tripStartMs - a) * 1000 }
        val rates = FloatArray(ps.size) { ps[it].rate }
        return PlanSpeedProvider(startsUs, rates)
    }

    /** Piecewise-constant speed: [rates][i] from [startsUs][i] (startsUs[0] = 0) to the next start. */
    private class PlanSpeedProvider(private val startsUs: LongArray, private val rates: FloatArray) : SpeedProvider {
        private fun index(timeUs: Long): Int {
            var lo = 0; var hi = startsUs.size - 1
            while (lo < hi) { val mid = (lo + hi + 1) ushr 1; if (startsUs[mid] <= timeUs) lo = mid else hi = mid - 1 }
            return lo
        }
        override fun getSpeed(timeUs: Long): Float = rates[index(timeUs)]
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long {
            val i = index(timeUs)
            return if (i + 1 < startsUs.size && startsUs[i + 1] > timeUs) startsUs[i + 1] else C.TIME_UNSET
        }
        override fun equals(other: Any?) = other is PlanSpeedProvider && startsUs.contentEquals(other.startsUs) && rates.contentEquals(other.rates)
        override fun hashCode() = startsUs.contentHashCode() * 31 + rates.contentHashCode()
    }

    /**
     * Output timeline pieces for overlays/data, replacing `Compositions.timePieces` when a plan is used.
     * Same clip bounds as timePieces; within each clip one piece per constant-rate part. Each clip's output
     * length is rounded the way Media3 rounds it (floor of Σ part/rate, in µs) so later clips stay in step.
     */
    fun pieces(plan: List<SpeedStretch>, durationsMs: List<Long>, offsetsMs: List<Long>, firstStartMs: Long, lastEndMs: Long?): List<TimePiece> {
        var clipOutUs = 0L
        val out = mutableListOf<TimePiece>()
        for (i in durationsMs.indices) {
            val start = if (i == 0) firstStartMs else 0L
            val end = if (i == durationsMs.lastIndex && lastEndMs != null) minOf(lastEndMs, durationsMs[i].takeIf { it > 0 } ?: lastEndMs)
                else durationsMs[i].takeIf { it > 0 } ?: 60_000L
            val a = offsetsMs[i] + start
            val b = offsetsMs[i] + maxOf(end, start)
            if (b <= a) { out += TimePiece(clipOutUs, a); continue }
            var acc = 0.0
            for (p in parts(plan, a, b)) {
                out += TimePiece(clipOutUs + floor(acc).toLong(), p.tripStartMs, p.rate)
                acc += (p.tripEndMs - p.tripStartMs) * 1000.0 / p.rate
            }
            clipOutUs += floor(acc).toLong()
        }
        return out
    }

    /** Output length (µs) Media3 will give a clip with [provider] and clipped length [clipLengthMs]. */
    fun clipOutputUs(provider: SpeedProvider?, clipLengthMs: Long): Long =
        if (provider == null) clipLengthMs * 1000 else SpeedProviderUtil.getDurationAfterSpeedProviderApplied(provider, clipLengthMs * 1000)

    /** Highest rate in a plan; above 1 the quick copy (transmux) path must be off. */
    fun maxRate(plan: List<SpeedStretch>): Float = plan.maxOfOrNull { it.rate } ?: 1f
}

/**
 * Applies a clip's speed. [keepPitch] true keeps voices at normal pitch (Sonic time-stretch); false = chipmunk.
 * Usage: `EditedMediaItem.Builder(media).withSpeed(VideoSpeed.providerFor(plan, offset, start, end)).build()`.
 */
@OptIn(UnstableApi::class)
fun EditedMediaItem.Builder.withSpeed(p: SpeedProvider?, keepPitch: Boolean = true): EditedMediaItem.Builder =
    if (p == null) this else setSpeed(SpeedParameters(p, keepPitch))

/** Null = pass. */
@OptIn(UnstableApi::class)
internal fun selfTestVideoSpeed(): String? {
    fun outMs(plan: List<SpeedStretch>) = plan.sumOf { (it.tripEndMs - it.tripStartMs) / it.rate.toDouble() }
    fun rateAt(plan: List<SpeedStretch>, t: Long) = plan.firstOrNull { t >= it.tripStartMs && t < it.tripEndMs }?.rate
    // Same lookup as List<TimePiece>.tripMsAt (kept local so the test runs off-device).
    fun tripAt(ps: List<TimePiece>, us: Long) = (ps.lastOrNull { it.outStartUs <= us } ?: ps.first()).tripMsAt(us)
    fun ev(at: Long) = DrivingEvent(EventKind.HARSH_BRAKING, at, at + 1_500, 20.0, 5.0, 4.0)
    fun covers(plan: List<SpeedStretch>, from: Long, to: Long): Boolean =
        plan.isNotEmpty() && plan.first().tripStartMs == from && plan.last().tripEndMs == to &&
            plan.zipWithNext().all { (x, y) -> x.tripEndMs == y.tripStartMs }

    // Highlights ≈ target, events at 1×.
    val trip20 = TripSpeed((0..1200).map { SpeedSample(it * 1000L, 15.0) }, listOf(ev(100_000), ev(500_000), ev(900_000)))
    val hl = VideoSpeed.plan(SpeedMode.HIGHLIGHTS, trip20, listOf(700_000L..712_000L), 0, 1_200_000)
    if (!covers(hl, 0, 1_200_000)) return "highlights plan not contiguous: $hl"
    if (abs(outMs(hl) - 60_000) > 2_000) return "highlights length ${outMs(hl)} ms, want ≈ 60000: $hl"
    for (t in listOf(100_500L, 500_500L, 900_500L, 705_000L)) if (rateAt(hl, t) != 1f) return "highlight moment $t not at 1×: $hl"
    // Too many events: padding shrinks, none dropped.
    val busy = TripSpeed(emptyList(), (0 until 40).map { ev(it * 30_000L + 10_000) })
    val hl2 = VideoSpeed.plan(SpeedMode.HIGHLIGHTS, busy, emptyList(), 0, 1_200_000)
    for (i in 0 until 40) if (rateAt(hl2, i * 30_000L + 10_500) != 1f) return "event $i dropped from busy highlights"
    // No GPS: uniform.
    val hl3 = VideoSpeed.plan(SpeedMode.HIGHLIGHTS, null, emptyList(), 0, 600_000)
    if (hl3.size != 1 || abs(hl3[0].rate - 10f) > 0.01f) return "no-GPS highlights not uniform 10×: $hl3"

    // Quiet detection: town 0–120 s, motorway 120–600 s (event at 300 s), town 600–700 s.
    val samples = (0..700).map { s ->
        val mps = if (s in 120..600) 30.0 + (if (s % 2 == 0) 0.8 else -0.8) else 10.0
        SpeedSample(s * 1000L, mps)
    }
    val q = VideoSpeed.plan(SpeedMode.QUIET_FAST, TripSpeed(samples, listOf(ev(300_000))), emptyList(), 0, 700_000)
    if (!covers(q, 0, 700_000)) return "quiet plan not contiguous: $q"
    val want = mapOf(60_000L to 1f, 200_000L to 4f, 300_500L to 1f, 450_000L to 4f, 650_000L to 1f, 125_000L to 1f)
    for ((t, r) in want) if (rateAt(q, t) != r) return "quiet rate at $t = ${rateAt(q, t)}, want $r: $q"
    if (VideoSpeed.plan(SpeedMode.QUIET_FAST, null, emptyList(), 0, 700_000) != listOf(SpeedStretch(0, 700_000, 1f))) return "quiet without GPS not normal"

    // Pieces: 3 one-minute clips, first starts at 10 s, last ends at 30 s.
    val plan = listOf(SpeedStretch(10_000, 40_000, 1f), SpeedStretch(40_000, 100_000, 4f), SpeedStretch(100_000, 150_000, 1f))
    val durations = listOf(60_000L, 60_000L, 60_000L); val offsets = listOf(0L, 60_000L, 120_000L)
    val pieces = VideoSpeed.pieces(plan, durations, offsets, 10_000, 30_000)
    if (pieces.zipWithNext().any { (x, y) -> y.outStartUs <= x.outStartUs }) return "pieces not increasing: $pieces"
    for ((x, y) in pieces.zipWithNext()) if (abs(x.tripMsAt(y.outStartUs) - y.tripStartMs) > 2) return "pieces jump at ${y.outStartUs}: $pieces"
    var last = -1L
    for (outMs in 0L until 95_000L step 250) {
        val trip = tripAt(pieces, outMs * 1000)
        if (trip < last) return "output→trip not monotonic at $outMs"
        last = trip
        val p = pieces.last { it.outStartUs <= outMs * 1000 }
        if (p.rate != (rateAt(plan, trip) ?: 1f)) return "piece rate ${p.rate} at trip $trip doesn't match plan"
    }
    if (abs(tripAt(pieces, 95_000_000) - 150_000) > 2) return "pieces end at ${tripAt(pieces, 95_000_000)}, want 150000"

    // Provider for the clipped first clip: file 10–60 s = trip 10–60 s; 1× for 30 s then 4×.
    val prov = VideoSpeed.providerFor(plan, 0, 10_000, 60_000) ?: return "provider null for a sped-up clip"
    if (prov.getSpeed(0) != 1f || prov.getNextSpeedChangeTimeUs(0) != 30_000_000L) return "provider start wrong"
    if (prov.getSpeed(30_000_000) != 4f || prov.getNextSpeedChangeTimeUs(30_000_000) != C.TIME_UNSET) return "provider change wrong"
    val clip1Us = VideoSpeed.clipOutputUs(prov, 50_000)
    if (clip1Us != 35_000_000L) return "clip 1 output $clip1Us µs, want 35 s"
    val clip2 = pieces.first { it.tripStartMs == 60_000L }
    if (clip2.outStartUs != clip1Us) return "pieces clip 2 at ${clip2.outStartUs}, Media3 at $clip1Us"
    val prov2 = VideoSpeed.providerFor(plan, 60_000, 0, 60_000) ?: return "clip 2 provider null"
    if (prov2.getSpeed(0) != 4f || prov2.getNextSpeedChangeTimeUs(0) != 40_000_000L || prov2.getSpeed(45_000_000) != 1f) return "clip 2 provider wrong"
    if (VideoSpeed.clipOutputUs(prov2, 60_000) + clip1Us != pieces.first { it.tripStartMs == 120_000L }.outStartUs) return "clip 3 start mismatch"
    if (VideoSpeed.providerFor(plan, 120_000, 0, 30_000) != null) return "1× clip should have no provider"
    return null
}
