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

/** Kinds of recording. NORMAL is ordinary driving; each dashcam profile says which folders hold which. */
enum class Source(val label: String) {
    NORMAL("Driving"),
    PARKING("Parking"),
    MANUAL("Manual"),
    IMPACT("Impact"),
}

/**
 * One recording slot (usually 1 minute) with its video files. [front] is the main camera (the front one
 * when the dashcam has one) and [interior] the second camera (interior, or rear when there's no interior
 * camera): see [ScanResult]. [start] is already corrected to the phone's time zone; [name] is the clip's
 * folder name (one folder per clip) or its time stamp as the dashcam wrote it.
 */
data class Clip(
    val start: LocalDateTime, val front: Uri?, val interior: Uri?, val dirId: String, val name: String,
    val third: Uri? = null,   // a third camera (rear, on front + interior + rear dashcams)
)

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
private val NAME_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

/** Trips found on the card, and which camera fills each of the two video slots on this card. */
data class ScanResult(val trips: List<Trip>, val main: CamRole, val second: CamRole?, val third: CamRole? = null)

/**
 * Reads the card through the Storage Access Framework, following a [DashcamProfile]. The card is only read.
 * STZ-DR900 example: <card>/NORMAL/<yyMMddHHmmss>/<yyMMddHHmmss>_FR.MP4 and ..._IN.MP4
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

    /** Finds a folder by a path like "DCIM/Movie" (any letter case), or null. */
    private fun resolve(tree: Uri, rootId: String, path: String): Doc? {
        var cur = Doc(rootId, "", isDir = true)
        for (part in path.split('/').filter { it.isNotEmpty() }) {
            cur = list(tree, cur.id).firstOrNull { it.isDir && it.name.equals(part, true) } ?: return null
        }
        return cur
    }

    /**
     * The profile that fits the card: [chosen] if it fits, otherwise (when [chosen] is null = auto-detect)
     * the first of [profiles] whose folders exist and whose clip names match. Null if none fits.
     */
    suspend fun detect(tree: Uri, profiles: List<DashcamProfile>, chosen: DashcamProfile?): DashcamProfile? =
        withContext(Dispatchers.IO) {
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return@withContext null
            (if (chosen != null) listOf(chosen) else profiles).firstOrNull { p -> runCatching { fits(tree, rootId, p) }.getOrDefault(false) }
        }

    private fun fits(tree: Uri, rootId: String, p: DashcamProfile): Boolean {
        if (p.detect.any { resolve(tree, rootId, it) == null }) return false
        // An empty card still counts; otherwise at least one recording must be named the way this camera names them.
        val folders = p.sources.values.flatten().mapNotNull { resolve(tree, rootId, it) }
        if (folders.isEmpty()) return false
        val names = folders.flatMap { f -> list(tree, f.id).take(40).filter { it.isDir == p.folderPerClip }.map { it.name } }
        return names.isEmpty() || names.any { p.timeOf(it) != null }
    }

    /** One recording slot before time-zone correction, with every file the camera wrote for it. */
    private class RawClip(val stamped: LocalDateTime, val name: String, val dirId: String) {
        val files = mutableMapOf<CamRole, Doc>()
        var listFailed = false
    }

    /** All recording slots in [source]'s folders, oldest first. */
    private suspend fun rawClips(tree: Uri, profile: DashcamProfile, source: Source): List<RawClip> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val folders = profile.sources[source].orEmpty().mapNotNull { resolve(tree, rootId, it) }
        val out = mutableListOf<RawClip>()
        for (folder in folders) {
            val entries = list(tree, folder.id)
            if (profile.folderPerClip) {
                // Listing each clip folder is one query; run a few at a time to keep USB readers fast.
                val gate = Semaphore(6)
                out += coroutineScope {
                    entries.filter { it.isDir }.mapNotNull { dir -> profile.timeOf(dir.name)?.let { dir to it } }.map { (dir, t) ->
                        async {
                            gate.withPermit {
                                val raw = RawClip(t, dir.name, dir.id)
                                val files = runCatching { list(tree, dir.id) }.getOrNull()
                                if (files == null) raw.listFailed = true
                                files.orEmpty().filter { !it.isDir }.forEach { f -> profile.roleOf(f.name)?.let { raw.files.putIfAbsent(it, f) } }
                                raw
                            }
                        }
                    }.awaitAll()
                }
            } else {
                // All cameras' files side by side: group them by the time in their names.
                val byTime = linkedMapOf<LocalDateTime, RawClip>()
                for (f in entries) {
                    if (f.isDir) continue
                    val t = profile.timeOf(f.name) ?: continue
                    val role = profile.roleOf(f.name) ?: continue
                    byTime.getOrPut(t) { RawClip(t, t.format(NAME_STAMP), folder.id) }.files.putIfAbsent(role, f)
                }
                out += byTime.values
            }
        }
        return out.sortedBy { it.stamped }
    }

    /** Which cameras fill the two video slots, from the cameras actually found on the card. */
    private fun slots(raw: List<RawClip>): Triple<CamRole, CamRole?, CamRole?> {
        val seen = raw.flatMap { it.files.keys }.toSet()
        val main = when {
            CamRole.FRONT in seen || seen.isEmpty() -> CamRole.FRONT
            CamRole.REAR in seen -> CamRole.REAR
            else -> CamRole.INTERIOR
        }
        val second = listOf(CamRole.INTERIOR, CamRole.REAR).firstOrNull { it in seen && it != main }
        val third = CamRole.entries.firstOrNull { it in seen && it != main && it != second }
        return Triple(main, second, third)
    }

    /** Returns all trips in [source], newest first, and which cameras the card has. */
    suspend fun scan(tree: Uri, profile: DashcamProfile, source: Source, clock: DashcamClock): ScanResult = withContext(Dispatchers.IO) {
        val raw = rawClips(tree, profile, source)
        val (main, second, third) = slots(raw)
        val clips = raw.mapNotNull { r ->
            val front = r.files[main]?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            val inner = second?.let { r.files[it] }?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            val extra = third?.let { r.files[it] }?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id) }
            if (front == null && inner == null) return@mapNotNull null
            // Convert from the dashcam's clock to this phone's local time.
            val start = clock.zone?.let {
                r.stamped.atZone(it).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()
            } ?: r.stamped
            Clip(start, front, inner, r.dirId, r.name, extra)
        }
        ScanResult(groupIntoTrips(clips.sortedBy { it.start }).reversed(), main, second, third)
    }

    private val thumbs = android.util.LruCache<String, Bitmap>(80)

    /**
     * A small still for a clip: the dashcam's own (DR900: <clip>/.INFO/<clip>_FR.JPG) when the profile has them,
     * else a frame from the video. Cached, and null if neither can be read.
     */
    suspend fun thumbnail(tree: Uri, profile: DashcamProfile?, clip: Clip, front: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        val key = clip.name + front
        thumbs.get(key)?.let { return@withContext it }
        val bmp = runCatching {
            if (profile?.infoThumbnails != true) return@runCatching null
            val videoName = (if (front) clip.front else clip.interior)?.let { DocumentsContract.getDocumentId(it).substringAfterLast('/') }
                ?: return@runCatching null
            val stem = videoName.substringBeforeLast('.').uppercase()
            val info = list(tree, clip.dirId).firstOrNull { it.isDir && it.name.equals(".INFO", true) }
            val jpg = info?.let { list(tree, it.id).firstOrNull { f -> f.name.uppercase() == "$stem.JPG" } }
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
     * The card's folder and file names (no contents), up to 3 levels deep, for someone adding support for an
     * unknown dashcam. Never includes what's inside files, so no video and no GPS positions.
     */
    suspend fun describeLayout(tree: Uri): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        fun walk(id: String, depth: Int) {
            val kids = runCatching { list(tree, id) }.getOrNull() ?: run { sb.append("  ".repeat(depth)).append("(unreadable)\n"); return }
            val sorted = kids.filterNot { it.name.equals("System Volume Information", true) || it.name.equals("LOST.DIR", true) }
                .sortedWith(compareBy({ !it.isDir }, { it.name.uppercase() }))
            val shown = if (sorted.size > 14) sorted.take(6) + sorted.takeLast(4) else sorted
            for ((i, d) in shown.withIndex()) {
                if (sorted.size > 14 && i == 6) sb.append("  ".repeat(depth)).append("… ${sorted.size - 10} more …\n")
                sb.append("  ".repeat(depth)).append(d.name)
                if (d.isDir) sb.append("/") else d.size?.let { sb.append("  (${it / 1024} KB)") }
                sb.append("\n")
                if (d.isDir && depth < 3) walk(d.id, depth + 1)
            }
        }
        runCatching { walk(DocumentsContract.getTreeDocumentId(tree), 0) }
        sb.toString()
    }

    /**
     * Quick health check of the card: capacity/free space, recovered fragments in LOST.DIR, and
     * damaged-looking clips in [source]. Read-only, runs on IO, never throws (unknowns degrade to 0/null).
     */
    suspend fun health(tree: Uri, profile: DashcamProfile, source: Source): CardHealth = withContext(Dispatchers.IO) {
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
            val raw = rawClips(tree, profile, source)
            val (main, second) = slots(raw)
            // The newest clip may still be short (recording stopped mid-minute), so don't judge its size.
            val newest = raw.lastOrNull()
            for (r in raw) {
                if (r.listFailed) { unreadable++; continue }
                if (second != null && (main in r.files) != (second in r.files)) incomplete++
                if (r !== newest) tiny += r.files.values.count { f -> f.size != null && f.size < TINY_CLIP_BYTES }
                if (sampleFileId == null) sampleFileId = r.files.values.firstOrNull()?.id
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
    suspend fun speed(tree: Uri, profile: DashcamProfile, source: Source, trip: Trip): TripSpeed = withContext(Dispatchers.IO) {
        if (trip.clips.isEmpty() || !profile.hasGps) return@withContext TripSpeed.EMPTY
        val key = "$tree|${profile.id}|${source.name}|${trip.start}|${trip.clips.size}"
        speeds.get(key)?.let { return@withContext it }
        try {
            val samples = when (profile.gps) {
                GpsKind.NMEA_FOLDER -> loadSpeedSamples(tree, profile, source, trip)
                GpsKind.NOVATEK -> loadEmbeddedSamples(trip)
                GpsKind.NONE -> emptyList()
            }
            TripSpeed(samples, detectEvents(samples)).also { speeds.put(key, it) }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            TripSpeed.EMPTY // not cached: the card may just have been busy
        }
    }

    /** GPS embedded in each clip's main-camera MP4 (Novatek "freeGPS"). */
    private suspend fun loadEmbeddedSamples(trip: Trip): List<SpeedSample> {
        val gate = Semaphore(2)
        val perClip = coroutineScope {
            trip.clips.map { clip ->
                async {
                    gate.withPermit {
                        val uri = clip.front ?: clip.interior ?: return@withPermit emptyList<SpeedSample>()
                        val offsetMs = Duration.between(trip.start, clip.start).toMillis()
                        runCatching {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                                java.io.FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                                    fixesToSamples(readFreeGps(ch), offsetMs)
                                }
                            }
                        }.getOrNull().orEmpty()
                    }
                }
            }.awaitAll()
        }
        return mergeClipSamples(perClip)
    }

    private suspend fun loadSpeedSamples(tree: Uri, profile: DashcamProfile, source: Source, trip: Trip): List<SpeedSample> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        // NMEA/<same folder name as the recordings>, e.g. NMEA/NORMAL.
        val srcName = profile.sources[source]?.firstOrNull()?.substringAfterLast('/') ?: return emptyList()
        val srcDir = resolve(tree, rootId, "${profile.nmeaFolder}/$srcName") ?: return emptyList()
        // Entries named like the clips: normally one folder per clip, but accept loose files too.
        val byStamp: Map<String, List<Doc>> = list(tree, srcDir.id)
            .mapNotNull { d -> d.name.substringBefore('.').takeIf { profile.timeOf(it) != null }?.let { it to d } }
            .groupBy({ it.first }, { it.second })
        if (byStamp.isEmpty()) return emptyList()
        val stampTimes = byStamp.keys.mapNotNull { k -> profile.timeOf(k)?.let { k to it } }

        fun docsFor(clip: Clip): List<Doc>? {
            byStamp[clip.name]?.let { return it }
            val t = profile.timeOf(clip.name) ?: return null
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
