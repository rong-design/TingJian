package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.VoiceSample
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Immutable owner, grant and source coordinates accompany every encrypted confirmation. */
internal object LiveEnrollmentClipCodec {
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16

    fun proof(sample: VoiceSample): String {
        val fields = listOf("live-voice-1", sample.id, sample.generation, sample.personId, sample.consentVersion,
            sample.consentAt, sample.recordingId, sample.startSample, sample.endSample, sample.pcmHash)
        return TosSigning.hash(fields.joinToString("\u0000").toByteArray(Charsets.UTF_8))
    }

    private fun size(sample: VoiceSample): Int {
        require(sample.startSample >= 0 && sample.endSample > sample.startSample)
        val samples = sample.endSample - sample.startSample
        require(samples in 80_000..480_000)
        return (samples * 2).toInt()
    }

    fun seal(sample: VoiceSample, pcm: ByteArray, key: SecretKey): String {
        require(pcm.size == size(sample) && TosSigning.hash(pcm) == sample.pcmHash)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(proof(sample).toByteArray(Charsets.US_ASCII))
        check(cipher.iv.size == IV_BYTES)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(pcm))
    }

    fun open(sample: VoiceSample, sealed: String, key: SecretKey): ByteArray {
        val length = IV_BYTES + size(sample) + TAG_BYTES
        require(sealed.length == ((length + 2) / 3) * 4)
        val envelope = Base64.getDecoder().decode(sealed)
        require(envelope.size == length)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, envelope, 0, IV_BYTES))
        cipher.updateAAD(proof(sample).toByteArray(Charsets.US_ASCII))
        val pcm = cipher.doFinal(envelope, IV_BYTES, length - IV_BYTES)
        if (TosSigning.hash(pcm) != sample.pcmHash) {
            pcm.fill(0)
            error("样本摘要已变化，请重新选择")
        }
        return pcm
    }
}
