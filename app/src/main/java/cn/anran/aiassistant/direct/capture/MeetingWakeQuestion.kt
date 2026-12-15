package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.cloud.WakeQuestionSpeech
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.AssistantSourceEvidence

internal data class MeetingWakeQuestion(val position: MeetingWakeAnchor.Position, val text: String, val utterance: String,
                                        val revision: Int, val startSample: Long, val endSample: Long) {
    fun matchesSource(expected: AssistantSourceEvidence) =
        expected == AssistantSourceEvidence(position.recording, utterance, revision) &&
            startSample == position.start && endSample == position.end

    fun replied(answer: String, time: Long, context: List<AssistantSourceEvidence> = emptyList(), continuation: String? = null) =
        MeetingAssistantTurn(utterance, position.logical, position.recording,
        checkNotNull(position.streamEpoch), revision, startSample, endSample, position.start, position.end, text, answer, time,
        sourceKind = position.origin.name, contextSources = AssistantSourceEvidence.encode(context), continuationSource = continuation)
}

internal object MeetingWakeQuestionResolver {
    const val LEADING_ALLOWED = 12_000L
    const val TIMING_TOLERANCE = 3_200L

    /** Only a positioned, final excerpt of the existing ASR may become an in-meeting question. */
    fun resolve(position: MeetingWakeAnchor.Position, rows: List<Utterance>): MeetingWakeQuestion? {
        val epoch = position.streamEpoch ?: return null
        val candidates = rows.filter { row ->
            row.final && !row.hidden && row.overrideText == null && row.recordingId == position.recording &&
                row.epoch == epoch && TranscriptReducer.hasAudioAnchor(row) &&
                row.startSample in (position.start - LEADING_ALLOWED)..(position.start + TIMING_TOLERANCE) &&
                row.endSample >= position.end - TIMING_TOLERANCE
        }.mapNotNull { row ->
            val text = when (position.origin) {
                MeetingQuestionOrigin.KEYWORD -> WakeQuestionSpeech.question(row.rawText)
                MeetingQuestionOrigin.NAMED -> DiscussionAddress.question(row.rawText)
                MeetingQuestionOrigin.CONTEXTUAL -> DiscussionAddress.followUp(row.rawText)
            }
            text?.let {
                MeetingWakeQuestion(position, it, row.id, row.revision, row.startSample, row.endSample)
            }
        }
        return candidates.singleOrNull()
    }

    fun current(expected: MeetingWakeQuestion, rows: List<Utterance>): Boolean = resolve(expected.position, rows) == expected

    fun hasCurrentSource(turn: MeetingAssistantTurn, rows: List<Utterance>): Boolean {
        val position = MeetingWakeAnchor.Position(turn.recordingId, turn.logicalId,
            turn.wakeStartSample, turn.wakeEndSample, streamEpoch = turn.sourceEpoch, origin = MeetingQuestionOrigin.valueOf(turn.sourceKind))
        val question = resolve(position, rows) ?: return false
        return question.utterance == turn.sourceId && question.revision == turn.sourceRevision &&
            question.startSample == turn.startSample && question.endSample == turn.endSample && question.text == turn.question
    }
}
