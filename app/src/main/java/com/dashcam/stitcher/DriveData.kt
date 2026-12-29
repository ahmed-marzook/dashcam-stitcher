package com.dashcam.stitcher

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.time.LocalDateTime
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt

/**
 * The driving data carried inside a made video, so someone else can open the video in the app and see the
 * speed graph, harsh braking and hard acceleration, and the score, without the SD card.
 *
 * It's stored as one extra MP4 box at the end of the file (a `uuid` box with our own id). Video players
 * ignore boxes they don't know, so the video still plays everywhere. Apps that re-compress videos when
 * sending (WhatsApp's normal send, for example) drop it; sending as a document or file keeps it.
 *
 * Only speed and heading are stored, never GPS positions. Times are from the start of the video.
 */
data class DriveData(
    val title: String,
    val start: LocalDateTime,      // wall-clock time at the start of the video
    val lengthMs: Long,
    val speed: TripSpeed,          // times from the start of the video
    val driver: Driver?,
)

object DriveDataFile {
    private const val TAG = "DriveData"
    private const val VERSION = 1

    /** Our box id: a fixed random UUID. */
    private val ID = byteArrayOf(
        0x6a, 0x0d, 0x3c, 0x5e, 0x2b, 0x71, 0x4c, 0x88.toByte(),
        0x9f.toByte(), 0x14, 0xd2.toByte(), 0x47, 0x0b, 0xa6.toByte(), 0x55, 0x3e,
    )

    /**
     * Converts trip-time speed data to video time using the [pieces] of the made video (the same mapping the
     * on-screen display uses), dropping anything outside the video.
     */
    fun forVideo(
        title: String, tripStart: LocalDateTime, speed: TripSpeed, pieces: List<TimePiece>, lengthMs: Long, driver: Driver?,
    ): DriveData? {
        if (pieces.isEmpty() || !speed.hasData) return null
        fun toVideo(tripMs: Long): Long? {
            for (i in pieces.indices) {
                val p = pieces[i]
                val outStart = p.outStartUs / 1000
                val outEnd = if (i < pieces.lastIndex) pieces[i + 1].outStartUs / 1000 else lengthMs
                val v = outStart + ((tripMs - p.tripStartMs) / p.rate).toLong()
                if (tripMs >= p.tripStartMs && v < outEnd) return v
            }
            return null
        }
        val samples = speed.samples.mapNotNull { s -> toVideo(s.tMs)?.let { SpeedSample(it, s.mps, s.course) } }
        if (samples.isEmpty()) return null
        val events = speed.events.mapNotNull { e ->
            val a = toVideo(e.startMs) ?: return@mapNotNull null
            val b = toVideo(e.endMs) ?: (a + (e.endMs - e.startMs))
            e.copy(startMs = a, endMs = maxOf(b, a + 1))
        }
        return DriveData(title, tripStart.plusNanos(pieces.first().tripStartMs * 1_000_000), lengthMs, TripSpeed(samples, events), driver)
    }

    /** The data as JSON text: what goes in the video, and what's kept for opened videos. */
    fun toJson(data: DriveData): String = JSONObject().apply {
            put("v", VERSION)
            put("app", "Dashcam Stitcher")
            put("title", data.title)
            put("start", data.start.toString())
            put("lengthMs", data.lengthMs)
            data.driver?.let { put("driver", it.name) }
            put("t", JSONArray(data.speed.samples.map { it.tMs }))
            put("s", JSONArray(data.speed.samples.map { (it.mps * 100).roundToInt() }))
            put("c", JSONArray(data.speed.samples.map { if (it.course.isNaN()) -1 else (it.course * 10).roundToInt() }))
            put("events", JSONArray(data.speed.events.map { e ->
                JSONObject().put("k", e.kind.name).put("a", e.startMs).put("b", e.endMs)
                    .put("f", e.fromMps).put("to", e.toMps).put("p", e.peakMps2)
            }))
        }.toString()

    /** Adds [data] to the end of the finished MP4 [file]. */
    fun append(file: File, data: DriveData) {
        val json = toJson(data)
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(json.toByteArray()) } }.toByteArray()
        val size = 8 + 16 + gz.size
        RandomAccessFile(file, "rw").use { f ->
            f.seek(f.length())
            f.writeInt(size)
            f.write("uuid".toByteArray())
            f.write(ID)
            f.write(gz)
        }
    }

    /** Reads the driving data from a video, or null if it has none (or it was lost when sending). */
    fun read(context: Context, uri: Uri): DriveData? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).channel.use { readFrom(it) }
        }
    }.onFailure { Log.w(TAG, "read failed", it) }.getOrNull()

    private fun readFrom(ch: FileChannel): DriveData? {
        val end = ch.size()
        var pos = 0L
        val head = ByteBuffer.allocate(16)
        while (pos + 8 <= end) {
            head.clear().limit(8); ch.read(head, pos); head.flip()
            if (head.remaining() < 8) return null
            var size = head.int.toLong() and 0xffffffffL
            val type = String(ByteArray(4).also { head.get(it) })
            var headerLen = 8
            if (size == 1L) {
                head.clear().limit(8); ch.read(head, pos + 8); head.flip()
                size = head.long; headerLen = 16
            } else if (size == 0L) size = end - pos
            if (size < headerLen || pos + size > end) return null
            if (type == "uuid" && size > headerLen + 16 && size < 8_000_000) {
                val buf = ByteBuffer.allocate((size - headerLen).toInt())
                ch.read(buf, pos + headerLen); buf.flip()
                val id = ByteArray(16).also { buf.get(it) }
                if (id.contentEquals(ID)) {
                    val gz = ByteArray(buf.remaining()).also { buf.get(it) }
                    return parse(String(GZIPInputStream(ByteArrayInputStream(gz)).readBytes()))
                }
            }
            pos += size
        }
        return null
    }

    internal fun parse(text: String): DriveData? {
        val j = JSONObject(text)
        if (j.optInt("v") != VERSION) return null
        val t = j.getJSONArray("t"); val s = j.getJSONArray("s"); val c = j.optJSONArray("c")
        val samples = (0 until minOf(t.length(), s.length())).map { i ->
            val course = c?.optInt(i, -1)?.takeIf { it >= 0 }?.let { it / 10.0 } ?: Double.NaN
            SpeedSample(t.getLong(i), s.getInt(i) / 100.0, course)
        }
        val ev = j.optJSONArray("events") ?: JSONArray()
        val events = (0 until ev.length()).mapNotNull { i ->
            val e = ev.getJSONObject(i)
            val kind = runCatching { EventKind.valueOf(e.getString("k")) }.getOrNull() ?: return@mapNotNull null
            DrivingEvent(kind, e.getLong("a"), e.getLong("b"), e.getDouble("f"), e.getDouble("to"), e.getDouble("p"))
        }
        return DriveData(
            title = j.optString("title"),
            start = LocalDateTime.parse(j.getString("start")),
            lengthMs = j.getLong("lengthMs"),
            speed = TripSpeed(samples, events),
            driver = j.optString("driver").takeIf { it.isNotEmpty() }?.let { d -> runCatching { Driver.valueOf(d) }.getOrNull() },
        )
    }

    /** A shared video stands in as a one-clip trip so the preview and Progress pages can show it. */
    fun asTrip(uri: Uri, data: DriveData): Trip =
        Trip(listOf(Clip(data.start, uri, null, "", SHARED_PREFIX + data.start)))

    const val SHARED_PREFIX = "shared:"
}

/**
 * Videos opened on this phone (sent by someone else), kept so their scores appear on the Progress page
 * even without the SD card. Stored as small JSON files in the app's own storage.
 */
class SharedVideos(context: Context) {
    private val dir = File(context.filesDir, "shared").apply { mkdirs() }

    data class Entry(val uri: Uri, val data: DriveData)

    fun save(uri: Uri, data: DriveData, json: String) {
        val o = JSONObject().put("uri", uri.toString()).put("data", JSONObject(json))
        File(dir, data.start.toString().replace(':', '-') + ".json").writeText(o.toString())
    }

    fun all(): List<Entry> = dir.listFiles { f -> f.extension == "json" }.orEmpty().mapNotNull { f ->
        runCatching {
            val o = JSONObject(f.readText())
            val data = DriveDataFile.parse(o.getJSONObject("data").toString()) ?: return@runCatching null
            Entry(Uri.parse(o.getString("uri")), data)
        }.getOrNull()
    }.sortedByDescending { it.data.start }

    fun setDriver(start: LocalDateTime, driver: Driver?) {
        val f = File(dir, start.toString().replace(':', '-') + ".json")
        if (!f.exists()) return
        val o = JSONObject(f.readText())
        val d = o.getJSONObject("data")
        if (driver == null) d.remove("driver") else d.put("driver", driver.name)
        f.writeText(o.toString())
    }
}

