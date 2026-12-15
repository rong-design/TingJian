package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

/** The actual provider interval, before it was aligned to a transcript row. */
internal data class AlignedVoiceSpan(val start: Long, val end: Long) {
    fun supports(row: Utterance): Boolean {
        if (start < 0 || end - start < SpeakerAttributionPolicy.MIN_SAMPLES ||
            row.endSample - row.startSample < SpeakerAttributionPolicy.MIN_SAMPLES
        ) return false
        val overlap = minOf(end, row.endSample) - maxOf(start, row.startSample)
        return overlap > 0 && overlap.toDouble() / (end - start) >= 0.8 &&
            overlap.toDouble() / (row.endSample - row.startSample) >= 0.8
    }
}

internal data class HistorySpeakerDecision(
    val speaker: ConversationSpeaker?,
    val anonymousNumber: Int? = null,
    val inheritedFrom: List<String> = emptyList(),
    val simultaneousSpeech: Boolean = false,
    val containsOverlap: Boolean = false,
    val withheldByLocalReview: Boolean = false,
    val overlapsAssistantPlayback: Boolean = false,
    val supportedGroup: Boolean = false,
    val shortNeighbors: Pair<String,String>? = null,
    val legacyCloudName: Boolean = false,
    val automaticNameWithOverlap: Boolean = false,
)

internal object HistorySpeakerPolicy {
    enum class GroupEvidence {
        BLOCKED, NO_NAMED_TURN, CONFLICTING_NAMES, NO_ALIGNED_FILE_SPAN,
        ONE_ALIGNED_FILE_SPAN, OVERLAPPING_FILE_SPANS, MATCHED,
    }

    fun readAnchor(value: String?, assignmentRevision: Int, row: Utterance): AlignedVoiceSpan? {
        val fields = value?.split(':') ?: return null
        if (fields.size != 4 || fields[0].toIntOrNull() != assignmentRevision ||
            fields[1].toIntOrNull() != row.revision
        ) return null
        val start = fields[2].toLongOrNull() ?: return null
        val end = fields[3].toLongOrNull() ?: return null
        if (start < 0 || end <= start) return null
        return AlignedVoiceSpan(start, end).takeIf { it.supports(row) }
    }

    fun newAnchor(current: String?, assignmentRevision: Int, row: Utterance, direct: AlignedVoiceSpan): String? {
        if (!direct.supports(row)) return null
        val previous = readAnchor(current, assignmentRevision, row)
        // A later, tighter result may remove a spurious overlap without letting differently cut replays oscillate.
        if (previous != null && (direct == previous || direct.start < previous.start || direct.end > previous.end)) return null
        return "$assignmentRevision:${row.revision}:${direct.start}:${direct.end}"
    }

    fun recordedBreaks(gaps: List<CaptureGap>): Map<String, List<SampleRange>> {
        val byRecording = mutableMapOf<String, MutableList<SampleRange>>()
        fun add(recording: String, start: Long, end: Long) {
            byRecording.getOrPut(recording) { mutableListOf() }.add(SampleRange(start, end))
        }
        for (gap in gaps) {
            val before = gap.beforeSample?.takeIf { it >= 0 }
            val after = gap.afterSample?.takeIf { it >= 0 }
            val first = gap.beforeRecordingId
            val last = gap.afterRecordingId
            if (first != null && first == last && before != null && after != null) {
                add(first, minOf(before, after), maxOf(before, after))
            } else {
                if (first != null && before != null) add(first, before, before)
                if (last != null && after != null) add(last, after, after)
            }
        }
        return byRecording.mapValues { (_, ranges) -> Coverage.merge(ranges) }
    }

    /** A zero-width cut still splits continuity, without claiming any lost samples. */
    internal fun continuityStart(breaks: List<SampleRange>, start: Long, end: Long): Long? {
        val found = breaks.binarySearchBy(start) { it.end }
        val previous = if (found >= 0) found else -found - 2
        if (breaks.getOrNull(previous + 1)?.let { end > it.start } == true) return null
        return breaks.getOrNull(previous)?.end ?: 0
    }

    fun cluster(row: Utterance, breaks: List<SampleRange> = emptyList()): ConversationSpeaker.Cluster? {
        if (row.epoch.isBlank() || !SpeakerAttribution.automatic(row, false) ||
            !TranscriptReducer.hasAudioAnchor(row)
        ) return null
        val tag = row.sourceSpeaker?.toIntOrNull()?.takeIf { it in 0..9999 && it.toString() == row.sourceSpeaker }
            ?: return null
        val start = continuityStart(breaks, row.startSample, row.endSample) ?: return null
        return ConversationSpeaker.Cluster(row.recordingId, row.epoch, tag, start)
    }

    @JvmOverloads
    fun resolve(
        rows: List<Utterance>,
        people: Map<String, ConversationSpeaker.Person>,
        anchors: Map<String, AlignedVoiceSpan>,
        blocked: Set<String>,
        breaks: Map<String, List<SampleRange>> = emptyMap(),
        acoustic: Map<String, SpeakerOverlapFrames> = emptyMap(),
        manual: Set<String> = emptySet(),
        localWithheld: Set<String> = emptySet(),
        assistantPlayback: Set<String> = emptySet(),
        onGroupEvidence: ((GroupEvidence) -> Unit)? = null,
        trustSingleProviderGroups: Boolean = false,
        allowAdjacentShortInference: Boolean = true,
    ): Map<String, HistorySpeakerDecision> {
        val clusters = rows.mapNotNull { row ->
            if (row.id in assistantPlayback) null else cluster(row, breaks[row.recordingId].orEmpty())?.let { row.id to it }
        }.toMap()
        val overlapping = rows.filter { row ->
            row.final && !row.hidden && TranscriptReducer.hasAudioAnchor(row) &&
                acoustic[row.recordingId]?.intersects(row.startSample, row.endSample) == true
        }.mapTo(mutableSetOf()) { it.id }
        val groups = rows.filter { it.id in clusters }.groupBy { clusters.getValue(it.id) }
        // A provider tag is local to a continuous stream. Require repeated clean evidence
        // before exposing it as a recurring speaker group in the reading interface.
        val supported = if (trustSingleProviderGroups) groups.keys else groups.filterValues { group ->
            val clean = group.filter { it.id !in blocked && it.id !in localWithheld && it.id !in overlapping &&
                it.endSample - it.startSample >= SpeakerAttributionPolicy.MIN_SAMPLES }
            val first = clean.minByOrNull { it.endSample }
            first != null && clean.any { second -> second.id != first.id && second.startSample >= first.endSample }
        }.keys
        val matches = mutableMapOf<ConversationSpeaker.Cluster, Pair<ConversationSpeaker.Person, List<String>>>()
        for ((cluster, group) in groups) {
            val report = onGroupEvidence?.takeIf {
                group.any { it.id !in people && it.id !in blocked && it.id !in localWithheld && it.id !in overlapping }
            }
            if (group.any { it.id in blocked }) {
                report?.invoke(GroupEvidence.BLOCKED)
                continue
            }
            val distinctPeople = group.mapNotNull { people[it.id] }.distinct()
            val person = distinctPeople.singleOrNull()
            if (person == null) {
                report?.invoke(if (distinctPeople.isEmpty()) GroupEvidence.NO_NAMED_TURN else GroupEvidence.CONFLICTING_NAMES)
                continue
            }
            val direct = group.mapNotNull { row ->
                anchors[row.id]?.takeIf { people[row.id] == person && it.supports(row) &&
                    acoustic[row.recordingId]?.intersects(it.start, it.end) != true &&
                    continuityStart(breaks[row.recordingId].orEmpty(), it.start, it.end) == cluster.continuityStart }
                    ?.let { row.id to it }
            }
            val first = direct.minByOrNull { it.second.end }
            if (first == null) {
                report?.invoke(GroupEvidence.NO_ALIGNED_FILE_SPAN)
                continue
            }
            val second = direct.firstOrNull { it.second.start >= first.second.end }
            if (second == null) {
                report?.invoke(if (direct.size == 1) GroupEvidence.ONE_ALIGNED_FILE_SPAN else GroupEvidence.OVERLAPPING_FILE_SPANS)
                continue
            }
            matches[cluster] = person to listOf(first.first, second.first)
            report?.invoke(GroupEvidence.MATCHED)
        }
        val numbering = linkedMapOf<ConversationSpeaker, Int>()
        // A short reply can reuse a conversation-local number when both adjacent longer turns
        // independently established it. Short turns never establish a group or inherit a name.
        val shortGroups = mutableMapOf<String, ConversationSpeaker.Cluster>()
        val shortNeighbors = mutableMapOf<String,Pair<String,String>>()
        val anonymousGroups = supported.filterTo(mutableSetOf()) { group ->
            groups.getValue(group).none { it.id in people || it.id in manual || it.id in blocked || it.id in localWithheld }
        }
        if (allowAdjacentShortInference && anonymousGroups.isNotEmpty()) {
            val located = rows.filter { it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it) }
            for ((recording, turns) in located.groupBy { it.recordingId }) {
                val ordered = turns.sortedBy { it.startSample }
                var priorEnd = 0L
                for (i in 1 until ordered.lastIndex) {
                    val left = ordered[i-1]
                    val row = ordered[i]
                    val right = ordered[i+1]
                    val earlierOverlap = priorEnd > left.startSample
                    priorEnd = maxOf(priorEnd, left.endSample)
                    val group = clusters[left.id] ?: continue
                    if (group !in anonymousGroups || clusters[right.id] != group || row.epoch != group.epoch ||
                        row.sourceSpeaker != left.sourceSpeaker || row.endSample-row.startSample >= SpeakerAttributionPolicy.MIN_SAMPLES ||
                        row.id in people || row.id in manual || row.id in localWithheld || row.id in blocked ||
                        row.id in assistantPlayback || earlierOverlap ||
                        ordered.getOrNull(i+2)?.startSample?.let { it < right.endSample } == true ||
                        row.startSample-left.endSample !in 0L..16_000L || right.startSample-row.endSample !in 0L..16_000L ||
                        acoustic[recording]?.intersects(left.startSample,right.endSample) == true ||
                        continuityStart(breaks[recording].orEmpty(),left.startSample,right.endSample) != group.continuityStart) continue
                    shortGroups[row.id] = group
                    shortNeighbors[row.id] = left.id to right.id
                }
            }
        }
        val baseGroups = rows.mapNotNull { row ->
            if (!row.final || row.hidden || !TranscriptReducer.hasAudioAnchor(row) || row.id in assistantPlayback) null
            else {
                val group = clusters[row.id] ?: shortGroups[row.id] ?: ConversationSpeaker.Isolated(row.id)
                if (group in supported) numbering.getOrPut(group) { numbering.size + 1 }
                row.id to group
            }
        }.toMap()
        return rows.associate { row ->
            val cluster = clusters[row.id]
            val person = people[row.id]
            val inherited = cluster?.let(matches::get)
            val base = baseGroups[row.id]
            val withheld = row.id !in manual && (row.id in localWithheld ||
                acoustic[row.recordingId]?.contradictsSingleSpeaker(row.startSample, row.endSample) == true)
            val isolated = row.id in blocked || withheld
            val anonymous = if (base is ConversationSpeaker.Cluster && isolated) ConversationSpeaker.Isolated(row.id) else base
            // An isolated conflict never renumbers other groups.
            val reliableAnonymous = anonymous is ConversationSpeaker.Cluster && anonymous in supported && row.id !in overlapping
            val number = if (reliableAnonymous) numbering[anonymous] else null
            val hasOverlap = row.id in overlapping
            val mixed = hasOverlap && row.id !in manual &&
                continuityStart(breaks[row.recordingId].orEmpty(), row.startSample, row.endSample) != null &&
                acoustic[row.recordingId]?.coversUtterance(row.startSample, row.endSample) == true
            row.id to when {
                row.id in assistantPlayback && (person == null || row.id !in manual) ->
                    HistorySpeakerDecision(null, overlapsAssistantPlayback = true)
                person != null && !withheld -> HistorySpeakerDecision(person, containsOverlap = hasOverlap,
                    automaticNameWithOverlap = hasOverlap && row.id !in manual &&
                        acoustic[row.recordingId]?.hasSustainedOverlap(row.startSample, row.endSample) == true)
                mixed -> HistorySpeakerDecision(null, simultaneousSpeech = true, containsOverlap = true)
                inherited != null && !isolated && !hasOverlap -> HistorySpeakerDecision(inherited.first, inheritedFrom = inherited.second)
                else -> HistorySpeakerDecision(anonymous, number, containsOverlap = hasOverlap, withheldByLocalReview = withheld,
                    supportedGroup = reliableAnonymous, shortNeighbors = shortNeighbors[row.id])
            }
        }
    }

}
