package cn.anran.aiassistant.direct.capture

/** Created for each successfully started AudioRecord. Rotated files share the same instance. */
internal class SampleAuditionInput(private val startedAt: Long) {
    fun startsCleanAfter(previous: SampleAuditionInput, released: Long?): Boolean =
        this !== previous && released != null && startedAt - released > TAIL_MS

    companion object { const val TAIL_MS = 3_000L }
}

/** One drain per physical part. Only accepted, already-appended microphone frames count. */
internal class SampleAuditionDrain {
    private var drained = 0L
    private var required = 0L

    fun written(released: Long, readBegan: Long, count: Int, bufferFrames: () -> Int): Boolean {
        if (readBegan - released < SampleAuditionInput.TAIL_MS || count <= 0) return false
        val capacity = bufferFrames()
        if (capacity <= 0) {
            drained = 0
            return false
        }
        required = maxOf(required, capacity.toLong() + count)
        drained += count
        return drained >= required
    }
}
