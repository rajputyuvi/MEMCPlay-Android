# MEMC Play for Android

The Android version of MEMC Play: a dark-themed video player whose main feature is **MEMC**
(motion estimation / motion compensation). It creates new in-between frames on the GPU, so a
24 or 30 fps video plays at 60, 90, 120 or 144 fps. It's tested first on the Xiaomi Pad 6
(Snapdragon 870, 144 Hz) and works on Android 8.0 and newer.

The iPhone app lives in [rajputyuvi/MEMCPlay](https://github.com/rajputyuvi/MEMCPlay). This app
has the same features and layout, written in Kotlin.

## Features
- **Library:** import from Files or the Gallery (videos stay where they are, nothing is copied),
  stream links (HLS `.m3u8`, http/https), thumbnails, progress, Continue watching, series
  grouping (S01E02, 1x02, "Episode 3"), watched marks, rename and remove (long-press).
- **Plays everything** through libVLC: MP4, MKV, AVI, WebM, WMV, FLV, TS and more, with built-in
  subtitle and audio tracks.
- **Player:** opens in landscape. Back, title, Picture-in-Picture and screen lock at the top;
  ±10 s and play/pause in the middle; a seek bar with remaining time at the bottom.
- **Gestures:** tap to show or hide controls, double-tap left/right to skip 10 s, press and hold
  for 2x, swipe left/right to seek, swipe up/down on the left for brightness and on the right
  for volume, pinch for Fill or Fit.
- **Side panels:** subtitles (built-in tracks or a .srt/.vtt/.ass file, with delay), audio
  tracks, volume boost up to 200%, playback speed 0.25x–2x, and MEMC.
- **Picture:** Fit, Fill or Stretch; a rotate button on phones.
- **Resume**, and MEMC settings remembered for each video.
- **Other ways in:** "Open with → MEMC Play" and "Share → MEMC Play" from other apps.

## How MEMC works
Android has no system frame-interpolation API (unlike iOS 26), so MEMC Play has its own GPU
engine (`app/src/main/java/com/memcplay/app/memc/`):

1. With MEMC on, VLC decodes into a `SurfaceTexture` instead of drawing on screen.
2. Each real frame is copied at up to 1920×1080. A brightness pyramid (1/2 to 1/16 size) is
   built, and **block matching** finds motion vectors to the previous frame, coarse to fine.
   It's a symmetric search, so vectors sit in the in-between frame and leave no holes, and a
   vector median filter removes outliers. Scene cuts are detected and never blended.
3. On every screen refresh, the engine shows the video **90 ms behind** the decoder. The next
   real frame is then already known, and each in-between frame follows its vectors back into
   the earlier frame and forward into the later one. Where they disagree (things appearing or
   disappearing), it takes the nearer real frame instead of making a double image.
4. VLC's sound and subtitles are delayed by the same 90 ms, so everything stays in sync.
   Subtitles are drawn by VLC on their own layer, so MEMC never warps them.

- **Targets:** Original / 60 / 90 / 120 / 144 fps (only rates the screen supports). The app asks
  Android for a matching refresh rate.
- **Smoothness:** Low (cinematic) / Medium / High, as on iPhone.
- **Keeping up:** if the device misses frames, the processing size steps down (1080p → 720p →
  540p). When the device gets hot it steps down, and when it's very hot MEMC pauses. Battery
  saver also lowers the detail.
- **Safe by design:** with MEMC off, VLC draws straight to the screen and none of the MEMC code
  runs. If MEMC can't get frames from a video, that video switches back to normal playback.

### AI engine (RIFE)
The MEMC panel has an **Engine** choice: **Fast** (the motion matching above) or **AI (RIFE)**.
The AI engine works like SVP's RIFE mode, adapted for a phone or tablet GPU:

- **RIFE v4.6** (a neural network for frame interpolation) runs through
  [ncnn](https://github.com/Tencent/ncnn) on the GPU with Vulkan, on its own thread
  (`app/src/main/cpp/rife_jni.cpp`).
- RIFE works on a **small copy** of each pair of frames (starting at 384 px wide on a
  Snapdragon 870), but MEMC Play doesn't use RIFE's small picture. It takes RIFE's **motion and
  blend mask** and applies them to the **full-size frames** on the GPU (`RIFE_INTERP`), so the
  picture stays sharp. In tests, motion from a 384 px copy applied to full size scored 39.0 dB
  against 36.6 dB for enlarging RIFE's own small picture.
- **One RIFE run per pair of real frames** covers every in-between frame (for 60, 120 or
  144 fps), because the motion is scaled for each moment and the mask reweighted toward the nearer
  frame. That scored better than running RIFE again for each moment.
- **Never stutters:** the picture runs 160 ms behind the decoder to give RIFE time (more, up to
  400 ms, on slower GPUs where RIFE needs longer), with sound and subtitles delayed to match. Any in-between frame RIFE hasn't finished is made by the fast
  engine instead. The status line shows the share, e.g. "MEMC 24 → 60 fps · AI 85%".
- **Adapts to the device:** RIFE's working size goes down (to 256 px) when it can't finish a pair
  within ~70% of a frame's time, and up (to 640 px) when there's room.
- **Quality vs the fast engine** (PSNR on test clips, higher is better): fast pan **38.1 dB vs
  31.6 dB**, object moving over a background 26.4 vs 25.1, movie trailer 39.0 vs 38.4. RIFE gains
  most on fast or complex motion.

### Checking MEMC without a phone
- `python3 tools/memc_test.py clip60.mp4` runs the same shaders on a PC (OpenGL). It drops every
  other frame of a 60 fps clip, rebuilds the missing frames, and compares them with the real
  ones (PSNR). In testing, MEMC scored 38–39 dB on a fast pan against 19 dB for plain blending,
  and 38 dB against 34 dB on a movie trailer.
- `python3 tools/check_shaders_es.py` compiles every shader with a real OpenGL ES 3.0 compiler.
- `./gradlew testDebugUnitTest` tests the frame timing (even pacing, no early frames,
  pause/seek).
- `tools/rife/vk_test.cpp` runs the app's exact RIFE code path on desktop Vulkan (Mesa lavapipe),
  so GPU-path problems can be found without a phone.
- `tools/rife/` also has the PC tools used to measure RIFE: `rife_test.cpp` runs the model with ncnn on
  the CPU, and `rife_eval.py` compares RIFE (full size, small copy, motion on full frames) with
  the fast engine.

## Building without a PC setup (GitHub Actions)
Every push to `main` builds the APK. Open the **Actions** tab, open the latest
"Build MEMC Play APK" run, and download **MEMCPlay-android-apk** from *Artifacts*. Unzip it:

- `app-arm64-v8a-release.apk`: for the Xiaomi Pad 6 and any phone from about 2017 on
- `app-armeabi-v7a-release.apk`: only for old 32-bit phones

## Installing on the Xiaomi Pad 6 (or any Android device)
1. Copy the APK to the tablet (Google Drive, USB, Telegram, …) and tap it.
2. Allow **Install unknown apps** for the app you opened it from when Android asks.
3. On HyperOS/MIUI you may see a security scan; choose **Install anyway**.

Updates install over the old app and keep your library, because every build is signed with
the same key (`app/sideload.keystore`). That key isn't secret: its password is `android`. It
exists only so that sideloaded builds match.

There's no 7-day limit like a free Apple ID: once installed, the app stays.

### 120/144 Hz on Xiaomi
MEMC Play asks Android for the right refresh rate by itself. If MEMC shows "→ 120 fps" but the
picture looks capped at 60, set **Settings → Display → Refresh rate** to *Custom → 144 Hz*.
HyperOS can hold some apps at 60 Hz when that's set to "Default".

## Building on a computer
Install Android Studio with **NDK 30.0.16248370** and CMake 3.22.1 (SDK Manager → SDK Tools), and
open this folder, or run the command below. The first build downloads ncnn (~40 MB) into
`app/ncnn/`.
```bash
./gradlew assembleRelease     # APKs in app/build/outputs/apk/release/
./gradlew testDebugUnitTest   # frame-timing tests
```

## Play Store (later)
1. Pay the one-time USD 25 fee for a Google Play developer account.
2. Create an **upload key** on your computer (keep the file and passwords safe):
   `keytool -genkeypair -keystore memc-upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 36500`
3. Add these repository secrets (*Settings → Secrets and variables → Actions*):
   `MEMC_KEYSTORE_BASE64` (output of `base64 -w0 memc-upload.jks`), `MEMC_KEYSTORE_PASSWORD`,
   `MEMC_KEY_ALIAS` (`upload`), `MEMC_KEY_PASSWORD`. The workflow then signs with that key.
4. The Play Store needs an `.aab`: add `bundleRelease` to the workflow's Gradle command.

A Play Store build has a different signature from the sideload builds, so uninstall the
sideloaded app once before installing from the Play Store.

## Project layout
```
app/src/main/java/com/memcplay/app/
  MainActivity.kt            library screen, imports, "Open with"/"Share"
  data/                      MediaItem + SeriesParser, LibraryStore (JSON), Thumbnails
  ui/                        theme, library screen, add-stream dialog
  player/                    PlayerActivity (PiP, refresh rate, heat), PlayerController (libVLC),
                             PlayerScreen (controls, gestures, panels)
  memc/                      MemcRenderer (GL engine), MemcShaders (GLSL), FrameClock (timing),
                             DeviceProfile, MemcSettings
tools/                       PC test harness and ES shader check
.github/workflows/           cloud build that creates the APK
```

## Customising
- **Colours:** `ui/Theme.kt` (same values as the iPhone app)
- **Version:** `versionCode` / `versionName` in `app/build.gradle.kts`
- **App ID:** `applicationId` in `app/build.gradle.kts`

## Licences
libVLC is LGPL 2.1. ncnn is BSD 3-Clause. RIFE (Huang et al.) and the rife-ncnn-vulkan model
files are MIT (`app/src/main/assets/rife-v4.6/LICENSE-rife-ncnn-vulkan.txt`).

## Not in this version yet
PC / network drive (SMB) browsing, night-mode audio, subtitle size, the update notice, and
Android TV remote control.
