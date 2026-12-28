package com.dashcam.stitcher

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

enum class Output(val label: String) { FRONT("Front"), INTERIOR("Interior"), BOTH("Both") }

enum class Layout(val label: String) {
    PIP("Picture-in-picture"),
    SIDE_BY_SIDE("Side by side"),
    STACKED("Stacked"),
}

/** Which corner of the front picture the interior box sits in (picture-in-picture only). */
enum class PipCorner(val label: String) {
    TOP_LEFT("Top left"),
    TOP_RIGHT("Top right"),
    BOTTOM_LEFT("Bottom left"),
    BOTTOM_RIGHT("Bottom right"),
}

/** How big the interior box is: [fraction] = box width / frame width (picture-in-picture only). */
enum class PipSize(val label: String, val fraction: Float) {
    SMALL("Small", 0.22f),
    MEDIUM("Medium", 0.30f),
    LARGE("Large", 0.40f),
}

/**
 * Full = original quality (fast when no re-encoding is needed). Small and Smallest are re-made
 * at [height] pixels tall and [bitrate] bits per second, about [mbPerMinute] MB a minute.
 */
enum class Quality(
    val label: String,
    val height: Int?,
    val bitrate: Int?,
    val mbPerMinute: Int?,
    val suffix: String,     // added to file names
    val caption: String,
) {
    FULL("Full", null, null, null, "",
        "Original 1080p. About 45 MB a minute per camera – best for reading number plates."),
    SMALL("Small", 720, 2_500_000, 20, " small",
        "720p, about 20 MB a minute – good for sending on WhatsApp or email. Takes longer to make."),
    SMALLEST("Smallest", 480, 1_000_000, 10, " smallest",
        "480p, about 10 MB a minute – fine for reviewing a lesson, but number plates are hard to read. Takes longer to make."),
}

/** Everything needed to make one set of videos for one trip (or part of one). */
data class ExportRequest(
    val clips: List<Clip>,
    val outputs: List<Output>,
    val layout: Layout,
    val title: String,              // e.g. "2026-12-26 0741-0839"
    val firstStartMs: Long = 0,     // skip this much of the first clip
    val lastEndMs: Long? = null,    // stop this far into the last clip
    val quality: Quality = Quality.FULL,
    val pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    val pipSize: PipSize = PipSize.MEDIUM,
    val tripStart: java.time.LocalDateTime? = null, // for lining speed data up with the video
    val marks: DrivingMarks? = null,                // speed + braking/acceleration marks
    val marksOnSingle: Boolean = false,
    val mainLabel: String = "Front",     // what the dashcam's cameras are called, for file names
    val secondLabel: String = "Interior",             // also mark front/interior-only videos (slower)
)

/** Builds Media3 compositions for each output type. */
@OptIn(UnstableApi::class)
object Compositions {

    private fun item(uri: Uri, startMs: Long = 0, endMs: Long? = null, removeAudio: Boolean = false): EditedMediaItem {
        val media = MediaItem.Builder().setUri(uri).apply {
            if (startMs > 0 || endMs != null) {
                setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(startMs)
                        .apply { if (endMs != null) setEndPositionMs(maxOf(endMs, startMs + 1)) }
                        .build()
                )
            }
        }.build()
        return EditedMediaItem.Builder(media).setRemoveAudio(removeAudio).build()
    }

    /** Shrinks the finished picture to [height] pixels tall (keeping its shape), then adds [overlay]. */
    private fun Composition.Builder.small(height: Int?, overlay: Effect? = null): Composition.Builder = apply {
        val video = listOfNotNull(height?.let { Presentation.createForHeight(it) }, overlay)
        if (video.isNotEmpty()) setEffects(Effects(emptyList(), video))
    }

    /**
     * Where each clip lands in the finished video, from the clips' real lengths.
     * [durationsMs] are the clip lengths, [offsetsMs] each clip's start within the trip.
     */
    fun timePieces(durationsMs: List<Long>, offsetsMs: List<Long>, firstStartMs: Long, lastEndMs: Long?): List<TimePiece> {
        var outUs = 0L
        return durationsMs.indices.map { i ->
            val start = if (i == 0) firstStartMs else 0L
            val end = if (i == durationsMs.lastIndex && lastEndMs != null) minOf(lastEndMs, durationsMs[i].takeIf { it > 0 } ?: lastEndMs)
            else durationsMs[i].takeIf { it > 0 } ?: 60_000L
            TimePiece(outUs, offsetsMs[i] + start).also { outUs += (end - start).coerceAtLeast(0) * 1000 }
        }
    }

    suspend fun durationMs(context: Context, uri: Uri): Long = withContext(Dispatchers.IO) { probe(context, uri).durationMs }

    /** Joins one camera's clips, without re-encoding when [transmux] is true. */
    fun singleCamera(
        uris: List<Uri>, transmux: Boolean, firstStartMs: Long, lastEndMs: Long?, smallHeight: Int?,
        overlay: Effect? = null,
    ): Composition {
        val items = uris.mapIndexed { i, uri ->
            item(
                uri,
                startMs = if (i == 0) firstStartMs else 0,
                endMs = if (i == uris.lastIndex) lastEndMs else null,
            )
        }
        val seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(items)
            .build()
        return Composition.Builder(seq)
            .setTransmuxVideo(transmux && smallHeight == null && overlay == null)
            .setTransmuxAudio(transmux && smallHeight == null)
            .small(smallHeight, overlay)
            .build()
    }

    /**
     * Front and interior in one frame. Sound comes from the front camera only.
     * Each minute is trimmed to the shorter of its two files so the cameras stay in sync.
     */
    suspend fun bothCameras(
        context: Context,
        pairs: List<kotlin.Pair<Uri, Uri>>,
        layout: Layout,
        transmuxAudio: Boolean,
        firstStartMs: Long,
        lastEndMs: Long?,
        smallHeight: Int?,
        pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
        pipSize: PipSize = PipSize.MEDIUM,
        overlay: Effect? = null,
    ): Composition = withContext(Dispatchers.IO) {
        val frontItems = mutableListOf<EditedMediaItem>()
        val interiorItems = mutableListOf<EditedMediaItem>()
        var frontSize: Size? = null
        var interiorSize: Size? = null
        pairs.forEachIndexed { index, (front, interior) ->
            val f = probe(context, front)
            val i = probe(context, interior)
            if (frontSize == null && f.size != null) frontSize = f.size
            if (interiorSize == null && i.size != null) interiorSize = i.size
            var end = minOf(f.durationMs, i.durationMs).takeIf { it > 0 }
            if (index == pairs.lastIndex && lastEndMs != null) end = end?.let { minOf(it, lastEndMs) } ?: lastEndMs
            val start = if (index == 0) firstStartMs else 0
            frontItems += item(front, start, end)
            interiorItems += item(interior, start, end, removeAudio = true)
        }
        // Input 0 is drawn on top and sets the frame timing; input 1 is underneath.
        val interiorSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            .addItems(interiorItems).build()
        val frontSeq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
            .addItems(frontItems).build()
        val settings = LayoutSettings(
            layout, frontSize ?: Size(1920, 1080), interiorSize ?: Size(1920, 1080),
            pipCorner, pipSize,
        )
        Composition.Builder(interiorSeq, frontSeq)
            .setVideoCompositorSettings(settings)
            .setTransmuxAudio(transmuxAudio && smallHeight == null)
            .small(
                // With marks but no shrinking, still add a same-size resize before the marks:
                // without it the front picture showed up inside the interior box (seen on the emulator).
                if (smallHeight == null) (if (overlay != null) settings.outputSize.height else null) else when (layout) {
                    Layout.PIP -> smallHeight              // e.g. 1280 x 720
                    Layout.SIDE_BY_SIDE -> smallHeight / 2 // e.g. 1280 x 360
                    Layout.STACKED -> smallHeight          // e.g. 640 x 720
                },
                overlay,
            )
            .build()
    }

    private data class Probe(val durationMs: Long, val size: Size?)

    private fun probe(context: Context, uri: Uri): Probe {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            Probe(d, if (w != null && h != null && w > 0 && h > 0) Size(w, h) else null)
        } catch (e: Exception) {
            Probe(0L, null)
        } finally {
            r.release()
        }
    }
}

/**
 * Positions the two cameras. Input 0 = interior, input 1 = front.
 * Overlay scale 1.0 means "draw at the video's own pixel size", so scales below are
 * (wanted size / real size).
 */
@OptIn(UnstableApi::class)
class LayoutSettings(
    private val layout: Layout,
    private val front: Size,
    private val interior: Size,
    private val pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    private val pipSize: PipSize = PipSize.MEDIUM,
) : VideoCompositorSettings {

    private fun even(v: Double) = (v / 2).roundToInt() * 2

    // Side by side: both 720 tall. Stacked: both 1280 wide.
    private val cellHeight = 720.0
    private val cellWidth = 1280.0

    val outputSize: Size get() = output

    private val output: Size = when (layout) {
        Layout.PIP -> front
        Layout.SIDE_BY_SIDE -> Size(
            even(cellHeight * front.width / front.height) + even(cellHeight * interior.width / interior.height),
            cellHeight.toInt(),
        )
        Layout.STACKED -> Size(
            cellWidth.toInt(),
            even(cellWidth * front.height / front.width) + even(cellWidth * interior.height / interior.width),
        )
    }

    private val frontSettings: OverlaySettings
    private val interiorSettings: OverlaySettings

    init {
        when (layout) {
            Layout.PIP -> {
                frontSettings = settings(1f, 0f to 0f, 0f to 0f)
                // Interior: pipSize.fraction of the frame width, in the chosen corner with a small margin.
                // Anchors are -1..1 with y = +1 at the top.
                val s = (front.width * pipSize.fraction) / interior.width
                val marginX = 0.04f
                val marginY = marginX * front.width / front.height
                val sx = when (pipCorner) {
                    PipCorner.TOP_LEFT, PipCorner.BOTTOM_LEFT -> -1f
                    PipCorner.TOP_RIGHT, PipCorner.BOTTOM_RIGHT -> 1f
                }
                val sy = when (pipCorner) {
                    PipCorner.TOP_LEFT, PipCorner.TOP_RIGHT -> 1f
                    PipCorner.BOTTOM_LEFT, PipCorner.BOTTOM_RIGHT -> -1f
                }
                interiorSettings = settings(
                    s,
                    (sx * (1f - marginX)) to (sy * (1f - marginY)),
                    sx to sy,
                )
            }
            Layout.SIDE_BY_SIDE -> {
                frontSettings = settings((cellHeight / front.height).toFloat(), -1f to 0f, -1f to 0f)
                interiorSettings = settings((cellHeight / interior.height).toFloat(), 1f to 0f, 1f to 0f)
            }
            Layout.STACKED -> {
                frontSettings = settings((cellWidth / front.width).toFloat(), 0f to 1f, 0f to 1f)
                interiorSettings = settings((cellWidth / interior.width).toFloat(), 0f to -1f, 0f to -1f)
            }
        }
    }

    private fun settings(
        scale: Float,
        backgroundAnchor: kotlin.Pair<Float, Float>,
        overlayAnchor: kotlin.Pair<Float, Float>,
    ): OverlaySettings = StaticOverlaySettings.Builder()
        .setScale(scale, scale)
        .setBackgroundFrameAnchor(backgroundAnchor.first, backgroundAnchor.second)
        .setOverlayFrameAnchor(overlayAnchor.first, overlayAnchor.second)
        .build()

    override fun getOutputSize(inputSizes: List<Size>): Size = output

    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings =
        if (inputId == 0) interiorSettings else frontSettings
}

/** Copies a finished file into the phone's Movies/Dashcam folder so it shows in the gallery. */
suspend fun saveToGallery(context: Context, file: File, displayName: String): Uri =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, MimeTypes.VIDEO_MP4)
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Dashcam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: error("Couldn't create the gallery file")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        uri
    }
