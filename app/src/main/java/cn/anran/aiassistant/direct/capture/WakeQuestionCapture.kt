package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.cloud.ArkFailurePolicy
import cn.anran.aiassistant.direct.cloud.ProviderFailure
import cn.anran.aiassistant.direct.cloud.WakeQuestionDestination
import cn.anran.aiassistant.direct.cloud.WakeSearchSource
import cn.anran.aiassistant.direct.cloud.WakeSearchState
import cn.anran.aiassistant.direct.strategy.WakeReplyAudioState
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

internal class WakePresencePermit {
    private val allowed = AtomicBoolean(true)
    fun allowed(): Boolean = allowed.get()
    fun revoke() { allowed.set(false) }
}

/** Owns a short, memory-only copy of microphone audio while no conversation exists. */
internal class WakeQuestionCapture(private val preRollSeconds: Int) : AutoCloseable {
    private data class Frame(val through: Long, val samples: ShortArray, val voiced: Boolean, val raw: ShortArray?) {
        fun wipe() { samples.fill(0); raw?.fill(0) }
    }
    private data class Question(val start: Long, val afterWake: Long, val detectedThrough: Long,
                                val wakeStart: Long, val wakeEnd: Long,
                                val presence: WakePresencePermit = WakePresencePermit(), var prompted: Boolean = false)
    private val frames = ArrayDeque<Frame>()
    private var voiceStart: Long? = null
    private var lastVoice = 0L
    private var ordinaryQualified: Long? = null
    private var question: Question? = null
    private var discardSpeechUntilQuiet = false
    val interceptsOrdinaryVoice get() = question != null || discardSpeechUntilQuiet
    val listeningForQuestion get() = question != null

    sealed interface Decision {
        data object Waiting : Decision
        data class OpenConversation(val audio: ShortArray) : Decision
        data class Ask(val audio: ShortArray, val raw: ShortArray, val bridge: ShortArray,
                       val through: Long, val wakeStart: Long, val wakeEnd: Long) : Decision
        data class Acknowledge(val permit: WakePresencePermit) : Decision
    }

    init { require(preRollSeconds in 0..5) }

    fun accept(samples: ShortArray, through: Long, voiced: Boolean, match: PositionedWake?, qualified: Boolean,
               decodedThrough: Long, raw: ShortArray? = null, allowOrdinaryStart: Boolean = true): Decision {
        require(raw == null || raw.size == samples.size)
        val start = through - samples.size
        if (frames.lastOrNull()?.through?.let { it != start } == true) close()
        if (voiced) {
            if (voiceStart == null || start - lastVoice >= NEW_PHRASE_QUIET) voiceStart = start
            lastVoice = through
        }
        if (discardSpeechUntilQuiet) {
            if (voiced || through - lastVoice < END_QUIET) return Decision.Waiting
            discardSpeechUntilQuiet = false
        }
        frames.addLast(Frame(through, samples.copyOf(), voiced, raw?.copyOf()))
        val retention = when {
            !allowOrdinaryStart || ordinaryQualified != null -> CLASSIFICATION_RETENTION
            question != null || match != null -> CAPACITY
            else -> (preRollSeconds + 3) * SAMPLE_RATE
        }
        while (frames.first().through <= through - retention) frames.removeFirst().wipe()
        if (match != null && question == null) {
            startQuestion(match, through)
            if (discardSpeechUntilQuiet) return Decision.Waiting
        }
        question?.let { return advanceQuestion(it, through) }

        if (qualified && ordinaryQualified == null) ordinaryQualified = through
        val trigger = ordinaryQualified ?: return Decision.Waiting
        if (!allowOrdinaryStart) return Decision.Waiting
        val cutoff = minOf(voiceStart ?: trigger, trigger) + WAKE_WINDOW
        if (through < cutoff) return Decision.Waiting
        if (decodedThrough < cutoff) {
            if (through >= cutoff + LocalWakeDetector.MAX_BACKLOG_SAMPLES) discard(through)
            return Decision.Waiting
        }
        val earliest = frames.first().let { it.through - it.samples.size }
        val from = trigger - preRollSeconds * SAMPLE_RATE
        if (earliest > trigger || frames.none { it.voiced && it.through > from }) {
            close()
            return Decision.Waiting
        }
        val buffered = slice(from, through)
        close()
        return Decision.OpenConversation(buffered)
    }

    fun manualPreRoll(decodedThrough: Long, pending: PositionedWake?): ShortArray {
        val through = frames.lastOrNull()?.through ?: return ShortArray(0)
        if (pending != null || interceptsOrdinaryVoice) return ShortArray(0)
        val phraseStart = voiceStart
        if (phraseStart != null && decodedThrough < minOf(through, phraseStart + WAKE_WINDOW)) return ShortArray(0)
        return slice(through - preRollSeconds * SAMPLE_RATE, through)
    }

    private fun startQuestion(match: PositionedWake, through: Long) {
        if (match.through > through || through - match.through > LocalWakeDetector.MAX_BACKLOG_SAMPLES) return
        val earliest = frames.first().let { it.through - it.samples.size }
        val first = match.firstToken
        val last = match.lastToken
        if (first == null || last == null || first < earliest || first > last || last > match.through) {
            discard(through)
            return
        }
        question = Question((first - LEADING_CONTEXT).coerceAtLeast(earliest), last + WAKE_TAIL, match.through, first, last)
        ordinaryQualified = null
    }

    private fun advanceQuestion(active: Question, through: Long): Decision {
        var followingVoice = 0L
        var lastFollowingVoice = active.afterWake
        for (frame in frames) {
            if (frame.voiced && frame.through > active.afterWake) {
                followingVoice += minOf(frame.samples.size.toLong(), frame.through - active.afterWake)
                lastFollowingVoice = maxOf(lastFollowingVoice, frame.through)
            }
        }
        if (followingVoice > NEGLIGIBLE_WAKE_TAIL) active.presence.revoke()
        // A brief voiced hesitation after the wake word often precedes the question.
        val endQuiet = if (followingVoice < 8_000L) 22_400L else END_QUIET
        if (followingVoice >= MIN_QUESTION_VOICE && through - lastFollowingVoice >= endQuiet) {
            val retainedStart = maxOf(active.start, frames.first().let { it.through - it.samples.size })
            val clipEnd = minOf(through, lastFollowingVoice + END_PADDING)
            val audio = slice(retainedStart, clipEnd)
            val original = slice(retainedStart, clipEnd, original = true)
            val bridge = slice(clipEnd, through, original = true)
            close()
            return Decision.Ask(audio, original, bridge, through, active.wakeStart - retainedStart, active.wakeEnd - retainedStart)
        }
        val maxWait = if (followingVoice >= MIN_QUESTION_VOICE) QUESTION_WINDOW else EMPTY_WINDOW
        if (through - active.detectedThrough >= maxWait) {
            discard(through)
        } else if (!active.prompted && active.presence.allowed() &&
            through - maxOf(active.detectedThrough, lastFollowingVoice) >= PROMPT_QUIET) {
            active.prompted = true
            return Decision.Acknowledge(active.presence)
        }
        return Decision.Waiting
    }

    private fun discard(through: Long) {
        close()
        // An unlocated, long, or wake-only command never falls through to an ordinary recording.
        lastVoice = through
        discardSpeechUntilQuiet = true
    }

    private fun slice(requestedStart: Long, end: Long, original: Boolean = false): ShortArray {
        val start = maxOf(requestedStart, frames.first().let { it.through - it.samples.size })
        if (end <= start) return ShortArray(0)
        val result = ShortArray((end - start).toInt())
        for (frame in frames) {
            val frameStart = frame.through - frame.samples.size
            val from = maxOf(start, frameStart)
            val until = minOf(end, frame.through)
            if (until > from) {
                val source = if (original) frame.raw ?: frame.samples else frame.samples
                source.copyInto(result, (from - start).toInt(), (from - frameStart).toInt(), (until - frameStart).toInt())
            }
        }
        return result
    }

    override fun close() {
        frames.forEach(Frame::wipe)
        frames.clear()
        voiceStart = null
        lastVoice = 0
        ordinaryQualified = null
        question?.presence?.revoke()
        question = null
        discardSpeechUntilQuiet = false
    }

    companion object {
        private const val SAMPLE_RATE = 16_000L
        private const val CAPACITY = SAMPLE_RATE * 16
        private const val CLASSIFICATION_RETENTION = SAMPLE_RATE * 30
        internal const val NEW_PHRASE_QUIET = 8_000L
        private const val WAKE_WINDOW = 38_400L
        private const val LEADING_CONTEXT = 1_280L
        private const val WAKE_TAIL = 2_560L
        private const val MIN_QUESTION_VOICE = 3_200L
        private const val NEGLIGIBLE_WAKE_TAIL = 1_280L
        private const val PROMPT_QUIET = 9_600L
        private const val END_QUIET = 11_200L
        private const val END_PADDING = 1_600L
        private const val EMPTY_WINDOW = SAMPLE_RATE * 5
        private const val QUESTION_WINDOW = SAMPLE_RATE * 12
    }
}

internal data class WakeQuestionView(
    val request: String,
    val text: String? = null,
    val destination: WakeQuestionDestination? = null,
    val answer: String? = null,
    val failed: Boolean = false,
    val textConsentRequired: Boolean = false,
    val audio: WakeReplyAudioState? = null,
    val searchSources: List<WakeSearchSource> = emptyList(),
    val searchedAt: Long? = null,
    val search: WakeSearchState? = null,
    val history: WakeHistoryState? = null,
    val historyCollection: WakeHistoryCollection? = null,
    val historySources: List<WakeHistorySource> = emptyList(),
    val logicalId: String? = null,
    val failureReason: WakeAnswerFailure? = null,
) {
    fun failedAnswer(error: Exception): WakeQuestionView {
        if (error is CancellationException) throw error
        val reason = when ((error as? ProviderFailure)?.code) {
            ArkFailurePolicy.USAGE_LIMIT -> WakeAnswerFailure.USAGE_LIMIT
            "ARK_HTTP_429_NO_AUTORETRY" -> WakeAnswerFailure.OTHER_429
            else -> null
        }
        val searchState = WakeSearchState.UNVERIFIED.takeIf { reason == null && destination == WakeQuestionDestination.LIVE_SEARCH }
        return copy(failed = true, failureReason = reason, search = searchState)
    }
}

internal enum class WakeAnswerFailure(val notice: String) {
    USAGE_LIMIT("当前方舟模型或接入点已达到用量上限。请核对额度，恢复后可重新唤醒小听。"),
    OTHER_429("方舟暂时限制了这次请求，可稍后重新唤醒小听。")
}
