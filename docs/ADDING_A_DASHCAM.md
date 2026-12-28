# Adding support for a dashcam

Each dashcam the app understands is described by one small JSON file in
[`app/src/main/assets/dashcams/`](../app/src/main/assets/dashcams). Adding a camera usually means adding one file. You don't need to write any Kotlin.

The app picks the right file automatically: **Dashcam → Detect automatically**. Users can also choose one by hand.

## 1. Look at your card

Put the card in a computer, or use the app: **Dashcam → Share card layout**. That lists the card's folder and file names, and never the videos or the GPS data. Note down:

- **Folders:** which folder holds normal driving, parking and locked/impact clips. For example, VIOFO uses `DCIM/Movie` and `DCIM/Movie/RO`.
- **Folder per clip, or files side by side:** does each clip get its own folder holding a file per camera (STZ-DR900), or are all the files in one folder (VIOFO)?
- **How names carry the time:** for example, `2019_0605_104508_002F.MP4` is 5 June 2019, 10:45:08.
- **Which letter or code means which camera:** for example, `F` front, `R` rear, `I` interior.
- **Where the GPS is:**
  - separate NMEA text files (`nmea-folder`);
  - inside the MP4 the way Novatek-based cameras do it (`novatek`, used by VIOFO, Vantrue, Azdome, Rove, Anker Roav);
  - `none`.

  If yours is something else, please open an issue. A new GPS format needs a small reader in code (see below).
- **The clock:** is the camera's clock set to local time (`PHONE`), UTC (`UTC`) or Japan time (`JAPAN`) out of the box?

## 2. Write the profile

Copy [`viofo.json`](../app/src/main/assets/dashcams/viofo.json) and name the copy after your camera's `id`, for example `vantrue-n4.json`.

| Field | Meaning |
|---|---|
| `id` | Short name, the same as the file name without `.json`. |
| `name`, `models` | What people see in the Dashcam list. |
| `tested` | `true` once someone has tried it with a real card. |
| `detect` | Folders that must all exist for auto-detect to choose this camera. |
| `sources` | Folders for `NORMAL` (driving), `PARKING`, `MANUAL` and `IMPACT` (locked/event). Leave out the ones your camera doesn't have. |
| `folderPerClip` | `true` if every clip has its own folder; `false` if the files sit side by side. |
| `clipName` | A [regular expression](https://regex101.com/) that matches a clip's folder name (`folderPerClip: true`) or file name (`false`). It needs named groups `y` (2 or 4 digits), `M`, `d`, `h`, `m` and `s`, and optionally `cam` for the camera code. Matching ignores upper and lower case. |
| `fileName` | Only for `folderPerClip: true`: matches each video file inside a clip folder, with a `cam` group. |
| `cameras` | Camera code → `front`, `rear` or `interior`. Use `""` for files without a code. |
| `gps` | `none`, `nmea-folder` or `novatek`. |
| `nmeaFolder` | For `nmea-folder`: the folder holding the logs (default `NMEA`). |
| `infoThumbnails` | `true` if the camera writes small JPG stills in a `.INFO` folder inside each clip folder. Otherwise the app takes a frame from the video. |
| `clock` | `PHONE`, `UTC` or `JAPAN`: the time zone the camera usually ships with. Users can change it. |
| `examples` | Real names from your card, under `clipName` (and `fileName`). These are checked automatically. |

In JSON, every backslash in a regular expression has to be doubled. For example, `\d` is written `\\d`.

The app only offers what the card actually has:

- a card with one camera gets one video, with no "both" option;
- with front and rear, "Both" combines those two;
- with front, interior and rear, it combines front and interior;
- a camera with `gps: none` gets no speed graph, driving review, scores or on-screen display.

## 3. Check it

```sh
python scripts/check_profiles.py
```

This checks every profile: required fields, known values, the regular expressions, and that each example name gives a real date and time and a known camera. GitHub runs the same check on every pull request.

Then build the app (`./gradlew assembleDebug`), install it, and open your card. The Dashcam row should say "(detected)", and your trips should be listed.

## 4. Send it

Open a pull request with your profile. In the description, say which camera and firmware you tested with.

If you can't write the profile yourself, open a **New dashcam** issue instead and paste the "Share card layout" text.

## Sample clips: mind your privacy

A sample clip helps a lot, especially for GPS. But dashcam footage shows number plates, faces and, through the GPS, where you live and drive. If you share one:

- record it on a public road away from home;
- turn off audio recording or remove the sound;
- keep it short (one clip is enough).

## A new GPS format (for developers)

GPS readers live in code:

- [`SpeedData.kt`](../app/src/main/java/com/dashcam/stitcher/SpeedData.kt) reads NMEA text;
- [`NovatekGps.kt`](../app/src/main/java/com/dashcam/stitcher/NovatekGps.kt) reads Novatek freeGPS.

To add a format:

1. Write a reader that returns `NmeaFix` values: time of day in UTC, speed in m/s, and heading.
2. Add a `GpsKind` for it in [`DashcamProfile.kt`](../app/src/main/java/com/dashcam/stitcher/DashcamProfile.kt).
3. Call your reader from `CardScanner.speed`.
4. Add the new key to `scripts/check_profiles.py`.
