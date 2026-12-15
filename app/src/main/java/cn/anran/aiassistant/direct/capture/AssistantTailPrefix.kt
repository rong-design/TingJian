package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.CaptureEvent
import java.util.UUID

/** The existing reply can carry into the beginning of another physical recording. */
internal class AssistantTailPrefix(private val reply: MeetingReplyCapture, val recording: String, private val logical: String) {
    val id: String = UUID.randomUUID().toString()
    var end: Long? = null
        private set

    fun closeAtFirstCleanFrame(reply: MeetingReplyCapture?, masked: Boolean, start: Long): Boolean {
        if (end != null || masked && this.reply === reply) return false
        end = start
        return true
    }

    private var indexedEvent: CaptureEvent? = null
    fun open(generation: Long, at: CaptureMoment): CaptureEvent = indexedEvent ?: CaptureEvent(
        id, generation, id, 1, at.clock, at.wall, at.elapsed, KIND, "ACTIVE", recording, logical,
        0, "ATTACHED", "{}", 0,
    ).also { indexedEvent = it }

    fun originalEvent(): CaptureEvent = checkNotNull(indexedEvent)

    companion object {
        const val KIND = "ASSISTANT_TAIL_PREFIX"

        inline fun replyForFrame(logical: String, part: String, before: WakeReplyWindow?, wasMasked: Boolean,
                                 latest: WakeReplyWindow?, masksLatest: (WakeReplyWindow) -> Boolean): MeetingReplyCapture? {
            val earlier = before?.meeting?.takeIf { wasMasked && it.crossesInto(logical, part) }
            return earlier ?: latest?.meeting?.takeIf {
                latest !== before && it.crossesInto(logical, part) && masksLatest(latest)
            }
        }
    }
}
