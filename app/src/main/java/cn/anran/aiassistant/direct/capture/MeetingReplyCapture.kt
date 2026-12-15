package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.SampleRange
import java.util.concurrent.atomic.AtomicReference

/** Captured frames observed while PCM was being rendered, not a claim about acoustic echo. */
internal class MeetingReplyCapture(private val logical: String, private val recording: String,
                                   val streamedEcho: StreamedReplyEcho? = null) {
    val timing = MeetingPlaybackTiming()
    val echoEvidence = MeetingEchoEvidence()
    @Volatile var echo: MeetingEchoReference? = null
    private data class State(val started: Boolean = false, val stopped: Boolean = false, val range: SampleRange? = null)
    private val state = AtomicReference(State())

    fun started() { state.updateAndGet { if (it.stopped) it else it.copy(started = true) } }
    fun stopped() { state.updateAndGet { if (it.stopped) it else it.copy(stopped = true) } }
    /** The guard can follow the conversation through rotation. The receipt remains in its original part. */
    fun track(logical: String?, recording: String?, start: Long, end: Long): Boolean {
        if (this.logical != logical || recording == null) return false
        return state.updateAndGet { prior ->
            if (!prior.started || prior.stopped || this.recording != recording) prior
            else prior.copy(range = SampleRange(prior.range?.start ?: start, end))
        }.started
    }

    fun observed(): SampleRange? = state.get().range
    fun began(): Boolean = state.get().started
    /** Call with a published output mask. The first accepted PCM callback may still be in flight. */
    fun crossesInto(logical: String, part: String) = this.logical == logical && recording != part
    fun observeInput(part: String, first: Long, end: Long, clock: AudioFrameTime?, now: Long,
                     allowReduction: Boolean = false, inputCurrent: () -> Boolean = { true },
                     sampleStart: Long? = null): PlaybackEchoFrame? {
        if (part != recording) return null
        val observation = timing.captured(first, end, clock, now, echo.takeIf { allowReduction }, inputCurrent)
        if (observation == null || sampleStart == null || end - first != 320L) return observation
        val streamed = streamedEcho?.witness(observation.center, observation.outputRate)
        return observation.copy(onMeasured = {
            echoEvidence.record(sampleStart, it)
            streamed?.invoke(sampleStart, it)
        })
    }
}
