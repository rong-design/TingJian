package cn.anran.aiassistant.direct.cloud

/** Prefix audio is already on the WAV clock when the WebSocket handshake starts.
 * Keep a separate allowance for incoming 20 ms frames, including a named-to-numbered retry. */
internal class StreamOpening(prefixSamples: Int) {
    companion object {
        const val PACKET_SAMPLES = 1600
        const val PACKET_BYTES = PACKET_SAMPLES * 2
        const val FRAME_CAPACITY = 1250 // 25 seconds even when all inputs are 20 ms frames.
        private const val CONNECTION_MS = 20_000L
        private const val JITTER_MS = 5_000L

        inline fun encode(
            pcm: ShortArray, count: Int, start: Long, confirmationLag: Long?,
            accept: (Long, ByteArray, Boolean) -> Unit,
        ) {
            require(count in 0..pcm.size)
            val detectedEnd = confirmationLag?.let { count - it } ?: 0L
            val detectedStart = detectedEnd - 12 * 320
            var offset = 0
            while (offset < count) {
                val size = minOf(PACKET_SAMPLES, count - offset)
                val bytes = java.nio.ByteBuffer.allocate(size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                bytes.asShortBuffer().put(pcm, offset, size)
                accept(start + offset, bytes.array(), offset < detectedEnd && offset + size > detectedStart)
                offset += size
            }
        }

        fun nextPacketAt(previous: Long, sentAt: Long, bytes: Int): Long {
            require(bytes in 2..PACKET_BYTES && bytes % 2 == 0)
            return maxOf(previous, sentAt - 10) + bytes / 32
        }
    }

    private val prefixMs = (prefixSamples.coerceIn(0, 80_000) + 15L) / 16
    val connectingWindowMs = CONNECTION_MS + prefixMs
    val closeTimeoutMs = 30_000L + prefixMs

    fun streamingWindowMs(handshakeMs: Long): Long =
        prefixMs + minOf(CONNECTION_MS, JITTER_MS + handshakeMs.coerceAtLeast(0))
}

/** Reject a hole or replay before either Doubao transport can send it. */
internal class StreamPackets(private var expected: Long) {
    private val pending = java.io.ByteArrayOutputStream(StreamOpening.PACKET_BYTES)

    fun append(start: Long, bytes: ByteArray): ByteArray? {
        check(start == expected)
        require(bytes.size in 2..StreamOpening.PACKET_BYTES && bytes.size % 2 == 0)
        val previous = if (pending.size() + bytes.size > StreamOpening.PACKET_BYTES) finish() else null
        pending.write(bytes)
        expected += bytes.size / 2
        return previous ?: if (pending.size() == StreamOpening.PACKET_BYTES) finish() else null
    }

    fun finish(): ByteArray? {
        if (pending.size() == 0) return null
        return pending.toByteArray().also { pending.reset() }
    }
}

/** Also changes for a quick off/on sequence with the same final preference. */
internal class StreamConsent {
    @Volatile var epoch: Any? = Any()
        private set

    fun beginChange() { epoch = null }
    fun endChange() { epoch = Any() }
    fun predatesRecording(frame: Any?, recording: Any?) =
        recording != null && recording === epoch && frame !== recording

    fun allows(capturedUnder: Any?, enabled: Boolean) = enabled && capturedUnder != null && capturedUnder === epoch
}
