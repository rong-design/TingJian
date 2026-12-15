package cn.anran.aiassistant.direct.identity

import android.content.Context
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock

internal object LocalVoiceEncoders {
    val lock = ReentrantLock()

    fun open(context: Context, name: String) = SpeakerEmbeddingExtractor(context.assets,
        SpeakerEmbeddingExtractorConfig("voice-short-review/$name.onnx", 2, false, "cpu"))

    fun embed(first: SpeakerEmbeddingExtractor, second: SpeakerEmbeddingExtractor, pcm: ByteArray,
              current: () -> Boolean): ShortVoiceReviewPolicy.Embedding? {
        if (!current()) return null
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = FloatArray(shorts.remaining()) { shorts.get() / 32768f }
        val eres = vector(first, samples, 512) ?: return null
        if (!current()) return null
        val camp = vector(second, samples, 192) ?: return null
        return ShortVoiceReviewPolicy.Embedding(eres, camp)
    }

    private fun vector(model: SpeakerEmbeddingExtractor, samples: FloatArray, dimension: Int): FloatArray? {
        val stream = model.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            stream.inputFinished()
            if (!model.isReady(stream)) return null
            return model.compute(stream).takeIf { it.size == dimension }?.let(ShortVoiceReviewPolicy::normalized)
        } finally { stream.release() }
    }
}
