package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONArray
import org.json.JSONObject

internal data class ConfirmedEchoSpan(val start: Long, val end: Long, val matching: Boolean)

/** Records sample positions only. Unexplained or missed frames leave coverage gaps. */
internal class MeetingEchoEvidence {
    private val spans = mutableListOf<ConfirmedEchoSpan>()
    @Synchronized fun record(start: Long, result: EchoFrameMatch) {
        if (result == EchoFrameMatch.REDUCED || start !in 0..WaveHeader.MAX_DATA / 2 - 320) return
        val matching = result == EchoFrameMatch.MATCHED
        val last = spans.lastOrNull()
        val end = start + 320
        if (last != null && start < last.end) return
        if (last?.end == start && last.matching == matching) spans[spans.lastIndex] = last.copy(end = end)
        else if (spans.size < MAX_SPANS) spans += ConfirmedEchoSpan(start, end, matching)
    }

    @Synchronized fun snapshot() = spans.toList()

    companion object {
        const val KIND = "ASSISTANT_ECHO_CONFIRMED"
        private const val MAX_SPANS = 100

        fun encode(reply: String, spans: List<ConfirmedEchoSpan>) = JSONObject().put("reply", reply)
            .put("spans", JSONArray(spans.map { JSONArray().put(it.start).put(it.end).put(it.matching) }))

        fun decode(value: JSONObject): Pair<String, List<ConfirmedEchoSpan>> {
            require(BackupManifest.keys(value) == setOf("reply", "spans"))
            val reply = value.get("reply") as String
            require(reply.length in 1..256 && reply.none(Char::isISOControl))
            val entries = value.getJSONArray("spans")
            require(entries.length() in 1..MAX_SPANS)
            val spans = (0 until entries.length()).map { index ->
                val entry = entries.getJSONArray(index)
                require(entry.length() == 3)
                fun sample(i: Int) = (entry.get(i) as Number).let {
                    require(it is Int || it is Long)
                    it.toLong()
                }
                val start = sample(0)
                val end = sample(1)
                require(start >= 0 && end > start && end <= WaveHeader.MAX_DATA / 2)
                ConfirmedEchoSpan(start, end, entry.get(2) as Boolean)
            }
            require(spans.zipWithNext().all { (left, right) -> left.end <= right.start })
            require(spans.any { it.matching })
            return reply to spans
        }

        fun covers(start: Long, end: Long, spans: List<ConfirmedEchoSpan>): Boolean {
            if (start < 0 || end - start !in 12_800L..720_000L || end > WaveHeader.MAX_DATA / 2) return false
            val bounds = SampleRange(start, end)
            if (Coverage.missing(bounds, spans.map { SampleRange(it.start, it.end) }).isNotEmpty()) return false
            val matched = spans.filter { it.matching }.sumOf {
                (minOf(end, it.end) - maxOf(start, it.start)).coerceAtLeast(0)
            }
            return matched * 5 >= (end - start) * 3
        }
    }
}
