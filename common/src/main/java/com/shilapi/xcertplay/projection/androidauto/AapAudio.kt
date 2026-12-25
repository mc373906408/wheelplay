package com.shilapi.xcertplay.projection.androidauto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat as ProjectionAudioFormat
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.media.PcmInput
import com.shilapi.xcertplay.media.RemoteAudioRoute
import com.shilapi.xcertplay.web.WebSession
import moe.feng.wheelplay.AirPlayPersistence
import moe.feng.wheelplay.CarPlayMicrophoneSource
import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** PCM endpoints are bounded independently of AAP acknowledgements and browser video. */
internal class AapAudio(context: Context, private val sendMic: (ByteArray) -> Boolean,
    private val focusChanged: (Int) -> Unit, private val failed: (Throwable) -> Unit,
    private val microphoneAllowed: () -> Boolean,
    private val browserRoute: RemoteAudioRoute = WebSession.audio.createRoute()) : AutoCloseable {
    private val appContext: Context = context.applicationContext ?: context
    private val manager = appContext.getSystemService(AudioManager::class.java)
    private val closed = AtomicBoolean()
    private val queue = ArrayBlockingQueue<Pair<Int, ByteArray>>(32)
    private val tracks = mutableMapOf<Int, AudioTrack>()
    // Browser viewer audio route (same bridge CarLife uses). route.output returns false when
    // no browser viewer is ready or browser audio is disabled, so the local AudioTrack below
    // remains the fallback for the phone-only / AADisplay use case.
    @Volatile private var focusState = 1
    @Volatile private var focus: AudioFocusRequest? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { value ->
        focusState = when (value) {
            AudioManager.AUDIOFOCUS_GAIN -> 1
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> 4
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> 5
            else -> 3
        }
        if (focusState == 3 || focusState == 5) queue.clear()
        focusChanged(focusState)
    }
    private val stoppingChannels = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private val player = Thread({
        try {
            while (!closed.get()) {
                while (true) {
                    val stop = stoppingChannels.poll() ?: break
                    tracks.remove(stop)?.release()
                    runCatching { browserRoute.audioStopped(browserStream(stop)) }
                }
                val (channel, bytes) = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (focusState == 3 || focusState == 5) continue
                val rate = if (channel == 6) 48000 else 16000
                val channels = if (channel == 6) 2 else 1
                val browserFormat = ProjectionAudioFormat(
                    codec = AudioCodecKind.LPCM,
                    sampleRate = rate,
                    channels = channels,
                    payloadType = browserStream(channel),
                    audioType = if (channel == 6) "media" else "speechrecognition",
                )
                val routed = runCatching {
                    browserRoute.output(browserStream(channel), browserFormat, bytes, 0, bytes.size)
                }.getOrDefault(false)
                if (routed) {
                    // Do not keep draining stale samples into a local speaker after the browser
                    // route becomes available; resume it again if the viewer disconnects.
                    tracks[channel]?.let { runCatching { it.pause(); it.flush() } }
                    continue
                }
                val track = tracks.getOrPut(channel) {
                    val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                    val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                    check(minimum > 0)
                    AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(if (channel == 6) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(if (channel == 6) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(maxOf(minimum, rate / 5 * if (channel == 6) 4 else 2)).build().apply { play() }
                }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                // Retry partial writes on this worker only; the protocol reader remains independent.
                AapPcmWriter.write(bytes.size,
                    active = { !closed.get() && focusState != 3 && focusState != 5 && !stoppingChannels.contains(channel) },
                    write = { offset, length ->
                        track.setVolume(if (focusState == 4) 0.2f else 1f)
                        track.write(bytes, offset, length, AudioTrack.WRITE_NON_BLOCKING)
                    })
            }
        } catch (error: Throwable) { if (!closed.get()) failed(error) }
        finally { tracks.values.forEach { it.release() }; tracks.clear() }
    }, "aa-pcm").apply { start() }
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var browserInput: PcmInput? = null
    @Volatile private var micGeneration = 0
    private var micThread: Thread? = null
    fun offer(channel: Int, bytes: ByteArray) {
        if (closed.get()) return
        if (!queue.offer(channel to bytes)) { queue.poll(); queue.offer(channel to bytes) }
    }
    fun stopChannel(channel: Int) {
        queue.removeIf { it.first == channel }
        stoppingChannels.offer(channel)
    }
    @Synchronized fun requestFocus(request: Int): Int {
        focus?.let { manager.abandonAudioFocusRequest(it) }
        focus = null
        if (request == 4 || closed.get()) { focusState = 3; queue.clear(); return 3 }
        val gain = when (request) {
            2 -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            3 -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            else -> AudioManager.AUDIOFOCUS_GAIN
        }
        val next = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener).build()
        focus = next
        val state = if (manager.requestAudioFocus(next) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            if (request == 1) 1 else 2
        } else 3
        focusState = state
        return state
    }
    fun microphone(open: Boolean) {
        synchronized(this) {
            stopMicrophone()
            if (!open || closed.get() || !microphoneAllowed()) return
            val gen = micGeneration
            micThread = Thread({ runMicrophoneLoop(gen) }, "aa-mic").apply {
                isDaemon = true
                start()
            }
        }
    }

    /**
     * Demand-driven mic capture supporting phone AudioRecord and browser WebRTC mic (via BrowserAudioBridge).
     * Browser mic is preferred when settings select CarPlayMicrophoneSource.BROWSER and browser capture is ready;
     * otherwise falls back to phone AudioRecord (when permission is granted) until browser input becomes ready.
     * Delivers 20 ms frames (640 bytes = 320 samples @ 16 kHz mono Int16 LE) through sendMic so AA's
     * mic-credit flow control stays identical for both sources.
     */
    private fun runMicrophoneLoop(gen: Int) {
        var localRec: AudioRecord? = null
        var webIn: PcmInput? = null
        val frameBytes = 640
        val frame = ByteArray(frameBytes)
        val scratch = ByteArray(frameBytes)
        var filled = 0
        fun releaseLocal() {
            val r = localRec; localRec = null
            if (recorder === r) recorder = null
            if (r != null) { runCatching { r.stop() }; runCatching { r.release() } }
        }
        fun releaseWeb() {
            val w = webIn; webIn = null
            if (browserInput === w) browserInput = null
            if (w != null) {
                runCatching { w.close() }
                runCatching { browserRoute.microphoneStopped(BROWSER_MIC_TYPE) }
            }
        }
        try {
            while (gen == micGeneration && !closed.get() && microphoneAllowed()) {
                val source = AirPlayPersistence.loadMicrophoneSource(appContext)
                val policyOn = browserRoute.microphoneEnabled && source != CarPlayMicrophoneSource.DISABLED
                if (!policyOn) {
                    releaseWeb(); releaseLocal(); filled = 0
                    Thread.sleep(120)
                    continue
                }
                val wantBrowser = source == CarPlayMicrophoneSource.BROWSER
                if (!wantBrowser && webIn != null) { releaseWeb(); filled = 0 }

                if (wantBrowser && webIn == null) {
                    val candidate = runCatching {
                        browserRoute.microphone(BROWSER_MIC_TYPE, MicrophoneConfig(
                            "speechrecognition", 16_000, 1, 0, 20,
                            InetAddress.getLoopbackAddress(), 0, ByteArray(0)))
                    }.getOrNull()
                    if (candidate != null) {
                        // Browser mic takes over; never capture phone mic and browser mic simultaneously.
                        releaseLocal()
                        webIn = candidate; browserInput = candidate
                        filled = 0
                    }
                }

                if (webIn != null) {
                    val count = try { webIn!!.read(scratch) } catch (_: Throwable) { -1 }
                    if (count < 0) {
                        // Browser input closed (route change / browser revoked): release and re-evaluate.
                        releaseWeb(); filled = 0
                        Thread.sleep(120)
                        continue
                    }
                    if (count == 0) continue // bounded timeout; re-check generation/policy
                    val copy = minOf(count, frameBytes - filled)
                    System.arraycopy(scratch, 0, frame, filled, copy)
                    filled += copy
                    if (filled == frameBytes) {
                        filled = 0
                        if (gen == micGeneration && !sendMic(frame)) break
                    }
                    continue
                }

                // Phone microphone fallback (also used directly when source == ANDROID).
                if (localRec == null) {
                    if (!hasLocalMicPermission()) { Thread.sleep(250); continue }
                    localRec = runCatching { createLocalRecorder() }.getOrNull()
                    recorder = localRec
                    if (localRec == null) { Thread.sleep(250); continue }
                }
                val n = try { localRec!!.read(frame, 0, frameBytes) } catch (_: Throwable) { -1 }
                if (n < 0) { releaseLocal(); Thread.sleep(120); continue }
                if (n > 0 && gen == micGeneration) {
                    if (!sendMic(if (n == frameBytes) frame else frame.copyOf(n))) break
                }
            }
        } catch (_: InterruptedException) {
            // Teardown interrupted the worker.
        } catch (error: Throwable) {
            if (!closed.get() && gen == micGeneration) failed(error)
        } finally {
            releaseWeb()
            releaseLocal()
        }
    }

    private fun hasLocalMicPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @android.annotation.SuppressLint("MissingPermission")
    private fun createLocalRecorder(): AudioRecord {
        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 6400))
        try { check(record.state == AudioRecord.STATE_INITIALIZED); record.startRecording() }
        catch (t: Throwable) { record.release(); throw t }
        return record
    }

    private fun stopMicrophone() {
        micGeneration++
        // Close active handles first so any blocking read unblocks promptly.
        browserInput?.let { runCatching { it.close() } }
        recorder?.let { runCatching { it.stop() } }
        val t = micThread
        micThread = null
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(1500) }
        browserInput = null
        recorder = null
        runCatching { browserRoute.microphoneStopped(BROWSER_MIC_TYPE) }
    }
    @Synchronized override fun close() {
        closed.set(true); stopMicrophone(); player.join(3000)
        check(!player.isAlive) { "AA audio did not stop" }
        runCatching { browserRoute.close() }
        queue.clear(); focus?.let { manager.abandonAudioFocusRequest(it) }; focus = null
    }

    private fun browserStream(channel: Int): Int = if (channel == 6) 16 else 6

    private companion object {
        /** Stream slot in BrowserAudioBridge for the AA microphone input (matches ProjectionMicrophone convention). */
        const val BROWSER_MIC_TYPE = 30
    }
}
