package cn.anran.aiassistant.direct.identity

/** Half-open ranges of frame indices on the sealed recording, not speaker assignments. */
internal data class SpeakerOverlapFrames(val observed: Int, val overlaps: List<IntRange>) {
    /** Partial crosstalk can make a whole-sentence automatic name unsafe even below the display threshold. */
    fun contradictsSingleSpeaker(start: Long, end: Long): Boolean {
        if (start < 0 || end - start < 32_000 || end > MAX_SAMPLES) return false
        val first = frameAtOrAfter(start)
        val last = frameAtOrAfter(end)
        if (last > observed) return false
        val count = overlapping(first, last)
        return count * STEP >= 32_000 && count * 100 >= (last - first) * 35
    }

    fun coversUtterance(start: Long, end: Long): Boolean {
        if (start < 0 || end - start < MIN_LOCAL_SAMPLES) return false
        val first = frameAtOrAfter(start)
        val last = frameAtOrAfter(end)
        if (last - first < 9 || last > observed) return false
        return overlapping(first, last) * 100 >= (last - first) * DISPLAY_COVERAGE_PERCENT
    }

    fun intersects(start: Long, end: Long): Boolean =
        start >= 0 && end > start && overlapping(frameAtOrAfter(start), frameAtOrAfter(end)) > 0

    /** A sustained local patch can qualify a displayed name without rejecting the speaker's participation. */
    fun hasSustainedOverlap(start: Long, end: Long): Boolean {
        if (start < 0 || end > MAX_SAMPLES || end - start < MIN_LOCAL_SAMPLES) return false
        val first = frameAtOrAfter(start)
        val until = frameAtOrAfter(end)
        if (until > observed) return false
        for (i in firstPossibleRange(first) until overlaps.size) {
            val span = overlaps[i]
            if (span.first >= until) break
            val inside = minOf(span.last + 1, until) - maxOf(span.first, first)
            if (inside * STEP >= MIN_LOCAL_SAMPLES) return true
        }
        return false
    }

    private fun firstPossibleRange(first: Int): Int {
        val found = overlaps.binarySearchBy(first) { it.last }
        return if (found >= 0) found else -found - 1
    }

    private fun overlapping(first: Int, until: Int): Int {
        var count = 0
        for (i in firstPossibleRange(first) until overlaps.size) {
            val span = overlaps[i]
            if (span.first >= until) break
            count += minOf(span.last + 1, until) - maxOf(span.first, first)
        }
        return count
    }

    fun encode(): String = buildString {
        append(observed)
        for (range in overlaps) append(';').append(range.first).append('-').append(range.last + 1)
    }

    companion object {
        private const val DISPLAY_COVERAGE_PERCENT = 55
        private const val MIN_LOCAL_SAMPLES = 2_560
        const val WINDOW = 160_000
        const val STRIDE = 16_000
        const val STEP = 270
        const val CENTER = 495
        const val MAX_SAMPLES = 16_000L * 60 * 60

        fun frameAtOrAfter(sample: Long): Int =
            ((sample.coerceAtLeast(CENTER.toLong()) - CENTER + STEP - 1) / STEP).toInt()

        fun windowOffsets(samples: Long): Sequence<Int> = sequence {
            require(samples in WINDOW.toLong()..MAX_SAMPLES)
            val last = (samples - WINDOW).toInt()
            yieldAll((0..last step STRIDE).asSequence())
            if (last % STRIDE != 0) yield(last)
        }

        fun decode(text: String, samples: Long): SpeakerOverlapFrames? {
            if (samples !in WINDOW.toLong()..MAX_SAMPLES || text.length > 2_000_000) return null
            val entries = text.split(';')
            val observed = entries.first().toIntOrNull()?.takeIf { it in 1..frameAtOrAfter(samples) } ?: return null
            val spans = mutableListOf<IntRange>()
            var previous = 0
            for (entry in entries.drop(1)) {
                val split = entry.indexOf('-')
                if (split < 1) return null
                val first = entry.substring(0, split).toIntOrNull() ?: return null
                val next = entry.substring(split + 1).toIntOrNull() ?: return null
                if (first < previous || first >= next || next > observed) return null
                spans.add(first until next)
                previous = next
            }
            return SpeakerOverlapFrames(observed, spans)
        }
    }
}

/** Reconciles the probabilities from consecutive overlapping ten-second model windows. */
internal class OverlapWindowAccumulator(samples: Long) {
    private val weights = DoubleArray(SpeakerOverlapFrames.frameAtOrAfter(samples))
    private val totals = DoubleArray(weights.size)

    fun add(offset: Int, probabilities: DoubleArray) {
        val step = SpeakerOverlapFrames.STEP
        val first = (offset + step - 1) / step
        val until = (offset + (probabilities.size - 1) * step) / step + 1
        require(probabilities.isNotEmpty() && until <= weights.size)
        for (index in first until until) {
            val distance = index * step - offset
            val local = distance / step
            val fraction = (distance % step).toDouble() / step
            val left = probabilities[local]
            val right = probabilities.getOrElse(local + 1) { left }
            val weight = (1 - kotlin.math.abs(distance + SpeakerOverlapFrames.CENTER - 80_000) / 80_000.0).coerceAtLeast(.05)
            totals[index] += weight * (left + fraction * (right - left))
            weights[index] += weight
        }
    }

    fun evidence(): SpeakerOverlapFrames {
        val observed = weights.indexOfFirst { it == 0.0 }.let { if (it < 0) weights.size else it }
        val spans = mutableListOf<IntRange>()
        var first = -1
        for (index in 0..observed) {
            val positive = index < observed && totals[index] >= .8 * weights[index]
            if (positive && first < 0) first = index
            if (!positive && first >= 0) {
                spans.add(first until index)
                first = -1
            }
        }
        return SpeakerOverlapFrames(observed, spans)
    }
}
