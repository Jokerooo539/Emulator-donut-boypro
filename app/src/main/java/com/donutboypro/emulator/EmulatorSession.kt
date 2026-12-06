package com.donutboypro.emulator

import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** A preallocated PCM block passed from the emulation thread to the audio worker. */
private class PcmChunk(val samples: ShortArray, var length: Int = 0)

/** Keep audio enabled during fast-forward until a persisted user setting is added. */
private val AppSettings.ffSound: Boolean
    get() = true

/**
 * One running game: owns the native core handle, the emulation thread, audio output,
 * input state, save states, rewind, fast-forward, rumble and motion sensors.
 */
class EmulatorSession(
    private val context: Context,
    private val bridge: NativeGbaBridge,
    private val handle: Long,
    val gameDir: File,
    initialSettings: AppSettings
) {
    @Volatile var settings: AppSettings = initialSettings

    // ----- state visible to the UI -----
    val frameTick = mutableIntStateOf(0)
    val fps = mutableIntStateOf(0)
    @Volatile var fastForward = false
    @Volatile var rewinding = false
    @Volatile var pausedByUser = false
    @Volatile var pausedByLifecycle = false

    // ----- internals -----
    @Volatile private var running = false
    @Volatile private var closed = false
    private var thread: Thread? = null
    private val bitmaps = arrayOf(
        Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888),
        Bitmap.createBitmap(SCREEN_W, SCREEN_H, Bitmap.Config.ARGB_8888)
    )
    @Volatile private var shown = 0
    // Keep Compose image wrappers stable. Creating them inside the Canvas draw callback
    // needlessly allocates a wrapper on every displayed frame.
    private val imageBitmaps: Array<ImageBitmap> = Array(bitmaps.size) { bitmaps[it].asImageBitmap() }
    private val pixels = IntArray(SCREEN_W * SCREEN_H)

    @Volatile private var audio: AudioTrack? = null
    @Volatile private var audioPlaying = false
    private var audioFactor = 1
    private val audioLock = Any()
    private val audioQueue = ArrayBlockingQueue<PcmChunk>(AUDIO_QUEUE_DEPTH)
    private val freeAudioChunks = ArrayBlockingQueue<PcmChunk>(AUDIO_QUEUE_DEPTH).apply {
        repeat(AUDIO_QUEUE_DEPTH) { add(PcmChunk(ShortArray(AUDIO_BUFFER_FRAMES * 2))) }
    }
    @Volatile private var audioWorkerRunning = false
    private var audioWorker: Thread? = null
    @Volatile private var audioQueueDrops = 0L
    @Volatile private var audioWriteErrors = 0L

    private val inputLock = Any()
    private var touchMask = 0
    private var dpadMask = 0
    private var padMask = 0
    private var stickMask = 0
    private var turboMask = 0

    @Suppress("DEPRECATION")
    private val vibrator: Vibrator? = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private var lastBuzz = 0L

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var sensorsOn = false
    private var accelX = 0f
    private var accelY = 0f
    private var gyroZ = 0f
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (closed) return
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> { accelX = event.values[0]; accelY = event.values[1] }
                Sensor.TYPE_GYROSCOPE -> gyroZ = event.values[2]
            }
            val k = settings.motionSensitivity
            bridge.setSensors(handle, accelX * k, accelY * k, gyroZ * k)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // ----- GIF recording -----
    @Volatile private var gif: GifEncoder? = null
    private var gifStream: java.io.OutputStream? = null
    private var gifFile: File? = null
    private var gifFrames = 0
    val recording = mutableIntStateOf(0)   // 0 = idle, 1 = recording (state so the UI updates)

    /** Starts recording ~30 fps GIF at native size, up to 20 seconds. */
    fun startGif(target: File): Boolean {
        if (gif != null || closed) return false
        return try {
            val stream = java.io.BufferedOutputStream(java.io.FileOutputStream(target), 64 * 1024)
            gifStream = stream
            gifFile = target
            gifFrames = 0
            gif = GifEncoder(stream, SCREEN_W, SCREEN_H, 3)
            recording.intValue = 1
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** Finishes the GIF; returns the file, or null if nothing was recorded. */
    fun stopGif(): File? {
        val g = gif ?: return null
        gif = null
        recording.intValue = 0
        return try {
            synchronized(this) { g.finish() }
            gifStream?.close()
            val f = gifFile
            if (gifFrames > 0) f else { f?.delete(); null }
        } catch (t: Throwable) {
            null
        } finally {
            gifStream = null
            gifFile = null
        }
    }

    /** Pushes the current solar-sensor level / sensitivity to the running game. */
    fun applyLiveSettings() {
        if (!closed) bridge.setSolar(handle, settings.solarLevel)
    }

    private val paused: Boolean get() = pausedByUser || pausedByLifecycle

    fun currentBitmap(): Bitmap = bitmaps[shown]

    /** Stable Compose image wrapper for the currently displayed double-buffered frame. */
    fun currentImageBitmap(): ImageBitmap = imageBitmaps[shown]

    /** Copy of the current frame for screenshots. */
    fun snapshot(): Bitmap = currentBitmap().copy(Bitmap.Config.ARGB_8888, false)

    // ----- setup -----

    /** Call on a background thread before [start]: rewind, cheats and auto-load. */
    fun prepare(cheats: List<Cheat>) {
        bridge.setRewindEnabled(handle, settings.rewindEnabled)
        bridge.setSolar(handle, settings.solarLevel)
        applyCheats(cheats)
        if (settings.autoLoadState) {
            val f = statePath(0)
            if (f.exists()) bridge.loadState(handle, f.absolutePath)
        }
    }

    fun start() {
        if (running || closed) return
        running = true
        if (settings.audioEnabled) {
            audio = createAudio(bridge.audioSampleRate(handle))
            if (audio != null) startAudioWorker()
        }
        if (settings.motionControls) startSensors()
        thread = Thread({ loop() }, "DonutEmulator").also { it.start() }
    }

    /** Stops the thread and destroys the native core. Call on the main thread. */
    fun close(saveAuto: Boolean) {
        if (closed) return
        if (saveAuto) autoSave()
        stopGif()
        closed = true
        running = false
        stopSensors()
        audioWorkerRunning = false
        audioQueue.clear()
        // stop() is deliberately outside audioLock: it must be able to unblock a
        // worker currently inside AudioTrack.write().
        runCatching { audio?.stop() }
        runCatching { audioWorker?.join(750) }
        runCatching { thread?.join(1500) }
        runCatching { audio?.release() }
        audio = null
        // If the thread somehow did not stop, leak the core rather than crash on a use-after-free.
        if (thread?.isAlive != true) bridge.destroy(handle)
    }

    // ----- input -----

    fun setButton(key: Int, down: Boolean) = synchronized(inputLock) {
        touchMask = if (down) touchMask or NativeGbaBridge.Key.mask(key) else touchMask and NativeGbaBridge.Key.mask(key).inv()
    }

    fun setDpad(mask: Int) = synchronized(inputLock) { dpadMask = mask }

    fun setPad(key: Int, down: Boolean) = synchronized(inputLock) {
        padMask = if (down) padMask or NativeGbaBridge.Key.mask(key) else padMask and NativeGbaBridge.Key.mask(key).inv()
    }

    fun setStick(mask: Int) = synchronized(inputLock) { stickMask = mask }

    fun setTurbo(key: Int, down: Boolean) = synchronized(inputLock) {
        turboMask = if (down) turboMask or NativeGbaBridge.Key.mask(key) else turboMask and NativeGbaBridge.Key.mask(key).inv()
    }

    // ----- save states -----

    fun statePath(slot: Int): File = File(gameDir, if (slot == 0) "auto.ss" else "state$slot.ss")

    fun slotTimestamp(slot: Int): Long? = statePath(slot).takeIf { it.exists() }?.lastModified()

    fun saveStateSlot(slot: Int): Boolean {
        if (closed) return false
        return bridge.saveState(handle, statePath(slot).absolutePath)
    }

    fun loadStateSlot(slot: Int): Boolean {
        if (closed) return false
        val f = statePath(slot)
        return f.exists() && bridge.loadState(handle, f.absolutePath)
    }

    fun autoSave() {
        if (settings.autoSaveState && !closed) saveStateSlot(0)
    }

    /** Returns the slot that was written, or -1. */
    fun quickSave(): Int {
        val s = settings
        val slot = if (s.rotateQuickSlots) {
            val latest = latestQuickSlot()
            if (latest == -1) 1 else latest % QUICK_ROTATION_SLOTS + 1
        } else s.quickSlot
        return if (saveStateSlot(slot)) slot else -1
    }

    /** Returns the slot that was loaded, or -1. */
    fun quickLoad(): Int {
        val s = settings
        val slot = if (s.rotateQuickSlots) latestQuickSlot() else s.quickSlot
        return if (slot > 0 && loadStateSlot(slot)) slot else -1
    }

    private fun latestQuickSlot(): Int {
        var best = -1
        var bestTime = 0L
        for (slot in 1..QUICK_ROTATION_SLOTS) {
            val t = slotTimestamp(slot) ?: continue
            if (t >= bestTime) { best = slot; bestTime = t }
        }
        return best
    }

    // ----- cheats / reset -----

    /** Returns how many cheat entries the core accepted. */
    fun applyCheats(cheats: List<Cheat>): Int {
        if (closed) return 0
        val names = Array(cheats.size) { cheats[it].name }
        val codes = Array(cheats.size) { CheatStore.normalize(cheats[it].code) }
        val enabled = BooleanArray(cheats.size) { cheats[it].enabled }
        return bridge.setCheats(handle, names, codes, enabled)
    }

    fun reset() {
        if (!closed) bridge.reset(handle)
    }

    // ----- emulation loop -----

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val baseFrameNs = 1_000_000_000.0 / GBA_FPS
        val audioBuf = ShortArray(AUDIO_BUFFER_FRAMES * 2)
        val baseRate = bridge.audioSampleRate(handle)
        var nextDeadline = System.nanoTime()
        var frameCount = 0L
        var lastKeys = -1
        var fpsStart = System.nanoTime()
        var fpsFrames = 0
        var lastAutoSave = System.nanoTime()
        var previousFrameStart = 0L
        var diagnosticStart = System.nanoTime()
        var missedDeadlines = 0L
        var frameSampleCount = 0
        var frameSampleIndex = 0
        val frameIntervals = LongArray(FRAME_DIAGNOSTIC_SAMPLES)

        while (running) {
            if (paused) {
                if (audioPlaying) {
                    audioPlaying = false
                    clearQueuedAudio()
                    synchronized(audioLock) { runCatching { audio?.pause(); audio?.flush() } }
                }
                try { Thread.sleep(20) } catch (e: InterruptedException) { /* ignore */ }
                nextDeadline = System.nanoTime()
                continue
            }
            val frameStartNs = System.nanoTime()
            if (previousFrameStart != 0L) {
                frameIntervals[frameSampleIndex] = frameStartNs - previousFrameStart
                frameSampleIndex = (frameSampleIndex + 1) % FRAME_DIAGNOSTIC_SAMPLES
                frameSampleCount = (frameSampleCount + 1).coerceAtMost(FRAME_DIAGNOSTIC_SAMPLES)
            }
            previousFrameStart = frameStartNs

            val s = settings
            val a = audio
            if (a != null && !audioPlaying) {
                clearQueuedAudio()
                synchronized(audioLock) { runCatching { a.play() } }
                audioPlaying = true
            }

            // input (with turbo)
            var held = 0
            var turbo = 0
            synchronized(inputLock) {
                held = touchMask or dpadMask or padMask or stickMask
                turbo = turboMask
            }
            var mask = held
            if (turbo != 0) {
                val half = (30 / s.turboClicksPerSecond.coerceIn(1, 30)).coerceAtLeast(1)
                if ((frameCount / half) % 2L == 0L) mask = mask or turbo
            }
            if (mask != lastKeys) {
                bridge.setKeys(handle, mask)
                lastKeys = mask
            }

            val isRewinding = rewinding && s.rewindEnabled
            val ff = fastForward && !isRewinding
            val speed = if (ff) s.fastForwardSpeed.coerceIn(2, 8) else 1
            // While fast-forwarding, every frame's sound is played back faster (higher pitch) so it stays in sync.
            val wantAudio = a != null && !isRewinding && (!ff || s.ffSound)
            val factor = if (ff && s.ffSound) speed else 1
            if (a != null && factor != audioFactor) {
                synchronized(audioLock) { runCatching { a.setPlaybackRate(baseRate * factor) } }
                audioFactor = factor
            }
            for (i in 0 until speed) {
                val last = i == speed - 1
                val r = bridge.runFrame(handle, if (last) pixels else null, if (wantAudio) audioBuf else null, isRewinding)
                if (r < 0) { running = false; break }
                if (a != null && wantAudio && r > 0) {
                    enqueueAudio(audioBuf, r * 2)
                }
            }
            if (!running) break
            frameCount++

            // publish video
            val next = 1 - shown
            bitmaps[next].setPixels(pixels, 0, SCREEN_W, 0, 0, SCREEN_W, SCREEN_H)
            shown = next
            frameTick.intValue = frameTick.intValue + 1

            // GIF capture (every second frame ~ 30 fps)
            val g = gif
            if (g != null && !ff && frameCount % 2L == 0L) {
                synchronized(this) { g.addFrame(pixels) }
                gifFrames++
                if (gifFrames >= MAX_GIF_FRAMES) stopGif()
            }

            // Audio is consumed independently by the audio worker; the emulation
            // thread never waits for the speaker to accept PCM samples.

            // rumble
            if (s.rumble && bridge.rumbleLevel(handle) > 0.5f) buzz(40)

            // timed auto save
            val nowNs = System.nanoTime()
            if (s.autoSaveState && s.timedAutoSaveMinutes > 0 &&
                nowNs - lastAutoSave > s.timedAutoSaveMinutes * 60_000_000_000L) {
                saveStateSlot(0)
                lastAutoSave = nowNs
            }

            // fps counter
            fpsFrames++
            if (nowNs - fpsStart >= 1_000_000_000L) {
                fps.intValue = fpsFrames
                fpsFrames = 0
                fpsStart = nowNs
            }

            // pacing and rolling frame-time diagnostics
            nextDeadline += (baseFrameNs / speed).toLong()
            val remaining = nextDeadline - System.nanoTime()
            if (remaining > 0) LockSupport.parkNanos(remaining)
            else {
                missedDeadlines++
                if (remaining < -100_000_000L) nextDeadline = System.nanoTime()
            }

            val diagnosticNow = System.nanoTime()
            if (diagnosticNow - diagnosticStart >= DIAGNOSTIC_INTERVAL_NS) {
                if (frameSampleCount > 0) {
                    val sorted = frameIntervals.copyOf(frameSampleCount).sorted()
                    val p50 = sorted[(sorted.size - 1) * 50 / 100] / 1_000_000.0
                    val p95 = sorted[(sorted.size - 1) * 95 / 100] / 1_000_000.0
                    val p99 = sorted[(sorted.size - 1) * 99 / 100] / 1_000_000.0
                    val underruns = if (Build.VERSION.SDK_INT >= 24) runCatching { audio?.underrunCount ?: -1 }.getOrDefault(-1) else -1
                    Log.d(TAG, "frame interval ms p50=$p50 p95=$p95 p99=$p99; missed=$missedDeadlines; audioDrops=$audioQueueDrops; audioUnderruns=$underruns; audioWriteErrors=$audioWriteErrors")
                }
                diagnosticStart = diagnosticNow
                missedDeadlines = 0L
            }
        }
    }

    // ----- helpers -----

    private fun startAudioWorker() {
        if (audioWorkerRunning) return
        audioWorkerRunning = true
        audioWorker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            while (audioWorkerRunning || audioQueue.isNotEmpty()) {
                val chunk = try {
                    audioQueue.poll(20, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                try {
                    var offset = 0
                    while (offset < chunk.length && audioWorkerRunning && audioPlaying) {
                        val written = synchronized(audioLock) {
                            val track = audio
                            if (track != null && audioPlaying) {
                                track.write(chunk.samples, offset, chunk.length - offset)
                            } else -1
                        }
                        if (written <= 0) break
                        offset += written
                    }
                } catch (_: Throwable) {
                    // Audio output failures must not terminate emulation.
                    audioWriteErrors++
                } finally {
                    chunk.length = 0
                    freeAudioChunks.offer(chunk)
                }
            }
        }, "DonutAudio").also { it.start() }
    }

    private fun enqueueAudio(source: ShortArray, sampleCount: Int) {
        if (sampleCount <= 0 || !audioWorkerRunning || !audioPlaying) return
        val chunk = freeAudioChunks.poll()
        if (chunk == null) {
            audioQueueDrops++
            return
        }
        val count = sampleCount.coerceAtMost(chunk.samples.size)
        System.arraycopy(source, 0, chunk.samples, 0, count)
        chunk.length = count
        if (!audioQueue.offer(chunk)) {
            // Prefer the newest audio over stale queued audio. This bounds latency
            // after a scheduling hiccup instead of playing an increasingly delayed queue.
            val stale = audioQueue.poll()
            if (stale != null) {
                stale.length = 0
                freeAudioChunks.offer(stale)
            }
            if (!audioQueue.offer(chunk)) {
                chunk.length = 0
                freeAudioChunks.offer(chunk)
            }
            audioQueueDrops++
        }
    }

    private fun clearQueuedAudio() {
        while (true) {
            val chunk = audioQueue.poll() ?: break
            chunk.length = 0
            freeAudioChunks.offer(chunk)
        }
    }

    @Suppress("DEPRECATION")
    private fun createAudio(rate: Int): AudioTrack? = try {
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(rate, channelMask, encoding)
        if (minBuf <= 0) {
            null
        } else {
            // Keep the platform queue short: the previous 3x/large fixed buffer
            // could add noticeable audio latency even when emulation was on time.
            val targetBufferBytes = maxOf(minBuf, (rate / 20) * 4) // about 50 ms
            val track = if (Build.VERSION.SDK_INT >= 26) {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val format = AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build()
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetBufferBytes)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            } else {
                AudioTrack(
                    AudioManager.STREAM_MUSIC, rate, channelMask, encoding,
                    maxOf(minBuf, targetBufferBytes), AudioTrack.MODE_STREAM
                )
            }
            if (track.state == AudioTrack.STATE_INITIALIZED) track else { track.release(); null }
        }
    } catch (t: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    private fun buzz(ms: Long) {
        val now = System.currentTimeMillis()
        if (now - lastBuzz < ms) return
        lastBuzz = now
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        else v.vibrate(ms)
    }

    private fun startSensors() {
        val sm = sensorManager ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (acc != null) sm.registerListener(sensorListener, acc, SensorManager.SENSOR_DELAY_GAME)
        if (gyro != null) sm.registerListener(sensorListener, gyro, SensorManager.SENSOR_DELAY_GAME)
        sensorsOn = acc != null || gyro != null
    }

    private fun stopSensors() {
        if (sensorsOn) sensorManager?.unregisterListener(sensorListener)
        sensorsOn = false
    }

    companion object {
        const val SCREEN_W = 240
        const val SCREEN_H = 160
        const val GBA_FPS = 59.7275
        const val AUDIO_BUFFER_FRAMES = 2048
        const val AUDIO_QUEUE_DEPTH = 2
        const val FRAME_DIAGNOSTIC_SAMPLES = 300
        const val DIAGNOSTIC_INTERVAL_NS = 5_000_000_000L
        const val TAG = "DonutBoyProPerf"
        const val QUICK_ROTATION_SLOTS = 4
        const val MANUAL_SLOTS = 8
        const val MAX_GIF_FRAMES = 600
    }
}
