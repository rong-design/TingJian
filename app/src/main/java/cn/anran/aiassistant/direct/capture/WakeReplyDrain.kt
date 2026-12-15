package cn.anran.aiassistant.direct.capture

internal data class WakeReplyWindow(val owner: String, val through: Long, val releaseFailed: Boolean = false,
                                    val acknowledgement: Boolean = false, val meeting: MeetingReplyCapture? = null,
                                    val playbackIdentity: Any = Any(), val privateHeadset: Boolean = false,
                                    val headsetCurrent: () -> Boolean = { false }) {
    fun sameUnreleased(other: WakeReplyWindow) = playbackIdentity === other.playbackIdentity && through == Long.MAX_VALUE
    fun permitsWakeInput() = privateHeadset && !releaseFailed && !acknowledgement && headsetCurrent()
    fun permitsWakeDetection(drained: WakeReplyWindow?) = permitsWakeInput() || (!releaseFailed && this === drained)
}

/** Read completion is not a capture timestamp. Discard one full client buffer after the acoustic tail. */
internal class WakeReplyDrain(private val requestedBufferFrames: Int, private val captureStarted: Long = 0,
                              private val bufferCapacity: () -> Int) {
    private var tracked: WakeReplyWindow? = null
    private var left = 0L

    fun excludes(window: WakeReplyWindow?, readAt: Long, frameSamples: Int): Boolean {
        if (window == null) return false
        if (window.releaseFailed || readAt < window.through) return true
        if (window.through <= captureStarted) return false
        if (tracked !== window) {
            tracked = window
            left = maxOf(requestedBufferFrames, bufferCapacity()).toLong() + frameSamples
        }
        if (left <= 0) return false
        left -= frameSamples
        return true
    }
}
