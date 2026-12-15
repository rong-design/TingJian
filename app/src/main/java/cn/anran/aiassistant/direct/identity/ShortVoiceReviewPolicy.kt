package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.VoiceSample
import kotlin.math.sqrt

internal object ShortVoiceReviewPolicy {
    private const val SECOND = 16_000L
    private const val REFERENCE = 3 * SECOND
    private const val COHESION = .50
    private const val FLOOR = .50
    private const val MARGIN = .10
    const val MAX_PROBES = 48

    fun registeredWindows(samples: Long): List<SampleRange> =
        if (samples < 9 * SECOND) emptyList()
        else listOf(SampleRange(SECOND, 4 * SECOND), SampleRange(samples - 4 * SECOND, samples - SECOND))

    fun isShortRegistration(samples: Long): Boolean = samples in (5 * SECOND) until (9 * SECOND)

    fun canPairRegistrations(first: VoiceSample, second: VoiceSample): Boolean =
        first.id != second.id && first.personId == second.personId && first.pcmHash != second.pcmHash &&
            first.generation == second.generation && first.consentVersion == second.consentVersion &&
            first.voiceConfigId == second.voiceConfigId &&
            isShortRegistration(first.endSample - first.startSample) && isShortRegistration(second.endSample - second.startSample) &&
            (first.recordingId != second.recordingId ||
                first.endSample <= second.startSample || second.endSample <= first.startSample)

    fun anchorPair(spans: List<SampleRange>): List<SampleRange> {
        val long = spans.filter { it.end - it.start >= 4 * SECOND }.sortedBy { it.start }
        for (first in long) {
            val index = long.binarySearchBy(first.end + 15 * SECOND) { it.start }
            val second = long.getOrNull(if (index >= 0) index else -index - 1)
            if (second != null) return listOf(first, second)
        }
        return emptyList()
    }

    fun center(range: SampleRange): SampleRange {
        val start = range.start + (range.end - range.start - REFERENCE) / 2
        return SampleRange(start, start + REFERENCE)
    }

    fun canProbe(range: SampleRange, anchors: List<SampleRange>): Boolean =
        range.end - range.start in SECOND..2 * SECOND && anchors.all { anchor ->
            val middle = center(anchor)
            (range.end <= anchor.start || range.start >= anchor.end) &&
                (range.end + SECOND / 2 <= middle.start || range.start >= middle.end + SECOND / 2)
        }

    internal data class Embedding(val eres: FloatArray, val camp: FloatArray)
    internal data class References(val first: Embedding, val second: Embedding, val mean: Embedding)

    fun normalized(values: FloatArray): FloatArray? {
        val length = sqrt(dot(values, values))
        if (!length.isFinite() || length <= 0) return null
        return FloatArray(values.size) { (values[it] / length).toFloat() }
    }

    fun references(first: Embedding, second: Embedding): References? {
        fun mean(left: FloatArray, right: FloatArray): FloatArray? =
            normalized(FloatArray(left.size) { left[it] + right[it] })
        return References(first, second, Embedding(
            mean(first.eres, second.eres) ?: return null,
            mean(first.camp, second.camp) ?: return null,
        ))
    }

    fun pairedRegistration(first: Embedding, second: Embedding): References? =
        references(first, second)?.takeIf(::cohesive)

    /** Correlated file labels alone can never authorize withdrawing a name. */
    fun shouldWithhold(
        probe: Embedding,
        claimed: References,
        other: References,
        claimedContext: References,
        otherContext: References,
    ): Boolean {
        val es = probe.eres
        val cp = probe.camp
        val registeredWinner = dot(es, other.mean.eres)
        if (registeredWinner < FLOOR || registeredWinner - dot(es, claimed.mean.eres) < MARGIN ||
            dot(cp, other.mean.camp) <= dot(cp, claimed.mean.camp)
        ) return false
        if (!cohesive(claimedContext) || !cohesive(otherContext) || dot(es, otherContext.mean.eres) < FLOOR) return false
        return minOf(dot(es, otherContext.first.eres), dot(es, otherContext.second.eres)) >=
            maxOf(dot(es, claimedContext.first.eres), dot(es, claimedContext.second.eres)) + MARGIN &&
            minOf(dot(cp, otherContext.first.camp), dot(cp, otherContext.second.camp)) >
            maxOf(dot(cp, claimedContext.first.camp), dot(cp, claimedContext.second.camp))
    }

    /** With one claimed anchor, also authenticate every context against both independent registrations. */
    fun shouldWithholdWithSingleClaimedAnchor(
        probe: Embedding,
        claimed: References,
        other: References,
        claimedAnchor: Embedding,
        otherContext: References,
    ): Boolean = prefers(probe, other.mean, claimed.mean) &&
        !prefers(probe, claimed.first, other.first) && !prefers(probe, claimed.second, other.second) &&
        cohesive(otherContext) && prefers(claimedAnchor, claimed.mean, other.mean) &&
        prefers(otherContext.first, other.mean, claimed.mean) && prefers(otherContext.second, other.mean, claimed.mean) &&
        prefers(probe, otherContext.mean, claimedAnchor) &&
        leads(probe, otherContext.first, claimedAnchor) && leads(probe, otherContext.second, claimedAnchor)

    private fun prefers(probe: Embedding, expected: Embedding, alternative: Embedding): Boolean =
        dot(probe.eres, expected.eres) >= FLOOR && leads(probe, expected, alternative)

    private fun leads(probe: Embedding, expected: Embedding, alternative: Embedding): Boolean =
        dot(probe.eres, expected.eres) - dot(probe.eres, alternative.eres) >= MARGIN &&
            dot(probe.camp, expected.camp) > dot(probe.camp, alternative.camp)

    private fun cohesive(ref: References): Boolean =
        dot(ref.first.eres, ref.second.eres) >= COHESION && dot(ref.first.camp, ref.second.camp) >= COHESION

    private fun dot(left: FloatArray, right: FloatArray): Double {
        require(left.size == right.size)
        var score = 0.0
        for (index in left.indices) score += left[index].toDouble() * right[index]
        return score
    }
}
