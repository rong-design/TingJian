package cn.anran.aiassistant.direct.capture

/**
 * Capture holds its audio lock while updating this clock. An interruption seals a file
 * and adds its samples once. Only opening a different logical conversation resets the clock.
 */
internal class ConversationSampleClock {
    private var logicalId: String? = null
    private var sealedSamples: Long = 0

    fun open(logical: String) {
        if (logicalId == logical) return
        logicalId = logical
        sealedSamples = 0
    }

    fun elapsed(logical: String?, currentFileSamples: Long = 0): Long =
        (if (logical != null && logicalId == logical) sealedSamples else 0) + currentFileSamples

    fun seal(fileSamples: Long): Long {
        sealedSamples += fileSamples
        return sealedSamples
    }
}

/** Callers supply the durable segment order. A recording's playback positions stay file-relative. */
internal fun conversationSampleOffsets(files: Iterable<Pair<String, Long>>): Map<String, Long> = buildMap {
    var total = 0L
    for ((id, samples) in files) {
        put(id, total)
        total += samples
    }
}
