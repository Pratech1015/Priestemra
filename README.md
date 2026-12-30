<div align="center">

<!-- App Icon Placeholder: replace docs/assets/app-icon.png with your icon (512x512 PNG recommended) -->
<img src="docs/assets/app-icon.png" alt="Priestemra App Icon" width="120" height="120" />

<h1>Priestemra</h1>

<p>Fast, offline computational camera for Android.</p>

<p>
  <a href="https://github.com/Pratech1015/Priestemra/releases/latest">
    <img src="https://img.shields.io/github/v/release/Pratech1015/Priestemra?style=flat-square&color=FFD500&labelColor=1C1C1E&label=Release" alt="Latest Release" />
  </a>
  <a href="https://github.com/Pratech1015/Priestemra/actions/workflows/android-release.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/Pratech1015/Priestemra/android-release.yml?style=flat-square&color=2E7D32&labelColor=1C1C1E&label=Build" alt="Build Status" />
  </a>
  <img src="https://img.shields.io/badge/Android-12%2B%20(API%2031)-3DDC84?style=flat-square&labelColor=1C1C1E" alt="Android 12+" />
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?style=flat-square&labelColor=1C1C1E" alt="Kotlin & Compose" />
</p>

<p>
  <a href="https://github.com/Pratech1015/Priestemra/releases/latest">Download APK</a>
  ·
  <a href="#features">Features</a>
  ·
  <a href="#architecture">Architecture</a>
  ·
  <a href="#building">Building</a>
</p>

</div>

---

## Overview

Priestemra is a native Android camera app built with Kotlin, Jetpack Compose, and CameraX. It saves your shot to the gallery right away, then runs burst fusion, tone processing, and optional neural detail reconstruction on a background thread, replacing the same MediaStore entry in place when finished.

All capture, analysis, and image processing run locally on the device. The only network request is the optional GitHub Release update checker.

## Features

### Capture & Processing
- **Instant async shutter**: Captures and writes to `DCIM/Priestemra` immediately on a fast executor while heavy processing runs sequentially in the background.
- **Full-resolution burst fusion (`BurstFusion`)**: Captures sequential full-res stills when flash is off, aligns them using coarse thumbnail search plus center-patch refinement, rejects moving pixels to avoid ghosting, and processes in 128-row bands to stay within tight memory budgets.
- **Offline scene pre-analysis**: Samples image statistics on a 96x96 grid to detect low-light scenes and applies gated shadow lift with edge-aware chroma-noise reduction.
- **Real-ESRGAN x4 v3 (on-device)**: Uses bundled `realesr_general_x4v3.tflite` via TensorFlow Lite (XNNPACK) for zoomed crops and compact sensors within per-device time and memory limits. Images processed by the neural model are tagged in EXIF metadata and labeled in the gallery viewer.
- **Device capability tiers**: Probes RAM, CPU cores, Camera2 capabilities, and a short compute benchmark on first launch, assigning `Essential`, `Plus`, or `Ultra` plans. Thermal status automatically steps down burst counts and AI work when the phone warms up.
- **Non-destructive originals & compare**: Stores a bounded set of unenhanced copies (toggleable in Settings) so you can press and hold **Compare** in the gallery viewer to flip between original and processed results.

### Camera Controls
- **Live GPU color Looks**: Opens on demand from the top bar wand button and renders directly on the `PreviewView` with Android 12+ `RenderEffect`. Includes `True`, `Glow`, `Punch`, `Slate`, `Cine`, `Film`, `Mono`, and `From Photo` (builds a custom Look from any image in your gallery).
- **Multi-lens rear camera selector**: Detects 2, 3, 4, or more rear lenses across both standalone Camera2 IDs and logical multi-camera `physicalCameraIds`. Available as a scrollable strip on the viewfinder and in Settings.
- **Dynamic aspect ratios**: Inline selector for `3:4`, `9:16`, `1:1`, and `FULL`, synced across viewfinder framing, CameraX `AspectRatioStrategy`, and saved output crop.
- **Capability-gated Pro mode**: Reads active Camera2 characteristics before exposing `ISO`, `SPEED`, `EV`, and `FOCUS`. Bypasses burst fusion, AI reconstruction, and Look grading to preserve the unedited output.
- **One UI gestures & tools**: Tap-to-focus with vertical exposure slider, pinch-to-zoom with live readout badge, double-tap `1x`/`2x` zoom toggle, swipe vertically to flip camera, movable floating shutter button, hardware volume key shutter, warm front-camera display flash, grid lines, horizon level, and haptic feedback.
- **Persistent settings**: All toggles, lens selection, aspect ratio, timer, flash mode, and active Look persist via `SharedPreferences`.
- **Direct GitHub updates**: Checks `Pratech1015/Priestemra` latest releases on launch (can be turned off or run manually in Settings), downloads the signed APK with progress, and launches the system installer.

## Architecture

```text
app/src/main/kotlin/com/priestemra/
  camera/          CameraX session, Camera2 interop, async queue, MediaStore I/O, settings
  intelligence/    Hardware capability probe & dynamic per-shot capture planner
  lightstack/      Live YUV scene luminance analysis & frame scoring
  processing/      BurstFusion, offline pre-analysis, Real-ESRGAN runner, Looks 2.0
  update/          GitHub Releases update checker & FileProvider APK installer
  ui/              Jetpack Compose screens, One UI components, theme
```

### Processing Pipeline (non-Pro modes)

1. Fast capture writes the initial upright, aspect-cropped JPEG to `MediaStore` and updates the gallery thumbnail.
2. When flash is off, a sequential full-res burst is captured and passed to `BurstFusion.fuse` and `BurstFusion.finish`.
3. `OfflinePreprocessingIntelligence` evaluates scene statistics and runs a conservative low-light pass when needed.
4. `RealAiSuperResolutionEngine` runs tiled Real-ESRGAN only when the input fits the device's crop and time budget, blending with classical upscaling.
5. Selected Look, vignette, and optional watermark are applied.
6. The final JPEG overwrites the original `MediaStore` entry in place and refreshes the UI via a cache-busting version counter.

## Tech Stack

| Layer | Choice |
| --- | --- |
| Language & UI | Kotlin 2.3, Jetpack Compose, Material 3 |
| Camera | CameraX 1.4.1, Camera2 interop |
| On-device AI | TensorFlow Lite 2.16.1 (`realesr_general_x4v3.tflite`, FP16, XNNPACK) |
| Image loading | Coil 2.7 |
| Min / Target SDK | Android 12 (API 31) / Android 16 (API 36) |
| CI / Releases | GitHub Actions (unit tests, signed APK build, GitHub Release publishing) |

## Installation

1. Download the latest signed APK from [Releases](https://github.com/Pratech1015/Priestemra/releases/latest).
2. Install it on an Android 12+ device (allow installation from your browser or file manager if prompted).
3. Grant camera and microphone permissions on first launch.

Future updates can be installed from **Settings > About & Updates > Check for updates**.

## Building

### Prerequisites
- JDK 17
- Android SDK with API 36 and Build Tools 36.0.0

### Debug build & unit tests

```bash
git clone https://github.com/Pratech1015/Priestemra.git
cd Priestemra
./gradlew testDebugUnitTest assembleDebug
```

### Signed release build

Release builds require a `keystore.properties` file in the repository root (ignored by Git):

```properties
storeFile=path/to/your-release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

Then run:

```bash
./gradlew assembleRelease
```

The signed APK is written to `app/build/outputs/apk/release/app-release.apk`.

### Automated releases (GitHub Actions)

Pushing any `v*` tag (or triggering the workflow manually from the Actions tab) runs unit tests, builds a signed release APK, uploads it as an artifact, and publishes a public GitHub Release. Configure these four repository secrets under **Settings > Secrets and variables > Actions**:

- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

## Roadmap

See [CAMERA_UPGRADE_PLAN.md](CAMERA_UPGRADE_PLAN.md) for the active checklist covering alignment improvements, EXIF preservation, RAW/HEIF/HDR support, and video features.

## Known Limitations

- `BurstFusion` aligns frames using global translation only (no rotation or homography yet).
- Full EXIF metadata from the initial capture is not yet copied through in-place replacement.
- `Auto HDR`, `HEIF`, and `RAW (DNG)` toggles are currently disabled in Settings until wired to the active capture session.

## License

No license file has been published yet. All rights reserved by the repository owner until a license is added.
