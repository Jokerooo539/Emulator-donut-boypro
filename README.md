# Donut Boy Pro — GBA emulator (0.8.2 performance update)

Donut Boy Pro is an Android **Game Boy Advance-only** emulator frontend using the bundled mGBA core through JNI and a Kotlin/Jetpack Compose interface. Game Boy and Game Boy Color support are intentionally disabled.

## Current architecture

- Native mGBA GBA core compiled with Android NDK/CMake.
- JNI bridge for frame execution, input, battery saves, save states, rewind, cheats, sensors and rumble.
- Kotlin emulation thread with audio output, frame pacing and fast-forward.
- 240 × 160 video output presented through a double-buffered Android bitmap.
- Compose controls, layouts, skins and screen effects.
- Cached Compose image wrappers for the two video buffers to avoid recreating an image wrapper on every draw.
- ABI targets: `arm64-v8a` and `armeabi-v7a`.
- Android minimum: API 21. Target/compile: API 36.

## Build locally

Install Android Studio, JDK 17, Android SDK Platform 36, NDK `27.0.12077973`, and CMake `3.22.1`.

From the project root:

```bash
./gradlew :app:assembleRelease
```

On Windows PowerShell:

```powershell
.\gradlew.bat :app:assembleRelease
```

The release variant uses the Android debug key when no upload-key environment variables are supplied. This is suitable only for installing/testing the generated APK; it is **not** a Play Store signing key.

## GitHub Actions

The workflow in `.github/workflows/build-apk.yml` extracts `project.zip`, overlays `update.zip`, and builds an APK.

- Pushes that change either ZIP or the workflow to the repository to build a test APK.
- Manually run the workflow and set `release_for_play_store` to `true` to build a signed Play Store AAB.
- For the Play Store option, add these GitHub Actions repository secrets:
  - `ANDROID_KEYSTORE_BASE64` — base64-encoded upload keystore (`.jks` or `.keystore`)
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`
  - `ANDROID_KEY_PASSWORD`

Keep a secure backup of the upload keystore and passwords. Never commit them to the repository.

## Performance status and testing

This update removes repeated `Bitmap.asImageBitmap()` wrapper creation from the per-frame Compose draw callback. The native GBA core is already compiled with release optimizations, and intermediate fast-forward frames skip video conversion.

**No FPS improvement is claimed yet.** A successful Android build, on-device gameplay test, frame-time measurement, audio-latency test, and long-session stability test are still required. Compare with the same ROM, scene, device, and settings before judging performance against another emulator.

## Licensing and ROMs

The bundled mGBA source is MPL-2.0. Keep its license and required notices with distributed source/binaries, and review all third-party notices before release. No commercial game ROMs or proprietary BIOS files are included. Use only ROM/BIOS files you are legally entitled to use.

## Play Store readiness checklist

- Build and test the signed AAB on real devices.
- Confirm app signing / Play App Signing setup and preserve the upload key.
- Verify controller, audio, save-state, rewind, cheat, suspend/resume and storage behavior.
- Complete store listing, privacy policy, data-safety declarations, content rating and target API review.
- Do not advertise device compatibility or performance until tested.
