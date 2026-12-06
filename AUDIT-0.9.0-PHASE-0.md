# Donut Boy Pro 0.9.0 — Phase 0 Source Audit

**Date:** 2026-12-06  
**Repository:** https://github.com/Jokerooo539/Emulator-donut-boypro  
**Uploaded archive:** `project.zip`  
**Scope:** Read-only source and workflow audit. No emulator source code changed in this audit.

## 1. Archive verification

- The uploaded `project.zip` passed ZIP integrity testing.
- It contains 2,337 entries and approximately 12.4 MB of compressed data.
- Its Git blob SHA-1 matches the repository's `project.zip` exactly: `769af833d3961e4f026eb97ff8a958eac33bee70`.
- The archive includes the Android project, Kotlin/Compose application, JNI bridge, CMake project and bundled mGBA source.
- The project has a single JNI bridge source at `app/src/main/cpp/donutboypro_jni.cpp`.

## 2. Actual CI source precedence

The workflow `.github/workflows/main.yml` assembles the build in this order:

1. Extract `project.zip`.
2. Overlay `update.zip`.
3. Copy repository-root `app/**` over the extracted `app/**` directory.

This means repository-root app files have the final word whenever the same path exists in all three locations.

The ZIPs and root overlays are not interchangeable copies:

- The uploaded `project.zip` has an older app Gradle configuration: compile/target SDK 35, versionCode 8, versionName `0.8.0-layout-preview`, and includes x86_64.
- The current root `app/build.gradle.kts` overlay specifies compile/target SDK 36, versionCode 10, versionName `0.8.2-performance`, and ARM64/ARMv7.
- The archive's Gradle wrapper points to Gradle 9.6.0; the current repository wrapper points to Gradle 8.11.1.
- `update.zip` contains seven entries, including copies of app Gradle, EmulatorSession and GameUi. The later root `app/**` copy overwrites those three app files in the current workflow.

**Conclusion:** The current CI build is a composite project, not a direct build of the uploaded archive. The repository-root app overlay is authoritative for the three duplicated app files it contains. The full native project and other files still come from the ZIP layers.

Do not delete or flatten these layers until a replacement source tree builds successfully from a clean checkout and is shown to preserve all current behavior.

## 3. GBA-only and native-core findings

- The app JNI bridge rejects files whose detected platform is not `mPLATFORM_GBA`.
- CMake sets `M_CORE_GBA=ON` and `M_CORE_GB=OFF`.
- The bundled upstream mGBA tree contains shared/upstream GB source files, but the Android target is configured to build the GBA core only.
- The JNI bridge exposes frame execution, video pixels, stereo audio, input, battery saves, save states, rewind, cheats, rumble, sensors, solar input and reset.
- The current architecture uses the existing mGBA core through JNI. Retain it.

## 4. First performance bottlenecks to measure

### P0 — Audio writes block the emulation loop

In the current root-overlay `EmulatorSession.kt`, `AudioTrack.write()` is called synchronously from the emulation thread after each emulated frame. Blocking audio writes can delay frame execution and make frame pacing dependent on audio scheduling.

**Candidate fix:** a dedicated audio-consumer thread fed by a bounded, preallocated PCM queue/ring buffer. Define explicit overflow/underrun behavior, pause/resume handling, fast-forward behavior and safe shutdown before implementing it. Never let the queue grow without a limit.

### P0 — Frame pacing measurement is incomplete

The current FPS counter counts frames over approximately one-second windows. It does not report frame-time percentiles, missed deadlines, emulation execution time or audio underruns.

**Candidate instrumentation:** record frame execution and total frame intervals; report average, p50, p95, p99 and missed-deadline counts over a fixed measurement window. Keep measurement overhead bounded and disabled or lightweight in normal release builds.

### P1 — CPU video conversion and copies

The JNI frame path converts 240×160 mGBA pixels into ARGB values, copies them into the Java array, and Kotlin copies the array into a Bitmap using `setPixels()`. This is a measurable optimization target, but it should not be replaced until a device trace shows it is a meaningful part of frame time.

### P1 — Optional work inside the frame loop

Rewind snapshots, GIF frame capture, rumble checks and timed auto-save work can affect frame-time consistency. Benchmark normal play separately from rewind, GIF recording and fast-forward before changing these features.

## 5. CI baseline

The latest observed Actions run before this audit, run ID `47562473252`, completed successfully and uploaded a `DonutBoyPro-build` artifact. It built the composite source described above. This confirms CI compilation/package success, not real-device frame pacing, audio latency or gameplay correctness.

The preceding run `47560317214` failed at Kotlin compilation because the then-effective `EmulatorSession.kt` referenced unresolved `ffSound` at lines 318–319. The current root overlay defines `AppSettings.ffSound` as a hard-coded extension returning `true`, and the later CI run succeeded.

## 6. Safe next steps

1. Preserve a known-good tag/commit before source changes.
2. Capture a real-device baseline on the user's device with the same ROM and settings: normal play, rewind off/on, fast-forward off/on, audio enabled, and GIF recording off/on.
3. Add bounded frame-time and audio-underrun instrumentation.
4. Implement and test the dedicated audio queue as the first isolated performance change.
5. Build both configured ABIs in CI and run gameplay/save/load/rewind/audio smoke tests before moving to rendering work.

## 7. Not implemented in this audit

No audio pipeline, renderer, frame pacing algorithm, cloud sync, achievements, multiplayer, metadata, shaders, BIOS UI, archive support or controller-profile code was changed. This document records findings and the safe implementation order only.
