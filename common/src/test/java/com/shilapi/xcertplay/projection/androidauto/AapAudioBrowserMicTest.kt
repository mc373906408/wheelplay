package com.shilapi.xcertplay.projection.androidauto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.media.PcmInput
import com.shilapi.xcertplay.media.RemoteAudioRoute
import moe.feng.wheelplay.AirPlayPersistence
import moe.feng.wheelplay.CarPlayMicrophoneSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AapAudioBrowserMicTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        AirPlayPersistence.saveMicrophoneSource(context, CarPlayMicrophoneSource.BROWSER)
    }

    @After fun tearDown() {
        AirPlayPersistence.saveMicrophoneSource(context, CarPlayMicrophoneSource.ANDROID)
    }

    private class FakePcmInput(private val frames: List<ByteArray>) : PcmInput {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(frames)
        @Volatile var closed = false
        override fun read(buffer: ByteArray): Int {
            if (closed) return -1
            val next = queue.poll(50, TimeUnit.MILLISECONDS) ?: return 0
            val n = minOf(buffer.size, next.size)
            next.copyInto(buffer, 0, 0, n)
            return n
        }
        override fun close() { closed = true }
    }

    private class FakeRoute : RemoteAudioRoute {
        override val microphoneEnabled = true
        val inputs = ConcurrentLinkedQueue<Pair<MicrophoneConfig, FakePcmInput>>()
        val requested = AtomicInteger()
        val stopped = AtomicInteger()
        var nextFrames: List<ByteArray> = emptyList()

        override fun output(type: Int, format: com.shilapi.xcertplay.airplay.AudioFormat, pcm: ByteArray, offset: Int, length: Int) = false
        override fun audioStopped(type: Int) {}
        override fun onMicrophoneRouteChanged(listener: () -> Unit) {}
        override fun microphone(type: Int, config: MicrophoneConfig): PcmInput {
            requested.incrementAndGet()
            if (config.sampleRate != 16_000 || config.channels != 1) error("Expected 16 kHz mono config")
            val input = FakePcmInput(nextFrames)
            inputs.offer(config to input)
            return input
        }
        override fun microphoneStopped(type: Int) { stopped.incrementAndGet() }
        override fun close() {}
    }

    @Test fun browserMicSourceFeedsNegotiatedFramesToSendMic() {
        val route = FakeRoute()
        val frame1 = ByteArray(640) { (it % 64).toByte() }
        val frame2 = ByteArray(640) { (it % 61).toByte() }
        route.nextFrames = listOf(frame1, frame2)
        val received = ConcurrentLinkedQueue<ByteArray>()
        val gotTwo = CountDownLatch(2)
        val audio = AapAudio(context, { b -> received.offer(b.copyOf()); gotTwo.countDown(); true },
            {}, { t -> throw AssertionError(t) }, { true }, route)
        try {
            audio.microphone(true)
            assertTrue("Expected two 20 ms frames from browser input", gotTwo.await(4, TimeUnit.SECONDS))
            audio.microphone(false)
            val list = received.toList()
            assertEquals(2, list.size)
            assertEquals(640, list[0].size)
            assertTrue(list[0].contentEquals(frame1))
            assertTrue(list[1].contentEquals(frame2))
            assertTrue("Browser route must be opened with mic-config", route.requested.get() >= 1)
        } finally { audio.close() }
    }

    @Test fun androidMicSourceDoesNotOpenBrowserMicInput() {
        AirPlayPersistence.saveMicrophoneSource(context, CarPlayMicrophoneSource.ANDROID)
        val route = FakeRoute()
        route.nextFrames = listOf(ByteArray(640) { 1 })
        val audio = AapAudio(context, { true }, {}, {}, { true }, route)
        try {
            audio.microphone(true)
            Thread.sleep(400)
            audio.microphone(false)
            assertEquals("Browser mic must not be opened when source is ANDROID", 0, route.requested.get())
        } finally { audio.close() }
    }
}
