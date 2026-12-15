package cn.anran.aiassistant.direct.capture

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Holds a bounded history of the app's own rendered speech. No microphone sound is stored here. */
internal class MeetingEchoReference {
    private val lock = ReentrantLock()
    private val samples = ShortArray(48_000 * 2)
    private var rate = 0
    private var first = 0L
    private var end = 0L
    @Volatile private var closed = false
    val open get() = !closed

    fun written(pcm: ByteArray, offset: Int, count: Int, channels: Int, sampleRate: Int, start: Long) {
        if (!lock.tryLock()) return
        try {
            if (closed) return
            if (end != start || rate != sampleRate) first = start
            rate = sampleRate
            val frames = count / (channels * 2)
            for (index in 0 until frames) {
                val at = offset + index * channels * 2
                val left = pcm.shortAt(at)
                val mono = if (channels == 1) left else (left + pcm.shortAt(at + 2)) / 2
                samples[((start + index) % samples.size).toInt()] = mono.toShort()
            }
            end = start + frames
            first = maxOf(first, end - samples.size)
        } finally {
            lock.unlock()
        }
    }

    fun window(center: Double, sampleRate: Int, uncertainThrough: Long): ShortArray? {
        if (!lock.tryLock()) return null
        try {
            if (closed || rate != sampleRate || end <= first + 1) return null
            val step = rate / 16_000.0
            val from = maxOf(first, uncertainThrough)
            val lo = maxOf(-1_600, ceil((from - center) / step).toInt())
            val hi = minOf(480, ceil((end - 1 - center) / step).toInt())
            if (hi - lo < 320) return null
            return ShortArray(hi - lo) { offset ->
                val position = center + (lo + offset) * step
                val left = position.toLong()
                val fraction = position - left
                val a = samples[(left % samples.size).toInt()]
                val b = samples[((left + 1) % samples.size).toInt()]
                (a + (b - a) * fraction).roundToInt().toShort()
            }
        } finally {
            lock.unlock()
        }
    }

    fun close() = lock.withLock {
        closed = true
        samples.fill(0)
        first = 0
        end = 0
    }
}

internal data class PlaybackEchoFrame(
    val reference: MeetingEchoReference,
    val center: Double,
    val outputRate: Int,
    val uncertainThrough: Long,
    val onMeasured: ((EchoFrameMatch) -> Unit)? = null,
    val isCurrent: () -> Boolean = { true },
) {
    fun reduce(pcm: ByteArray) {
        if (!isCurrent()) return
        val window = reference.window(center, outputRate, uncertainThrough) ?: return
        val candidate = pcm.copyOf()
        try {
            val match = MeetingEchoReduction.measure(candidate, window)
            if (reference.open && isCurrent()) {
                if (match == EchoFrameMatch.REDUCED || match == EchoFrameMatch.MATCHED) candidate.copyInto(pcm)
                if (match != null) onMeasured?.invoke(match)
            }
        } finally {
            candidate.fill(0)
            window.fill(0)
        }
    }
}

internal enum class EchoFrameMatch { REDUCED, MATCHED, QUIET }

/** Fits and validates a playback waveform before reducing its contribution to an ASR-only copy. */
internal object MeetingEchoReduction {
    private const val count = 320
    private const val train = count / 2
    private const val minPower = 48.0 * 48.0
    private data class Tap(val delay: Int, val dot: Double, val power: Double)

    fun reduce(pcm: ByteArray, playback: ShortArray): Boolean =
        measure(pcm, playback).let { it == EchoFrameMatch.REDUCED || it == EchoFrameMatch.MATCHED }

    fun measure(pcm: ByteArray, playback: ShortArray): EchoFrameMatch? {
        if (pcm.size != count * 2 || playback.size !in count..2_080) return null
        val input = DoubleArray(count) { pcm.shortAt(it * 2).toDouble() }
        if (input.all { kotlin.math.abs(it) <= 24.0 }) return EchoFrameMatch.QUIET
        if (input.any { it <= -32_760 || it >= 32_760 }) return null
        val first = best(input, playback) ?: return null
        val firstGain = first.dot / first.power
        if (firstGain !in 0.02..4.0) return null
        val residual = DoubleArray(train) { input[it] - firstGain * playback[first.delay + it] }
        val second = best(residual, playback, first.delay)
        var gainA = firstGain
        var gainB = 0.0
        if (second != null) {
            var shared = 0.0
            var inputB = 0.0
            for (i in 0 until train step 2) {
                shared += playback[first.delay + i].toDouble() * playback[second.delay + i]
                inputB += input[i] * playback[second.delay + i]
            }
            val determinant = first.power * second.power - shared * shared
            if (determinant > first.power * second.power * 0.1) {
                val a = (second.power * first.dot - shared * inputB) / determinant
                val b = (first.power * inputB - shared * first.dot) / determinant
                if (a in 0.02..4.0 && b in 0.02..a) {
                    gainA = a
                    gainB = b
                }
            }
        }
        fun prediction(i: Int) = gainA * playback[first.delay + i] + gainB * playback[(second?.delay ?: first.delay) + i]
        var fittedPower = 0.0
        var sourcePower = 0.0
        var correlation = 0.0
        for (i in train until count) {
            val fit = prediction(i)
            fittedPower += fit * fit
            sourcePower += input[i] * input[i]
            correlation += input[i] * fit
        }
        if (fittedPower < minPower * train || sourcePower < minPower * train ||
            correlation < 0.97 * sqrt(sourcePower * fittedPower) || fittedPower !in sourcePower * 0.6..sourcePower * 1.5) return null
        val playbackOnly = (0 until count).all { i -> kotlin.math.abs(input[i] - prediction(i)) <= 32.0 }
        for (i in 0 until count) {
            val mix = minOf(1.0, i / 16.0, (count - 1 - i) / 16.0) * 0.85
            val reduced = (input[i] - prediction(i) * mix).roundToInt().coerceIn(-32_768, 32_767)
            pcm[i * 2] = reduced.toByte()
            pcm[i * 2 + 1] = (reduced shr 8).toByte()
        }
        return if (playbackOnly) EchoFrameMatch.MATCHED else EchoFrameMatch.REDUCED
    }

    private fun best(input: DoubleArray, reference: ShortArray, excluding: Int = -10_000): Tap? {
        var winner: Tap? = null
        var score = 0.0
        val last = reference.size - count
        fun compare(delay: Int) {
            if (kotlin.math.abs(delay - excluding) < 12) return
            var dot = 0.0
            var power = 0.0
            for (i in 0 until train step 2) {
                val sample = reference[delay + i].toDouble()
                dot += input[i] * sample
                power += sample * sample
            }
            if (power < minPower * train / 2 || dot <= 0) return
            val strength = dot * dot / power
            if (strength > score) { score = strength; winner = Tap(delay, dot, power) }
        }
        for (delay in 0..last step 4) compare(delay)
        val coarse = winner?.delay ?: return null
        for (delay in maxOf(0, coarse - 3)..minOf(last, coarse + 3)) compare(delay)
        return winner
    }
}

private fun ByteArray.shortAt(offset: Int): Int =
    ((this[offset].toInt() and 0xff) or (this[offset + 1].toInt() shl 8)).toShort().toInt()
