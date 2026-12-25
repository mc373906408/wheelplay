package com.shilapi.xcertplay.web

import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.media.PcmInput
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Relays the browser microphone (HTTPS page getUserMedia -> AudioWorklet -> WPM1 packets,
 * 16 kHz mono PCM) to local consumers such as the Gboard voice-typing hook, over a loopback
 * TCP socket. Only serves PCM while [BrowserAudioBridge] reports an active browser capture;
 * otherwise the connection is closed immediately and the IME falls back to the phone mic.
 *
 * Loopback TCP is used instead of an abstract Unix socket because SELinux blocks
 * cross-app `unix_stream_socket connectto` between untrusted apps (category mismatch),
 * while localhost TCP sockets are permitted to apps holding INTERNET permission.
 */
object BrowserMicRelay {
    const val PORT = 47654
    private val nextType = java.util.concurrent.atomic.AtomicInteger(31)

    @Volatile private var started = false

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Thread({ serve() }, "wp-browser-mic-relay").apply { isDaemon = true; start() }
        }
    }

    private fun serve() {
        var server: ServerSocket? = null
        while (true) {
            try {
                val srv = server ?: ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                }.also { server = it }
                val client = srv.accept()
                client.tcpNoDelay = true
                Thread({ handle(client) }, "wp-browser-mic-client").apply { isDaemon = true; start() }
            } catch (_: Throwable) {
                runCatching { server?.close() }
                server = null
                runCatching { Thread.sleep(300) }
            }
        }
    }

    private fun handle(client: Socket) {
        var input: PcmInput? = null
        // Each connection owns a distinct type slot: when a new client replaces an old one,
        // the old handler's cleanup must never close the new client's input.
        val micType = 31 + Math.floorMod(nextType.getAndIncrement(), 16)
        try {
            val pcm = WebSession.audio.openAuxMicrophone(micType, MicrophoneConfig(
                "speechrecognition", 16_000, 1, 0, 20,
                InetAddress.getLoopbackAddress(), 0, ByteArray(0)))
            if (pcm == null) return
            input = pcm
            val out = client.getOutputStream()
            val buf = ByteArray(640)
            while (true) {
                val n = pcm.read(buf)
                if (n < 0) break
                if (n == 0) continue
                out.write(buf, 0, n)
                out.flush()
            }
        } catch (_: Throwable) {
            // Client disconnected or the route was replaced.
        } finally {
            runCatching { input?.close() }
            runCatching { WebSession.audio.closeAuxMicrophone(micType) }
            runCatching { client.close() }
        }
    }
}
