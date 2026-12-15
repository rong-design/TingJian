package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Coverage

/** Owns only the audio between an already claimed wake turn and its classification. */
internal class DiscussionAudioHandoff(
    first: ShortArray,
    bridge: ShortArray,
    through: Long,
    private val wakeStart: Long,
    private val wakeEnd: Long,
    private val budget: Int = 16_000 * 44,
) : AutoCloseable {
    private var position = through
    private var remaining = budget - first.size - bridge.size
    private var valid = remaining >= 0 && wakeStart >= 0 && wakeEnd > wakeStart && wakeEnd <= first.size
    private val firstLength = first.size
    private val chunks = ArrayDeque<ShortArray>()
    private val spoken = ArrayDeque<SampleRange>()

    init {
        chunks.addLast(first.copyOf())
        if (bridge.isNotEmpty()) chunks.addLast(bridge.copyOf())
        if (!valid) close()
    }

    @Synchronized fun pending(): Boolean = valid

    @Synchronized fun append(frame: ShortArray, through: Long, voiced: Boolean = false) {
        if (!valid) return
        if (through - frame.size != position || frame.size > remaining) {
            close()
            return
        }
        if (voiced) {
            val offset = (budget - remaining).toLong()
            val prior = spoken.lastOrNull()
            if (prior?.end == offset) spoken.removeLast()
            spoken.addLast(SampleRange(if (prior?.end == offset) prior.start else offset, offset + frame.size))
        }
        chunks.addLast(frame.copyOf())
        position = through
        remaining -= frame.size
    }

    @Synchronized fun take(): Start? {
        if (!valid) return null
        val result = ShortArray(budget - remaining)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        val voice = spoken.toList()
        close()
        return Start(result, firstLength, wakeStart, wakeEnd, voice)
    }

    @Synchronized override fun close() {
        valid = false
        for (chunk in chunks) chunk.fill(0)
        chunks.clear()
        spoken.clear()
    }

    data class Start(val timeline: ShortArray, val firstTextThrough: Int, val wakeStart: Long, val wakeEnd: Long,
                     val voice: List<SampleRange>) {
        fun liveParts(liveOrigin: Long): List<Pair<SampleRange, Boolean>> = buildList {
            var cursor = liveOrigin
            for (span in voice) {
                if (span.end <= cursor) continue
                if (span.start > cursor) add(SampleRange(cursor, span.start) to false)
                add(SampleRange(maxOf(cursor, span.start), span.end) to true)
                cursor = span.end
            }
            if (cursor < timeline.size) add(SampleRange(cursor, timeline.size.toLong()) to false)
        }

        fun repairBefore(liveOrigin: Long): List<SampleRange> = Coverage.merge(voice.mapNotNull { span ->
            if (span.start >= liveOrigin) null else {
                val from = maxOf(firstTextThrough.toLong(), span.start - 6_400)
                val until = minOf(liveOrigin, span.end + 6_400)
                SampleRange(from, until).takeIf { it.end > it.start }
            }
        })
    }
}
