package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

/** All bank indices are local to one logical conversation and one ordered plan. */
internal object AnonymousGroupPolicy {
    data class Bank(val epoch: String, val cut: Long, val start: Long, val end: Long, val ranges: Map<Int, List<SampleRange>>,
                    val recording: String, val section: Int = 0, val followsRotation: Boolean = false,
                    val soleObservedTag: Int? = null)
    data class Slot(val bank: Int, val tag: Int)
    data class Signature(val examples: List<ShortVoiceReviewPolicy.Embedding>, val center: ShortVoiceReviewPolicy.Embedding)

    fun sealedTurns(rows: List<Utterance>, samples: Long) =
        rows.filter { it.startSample >= 0 && it.startSample < it.endSample && it.endSample <= samples }

    @JvmOverloads
    fun banks(rows: List<Utterance>, breaks: List<SampleRange>, overlap: SpeakerOverlapFrames?,
              observedRows: List<Utterance> = rows): List<Bank> {
        // Count all visible final labels, including short or unanchored turns discarded by crop selection.
        val soleTags = observedRows.filter { it.final && !it.hidden }.groupBy { it.epoch }.mapValues { (_, members) ->
            val raw = members.first().sourceSpeaker
            raw?.toIntOrNull()?.takeIf { number ->
                number in 0..9999 && number.toString() == raw && members.all {
                    it.sourceSpeaker == raw && overlap?.intersects(it.startSample, it.endSample) != true
                }
            }
        }
        val turns = rows.filter { it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it) }
            .sortedWith(compareBy({ it.startSample }, { it.endSample }, { it.id }))
        val epochs = linkedMapOf<Pair<String, Long>, MutableList<Utterance>>()
        val clean = mutableSetOf<String>()
        var previousEnd = 0L
        for ((index, row) in turns.withIndex()) {
            val cut = HistorySpeakerPolicy.continuityStart(breaks, row.startSample, row.endSample)
            if (cut != null) {
                epochs.getOrPut(row.epoch to cut) { mutableListOf() }.add(row)
                val next = turns.getOrNull(index + 1)
                if (row.endSample - row.startSample >= 32_000 && row.startSample >= previousEnd &&
                    (next == null || next.startSample >= row.endSample) &&
                    overlap?.intersects(row.startSample, row.endSample) != true
                ) clean.add(row.id)
            }
            previousEnd = maxOf(previousEnd, row.endSample)
        }
        return epochs.map { (stream, members) ->
            val choices = members.filter { it.id in clean }.groupBy { it.sourceSpeaker }.mapNotNull { (raw, turns) ->
                val tag = raw?.toIntOrNull()?.takeIf { it in 0..9999 && it.toString() == raw } ?: return@mapNotNull null
                val selected = mutableListOf<SampleRange>()
                val longest = turns.sortedWith(compareByDescending<Utterance> { it.endSample - it.startSample }.thenBy { it.startSample })
                for (row in longest) {
                    if (selected.any { row.startSample < it.end + 16_000 && it.start < row.endSample + 16_000 }) continue
                    selected += SampleRange(row.startSample, row.endSample)
                    if (selected.size == 6) break
                }
                if (selected.size < 2) null else tag to selected.map { range ->
                    val length = minOf(64_000L, range.end - range.start)
                    val from = range.start + (range.end - range.start - length) / 2
                    SampleRange(from, from + length)
                }
            }.toMap().toSortedMap()
            Bank(stream.first, stream.second, members.first().startSample, members.maxOf { it.endSample }, choices,
                members.first().recordingId, soleObservedTag = soleTags[stream.first])
        }.sortedWith(compareBy({ it.cut }, { it.start }, { it.end }, { it.epoch }))
    }

    fun signature(points: List<ShortVoiceReviewPolicy.Embedding>): Signature? {
        if (points.size < 2) return null
        fun center(vectors: List<FloatArray>): FloatArray? {
            val sum = FloatArray(vectors.first().size)
            for (v in vectors) for (i in sum.indices) sum[i] += v[i]
            return ShortVoiceReviewPolicy.normalized(sum)
        }
        val eres = center(points.map { it.eres }) ?: return null
        val camp = center(points.map { it.camp }) ?: return null
        return Signature(points, ShortVoiceReviewPolicy.Embedding(eres, camp))
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var score = 0.0
        for (i in a.indices) score += a[i].toDouble() * b[i]
        return score
    }

    private fun supported(left: Signature, right: Signature): Boolean {
        val support = mutableListOf<Pair<Int, Int>>()
        for ((i, x) in left.examples.withIndex()) for ((j, y) in right.examples.withIndex()) {
            if (dot(x.eres, y.eres) >= .45 && dot(x.camp, y.camp) >= .45) {
                if (support.any { (a, b) -> a != i && b != j }) return true
                support.add(i to j)
            }
        }
        return false
    }

    /** With no competing speaker, require three independent pairs in addition to agreement on both centers. */
    private fun singleMatch(left: Signature, right: Signature): Boolean {
        if (left.examples.size < 3 || right.examples.size < 3 ||
            dot(left.center.eres, right.center.eres) < .65 || dot(left.center.camp, right.center.camp) < .65) return false
        val edges = left.examples.map { a ->
            right.examples.indices.filter { j ->
                val b = right.examples[j]
                dot(a.eres, b.eres) >= .55 && dot(a.camp, b.camp) >= .55
            }
        }
        val owner = IntArray(right.examples.size) { -1 }
        fun assign(i: Int, tried: BooleanArray): Boolean {
            for (j in edges[i]) {
                if (tried[j]) continue
                tried[j] = true
                if (owner[j] == -1 || assign(owner[j], tried)) {
                    owner[j] = i
                    return true
                }
            }
            return false
        }
        var pairs = 0
        for (i in edges.indices) if (assign(i, BooleanArray(owner.size)) && ++pairs == 3) return true
        return false
    }

    fun comparable(left: Bank, right: Bank): Boolean {
        if (!neighbors(left, right)) return false
        if (left.ranges.size >= 2 && right.ranges.size >= 2) return true
        return verifiedSolo(left) && verifiedSolo(right)
    }

    private fun verifiedSolo(bank: Bank): Boolean = bank.soleObservedTag?.let { tag ->
        bank.ranges.size == 1 && bank.ranges[tag].orEmpty().size >= 3
    } == true

    /** Root confirmation also uses the source banks, even when the original and latest files are not adjacent. */
    fun match(leftBank: Bank, rightBank: Bank, left: Map<Int, Signature>, right: Map<Int, Signature>): Map<Int, Int> {
        if (leftBank.section != rightBank.section || left.keys != leftBank.ranges.keys || right.keys != rightBank.ranges.keys) return emptyMap()
        if (verifiedSolo(leftBank) && verifiedSolo(rightBank)) {
            val a = left.entries.single()
            val b = right.entries.single()
            return if (singleMatch(a.value, b.value)) mapOf(b.key to a.key) else emptyMap()
        }
        return match(left, right)
    }

    /** Without source-bank metadata only competitive scores from at least two voices on each side are usable. */
    fun match(left: Map<Int, Signature>, right: Map<Int, Signature>): Map<Int, Int> {
        if (left.size < 2 || right.size < 2) return emptyMap()
        data class Score(val a: Int, val b: Int, val eres: Double, val camp: Double)
        val scores = left.flatMap { (a, x) -> right.map { (b, y) ->
            Score(a, b, dot(x.center.eres, y.center.eres), dot(x.center.camp, y.center.camp))
        } }
        fun winner(options: List<Score>): Score? {
            val best = options.maxBy { it.eres }
            return best.takeIf { best.eres >= .45 && options.none { rival ->
                rival !== best && (best.eres - rival.eres < .10 || best.camp <= rival.camp)
            } }
        }
        val winners = scores.groupBy { it.a }.values.mapNotNull(::winner).toSet()
        return scores.groupBy { it.b }.values.mapNotNull(::winner)
            .filter { it in winners && supported(left.getValue(it.a), right.getValue(it.b)) }
            .associate { it.b to it.a }
    }

    fun neighbors(previous: Bank, next: Bank): Boolean {
        if (previous.section != next.section) return false
        return if (previous.recording == next.recording)
            previous.cut == next.cut && previous.epoch != next.epoch && previous.end <= next.start
        else next.followsRotation
    }

    /** Every additional link must independently agree with the original group's audio, not just its neighbor. */
    fun extend(index: Int, banks: List<Bank>, aliases: MutableMap<Slot, Slot>, matchBanks: (Int, Int) -> Map<Int, Int>) {
        val previous = banks[index - 1]
        val incoming = banks[index]
        if (!comparable(previous, incoming)) return
        val confirmations = mutableMapOf<Int, Map<Int, Int>>()
        for ((childTag, oldTag) in matchBanks(index - 1, index)) {
            val parent = Slot(index - 1, oldTag)
            val root = aliases[parent] ?: parent
            if (root != parent && confirmations.getOrPut(root.bank) { matchBanks(root.bank, index) }[childTag] != root.tag) continue
            aliases[Slot(index, childTag)] = root
        }
    }

    /** Use aliases only for currently supported anonymous groups. A named or protected member excludes its group. */
    @JvmOverloads
    fun project(rows: List<Utterance>, breaks: Map<String, List<SampleRange>>, banks: List<Bank>,
                aliases: Map<Slot, Slot>, protected: Set<String>, decisions: MutableMap<String, HistorySpeakerDecision>,
                throughSample: Long? = null, limitedRecording: String? = null) {
        if (aliases.isEmpty()) return
        val veto = mutableSetOf<ConversationSpeaker.Cluster>()
        val numbers = mutableMapOf<ConversationSpeaker.Cluster, Int>()
        val established = mutableSetOf<Pair<ConversationSpeaker.Cluster,ConversationSpeaker.Cluster>>()
        for (row in rows) {
            val result = decisions[row.id] ?: continue
            if (row.id in protected || result.speaker is ConversationSpeaker.Person || result.withheldByLocalReview) {
                val cut = HistorySpeakerPolicy.continuityStart(breaks[row.recordingId].orEmpty(), row.startSample, row.endSample) ?: continue
                row.sourceSpeaker?.toIntOrNull()?.let { veto += ConversationSpeaker.Cluster(row.recordingId, row.epoch, it, cut) }
            }
            val group = result.speaker as? ConversationSpeaker.Cluster ?: continue
            if (result.supportedGroup && result.anonymousNumber != null) {
                numbers[group] = result.anonymousNumber
                // A completed sealed-file projection can already use the root's number at an intermediate bank.
                if (row.recordingId!=group.recording || row.epoch!=group.epoch)
                    HistorySpeakerPolicy.cluster(row,breaks[row.recordingId].orEmpty())?.let { established += it to group }
            }
        }
        fun group(slot: Slot) = banks[slot.bank].let { ConversationSpeaker.Cluster(it.recording, it.epoch, slot.tag, it.cut) }
        val allowed = mutableMapOf<ConversationSpeaker.Cluster, ConversationSpeaker.Cluster>()
        val lastAccepted = mutableMapOf<Slot, Int>()
        for ((child, root) in aliases.entries.sortedBy { it.key.bank }) {
            val from = group(child)
            val to = group(root)
            if (from in veto || to in veto || (from !in numbers && (from to to) !in established) || to !in numbers ||
                (lastAccepted[root] ?: root.bank) != child.bank - 1) continue
            allowed[from] = to
            lastAccepted[root] = child.bank
        }
        for (row in rows) {
            // Later rows still participate in vetoes above, but an older proof cannot relabel them.
            if (throughSample != null && (limitedRecording == null || row.recordingId == limitedRecording) &&
                row.endSample > throughSample) continue
            val decision = decisions[row.id] ?: continue
            if (!decision.supportedGroup) continue
            val canonical = allowed[decision.speaker] ?: continue
            decisions[row.id] = decision.copy(speaker = canonical, anonymousNumber = numbers.getValue(canonical))
        }
        // A partial live projection can stop between the two longer turns supporting a short reply.
        for (entry in decisions.entries) {
            val current = entry.value
            val (left,right) = current.shortNeighbors ?: continue
            if (decisions[left]?.speaker != current.speaker || decisions[right]?.speaker != current.speaker) {
                entry.setValue(current.copy(speaker = ConversationSpeaker.Isolated(entry.key), anonymousNumber = null,
                    supportedGroup = false, shortNeighbors = null))
            }
        }
    }
}
