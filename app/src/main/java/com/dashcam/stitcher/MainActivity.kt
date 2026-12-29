package com.dashcam.stitcher

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Switch
import android.Manifest
import kotlinx.coroutines.launch
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy")
private val HM = DateTimeFormatter.ofPattern("HH:mm")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openFrom(intent)
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this)
                Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) { App() }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /** A video opened with (or shared to) the app: show its driving review. */
    private fun openFrom(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra(CardPlugReceiver.EXTRA_MAKE_TODAY, false) == true) {
            intent.removeExtra(CardPlugReceiver.EXTRA_MAKE_TODAY)
            getSystemService(android.app.NotificationManager::class.java).cancel(CardPlugReceiver.NOTIFICATION_ID)
            androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java].makeTodayWhenReady()
            return
        }
        val uri = when (intent?.action) {
            android.content.Intent.ACTION_VIEW -> intent.data
            android.content.Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM)
            else -> null
        } ?: return
        androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java].openSharedVideo(uri)
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun App(vm: MainViewModel = viewModel()) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val export by ExportManager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val pickCard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.onCardPicked(uri)
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.export()
    }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.openSharedVideo(uri)
    }
    val pickMusic = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.setMusic(uri)
    }

    // Keep the screen on while a video is being made.
    val activity = context as? ComponentActivity
    DisposableEffect(export is ExportState.Running) {
        if (export is ExportState.Running) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    var showDatePicker by remember { mutableStateOf(false) }
    var showClock by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var showDashcam by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    if (ui.showProgress) {
        val sessions = ui.progress?.filter { ui.progressFilter == null || it.driver == ui.progressFilter }
        ProgressScreen(
            sessions = sessions,
            unit = ui.speedUnit,
            filter = ui.progressFilter,
            onFilter = vm::setProgressFilter,
            onOpenTrip = vm::openTripFromProgress,
            onClose = vm::closeProgress,
        )
        return
    }

    if (ui.showHistory) {
        HistoryScreen(onClose = { vm.showHistory(false) })
        return
    }

    ui.viewing?.let { v ->
        val trip = remember(v) { DriveDataFile.asTrip(v.uri, v.data) }
        PreviewScreen(
            speed = v.data.speed,
            unit = ui.speedUnit,
            mainLabel = "Video",
            secondLabel = null,
            trip = trip,
            initialTrim = null,
            onDone = {},
            onClose = vm::closeShared,
            lengthMs = v.data.lengthMs,
            viewOnly = true,
        )
        return
    }

    ui.previewing?.let { trip ->
        val speed by produceState<TripSpeed?>(null, trip, ui.review) { value = vm.speed(trip) }
        PreviewScreen(
            speed = speed,
            unit = ui.speedUnit,
            mainLabel = "${ui.mainCam.label} camera",
            secondLabel = ui.secondCam?.let { "${it.label} camera" },
            trip = trip,
            initialTrim = ui.trims[trip.start],
            onDone = { vm.setTrim(trip, it) },
            onClose = vm::closePreview,
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Dashcam Stitcher") },
                actions = {
                    TextButton(onClick = { vm.showHistory(true) }) { Text("Saved videos") }
                    if (ui.cardUri != null) {
                        IconButton(onClick = { vm.rescan() }, enabled = !ui.scanning) {
                            Icon(Icons.Default.Refresh, contentDescription = "Read card again")
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- Export progress / results ----
            when (val e = export) {
                is ExportState.Running -> item { RunningCard(e) { ExportManager.cancel(context) } }
                is ExportState.Finished -> item { FinishedCard(e, onPlay = { play(context, it) },
                    onShare = { share(context, it) }, onDismiss = { ExportManager.dismiss() }) }
                ExportState.Idle -> {}
            }

            // ---- Today's trips not made yet ----
            if (export !is ExportState.Running && ui.todayUnmade.isNotEmpty() && !ui.scanning) {
                item {
                    val n = ui.todayUnmade.size
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Today: $n trip${if (n == 1) "" else "s"} not made yet", Modifier.weight(1f))
                            Button(onClick = {
                                if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                vm.makeToday()
                            }) { Text("Make ${if (n == 1) "it" else "them"}") }
                        }
                    }
                }
            }

            // ---- Card ----
            item {
                Section("SD card") {
                    if (ui.cardUri == null) {
                        Text("Plug the dashcam's SD card into your phone with a USB card reader, then tap the button and choose the card.")
                        Spacer(Modifier.padding(4.dp))
                        Button(onClick = { pickCard.launch(null) }) { Text("Choose SD card") }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (ui.scanning) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text("Reading card…", Modifier.weight(1f))
                            } else {
                                val clips = ui.trips.sumOf { it.clips.size }
                                Text("$clips clips in ${ui.trips.size} trip${if (ui.trips.size == 1) "" else "s"}", Modifier.weight(1f))
                            }
                            TextButton(onClick = { pickCard.launch(null) }) { Text("Change") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                when {
                                    ui.profile == null && ui.dashcamChoice == null -> "Dashcam: not recognised yet"
                                    ui.profile == null -> "Dashcam: ${ui.profiles.firstOrNull { it.id == ui.dashcamChoice }?.name}"
                                    ui.dashcamChoice == null -> "Dashcam: ${ui.profile!!.name} (detected)"
                                    else -> "Dashcam: ${ui.profile!!.name}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { showDashcam = true }) { Text("Dashcam") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (ui.clock.zone == null) "Times as recorded by the dashcam"
                                else "Dashcam clock: ${ui.clock.label}. Shown in this phone's time.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { showClock = true }) { Text("Time zone") }
                        }
                        if (ui.profile?.hasGps == false) {
                            Text(
                                "This dashcam doesn't record GPS, so there's no speed, driving review or on-screen display.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        } else Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Speed in ${ui.speedUnit.label} · driving review " + if (ui.drivingReview) "on" else "off",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { showSpeed = true }) { Text("Speed") }
                        }
                    }
                    ui.message?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }

            ui.health?.let { h -> item { CardHealthCard(h, Modifier.fillMaxWidth()) } }

            if (ui.cardUri != null) {
                // ---- What to grab ----
                item {
                    Section("Recordings") {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                            (ui.profile?.sourceList ?: listOf(Source.NORMAL)).forEach { s ->
                                FilterChip(selected = ui.source == s, onClick = { vm.setSource(s) }, label = { Text(s.label) })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                            OutlinedButton(onClick = vm::pickLatest, enabled = ui.trips.isNotEmpty()) { Text("Latest trip") }
                            OutlinedButton(onClick = vm::pickToday, enabled = LocalDate.now() in ui.datesWithTrips) { Text("Today") }
                            OutlinedButton(onClick = { showDatePicker = true }, enabled = ui.trips.isNotEmpty()) {
                                Icon(Icons.Default.DateRange, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Date")
                            }
                        }
                        SwitchRow("Offer to make today's trips when the card is plugged in",
                            "Shows a notification: one tap makes today's trips with these settings.", ui.offerOnPlug) { vm.setOfferOnPlug(it) }
                        if (ui.review) {
                            OutlinedButton(
                                onClick = vm::openProgress,
                                enabled = ui.trips.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            ) { Text("Driving progress and scores") }
                        }
                    }
                }

                ui.date?.let { date ->
                    item {
                        Section(date.format(DAY)) {
                            if (ui.tripsOnDate.isEmpty()) Text("No recordings on this day.")
                            ui.tripsOnDate.forEach { trip ->
                                TripRow(
                                    trip = trip,
                                    checked = trip.start in ui.checkedTrips,
                                    trim = ui.trims[trip.start],
                                    vm = vm,
                                    review = ui.review,
                                    secondCam = ui.secondCam,
                                    driver = ui.drivers[trip.clips.first().name],
                                    unit = ui.speedUnit,
                                    onToggle = { vm.toggleTrip(trip) },
                                    onPreview = { vm.openPreview(trip) },
                                )
                            }
                            if (ui.tripsOnDate.isNotEmpty()) {
                                Text(
                                    if (ui.secondCam == CamRole.INTERIOR) "Tap the inside picture to see who was driving, or ▶ to watch the trip and keep just part of it."
                                    else "Tap ▶ to watch the trip and keep just part of it.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }

                    // ---- Outputs ----
                    item {
                        Section("Videos to make") {
                            // What goes beside the main camera: another camera, the map, or both.
                            val choices = buildList<Pair<CamRole?, Boolean>> {
                                ui.extraCams.forEach { add(it to false) }
                                if (ui.mapAvailable) { add(null to true); ui.extraCams.forEach { add(it to true) } }
                            }
                            if (choices.size > 1) {
                                Text("Second picture", style = MaterialTheme.typography.labelLarge)
                                androidx.compose.foundation.layout.FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(bottom = 4.dp),
                                ) {
                                    choices.forEach { (cam, map) ->
                                        val selected = ui.secondPicture == cam && ui.showMap == map
                                        FilterChip(
                                            selected = selected,
                                            onClick = { vm.setPicture(cam, map) },
                                            label = { Text(when { cam == null -> "Map"; map -> "Map + ${cam.label.lowercase()}"; else -> cam.label }) },
                                        )
                                    }
                                }
                                if (ui.showMap) {
                                    Text(
                                        "The trip's route, coloured by speed, with a dot showing where the car is.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    SwitchRow("Street map behind the route", "Free OpenStreetMap map, downloaded while the video is made (needs internet). Off: the route on a plain background.",
                                        ui.mapTiles) { vm.setMapOptions(it, ui.mapHideEnds) }
                                    SwitchRow("Hide where trips start and end", "Leaves the first and last 400 m off the map, so home isn't shown.",
                                        ui.mapHideEnds) { vm.setMapOptions(ui.mapTiles, it) }
                                }
                            }
                            if (ui.mainCam == CamRole.REAR || CamRole.REAR in ui.extraCams) {
                                SwitchRow("Mirror the rear camera", "Turn on if the rear camera's picture is the wrong way round.",
                                    ui.mirrorRear) { vm.setMirrorRear(it) }
                            }
                            val canChoose = ui.availableOutputs.size > 1
                            ui.availableOutputs.forEach { o ->
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().toggleable(value = o in ui.activeOutputs, enabled = canChoose, role = Role.Checkbox, onValueChange = { vm.toggleOutput(o) })) {
                                    Checkbox(checked = o in ui.activeOutputs, onCheckedChange = null, enabled = canChoose, modifier = Modifier.padding(12.dp))
                                    Text(ui.outputLabel(o))
                                }
                            }
                            if (Output.BOTH in ui.activeOutputs) {
                                Text(
                                    "Combined video layout",
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                                LayoutPicker(ui.layout, vm::setLayout, ui.pipCorner, ui.pipSize, vm::setPipCorner, vm::setPipSize)
                            }
                            Text("Playback", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SpeedMode.entries.forEach { m ->
                                    FilterChip(selected = ui.speedMode == m, onClick = { vm.setSpeedMode(m) }, label = { Text(m.label) })
                                }
                            }
                            Text(
                                when (ui.speedMode) {
                                    SpeedMode.NORMAL -> "The whole trip at normal speed."
                                    SpeedMode.QUIET_FAST -> "Steady cruising (40 mph and up, nothing happening) plays at 4×. Turns, roundabouts and driving events stay at normal speed."
                                    SpeedMode.HIGHLIGHTS -> "About a minute long: driving events, turns and roundabouts at normal speed, the rest sped up. No car sound."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text("Sound", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                Sound.entries.forEachIndexed { i, snd ->
                                    SegmentedButton(
                                        selected = ui.sound == snd,
                                        onClick = { if (snd == Sound.MUSIC && ui.music == null) pickMusic.launch(arrayOf("audio/*")) else vm.setSound(snd) },
                                        shape = SegmentedButtonDefaults.itemShape(i, Sound.entries.size),
                                    ) { Text(snd.label, maxLines = 1) }
                                }
                            }
                            if (ui.sound == Sound.MUSIC) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Plays ${ui.musicName ?: "your music"} (repeating) instead of the car's sound.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { pickMusic.launch(arrayOf("audio/*")) }) { Text("Change") }
                                }
                            }
                            Text("Quality", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                Quality.entries.forEachIndexed { i, q ->
                                    SegmentedButton(
                                        selected = ui.quality == q,
                                        onClick = { vm.setQuality(q) },
                                        shape = SegmentedButtonDefaults.itemShape(i, Quality.entries.size),
                                    ) { Text(q.label, maxLines = 1) }
                                }
                            }
                            Text(
                                ui.quality.caption,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }

                    // ---- Go ----
                    item {
                        val segments = ui.segments
                        val busy = export is ExportState.Running
                        val trips = segments.size
                        val count = ui.activeOutputs.size * trips
                        val needed = ui.spaceNeededBytes
                        val free = remember(needed, export) {
                            runCatching { android.os.StatFs(context.getExternalFilesDir(null)!!.path).availableBytes }.getOrNull()
                        }
                        val tooBig = free != null && segments.isNotEmpty() && needed > free
                        if (segments.isNotEmpty() && count > 0 && free != null) {
                            Text(
                                String.format(
                                    "Needs about %s on this phone · %s free",
                                    gb(needed), gb(free),
                                ) + if (tooBig) ". Free up space or pick fewer videos, a shorter part, or Small." else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (tooBig) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }
                        Button(
                            onClick = {
                                if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                else vm.export()
                            },
                            enabled = segments.isNotEmpty() && count > 0 && !busy && !tooBig,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (segments.isEmpty()) "Nothing selected"
                                else {
                                    val secs = segments.sumOf { java.time.Duration.between(it.from, it.to).toSeconds() }
                                    val length = if (secs < 120) "$secs s" else "${(secs + 30) / 60} min"
                                    val fmt = if (secs < 120) HMS_SHORT else HM
                                    "Make $count video${if (count == 1) "" else "s"} · $length" +
                                        if (trips > 1) " · $trips trips" else
                                            " (${segments.first().from.format(fmt)}–${segments.first().to.format(fmt)})"
                                }
                            )
                        }
                        Text(
                            if (ui.availableOutputs.size == 1) "Each trip gets its own video, saved to Movies/Dashcam."
                            else "Each trip gets its own videos, saved to Movies/Dashcam. Single-camera videos are quick; the combined video takes longer because it's re-made.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            // ---- Videos sent to you ----
            item {
                Section("Watch a video someone sent you") {
                    Text(
                        "Videos made by this app carry their speed graph, harsh braking and score, so you can watch them " +
                            "here without the SD card. Open one from your files, or tap Share → Dashcam Stitcher. " +
                            "If it was sent by WhatsApp, it needs to be sent as a document.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                        OutlinedButton(onClick = { pickVideo.launch(arrayOf("video/mp4")) }) { Text("Open a video") }
                        if (ui.cardUri == null) OutlinedButton(onClick = vm::openProgress) { Text("Progress") }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val dates = ui.datesWithTrips
        val state = rememberDatePickerState(
            initialSelectedDateMillis = (ui.date ?: dates.maxOrNull())?.atStartOfDay()?.toInstant(ZoneOffset.UTC)?.toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) =
                    Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate() in dates
            },
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let {
                        vm.pickDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate())
                    }
                    showDatePicker = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("Cancel") } },
        ) { DatePicker(state, title = { Text("Days with recordings", Modifier.padding(start = 24.dp, top = 16.dp)) }) }
    }

    if (showSpeed) {
        AlertDialog(
            onDismissRequest = { showSpeed = false },
            title = { Text("Speed and driving review") },
            text = {
                Column {
                    Text("Show speed in", style = MaterialTheme.typography.titleSmall)
                    SpeedUnit.entries.forEach { u ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                                .selectable(selected = ui.speedUnit == u, role = Role.RadioButton) { vm.setSpeedUnit(u) },
                        ) {
                            RadioButton(selected = ui.speedUnit == u, onClick = null, modifier = Modifier.padding(12.dp))
                            Text(if (u == SpeedUnit.MPH) "Miles per hour (mph)" else "Kilometres per hour (km/h)")
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                            .toggleable(value = ui.drivingReview, role = Role.Switch) { vm.setDrivingReview(it) },
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Driving review")
                            Text(
                                "Speed graph from the dashcam's GPS, with harsh braking and hard acceleration marked.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = ui.drivingReview, onCheckedChange = null, modifier = Modifier.padding(start = 8.dp))
                    }
                    if (ui.drivingReview) {
                        Text("On-screen display in videos", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                        Text(
                            "A slim, see-through strip along the bottom edge. Combined, Small and Smallest videos get it. Turn them all off for no display.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        listOf(
                            Triple("Speed dial", ui.hudDial) { on: Boolean -> vm.setHud(dial = on) },
                            Triple("Speed graph and event pins", ui.hudGraph) { on: Boolean -> vm.setHud(graph = on) },
                            Triple("G-force circle (braking, speeding up, turning)", ui.hudCircle) { on: Boolean -> vm.setHud(circle = on) },
                            Triple("Date and time", ui.hudClock) { on: Boolean -> vm.setHud(clock = on) },
                        ).forEach { (label, on, set) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch) { set(it) },
                            ) {
                                Text(label, Modifier.weight(1f))
                                Switch(checked = on, onCheckedChange = null, modifier = Modifier.padding(start = 8.dp))
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                                .toggleable(value = ui.marksOnSingle, role = Role.Switch) { vm.setMarksOnSingle(it) },
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Display on front and interior videos too")
                                Text(
                                    "Slower: those videos have to be re-made instead of just joined.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = ui.marksOnSingle, onCheckedChange = null, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSpeed = false }) { Text("Close") } },
        )
    }

    if (showDashcam) {
        AlertDialog(
            onDismissRequest = { showDashcam = false },
            title = { Text("Dashcam") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Which dashcam the card comes from. The app only shows what your dashcam can do: " +
                            "single-camera cards get one video, and cards without GPS get no speed or driving review.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val choices = listOf<Pair<String?, Pair<String, String>>>(null to ("Detect automatically" to "Recommended")) +
                        ui.profiles.map { p -> p.id to (p.name to (p.models + if (p.tested) "" else " · not yet tried on a real card")) }
                    choices.forEach { (id, text) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().selectable(
                                selected = ui.dashcamChoice == id, role = Role.RadioButton,
                                onClick = { vm.setDashcam(id); showDashcam = false },
                            ),
                        ) {
                            RadioButton(selected = ui.dashcamChoice == id, onClick = null, modifier = Modifier.padding(12.dp))
                            Column {
                                Text(text.first)
                                Text(text.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Text("Dashcam not listed?", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    Text(
                        "Share the card's folder and file names (no videos, no GPS data) so support can be added, or add it yourself.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        OutlinedButton(enabled = ui.cardUri != null, onClick = {
                            scope.launch {
                                val text = vm.cardLayoutText()
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_SUBJECT, "Dashcam card layout")
                                    .putExtra(Intent.EXTRA_TEXT, text)
                                context.startActivity(Intent.createChooser(send, "Share card layout"))
                            }
                        }) { Text("Share card layout") }
                        TextButton(onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ADD_DASHCAM_URL)))
                        }) { Text("How to add one") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showDashcam = false }) { Text("Close") } },
        )
    }

    if (showClock) {
        AlertDialog(
            onDismissRequest = { showClock = false },
            title = { Text("Dashcam time zone") },
            text = {
                Column {
                    Text(
                        "Which time zone is the dashcam's clock set to? The app converts it to this phone's time " +
                            "(${java.time.ZoneId.systemDefault().id}).",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    DashcamClock.entries.forEach { c ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().toggleable(
                                value = ui.clock == c, role = Role.RadioButton,
                                onValueChange = { vm.setClock(c); showClock = false },
                            ),
                        ) {
                            RadioButton(selected = ui.clock == c, onClick = null, modifier = Modifier.padding(12.dp))
                            Text(c.label)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showClock = false }) { Text("Close") } },
        )
    }
}

/** One trip: tick box, first and last picture, times, and a preview button. */
@Composable
private fun TripRow(
    trip: Trip,
    checked: Boolean,
    trim: Trim?,
    vm: MainViewModel,
    review: Boolean,
    secondCam: CamRole?,
    driver: Driver?,
    unit: SpeedUnit,
    onToggle: () -> Unit,
    onPreview: () -> Unit,
) {
    val speed by produceState<TripSpeed?>(null, trip, review) { value = if (review) vm.speed(trip) else null }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() }),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
        var showInside by remember { mutableStateOf(false) }
        // Road at the start, and the inside camera a little way in, once the driver has settled.
        Thumb(trip.clips.first(), vm)
        Spacer(Modifier.width(3.dp))
        if (secondCam != null) {
            Thumb(trip.clips[trip.clips.size / 2], vm, front = false,
                onClick = if (secondCam == CamRole.INTERIOR) ({ showInside = true }) else null)
        }
        if (showInside) InsideDialog(trip, vm) { showInside = false }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text("${trip.start.format(HM)} – ${trip.end.format(HM)}", fontWeight = FontWeight.Medium)
            val s = segmentOf(trip, trim)
            Text(
                if (trim == null || s == null) "${trip.minutes} min"
                else "Part: ${s.from.format(HMS_SHORT)}–${s.to.format(HMS_SHORT)}",
                style = MaterialTheme.typography.bodySmall,
                color = if (trim == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            )
            driver?.let { d ->
                Text("Driver: ${d.label}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            }
            speed?.takeIf { it.hasData }?.let { sp ->
                val brakes = sp.events.count { it.kind == EventKind.HARSH_BRAKING }
                val accels = sp.events.count { it.kind == EventKind.HARD_ACCELERATION }
                val corners = sp.events.count { it.kind == EventKind.HARD_CORNERING }
                val roundabouts = sp.turns.count { it.kind == TurnKind.ROUNDABOUT }
                scoreTrip(sp)?.takeIf { it.score != null }?.let { sc ->
                    Text(
                        "Score ${sc.score} · ${sc.rating}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = sc.ratingColor,
                    )
                }
                Text(
                    "Top ${unit.format(sp.maxMps)}" +
                        (if (brakes > 0) " · $brakes harsh brake${if (brakes == 1) "" else "s"}" else "") +
                        (if (accels > 0) " · $accels hard accel." else "") +
                        (if (corners > 0) " · $corners hard corner${if (corners == 1) "" else "s"}" else "") +
                        (if (brakes + accels + corners == 0) " · smooth" else "") +
                        (if (roundabouts > 0) " · $roundabouts roundabout${if (roundabouts == 1) "" else "s"}" else ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (brakes > 0) EventKind.HARSH_BRAKING.color
                    else if (accels > 0) EventKind.HARD_ACCELERATION.color
                    else if (corners > 0) EventKind.HARD_CORNERING.color
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onPreview) { Icon(Icons.Default.PlayArrow, "Preview and trim") }
    }
}

private val HMS_SHORT = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
private fun Thumb(
    clip: Clip,
    vm: MainViewModel,
    front: Boolean = true,
    modifier: Modifier = Modifier.size(width = 56.dp, height = 32.dp),
    onClick: (() -> Unit)? = null,
) {
    val bmp by produceState<android.graphics.Bitmap?>(null, clip.name, front) { value = vm.thumbnail(clip, front = front) }
    Box(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = "See who's driving", onClick = onClick) else Modifier),
    ) {
        bmp?.let {
            Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
    }
}

/** Large inside-camera pictures from the start, middle and end of a trip: who was driving? */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InsideDialog(trip: Trip, vm: MainViewModel, onDismiss: () -> Unit) {
    val picks = listOf(trip.clips.first(), trip.clips[trip.clips.size / 2], trip.clips.last()).distinctBy { it.name }
    var driver by remember(trip) { mutableStateOf(vm.driverOf(trip)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Inside · ${trip.start.format(HM)}–${trip.end.format(HM)}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Who was driving?", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Driver.entries.forEach { d ->
                        FilterChip(
                            selected = driver == d,
                            onClick = { driver = if (driver == d) null else d; vm.setDriver(trip, driver) },
                            label = { Text(d.label) },
                        )
                    }
                }
                picks.forEach { clip ->
                    Text(clip.start.format(HM), style = MaterialTheme.typography.labelMedium)
                    Thumb(clip, vm, front = false, modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 6.dp))
            content()
        }
    }
}

@Composable
private fun RunningCard(e: ExportState.Running, onCancel: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp)) {
            Text(
                when {
                    e.detail != null -> "${e.label}: ${e.detail}"
                    e.saving -> "Saving ${e.label} to gallery…"
                    else -> "Making ${e.label} (${e.step} of ${e.steps})" + (e.percent?.let { " · $it%" } ?: "")
                },
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.padding(4.dp))
            if (e.percent != null && !e.saving) LinearProgressIndicator(progress = { e.percent / 100f }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun FinishedCard(e: ExportState.Finished, onPlay: (Uri) -> Unit, onShare: (Uri) -> Unit, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                when {
                    e.cancelled -> "Cancelled"
                    e.errors.isEmpty() -> "Done – saved to Movies/Dashcam"
                    else -> "Finished with problems"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            e.saved.forEach { v ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(v.name.removePrefix("Dashcam ").removeSuffix(".mp4"), Modifier.weight(1f))
                    IconButton(onClick = { onPlay(v.uri) }) { Icon(Icons.Default.PlayArrow, "Play") }
                    IconButton(onClick = { onShare(v.uri) }) { Icon(Icons.Default.Share, "Share") }
                }
            }
            e.errors.forEach { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 2.dp)) }
            val context = LocalContext.current
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (e.details.isNotEmpty()) {
                    TextButton(onClick = {
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Dashcam Stitcher error", e.details))
                    }) { Text("Copy details") }
                    TextButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "Dashcam Stitcher error")
                            .putExtra(Intent.EXTRA_TEXT, e.details)
                        context.startActivity(Intent.createChooser(send, "Send error details"))
                    }) { Text("Share details") }
                }
                TextButton(onClick = onDismiss) { Text("OK") }
            }
        }
    }
}

private fun play(context: android.content.Context, uri: Uri) {
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    )
}

private fun share(context: android.content.Context, uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share video"))
}

private fun gb(bytes: Long): String =
    if (bytes < 1_000_000_000L) "${(bytes / 1_000_000L).coerceAtLeast(1)} MB" else String.format("%.1f GB", bytes / 1e9)

/** The guide for adding support for another dashcam. */
private const val ADD_DASHCAM_URL = "https://github.com/ahmed-marzook/dashcam-stitcher/blob/main/docs/ADDING_A_DASHCAM.md"

/** A labelled switch with a short explanation underneath. */
@Composable
private fun SwitchRow(title: String, detail: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).toggleable(value = on, role = Role.Switch, onValueChange = onChange),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = on, onCheckedChange = null, modifier = Modifier.padding(start = 8.dp))
    }
}
