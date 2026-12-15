package cn.anran.aiassistant.direct.strategy

import android.content.res.AssetManager
import cn.anran.aiassistant.direct.capture.OutputPcm
import cn.anran.aiassistant.direct.capture.OutputPcmCodec
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Synthesizes to memory. Audio routing and microphone isolation belong to the caller. */
internal object OfflineChineseSpeech {
    private const val voiceId = 0 // MeloTTS-Chinese: ZH
    private const val sampleRate = 44_100
    private const val maxSamples = sampleRate * 6
    private const val pack = "offline-chinese-voice"

    // Fixed wording from the approved model, rendered once to avoid model warm-up in settings.
    fun audition(assets: AssetManager): OutputPcm =
        assets.open(asset("audition.wav")).use { OutputPcmCodec.wave(it.readBytes()) }
    fun wakePresence(assets: AssetManager): OutputPcm =
        assets.open(asset("wake-presence.wav")).use { OutputPcmCodec.wave(it.readBytes()) }
    fun reminderBrief(assets: AssetManager): OutputPcm =
        assets.open(asset("reminder-brief.wav")).use { OutputPcmCodec.wave(it.readBytes()) }

    fun synthesize(assets: AssetManager, text: String, current: () -> Boolean): OutputPcm {
        require(text.isNotBlank() && text.length <= 180)
        return withEngine(assets, current) { synthesize(it, text, current) }
    }

    /** Reuses one engine and renders the next phrase only when the player requests it. */
    fun <T> reply(assets: AssetManager, text: String, current: () -> Boolean, play: (Iterator<OutputPcm>) -> T): T =
        reply(assets, sequenceOf(text), current, play)

    fun <T> reply(assets: AssetManager, sentences: Sequence<String>, current: () -> Boolean, play: (Iterator<OutputPcm>) -> T,
                  onPrepared: ((String) -> Unit)? = null): T =
        withEngine(assets, current) { engine ->
            fun parts(phrase: String): Sequence<OutputPcm> = sequence {
                val pcm = try { synthesize(engine, phrase, current) }
                catch (long: PhraseTooLong) {
                    val (left, right) = WakeReplyPhrasing.splitOverlong(phrase) ?: throw long
                    yieldAll(parts(left))
                    yieldAll(parts(right))
                    return@sequence
                }
                onPrepared?.invoke(phrase)
                yield(pcm)
            }
            play(sentences.flatMap { WakeReplyPhrasing.phrases(it).asSequence() }.flatMap(::parts).iterator())
        }

    private fun <T> withEngine(assets: AssetManager, current: () -> Boolean, use: (OfflineTts) -> T): T {
        check(current())
        val engine = OfflineTts(
            assetManager = assets,
            config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = asset("model.int8.onnx"),
                        tokens = asset("tokens.txt"),
                        lexicon = asset("lexicon.txt"),
                    ),
                    numThreads = 2,
                ),
                ruleFsts = files("phone.fst", "date.fst", "number.fst"),
            ),
        )
        try {
            check(engine.sampleRate() == sampleRate && voiceId < engine.numSpeakers() && current())
            return use(engine)
        } finally {
            engine.free()
        }
    }

    internal class PhraseTooLong : IllegalStateException("LOCAL_VOICE_CHUNK_TOO_LONG")

    private fun synthesize(engine: OfflineTts, text: String, current: () -> Boolean): OutputPcm {
        check(current())
        var rendered = 0
        var exceeded = false
        var interrupted = false
        val audio = engine.generateWithCallback(text, sid = voiceId, speed = WakeReplyPhrasing.speed(text)) { samples ->
            rendered += samples.size
            exceeded = exceeded || rendered > maxSamples
            interrupted = interrupted || !current()
            if (exceeded || interrupted) 0 else 1
        }
        check(!interrupted && current())
        if (exceeded) throw PhraseTooLong()
        return pcm(audio.samples, audio.sampleRate)
    }

    internal fun pcm(samples: FloatArray, rate: Int): OutputPcm {
        require(rate == sampleRate && samples.size in 1..maxSamples)
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            require(sample.isFinite())
            bytes.putShort((sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort())
        }
        return OutputPcm(rate, 1, bytes.array())
    }

    private fun asset(name: String) = "$pack/$name"

    private fun files(vararg names: String) = names.joinToString(",", transform = ::asset)
}
