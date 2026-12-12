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

### AI engine (RIFE 4.25 lite)
The MEMC panel (and Settings) has an **Engine** choice: **Fast** (the motion matching above) or
**AI (RIFE 4.25 lite)**, the same model as the iPhone app:

- **RIFE v4.25 lite** (Practical-RIFE by hzwer, MIT) runs through [ncnn](https://github.com/Tencent/ncnn)
  on the GPU with Vulkan, on its own thread (`app/src/main/cpp/rife_jni.cpp`). The network is
  the iPhone app's (`tools/rife/rife_net.py`, incl. the lighter "IFNetFast" warps), converted with
  `tools/rife/convert_rife_ncnn.py`; every layer is a standard ncnn layer.
- **Three sizes:** 512×256 (fast), 768×384 (sharp) and 896×512 (HD, the iPhone app's setting).
  Settings → RIFE size: Auto (largest the speed test says keeps up; steps down if behind) or a
  fixed size. Frames are **stretched** to the model's size; letterboxing them (black bars)
  tested much worse on fast pans (27.6 vs 37.7 dB).
- **GridSample on the GPU:** the model's 16 warps use `GridSample`, which ncnn only runs on the
  CPU, so each warp went GPU → CPU → GPU (177 ms per pair on a Snapdragon 870 in 1.4).
  `cpp/gridsample_vk.cpp` + `gridsample.comp` replace it with a GPU version (same output as
  PyTorch: 39.59 dB on the test pair, motion within 0.17 px).
- RIFE only works out the **motion and blend mask**; they're applied to the **full-size frames**
  on the GPU (`RIFE_INTERP`), so the picture stays sharp (two steps, like the iPhone's 1080p HD).
- **One RIFE run per pair of real frames** covers every in-between frame (60–144 fps): the
  motion is scaled for each moment and the mask reweighted toward the nearer frame.
- **Never stutters:** the picture runs 160 ms behind the decoder (up to 400 ms on slow GPUs),
  with sound and subtitles delayed to match; any frame RIFE hasn't finished comes from the fast
  engine. The status line shows the share and RIFE's time, e.g. "AI 85% · 30 ms".
- **Keep-up rules (as on iPhone):** warm-up runs when a model loads; the start size comes from
  the **speed test** (largest size whose time fits 85% of the gap between the video's frames);
  the first 3 s don't count; if more than 1 in 3 new frames come from the fast engine, it moves to
  the faster size. In Picture-in-Picture or the background RIFE rests (real frames only) and
  nothing counts; coming back gives it a fresh start (warm-up, 3 s grace). If RIFE can't load,
  it retries every 2 s, up to 3 times, before using Fast (and tries again after PiP/background).
- **Quality** (PSNR on test clips, motion applied to full frames; higher is better):

  | | v4.6 (app 1.2) | 4.25 lite 512×256 | 4.25 lite 768×384 |
  |---|---|---|---|
  | Movie trailer | 40.1 | 39.8 | **40.7** |
  | Object over background | 26.4 | 26.5 | **26.8** |
  | Fast pan | 38.1 | 37.7 | **40.0** |
  | Time on a PC CPU | ~200 ms | **~88 ms** | ~210 ms |

### Settings
Gear icon in the library: default MEMC engine, **Test RIFE speed on this device** (each size
timed on the GPU; green ≤ 28 ms keeps up with film and 30 fps videos, orange ≤ 35 ms with film,
red = partly Fast engine), and About (version, credits).

### Checking MEMC without a phone
- `python3 tools/memc_test.py clip60.mp4` runs the same shaders on a PC (OpenGL). It drops every
  other frame of a 60 fps clip, rebuilds the missing frames, and compares them with the real
  ones (PSNR). In testing, MEMC scored 38–39 dB on a fast pan against 19 dB for plain blending,
  and 38 dB against 34 dB on a movie trailer.
- `python3 tools/check_shaders_es.py` compiles every shader with a real OpenGL ES 3.0 compiler.
- `./gradlew testDebugUnitTest` tests the frame timing (even pacing, no early frames,
  pause/seek).
- `tools/rife/convert_rife_ncnn.py` makes the RIFE models; `tools/rife/rife425_test.cpp` runs one with
  ncnn on the CPU or on desktop Vulkan (Mesa lavapipe), so the GPU path can be checked without a phone.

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
libVLC is LGPL 2.1. ncnn is BSD 3-Clause. RIFE v4.25 lite (Practical-RIFE, hzwer) is MIT
(`app/src/main/assets/rife/LICENSE-RIFE.txt`).

## Not in this version yet
PC / network drive (SMB) browsing, night-mode audio, subtitle size, the update notice, and
Android TV remote control.
