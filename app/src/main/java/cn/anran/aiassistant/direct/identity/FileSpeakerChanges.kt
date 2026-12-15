package cn.anran.aiassistant.direct.identity

/** Timing evidence that an existing ASR sentence contains two consecutive labelled speakers.
 * Short turns can rule out a whole-sentence name without ever qualifying as voice matches. */
internal class FileSpeakerChanges(turns: List<SpeakerTurn>, private val personByLabel: Map<String, String?>) {
    private data class Change(val left: Long, val right: Long, val from: Long, val until: Long, val spill: Long, val epoch: String)

    private fun speaker(tag: String?): String? {
        if (tag == null) return null
        if (tag in personByLabel) return personByLabel[tag]?.let { "person:$it" }
        return tag.toIntOrNull()?.takeIf { it in 0..9999 && it.toString() == tag }?.let { "local:$it" }
    }

    // A missed name can be reported as a local group even when the same person keeps speaking.
    private fun differentSpeakers(first: String?, second: String?) =
        first != null && second != null && first != second && first.substringBefore(':') == second.substringBefore(':')

    private val changes = turns.filter { it.final && !it.hidden && it.start >= 0 && it.end > it.start }
        .groupBy { it.recording }.mapValues { (_, recording) ->
            recording.groupBy { it.epoch }.flatMap { (epoch, rows) ->
                val ordered = rows.sortedBy { it.start }
                val result = mutableListOf<Change>()
                var previousEnd = 0L
                for (i in 0 until ordered.lastIndex) {
                    val left = ordered[i]
                    val right = ordered[i + 1]
                    val first = speaker(left.tag)
                    val second = speaker(right.tag)
                    val gap = right.start - left.end
                    val shorter = minOf(left.end - left.start, right.end - right.start)
                    val longer = maxOf(left.end - left.start, right.end - right.start)
                    // Compare only two independent, adjacent single-speaker intervals in one provider pass.
                    if (left.start >= previousEnd && right.end <= (ordered.getOrNull(i + 2)?.start ?: Long.MAX_VALUE)
                        && gap in 0L..11_200L && differentSpeakers(first,second)) {
                        if (shorter >= 8_000) {
                            result += Change(left.end - 8_000, right.start + 8_000, left.start, right.end, 3_200, epoch)
                        } else if (shorter >= 5_120 && longer >= 32_000 && gap in 1_280L..4_000L) {
                            // A 320–499 ms response separated by an 80–250 ms gap can veto a
                            // merged name only if both complete turns are inside it, with no timing tolerance.
                            // A named turn followed by a local number alone does not prove a change.
                            result += Change(left.start, right.end, left.start, right.end, 0, epoch)
                        }
                    }
                    // Two substantial turns can also refute a merged name across one tiny interjection.
                    // Both must still lie at least 80% and two seconds inside the sentence.
                    if (first != null && left.start >= previousEnd && left.end - left.start >= 32_000) {
                        for (j in i + 1..minOf(i + 2, ordered.lastIndex)) {
                            val other = ordered[j]
                            val label = speaker(other.tag) ?: continue
                            if (!differentSpeakers(first,label) || other.start - left.end !in 0L..11_200L ||
                                other.end - other.start < 32_000 || other.end > (ordered.getOrNull(j + 1)?.start ?: Long.MAX_VALUE)) continue
                            if (j == i + 2 && (right.start < left.end || right.end > other.start || right.end - right.start > 4_800)) continue
                            fun required(length: Long) = maxOf(32_000L, length - length / 5)
                            result += Change(left.end - required(left.end - left.start), other.start + required(other.end - other.start),
                                left.start, other.end, 16_000, epoch)
                        }
                    }
                    previousEnd = maxOf(previousEnd, left.end)
                }
                result
            }.sortedBy { it.left }
        }

    fun spans(target: SpeakerTurn): Boolean {
        if (!target.final || target.hidden || target.end - target.start < 16_000) return false
        val found = changes[target.recording] ?: return false
        var lo = 0
        var hi = found.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (found[mid].left < target.start) lo = mid + 1 else hi = mid
        }
        for (i in lo until found.size) {
            val change = found[i]
            if (change.left >= target.end) break
            // Independent ASR boundaries can jitter. A sliver of a much longer neighbouring turn
            // crossing this sentence is insufficient: both evidence turns must actually belong to it.
            if (change.epoch != target.epoch && change.right <= target.end
                && change.from >= target.start - change.spill && change.until - change.spill <= target.end) return true
        }
        return false
    }
}
