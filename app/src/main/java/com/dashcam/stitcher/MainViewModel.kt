package com.dashcam.stitcher

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Part of a trip to keep, in milliseconds from the trip's start. */
data class Trim(val startMs: Long, val endMs: Long)

/** A video opened from someone else, and the driving data stored inside it. */
data class SharedView(val uri: Uri, val data: DriveData)

/** Wall-clock offset of a clip from the start of its trip. */
fun Trip.offsetMs(clip: Clip): Long = Duration.between(start, clip.start).toMillis()
val Trip.lengthMs: Long get() = Duration.between(start, end).toMillis()

data class UiState(
    val cardUri: Uri? = null,
    val dashcamChoice: String? = null,        // profile id, or null = auto-detect
    val profiles: List<DashcamProfile> = emptyList(),
    val profile: DashcamProfile? = null,      // the one in use for this card (null = not recognised yet)
    val mainCam: CamRole = CamRole.FRONT,     // what the first video slot holds on this card
    val secondCam: CamRole? = CamRole.INTERIOR, // the second slot (null = single-camera card)
    val thirdCam: CamRole? = null,            // a third camera (front + interior + rear dashcams)
    // What goes beside the main camera in the combined video: a camera, the map, or both.
    val pictureCam: CamRole? = null,          // chosen camera (null = the card's second camera)
    val pictureNoCam: Boolean = false,        // map only, no second camera
    val pictureMap: Boolean = false,
    val mapTiles: Boolean = true,             // OpenStreetMap street map behind the route
    val mapHideEnds: Boolean = true,          // hide where trips start and end (often home)
    val mirrorRear: Boolean = false,          // flip rear-camera footage left-right
    val viewing: SharedView? = null,          // a video opened from someone else, with its driving data
    val sound: Sound = Sound.CAR,
    val speedMode: SpeedMode = SpeedMode.NORMAL,
    val music: Uri? = null,                   // chosen music track
    val musicName: String? = null,
    val offerOnPlug: Boolean = true,          // notification when the card is plugged in
    val madeTrips: Set<String> = emptySet(),  // trips already made (by start time), for "make today's trips"
    val scanning: Boolean = false,
    val message: String? = null,
    val source: Source = Source.NORMAL,
    val clock: DashcamClock = DashcamClock.JAPAN,
    val trips: List<Trip> = emptyList(),          // newest first
    val date: LocalDate? = null,
    val checkedTrips: Set<LocalDateTime> = emptySet(), // by trip start
    val trims: Map<LocalDateTime, Trim> = emptyMap(),  // by trip start
    val outputs: Set<Output> = setOf(Output.FRONT, Output.INTERIOR, Output.BOTH),
    val layout: Layout = Layout.PIP,
    val quality: Quality = Quality.FULL,
    val pipCorner: PipCorner = PipCorner.BOTTOM_RIGHT,
    val pipSize: PipSize = PipSize.MEDIUM,
    val previewing: Trip? = null,
    val health: CardHealth? = null,
    val speedUnit: SpeedUnit = SpeedUnit.MPH,
    val drivingReview: Boolean = true,   // speed graph + harsh braking / hard acceleration
    val marksOnSingle: Boolean = false,
    val hudDial: Boolean = true,      // video HUD parts, all on by default
    val hudGraph: Boolean = true,
    val hudCircle: Boolean = true,
    val hudClock: Boolean = true,  // also draw marks on front/interior-only videos (slower)
    val showHistory: Boolean = false,
    val drivers: Map<String, Driver> = emptyMap(),   // who drove, by the trip's first clip name
    val showProgress: Boolean = false,
    val progress: List<Session>? = null,             // null while loading
    val progressFilter: Driver? = null,
) {
    /** Driving review only when it's switched on and this dashcam records GPS. */
    val review: Boolean get() = drivingReview && profile?.hasGps != false

    /** Cameras that can go beside the main one. */
    val extraCams: List<CamRole> get() = listOfNotNull(secondCam, thirdCam)
    /** The map needs GPS positions, so only dashcams with GPS. */
    val mapAvailable: Boolean get() = profile?.hasGps == true
    val showMap: Boolean get() = pictureMap && mapAvailable
    /** The camera in the second picture, or null for none (map only, or a single-camera card). */
    val secondPicture: CamRole?
        get() = if (pictureNoCam && showMap) null else pictureCam?.takeIf { it in extraCams } ?: secondCam
    private val hasSecondPicture: Boolean get() = secondPicture != null || showMap

    /** The videos this card can make: one camera and no map → just that one. */
    val availableOutputs: List<Output>
        get() = when {
            !hasSecondPicture -> listOf(Output.FRONT)
            secondPicture == null -> listOf(Output.FRONT, Output.BOTH)
            else -> Output.entries
        }
    /** What Make will produce. A single-camera card without the map always makes its one video. */
    val activeOutputs: Set<Output> get() = if (!hasSecondPicture) setOf(Output.FRONT) else outputs.intersect(availableOutputs.toSet())

    fun outputLabel(o: Output): String = when (o) {
        Output.FRONT -> "${mainCam.label} camera"
        Output.INTERIOR -> "${(secondPicture ?: CamRole.INTERIOR).label} camera"
        Output.BOTH -> when {
            secondPicture == null -> "${mainCam.label} camera with the map"
            showMap -> "${mainCam.label} + ${secondPicture!!.label.lowercase()} with the map"
            else -> "${mainCam.label} + ${secondPicture!!.label.lowercase()} together"
        }
    }

    /** Today's trips that haven't been made into videos yet. */
    val todayUnmade: List<Trip>
        get() = trips.filter { it.start.toLocalDate() == LocalDate.now() && it.start.toString() !in madeTrips }

    val tripsOnDate: List<Trip> get() = trips.filter { it.start.toLocalDate() == date }.sortedBy { it.start }
    val datesWithTrips: Set<LocalDate> get() = trips.map { it.start.toLocalDate() }.toSet()

    /** What will be exported: one segment per ticked trip, trimmed if a trim was set. */
    val segments: List<Segment>
        get() = tripsOnDate.filter { it.start in checkedTrips }.mapNotNull { trip -> segmentOf(trip, trims[trip.start]) }

    /**
     * Rough peak space an export needs on the phone: the clips copied from the card,
     * plus the finished videos (each is written once, then copied into the gallery).
     */
    val spaceNeededBytes: Long
        get() {
            val mb = 1024L * 1024
            val outputs = activeOutputs
            val front = Output.FRONT in outputs || Output.BOTH in outputs
            val inside = Output.INTERIOR in outputs || Output.BOTH in outputs
            // Copies are made one trip at a time, so only the biggest trip's copies count.
            val copies = segments.maxOfOrNull { seg ->
                seg.clips.size * ((if (front) 46 else 0) + (if (inside) 38 else 0)) * mb
            } ?: 0L
            val minutes = segments.sumOf { Duration.between(it.from, it.to).toSeconds() } / 60.0
            val perMinuteMb = outputs.sumOf { o ->
                quality.mbPerMinute?.toDouble() ?: when (o) { Output.FRONT -> 46.0; Output.INTERIOR -> 38.0; Output.BOTH -> 40.0 }
            }
            val videos = (minutes * perMinuteMb * mb).toLong()
            return copies + videos + videos / outputs.size.coerceAtLeast(1) // + one temp file at a time
        }

    val selectedMinutes: Long get() = segments.sumOf { Duration.between(it.from, it.to).toSeconds() }.let { (it + 30) / 60 }
}

/** A continuous stretch of footage: clips plus how much to cut off the first and last one. */
data class Segment(
    val clips: List<Clip>,
    val firstStartMs: Long,   // skip this much of the first clip
    val lastEndMs: Long?,     // stop this far into the last clip (null = to its end)
    val from: LocalDateTime,
    val to: LocalDateTime,
)

fun segmentOf(trip: Trip, trim: Trim?): Segment? {
    if (trim == null) return Segment(trip.clips, 0, null, trip.start, trip.end)
    val from = trip.start.plusNanos(trim.startMs * 1_000_000)
    val to = trip.start.plusNanos(trim.endMs * 1_000_000)
    // Clips that overlap [from, to); a clip covers [start, start + 1 min).
    val clips = trip.clips.filter { it.start.isBefore(to) && it.start.plusMinutes(1).isAfter(from) }
    if (clips.isEmpty()) return null
    val firstStart = Duration.between(clips.first().start, from).toMillis().coerceAtLeast(0)
    val lastEnd = Duration.between(clips.last().start, to).toMillis().coerceAtLeast(1)
    return Segment(clips, firstStart, lastEnd, from, to)
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("settings", 0)
    private val scanner = CardScanner(app)
    private val profiles = DashcamProfile.loadAll(app)
    private val _ui = MutableStateFlow(
        UiState(
            cardUri = prefs.getString("card", null)?.let(Uri::parse),
            profiles = profiles,
            dashcamChoice = prefs.getString("dashcam", null)?.takeIf { id -> profiles.any { it.id == id } },
            layout = enumPref("layout", Layout.PIP),
            quality = enumPref("quality", Quality.FULL),
            pipCorner = enumPref("pipCorner", PipCorner.BOTTOM_RIGHT),
            pipSize = enumPref("pipSize", PipSize.MEDIUM),
            speedUnit = enumPref("speedUnit", SpeedUnit.MPH),
            drivingReview = prefs.getBoolean("drivingReview", true),
            marksOnSingle = prefs.getBoolean("marksOnSingle", false),
            hudDial = prefs.getBoolean("hudDial", true),
            hudGraph = prefs.getBoolean("hudGraph", true),
            hudCircle = prefs.getBoolean("hudCircle", true),
            hudClock = prefs.getBoolean("hudClock", true),
            pictureCam = prefs.getString("pictureCam", null)?.let { runCatching { CamRole.valueOf(it) }.getOrNull() },
            pictureNoCam = prefs.getBoolean("pictureNoCam", false),
            pictureMap = prefs.getBoolean("pictureMap", false),
            mapTiles = prefs.getBoolean("mapTiles", true),
            mapHideEnds = prefs.getBoolean("mapHideEnds", true),
            mirrorRear = prefs.getBoolean("mirrorRear", false),
            sound = enumPref("sound", Sound.CAR),
            speedMode = enumPref("speedMode", SpeedMode.NORMAL),
            music = prefs.getString("music", null)?.let(Uri::parse),
            musicName = prefs.getString("musicName", null),
            offerOnPlug = prefs.getBoolean("offerOnPlug", true),
            madeTrips = prefs.getStringSet("madeTrips", emptySet())!!.toSet(),
            drivers = prefs.getStringSet("drivers", emptySet())!!.mapNotNull { e ->
                val (name, d) = e.split('|').takeIf { it.size == 2 } ?: return@mapNotNull null
                runCatching { name to Driver.valueOf(d) }.getOrNull()
            }.toMap(),
            progressFilter = prefs.getString("progressFilter", null)?.let { runCatching { Driver.valueOf(it) }.getOrNull() },
            clock = enumPref("clock", DashcamClock.JAPAN),
            outputs = prefs.getStringSet("outputs", null)
                ?.mapNotNull { runCatching { Output.valueOf(it) }.getOrNull() }?.toSet()
                ?: setOf(Output.FRONT, Output.INTERIOR, Output.BOTH),
        )
    )
    val ui: StateFlow<UiState> = _ui

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E): E =
        prefs.getString(key, null)?.let { runCatching { enumValueOf<E>(it) }.getOrNull() } ?: default

    init {
        if (_ui.value.cardUri != null) rescan(selectLatest = true)
    }

    suspend fun thumbnail(clip: Clip, front: Boolean): Bitmap? {
        val uri = _ui.value.cardUri ?: return null
        return scanner.thumbnail(uri, _ui.value.profile, clip, front)
    }

    fun onCardPicked(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            runCatching {
                app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            prefs.edit { putString("card", uri.toString()) }
            _ui.update { it.copy(cardUri = uri, profile = null, message = null) }
            rescan(selectLatest = true)
        }
    }

    fun setSource(source: Source) {
        _ui.update { it.copy(source = source) }
        rescan(selectLatest = true)
    }

    /** Which dashcam the card is from: a profile id, or null to detect it from the card. */
    fun setDashcam(id: String?) {
        prefs.edit { if (id == null) remove("dashcam") else putString("dashcam", id) }
        _ui.update { it.copy(dashcamChoice = id, profile = null) }
        rescan(selectLatest = true)
    }

    /** The card's folder and file names only, to share when asking for a new dashcam to be supported. */
    suspend fun cardLayoutText(): String {
        val s = _ui.value
        val uri = s.cardUri ?: return "No card chosen."
        val app = getApplication<Application>()
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
        return buildString {
            append("Dashcam Stitcher $version card layout\n")
            append("Dashcam in use: ${s.profile?.name ?: "not recognised"}\n")
            append("Folder and file names only (no videos, no GPS data).\n\n")
            append(scanner.describeLayout(uri))
        }
    }

    fun setClock(clock: DashcamClock) {
        prefs.edit { putString("clock", clock.name) }
        _ui.update { it.copy(clock = clock) }
        rescan(selectLatest = true)
    }

    fun rescan(selectLatest: Boolean = false) {
        val uri = _ui.value.cardUri ?: return
        viewModelScope.launch {
            _ui.update { it.copy(scanning = true, message = null, health = null) }
            // Work out which dashcam this card is from (once per card, or after the choice changes).
            var profile = _ui.value.profile
            if (profile == null) {
                val chosen = profiles.firstOrNull { it.id == _ui.value.dashcamChoice }
                profile = scanner.detect(uri, profiles, chosen)
                if (profile == null) {
                    val what = chosen?.let { "a ${it.name} card" } ?: "a dashcam card the app knows"
                    _ui.update {
                        it.copy(scanning = false, trips = emptyList(), profile = null,
                            message = "This doesn't look like $what. Pick the card's top folder, or choose your dashcam " +
                                "under Dashcam. If yours isn't listed, tap Dashcam → Share card layout so support can be added.")
                    }
                    return@launch
                }
                val p = profile
                _ui.update { s ->
                    s.copy(
                        profile = p,
                        source = if (s.source in p.sources) s.source else Source.NORMAL,
                        // Use the camera's usual clock time zone until the user picks one.
                        clock = if (prefs.contains("clock")) s.clock else p.clock ?: DashcamClock.PHONE,
                    )
                }
            }
            val p = profile
            val result = runCatching { scanner.scan(uri, p, _ui.value.source, _ui.value.clock) }
            _ui.update { s ->
                result.fold(
                    onSuccess = { scan ->
                        val trips = scan.trips
                        val next = s.copy(scanning = false, trips = trips, trims = emptyMap(),
                            mainCam = scan.main, secondCam = scan.second, thirdCam = scan.third,
                            message = if (trips.isEmpty()) "No ${s.source.label.lowercase()} recordings on the card." else null)
                        if (selectLatest || s.date == null) next.withLatest() else next
                    },
                    onFailure = {
                        s.copy(scanning = false, trips = emptyList(),
                            message = "Can't read the card. Check the card reader is plugged in, then tap refresh.")
                    },
                )
            }
            if (makeTodayPending && result.isSuccess) {
                makeTodayPending = false
                makeToday()
            }
            // Health check after the trips are showing, so it never holds them up.
            if (result.isSuccess) {
                val source = _ui.value.source
                val health = scanner.health(uri, p, source)
                _ui.update { if (it.cardUri == uri && it.source == source) it.copy(health = health) else it }
            }
        }
    }

    private fun UiState.withLatest(): UiState {
        val latest = trips.firstOrNull() ?: return copy(date = null, checkedTrips = emptySet())
        return copy(date = latest.start.toLocalDate(), checkedTrips = setOf(latest.start))
    }

    fun pickLatest() = _ui.update { it.withLatest() }

    fun pickToday() = pickDate(LocalDate.now())

    fun pickDate(date: LocalDate) = _ui.update { s ->
        s.copy(date = date, checkedTrips = s.trips.filter { it.start.toLocalDate() == date }.map { it.start }.toSet())
    }

    fun toggleTrip(trip: Trip) = _ui.update { s ->
        s.copy(checkedTrips = if (trip.start in s.checkedTrips) s.checkedTrips - trip.start else s.checkedTrips + trip.start)
    }

    fun openPreview(trip: Trip) = _ui.update { it.copy(previewing = trip) }
    fun closePreview() = _ui.update { it.copy(previewing = null) }

    /** Saves a trim (or clears it when it covers the whole trip) and ticks the trip. */
    fun setTrim(trip: Trip, trim: Trim?) = _ui.update { s ->
        val whole = trim == null || (trim.startMs <= 0 && trim.endMs >= trip.lengthMs)
        s.copy(
            trims = if (whole) s.trims - trip.start else s.trims + (trip.start to trim!!),
            checkedTrips = s.checkedTrips + trip.start,
            previewing = null,
        )
    }

    fun toggleOutput(o: Output) {
        _ui.update { s -> s.copy(outputs = if (o in s.outputs) s.outputs - o else s.outputs + o) }
        prefs.edit { putStringSet("outputs", _ui.value.outputs.map { it.name }.toSet()) }
    }

    fun setLayout(l: Layout) {
        _ui.update { it.copy(layout = l) }
        prefs.edit { putString("layout", l.name) }
    }

    fun setPipCorner(c: PipCorner) {
        _ui.update { it.copy(pipCorner = c) }
        prefs.edit { putString("pipCorner", c.name) }
    }

    fun setPipSize(size: PipSize) {
        _ui.update { it.copy(pipSize = size) }
        prefs.edit { putString("pipSize", size.name) }
    }

    fun setSpeedUnit(u: SpeedUnit) {
        _ui.update { it.copy(speedUnit = u) }
        prefs.edit { putString("speedUnit", u.name) }
    }

    fun setDrivingReview(on: Boolean) {
        _ui.update { it.copy(drivingReview = on) }
        prefs.edit { putBoolean("drivingReview", on) }
    }

    fun setHud(
        dial: Boolean = _ui.value.hudDial, graph: Boolean = _ui.value.hudGraph,
        circle: Boolean = _ui.value.hudCircle, clock: Boolean = _ui.value.hudClock,
    ) {
        _ui.update { it.copy(hudDial = dial, hudGraph = graph, hudCircle = circle, hudClock = clock) }
        prefs.edit { putBoolean("hudDial", dial); putBoolean("hudGraph", graph); putBoolean("hudCircle", circle); putBoolean("hudClock", clock) }
    }

    fun setMarksOnSingle(on: Boolean) {
        _ui.update { it.copy(marksOnSingle = on) }
        prefs.edit { putBoolean("marksOnSingle", on) }
    }

    /** GPS speed and driving events for a trip, or null when the review is switched off. */
    suspend fun speed(trip: Trip): TripSpeed? {
        if (!_ui.value.review) return null
        return track(trip)
    }

    /** The trip's GPS data whether or not the driving review is on (the map needs it). */
    private suspend fun track(trip: Trip): TripSpeed? {
        val s = _ui.value
        val uri = s.cardUri ?: return null
        val p = s.profile?.takeIf { it.hasGps } ?: return null
        return scanner.speed(uri, p, s.source, trip)
    }

    /** What goes beside the main camera: [cam] (null = no camera, map only) and/or the map. */
    fun setPicture(cam: CamRole?, map: Boolean) {
        _ui.update { it.copy(pictureCam = cam, pictureNoCam = cam == null, pictureMap = map) }
        prefs.edit { putString("pictureCam", cam?.name); putBoolean("pictureNoCam", cam == null); putBoolean("pictureMap", map) }
    }

    fun setMapOptions(tiles: Boolean, hideEnds: Boolean) {
        _ui.update { it.copy(mapTiles = tiles, mapHideEnds = hideEnds) }
        prefs.edit { putBoolean("mapTiles", tiles); putBoolean("mapHideEnds", hideEnds) }
    }

    fun setMirrorRear(on: Boolean) {
        _ui.update { it.copy(mirrorRear = on) }
        prefs.edit { putBoolean("mirrorRear", on) }
    }

    private val shared = SharedVideos(app)

    /** Opens a video made by the app (perhaps on another phone) with the driving data stored inside it. */
    fun openSharedVideo(uri: Uri) = viewModelScope.launch {
        val app = getApplication<Application>()
        runCatching { app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val data = withContext(Dispatchers.IO) { DriveDataFile.read(app, uri) }
        if (data == null) {
            _ui.update {
                it.copy(message = "This video has no driving data to show. It may not be from Dashcam Stitcher 1.12 or newer, " +
                    "or it was compressed when it was sent: ask for it to be sent as a file or document instead " +
                    "(in WhatsApp: attach → Document), or by Quick Share, Google Drive or email.")
            }
            return@launch
        }
        withContext(Dispatchers.IO) { shared.save(uri, data, DriveDataFile.toJson(data)) }
        _ui.update { it.copy(viewing = SharedView(uri, data)) }
    }

    fun closeShared() = _ui.update { it.copy(viewing = null) }

    fun setSpeedMode(m: SpeedMode) {
        _ui.update { it.copy(speedMode = m) }
        prefs.edit { putString("speedMode", m.name) }
    }

    fun setSound(sound: Sound) {
        _ui.update { it.copy(sound = sound) }
        prefs.edit { putString("sound", sound.name) }
    }

    fun setMusic(uri: Uri) {
        val app = getApplication<Application>()
        runCatching { app.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "Music"
        _ui.update { it.copy(sound = Sound.MUSIC, music = uri, musicName = name) }
        prefs.edit { putString("sound", Sound.MUSIC.name); putString("music", uri.toString()); putString("musicName", name) }
    }

    fun setOfferOnPlug(on: Boolean) {
        _ui.update { it.copy(offerOnPlug = on) }
        prefs.edit { putBoolean("offerOnPlug", on) }
    }

    private var makeTodayPending = false

    /** From the "card plugged in" notification: read the card, then make today's trips. */
    fun makeTodayWhenReady() {
        makeTodayPending = true
        if (_ui.value.cardUri == null) { makeTodayPending = false; return }
        rescan(selectLatest = true)
    }

    /** Ticks today's trips that haven't been made yet and makes them with the current settings. */
    fun makeToday() {
        val s = _ui.value
        val todays = s.todayUnmade.ifEmpty { s.trips.filter { it.start.toLocalDate() == LocalDate.now() } }
        if (todays.isEmpty()) {
            _ui.update { it.copy(message = "No trips from today on the card.") }
            return
        }
        _ui.update { it.copy(date = LocalDate.now(), checkedTrips = todays.map { t -> t.start }.toSet(), trims = emptyMap()) }
        export()
    }

    /** Remembers who was driving a trip (null = not set). Keyed by the first clip's name, which never changes. */
    fun setDriver(trip: Trip, driver: Driver?) {
        val key = trip.clips.first().name
        _ui.update { s ->
            val drivers = if (driver == null) s.drivers - key else s.drivers + (key to driver)
            s.copy(drivers = drivers, progress = s.progress?.map { if (it.trip.start == trip.start) it.copy(driver = driver) else it })
        }
        prefs.edit { putStringSet("drivers", _ui.value.drivers.map { (k, v) -> "$k|${v.name}" }.toSet()) }
    }

    fun driverOf(trip: Trip): Driver? = _ui.value.drivers[trip.clips.first().name]

    /** Opens the Progress page and scores every trip on the card that has GPS. */
    fun openProgress() {
        _ui.update { it.copy(showProgress = true, progress = null) }
        viewModelScope.launch {
            val s = _ui.value
            val uri = s.cardUri
            val p = s.profile
            val card = if (uri == null || p == null) emptyList() else s.trips.mapNotNull { trip ->
                val score = scoreTrip(scanner.speed(uri, p, s.source, trip)) ?: return@mapNotNull null
                Session(trip, score, s.drivers[trip.clips.first().name])
            }
            // Videos opened on this phone, unless the same trip is also on the card.
            val opened = withContext(Dispatchers.IO) { shared.all() }.mapNotNull { e ->
                if (card.any { c -> !e.data.start.isBefore(c.trip.start) && e.data.start.isBefore(c.trip.end) }) return@mapNotNull null
                val trip = DriveDataFile.asTrip(e.uri, e.data)
                val score = scoreTrip(e.data.speed) ?: return@mapNotNull null
                Session(trip, score, s.drivers[trip.clips.first().name] ?: e.data.driver)
            }
            _ui.update { it.copy(progress = (card + opened).sortedByDescending { x -> x.trip.start }) }
        }
    }

    fun closeProgress() = _ui.update { it.copy(showProgress = false) }

    fun setProgressFilter(d: Driver?) {
        _ui.update { it.copy(progressFilter = d) }
        prefs.edit { putString("progressFilter", d?.name) }
    }

    /** From the Progress page: jump to that trip's day and open its preview. */
    fun openTripFromProgress(trip: Trip) {
        if (trip.clips.first().name.startsWith(DriveDataFile.SHARED_PREFIX)) {
            val e = shared.all().firstOrNull { it.data.start == trip.start } ?: return
            _ui.update { it.copy(showProgress = false, viewing = SharedView(e.uri, e.data)) }
            return
        }
        _ui.update {
            it.copy(showProgress = false, date = trip.start.toLocalDate(), checkedTrips = setOf(trip.start), previewing = trip)
        }
    }

    fun showHistory(show: Boolean) = _ui.update { it.copy(showHistory = show) }

    fun setQuality(q: Quality) {
        _ui.update { it.copy(quality = q) }
        prefs.edit { putString("quality", q.name) }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }

    fun export() = viewModelScope.launch {
        val s = _ui.value
        if (s.segments.isEmpty() || s.activeOutputs.isEmpty()) return@launch
        val outputs = Output.entries.filter { it in s.activeOutputs }
        val day = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")
        val hm = DateTimeFormatter.ofPattern("HHmm")
        val hms = DateTimeFormatter.ofPattern("HHmmss")
        // One set of videos per trip: smaller files, and one problem trip can't spoil the rest.
        val requests = s.segments.map { seg ->
            val trip = s.tripsOnDate.firstOrNull { seg.clips.first() in it.clips }
            val track = trip?.let { track(it) }?.takeIf { it.hasData }
            val marks = track?.takeIf { s.review }?.takeIf { s.hudDial || s.hudGraph || s.hudCircle || s.hudClock }
                ?.let { DrivingMarks(it, s.speedUnit, s.hudDial, s.hudGraph, s.hudCircle, trip.start, s.hudClock) }
            val cam = s.secondPicture
            // Put the chosen camera in the second slot (or none, when it's the map only).
            val clips = seg.clips.map { c ->
                when {
                    cam == null -> c.copy(interior = null)
                    cam == s.thirdCam -> c.copy(interior = c.third)
                    else -> c
                }
            }
            val map = track?.takeIf { s.showMap && Output.BOTH in outputs }?.let {
                MapOptions(it, s.speedUnit, withCamera = cam != null, tiles = s.mapTiles, hideEndsMeters = if (s.mapHideEnds) 400 else 0)
            }
            val trimmed = seg.firstStartMs > 0 || seg.lastEndMs != null
            val title = if (trimmed) seg.from.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss")) + "-" + seg.to.format(hms)
            else seg.from.format(day) + "-" + seg.to.format(hm)
            ExportRequest(
                clips = clips,
                outputs = outputs,
                layout = s.layout,
                title = title + if (s.source != Source.NORMAL) " ${s.source.label}" else "",
                firstStartMs = seg.firstStartMs,
                lastEndMs = seg.lastEndMs,
                quality = s.quality,
                pipCorner = s.pipCorner,
                pipSize = s.pipSize,
                tripStart = trip?.start,
                marks = marks,
                marksOnSingle = s.marksOnSingle,
                mainLabel = s.mainCam.label,
                secondLabel = (cam ?: s.secondCam ?: CamRole.INTERIOR).label,
                map = map,
                mirrorMain = s.mirrorRear && s.mainCam == CamRole.REAR,
                mirrorSecond = s.mirrorRear && cam == CamRole.REAR,
                driver = trip?.let { s.drivers[it.clips.first().name] },
                speed = track?.takeIf { s.review },
                sound = if (s.sound == Sound.MUSIC && s.music == null) Sound.CAR else s.sound,
                music = s.music,
                speedMode = s.speedMode,
            )
        }
        val made = s.madeTrips + s.segments.mapNotNull { seg -> s.tripsOnDate.firstOrNull { seg.clips.first() in it.clips }?.start?.toString() }
        _ui.update { it.copy(madeTrips = made) }
        prefs.edit { putStringSet("madeTrips", made.sorted().takeLast(500).toSet()) }
        ExportManager.start(getApplication(), requests)
    }
}
