# Priestemra Camera Upgrade Plan

This document is the implementation checklist for making Priestemra a genuinely capable computational camera. Features must be implemented against real device capabilities, not simulated in the UI.

## Capture and image quality

- [x] Cap the Lightstack burst planner at the ring-buffer capacity.
- [x] Add offline, low-cost scene-statistics assessment before the existing reconstruction stage.
- [x] Apply conservative shadow recovery and edge-aware chroma-noise reduction to detected low-light scenes.
- [x] Apply conservative scene-aware exposure and tone adjustments behind a user setting, with an original-image fallback.
- [x] Add motion-aware frame selection and alignment before multi-frame fusion.
- [x] Reject misaligned or blurred frames instead of ghosting moving subjects.
- [ ] Add highlight-preserving HDR fusion and exposure-bracket capability checks.
- [x] Improve low-light denoising with temporal burst fusion and stronger texture/skin-aware processing.
- [ ] Add face/subject-aware portrait segmentation using a bundled, licensed on-device model.
- [ ] Add real optical-flow or gyro-assisted stabilization where device APIs support it.
- [x] Preserve EXIF orientation, timestamps, focal length, exposure, and location consent through processing.
- [x] Add before/after comparison and non-destructive original retention.

## Camera controls

- [ ] Query actual per-camera capabilities before showing RAW, frame-rate, manual focus, shutter, ISO, and white-balance controls.
- [x] Add a clear unsupported-control state rather than silently pretending a setting applied.
- [ ] Add exposure bracketing, focus peaking, zebra clipping warnings, and a live histogram.
- [ ] Add lens switching with verified physical/logical camera routing and seamless zoom transitions.
- [ ] Add configurable shutter timer, burst, and volume-key actions.
- [ ] Add RAW DNG capture only when the active camera and capture session genuinely support it.

## Video

- [ ] Add capability-driven 4K/1080p and frame-rate selection.
- [ ] Add bitrate, stabilization, audio source, and microphone-level controls.
- [ ] Add real slow-motion capture only when high-speed camera modes are available.
- [ ] Add time-lapse/hyperlapse with frame pacing and stabilization.
- [ ] Add recording interruption, storage, thermal, and low-battery safeguards.

## Gallery and workflow

- [ ] Add a full media browser with albums, date grouping, and search.
- [ ] Add non-destructive edit history, crop/rotate, and filter strength controls.
- [ ] Add export size/format/quality controls and share actions.
- [ ] Add processing queue visibility, cancellation, retry, and recovery after process death.
- [ ] Add storage estimation and automatic cleanup controls that never delete user originals silently.

## Performance, reliability, and privacy

- [ ] Add memory-budgeted processing and bitmap lifecycle tests.
- [ ] Add thermal-aware capture and processing degradation.
- [ ] Add device compatibility tests across camera HAL variants and Android versions.
- [ ] Add end-to-end tests for capture, MediaStore writes, EXIF, and background enhancement.
- [ ] Keep all scene analysis and enhancement on-device; no image upload or cloud inference.
- [ ] Bundle only licensed model weights and document their provenance, input/output shape, and memory cost.
- [x] Require production signing credentials for release builds; never publish a debug-signed release.
- [ ] Add crash-safe processing and structured diagnostics with private image data excluded from logs.

## Non-negotiable compatibility rules

1. Existing Real-ESRGAN activation and reconstruction behaviour must remain unchanged unless a separately reviewed change explicitly requests otherwise.
2. Never label heuristic/statistical processing as neural AI.
3. Never expose a control unless the device supports it and the operation is actually wired.
4. Every image-processing change needs visual regression samples and performance measurements on real devices.
5. Prefer graceful fallback over capture failure.
