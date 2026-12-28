# Dashcam Stitcher

An Android app that turns a dashcam's one-minute clips into whole-trip videos, straight from the SD card (plugged into the phone with a USB card reader). It also reads the dashcam's GPS log to review driving: speed, harsh braking and hard acceleration. It was built for a learner driver.

## Supported dashcam

So far this has only been built and tested with the **STZ-DR900**, a Japanese-market front-and-interior dashcam. It expects that camera's card layout:

| What | Where / format |
|---|---|
| Recordings | `NORMAL/`, `PARKING/`, `MANUAL/`, `IMPACT/`, one folder per minute named `yyMMddHHmmss` |
| Video | `<name>_FR.MP4` (front) and `<name>_IN.MP4` (interior), H.264 1080p with AAC sound, about 60 s each |
| Thumbnails | `<name>/.INFO/<name>_FR.JPG` and `_IN.JPG` |
| GPS log | `NMEA/<folder>/<name>/<name>.NMEA`: standard `$GPRMC` sentences at 2 Hz (speed in knots), plus the camera's own `$GSENS` accelerometer lines and `$JK…` lines |
| Clock | Set to Japan time (GMT+9) out of the box. The app has a time zone setting to correct it. |

Other dashcams will probably need changes; see **Future ideas** below.

## What it does

- **Finds your trips.** It groups clips into trips (a gap of more than 3 minutes starts a new trip). You can pick the latest trip, today's, or any day with recordings. Each trip shows thumbnails of the road and the inside camera.
- **Makes three kinds of video.** Front only, interior only, or both together (picture-in-picture with a choice of corner and size, side by side, or stacked).
  - Front and interior videos are joined without re-encoding, so they're quick and lossless.
- **Quality.** Full (original 1080p), Small (720p, about 20 MB a minute) or Smallest (480p, about 10 MB a minute).
- **Preview and trim.** Watch the whole trip, switch between cameras, and keep just part of it.
- **Time zone fix.** For dashcams whose clock is set to another time zone (for example Japan time).
- **Driving review**, from the dashcam's own GPS data:
  - Speed graph, in mph or km/h.
  - Harsh braking and hard acceleration, marked on the graph and listed. Tap one to jump to that moment.
  - A slim, see-through on-screen display in exported videos, just above the dashcam's own date line: a speed dial, a rolling 60-second speed graph with pins at each event, and a G-force circle (braking, speeding up and turning, from GPS speed and heading). Each part can be switched off; all are on by default.
  - A score out of 100 for each trip, and a **Driving progress** page with averages, rates per 10 miles and a trend.
  - Tag each trip as driven by the learner or by someone else, and filter progress by driver.
- **Copes with flaky card readers.** It copies the clips to the phone before joining them, waits and resumes if the card drops out, and checks free space first. It also shows a card health check.
- **Saved videos.** Play, share or delete what you've made. Delete moves a video to Android's bin.

Nothing is ever written to the SD card. Working copies are deleted after each export.

## How the score works

Every trip starts at 100. Each harsh brake costs 12 points (18 if very hard) and each hard acceleration costs 8. Penalties are scaled by distance, and trips under 10 miles count as 10. Trips under 1 mile aren't scored.

- **Harsh braking:** slowing at about 0.3 g or more for at least a second.
- **Hard acceleration:** speeding up at about 0.28 g or more for at least a second.

The thresholds are in `SpeedData.kt` and the weights in `DrivingScore.kt`.

## Building

- Android Studio, or the Gradle wrapper with JDK 17 or newer: `./gradlew assembleDebug`
- The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
- Built with Kotlin, Jetpack Compose (Material 3) and AndroidX Media3 (Transformer, ExoPlayer).
- Works on Android 10 (API 29) and newer.

## Code map

| File | What it does |
|---|---|
| `CardScanner.kt` | Reads the card through the Storage Access Framework: clips, trips, thumbnails, GPS, card health |
| `Exporter.kt` | Media3 compositions for each video type and layout |
| `ExportService.kt` | Foreground service that copies the clips, runs the exports and saves them to Movies/Dashcam |
| `DrivingMarks.kt` | The speed box and event banner drawn onto video frames |
| `SpeedData.kt` | NMEA parsing and harsh braking / hard acceleration detection |
| `DrivingScore.kt`, `ProgressScreen.kt` | Trip scores and the progress page |
| `MainActivity.kt`, `MainViewModel.kt`, `PreviewScreen.kt`, `SpeedGraph.kt`, `LayoutPreview.kt`, `HistoryScreen.kt`, `CardHealth.kt` | Screens and state |

## Future ideas

- **Work with other dashcams.** The DR900-specific details are currently in `CardScanner.kt` and `SpeedData.kt`. They could move into a *dashcam profile* for each model, covering:
  - folder names and how clips are named (and how the date and time are read from the name);
  - which file is which camera (`_FR`/`_IN`, `_F`/`_R`, `A`/`B`, …), including single-camera and three-camera models;
  - where the thumbnails are, if there are any;
  - the GPS format: separate NMEA files, GPS embedded in the MP4, or none;
  - the clip length and the default clock time zone.
- **Detect the camera automatically** by looking at the card's folders and file names, with a manual choice as a fallback.
- **Use the dashcam's accelerometer** (`$GSENS`, 10 Hz) alongside GPS for sharper braking detection. This needs the camera's mounting angle to be worked out first.
- **Keep driving history on the phone**, so scores survive after the dashcam records over old footage.
- **Speed limits.** Compare speed against the local limit, for example from OpenStreetMap data.
