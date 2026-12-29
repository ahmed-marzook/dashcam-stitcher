package com.dashcam.stitcher

import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import java.time.format.DateTimeFormatter

private val HMS = DateTimeFormatter.ofPattern("HH:mm:ss")
private val DAY_SHORT = DateTimeFormatter.ofPattern("EEE d MMM")

/**
 * Watch a whole trip as one video and pick the part to keep.
 * Positions are milliseconds from the trip's start (wall-clock), so they line up with the clip names.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@OptIn(UnstableApi::class)
@Composable
fun PreviewScreen(
    trip: Trip,
    initialTrim: Trim?,
    onDone: (Trim?) -> Unit,
    onClose: () -> Unit,
    speed: TripSpeed? = null,
    unit: SpeedUnit = SpeedUnit.MPH,
    mainLabel: String = "Front camera",
    secondLabel: String? = "Interior camera",   // null = single-camera dashcam
    lengthMs: Long? = null,      // the real length, when it isn't whole minutes (an opened video)
    viewOnly: Boolean = false,   // just watch: no part to keep
) {
    BackHandler(onBack = onClose)
    val context = LocalContext.current
    val length = (lengthMs ?: trip.lengthMs).coerceAtLeast(1)
    val offsets = remember(trip) { trip.clips.map { trip.offsetMs(it) } }

    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }

    var front by remember { mutableStateOf(trip.clips.any { it.front != null }) }
    var position by remember { mutableLongStateOf(initialTrim?.startMs ?: 0L) }
    var playing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var range by remember {
        mutableStateOf((initialTrim?.startMs ?: 0L).toFloat()..(initialTrim?.endMs ?: length).toFloat())
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceIn(0, length - 1)
        val i = offsets.indexOfLast { it <= target }.coerceAtLeast(0)
        player.seekTo(i, target - offsets[i])
        position = target
    }

    // (Re)load the playlist for the chosen camera, keeping the same moment.
    LaunchedEffect(front) {
        val keep = position
        player.setMediaItems(trip.clips.map { c ->
            MediaItem.fromUri(checkNotNull(if (front) c.front ?: c.interior else c.interior ?: c.front))
        })
        player.prepare()
        seekTo(keep)
    }

    // Track where we are across the whole trip.
    LaunchedEffect(Unit) {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
        })
        while (true) {
            val i = player.currentMediaItemIndex
            if (dragging == null && i in offsets.indices) position = offsets[i] + player.currentPosition
            // Stop at the end of the chosen part.
            if (playing && position >= range.endInclusive) player.pause()
            delay(200)
        }
    }

    fun clock(ms: Long) = trip.start.plusNanos(ms * 1_000_000).format(HMS)
    fun span(ms: Long): String {
        val s = ms / 1000
        return if (s >= 60) "${s / 60} min ${s % 60} s" else "$s s"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${trip.start.format(DAY_SHORT)} · ${clock(0).take(5)}–${clock(length).take(5)}") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close") } },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)) {
                AndroidView(
                    factory = {
                        PlayerView(it).apply {
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            this.player = player
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (secondLabel != null) SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(true to mainLabel, false to secondLabel).forEachIndexed { i, (isFront, label) ->
                        SegmentedButton(
                            selected = front == isFront,
                            onClick = { front = isFront },
                            shape = SegmentedButtonDefaults.itemShape(i, 2),
                        ) { Text(label) }
                    }
                }

                // ---- Playback ----
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(clock(position), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { seekTo(position - 10_000) }) { Text("−10 s") }
                    FilledIconButton(onClick = {
                        if (playing) player.pause()
                        else {
                            if (position >= range.endInclusive - 500) seekTo(range.start.toLong())
                            player.play()
                        }
                    }) {
                        if (playing) PauseIcon() else Icon(Icons.Default.PlayArrow, "Play")
                    }
                    TextButton(onClick = { seekTo(position + 10_000) }) { Text("+10 s") }
                }
                Slider(
                    value = (dragging ?: position.toFloat()).coerceIn(0f, length.toFloat()),
                    onValueChange = { dragging = it; position = it.toLong() },
                    onValueChangeFinished = { dragging?.let { seekTo(it.toLong()) }; dragging = null },
                    valueRange = 0f..length.toFloat(),
                )

                // ---- Speed and driving events ----
                if (speed != null) {
                    SpeedGraph(
                        speed = speed, unit = unit, lengthMs = length, positionMs = position,
                        keep = range.start.toLong()..range.endInclusive.toLong(),
                        onSeek = { seekTo(it) },
                    )
                    if (speed.hasData) {
                        DrivingEventList(speed.events, unit, trip.start, onSeek = { seekTo(it); player.play() })
                        if (speed.turns.isNotEmpty()) {
                            TurnList(speed.turns, unit, trip.start, onSeek = { seekTo(it); player.play() })
                        }
                    }
                }

                // ---- Trim ----
                if (!viewOnly) {
                Text("Part to keep", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                RangeSlider(
                    value = range,
                    onValueChange = { r ->
                        // Move the picture to whichever end is being dragged.
                        val moved = if (r.start != range.start) r.start else r.endInclusive
                        range = r
                        seekTo(moved.toLong())
                    },
                    valueRange = 0f..length.toFloat(),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { range = position.toFloat()..maxOf(range.endInclusive, position + 1000f).coerceAtMost(length.toFloat()) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Start here") }
                    OutlinedButton(
                        onClick = { range = minOf(range.start, position - 1000f).coerceAtLeast(0f)..position.toFloat() },
                        modifier = Modifier.weight(1f),
                    ) { Text("End here") }
                }
                Text(
                    "${clock(range.start.toLong())} → ${clock(range.endInclusive.toLong())}  ·  ${span((range.endInclusive - range.start).toLong())}",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "Play the video and tap Start here / End here, or drag the two handles.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onDone(null) }, modifier = Modifier.weight(1f)) { Text("Use whole trip") }
                    Button(
                        onClick = { onDone(Trim(range.start.toLong(), range.endInclusive.toLong())) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Use this part") }
                }
                }
            }
        }
    }
}

@Composable
private fun PauseIcon() {
    val color = MaterialTheme.colorScheme.onPrimary
    Canvas(Modifier.size(18.dp)) {
        val w = size.width * 0.3f
        drawRect(color, Offset(size.width * 0.12f, 0f), Size(w, size.height))
        drawRect(color, Offset(size.width * 0.58f, 0f), Size(w, size.height))
    }
}
