package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer

private val echoSpaces = Regex("[\\p{Z}\\s]+")

internal fun normalizeEchoText(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).replace(echoSpaces, " ").trim()
        .trimEnd('。', '.', '!', '?', ';').trimEnd()

/** Transient proof for phrases that may have been heard even if the cloud answer never finishes. */
internal class StreamedReplyEcho(val recording: String, private val question: String) {
    private class Phrase(val digest: ByteArray, val first: Long, val end: Long, val input: MeetingEchoEvidence = MeetingEchoEvidence())

    private val salt = ByteArray(32).also(SecureRandom()::nextBytes)
    private val phrases = ArrayList<Phrase>()
    private var pending: ByteArray? = null
    private var renderedThrough = 0L

    private fun digest(text: String): ByteArray = MessageDigest.getInstance("SHA-256").run {
        update(salt)
        digest(text.toByteArray(Charsets.UTF_8))
    }

    fun prepared(text: String) {
        val normalized = normalizeEchoText(text)
        pending = normalized.takeIf { it.length >= 8 }?.let(::digest)
    }

    @Synchronized
    fun writing(first: Long, end: Long) {
        // Track short phrases too. They can make a nearby measurement ambiguous.
        if (phrases.size < 160) phrases += Phrase(pending ?: byteArrayOf(), first, end)
        pending = null
    }

    @Synchronized
    fun rendered(through: Long) {
        renderedThrough = maxOf(through, renderedThrough)
    }

    fun witness(center: Double, rate: Int): ((Long, EchoFrameMatch) -> Unit)? {
        val candidate = synchronized(this) {
            // The same lag window used by the microphone measurement may straddle a phrase boundary.
            val from = center - rate / 10.0
            val until = center + rate * 0.03
            phrases.singleOrNull { it.first < until && from < it.end }
        } ?: return null
        return candidate.input::record
    }

    fun matches(row: Utterance): Boolean {
        if (row.recordingId != recording || row.id == question || !row.final || row.hidden ||
            row.overrideText != null || row.id.endsWith(":aggregate") || !TranscriptReducer.hasAudioAnchor(row)) return false
        val normalized = normalizeEchoText(row.rawText)
        if (normalized.length < 8) return false
        val key = digest(normalized)
        val played = synchronized(this) { phrases.filter { it.end <= renderedThrough && it.digest.contentEquals(key) } }
        return played.any { MeetingEchoEvidence.covers(row.startSample, row.endSample, it.input.snapshot()) }
    }
}
