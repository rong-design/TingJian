package cn.anran.aiassistant.direct.capture

import android.content.res.AssetManager
import cn.anran.aiassistant.direct.data.AssistantSourceEvidence
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal interface WakeWordEngine : AutoCloseable {
    fun push(pcm: ShortArray): WakeTokenOffsets?
    fun reset()
}

internal data class WakeTokenOffsets(val first: Long, val last: Long)

internal data class PositionedWake(val through: Long, val firstToken: Long?, val lastToken: Long?)

internal data class LocalWakeObservation(val captureOwner: String, val dataGeneration: Long, val scopeRevision: Long,
                                         val position: MeetingWakeAnchor.Position, val discussion: MeetingDiscussion? = null,
                                         val airtableVisibility: Long? = null, val original: AssistantSourceEvidence? = null,
                                         val continuation: DiscussionContinuation? = null)

internal object LocalWakeAccess {
    const val SETTING = "local_assistant_wake_mode"
    const val STANDBY_REVISION = "local_assistant_standby_revision"
    const val TEXT_SETTING = "local_assistant_cloud_answer"
    const val SEARCH_SETTING = "local_assistant_public_search"
    const val HISTORY_SETTING = "local_assistant_offline_lookup"
    const val OFF = "OFF"
    const val CAPTURE_ONLY = "CAPTURE_ONLY"
    const val STANDBY = "STANDBY"
    fun scope(mode: String?) = when (mode) {
        null, CAPTURE_ONLY -> CAPTURE_ONLY
        STANDBY -> STANDBY
        else -> OFF
    }
    fun acceptsCapture(mode: String?) = scope(mode) != OFF
    fun acceptsStandby(mode: String?) = scope(mode) == STANDBY
    fun standbyToken(settings: Map<String, *>): String? =
        if (acceptsStandby(settings[SETTING] as? String)) settings[STANDBY_REVISION] as? String ?: "legacy"
        else null

    fun authorizesStandby(settings: Map<String, *>, requested: String?): Boolean =
        requested != null && requested == standbyToken(settings)

    fun authorizesIdleQuestion(settings: Map<String, *>, mode: String, requested: String?,
                               observedRevision: String?): Boolean =
        settings[STANDBY_REVISION] == observedRevision && when (mode) {
            "MONITORING" -> acceptsCapture(settings[SETTING] as? String)
            "WAKE_STANDBY" -> authorizesStandby(settings, requested)
            else -> false
        }
}

internal class LocalWakeEpoch {
    @Volatile var version = 0L
        private set

    @Synchronized
    fun advance(after: () -> Unit = {}) { version++; after() }

    @Synchronized
    fun ifCurrent(expected: Long, action: () -> Unit) {
        if (version == expected) action()
    }
}

/** Decodes one copy of the verified microphone PCM away from the recorder thread. */
internal class LocalWakeDetector(
    openEngine: () -> WakeWordEngine,
    private val onWake: (PositionedWake) -> Unit,
    private val onUnavailable: () -> Unit,
    private val onMeetingWake: (PositionedWake, MeetingWakeAnchor) -> Unit = { _, _ -> },
) : AutoCloseable {
    private data class Frame(val pcm: ShortArray, val through: Long, val generation: Long, val phraseLead: List<ShortArray>?,
                             val meeting: MeetingWakeAnchor?) {
        fun wipe() { pcm.fill(0); phraseLead?.forEach { it.fill(0) } }
    }
    private val frames = ArrayBlockingQueue<Frame>(32)
    private val latest = AtomicLong()
    val decodedThrough = AtomicLong(-1)
    private val generation = LocalWakeEpoch()
    private val closed = AtomicBoolean()
    private val initialized = AtomicBoolean()
    val ready get() = initialized.get() && !closed.get()
    val finished get() = !reader.isAlive

    private val reader = Thread({
        try {
            openEngine().use { engine ->
                initialized.set(true)
                var previousThrough = -1L
                var previousGeneration = -1L
                var streamStart = 0L
                var restart = false
                while (!closed.get()) {
                    val frame = frames.take()
                    try {
                        if (frame.generation != generation.version) continue
                        check(latest.get() - frame.through <= MAX_BACKLOG_SAMPLES) { "WAKE_DECODER_LAGGED" }
                        val gap = previousGeneration == frame.generation && previousThrough >= 0 &&
                            previousThrough != frame.through - frame.pcm.size
                        if (gap) check(previousThrough < frame.through - frame.pcm.size) { "WAKE_DECODER_REVERSED_FRAMES" }
                        val lead = frame.phraseLead.takeUnless { gap }
                        if (previousGeneration != frame.generation || restart || lead != null || gap) {
                            if (previousThrough >= 0) engine.reset()
                            streamStart = frame.through - frame.pcm.size - (lead?.sumOf { it.size } ?: 0)
                            lead?.forEach { engine.push(it) }
                            restart = false
                        }
                        previousThrough = frame.through
                        previousGeneration = frame.generation
                        val offsets = engine.push(frame.pcm)
                        generation.ifCurrent(frame.generation) {
                            if (!closed.get()) {
                                check(latest.get() - frame.through <= MAX_BACKLOG_SAMPLES) { "WAKE_DECODER_LAGGED" }
                                if (offsets != null) {
                                    val hit = position(streamStart, frame.through, offsets)
                                    if (frame.meeting == null) onWake(hit) else onMeetingWake(hit, frame.meeting)
                                }
                                decodedThrough.set(frame.through)
                            }
                        }
                        if (offsets != null) restart = true
                    } finally {
                        frame.wipe()
                    }
                }
            }
        } catch (_: InterruptedException) {
            reportUnavailable()
        } catch (_: LinkageError) {
            reportUnavailable()
        } catch (_: Exception) {
            reportUnavailable()
        } finally {
            closed.set(true)
            wipeQueue()
        }
    }, "local-wake-word")

    init {
        reader.isDaemon = true
        reader.start()
    }

    private fun reportUnavailable() {
        if (!closed.get()) runCatching(onUnavailable)
    }

    fun offer(pcm: ShortArray, through: Long, phraseLead: List<ShortArray>? = null,
              meeting: MeetingWakeAnchor? = null): Boolean {
        if (closed.get() || pcm.isEmpty() || pcm.size > MAX_FRAME_SAMPLES || through < pcm.size) return false
        val current = generation.version
        latest.set(through)
        val frame = Frame(pcm.copyOf(), through, current, phraseLead?.map { it.copyOf() }, meeting)
        if (!frames.offer(frame)) {
            frame.wipe()
            return false
        }
        if (closed.get() || current != generation.version) {
            if (frames.remove(frame)) frame.wipe()
            return false
        }
        return true
    }

    fun discardPending() {
        generation.advance()
        decodedThrough.set(-1)
        wipeQueue()
    }

    private fun wipeQueue() {
        while (true) (frames.poll() ?: return).wipe()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        discardPending()
        reader.interrupt()
    }

    companion object {
        const val MAX_FRAME_SAMPLES = 640
        const val MAX_BACKLOG_SAMPLES = 12_800

        fun position(streamStart: Long, through: Long, offsets: WakeTokenOffsets): PositionedWake {
            val available = through - streamStart
            // Sherpa may rebase its timestamp internally after silence. Only forward
            // coordinates that still align to this short microphone interval.
            val current = offsets.first >= 0 && offsets.last >= offsets.first &&
                offsets.last <= available && available - offsets.last <= MAX_BACKLOG_SAMPLES
            return if (current) PositionedWake(through, streamStart + offsets.first, streamStart + offsets.last)
            else PositionedWake(through, null, null)
        }
    }
}

internal class SherpaWakeWordEngine(assets: AssetManager) : WakeWordEngine {
    private val kws: KeywordSpotter
    private var stream: com.k2fsa.sherpa.onnx.OnlineStream

    init {
        val encoder = "local-wake-word/encoder.int8.onnx"
        val decoder = "local-wake-word/decoder.onnx"
        val joiner = "local-wake-word/joiner.int8.onnx"
        val tokens = "local-wake-word/tokens.txt"
        val keywords = "local-wake-word/keywords.txt"
        for (file in listOf(encoder, decoder, joiner, tokens, keywords)) assets.open(file).use { check(it.available() > 0) }
        kws = KeywordSpotter(assets, KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = encoder, decoder = decoder, joiner = joiner),
                tokens = tokens, numThreads = 1,
            ),
            keywordsFile = keywords, keywordsScore = 2f, keywordsThreshold = 0.25f, maxActivePaths = 4, numTrailingBlanks = 1,
        ))
        stream = try { kws.createStream() } catch (error: Exception) {
            kws.release()
            throw error
        }
    }

    override fun push(pcm: ShortArray): WakeTokenOffsets? {
        stream.acceptWaveform(FloatArray(pcm.size) { pcm[it] / 32768f }, 16_000)
        while (kws.isReady(stream)) {
            kws.decode(stream)
            val result = kws.getResult(stream)
            if (result.keyword != "XIAOTING") continue
            val first = result.timestamps.firstOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: return WakeTokenOffsets(-1, -1)
            val last = result.timestamps.lastOrNull()?.takeIf { it.isFinite() && it >= first } ?: return WakeTokenOffsets(-1, -1)
            return WakeTokenOffsets((first * 16_000).toLong(), (last * 16_000).toLong())
        }
        return null
    }

    override fun reset() {
        val replacement = kws.createStream()
        stream.release()
        stream = replacement
    }

    override fun close() {
        try { stream.release() } finally { kws.release() }
    }
}
