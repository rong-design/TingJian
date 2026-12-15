package cn.anran.aiassistant.direct.capture

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

internal class AutomaticSpeechRetry {
    private var failures = 0
    private var retryAt = 0L
    private var healthySince: Long? = null
    val unavailable get() = failures >= 3

    fun canTry(now: Long) = !unavailable && now >= retryAt

    fun healthy(now: Long) {
        val since = healthySince ?: now.also { healthySince = it }
        if (now - since >= 60_000) failures = 0
    }

    fun failed(now: Long) {
        healthySince = null
        failures++
        retryAt = now + 5_000
    }
}

/** Local corroboration for automatic start. Manual capture does not depend on this detector. */
internal class AutomaticSpeechEvidence(assets: AssetManager) : SpeechGate {
    private val samples = FloatArray(512)
    private val detector = Vad(assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(
        model = "automatic-speech/silero_vad.onnx", threshold = .55f, minSpeechDuration = .25f,
        minSilenceDuration = .15f, windowSize = samples.size), numThreads = 1))
    private var size = 0
    private var positive = false

    override fun observe(frame: ShortArray): Boolean {
        for (sample in frame) {
            samples[size++] = sample / 32768f
            if (size == samples.size) {
                detector.acceptWaveform(samples)
                positive = detector.isSpeechDetected()
                while (!detector.empty()) detector.pop()
                size = 0
            }
        }
        return positive
    }

    override fun close() {
        samples.fill(0f)
        detector.release()
    }
}
