package com.dashcam.stitcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.RectF
import android.net.Uri
import androidx.media3.common.util.Size
import androidx.media3.effect.OverlayEffect
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.VideoEncoderSettings
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class SavedVideo(val name: String, val uri: Uri)

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(
        val step: Int,          // 1-based
        val steps: Int,
        val label: String,      // "Front", "Interior", "Both"
        val percent: Int?,      // null while unknown
        val saving: Boolean,    // copying into the gallery
        val detail: String? = null, // e.g. "Copying from card: 12 of 108"
    ) : ExportState
    data class Finished(
        val saved: List<SavedVideo>,
        val errors: List<String>,
        val cancelled: Boolean,
        val details: String,    // full technical report, for "Copy details"
    ) : ExportState
}

/** Shared between the screen and the background service. */
object ExportManager {
    internal val _state = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = _state
    internal var pending: List<ExportRequest>? = null

    /** One request per trip; each makes its own set of videos. */
    fun start(context: Context, requests: List<ExportRequest>) {
        if (requests.isEmpty()) return
        pending = requests
        _state.value = ExportState.Running(1, requests.sumOf { it.outputs.size }, "", null, false)
        context.startForegroundService(Intent(context, ExportService::class.java))
    }

    fun cancel(context: Context) {
        context.startService(Intent(context, ExportService::class.java).setAction(ExportService.ACTION_CANCEL))
    }

    fun dismiss() {
        if (_state.value is ExportState.Finished) _state.value = ExportState.Idle
    }
}

/** Runs the exports in the foreground so they keep going with the screen off. */
@OptIn(UnstableApi::class)
class ExportService : Service() {

    companion object {
        const val ACTION_CANCEL = "cancel"
        private const val CHANNEL = "export"
        private const val NOTE_ID = 1
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var transformer: Transformer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            transformer?.cancel()
            job?.cancel()
            return START_NOT_STICKY
        }
        val request = ExportManager.pending
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        // Called directly: ServiceCompat drops service types newer than it knows about.
        startForeground(NOTE_ID, notification("Starting…", null), type)
        if (request == null || job?.isActive == true) {
            if (job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        ExportManager.pending = null
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DashcamStitcher:export")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        job = scope.launch { runAll(request) }
        return START_NOT_STICKY
    }

    private suspend fun runAll(requests: List<ExportRequest>) {
        val saved = mutableListOf<SavedVideo>()
        val errors = mutableListOf<String>()
        val details = StringBuilder()
        var cancelled = false
        val dir = File(getExternalFilesDir(null), "exports").apply { mkdirs() }
        // Leftovers from an export that was cut short (phone off, app killed) go too.
        dir.listFiles()?.forEach { it.delete() }
        val staging = File(getExternalFilesDir(null), "staging")
        staging.deleteRecursively()
        val steps = requests.sumOf { it.outputs.size }
        var step = 0
        try {
            for (original in requests) {
                // 1) Copy this trip's clips onto the phone, so a wobbly card reader can't spoil the export.
                val request = try {
                    stage(original, staging) { detail, percent ->
                        ExportManager._state.value =
                            ExportState.Running(step + 1, steps, original.title, percent, false, detail)
                        notify("${original.title}: $detail", percent)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors += "${original.title}: ${shortReason(e)}"
                    details.append("=== ${original.title} – copying from card\n").append(fullReport(e)).append("\n")
                    step += original.outputs.size
                    staging.deleteRecursively()
                    continue
                }

                // 2) Make each video from the copies.
                try {
                    for (output in request.outputs) {
                        step++
                        val kind = when {
                            output == Output.FRONT -> request.mainLabel
                            output == Output.INTERIOR -> request.secondLabel
                            request.layout == Layout.PIP -> "Both"
                            else -> "Both ${request.layout.label.lowercase()}"
                        }
                        val small = request.quality.suffix + when (request.speedMode) {
                            SpeedMode.NORMAL -> ""
                            SpeedMode.QUIET_FAST -> " sped up"
                            SpeedMode.HIGHLIGHTS -> " highlights"
                        }
                        val name = "Dashcam ${request.title} $kind$small.mp4"
                        val label = "${request.title} $kind$small"
                        val thisStep = step
                        val update = { percent: Int?, saving: Boolean ->
                            ExportManager._state.value = ExportState.Running(thisStep, steps, label, percent, saving)
                            val text = if (saving) "Saving $label to gallery…"
                            else "Making $label ($thisStep of $steps)"
                            notify(text, percent)
                        }
                        update(null, false)
                        val temp = File(dir, name)
                        try {
                            checkSpace(dir, request, output)
                            val pieces = exportOne(request, output, temp) { update(it, false) }
                            embedDriveData(request, pieces, temp, label)
                            update(null, true)
                            saved += SavedVideo(name, saveToGallery(this, temp, name))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            errors += "$label: ${shortReason(e)}"
                            details.append("=== $label (${request.clips.size} clips, ")
                                .append("${request.clips.first().start} to ${request.clips.last().start})\n")
                                .append(fullReport(e)).append("\n")
                        } finally {
                            temp.delete()
                        }
                    }
                } finally {
                    staging.deleteRecursively()
                }
            }
        } catch (e: CancellationException) {
            cancelled = true
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            staging.deleteRecursively()
            val report = if (details.isEmpty()) "" else buildString {
                append("Dashcam Stitcher ${runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()} on ${Build.MANUFACTURER} ${Build.MODEL}, ")
                append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
                append("Free space: ${"%.1f".format(StatFs(dir.path).availableBytes / 1e9)} GB\n\n")
                append(details)
            }
            if (report.isNotEmpty()) {
                runCatching { File(getExternalFilesDir(null), "last-error.txt").writeText(report) }
            }
            ExportManager._state.value = ExportState.Finished(saved, errors, cancelled, report)
            finish(saved.size, errors.size, cancelled)
        }
    }

    /** The card vanished and didn't come back while we waited. */
    private class CardGoneException(cause: Throwable) : Exception(
        "The SD card disconnected from the phone and didn't come back. " +
            "Push the card reader in firmly (or try another reader), then try again.", cause,
    )

    /**
     * Copies the clips this request needs into [staging] and returns the request pointing at the copies.
     * If the card drops out, waits up to 3 minutes for it to come back, then carries on.
     */
    private suspend fun stage(
        request: ExportRequest,
        staging: File,
        onProgress: (String, Int?) -> Unit,
    ): ExportRequest {
        staging.mkdirs()
        val needFront = request.outputs.any { it == Output.FRONT || it == Output.BOTH }
        val needInterior = request.outputs.any { it == Output.INTERIOR || it == Output.BOTH }
        val jobs = request.clips.flatMap { c ->
            listOfNotNull(
                c.front?.takeIf { needFront }?.let { Triple(c, true, it) },
                c.interior?.takeIf { needInterior }?.let { Triple(c, false, it) },
            )
        }
        // Space: the copies, plus the finished videos (roughly the same again).
        val needed = jobs.size * 46L * 1024 * 1024 * 2
        val free = StatFs(staging.path).availableBytes
        if (free < needed) {
            error(String.format("Not enough space on the phone: needs about %.1f GB, %.1f GB free", needed / 1e9, free / 1e9))
        }

        val local = HashMap<Pair<String, Boolean>, Uri>()
        jobs.forEachIndexed { i, (clip, front, src) ->
            val dst = File(staging, clip.name + if (front) "_FR.MP4" else "_IN.MP4")
            onProgress("Copying from card: ${i + 1} of ${jobs.size}", i * 100 / jobs.size)
            copyWithRetry(src, dst) { onProgress("Card disconnected – waiting for it to come back…", null) }
            local[clip.name to front] = Uri.fromFile(dst)
        }
        return request.copy(clips = request.clips.map { c ->
            c.copy(front = local[c.name to true], interior = local[c.name to false])
        })
    }

    private suspend fun copyWithRetry(src: Uri, dst: File, onWaiting: () -> Unit) {
        var failures = 0
        while (true) {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(src)!!.use { input ->
                        dst.outputStream().use { out ->
                            val buf = ByteArray(1 shl 20)
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dst.delete()
                if (++failures > 5) throw CardGoneException(e)
                onWaiting()
                if (!waitForCard(src)) throw CardGoneException(e)
            }
        }
    }

    /** Polls until [src] can be opened again (the card is back), for up to 3 minutes. */
    private suspend fun waitForCard(src: Uri): Boolean {
        repeat(90) {
            delay(2000)
            val ok = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openFileDescriptor(src, "r")?.close(); true }.getOrDefault(false)
            }
            if (ok) return true
        }
        return false
    }

    /** Thrown when both the quick join and the re-encode fail, so both reasons are kept. */
    private class BothAttemptsFailed(val quick: Exception, val slow: Exception) : Exception(slow)

    private fun ExportException.reason(): String {
        var root: Throwable = this
        while (root.cause != null && root.cause !== root) root = root.cause!!
        val rootText = if (root === this) "" else
            ": ${root.javaClass.simpleName}" + (root.message?.let { " – $it" } ?: "")
        return "$message ($errorCodeName)$rootText"
    }

    private fun Exception.reasonText(): String {
        val chain = generateSequence(this as Throwable) { t -> t.cause?.takeIf { it !== t } }
        if (this !is CardGoneException && chain.any { it.message?.contains("No root for") == true }) {
            return "The SD card disconnected from the phone. Push the card reader in firmly, then try again."
        }
        return (this as? ExportException)?.reason() ?: (message ?: javaClass.simpleName)
    }

    private fun shortReason(e: Exception): String = when (e) {
        is BothAttemptsFailed -> "quick join failed: ${e.quick.reasonText()}; re-encode failed: ${e.slow.reasonText()}"
        else -> e.reasonText()
    }

    private fun fullReport(e: Exception): String = when (e) {
        is BothAttemptsFailed -> "-- Quick join --\n" + e.quick.stackTraceToString() +
            "\n-- Re-encode --\n" + e.slow.stackTraceToString()
        else -> e.stackTraceToString()
    }

    private fun checkSpace(dir: File, request: ExportRequest, output: Output) {
        // Rough size: 1080p clips are ~45 MB/min front, ~37 MB/min interior.
        val minutes = request.clips.size
        val perMinuteMb = request.quality.mbPerMinute?.toLong() ?: when (output) {
            Output.FRONT -> 46L; Output.INTERIOR -> 38L; Output.BOTH -> 40L
        }
        val needed = minutes * perMinuteMb * 1024 * 1024 * 2 // temp file + gallery copy
        val free = StatFs(dir.path).availableBytes
        if (free < needed) {
            error(String.format("Not enough space on the phone: needs about %.1f GB, %.1f GB free",
                needed / 1e9, free / 1e9))
        }
    }

    /** True when the combined video shows the map in place of a second camera. */
    private fun mapOnly(request: ExportRequest, output: Output) = output == Output.BOTH && request.map?.withCamera == false

    /** The clips that make up [output]'s video. */
    private fun clipsFor(request: ExportRequest, output: Output): List<Clip> = when {
        output == Output.FRONT || mapOnly(request, output) -> request.clips.filter { it.front != null }
        output == Output.INTERIOR -> request.clips.filter { it.interior != null }
        else -> request.clips.filter { it.front != null && it.interior != null }
    }

    /** Where each clip lands in [output]'s video (and the speed plan), for lining up speed data. Null without a trip start. */
    private class Timeline(val pieces: List<TimePiece>, val timing: Timing?)

    private suspend fun timelineFor(request: ExportRequest, output: Output): Timeline? {
        val tripStart = request.tripStart ?: return null
        val clips = clipsFor(request, output).takeIf { it.isNotEmpty() } ?: return null
        val both = output == Output.BOTH && !mapOnly(request, output)
        val durations = clips.map { c ->
            when {
                both -> minOf(Compositions.durationMs(this, c.front!!), Compositions.durationMs(this, c.interior!!))
                output == Output.INTERIOR -> Compositions.durationMs(this, c.interior!!)
                else -> Compositions.durationMs(this, c.front!!)
            }
        }
        val offsets = clips.map { java.time.Duration.between(tripStart, it.start).toMillis() }
        if (request.speedMode == SpeedMode.NORMAL) {
            return Timeline(Compositions.timePieces(durations, offsets, request.firstStartMs, request.lastEndMs), null)
        }
        val speed = request.speed ?: request.marks?.speed ?: request.map?.speed
        val from = offsets.first() + request.firstStartMs
        val to = offsets.last() + (request.lastEndMs ?: durations.last())
        val keep = speed?.turns.orEmpty().map { it.startMs..it.endMs }
        val plan = VideoSpeed.plan(request.speedMode, speed, keep, from, to)
        val pieces = VideoSpeed.pieces(plan, durations, offsets, request.firstStartMs, request.lastEndMs)
        return Timeline(pieces, Timing(plan, offsets))
    }

    /**
     * Where the minimap goes in a frame of [frame] size: a whole cell when it replaces the second camera
     * side by side or stacked, else a box (in the picture-in-picture corner, or a top corner of the main picture).
     */
    private fun mapRect(request: ExportRequest, frame: Size, mapOnly: Boolean): RectF {
        val w = frame.width.toFloat(); val h = frame.height.toFloat()
        if (mapOnly && request.layout == Layout.SIDE_BY_SIDE) return RectF(w / 2, 0f, w, h)
        if (mapOnly && request.layout == Layout.STACKED) return RectF(0f, h / 2, w, h)
        val (cellW, cellH) = when (request.layout) {
            Layout.PIP -> w to h
            Layout.SIDE_BY_SIDE -> w / 2 to h
            Layout.STACKED -> w to h / 2
        }
        val bw = cellW * if (request.layout == Layout.PIP) request.pipSize.fraction else 0.3f
        val bh = bw * 3 / 4
        val m = 0.04f * cellW
        val (right, top) = when {
            mapOnly -> (request.pipCorner == PipCorner.TOP_RIGHT || request.pipCorner == PipCorner.BOTTOM_RIGHT) to
                (request.pipCorner == PipCorner.TOP_LEFT || request.pipCorner == PipCorner.TOP_RIGHT)
            // Beside the camera box: above it when it's at the bottom, across from it when it's at the top.
            request.layout == Layout.PIP -> (request.pipCorner == PipCorner.BOTTOM_RIGHT || request.pipCorner == PipCorner.TOP_LEFT) to true
            else -> true to true
        }
        val x = if (right) cellW - m - bw else m
        val y = if (top) m else cellH - m - bh
        return RectF(x, y, x + bw, y + bh)
    }

    private class Overlays(val effect: androidx.media3.common.Effect?, val pieces: List<TimePiece>?, val mapMissing: Boolean, val timing: Timing?)

    /**
     * The on-screen display and minimap for [output]. Combined and small videos are re-made anyway, so they
     * always get the display; single-camera full-quality ones only when asked (it makes them slower).
     */
    private suspend fun overlays(request: ExportRequest, output: Output, small: Boolean): Overlays {
        val timeline = timelineFor(request, output)
        val pieces = timeline?.pieces
        val list = mutableListOf<androidx.media3.effect.TextureOverlay>()
        val mapOnly = mapOnly(request, output)
        val marks = request.marks?.takeIf { it.speed.hasData }
            ?.takeIf { output == Output.BOTH || small || request.marksOnSingle }
        var mapMissing = false
        val map = request.map
        if (output == Output.BOTH && map != null) {
            val overlay = if (pieces == null) null else {
                val cam = clipsFor(request, output).firstOrNull()?.front?.let { Compositions.sizeOf(this, it) } ?: Size(1920, 1080)
                val frame = Compositions.combinedSize(request.layout, cam, request.quality.height)
                val rect = mapRect(request, frame, mapOnly)
                val fullCell = mapOnly && request.layout != Layout.PIP
                val reserve = if (fullCell && marks != null) (rect.height() * 0.3f).toInt() else 0
                MiniMap.prepare(this, map.speed.samples, map.unit, rect.width().toInt(), rect.height().toInt(),
                    map.tiles, map.hideEndsMeters, reserve)?.let { base ->
                    MiniMapOverlay(base, map.speed.samples, pieces, { size -> mapRect(request, size, mapOnly) }, !fullCell, map.hideEndsMeters)
                }
            }
            if (overlay != null) list += overlay else mapMissing = true
        }
        if (marks != null && pieces != null) {
            val secondInCorner = request.layout == Layout.PIP && output == Output.BOTH
            val avoid = if (secondInCorner) request.pipCorner else null
            val stacked = output == Output.BOTH && request.layout == Layout.STACKED
            list += DrivingMarksOverlay(marks, pieces, avoid, request.pipSize.fraction, stacked)
        }
        return Overlays(if (list.isEmpty()) null else OverlayEffect(list), pieces, mapMissing, timeline?.timing)
    }

    /** Adds the speed data to the finished video so it can be opened in the app on another phone. */
    private suspend fun embedDriveData(request: ExportRequest, pieces: List<TimePiece>?, file: File, label: String) {
        val speed = request.speed?.takeIf { it.hasData } ?: return
        val tripStart = request.tripStart ?: return
        if (pieces == null) return
        runCatching {
            val length = Compositions.durationMs(this, Uri.fromFile(file))
            DriveDataFile.forVideo(label, tripStart, speed, pieces, length, request.driver)?.let { DriveDataFile.append(file, it) }
        }.onFailure { android.util.Log.w("ExportService", "couldn't add driving data", it) }
    }

    /** Makes one video; returns where each clip landed in it (for the driving data), if known. */
    private suspend fun exportOne(request: ExportRequest, output: Output, file: File, onProgress: (Int?) -> Unit): List<TimePiece>? {
        val small = request.quality != Quality.FULL
        val smallHeight = request.quality.height
        val mapOnly = mapOnly(request, output)
        val hasInput = clipsFor(request, output).isNotEmpty()
        val what = when (output) { Output.FRONT -> request.mainLabel; Output.INTERIOR -> request.secondLabel; Output.BOTH -> "combined" }
        if (!hasInput) error("No ${what.lowercase()} clips in this selection")
        val prepared = overlays(request, output, small)
        if (mapOnly && prepared.mapMissing) error("No GPS positions in this trip to draw the map")
        val overlay = prepared.effect
        val timing = prepared.timing
        // The highlights reel runs many times faster than real time: no car sound (music still plays).
        val sound = if (request.speedMode == SpeedMode.HIGHLIGHTS) request.soundPlan.copy(keepCar = false) else request.soundPlan
        suspend fun build(fast: Boolean): Composition = when {
            output == Output.FRONT -> Compositions.singleCamera(
                request.clips.mapNotNull { it.front }, fast, request.firstStartMs, request.lastEndMs, smallHeight, overlay, request.mirrorMain, sound, timing)
            output == Output.INTERIOR -> Compositions.singleCamera(
                request.clips.mapNotNull { it.interior }, fast, request.firstStartMs, request.lastEndMs, smallHeight, overlay, request.mirrorSecond, sound, timing)
            mapOnly && request.layout == Layout.PIP -> Compositions.singleCamera(
                request.clips.mapNotNull { it.front }, false, request.firstStartMs, request.lastEndMs,
                smallHeight ?: Compositions.sizeOf(this, request.clips.firstNotNullOf { it.front })?.height, overlay, request.mirrorMain, sound, timing)
            mapOnly -> Compositions.withBlank(
                this, request.clips.mapNotNull { it.front }, request.layout, fast, request.firstStartMs, request.lastEndMs,
                smallHeight, overlay, request.mirrorMain, sound, timing)
            else -> Compositions.bothCameras(
                this,
                request.clips.mapNotNull { c -> if (c.front != null && c.interior != null) c.front to c.interior else null },
                request.layout,
                transmuxAudio = fast,
                firstStartMs = request.firstStartMs,
                lastEndMs = request.lastEndMs,
                smallHeight = smallHeight,
                pipCorner = request.pipCorner,
                pipSize = request.pipSize,
                overlay = overlay,
                mirrorFront = request.mirrorMain,
                mirrorInterior = request.mirrorSecond,
                sound = sound,
                timing = timing,
            )
        }

        // Small copies are always re-encoded, so there's no quick attempt.
        if (small) {
            run(build(fast = false), file, onProgress, bitrate = request.quality.bitrate)
            return prepared.pieces
        }
        // First try the quick way (no re-encoding where possible); if the phone can't, re-encode.
        try {
            run(build(fast = true), file, onProgress)
        } catch (quick: ExportException) {
            file.delete()
            onProgress(null)
            try {
                run(build(fast = false), file, onProgress)
            } catch (slow: ExportException) {
                throw BothAttemptsFailed(quick, slow)
            }
        }
        return prepared.pieces
    }

    private suspend fun run(
        composition: Composition,
        file: File,
        onProgress: (Int?) -> Unit,
        bitrate: Int? = null,
    ) {
        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .apply {
                if (bitrate != null) {
                    // Small: ~2.5 Mbit/s (~20 MB a minute). Smallest: ~1 Mbit/s (~10 MB a minute with sound).
                    setEncoderFactory(
                        DefaultEncoderFactory.Builder(this@ExportService)
                            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                            .build()
                    )
                }
            }
            .build()
        transformer = t
        val poller = scope.launch {
            val holder = ProgressHolder()
            while (isActive) {
                val state = t.getProgress(holder)
                onProgress(if (state == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress else null)
                delay(500)
            }
        }
        try {
            suspendCancellableCoroutine { cont ->
                t.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                cont.invokeOnCancellation { t.cancel() }
                t.start(composition, file.absolutePath)
            }
        } finally {
            poller.cancel()
            transformer = null
        }
    }

    private fun finish(saved: Int, failed: Int, cancelled: Boolean) {
        wakeLock?.let { if (it.isHeld) it.release() }
        val text = when {
            cancelled -> "Cancelled"
            failed == 0 -> "$saved video(s) saved to Movies/Dashcam"
            else -> "$saved saved, $failed failed"
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTE_ID + 1, notification(text, null, ongoing = false))
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Video exports", NotificationManager.IMPORTANCE_LOW))
    }

    private fun notify(text: String, percent: Int?) {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTE_ID, notification(text, percent))
    }

    private fun notification(text: String, percent: Int?, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Dashcam Stitcher")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .apply { if (ongoing) setProgress(100, percent ?: 0, percent == null) }
            .build()
    }
}
