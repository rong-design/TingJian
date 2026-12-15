package cn.anran.aiassistant.direct.capture

internal enum class MeetingQuestionOrigin { KEYWORD, NAMED, CONTEXTUAL }

/** Relates one microphone frame accepted by the recorder to its actual WAV sample positions. */
internal data class MeetingWakeAnchor(
    val recording: String,
    val logical: String,
    val microphoneThrough: Long,
    val recordingThrough: Long,
    val captureRevision: Long = 0,
    val streamEpoch: String? = null,
) {
    data class Position(val recording: String, val logical: String, val start: Long, val end: Long,
                        val captureRevision: Long = 0, val streamEpoch: String? = null,
                        val origin: MeetingQuestionOrigin = MeetingQuestionOrigin.KEYWORD)

    fun locate(match: PositionedWake): Position? {
        if (match.through != microphoneThrough || recordingThrough < 0 || recordingThrough > microphoneThrough) return null
        val offset = microphoneThrough - recordingThrough
        val first = match.firstToken ?: return null
        val last = match.lastToken ?: return null
        if (first < offset || first >= last || last > microphoneThrough) return null
        return Position(recording, logical, first - offset, last - offset, captureRevision, streamEpoch)
    }
}
