package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.cloud.WakeAnswerProtocol
import cn.anran.aiassistant.direct.cloud.WakeQuestionDestination
import cn.anran.aiassistant.direct.data.AssistantSourceEvidence
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance

internal data class DiscussionExchange(val turn: MeetingAssistantTurn, val modelQuestion: String,
                                       val inheritedSources: List<MeetingAssistantTurn> = emptyList())

internal fun List<DiscussionExchange>.discussionSources(): List<MeetingAssistantTurn> =
    flatMap { listOf(it.turn) + it.inheritedSources }.distinctBy { it.sourceId to it.sourceRevision }

internal data class DiscussionContinuation(val previous: AssistantSourceEvidence, val epoch: String,
    val speaker: String, val playedThrough: Long) {
    fun accepts(row: Utterance): Boolean =
        row.recordingId == previous.recording && row.epoch == epoch && row.sourceSpeaker == speaker &&
            row.startSample - playedThrough in 8_000..480_000L && DiscussionAddress.followUp(row.rawText) != null

    fun isUninterrupted(intervening: List<Utterance>, question: Utterance): Boolean =
        intervening.none { it.id != question.id && it.endSample > playedThrough && it.startSample < question.startSample &&
            it.endSample > it.startSample &&
            it.final && !it.hidden && (it.epoch != epoch || it.sourceSpeaker != speaker) }

    companion object {
        fun from(turn: MeetingAssistantTurn, row: Utterance): DiscussionContinuation? {
            val playedThrough = turn.playbackUntil?.takeIf { turn.delivery == "SENT" } ?: return null
            val speaker = row.sourceSpeaker?.takeIf(String::isNotBlank) ?: return null
            if (row.id != turn.sourceId || row.revision != turn.sourceRevision || row.epoch != turn.sourceEpoch ||
                row.recordingId != turn.recordingId || !row.final || row.hidden || row.overrideText != null) return null
            return DiscussionContinuation(turn.sourceEvidence, turn.sourceEpoch, speaker, playedThrough)
        }
    }
}

internal fun MeetingAssistantTurn.hasCurrentContinuation(
    reply: (String) -> MeetingAssistantTurn?, source: (String) -> Utterance?,
    rows: (start: Long, end: Long) -> List<Utterance>,
): Boolean {
    val prior = continuationSource?.let(reply) ?: return continuationSource == null
    if (prior.logicalId != logicalId || prior.sourceEvidence !in AssistantSourceEvidence.decode(contextSources)) return false
    val basis = DiscussionContinuation.from(prior, source(prior.sourceId) ?: return false) ?: return false
    val question = source(sourceId) ?: return false
    return basis.accepts(question) && basis.isUninterrupted(rows(basis.playedThrough, question.startSample), question)
}

/** Retains a few explicitly addressed exchanges within an active meeting and provider configuration. */
internal class MeetingDiscussion(val opening: MeetingWakeQuestion, private val generation: Long, val standalone: Boolean = false) {
    val logical get() = opening.position.logical
    private val exchanges = ArrayDeque<DiscussionExchange>()
    private var providerStamp: String? = null
    private class PlaybackProtection {
        val windows = ArrayDeque<SampleRange>()
        var namedThrough = 0L
    }
    private val playbackByRecording = linkedMapOf<String, PlaybackProtection>()
    private var continuation: DiscussionContinuation? = null

    @Synchronized fun previous(stamp: String): List<DiscussionExchange> =
        if (stamp == providerStamp) exchanges.toList() else emptyList()

    fun currentContext(stamp: String, valid: (MeetingAssistantTurn) -> Boolean): List<DiscussionExchange> {
        val selected = previous(stamp).filter { exchange -> listOf(exchange).discussionSources().all(valid) }
        val recent = mutableListOf<DiscussionExchange>()
        for (exchange in selected.asReversed()) {
            if ((recent + exchange).discussionSources().size >= 16) break
            recent.add(exchange)
        }
        return recent.asReversed()
    }

    @Synchronized fun clearContext() {
        exchanges.clear()
        providerStamp = null
        continuation = null
    }

    @Synchronized fun remember(stamp: String, exchange: DiscussionExchange) {
        if (stamp != providerStamp) {
            exchanges.clear()
            providerStamp = stamp
            continuation = null
        }
        if (exchanges.any { it.turn.sourceId == exchange.turn.sourceId }) return
        exchanges.addLast(exchange)
        if (exchanges.size > 4) exchanges.removeFirst()
    }

    fun applies(logical: String?, generation: Long) = logical == this.logical && generation == this.generation

    // Named candidates are accepted only from the currently recording part of this logical conversation.
    fun followsOpening(recording: String, start: Long): Boolean =
        recording != opening.position.recording || start >= opening.endSample

    @Synchronized fun played(recording: String, through: Long, from: Long) {
        require(from in 0..through)
        val protection = playbackProtection(recording)
        val playbackWindows = protection.windows
        val previous = playbackWindows.lastOrNull()
        var window = SampleRange(from, through + 8_000)
        if (previous != null && window.start <= previous.end && previous.start <= window.end) {
            playbackWindows.removeLast()
            window = SampleRange(minOf(previous.start, window.start), maxOf(previous.end, window.end))
        }
        playbackWindows.add(window)
        protection.namedThrough = maxOf(protection.namedThrough, window.end)
        while (playbackWindows.firstOrNull()?.end?.let { it <= through - MeetingContextPolicy.LOOKBACK } == true)
            playbackWindows.removeFirst()
    }

    @Synchronized fun unlocatedPlayback(recording: String, through: Long) {
        require(through >= 0)
        val protection = playbackProtection(recording)
        protection.namedThrough = maxOf(protection.namedThrough, through + 8_000)
    }

    private fun playbackProtection(recording: String): PlaybackProtection {
        val protection = playbackByRecording.getOrPut(recording) { PlaybackProtection() }
        if (playbackByRecording.size > 4) playbackByRecording.remove(playbackByRecording.keys.first())
        return protection
    }

    @Synchronized fun outsidePlayback(recording: String, start: Long): Boolean =
        start >= (playbackByRecording[recording]?.namedThrough ?: 0)

    @Synchronized fun excerptOutsidePlayback(recording: String, start: Long, end: Long): Boolean =
        playbackByRecording[recording]?.windows?.none { it.start < end && start < it.end } ?: true

    @Synchronized fun setContinuation(value: DiscussionContinuation?) {
        continuation = value
    }

    @Synchronized fun continuationFor(row: Utterance): DiscussionContinuation? = continuation?.takeIf { it.accepts(row) }
}

internal object MeetingDiscussionWording {
    private val open = Regex("^(?:我(?:有(?:个|一个)想法[，,、\\s]*)?想(?:和你|跟你)?(?:聊一聊|聊聊|讨论一下)|(?:咱们|我们)(?:一起|来)?(?:聊一聊|聊聊|讨论一下))")
    private val close = Regex("^(?:(?:咱们|我们)?(?:先|就)?聊到(?:这里|这儿|这)|先结束(?:这一轮)?讨论|结束讨论|退出讨论|停止讨论|讨论结束)[。！？!?\\s]*$")

    fun starts(question: String): Boolean = open.containsMatchIn(question.trimStart())
    fun ends(question: String): Boolean = close.matches(question.trim())

    fun firstTopic(question: String): String? {
        val phrase = question.trimStart()
        val prefix = open.find(phrase) ?: return null
        val topic = phrase.substring(prefix.range.last + 1).trimStart(' ', '，', ',', '、', '：', ':', '。')
        return topic.takeIf { it.length in 2..400 && WakeAnswerProtocol.destination(it) == WakeQuestionDestination.DIRECT }
    }
}
