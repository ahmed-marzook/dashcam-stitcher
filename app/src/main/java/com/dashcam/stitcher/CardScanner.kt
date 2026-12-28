package com.dashcam.stitcher

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs

/** The dashcam's recording folders. NORMAL is ordinary driving. */
enum class Source(val folder: String, val label: String) {
    NORMAL("NORMAL", "Driving"),
    PARKING("PARKING", "Parking"),
    MANUAL("MANUAL", "Manual"),
    IMPACT("IMPACT", "Impact"),
}

/**
 * One recording slot (usually 1 minute) with its front and interior files.
 * [start] is already corrected to the phone's time zone; [name] is the folder name as the dashcam wrote it.
 */
data class Clip(val start: LocalDateTime, val front: Uri?, val interior: Uri?, val dirId: String, val name: String)

/** Time zones the dashcam's clock might be set to. */
enum class DashcamClock(val label: String, val zone: ZoneId?) {
    JAPAN("Japan time (GMT+9)", ZoneId.of("Asia/Tokyo")),
    UTC("GMT / UTC", ZoneOffset.UTC),
    PHONE("Same as this phone", null), // no correction
}

/** A run of clips with no gap longer than [GAP_MINUTES] between them. */
data class Trip(val clips: List<Clip>) {
    val start: LocalDateTime get() = clips.first().start
    val end: LocalDateTime get() = clips.last().start.plusMinutes(1)
    val minutes: Long get() = Duration.between(start, end).toMinutes()
}

const val GAP_MINUTES = 3L
private val FOLDER_NAME = Regex("""^\d{12}$""")
private val STAMP = DateTimeFormatter.ofPattern("yyMMddHHmmss")

/**
 * Reads the card through the Storage Access Framework. The card is only read.
 * Layout: <card>/NORMAL/<yyMMddHHmmss>/<yyMMddHHmmss>_FR.MP4 and ..._IN.MP4
 */
class CardScanner(private val context: Context) {

    /** [size] is the file size in bytes when the provider reports it (null for folders / unknown). */
    private data class Doc(val id: String, val name: String, val isDir: Boolean, val size: Long? = null)

    private fun list(tree: Uri, parentId: String): List<Doc> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = mutableListOf<Doc>()
        context.contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out += Doc(
                    id = c.getString(0),
                    name = c.getString(1) ?: "",
                    isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = if (c.columnCount > 3 && !c.isNull(3)) c.getLong(3) else null,
                )
            }
        }
        return out
    }

    /** True if the chosen folder looks like the dashcam card (has a NORMAL folder). */
    suspend fun looksLikeCard(tree: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            list(tree, rootId).any { it.isDir && it.name.equals(Source.NORMAL.folder, true) }
        }.getOrDefault(false)
    }

    /** Returns all trips in [source], newest first. */
    suspend fun scan(tree: Uri, source: Source, clock: DashcamClock): List<Trip> = withContext(Dispatchers.IO) {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val folder = list(tree, rootId).firstOrNull { it.isDir && it.name.equals(source.folder, true) }
            ?: return@withContext emptyList()

        val clipDirs = list(tree, folder.id).filter { it.isDir && FOLDER_NAME.matches(it.name) }

        // Listing each clip folder is one query; run a few at a time to keep USB readers fast.
        val gate = Semaphore(6)
        val clips = coroutineScope {
            clipDirs.map { dir ->
                async {
                    gate.withPermit {
                        val stamped = runCatching { LocalDateTime.parse(dir.name, STAMP) }.getOrNull()
                            ?: return@withPermit null
                        // Convert from the dashcam's clock to this phone's local time.
                        val start = clock.zone?.let {
                            stamped.atZone(it).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()
                        } ?: stamped
                        var front: Uri? = null
                        var interior: Uri? = null
                        for (f in list(tree, dir.id)) {
                            if (f.isDir) continue
                            val n = f.name.uppercase()
                            if (!n.endsWith(".MP4")) continue
                            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, f.id)
                            when {
                                n.endsWith("_FR.MP4") -> front = uri
                                n.endsWith("_IN.MP4") -> interior = uri
                            }
                        }
                        if (front == null && interior == null) null else Clip(start, front, interior, dir.id, dir.name)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        groupIntoTrips(clips.sortedBy { it.start }).reversed()
    }

    private val thumbs = android.util.LruCache<String, Bitmap>(80)

    /**
     * The dashcam's own still for a clip (in <clip>/.INFO/<clip>_FR.JPG), or a frame from the video
     * if that's missing. Small, cached, and null if neither can be read.
     */
    suspend fun thumbnail(tree: Uri, clip: Clip, front: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        val key = clip.name + front
        thumbs.get(key)?.let { return@withContext it }
        val suffix = if (front) "_FR.JPG" else "_IN.JPG"
        val bmp = runCatching {
            val info = list(tree, clip.dirId).firstOrNull { it.isDir && it.name.equals(".INFO", true) }
            val jpg = info?.let { list(tree, it.id).firstOrNull { f -> f.name.uppercase().endsWith(suffix) } }
            jpg?.let {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, it.id)
                context.contentResolver.openInputStream(uri)?.use { s ->
                    BitmapFactory.decodeStream(s, null, BitmapFactory.Options().apply { inSampleSize = 2 })
                }
            }
        }.getOrNull() ?: runCatching {
            val uri = (if (front) clip.front else clip.interior) ?: return@runCatching null
            val r = android.media.MediaMetadataRetriever()
            try {
                r.setDataSource(context, uri)
                r.getScaledFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
            } finally { r.release() }
        }.getOrNull()
        bmp?.also { thumbs.put(key, it) }
    }

    /**
     * Quick health check of the card: capacity/free space, recovered fragments in LOST.DIR, and
     * damaged-looking clips in [source]. Read-only, runs on IO, never throws (unknowns degrade to 0/null).
     */
    suspend fun health(tree: Uri, source: Source): CardHealth = withContext(Dispatchers.IO) {
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
        val top = rootId?.let { id -> runCatching { list(tree, id) }.getOrNull() }.orEmpty()

        // LOST.DIR: Android moves recovered fragments here after file system errors.
        val lostDirFiles = runCatching {
            top.firstOrNull { it.isDir && it.name.equals("LOST.DIR", true) }
                ?.let { list(tree, it.id).size } ?: 0
        }.getOrDefault(0)

        var incomplete = 0
        var tiny = 0
        var unreadable = 0
        var sampleFileId: String? = null
        runCatching {
            val folder = top.firstOrNull { it.isDir && it.name.equals(source.folder, true) }
            if (folder != null) {
                val clipDirs = list(tree, folder.id).filter { it.isDir && FOLDER_NAME.matches(it.name) }
                // The newest clip may still be short (recording stopped mid-minute), so don't judge its size.
                val newest = clipDirs.maxOfOrNull { it.name }
                val gate = Semaphore(6)
                // Per folder: Triple(incomplete?, tiny file count, a file id) or null if unreadable.
                val results = coroutineScope {
                    clipDirs.map { dir ->
                        async {
                            gate.withPermit {
                                runCatching {
                                    val files = list(tree, dir.id).filter { !it.isDir && it.name.uppercase().endsWith(".MP4") }
                                    val hasFr = files.any { it.name.uppercase().endsWith("_FR.MP4") }
                                    val hasIn = files.any { it.name.uppercase().endsWith("_IN.MP4") }
                                    val small = if (dir.name == newest) 0
                                    else files.count { f -> f.size != null && f.size < TINY_CLIP_BYTES }
                                    Triple(hasFr != hasIn, small, files.firstOrNull()?.id)
                                }.getOrNull()
                            }
                        }
                    }.awaitAll()
                }
                for (r in results) {
                    if (r == null) { unreadable++; continue }
                    if (r.first) incomplete++
                    tiny += r.second
                    if (sampleFileId == null) sampleFileId = r.third
                }
            }
        }

        val (capacity, free) = rootSpace(tree, rootId)
            ?: sampleFileId?.let { fileSpace(tree, it) }
            ?: Pair(null, null)

        CardHealth(
            capacityBytes = capacity,
            freeBytes = free,
            lostDirFiles = lostDirFiles,
            incompleteClips = incomplete,
            tinyClips = tiny,
            unreadableFolders = unreadable,
        )
    }

    /** Capacity and free bytes from the provider's roots table, or null if not available to us. */
    private fun rootSpace(tree: Uri, treeDocId: String?): Pair<Long?, Long?>? = runCatching {
        if (treeDocId == null) return@runCatching null
        val authority = tree.authority ?: return@runCatching null
        val cols = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_CAPACITY_BYTES,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )
        var best: Pair<Long?, Long?>? = null
        var bestLen = -1
        context.contentResolver.query(DocumentsContract.buildRootsUri(authority), cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val docId = if (c.isNull(1)) continue else c.getString(1)
                if (docId.isEmpty() || !(treeDocId == docId || treeDocId.startsWith(docId))) continue
                if (docId.length <= bestLen) continue
                bestLen = docId.length
                val cap = if (c.isNull(2)) null else c.getLong(2).takeIf { it > 0 }
                val avail = if (c.isNull(3)) null else c.getLong(3).takeIf { it >= 0 }
                best = Pair(cap, avail)
            }
        }
        best?.takeIf { it.first != null || it.second != null }
    }.getOrNull()

    /** Fallback: statvfs on an open file of the card tells us the size of its file system. */
    private fun fileSpace(tree: Uri, fileId: String): Pair<Long?, Long?>? = runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, fileId)
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val st = android.system.Os.fstatvfs(pfd.fileDescriptor)
            val cap = st.f_blocks * st.f_frsize
            val free = st.f_bavail * st.f_frsize
            if (cap > 0) Pair<Long?, Long?>(cap, free) else null
        }
    }.getOrNull()

    private val speeds = android.util.LruCache<String, TripSpeed>(24)

    /**
     * GPS speed and driving events for [trip], from the dashcam's logs at
     * <card>/NMEA/<SOURCE>/<clip>/<clip>.NMEA (folder name = clip name; nearest within ±30 s as a fallback).
     * Runs on IO, never throws, cached; returns [TripSpeed.EMPTY] if there is no GPS data.
     */
    suspend fun speed(tree: Uri, source: Source, trip: Trip): TripSpeed = withContext(Dispatchers.IO) {
        if (trip.clips.isEmpty()) return@withContext TripSpeed.EMPTY
        val key = "$tree|${source.name}|${trip.start}|${trip.clips.size}"
        speeds.get(key)?.let { return@withContext it }
        try {
            val samples = loadSpeedSamples(tree, source, trip)
            TripSpeed(samples, detectEvents(samples)).also { speeds.put(key, it) }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            TripSpeed.EMPTY // not cached: the card may just have been busy
        }
    }

    private suspend fun loadSpeedSamples(tree: Uri, source: Source, trip: Trip): List<SpeedSample> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val nmea = list(tree, rootId).firstOrNull { it.isDir && it.name.equals(NMEA_FOLDER, true) }
            ?: return emptyList()
        val srcDir = list(tree, nmea.id).firstOrNull { it.isDir && it.name.equals(source.folder, true) }
            ?: return emptyList()
        // Entries named <yyMMddHHmmss>... : normally one folder per clip, but accept loose files too.
        val byStamp: Map<String, List<Doc>> = list(tree, srcDir.id)
            .mapNotNull { d -> d.name.take(12).takeIf { FOLDER_NAME.matches(it) }?.let { it to d } }
            .groupBy({ it.first }, { it.second })
        if (byStamp.isEmpty()) return emptyList()
        val stampTimes = byStamp.keys.mapNotNull { k ->
            runCatching { LocalDateTime.parse(k, STAMP) }.getOrNull()?.let { k to it }
        }

        fun docsFor(clip: Clip): List<Doc>? {
            byStamp[clip.name]?.let { return it }
            val t = runCatching { LocalDateTime.parse(clip.name, STAMP) }.getOrNull() ?: return null
            val nearest = stampTimes.minByOrNull { abs(Duration.between(t, it.second).seconds) } ?: return null
            if (abs(Duration.between(t, nearest.second).seconds) > NMEA_MATCH_SECONDS) return null
            return byStamp[nearest.first]
        }

        val gate = Semaphore(4)
        val perClip = coroutineScope {
            trip.clips.map { clip ->
                async {
                    gate.withPermit {
                        val docs = docsFor(clip) ?: return@withPermit emptyList<SpeedSample>()
                        val offsetMs = Duration.between(trip.start, clip.start).toMillis()
                        runCatching { clipSpeedSamples(tree, docs, offsetMs) }.getOrDefault(emptyList())
                    }
                }
            }.awaitAll()
        }
        return mergeClipSamples(perClip)
    }

    /** Reads every plausible text file for one clip; RMC fixes if any, else VTG. */
    private fun clipSpeedSamples(tree: Uri, docs: List<Doc>, offsetMs: Long): List<SpeedSample> {
        val files = docs
            .flatMap { d -> if (d.isDir) list(tree, d.id).filter { !it.isDir } else listOf(d) }
            .filter { f ->
                val n = f.name.uppercase()
                (f.size ?: 0L) <= MAX_NMEA_BYTES && !n.startsWith(".") && NOT_NMEA_EXT.none { n.endsWith(it) }
            }
            .sortedBy { it.name.uppercase() }
        val rmc = mutableListOf<NmeaFix>()
        val vtg = mutableListOf<NmeaFix>()
        for (f in files) {
            val text = readSmallTextFile(tree, f.id) ?: continue
            val parsed = parseNmea(text.lineSequence())
            rmc += parsed.rmc
            vtg += parsed.vtg
        }
        return fixesToSamples(if (rmc.isNotEmpty()) rmc else vtg, offsetMs)
    }

    /** The file as ASCII text, or null if unreadable, larger than [MAX_NMEA_BYTES] or binary-looking. */
    private fun readSmallTextFile(tree: Uri, fileId: String): String? = runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, fileId)
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                out.write(buf, 0, r)
                if (out.size() > MAX_NMEA_BYTES) return@use null
            }
            val bytes = out.toByteArray()
            // Binary check on the first 4 KB: any NUL, or more than 5% control characters.
            val head = minOf(bytes.size, 4096)
            var control = 0
            for (i in 0 until head) {
                val b = bytes[i].toInt() and 0xFF
                if (b == 0) return@use null
                if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) control++
            }
            if (head > 0 && control * 20 > head) return@use null
            String(bytes, Charsets.ISO_8859_1)
        }
    }.getOrNull()
}

private const val NMEA_FOLDER = "NMEA"

/** A clip with no NMEA folder of its own may use the nearest one whose name is within this many seconds. */
private const val NMEA_MATCH_SECONDS = 30L

/** GPS logs are ~85 KB per minute; anything over this is not one. */
private const val MAX_NMEA_BYTES = 5L * 1024 * 1024

/** Files in an NMEA folder that are certainly not GPS text. */
private val NOT_NMEA_EXT = listOf(".MP4", ".MOV", ".AVI", ".JPG", ".JPEG", ".PNG")

/** An MP4 smaller than this (other than the newest clip) is probably damaged. */
private const val TINY_CLIP_BYTES = 1_000_000L

fun groupIntoTrips(sorted: List<Clip>): List<Trip> {
    if (sorted.isEmpty()) return emptyList()
    val trips = mutableListOf<Trip>()
    var current = mutableListOf(sorted.first())
    for (i in 1 until sorted.size) {
        val gap = Duration.between(sorted[i - 1].start, sorted[i].start).toMinutes()
        if (gap > GAP_MINUTES) {
            trips += Trip(current)
            current = mutableListOf()
        }
        current += sorted[i]
    }
    trips += Trip(current)
    return trips
}
