package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

/** A short turn may join a local group only when both independent neighboring turns support it. */
internal object ShortAnonymousTurns {
    private const val MIN_SAMPLES = 12_000L
    private const val MAX_SAMPLES = 32_000L
    private const val MAX_GAP = 16_000L
    private const val SIMILARITY = .65

    data class Probe(val short: Utterance, val before: Utterance, val after: Utterance) {
        val ranges get() = listOf(crop(before), SampleRange(short.startSample, short.endSample), crop(after))

        private fun crop(turn: Utterance): SampleRange {
            val length = minOf(48_000L, turn.endSample - turn.startSample)
            val start = turn.startSample + (turn.endSample - turn.startSample - length) / 2
            return SampleRange(start, start + length)
        }
    }

    fun probes(rows: List<Utterance>, limit: Long, breaks: List<SampleRange>,
               overlap: SpeakerOverlapFrames?): List<Probe> {
        val ordered = rows.filter { it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it) }
            .sortedWith(compareBy({ it.startSample }, { it.endSample }, { it.id }))
        val providerGroups = ordered.mapNotNull { turn ->
            val tag = turn.sourceSpeaker?.toIntOrNull()?.takeIf { it in 0..9999 && it.toString() == turn.sourceSpeaker }
                ?: return@mapNotNull null
            val start = HistorySpeakerPolicy.continuityStart(breaks, turn.startSample, turn.endSample)
                ?: return@mapNotNull null
            turn.id to ConversationSpeaker.Cluster(turn.recordingId, turn.epoch, tag, start)
        }.toMap()
        val tagCounts = providerGroups.values.groupingBy { it }.eachCount()
        var earlierEnd = 0L
        return buildList {
            for (index in 1 until ordered.lastIndex) {
                val left = ordered[index - 1]
                val row = ordered[index]
                val right = ordered[index + 1]
                val previousEnd = earlierEnd
                earlierEnd = maxOf(earlierEnd, left.endSample)
                if (row.endSample - row.startSample !in MIN_SAMPLES..MAX_SAMPLES ||
                    left.endSample - left.startSample < MAX_SAMPLES || right.endSample - right.startSample < MAX_SAMPLES ||
                    right.endSample > limit || previousEnd > left.startSample ||
                    ordered.getOrNull(index + 2)?.startSample?.let { it < right.endSample } == true ||
                    row.startSample - left.endSample !in 0L..MAX_GAP ||
                    right.startSample - row.endSample !in 0L..MAX_GAP ||
                    row.epoch != left.epoch || row.epoch != right.epoch ||
                    HistorySpeakerPolicy.continuityStart(breaks, left.startSample, right.endSample) == null ||
                    overlap?.let {
                        SpeakerOverlapFrames.frameAtOrAfter(right.endSample) > it.observed ||
                            it.intersects(left.startSample, right.endSample)
                    } == true
                ) continue
                val group = HistorySpeakerPolicy.cluster(left, breaks) ?: continue
                val shortGroup = providerGroups[row.id]
                if (shortGroup != null && shortGroup != group && tagCounts.getValue(shortGroup) > 1) continue
                if (HistorySpeakerPolicy.cluster(right, breaks) == group) add(Probe(row, left, right))
            }
        }
    }

    fun eligible(probe: Probe, decisions: Map<String, HistorySpeakerDecision>, protected: Set<String>): Boolean {
        if (probe.short.id in protected || probe.before.id in protected || probe.after.id in protected) return false
        val current = decisions[probe.short.id] ?: return false
        val left = decisions[probe.before.id] ?: return false
        val right = decisions[probe.after.id] ?: return false
        return current.speaker != null && current.speaker !is ConversationSpeaker.Person && !current.supportedGroup &&
            !current.simultaneousSpeech && !current.containsOverlap && !current.overlapsAssistantPlayback &&
            !current.withheldByLocalReview && left.speaker is ConversationSpeaker.Cluster && left.supportedGroup &&
            !left.containsOverlap && !right.containsOverlap && !left.withheldByLocalReview && !right.withheldByLocalReview &&
            right.supportedGroup && right.speaker == left.speaker && left.anonymousNumber != null
    }

    fun matches(probe: Probe, embedding: (SampleRange) -> ShortVoiceReviewPolicy.Embedding?): Boolean {
        val (before, short, after) = probe.ranges.map { embedding(it) ?: return false }
        fun matches(a: ShortVoiceReviewPolicy.Embedding, b: ShortVoiceReviewPolicy.Embedding) =
            StreamVoiceReviewPolicy.cosine(a.eres, b.eres) >= SIMILARITY &&
                StreamVoiceReviewPolicy.cosine(a.camp, b.camp) >= SIMILARITY
        return matches(before, after) && matches(before, short) && matches(after, short)
    }

    fun project(probes: List<Probe>, base: Map<String, HistorySpeakerDecision>, protected: Set<String>,
                verified: (Probe) -> Boolean): Map<String, HistorySpeakerDecision> {
        val links = probes.filter { eligible(it, base, protected) && verified(it) }
        if (links.isEmpty()) return base
        return base.toMutableMap().apply {
            for (probe in links) {
                val anchor = base.getValue(probe.before.id)
                put(probe.short.id, base.getValue(probe.short.id).copy(
                    speaker = anchor.speaker, anonymousNumber = anchor.anonymousNumber, supportedGroup = true,
                    shortNeighbors = probe.before.id to probe.after.id,
                ))
            }
        }
    }
}
