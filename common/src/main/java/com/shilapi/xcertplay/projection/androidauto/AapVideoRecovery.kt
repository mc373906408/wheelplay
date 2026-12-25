package com.shilapi.xcertplay.projection.androidauto

/**
 * Requests projected video focus to encourage a fresh IDR without ever switching AA
 * to VIDEO_FOCUS_NATIVE.
 *
 * Sending focus mode 2 (VIDEO_FOCUS_NATIVE) tells Android Auto to leave projection
 * and display its phone-native UI, restarting AA's video encoder and pausing Car App
 * screens. Repeating focus mode 1 (VIDEO_FOCUS_PROJECTED) is idempotent once AA is
 * already projected, and brings AA back to projection with an IDR when it is not.
 */
internal class AapVideoRecovery(private val now: () -> Long, private val focus: (Int) -> Unit) {
    private companion object {
        const val FOCUS_REQUEST_INTERVAL_MS = 2_500L
    }

    private var closed = false
    private var waitingForIdr = false
    private var lastRequestAt: Long? = null

    @Synchronized fun request() {
        if (closed) return
        waitingForIdr = true
        sendFocus1IfDue()
    }

    @Synchronized fun tick() {
        if (closed || !waitingForIdr) return
        sendFocus1IfDue()
    }

    private fun sendFocus1IfDue() {
        val time = now()
        val last = lastRequestAt
        if (last == null || time - last >= FOCUS_REQUEST_INTERVAL_MS) {
            lastRequestAt = time
            focus(1)
        }
    }

    @Synchronized fun recovered() {
        waitingForIdr = false
    }

    @Synchronized fun setProjected(value: Boolean) {
        // Keyframe requests remain allowed in any focus mode.
    }

    @Synchronized fun close() { closed = true; waitingForIdr = false }
}
