package com.dashcam.stitcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.StaticOverlaySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ---- Tuning ---------------------------------------------------------------------------------------

private const val TILE = 256
private const val MAX_ZOOM = 17
private const val MIN_ZOOM = 3
private const val FIT = 0.8              // route fills 80 % of the box (≈ 10 % padding each side)
private const val MAX_UPSCALE = 1.5      // tiles may be drawn up to 1.5x to fill the box between zoom levels
private const val GAP_MS = 3_000L        // no line across GPS gaps longer than this
private const val JUMP_M = 200.0         // ...or position jumps further than this
private const val MAX_TILES = 48         // OSM policy: no bulk downloading
private const val PARALLEL_FETCHES = 2
private const val CACHE_MS = 7L * 24 * 3600 * 1000
private const val TIMEOUT_MS = 8_000
private const val USER_AGENT = "DashcamStitcher/1.12 (Android; +https://github.com/ahmed-marzook/dashcam-stitcher)"
private const val ATTRIBUTION = "© OpenStreetMap contributors"
private const val FADED_ALPHA = 110

private const val PLAIN_BG = 0xFF1C2431.toInt()  // plain literals, so the maths self-test runs off-device
private val RAMP = intArrayOf(
    0xFF3D8BFF.toInt(),  // blue: slow
    0xFF34C759.toInt(),  // green
    0xFFFFD54F.toInt(),  // yellow
    0xFFFF9F40.toInt(),  // orange
    0xFFFF453A.toInt(),  // red: fast
)

/** Colour for [mps]: fixed bands so a colour means the same speed in every video (mph 0/15/30/45/60+, km/h 0/25/50/75/100+). */
private fun speedColour(mps: Double, unit: SpeedUnit): Int {
    val band = if (unit == SpeedUnit.MPH) 15.0 else 25.0
    val f = (mps * unit.perMps / band).coerceIn(0.0, (RAMP.size - 1).toDouble())
    val i = min(f.toInt(), RAMP.size - 2)
    val u = (f - i).toFloat()
    val a = RAMP[i]; val b = RAMP[i + 1]
    fun mix(x: Int, y: Int) = (x + (y - x) * u).roundToInt()
    return Color.rgb(mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)), mix(Color.blue(a), Color.blue(b)))
}

// ---- Pure maths (no Android types, so it can be checked on a plain JVM) ---------------------------

internal object MapMath {
    /** Web Mercator world pixel X/Y at zoom [z] (256 px tiles). */
    fun worldX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * TILE * (1 shl z)

    fun worldY(lat: Double, z: Int): Double {
        val l = lat.coerceIn(-85.05112878, 85.05112878) * PI / 180
        return (1 - ln(tan(l) + 1 / cos(l)) / PI) / 2 * TILE * (1 shl z)
    }

    fun latOf(worldY: Double, z: Int): Double {
        val n = PI - 2 * PI * worldY / (TILE * (1 shl z))
        return 180 / PI * atan(0.5 * (exp(n) - exp(-n)))
    }

    fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val p1 = lat1 * PI / 180; val p2 = lat2 * PI / 180
        val dp = p2 - p1; val dl = (lon2 - lon1) * PI / 180
        val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * asin(sqrt(min(1.0, h)))
    }
}

/**
 * The positioned samples of a trip, with cumulative distance and which part is visible
 * (the first and last [hideEndsMeters] are hidden for privacy).
 */
internal class Route(samples: List<SpeedSample>, hideEndsMeters: Int) {
    val t: LongArray
    val lat: DoubleArray
    val lon: DoubleArray
    val mps: DoubleArray
    val dist: DoubleArray
    val total: Double
    val showFrom: Double
    val showTo: Double

    init {
        val pos = samples.filter { it.hasPosition }.sortedBy { it.tMs }
        val n = pos.size
        t = LongArray(n) { pos[it].tMs }
        lat = DoubleArray(n) { pos[it].lat }
        lon = DoubleArray(n) { pos[it].lon }
        mps = DoubleArray(n) { pos[it].mps }
        dist = DoubleArray(n)
        for (i in 1 until n) {
            val d = MapMath.meters(lat[i - 1], lon[i - 1], lat[i], lon[i])
            // A big jump within a few seconds is a GPS glitch, not driving: don't count it.
            val glitch = d > JUMP_M && t[i] - t[i - 1] <= GAP_MS
            dist[i] = dist[i - 1] + if (glitch) 0.0 else d
        }
        total = if (n > 0) dist[n - 1] else 0.0
        val hide = max(0, hideEndsMeters).toDouble()
        showFrom = hide
        showTo = total - hide
    }

    val size: Int get() = t.size

    fun visible(i: Int): Boolean = dist[i] >= showFrom && dist[i] <= showTo
    fun visibleDist(d: Double): Boolean = d >= showFrom && d <= showTo

    /** Whether the line from sample i-1 to i should be drawn. */
    fun segment(i: Int): Boolean =
        i > 0 && visible(i - 1) && visible(i) && t[i] - t[i - 1] <= GAP_MS &&
            MapMath.meters(lat[i - 1], lon[i - 1], lat[i], lon[i]) <= JUMP_M

    /** Index i with t[i] <= tt < t[i+1], or -1 before the start. */
    fun indexAt(tt: Long): Int {
        var lo = 0; var hi = t.size - 1
        if (hi < 0 || tt < t[0]) return -1
        if (tt >= t[hi]) return hi
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (t[m] <= tt) lo = m else hi = m }
        return lo
    }

    /** Position at [tt]: (lat, lon, mps, dist), or null if no position within 3 s. */
    fun at(tt: Long): DoubleArray? {
        if (t.isEmpty()) return null
        val i = indexAt(tt)
        if (i < 0) return if (t[0] - tt <= GAP_MS) doubleArrayOf(lat[0], lon[0], mps[0], dist[0]) else null
        if (i == t.size - 1 || t[i + 1] - t[i] > GAP_MS) {
            if (tt - t[i] <= GAP_MS) return doubleArrayOf(lat[i], lon[i], mps[i], dist[i])
            if (i + 1 < t.size && t[i + 1] - tt <= GAP_MS) return doubleArrayOf(lat[i + 1], lon[i + 1], mps[i + 1], dist[i + 1])
            return null
        }
        val f = (tt - t[i]).toDouble() / (t[i + 1] - t[i])
        fun l(a: DoubleArray) = a[i] + (a[i + 1] - a[i]) * f
        return doubleArrayOf(l(lat), l(lon), l(mps), l(dist))
    }
}

/** Where the map sits: world pixel ([cx], [cy]) at zoom [z] lands at ([ox], [oy]) in the box, scaled by [s]. */
internal data class MapView(val z: Int, val s: Double, val cx: Double, val cy: Double, val ox: Double, val oy: Double) {
    fun x(lon: Double) = (MapMath.worldX(lon, z) - cx) * s + ox
    fun y(lat: Double) = (MapMath.worldY(lat, z) - cy) * s + oy
}

/** Fits the visible part of [route] into a [w] x [h] box, keeping [bottomReserve] px at the bottom free. Null if nothing visible. */
internal fun fitView(route: Route, w: Int, h: Int, bottomReserve: Int): MapView? {
    val idx = (0 until route.size).filter { route.visible(it) }
    if (idx.size < 2) return null
    val availH = max(1, h - bottomReserve.coerceIn(0, h / 2))
    fun bounds(z: Int): DoubleArray {
        var x0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        for (i in idx) {
            val x = MapMath.worldX(route.lon[i], z); val y = MapMath.worldY(route.lat[i], z)
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
        }
        return doubleArrayOf(x0, x1, y0, y1)
    }
    var z = MAX_ZOOM
    var b = bounds(z)
    while (z > MIN_ZOOM && (b[1] - b[0] > w * FIT || b[3] - b[2] > availH * FIT)) { z--; b = bounds(z) }
    val bw = max(b[1] - b[0], 1e-6); val bh = max(b[3] - b[2], 1e-6)
    var s = min(w * FIT / bw, availH * FIT / bh)
    s = if (z == MAX_ZOOM) min(s, 1.0) else min(s, MAX_UPSCALE)  // below MIN_ZOOM may shrink further
    if (z > MIN_ZOOM) s = max(s, 1.0)
    return MapView(z, s, (b[0] + b[1]) / 2, (b[2] + b[3]) / 2, w / 2.0, availH / 2.0)
}

/** Tile zoom and tile ranges covering a [w] x [h] box for [v], using at most [MAX_TILES] tiles. */
internal data class TileCover(val tz: Int, val x0: Int, val x1: Int, val y0: Int, val y1: Int) {
    val count: Int get() = (x1 - x0 + 1) * (y1 - y0 + 1)
}

internal fun tileCover(v: MapView, w: Int, h: Int): TileCover {
    var tz = v.z
    while (true) {
        val f = 1.0 / (1 shl (v.z - tz))          // world px at v.z -> world px at tz
        val left = (v.cx - v.ox / v.s) * f; val right = (v.cx + (w - v.ox) / v.s) * f
        val top = (v.cy - v.oy / v.s) * f; val bottom = (v.cy + (h - v.oy) / v.s) * f
        val n = 1 shl tz
        val c = TileCover(
            tz, floor(left / TILE).toInt(), floor((right - 1e-9) / TILE).toInt(),
            floor(top / TILE).toInt().coerceIn(0, n - 1), floor((bottom - 1e-9) / TILE).toInt().coerceIn(0, n - 1),
        )
        if (c.count <= MAX_TILES || tz == 0) return c
        tz--
    }
}

/** Checks the maths with a made-up 1 km square route near (51.5, -0.12). Null = OK, else what failed. */
internal fun selfTestMiniMap(): String? {
    // Projection sanity.
    if (kotlin.math.abs(MapMath.worldX(-180.0, 0)) > 1e-9) return "worldX(-180)"
    if (kotlin.math.abs(MapMath.worldX(0.0, 1) - 256) > 1e-9) return "worldX(0, z1)"
    if (kotlin.math.abs(MapMath.worldY(0.0, 0) - 128) > 1e-9) return "worldY(0)"
    if (kotlin.math.abs(MapMath.latOf(MapMath.worldY(51.5, 12), 12) - 51.5) > 1e-9) return "lat round trip"
    // A ~1 km square driven at 10 m/s, one sample a second.
    val lat0 = 51.5; val lon0 = -0.12
    val dLat = 1000.0 / 111_195.0
    val dLon = dLat / cos(lat0 * PI / 180)
    val corners = listOf(lat0 to lon0, lat0 + dLat to lon0, lat0 + dLat to lon0 + dLon, lat0 to lon0 + dLon, lat0 to lon0)
    val samples = mutableListOf<SpeedSample>()
    var tt = 0L
    for (c in 0 until 4) {
        val (a1, o1) = corners[c]; val (a2, o2) = corners[c + 1]
        for (k in 0 until 100) {
            val f = k / 100.0
            samples += SpeedSample(tt, 10.0, Double.NaN, a1 + (a2 - a1) * f, o1 + (o2 - o1) * f)
            tt += 1000
        }
    }
    samples += SpeedSample(tt, 10.0, Double.NaN, lat0, lon0)
    samples += SpeedSample(tt + 1000, 0.0)  // no position: ignored

    val all = Route(samples, 0)
    if (all.size != 401) return "positioned count ${all.size}"
    if (kotlin.math.abs(all.total - 4000) > 40) return "total ${all.total}"
    val hidden = Route(samples, 300)
    val vis = (0 until hidden.size).filter { hidden.visible(it) }
    if (hidden.dist[vis.first()] < 300 || hidden.dist[vis.last()] > hidden.total - 300) return "hidden ends"
    if (vis.size !in 330..350) return "visible count ${vis.size}"
    if (hidden.segment(1)) return "segment inside hidden start drawn"
    if (Route(samples, 2500).let { r -> (0 until r.size).any { r.visible(it) } }) return "all hidden"
    if (fitView(Route(samples, 2500), 560, 315, 0) != null) return "fit with nothing visible"
    // Gaps and glitches.
    val gappy = Route(listOf(SpeedSample(0, 1.0, Double.NaN, 51.5, -0.12), SpeedSample(10_000, 1.0, Double.NaN, 51.5001, -0.12)), 0)
    if (gappy.segment(1)) return "segment across gap"
    if (gappy.at(5000) != null) return "position in the middle of a 10 s gap"
    if (gappy.at(2000) == null) return "position 2 s after a sample"
    if (all.at(150_500)?.let { kotlin.math.abs(it[3] - all.dist[150] - 5) < 0.5 } != true) return "interpolation"

    // Fit: every visible point inside the box with ~10 % padding, above the reserve.
    for ((w, h, reserve) in listOf(Triple(1920, 1080, 200), Triple(560, 315, 0), Triple(300, 300, 40))) {
        val v = fitView(all, w, h, reserve) ?: return "no view ${w}x$h"
        if (v.z !in MIN_ZOOM..MAX_ZOOM) return "zoom ${v.z}"
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE; var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (i in 0 until all.size) {
            val x = v.x(all.lon[i]); val y = v.y(all.lat[i])
            minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
        }
        val availH = h - reserve
        if (minX < w * 0.09 || maxX > w * 0.91 || minY < availH * 0.09 || maxY > availH * 0.91) return "fit ${w}x$h"
        // Tight: at least one axis uses most of the 80 % (it would zoom further otherwise), unless capped.
        val used = max((maxX - minX) / w, (maxY - minY) / availH)
        if (used < 0.5 && v.z < MAX_ZOOM) return "fit too loose ${w}x$h ($used)"
        // Centred.
        if (kotlin.math.abs((minX + maxX) / 2 - w / 2.0) > 1 || kotlin.math.abs((minY + maxY) / 2 - availH / 2.0) > 1) return "centre ${w}x$h"
        val cover = tileCover(v, w, h)
        if (cover.count > MAX_TILES) return "tiles ${cover.count}"
    }
    // Hidden ends: the view fits only the visible part.
    val vh = fitView(hidden, 560, 315, 0)!!
    for (i in vis) {
        val x = vh.x(hidden.lon[i]); val y = vh.y(hidden.lat[i])
        if (x < 0 || x > 560 || y < 0 || y > 315) return "hidden fit"
    }
    return null
}

// ---- Map picture ----------------------------------------------------------------------------------

/** A prepared map picture for one video: background + coloured route, and how to place positions on it. */
class MiniMapBase internal constructor(
    val bitmap: Bitmap,
    private val view: MapView,
    internal val unit: SpeedUnit,
) {
    /** Pixel position of ([lat], [lon]) on [bitmap]. */
    fun project(lat: Double, lon: Double): PointF = PointF(view.x(lon).toFloat(), view.y(lat).toFloat())
}

object MiniMap {
    /**
     * Builds the map picture once per video, on Dispatchers.IO. Null if fewer than 2 samples have a position
     * (or the whole route is inside the hidden ends).
     * [tiles]: try OpenStreetMap tiles for the background (needs internet); falls back to a plain dark background
     *   if off, offline, or any tile fails. Never throws (apart from coroutine cancellation).
     * [hideEndsMeters]: privacy. Don't draw the first and last this many metres of the route (0 = draw all), so
     *   the trip's start and end (often home) aren't shown, and fit/centre the view on the visible part only.
     * [bottomReservePx]: keep this many pixels at the bottom free of the route (the HUD sits there); the
     *   background still fills it.
     */
    suspend fun prepare(
        context: Context, samples: List<SpeedSample>, unit: SpeedUnit,
        widthPx: Int, heightPx: Int, tiles: Boolean, hideEndsMeters: Int, bottomReservePx: Int,
    ): MiniMapBase? = withContext(Dispatchers.IO) {
        try {
            if (widthPx < 2 || heightPx < 2 || samples.count { it.hasPosition } < 2) return@withContext null
            val route = Route(samples, hideEndsMeters)
            val view = fitView(route, widthPx, heightPx, bottomReservePx) ?: return@withContext null
            val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val k = max(0.6f, min(widthPx / 1920f, heightPx / 1080f))
            val tileBitmaps = if (tiles) loadTiles(context, view, widthPx, heightPx) else null
            if (tileBitmaps != null) {
                drawTiles(c, view, tileBitmaps)
                tileBitmaps.second.values.forEach { it.recycle() }
                c.drawColor(Color.argb(95, 8, 12, 20))  // darken a little so the route stands out
            } else {
                drawPlain(c, widthPx, heightPx, k)
            }
            drawRoute(c, route, view, unit, k)
            drawLegend(c, unit, widthPx, k)
            if (tileBitmaps != null) drawAttribution(c, widthPx, heightPx - bottomReservePx.coerceIn(0, heightPx / 2), k)
            MiniMapBase(bmp, view, unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    // ---- Tiles ---------------------------------------------------------------------------------

    /** All tiles for the view, or null if any one can't be had (then the plain background is used). */
    private suspend fun loadTiles(context: Context, v: MapView, w: Int, h: Int): Pair<TileCover, Map<Pair<Int, Int>, Bitmap>>? {
        val cover = tileCover(v, w, h)
        if (cover.count > MAX_TILES) return null
        val n = 1 shl cover.tz
        val gate = Semaphore(PARALLEL_FETCHES)
        return try {
            coroutineScope {
                val jobs = (cover.y0..cover.y1).flatMap { ty ->
                    (cover.x0..cover.x1).map { tx ->
                        async(Dispatchers.IO) {
                            val wx = ((tx % n) + n) % n  // wrap around the date line
                            (tx to ty) to gate.withPermit { tile(context, cover.tz, wx, ty) }
                        }
                    }
                }
                val got = jobs.awaitAll()
                if (got.any { it.second == null }) {
                    got.forEach { it.second?.recycle() }
                    null
                } else {
                    cover to got.associate { it.first to it.second!! }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * One tile, from cacheDir/tiles/z/x/y.png when fresh (7 days, or longer if the server said so),
     * otherwise from tile.openstreetmap.org (revalidating a stale copy with If-None-Match / If-Modified-Since).
     * A stale copy is still used when offline. Null on failure.
     */
    private fun tile(context: Context, z: Int, x: Int, y: Int): Bitmap? {
        val file = File(context.cacheDir, "tiles/$z/$x/$y.png")
        val meta = File(file.path + ".meta")  // line 1: expiry (ms), line 2: ETag
        val now = System.currentTimeMillis()
        var expires = 0L
        var etag: String? = null
        if (meta.exists()) runCatching {
            val lines = meta.readLines()
            expires = lines.getOrNull(0)?.toLongOrNull() ?: 0L
            etag = lines.getOrNull(1)?.takeIf { it.isNotBlank() }
        }
        val cached = file.exists() && file.length() > 0
        if (cached && now < max(expires, file.lastModified() + CACHE_MS)) {
            BitmapFactory.decodeFile(file.path)?.let { return it }
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)  // no Referer: native apps mustn't send one
                if (cached) {
                    etag?.let { setRequestProperty("If-None-Match", it) }
                    ifModifiedSince = file.lastModified()
                }
            }
            val code = conn.responseCode
            val serverExpiry = serverExpiry(conn, now)
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED && cached) {
                file.setLastModified(now)
                writeMeta(meta, serverExpiry, conn.getHeaderField("ETag") ?: etag)
                return BitmapFactory.decodeFile(file.path)
            }
            if (code != HttpURLConnection.HTTP_OK) return if (cached) BitmapFactory.decodeFile(file.path) else null
            val bytes = conn.inputStream.use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.path + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
                file.setLastModified(now)
                writeMeta(meta, serverExpiry, conn.getHeaderField("ETag"))
            }
            return bmp
        } catch (e: Exception) {
            return if (cached) BitmapFactory.decodeFile(file.path) else null
        } finally {
            conn?.disconnect()
        }
    }

    /** Expiry from Cache-Control max-age or Expires, or 0 if none. */
    private fun serverExpiry(conn: HttpURLConnection, now: Long): Long {
        val cc = conn.getHeaderField("Cache-Control")
        val maxAge = cc?.let { Regex("max-age=(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull() }
        if (maxAge != null) return now + maxAge * 1000
        return conn.expiration.takeIf { it > 0 } ?: 0L
    }

    private fun writeMeta(meta: File, expires: Long, etag: String?) {
        runCatching { meta.writeText("$expires\n${etag ?: ""}\n") }
    }

    private fun drawTiles(c: Canvas, v: MapView, tiles: Pair<TileCover, Map<Pair<Int, Int>, Bitmap>>) {
        val (cover, bitmaps) = tiles
        val scale = v.s * (1 shl (v.z - cover.tz))   // tile px -> box px
        val f = (1 shl (v.z - cover.tz)).toDouble()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        for ((key, bmp) in bitmaps) {
            val (tx, ty) = key
            // World px of the tile's corner at zoom v.z, then into the box.
            val left = (tx * TILE * f - v.cx) * v.s + v.ox
            val top = (ty * TILE * f - v.cy) * v.s + v.oy
            val size = TILE * scale
            // Round outward so neighbouring tiles never leave a hairline gap.
            val dst = RectF(floor(left).toFloat(), floor(top).toFloat(), kotlin.math.ceil(left + size).toFloat(), kotlin.math.ceil(top + size).toFloat())
            c.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), dst, paint)
        }
    }

    // ---- Drawing -------------------------------------------------------------------------------

    private fun drawPlain(c: Canvas, w: Int, h: Int, k: Float) {
        c.drawColor(PLAIN_BG)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(20, 255, 255, 255); strokeWidth = max(1f, 1.2f * k) }
        val step = 64 * k
        var x = step / 2
        while (x < w) { c.drawLine(x, 0f, x, h.toFloat(), p); x += step }
        var y = step / 2
        while (y < h) { c.drawLine(0f, y, w.toFloat(), y, p); y += step }
    }

    /** Dark outline at full strength, coloured line faded: the overlay draws the driven part over it opaque. */
    private fun drawRoute(c: Canvas, route: Route, v: MapView, unit: SpeedUnit, k: Float) {
        val outline = Path()
        for (i in 1 until route.size) {
            if (!route.segment(i)) continue
            val x0 = v.x(route.lon[i - 1]).toFloat(); val y0 = v.y(route.lat[i - 1]).toFloat()
            outline.moveTo(x0, y0)
            outline.lineTo(v.x(route.lon[i]).toFloat(), v.y(route.lat[i]).toFloat())
        }
        val p = routePaint(k)
        p.strokeWidth = 11 * k
        p.color = Color.argb(190, 0, 0, 0)
        c.drawPath(outline, p)
        p.strokeWidth = ROUTE_W * k
        p.color = Color.argb(150, 0x20, 0x24, 0x2C)  // under the faded colour so it reads as "not yet"
        c.drawPath(outline, p)
        for (i in 1 until route.size) {
            if (!route.segment(i)) continue
            p.color = speedColour((route.mps[i - 1] + route.mps[i]) / 2, unit)
            p.alpha = FADED_ALPHA
            c.drawLine(v.x(route.lon[i - 1]).toFloat(), v.y(route.lat[i - 1]).toFloat(),
                v.x(route.lon[i]).toFloat(), v.y(route.lat[i]).toFloat(), p)
        }
    }

    private fun drawLegend(c: Canvas, unit: SpeedUnit, w: Int, k: Float) {
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 15 * k
            color = Color.argb(235, 255, 255, 255)
        }
        val top = if (unit == SpeedUnit.MPH) "60+ mph" else "100+ km/h"
        val barW = 110 * k
        val barH = 9 * k
        val pad = 10 * k
        val zeroW = text.measureText("0")
        val topW = text.measureText(top)
        val boxW = pad + zeroW + 8 * k + barW + 8 * k + topW + pad
        val boxH = 30 * k
        val left = 14 * k
        val boxTop = 14 * k
        if (boxW > w - 2 * left) return
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
        c.drawRoundRect(RectF(left, boxTop, left + boxW, boxTop + boxH), boxH / 2, boxH / 2, bg)
        val cy = boxTop + boxH / 2
        val base = cy + text.textSize * 0.35f
        c.drawText("0", left + pad, base, text)
        val bx = left + pad + zeroW + 8 * k
        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(bx, 0f, bx + barW, 0f, RAMP, null, Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(RectF(bx, cy - barH / 2, bx + barW, cy + barH / 2), barH / 2, barH / 2, bar)
        c.drawText(top, bx + barW + 8 * k, base, text)
    }

    /** "© OpenStreetMap contributors", bottom right of the map area (above the HUD's reserved strip). */
    private fun drawAttribution(c: Canvas, w: Int, bottom: Int, k: Float) {
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = max(11f, 13 * k)
            color = Color.argb(235, 255, 255, 255)
            textAlign = Paint.Align.RIGHT
        }
        val pad = 6 * k
        val tw = text.measureText(ATTRIBUTION)
        val right = w - 8 * k
        val base = bottom - 8 * k - pad
        val bg = Paint().apply { color = Color.argb(150, 0, 0, 0) }
        c.drawRoundRect(RectF(right - tw - 2 * pad, base - text.textSize - pad * 0.4f, right, base + pad), 4 * k, 4 * k, bg)
        c.drawText(ATTRIBUTION, right - pad, base, text)
    }
}

private const val ROUTE_W = 7f

private fun routePaint(k: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
    strokeWidth = ROUTE_W * k
}

// ---- Video overlay --------------------------------------------------------------------------------

/**
 * Draws [base] into the video at [rectFor](frameSize) (pixels, in the output frame), plus the part of the
 * route already driven highlighted, and a dot at the current position. The dot is hidden while the car is
 * inside a hidden end, or when there's no position within 3 s.
 */
@OptIn(UnstableApi::class)
class MiniMapOverlay(
    private val base: MiniMapBase,
    samples: List<SpeedSample>,
    private val pieces: List<TimePiece>,
    private val rectFor: (Size) -> RectF,
    private val rounded: Boolean,   // true for a floating box (rounded corners, thin border); false for a whole cell
    hideEndsMeters: Int,
) : BitmapOverlay() {

    private val route = Route(samples, hideEndsMeters)
    private val unit: SpeedUnit = base.unit

    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var settings: OverlaySettings = StaticOverlaySettings.Builder().build()
    private var lastKey = Long.MIN_VALUE
    private var k = 1f

    // The driven part, drawn opaque on a layer the size of [base], added to as the video plays.
    private var driven: Bitmap? = null
    private var drivenCanvas: Canvas? = null
    private var drivenUpTo = 1   // segments 1 until drivenUpTo are on the layer

    private val line = routePaint(1f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clip = Path()
    private var dst = RectF()
    private var scaleX = 1f
    private var scaleY = 1f
    private var baseK = 1f

    override fun configure(videoSize: Size) {
        super.configure(videoSize)
        bitmap?.recycle()
        val r = rectFor(videoSize)
        val w = r.width().roundToInt().coerceAtLeast(1)
        val h = r.height().roundToInt().coerceAtLeast(1)
        k = max(0.6f, min(w / 1920f, h / 1080f))
        val bb = base.bitmap
        baseK = max(0.6f, min(bb.width / 1920f, bb.height / 1080f))
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap!!)
        dst = RectF(0f, 0f, w.toFloat(), h.toFloat())
        scaleX = w.toFloat() / bb.width
        scaleY = h.toFloat() / bb.height
        clip.reset()
        if (rounded) clip.addRoundRect(dst, 18 * k, 18 * k, Path.Direction.CW)
        // Top-left of the overlay on the rect's top-left. Anchors run -1..1, y = +1 at the top.
        settings = StaticOverlaySettings.Builder()
            .setOverlayFrameAnchor(-1f, 1f)
            .setBackgroundFrameAnchor(-1f + 2f * r.left / videoSize.width, 1f - 2f * r.top / videoSize.height)
            .build()
        if (driven == null) {
            driven = Bitmap.createBitmap(bb.width, bb.height, Bitmap.Config.ARGB_8888)
            drivenCanvas = Canvas(driven!!)
        }
        lastKey = Long.MIN_VALUE
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

    private fun tripMs(presentationTimeUs: Long): Long {
        val p = pieces.lastOrNull { it.outStartUs <= presentationTimeUs } ?: pieces.firstOrNull()
            ?: return presentationTimeUs / 1000
        return p.tripStartMs + (presentationTimeUs - p.outStartUs) / 1000
    }

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val bmp = bitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also { bitmap = it; canvas = Canvas(it) }
        val t = tripMs(presentationTimeUs)
        val key = t / 100   // 10 redraws a second; the texture is only re-uploaded when it changes
        if (key == lastKey) return bmp
        lastKey = key
        val c = canvas ?: return bmp
        val now = route.at(t)
        updateDriven(t)
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        c.save()
        if (rounded) c.clipPath(clip)
        c.drawBitmap(base.bitmap, null, dst, bmpPaint)
        driven?.let { c.drawBitmap(it, null, dst, bmpPaint) }
        // Part of the segment being driven now, straight onto the frame.
        val i = route.indexAt(t)
        if (now != null && i >= 0 && i + 1 < route.size && route.segment(i + 1)) {
            c.save()
            c.scale(scaleX, scaleY)
            drawSeg(c, i + 1, now[1], now[0])
            c.restore()
        }
        if (now != null && route.visibleDist(now[3])) {
            val p = base.project(now[0], now[1])
            drawDot(c, p.x * scaleX, p.y * scaleY, speedColour(now[2], unit))
        }
        c.restore()
        if (rounded) {
            border.strokeWidth = 2 * k
            border.color = Color.argb(140, 255, 255, 255)
            val inset = border.strokeWidth / 2
            c.drawRoundRect(RectF(inset, inset, dst.right - inset, dst.bottom - inset), 18 * k - inset, 18 * k - inset, border)
        }
        return bmp
    }

    /** Brings the driven layer up to time [t]: every whole segment already passed. */
    private fun updateDriven(t: Long) {
        val dc = drivenCanvas ?: return
        val upTo = max(1, route.indexAt(t) + 1)   // segments 1 until upTo are fully driven
        if (upTo < drivenUpTo) {
            // Went backwards (seek): start the layer again.
            dc.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            drivenUpTo = 1
        }
        for (j in drivenUpTo until upTo) drawSeg(dc, j, route.lon[j], route.lat[j])
        drivenUpTo = max(drivenUpTo, upTo)
    }

    private fun drawSeg(dc: Canvas, j: Int, toLon: Double, toLat: Double) {
        if (!route.segment(j)) return
        line.strokeWidth = ROUTE_W * baseK
        val a = base.project(route.lat[j - 1], route.lon[j - 1])
        val b = base.project(toLat, toLon)
        line.color = speedColour((route.mps[j - 1] + route.mps[j]) / 2, unit)
        dc.drawLine(a.x, a.y, b.x, b.y, line)
    }

    private fun drawDot(c: Canvas, x: Float, y: Float, colour: Int) {
        val s = baseK * (scaleX + scaleY) / 2
        fill.shader = android.graphics.RadialGradient(x, y, 26 * s,
            intArrayOf(Color.argb(150, Color.red(colour), Color.green(colour), Color.blue(colour)), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP)
        c.drawCircle(x, y, 26 * s, fill)
        fill.shader = null
        fill.color = Color.argb(200, 0, 0, 0)
        c.drawCircle(x, y, 12.5f * s, fill)
        fill.color = colour
        c.drawCircle(x, y, 11 * s, fill)
        fill.color = Color.WHITE
        c.drawCircle(x, y, 6.5f * s, fill)
    }

    override fun release() {
        super.release()
        bitmap?.recycle(); bitmap = null
        driven?.recycle(); driven = null
        drivenCanvas = null
    }
}
