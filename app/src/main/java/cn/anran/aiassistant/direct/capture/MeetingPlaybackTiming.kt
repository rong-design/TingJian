package cn.anran.aiassistant.direct.capture

internal data class AudioFrameTime(val frame: Long, val nanos: Long) {
    fun freshAt(now: Long): Boolean = frame >= 0 && nanos in (now - 500_000_000)..(now + 40_000_000)
    fun timeFor(position: Long, rate: Int): Long = nanos + (position - frame) * 1_000_000_000 / rate
    fun follows(prior: AudioFrameTime, rate: Int): Boolean =
        frame - prior.frame in 1..rate && nanos > prior.nanos &&
            kotlin.math.abs(nanos - prior.timeFor(frame, rate)) <= 20_000_000
}

/** Timing observations for one verified reply. Only counts leave this object. */
internal class MeetingPlaybackTiming {
    companion object { const val MAX_FRAMES = 4096 }

    internal data class Counts(val duringSpeech: Int, val outsideSpeech: Int, val noInputClock: Int, val noOutputClock: Int) {
        val frames get() = duringSpeech + outsideSpeech + noInputClock + noOutputClock
    }

    private val speech = ArrayDeque<LongRange>()
    private var outputRate = 0
    private var previousOutput: AudioFrameTime? = null
    private var outputClock: AudioFrameTime? = null
    private var underrunCount: Int? = null
    private var lastWrite = 0L
    private var uncertainThrough = 0L
    @Volatile private var echoRevision = 0L
    private var duringSpeech = 0
    private var outsideSpeech = 0
    private var noInputClock = 0
    private var noOutputClock = 0

    @Synchronized fun written(rate: Int, first: Long, end: Long, spoken: Boolean) {
        if (rate !in 8_000..48_000 || first < lastWrite || first >= end || end > rate * 60L) return
        if (outputRate != 0 && outputRate != rate) return
        outputRate = rate
        lastWrite = end
        if (!spoken) return
        val previous = speech.lastOrNull()
        speech.addLast(if (previous != null && previous.last + 1 == first)
            speech.removeLast().first until end else first until end)
        if (speech.size > 16) {
            uncertainThrough = maxOf(uncertainThrough, speech.removeFirst().last + 1)
            echoRevision++
        }
    }

    @Synchronized fun outputObservation(stamp: AudioFrameTime?, underruns: Int?, now: Long) {
        val current = stamp?.takeIf { underruns != null && underruns >= 0 && it.frame <= lastWrite && it.freshAt(now) }
        val prior = previousOutput
        val continuous = current != null && prior != null && underruns == underrunCount && current.follows(prior, outputRate)
        if (!continuous && outputClock != null) echoRevision++
        if (!continuous && (current == null || prior != null && (current != prior || underruns != underrunCount))) {
            speech.lastOrNull()?.let { uncertainThrough = maxOf(uncertainThrough, it.last + 1) }
            speech.clear()
        }
        outputClock = current.takeIf { continuous }
        previousOutput = current
        underrunCount = underruns
    }

    @Synchronized fun captured(first: Long, end: Long, clock: AudioFrameTime?, now: Long,
                              echo: MeetingEchoReference? = null,
                              inputCurrent: () -> Boolean = { true }): PlaybackEchoFrame? {
        if (duringSpeech + outsideSpeech + noInputClock + noOutputClock >= MAX_FRAMES) return null
        val captureRate = 16_000
        if (first < 0 || end - first !in 1..320 || clock == null || !clock.freshAt(now) ||
            kotlin.math.abs(clock.frame - end) > captureRate / 2) {
            noInputClock++
            return null
        }
        val receivedFrom = clock.timeFor(first, captureRate)
        val receivedUntil = clock.timeFor(end, captureRate)
        if (receivedFrom < now - 500_000_000 || receivedUntil > now + 40_000_000) {
            noInputClock++
            return null
        }
        val playback = outputClock
        if (playback == null || !playback.freshAt(now) || speech.isEmpty() ||
            uncertainThrough > 0 && receivedFrom < playback.timeFor(uncertainThrough, outputRate)) {
            noOutputClock++
            return null
        }
        val overlaps = speech.any { span ->
            playback.timeFor(span.first, outputRate) < receivedUntil &&
                receivedFrom < playback.timeFor(span.last + 1, outputRate)
        }
        if (overlaps) duringSpeech++ else outsideSpeech++
        if (echo == null || !speech.any {
                playback.timeFor(it.first, outputRate) - 10_000_000 < receivedUntil &&
                    receivedFrom < playback.timeFor(it.last + 1, outputRate) + 100_000_000
            }) return null
        val center = playback.frame + (receivedFrom - playback.nanos) * outputRate / 1_000_000_000.0
        val revision = echoRevision
        return PlaybackEchoFrame(echo, center, outputRate, uncertainThrough) { echoRevision == revision && inputCurrent() }
    }

    @Synchronized fun counts() = Counts(duringSpeech, outsideSpeech, noInputClock, noOutputClock)
}
