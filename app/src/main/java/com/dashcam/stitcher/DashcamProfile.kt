package com.dashcam.stitcher

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.time.LocalDateTime

/** What a camera on the dashcam points at. */
enum class CamRole(val label: String) { FRONT("Front"), REAR("Rear"), INTERIOR("Interior") }

/** Where a dashcam keeps its GPS track, if it has one. */
enum class GpsKind(val key: String) {
    NONE("none"),
    NMEA_FOLDER("nmea-folder"),  // separate NMEA text logs in their own folder (STZ-DR900)
    NOVATEK("novatek"),          // "freeGPS" blocks inside each MP4 (VIOFO, Vantrue, Azdome, ...)
}

/**
 * How one dashcam model lays out its SD card. Loaded from app/src/main/assets/dashcams/<id>.json,
 * so support for a new camera can be added without writing Kotlin. See docs/ADDING_A_DASHCAM.md.
 */
data class DashcamProfile(
    val id: String,
    val name: String,
    val models: String,
    val tested: Boolean,
    /** Paths (relative to the card's top folder) that must all exist for auto-detect to pick this profile. */
    val detect: List<String>,
    /** Folder(s) for each kind of recording, relative to the card's top folder. */
    val sources: Map<Source, List<String>>,
    /** True: one folder per clip, named by [clipName], holding a file per camera. False: all files in one folder. */
    val folderPerClip: Boolean,
    /** Gives the clip's start time with named groups y (2 or 4 digits), M, d, h, m, s, and optionally cam. */
    val clipName: Regex,
    /** Gives the camera (group "cam") from a file name; defaults to [clipName]. */
    val fileName: Regex,
    /** Camera code from the "cam" group → which camera it is. Key "" = no camera code in the name. */
    val cameras: Map<String, CamRole>,
    val gps: GpsKind,
    val nmeaFolder: String,
    /** The camera writes small JPG stills in a ".INFO" folder inside each clip folder. */
    val infoThumbnails: Boolean,
    /** The clock time zone this camera usually ships with (null = same as the phone). */
    val clock: DashcamClock?,
) {
    val hasGps: Boolean get() = gps != GpsKind.NONE

    /** Recording kinds this camera has, in the app's usual order. */
    val sourceList: List<Source> get() = Source.entries.filter { it in sources }

    /** The clip's start time from a folder or file name, as the dashcam's clock wrote it; null if it doesn't match. */
    fun timeOf(name: String): LocalDateTime? {
        val m = clipName.find(name) ?: return null
        return runCatching {
            fun g(n: String) = m.groups[n]!!.value.toInt()
            val y = m.groups["y"]!!.value.let { if (it.length == 2) 2000 + it.toInt() else it.toInt() }
            LocalDateTime.of(y, g("M"), g("d"), g("h"), g("m"), g("s"))
        }.getOrNull()
    }

    /** Which camera a video file belongs to, or null if it isn't one of this dashcam's video files. */
    fun roleOf(file: String): CamRole? {
        val m = fileName.find(file) ?: return null
        val code = runCatching { m.groups["cam"]?.value }.getOrNull()?.uppercase() ?: ""
        return cameras[code]
    }

    companion object {
        /** All built-in profiles, in auto-detect order. Bad files are skipped (and logged). */
        fun loadAll(context: Context): List<DashcamProfile> {
            val names = runCatching { context.assets.list("dashcams")?.toList() }.getOrNull().orEmpty()
            return names.filter { it.endsWith(".json") }.sorted().mapNotNull { file ->
                runCatching {
                    parse(context.assets.open("dashcams/$file").bufferedReader().use { it.readText() })
                }.onFailure { Log.w("DashcamProfile", "Skipping $file: ${it.message}") }.getOrNull()
            }
        }

        fun parse(json: String): DashcamProfile {
            val o = JSONObject(json)
            fun strings(key: String) = o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            val src = o.getJSONObject("sources")
            val sources = Source.entries.mapNotNull { s ->
                src.optJSONArray(s.name)?.let { a -> s to (0 until a.length()).map { a.getString(it) } }
            }.toMap()
            require(sources.isNotEmpty()) { "no sources" }
            val cams = o.getJSONObject("cameras")
            val cameras = cams.keys().asSequence().associate { k ->
                k.uppercase() to CamRole.valueOf(cams.getString(k).uppercase())
            }
            val flags = setOf(RegexOption.IGNORE_CASE)
            val clipName = Regex(o.getString("clipName"), flags)
            val gpsKey = o.optString("gps", "none")
            return DashcamProfile(
                id = o.getString("id"),
                name = o.getString("name"),
                models = o.optString("models", ""),
                tested = o.optBoolean("tested", false),
                detect = strings("detect"),
                sources = sources,
                folderPerClip = o.optBoolean("folderPerClip", false),
                clipName = clipName,
                fileName = o.optString("fileName", "").takeIf { it.isNotEmpty() }?.let { Regex(it, flags) } ?: clipName,
                cameras = cameras,
                gps = GpsKind.entries.firstOrNull { it.key == gpsKey } ?: error("unknown gps \"$gpsKey\""),
                nmeaFolder = o.optString("nmeaFolder", "NMEA"),
                infoThumbnails = o.optBoolean("infoThumbnails", false),
                clock = o.optString("clock", "").takeIf { it.isNotEmpty() }?.let { DashcamClock.valueOf(it) },
            )
        }
    }
}
