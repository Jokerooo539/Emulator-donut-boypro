# Performance update 0.8.2

## Change made
- The two `Bitmap` video buffers now each get one cached Compose `ImageBitmap` wrapper when the session is created.
- `GameCanvas` reuses the cached wrapper instead of calling `asImageBitmap()` inside every draw callback.
- Existing native release optimization, frame skipping during fast-forward, audio path and GBA-only mGBA configuration are retained.

## Not changed without profiling evidence
- mGBA core execution, native pixel conversion, bitmap upload, audio blocking writes and frame pacing remain intact. Replacing these blindly could cause timing, audio, or synchronization regressions.
- No OpenGL/Vulkan renderer was introduced. The current display pipeline remains bitmap-based.

## Verification still required
- Build the APK/AAB in GitHub Actions.
- Test on the target Android phone and at least one lower-end device.
- Measure sustained FPS and frame-time variance with identical test conditions.
- Test audio crackle/latency, pause/resume, save/load, rewind, fast-forward and thermal throttling.
