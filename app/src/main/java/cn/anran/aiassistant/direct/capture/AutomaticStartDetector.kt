package cn.anran.aiassistant.direct.capture

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.AudioTagging
import com.k2fsa.sherpa.onnx.AudioTaggingConfig
import com.k2fsa.sherpa.onnx.AudioTaggingModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerAudioTaggingModelConfig
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference

internal interface SpeechGate : AutoCloseable {
    fun observe(frame: ShortArray): Boolean
}

internal interface SpeechTagger : AutoCloseable {
    fun isSpeech(samples: FloatArray): Boolean
}

internal class ZipformerSpeechTagger(assets: AssetManager) : SpeechTagger {
    private val tagger = AudioTagging(assets, AudioTaggingConfig(
        model = AudioTaggingModelConfig(
            zipformer = OfflineZipformerAudioTaggingModelConfig("automatic-speech/zipformer-small.int8.onnx"),
            numThreads = 1,
        ),
        labels = "automatic-speech/class_labels_indices.csv",
        topK = 527,
    ))

    override fun isSpeech(samples: FloatArray): Boolean {
        val stream = tagger.createStream()
        try {
            stream.acceptWaveform(samples, 16_000)
            val events = tagger.compute(stream, 527)
            check(events.size == 527)
            return events.any { speechCategory(it.name, it.prob) }
        } finally {
            stream.release()
        }
    }

    override fun close() = tagger.release()

    companion object {
        private val categories = setOf(
            "Speech", "Male speech, man speaking", "Female speech, woman speaking",
            "Child speech, kid speaking", "Conversation", "Narration, monologue",
            "Whispering", "Speech synthesizer",
        )

        fun speechCategory(name: String, probability: Float) = name in categories && probability in .50f..1f
    }
}

/** One non-overlapping 240 ms vote at a time. Zero padding exists only in the classifier input. */
internal class SpeechLookback {
    private val history = FloatArray(80_000)
    private var next = 0
    private var frames = 0
    private var positives = 0

    fun append(frame: ShortArray, speech: Boolean): Boolean {
        require(frame.size == 320)
        for (sample in frame) {
            history[next++] = sample / 32768f
            if (next == history.size) next = 0
        }
        if (speech) positives++
        if (++frames < 12) return false
        val candidate = positives >= 4
        frames = 0
        positives = 0
        return candidate
    }

    fun snapshot(): FloatArray {
        val result = FloatArray(history.size)
        history.copyInto(result, 0, next)
        history.copyInto(result, history.size - next, 0, next)
        return result
    }

    fun clear() {
        history.fill(0f)
        next = 0
        positives = 0
        frames = 0
    }
}

/** A detector belongs to exactly one uninterrupted monitoring interval. Its results never
 * call into CaptureService. Only the current capture owner can consume a confirmation. */
internal class AutomaticStartDetector(
    private val openGate: () -> SpeechGate,
    private val openTagger: () -> SpeechTagger,
    private val gateExecutor: Executor = gates,
    private val tagExecutor: Executor = tags,
    private val sessionLimit: Semaphore? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val pending = mutableSetOf<ShortArray>()
    private data class Window(val samples: FloatArray, val through: Long)
    private val windows = ArrayDeque<Window>()
    private val classifying = AtomicReference<Long?>()
    private val confirmed = AtomicReference<Long?>()
    private val lookback = SpeechLookback()
    private var gate: SpeechGate? = null
    private var tagger: SpeechTagger? = null
    @Volatile private var failed = false

    init {
        check(sessionLimit?.tryAcquire() != false) { "PREVIOUS_DETECTOR_STILL_RUNNING" }
    }

    fun observe(frame: ShortArray, through: Long): Long? {
        check(!failed && !closed.get()) { "AUTOMATIC_DETECTOR_UNAVAILABLE" }
        classifying.get()?.let { check(through - it <= MAX_LAG) { "AUTOMATIC_TAGGING_LATE" } }
        val hit = confirmed.getAndSet(null)?.takeIf { through - it in 0..MAX_LAG }
        // A stalled native call must never block AudioRecord or grow a queue without bound.
        val input = synchronized(pending) {
            check(pending.size < MAX_PENDING) { "AUTOMATIC_DETECTOR_LATE" }
            frame.copyOf().also { pending.add(it) }
        }
        gateExecutor.execute {
            try {
                synchronized(pending) { pending.remove(input) }
                if (closed.get() || failed) return@execute
                val detector = gate ?: openGate().also { gate = it }
                if (lookback.append(input, detector.observe(input)) && !closed.get()) {
                    queueWindow(Window(lookback.snapshot(), through))
                }
            } catch (_: Exception) {
                failed = true
            } catch (_: LinkageError) {
                failed = true
            } catch (_: OutOfMemoryError) {
                failed = true
            } finally {
                input.fill(0)
            }
        }
        return hit
    }

    private fun queueWindow(window: Window) {
        synchronized(windows) {
            if (closed.get()) {
                window.samples.fill(0f)
                return
            }
            // Retain the next vote during a slow first inference. Coalesce further pressure
            // to the latest vote, without retaining an unbounded number of 5-second copies.
            if (windows.size == 3) windows.removeLast().samples.fill(0f)
            windows.addLast(window)
            if (!classifying.compareAndSet(null, window.through)) return
        }
        tagExecutor.execute {
            while (true) {
                val candidate = synchronized(windows) {
                    if (windows.isEmpty() || failed || closed.get()) {
                        classifying.set(null)
                        return@execute
                    }
                    windows.removeFirst().also { classifying.set(it.through) }
                }
                try {
                    val model = tagger ?: openTagger().also { tagger = it }
                    if (!closed.get() && model.isSpeech(candidate.samples) && !closed.get()) {
                        // A previous positive may have aged out of the selected recording pre-roll.
                        // Capture owns the final decision and cancels the queue only after accepting it.
                        confirmed.set(candidate.through)
                    }
                } catch (_: Exception) {
                    failed = true
                } catch (_: LinkageError) {
                    failed = true
                } catch (_: OutOfMemoryError) {
                    failed = true
                } finally {
                    candidate.samples.fill(0f)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        confirmed.set(null)
        synchronized(pending) {
            pending.forEach { it.fill(0) }
            pending.clear()
        }
        synchronized(windows) {
            windows.forEach { it.samples.fill(0f) }
            windows.clear()
        }
        // Order teardown after all gate submissions, including a classification already being queued.
        gateExecutor.execute {
            lookback.clear()
            runCatching { gate?.close() }
            gate = null
            tagExecutor.execute {
                runCatching { tagger?.close() }
                tagger = null
                sessionLimit?.release()
            }
        }
    }

    companion object {
        private val sessions = Semaphore(2)

        fun open(assets: AssetManager) = AutomaticStartDetector(
            openGate = { AutomaticSpeechEvidence(assets) },
            openTagger = { ZipformerSpeechTagger(assets) },
            sessionLimit = sessions,
        )

        private const val MAX_PENDING = 100
        private const val MAX_LAG = 32_000L
        private val gates = Executors.newSingleThreadExecutor { Thread(it, "monitor-silero") }
        private val tags = Executors.newSingleThreadExecutor { Thread(it, "monitor-tagging") }
    }
}
