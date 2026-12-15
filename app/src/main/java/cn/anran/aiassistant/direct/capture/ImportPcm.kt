package cn.anran.aiassistant.direct.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder
import cn.anran.aiassistant.direct.data.SampleRange
import kotlin.math.roundToInt

/** Converts decoded interleaved PCM to the sample clock used by recordings and their citations. */
internal class ImportPcm(
    private val inputRate: Int,
    private val channels: Int,
    private val encoding: Encoding,
    private val append: (ShortArray, Int) -> Unit,
) {
    enum class Encoding(val bytes: Int) { SIGNED_16(2), FLOAT(4) }

    init {
        require(inputRate in 8_000..384_000 && channels in 1..32) { "IMPORT_PCM_FORMAT" }
    }

    private val output = ShortArray(4096)
    private var outputCount = 0
    private var covered = 0
    private var weighted = 0L
    private var done = false
    private var originUs: Long? = null
    private var nextFrame = 0L
    private val gaps = mutableListOf<SampleRange>()
    val timelineGaps: List<SampleRange> get() = gaps.toList()

    fun push(buffer: ByteBuffer, presentationTimeUs: Long) {
        check(!done)
        val input = buffer.slice().order(ByteOrder.nativeOrder())
        val stride = encoding.bytes * channels
        require(input.remaining() % stride == 0) { "IMPORT_PCM_FRAME" }
        if (!input.hasRemaining()) return
        val frames = input.remaining() / stride
        require(presentationTimeUs >= 0) { "IMPORT_AUDIO_TIMELINE" }
        val origin = originUs ?: presentationTimeUs.also { originUs = it }
        val elapsedUs = presentationTimeUs - origin
        require(elapsedUs >= -1000) { "IMPORT_AUDIO_TIMELINE" }
        // Limit multiplication to a representable sample clock. Physical WAV limits
        // apply to the sink, never to the duration of the source track.
        require(elapsedUs <= (Long.MAX_VALUE - 500_000) / inputRate) { "IMPORT_AUDIO_TIMELINE" }
        val position = (elapsedUs * inputRate + 500_000) / 1_000_000
        val delta = position - nextFrame
        // Container timestamps may have millisecond precision. Compare to the absolute
        // frame cursor so rounding on each packet never accumulates.
        val tolerance = (inputRate + 999) / 1000
        require(delta >= -tolerance) { "IMPORT_AUDIO_TIMELINE" }
        val missing = if (delta > tolerance) delta else 0L
        require(nextFrame + missing + frames <= (Long.MAX_VALUE - inputRate) / WaveHeader.RATE) { "IMPORT_AUDIO_TIMELINE" }
        if (missing > 0) {
            // A broken timestamp must not create hours of synthesized audio.
            require(missing < inputRate * 4L * 3600) { "IMPORT_AUDIO_TIMELINE" }
            // Pad small packet gaps in place without turning each one into a new
            // billable cloud request. Keep explicit boundaries for longer gaps.
            if (missing >= inputRate) {
                require(gaps.size < 999) { "IMPORT_TIMELINE_GAP_LIMIT" }
                gaps += SampleRange(outputFrame(nextFrame), outputFrame(position))
            }
            padSilence(missing)
        }
        nextFrame += missing + frames
        while (input.hasRemaining()) {
            var sum = 0
            repeat(channels) {
                sum += when (encoding) {
                    Encoding.SIGNED_16 -> input.short.toInt()
                    Encoding.FLOAT -> floatSample(input.float)
                }
            }
            writeFrame(sum / channels)
        }
    }

    private fun outputFrame(inputFrame: Long) =
        (inputFrame * WaveHeader.RATE + inputRate / 2) / inputRate

    private fun padSilence(frames: Long) {
        var units = frames * WaveHeader.RATE
        if (covered > 0) {
            val take = minOf(units, (inputRate - covered).toLong()).toInt()
            covered += take
            units -= take
            if (covered != inputRate) return
            emit((weighted / inputRate).toShort())
            weighted = 0
            covered = 0
        }
        var zeros = units / inputRate
        while (zeros > 0) {
            val count = minOf(zeros, (output.size - outputCount).toLong()).toInt()
            output.fill(0, outputCount, outputCount + count)
            outputCount += count
            if (outputCount == output.size) flush()
            zeros -= count
        }
        covered = (units % inputRate).toInt()
    }

    fun finish() {
        check(!done)
        done = true
        // Round a final partial sample to the nearest output frame.
        if (covered * 2 >= inputRate) emit((weighted / covered).toShort())
        flush()
    }

    private fun writeFrame(sample: Int) {
        // The shared integer timebase avoids rounding drift at rates such as 44.1 kHz.
        var remaining = WaveHeader.RATE
        while (remaining > 0) {
            val take = minOf(remaining, inputRate - covered)
            weighted += sample.toLong() * take
            covered += take
            remaining -= take
            if (covered == inputRate) {
                emit((weighted / inputRate).toShort())
                covered = 0
                weighted = 0L
            }
        }
    }

    private fun emit(sample: Short) {
        output[outputCount++] = sample
        if (outputCount == output.size) flush()
    }

    private fun flush() {
        if (outputCount > 0) append(output, outputCount)
        outputCount = 0
    }

    private fun floatSample(value: Float): Int {
        require(value.isFinite()) { "IMPORT_PCM_FRAME" }
        return (value.coerceIn(-1f, 1f) * 32768).roundToInt().coerceAtMost(32767)
    }
}
