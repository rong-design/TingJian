package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.cloud.WakeAnswerProtocol
import cn.anran.aiassistant.direct.cloud.WakeQuestionDestination
import cn.anran.aiassistant.direct.cloud.WakeQuestionSpeech
import cn.anran.aiassistant.direct.data.AssistantSourceEvidence
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import java.security.MessageDigest
import org.json.JSONArray

/** The latest, explicitly requested words from this recording. Store only their provenance. */
internal data class MeetingContextExcerpt(val evidence: AssistantSourceEvidence, val contentHash: String) {
    companion object {
        fun from(row: Utterance): MeetingContextExcerpt = MeetingContextExcerpt(
            AssistantSourceEvidence(row.recordingId, row.id, row.revision),
            MessageDigest.getInstance("SHA-256").digest(row.rawText.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) },
        )

        fun encode(sources: List<MeetingContextExcerpt>): String = JSONArray(sources.map { excerpt ->
            JSONArray().put(excerpt.evidence.recording).put(excerpt.evidence.utterance)
                .put(excerpt.evidence.revision).put(excerpt.contentHash)
        }).toString().also { decode(it) }

        fun decode(raw: String): List<MeetingContextExcerpt> {
            require(raw.length <= 2_000)
            val items = JSONArray(raw)
            require(items.length() in 0..3)
            return (0 until items.length()).map { index ->
                val row = items.getJSONArray(index)
                require(row.length() == 4)
                MeetingContextExcerpt(AssistantSourceEvidence(row.get(0) as String, row.get(1) as String, row.get(2) as Int),
                    (row.get(3) as String).also { require(it.length == 64 && it.all { c -> c in 'a'..'f' || c in '0'..'9' }) })
            }.also { require(it.map { source -> source.evidence }.distinct().size == it.size) }
        }
    }
}

internal object MeetingContextPolicy {
    const val LOOKBACK = 480_000L
    private const val ACTION = "(?:参考|结合|根据|基于|综合|引用)"
    private const val RECENT = "(?:刚才|刚刚|方才|目前|前面)"
    private const val PARTICIPANTS = "(?:大家|各位|参会者|对方|同事)"
    private val explicit = Regex("^\\s*(?:(?:请(?:你)?|麻烦(?:你)?|帮我|你先|先)[，,\\s]*)?$ACTION\\s*(?:一下)?\\s*" +
        "(?:$RECENT(?:在)?(?:会里|会上|会议中)?$PARTICIPANTS|$PARTICIPANTS$RECENT)(?:的)?(?:说的|说过的|发言|意见|观点|方案|讨论)")
    private val denied = Regex("(?:别|不必|不用|无需|不要|不能|不想|不允许|禁止)\\s*(?:再|直接|自动)?\\s*$ACTION")

    fun requested(question: String) = explicit.containsMatchIn(question) && !denied.containsMatchIn(question)

    fun select(question: MeetingWakeQuestion, rows: List<Utterance>, after: Long,
               accepted: (Utterance) -> Boolean): List<Utterance> =
        rows.asSequence().filter { row ->
            row.startSample >= maxOf(after, question.startSample - LOOKBACK) &&
                eligible(row, question.position.recording, question.position.streamEpoch, question.startSample) &&
                DiscussionAddress.question(row.rawText) == null && WakeQuestionSpeech.question(row.rawText) == null &&
                !requested(row.rawText) &&
                accepted(row)
        }.sortedByDescending { it.endSample }.take(3).toList().asReversed()

    fun eligible(row: Utterance, recording: String, epoch: String?, questionStart: Long) =
        row.recordingId == recording && row.epoch == epoch && row.final && !row.hidden && row.overrideText == null &&
            TranscriptReducer.hasAudioAnchor(row) && !row.sourceSpeaker.isNullOrBlank() &&
            row.endSample <= questionStart && row.startSample >= questionStart - LOOKBACK &&
            row.rawText.isNotBlank() && row.rawText.length <= 220 &&
            row.rawText.none { it.isISOControl() && it !in "\n\r\t" } &&
            WakeAnswerProtocol.destination(row.rawText) != WakeQuestionDestination.PRIVATE_HISTORY

    fun current(turn: MeetingAssistantTurn, row: (String) -> Utterance?, conflicted: (String) -> Boolean): Boolean =
        MeetingContextExcerpt.decode(turn.meetingContext).all { excerpt ->
            val source = row(excerpt.evidence.utterance) ?: return@all false
            eligible(source, turn.recordingId, turn.sourceEpoch, turn.startSample) &&
                !conflicted(source.id) && MeetingContextExcerpt.from(source) == excerpt
        }
}
