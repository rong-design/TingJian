package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.VoiceSample
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class RegistrationCopyEvidence { INDEPENDENT, COPIED, INSUFFICIENT }

/** A rolling hash locates sample-aligned candidates; SHA-256 verifies each hit. Constant blocks
 * (digital silence and DC) provide no copy evidence. Require informative blocks with a common
 * source-to-probe offset before vetoing a name, and withhold ambiguous/low-information probes. */
internal class RegistrationCopyIndex private constructor(private val blocks: Map<Long,List<Block>>) {
    private data class Block(val position: Int, val strong: ByteArray)
    fun compare(pcm: ByteArray): RegistrationCopyEvidence {
        if (!hasEnoughSignal(pcm)) return RegistrationCopyEvidence.INSUFFICIENT
        val framesByOffset = mutableMapOf<Int,Int>()
        var partial = false
        var comparisons = 0
        var rolling = hash(pcm, 0)
        val digest = MessageDigest.getInstance("SHA-256")
        for (start in 0..pcm.size / 2 - WINDOW) {
            if (start > 0) rolling = (rolling - word(pcm,start-1) * POWER) * BASE + word(pcm,start+WINDOW-1)
            val matches = blocks[rolling] ?: continue
            // Common periodic patterns have many alignments and cannot establish an independent voice.
            if (++comparisons > 128) return RegistrationCopyEvidence.INSUFFICIENT
            digest.update(pcm, 2 * start, 2 * WINDOW)
            val strong = digest.digest()
            val same = matches.filter { it.strong.contentEquals(strong) }
            if (same.isEmpty()) continue
            partial = true
            val frames = (0 until WINDOW step FRAME).count { informative(pcm,start+it) }
            for (block in same) {
                val offset = start - block.position * WINDOW
                val total = framesByOffset.getOrDefault(offset,0) + frames
                if (total >= MIN_FRAMES) return RegistrationCopyEvidence.COPIED
                framesByOffset[offset] = total
            }
        }
        return if (partial) RegistrationCopyEvidence.INSUFFICIENT else RegistrationCopyEvidence.INDEPENDENT
    }

    fun write(out: DataOutputStream) {
        out.writeInt(blocks.values.sumOf { it.size })
        for ((weak, values) in blocks) for (block in values) {
            out.writeByte(block.position)
            out.writeLong(weak)
            out.write(block.strong)
        }
    }

    companion object {
        private const val WINDOW = 2_000 // 125 ms, at most 240 positions in a 30 s registration.
        private const val FRAME = 400
        private const val MIN_FRAMES = 8 // At least 200 ms of changing, non-trivial signal.
        private const val BASE = 1_000_003L
        private val POWER = (1 until WINDOW).fold(1L) { value, _ -> value * BASE }
        private fun word(pcm: ByteArray, index: Int): Long =
            ((pcm[2*index].toInt() and 255) or ((pcm[2*index+1].toInt() and 255) shl 8)).toLong()
        private fun signed(pcm: ByteArray, index: Int) = word(pcm,index).toShort().toInt()
        private fun informative(pcm: ByteArray, start: Int): Boolean {
            var last = signed(pcm,start)
            var lo = last
            var hi = last
            var changes = 0
            for (i in start+1 until start+FRAME) {
                val value = signed(pcm,i)
                lo = minOf(lo,value)
                hi = maxOf(hi,value)
                if (kotlin.math.abs(value-last) >= 8) changes++
                if (hi-lo >= 192 && changes >= 8) return true
                last = value
            }
            return false
        }
        fun hasEnoughSignal(pcm: ByteArray): Boolean {
            if (pcm.size < 32_000 || pcm.size % 2 != 0) return false
            var active = 0
            // A whole copied probe with speech only in the two cut blocks must not pass as independent.
            for (start in WINDOW..pcm.size/2-WINDOW-FRAME step FRAME) {
                if (informative(pcm,start) && ++active >= MIN_FRAMES) return true
            }
            return false
        }
        private fun hash(pcm: ByteArray, start: Int): Long {
            var value = 0L
            for (i in start until start + WINDOW) value = value * BASE + word(pcm,i)
            return value
        }
        fun create(pcm: ByteArray): RegistrationCopyIndex {
            require(pcm.size in 160_000..960_000 && pcm.size % 2 == 0)
            val blocks = mutableMapOf<Long,MutableList<Block>>()
            val digest = MessageDigest.getInstance("SHA-256")
            for (start in 0..pcm.size/2-WINDOW step WINDOW) {
                val first = word(pcm,start)
                if ((start+1 until start+WINDOW).none { word(pcm,it) != first }) continue
                digest.update(pcm, 2*start, 2*WINDOW)
                blocks.getOrPut(hash(pcm,start)) { mutableListOf() }.add(Block(start/WINDOW,digest.digest()))
            }
            return RegistrationCopyIndex(blocks)
        }
        fun read(input: DataInputStream): RegistrationCopyIndex {
            val count = input.readInt()
            require(count in 0..240)
            val positions = mutableSetOf<Int>()
            val blocks = mutableMapOf<Long,MutableList<Block>>()
            repeat(count) {
                val position = input.readUnsignedByte()
                require(position < 240 && positions.add(position))
                blocks.getOrPut(input.readLong()) { mutableListOf() }.add(Block(position,ByteArray(32).also(input::readFully)))
            }
            return RegistrationCopyIndex(blocks)
        }
    }
}
internal data class RegistrationTemplate(
    val vectors: List<ShortVoiceReviewPolicy.Embedding>,
    val copies: RegistrationCopyIndex,
) {
    fun wipeVectors() = vectors.forEach { it.eres.fill(0f); it.camp.fill(0f) }
}

/** Header fields are authenticated as GCM AAD. The source range and PCM digest are only
 * represented by one hash. The detached sample retains its original registration identity. */
internal object RegistrationTemplateCodec {
    const val ERES = "7f7af882f7cbcce9ef6c55f41f8c110fc86100821cea32753fc91d933e61ebf6"
    const val CAMP = "05b69b8e70422943395f541bf66488ca12f4da04663ef836670b0258a7db2324"
    private val hex = "0123456789abcdef"
    private val digestPattern = Regex("[0-9a-f]{64}")
    fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        val n = it.toInt() and 255
        "${hex[n ushr 4]}${hex[n and 15]}"
    }
    private fun digestFields(vararg values: Any): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out -> values.forEach { out.writeUTF(it.toString()) } }
        return digest(bytes.toByteArray())
    }
    private fun owner(sample: VoiceSample) = digestFields("registered-v1", ERES, CAMP, sample.id, sample.alias,
        sample.personId, sample.generation, sample.consentAt, sample.consentVersion, requireNotNull(sample.reviewedAt),
        requireNotNull(sample.providerId), requireNotNull(sample.voiceConfigId))
    private fun source(sample: VoiceSample) = digestFields(sample.recordingId, sample.startSample, sample.endSample, sample.pcmHash)

    fun header(sample: VoiceSample, raw: String): String? {
        if (raw.length !in 300..24_000 || sample.reviewedAt == null || sample.providerId.isNullOrBlank() ||
            sample.voiceConfigId.isNullOrBlank() || sample.deleteRequestedAt != null) return null
        val header = raw.substringBeforeLast('.')
        val fields = header.split('.')
        if (fields.size != 3 || fields[0] != "1" || fields[1] != owner(sample) || !fields[2].matches(digestPattern)) return null
        if (sample.recordingId.isNotBlank() && fields[2] != source(sample)) return null
        if (sample.recordingId.isBlank() && (sample.startSample != 0L || sample.endSample != 0L || sample.pcmHash.isNotEmpty())) return null
        return header
    }

    fun seal(sample: VoiceSample, template: RegistrationTemplate, key: SecretKey): String {
        require(sample.recordingId.isNotBlank() && sample.pcmHash.matches(digestPattern))
        require(sample.deleteRequestedAt == null && template.vectors.size == 2)
        val header = "1.${owner(sample)}.${source(sample)}"
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            for (point in template.vectors) {
                require(point.eres.size == 512 && point.camp.size == 192)
                for (vector in listOf(point.eres, point.camp)) {
                    require(validVector(vector))
                    vector.forEach(out::writeFloat)
                }
            }
            template.copies.write(out)
        }
        val plain = bytes.toByteArray()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            require(cipher.iv.size == 12)
            cipher.updateAAD(header.toByteArray(Charsets.UTF_8))
            header + "." + Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
        } finally { plain.fill(0) }
    }

    fun open(sample: VoiceSample, raw: String, key: SecretKey): RegistrationTemplate {
        val header = requireNotNull(header(sample, raw))
        val sealed = Base64.getDecoder().decode(raw.substringAfterLast('.'))
        require(sealed.size >= 12 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
        cipher.updateAAD(header.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(sealed, 12, sealed.size - 12)
        try {
            return DataInputStream(ByteArrayInputStream(plain)).use { input ->
                fun read(size: Int) = FloatArray(size) { input.readFloat() }.also { require(validVector(it)) }
                val vectors = List(2) { ShortVoiceReviewPolicy.Embedding(read(512), read(192)) }
                RegistrationTemplate(vectors, RegistrationCopyIndex.read(input)).also { require(input.available() == 0) }
            }
        } finally { plain.fill(0) }
    }

    private fun validVector(vector: FloatArray): Boolean =
        vector.all { it.isFinite() } && vector.sumOf { it.toDouble() * it } in .99..1.01
}
