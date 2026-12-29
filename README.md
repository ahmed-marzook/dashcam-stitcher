# Dashcam Stitcher

An Android app that turns a dashcam's one-minute clips into whole-trip videos, straight from the SD card (plugged into the phone with a USB card reader). It also reads the dashcam's GPS log to review driving: speed, harsh braking and hard acceleration. It was built for a learner driver.

## Supported dashcams

| Dashcam | Videos | GPS (speed, driving review, display) | Tried on a real card |
|---|---|---|---|
| **STZ-DR900** (front + interior) | ✅ | ✅ separate NMEA logs | ✅ |
| **VIOFO** A119, A129, A139, A229 (front, rear, interior) | ✅ | ✅ embedded in the MP4 (Novatek freeGPS) | ❌ not yet: tested only with clips converted from STZ-DR900 footage |

The app detects the dashcam from the card (or you can choose it under **Dashcam**) and only shows what that camera can do:

- a single-camera card makes one video;
- a card without GPS has no speed, driving review or on-screen display.

**Your dashcam isn't listed?** Most cameras can be added with one small file and no code. See [docs/ADDING_A_DASHCAM.md](docs/ADDING_A_DASHCAM.md), or open a **New dashcam** issue with the app's "Share card layout" text. The same GPS reader as VIOFO should also work for other Novatek-based cameras (Vantrue, Azdome, Rove, Anker Roav), once someone adds a profile for their file names.

<details><summary>STZ-DR900 card layout</summary>

| What | Where / format |
|---|---|
| Recordings | `NORMAL/`, `PARKING/`, `MANUAL/`, `IMPACT/`, one folder per minute named `yyMMddHHmmss` |
| Video | `<name>_FR.MP4` (front) and `<name>_IN.MP4` (interior), H.264 1080p with AAC sound, about 60 s each |
| Thumbnails | `<name>/.INFO/<name>_FR.JPG` and `_IN.JPG` |
| GPS log | `NMEA/<folder>/<name>/<name>.NMEA`: standard `$GPRMC` sentences at 2 Hz (speed in knots), plus the camera's own `$GSENS` accelerometer lines and `$JK…` lines |
| Clock | Set to Japan time (GMT+9) out of the box. The app has a time zone setting to correct it. |
</details>

## What it does

- **Finds your trips.** It groups clips into trips (a gap of more than 3 minutes starts a new trip). You can pick the latest trip, today's, or any day with recordings. Each trip shows thumbnails of the road and the inside camera.
- **Makes three kinds of video.** Front only, interior only, or both together (picture-in-picture with a choice of corner and size, side by side, or stacked).
  - **Second picture:** the combined video can show the interior or rear camera, a **minimap**, or the map plus a camera. On three-camera dashcams, pick interior or rear. Rear footage can be mirrored if it's the wrong way round.
  - **Minimap:** the trip's route coloured by speed (blue slow → red fast), with a dot following the car, on a free [OpenStreetMap](https://www.openstreetmap.org/copyright) street map. It can also use a plain background with no download. By default it leaves out the first and last 400 m of each trip, so home isn't shown.
  - Front and interior videos are joined without re-encoding, so they're quick and lossless.
- **Quality.** Full (original 1080p), Small (720p, about 20 MB a minute) or Smallest (480p, about 10 MB a minute).
- **Playback.** Normal speed; **Speed up quiet parts** (steady cruising at 40 mph and up plays at 4×, everything else at normal speed); or a **Highlights reel** of about a minute, with driving events, turns and roundabouts at normal speed and the rest sped up. The on-screen display stays in sync either way.
- **Sound.** Car sound, no sound, or your own music track (repeating) instead.
- **Card plugged in.** When the card reader is plugged in, a notification offers to make today's trips with one tap, using your usual settings. The app also shows a "Today: N trips not made yet" banner. Can be turned off.
- **Preview and trim.** Watch the whole trip, switch between cameras, and keep just part of it.
- **Time zone fix.** For dashcams whose clock is set to another time zone (for example Japan time).
- **Driving review**, from the dashcam's own GPS data:
  - Speed graph, in mph or km/h.
  - Harsh braking, hard acceleration and hard cornering (0.35 g or more sideways for a second), marked on the graph and listed. Tap one to jump to that moment.
  - **Turns and roundabouts**, found from the GPS heading (no map data needed): each one listed with the speed going in, the slowest point and the speed coming out, and which way she left a roundabout. Tap one to watch it. A sharp bend can show up as a turn.
  - A slim, see-through on-screen display along the bottom of exported videos:
    - a speed dial;
    - a rolling 60-second speed graph with pins at each event;
    - the date and time;
    - a G-force circle (braking, speeding up and turning, from GPS speed and heading).

    Each part can be switched off; all are on by default.
  - A score out of 100 for each trip, and a **Driving progress** page with averages, rates per 10 miles and a trend.
  - Tag each trip as driven by the learner or by someone else, and filter progress by driver.
- **Copes with flaky card readers.** It copies the clips to the phone before joining them, waits and resumes if the card drops out, and checks free space first. It also shows a card health check.
- **Saved videos.** Play, share or delete what you've made. Delete moves a video to Android's bin.
- **Send a video with its driving review.** Made videos carry their speed graph, events, score and driver inside the file (no GPS positions). Someone else with the app can open the video (from Files, or Share → Dashcam Stitcher) and see the speed graph and events, without the SD card. It's also added to their Progress page.
  - Send it as a file: WhatsApp's normal video send re-compresses it and drops the data, so use attach → **Document**, Quick Share, Google Drive or email. The on-screen display is part of the picture either way.

Nothing is ever written to the SD card. Working copies are deleted after each export.

## Privacy

- The app reads the card and never changes it. Nothing is uploaded.
- The only internet use is the minimap's street map: the map tiles for the trip's area are downloaded from OpenStreetMap's servers (which can see which area was asked for) and kept on the phone for a week. Turn **Street map behind the route** off to use no internet at all.
- Driving data stored inside made videos has speed and heading only, never GPS positions. The minimap is drawn into the picture, with the trip's start and end hidden by default.

## How the score works

Every trip starts at 100. Each harsh brake costs 12 points (18 if very hard) and each hard acceleration costs 8. Penalties are scaled by distance, and trips under 10 miles count as 10. Trips under 1 mile aren't scored.

- **Harsh braking:** slowing at about 0.3 g or more for at least a second.
- **Hard acceleration:** speeding up at about 0.28 g or more for at least a second.
- **Hard cornering:** about 0.35 g or more sideways for at least a second (from GPS speed × how fast the heading changes). Costs the same as a hard acceleration.

The thresholds are in `SpeedData.kt` and the weights in `DrivingScore.kt`.

## Building

- Android Studio, or the Gradle wrapper with JDK 17 or newer: `./gradlew assembleDebug`
- The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
- Built with Kotlin, Jetpack Compose (Material 3) and AndroidX Media3 (Transformer, ExoPlayer).
- Works on Android 10 (API 29) and newer.

## Code map

| File | What it does |
|---|---|
| `DashcamProfile.kt`, `assets/dashcams/*.json` | Dashcam profiles: folders, file names, cameras, GPS type, clock |
| `CardScanner.kt` | Reads the card through the Storage Access Framework, following the profile: clips, trips, thumbnails, GPS, card health |
| `NovatekGps.kt` | Reads GPS embedded in Novatek-based cameras' MP4s (VIOFO and others) |
| `MiniMap.kt` | The minimap: OpenStreetMap tiles (cached), the speed-coloured route and the moving dot |
| `VideoSpeed.kt` | Speed plans for the highlights reel and sped-up quiet parts |
| `CardPlugReceiver.kt` | The "card plugged in" notification |
| `DriveData.kt` | Driving data stored inside made videos, and videos opened from someone else |
| `Exporter.kt` | Media3 compositions for each video type and layout |
| `ExportService.kt` | Foreground service that copies the clips, runs the exports and saves them to Movies/Dashcam |
| `DrivingMarks.kt` | The on-screen display (speed dial, graph, date and time, G-force circle) drawn onto video frames |
| `SpeedData.kt` | NMEA parsing and harsh braking / hard acceleration detection |
| `DrivingScore.kt`, `ProgressScreen.kt` | Trip scores and the progress page |
| `MainActivity.kt`, `MainViewModel.kt`, `PreviewScreen.kt`, `SpeedGraph.kt`, `LayoutPreview.kt`, `HistoryScreen.kt`, `CardHealth.kt` | Screens and state |

## Future ideas

- **More dashcams:** profiles for Vantrue, Azdome, Rove and Anker Roav (same GPS reader as VIOFO), then 70mai (GPS in a separate `GPSData` text file), BlackVue (`.gps` files), Nextbase, Thinkware and Garmin. Each needs sample files from a real card.
- **Three-camera videos:** front + interior + rear in one video. Today, you choose interior or rear as the second picture.
- **Use the dashcam's accelerometer** (`$GSENS`, 10 Hz) alongside GPS for sharper braking detection. This needs the camera's mounting angle to be worked out first.
- **Speed limits.** Compare speed against the local limit, for example from OpenStreetMap data.
