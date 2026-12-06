# Donut Boy Pro 1.0 — Development Master Plan

**Repository:** https://github.com/Jokerooo539/Emulator-donut-boypro  
**Current documented version:** 0.8.2 performance update  
**Target:** 1.0.0  
**Platform:** Android, GBA only  
**Core preservation rule:** Keep the existing mGBA GBA core and JNI integration. Do not replace the emulator core or add GB/GBC support.

## 1. Mission and non-negotiable constraints

Turn Donut Boy Pro into a polished, feature-rich GBA emulator while preserving existing gameplay and save compatibility.

Non-negotiable requirements:

1. Preserve the bundled mGBA source, its license/notices, JNI bridge, native configuration and GBA-only behavior.
2. Preserve current features: battery saves, save states, auto/quick save and load, rewind, cheats, fast-forward, screenshots, GIF recording, sensors/rumble where supported, skins, movable/resizable touch controls and existing settings.
3. Do not delete or replace working functionality to make room for new features.
4. Do not claim 60 FPS, low latency, multiplayer compatibility or device support until measured on real devices.
5. Do not bundle commercial ROMs or proprietary BIOS files.
6. Keep Android minimum SDK 21 unless a documented dependency makes that impossible; if so, stop and review the compatibility impact before changing it.
7. Build and test ARM64 and ARMv7 where supported by the existing native project.

## 2. Repository audit and source-of-truth cleanup

The repository currently documents a ZIP-based project workflow: project.zip is extracted, update.zip is overlaid, and root-level app sources are copied over the extracted project. The visible root tree contains only a small number of Kotlin files and does not expose the complete native source tree. Therefore, the first task is to inspect project.zip and update.zip, compare their contents with root overlays, and identify the actual authoritative Android project before changing implementation files.

Deliverables:
- A source-tree inventory covering Gradle, Kotlin, JNI, C/C++, CMake, assets, licenses and tests.
- A duplicate-file report with the chosen canonical copy for each duplicate.
- A documented build path that always builds the same canonical source.
- A baseline APK and test report from the unmodified current project.
- A backup/tag of the known-good starting commit.

Preferred outcome: migrate to one canonical source tree at repository root and retire ZIP overlays only after parity is verified. If this migration is too risky for the first release cycle, keep the existing ZIP workflow temporarily but make overlay precedence explicit and test it. Never delete project.zip/update.zip or change workflow extraction semantics until the replacement has passed a clean CI build.

## 3. Target architecture

Keep the native mGBA core and JNI boundary. Add modular Android-side services around it:

- **Emulation:** existing EmulatorSession and NativeGbaBridge remain the owners of core lifecycle and frame execution.
- **Rendering:** introduce a renderer interface with the current bitmap renderer as the guaranteed fallback and an optional OpenGL ES renderer.
- **Audio:** keep emulation audio generation tied to the core, but decouple audio playback consumption using a bounded producer/consumer buffer.
- **Storage:** centralize ROM, battery-save, state, BIOS, artwork and metadata access behind repository interfaces and Android Storage Access Framework URIs.
- **Cloud:** add a Drive repository that synchronizes snapshots asynchronously and never blocks emulation.
- **Achievements:** integrate the rcheevos runtime at a documented core/frame boundary; keep network metadata requests outside the emulation loop.
- **Multiplayer:** add a link-session abstraction around mGBA's available link interface; transport must not be mixed into the UI or core implementation.
- **Library:** add a local metadata database and artwork cache, with online lookup as an optional enrichment step.
- **Input:** introduce controller profiles without changing the existing touch-control layout format unless a versioned migration is supplied.

All background tasks must be cancellable, lifecycle-aware and isolated from the main thread. No cloud, metadata, archive or achievement network operation may execute on the emulation thread.

## 4. Phase 0 — Baseline, audit and compatibility gate

Tasks:
1. Inspect project.zip and update.zip, including their internal directory structure.
2. Identify the exact mGBA revision and native build flags.
3. Verify NativeGbaBridge methods and all JNI declarations/implementations match.
4. Document current save-state and battery-save file formats and paths.
5. Record current Gradle, Kotlin, AGP, NDK, CMake, compile SDK, target SDK, min SDK and ABI configuration.
6. Build debug and release APKs from a clean checkout.
7. Run existing gameplay, save/load, rewind, cheats, fast-forward, audio, GIF and controller smoke tests.
8. Save baseline performance traces and APK artifacts.

Exit criteria:
- Clean checkout builds reproducibly in CI.
- A known ROM reaches gameplay on a physical device.
- Existing save and battery data survives app upgrade and reinstall scenarios where expected.
- No unexplained duplicate source precedence remains.

## 5. Phase 1 — Native rendering, audio latency and frame pacing

### 5.1 Profiling first

Measure:
- Core frame execution time.
- Native pixel conversion time.
- Buffer handoff and bitmap upload time.
- Compose draw time.
- Audio buffer fill and AudioTrack write duration.
- Audio underruns/overruns.
- Input-to-visible-frame latency.
- Garbage collection and allocation rate.
- Frame-time distribution, not only average FPS.

Use a repeatable test ROM and scene, identical settings, fixed device brightness and documented device temperature/power conditions.

### 5.2 Rendering improvements

- Keep the existing double-buffered bitmap path until an alternative is proven faster and visually correct.
- Reuse frame buffers and avoid per-frame allocations.
- Ensure producer/consumer ownership is explicit; never draw from a buffer while native code is writing to it.
- Avoid unnecessary pixel copies and format conversions.
- Keep UI invalidation limited to the video surface and lightweight status values.
- Add a renderer interface so bitmap and GPU implementations can coexist.
- Retain a reliable bitmap fallback for older devices and API 21 compatibility.

### 5.3 Audio improvements

- Inspect current AudioTrack mode, buffer sizing, write mode and error handling.
- Use a bounded single-producer/single-consumer PCM ring buffer where profiling confirms that blocking writes stall emulation.
- Keep audio queue latency bounded; define underrun and overflow behavior.
- Tune buffer sizes using Android-reported device capabilities and measured stability.
- Handle pause, resume, focus loss, route changes, fast-forward and close without stale audio.
- Ensure close() cannot destroy the native handle while the emulation/audio workers still access it.
- Preserve the current audio behavior as a fallback until the new path passes tests.

### 5.4 Frame pacing

- Keep a monotonic clock source such as System.nanoTime().
- Define the target GBA cadence as approximately 16.667 ms per frame.
- Measure frame-time percentiles, missed deadlines, jitter and sustained throughput.
- Improve deadline recovery so a late frame does not cause an unbounded catch-up spiral.
- Keep fast-forward scheduling separate from normal 1x pacing.
- Do not use UI FPS as a substitute for core emulation FPS.
- Add a developer diagnostics overlay that can be disabled in production.

Acceptance criteria:
- Target 60 FPS at 1x on supported test devices, measured over at least 10 minutes.
- Report median, 95th and 99th percentile frame time and missed-frame percentage.
- No recurring audio underruns in a 30-minute test.
- No regression in input responsiveness, pause/resume, rewind, fast-forward or battery saves.
- Thermal behavior is documented; do not promise 60 FPS on devices that throttle below target.

## 6. Phase 2 — Library, artwork, metadata and 7z

### 6.1 Game library

Create a local game catalog with:
- Stable internal game ID.
- Original document URI and persisted URI permission where available.
- Display title and original filename.
- ROM size and SHA-256/recognized platform hash.
- Artwork path/cache key.
- Metadata source and last refresh time.
- Last played time and playtime if reliable.
- Per-game settings/profile references.

Use content URIs and SAF rather than assuming every ROM has a permanent filesystem path. Copy/extract only when required by the native core and document ownership/cleanup rules.

### 6.2 Artwork and metadata

- Identify games by content hash, not filename alone.
- Add an optional metadata provider abstraction; do not hardcode one provider into the UI.
- Cache cover art and metadata locally for offline browsing.
- Allow manual title/artwork correction.
- Show a neutral placeholder when metadata cannot be found.
- Avoid scraping sites or downloading unlicensed artwork without checking provider terms.
- Add rate limiting, caching and retry/backoff for remote lookup.
- Keep metadata lookup asynchronous and never delay launching an already-imported ROM.

Acceptance criteria:
- Existing ROMs remain launchable if metadata services are offline.
- Duplicate files can be detected by hash.
- Manual artwork/title overrides survive refreshes.
- Library browsing works offline after first import.

### 6.3 7z archives

- Verify whether the bundled mGBA revision already supports 7z archive loading and whether that code is enabled in the Android build.
- Prefer reusing the existing supported archive path if it is safe and compatible.
- Otherwise add a maintained 7z extraction dependency with license review and ABI/API compatibility checks.
- Enumerate archive contents and allow the user to select a GBA ROM.
- Extract only the selected entry into app-managed cache; do not unpack the entire archive.
- Enforce configurable size limits, path traversal protection, free-space checks and decompression-bomb safeguards.
- Reject unsupported, corrupted and password-protected archives with clear errors.
- Preserve the original archive and never modify it.

Acceptance criteria:
- Test valid, empty, malformed, encrypted, oversized and multi-ROM archives.
- No path traversal or writes outside the app's designated cache.
- Selected ROM launches and can be reopened after app restart.

## 7. Phase 3 — Advanced graphics and shader engine

Introduce a renderer abstraction:
- Bitmap renderer remains the default fallback.
- Optional OpenGL ES 3.0 renderer uses a texture upload path and GLSL fragment shaders.
- Confirm device support at runtime; never assume GLES 3.0 is available on every minSdk-21 device.
- Keep shader work on the render thread and avoid blocking the emulation thread.
- Define explicit texture ownership and frame synchronization.

Initial presets:
1. Original / nearest-neighbour.
2. Sharp Pixel.
3. Bilinear.
4. LCD Grid.
5. Scanlines.
6. GBA Colour.
7. CRT-style effect.
8. Retro Glow.

Settings:
- Enable/disable shader.
- Preset selection.
- Integer scaling and aspect ratio.
- Brightness, contrast and saturation where supported.
- Per-game shader selection.
- Reset to defaults.

Acceptance criteria:
- No black-screen regression when switching renderer or shader.
- Fallback works on devices without the required GL capability.
- No shader compilation on every frame.
- No noticeable audio/emulation slowdown from shader rendering.
- Visual comparison tests for crop, aspect ratio, colour and pixel sharpness.

## 8. Phase 4 — Google Drive cloud saves

Use the current Google Drive REST API; do not use the retired Google Drive Android API.

### Data model

Back up:
- Battery saves.
- Save states and metadata.
- Optional user settings and controller profiles.
- A manifest containing game hash, app version, backup timestamp, file size and checksum.

Do not upload ROM files by default.

### UX

- Connect/disconnect Google account.
- Enable/disable automatic backup.
- Manual backup and restore.
- Last successful sync time.
- Per-game sync status.
- Conflict resolution screen.
- Restore from a previous backup.
- Clear cloud data with confirmation.

### Sync behavior

- Run through WorkManager or an equivalent lifecycle-aware background mechanism.
- Use resumable uploads for large state files where appropriate.
- Verify checksums after download.
- Keep local files intact until cloud upload is confirmed.
- Detect conflicts using timestamps plus content hashes; timestamps alone are not authoritative.
- Preserve a recoverable local/cloud copy before replacing a save.
- Use least-privilege OAuth scopes and secure token storage.
- Never commit OAuth secrets, refresh tokens or keystore material.

Acceptance criteria:
- Backup and restore work across two Android devices using the same account.
- Offline mode queues work without blocking gameplay.
- Conflict resolution never silently destroys the only copy of a save.
- Sign-out and account switching do not leak one account's files into another.

## 9. Phase 5 — RetroAchievements

Use the rcheevos integration/runtime where compatible with the bundled mGBA revision. Use the RetroAchievements web API for supported metadata/account operations, not as a substitute for the runtime achievement logic.

Tasks:
1. Confirm GBA support and integration requirements for the selected rcheevos revision.
2. Add account authentication and secure credential/token handling according to current RA guidance.
3. Implement supported ROM hashing and game identification.
4. Connect frame/memory access callbacks required by the achievement runtime.
5. Add achievement list, progress, unlock notifications and user profile status.
6. Add Hardcore mode only when the integration can enforce its rules correctly.
7. Handle unavailable network, unsupported game and unidentified ROM states.
8. Keep achievement network calls outside the emulation loop.

Acceptance criteria:
- Known supported GBA games identify correctly.
- Unlock events are not duplicated.
- Offline gameplay remains available.
- Unsupported games do not crash or block the emulator.
- Hardcore status is never misrepresented.

## 10. Phase 6 — Local and Wi-Fi multiplayer

This is a high-risk feature and must be treated as an engineering investigation before promising release support.

### Feasibility spike

- Identify the exact link-cable API available in the bundled mGBA revision.
- Confirm whether multiple mGBA instances can be linked in one Android process.
- Determine whether the API supports deterministic link-event timing and serialization.
- Review upstream mGBA link implementation and licensing.
- Do not assume upstream planned network multiplayer is already implemented in the bundled revision.

### Local multiplayer

- Start with two local sessions only if the device has sufficient CPU/memory and the link API supports reliable synchronization.
- Provide clear player assignment and input mapping.
- Ensure one player's pause/exit cannot corrupt the other session.
- Test with known link-compatible games.

### Wi-Fi multiplayer

- Use a transport abstraction (LAN first); do not couple sockets directly to JNI.
- Add host/join room flow, session code, connection state and disconnect handling.
- Use a deterministic link-event protocol with sequence numbers and bounded queues.
- Define host authority, clock synchronization, latency handling and timeout behavior.
- Do not silently advance one game instance independently when link timing is required.
- Secure room/session communication and avoid exposing unnecessary local-network services.
- Test Wi-Fi loss, high latency, packet reordering and device backgrounding.

Acceptance criteria:
- Only advertise multiplayer for games and modes verified by repeatable tests.
- No desynchronization in a documented long-session test.
- Clear failure/reconnect behavior.
- If the bundled mGBA link interface cannot support the feature safely, report the limitation and defer Wi-Fi multiplayer rather than forking/replacing the core.

## 11. Phase 7 — Custom BIOS management

mGBA already has built-in BIOS behavior and supports external BIOS loading. Reuse that capability.

Features:
- Import BIOS using SAF.
- Validate file size and SHA-256 against known expected values where reliable.
- Show selected BIOS, validation state and whether the built-in BIOS is active.
- Allow replacing/removing the imported BIOS.
- Store the BIOS in app-private storage.
- Do not ship proprietary BIOS files.
- Do not upload BIOS files to Drive by default.
- Provide clear warnings for invalid files without preventing use of the built-in BIOS.

Acceptance criteria:
- Correct external BIOS is loaded only when selected.
- Invalid BIOS safely falls back or reports a clear error.
- Existing game saves remain unaffected by BIOS changes.
- No BIOS file is included in repository artifacts or release packages.

## 12. Phase 8 — Controller profiles and mapping

Preserve the current touch-control editor and its saved layout behavior.

Add:
- Physical Bluetooth and USB controller detection.
- Button mapping UI.
- Per-controller profiles.
- Per-game profile assignment.
- Analog stick and D-pad mapping.
- Dead-zone and sensitivity settings.
- Turbo mapping.
- Rumble enable/intensity settings where supported.
- Profile import/export using a versioned JSON schema.
- Reset profile and restore defaults.

Implementation notes:
- Normalize Android KeyEvent and MotionEvent input into the existing NativeGbaBridge key mask.
- Handle controller disconnect/reconnect and device identity changes.
- Avoid blocking the emulation thread while editing profiles.
- Provide a migration for any future profile schema change.

Acceptance criteria:
- Existing touch controls work unchanged.
- Common Bluetooth and USB controllers can be mapped.
- Disconnect/reconnect does not leave buttons stuck.
- Per-game profile selection is deterministic.

## 13. Suggested module/package layout

Adapt names to the actual source tree after Phase 0; do not create duplicate parallel implementations.

```text
app/src/main/java/com/donutboypro/emulator/
  core/
    EmulatorSession.kt
    NativeGbaBridge.kt
  audio/
    AudioOutput.kt
    PcmRingBuffer.kt
  rendering/
    EmulatorRenderer.kt
    BitmapRenderer.kt
    GlRenderer.kt
    shaders/
  library/
    GameRepository.kt
    GameMetadata.kt
    ArtworkRepository.kt
  archive/
    ArchiveReader.kt
  cloud/
    DriveAuthManager.kt
    DriveSaveRepository.kt
    SaveSyncWorker.kt
    SyncConflictResolver.kt
  achievements/
    AchievementManager.kt
  multiplayer/
    LinkSession.kt
    LocalLinkTransport.kt
    LanLinkTransport.kt
  bios/
    BiosRepository.kt
  input/
    ControllerProfile.kt
    ControllerProfileRepository.kt
```

Native mGBA and JNI files remain in their existing native source location. The final package structure must follow the actual project layout found during Phase 0.

## 14. Testing and release gates

### Automated checks
- Gradle clean build.
- Kotlin compilation and lint.
- Native CMake build for every supported ABI.
- Unit tests for save manifests, hashes, archive validation, conflict resolution and controller profile migration.
- Instrumentation tests for SAF import, lifecycle and UI flows.
- CI artifact checks and dependency/license review.

### Physical-device matrix
At minimum:
- One current ARM64 Android device.
- One lower/mid-range ARM64 device.
- One older supported Android/API device if available.
- Bluetooth controller and USB OTG controller tests where hardware is available.
- Two devices on the same Wi-Fi network for multiplayer tests.

### Regression checklist
- Launch and exit games.
- Battery save read/write.
- All save-state slots.
- Auto-save/auto-load.
- Quick save/load.
- Rewind.
- Cheats.
- Fast-forward and normal speed.
- Audio pause/resume/focus changes.
- GIF and screenshot capture.
- Sensors and rumble where supported.
- Touch controls, skins and layouts.
- App background/foreground and process recreation.
- ROM import from SAF.
- BIOS import and fallback.
- Cloud backup/restore.
- Achievements.
- Archives.
- Controller disconnect/reconnect.
- Multiplayer disconnect and recovery.

### Release gate
Do not label the build 1.0.0 until:
- All existing features pass regression tests.
- Core performance results are recorded.
- Cloud saves are recoverable and conflict-safe.
- New features fail gracefully when unsupported/offline.
- Privacy policy and data-safety disclosures match actual data handling.
- Third-party licenses/notices are included.
- Signed AAB is produced with the owner's upload key, stored only in GitHub Actions secrets.
- A release candidate has been tested on physical devices.

## 15. Priority and sequencing

| Priority | Workstream | Release requirement |
|---|---|---|
| P0 | Source-of-truth audit and baseline | Mandatory |
| P0 | Rendering/audio/frame pacing | Mandatory |
| P1 | Library metadata and artwork | Core 1.0 feature |
| P1 | 7z support | Core 1.0 feature |
| P1 | Controller profiles | Core 1.0 feature |
| P1 | BIOS management | Core 1.0 feature |
| P1 | Shader engine with fallback | Core 1.0 feature |
| P1 | Google Drive saves | Core 1.0 feature |
| P1 | RetroAchievements | Core 1.0 feature |
| P2 | Local multiplayer | Subject to feasibility gate |
| P2 | Wi-Fi multiplayer | Subject to feasibility gate; may ship after 1.0 |

Multiplayer is deliberately gated because link timing and core API support are not yet verified. It must not delay a stable emulator release or force replacement of mGBA.

## 16. Definition of done

Donut Boy Pro 1.0 is complete when it:
- Retains the existing mGBA GBA engine and all existing user-facing features.
- Builds reproducibly from a clean repository checkout.
- Has measured performance and audio behavior, not unverified claims.
- Offers reliable local saves and recoverable cloud synchronization.
- Provides metadata, artwork, shaders, BIOS and controller management.
- Supports verified achievements and archive handling.
- Ships only multiplayer capabilities that pass synchronization tests.
- Includes required notices, privacy disclosures and a properly signed release artifact.

**Development rule:** implement one phase at a time, keep each phase in a separate branch or pull request, build and test before merging, and never combine a large refactor with unrelated feature changes.
