package cn.anran.aiassistant.direct.capture

internal object SystemAudioMix {
    const val PREFERENCE = "capture_system_audio"

    /** Incomplete playback reads contribute only the samples actually read. */
    fun add(microphone: ShortArray, playback: ShortArray, count: Int) {
        require(count in 0..minOf(microphone.size, playback.size))
        for (index in 0 until count) {
            val sample = playback[index].toInt()
            microphone[index] = (microphone[index].toInt() + sample)
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}

/** Align successive playback reads to microphone slots and discard playback that missed its slot. */
internal class SystemPlaybackAlignment(private val frameSize: Int) {
    private val maximumLate = 4 * frameSize
    val buffer = ShortArray(frameSize + maximumLate)
    private var late = 0
    private var draining = false
    val readLimit: Int get() = if (draining) buffer.size else frameSize + late

    fun place(count: Int, frame: ShortArray): Int {
        require(count in 0..readLimit && frame.size == frameSize)
        if (draining) {
            // A long delay has no reliable alignment; discard the backlog before starting a new slot.
            if (count in 1 until buffer.size) draining = false
            return 0
        }
        val skip = minOf(late, count)
        val available = count - skip
        late += frameSize - count
        if (late > maximumLate) {
            late = 0
            draining = true
        }
        if (available > 0) buffer.copyInto(frame, 0, skip, count)
        return available
    }

    fun reset() {
        late = 0
        draining = false
    }
}
