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
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Part of a trip to keep, in milliseconds from the trip's start. */
data class Trim(val startMs: Long, val endMs: Long)

/** Wall-clock offset of a clip from the start of its trip. */
fun Trip.offsetMs(clip: Clip): Long = Duration.between(start, clip.start).toMillis()
val Trip.lengthMs: Long get() = Duration.between(start, end).toMillis()

data class UiState(
    val cardUri: Uri? = null,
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
    val hudCircle: Boolean = true,  // also draw marks on front/interior-only videos (slower)
    val showHistory: Boolean = false,
    val drivers: Map<String, Driver> = emptyMap(),   // who drove, by the trip's first clip name
    val showProgress: Boolean = false,
    val progress: List<Session>? = null,             // null while loading
    val progressFilter: Driver? = null,
) {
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
    private val _ui = MutableStateFlow(
        UiState(
            cardUri = prefs.getString("card", null)?.let(Uri::parse),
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
        return scanner.thumbnail(uri, clip, front)
    }

    fun onCardPicked(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            runCatching {
                app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (!scanner.looksLikeCard(uri)) {
                _ui.update { it.copy(message = "That folder doesn't look like the dashcam card. Pick the card itself (the top folder that contains NORMAL).") }
                return@launch
            }
            prefs.edit { putString("card", uri.toString()) }
            _ui.update { it.copy(cardUri = uri, message = null) }
            rescan(selectLatest = true)
        }
    }

    fun setSource(source: Source) {
        _ui.update { it.copy(source = source) }
        rescan(selectLatest = true)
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
            val result = runCatching { scanner.scan(uri, _ui.value.source, _ui.value.clock) }
            _ui.update { s ->
                result.fold(
                    onSuccess = { trips ->
                        val next = s.copy(scanning = false, trips = trips, trims = emptyMap(),
                            message = if (trips.isEmpty()) "No ${s.source.label.lowercase()} recordings on the card." else null)
                        if (selectLatest || s.date == null) next.withLatest() else next
                    },
                    onFailure = {
                        s.copy(scanning = false, trips = emptyList(),
                            message = "Can't read the card. Check the card reader is plugged in, then tap refresh.")
                    },
                )
            }
            // Health check after the trips are showing, so it never holds them up.
            if (result.isSuccess) {
                val source = _ui.value.source
                val health = scanner.health(uri, source)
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

    fun setHud(dial: Boolean = _ui.value.hudDial, graph: Boolean = _ui.value.hudGraph, circle: Boolean = _ui.value.hudCircle) {
        _ui.update { it.copy(hudDial = dial, hudGraph = graph, hudCircle = circle) }
        prefs.edit { putBoolean("hudDial", dial); putBoolean("hudGraph", graph); putBoolean("hudCircle", circle) }
    }

    fun setMarksOnSingle(on: Boolean) {
        _ui.update { it.copy(marksOnSingle = on) }
        prefs.edit { putBoolean("marksOnSingle", on) }
    }

    /** GPS speed and driving events for a trip, or null when the review is switched off. */
    suspend fun speed(trip: Trip): TripSpeed? {
        val s = _ui.value
        if (!s.drivingReview) return null
        val uri = s.cardUri ?: return null
        return scanner.speed(uri, s.source, trip)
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
            val uri = s.cardUri ?: return@launch _ui.update { it.copy(progress = emptyList()) }
            val sessions = s.trips.mapNotNull { trip ->
                val score = scoreTrip(scanner.speed(uri, s.source, trip)) ?: return@mapNotNull null
                Session(trip, score, s.drivers[trip.clips.first().name])
            }
            _ui.update { it.copy(progress = sessions) }
        }
    }

    fun closeProgress() = _ui.update { it.copy(showProgress = false) }

    fun setProgressFilter(d: Driver?) {
        _ui.update { it.copy(progressFilter = d) }
        prefs.edit { putString("progressFilter", d?.name) }
    }

    /** From the Progress page: jump to that trip's day and open its preview. */
    fun openTripFromProgress(trip: Trip) = _ui.update {
        it.copy(showProgress = false, date = trip.start.toLocalDate(), checkedTrips = setOf(trip.start), previewing = trip)
    }

    fun showHistory(show: Boolean) = _ui.update { it.copy(showHistory = show) }

    fun setQuality(q: Quality) {
        _ui.update { it.copy(quality = q) }
        prefs.edit { putString("quality", q.name) }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }

    fun export() = viewModelScope.launch {
        val s = _ui.value
        if (s.segments.isEmpty() || s.outputs.isEmpty()) return@launch
        val outputs = Output.entries.filter { it in s.outputs }
        val day = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")
        val hm = DateTimeFormatter.ofPattern("HHmm")
        val hms = DateTimeFormatter.ofPattern("HHmmss")
        // One set of videos per trip: smaller files, and one problem trip can't spoil the rest.
        val requests = s.segments.map { seg ->
            val trip = s.tripsOnDate.firstOrNull { seg.clips.first() in it.clips }
            val marks = trip?.let { speed(it) }?.takeIf { it.hasData }?.takeIf { s.hudDial || s.hudGraph || s.hudCircle }
                ?.let { DrivingMarks(it, s.speedUnit, s.hudDial, s.hudGraph, s.hudCircle, trip.start) }
            val trimmed = seg.firstStartMs > 0 || seg.lastEndMs != null
            val title = if (trimmed) seg.from.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss")) + "-" + seg.to.format(hms)
            else seg.from.format(day) + "-" + seg.to.format(hm)
            ExportRequest(
                clips = seg.clips,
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
            )
        }
        ExportManager.start(getApplication(), requests)
    }
}
