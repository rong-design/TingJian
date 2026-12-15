package cn.anran.aiassistant.direct.capture

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import cn.anran.aiassistant.direct.data.SampleRange
import java.io.File
import java.nio.ByteBuffer

internal object AudioImportDecoder {
    private const val CODEC_WAIT_US = 10_000L
    private const val NO_PROGRESS_MS = 15_000L
    private const val MIN_FREE_BYTES = 32L * 1024 * 1024

    /** Caller owns the private staging files and cleans them up if conversion fails. */
    fun convert(source: File, stage: File, checkCurrent: () -> Unit, singlePart: Boolean = false,
                report: (Long, Long?) -> Unit = { _, _ -> }): List<ImportPart> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            val tracks=(0 until extractor.trackCount).filter{
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
            }
            require(tracks.isNotEmpty()){ "IMPORT_AUDIO_TRACK" }
            val codecs=lazy{MediaCodecList(MediaCodecList.REGULAR_CODECS)}
            val (track,decoder)=tracks.firstNotNullOfOrNull{index->
                val candidate=extractor.getTrackFormat(index)
                if(candidate.getString(MediaFormat.KEY_MIME)==MediaFormat.MIMETYPE_AUDIO_RAW){
                    if(runCatching{shape(candidate)}.isSuccess)index to null else null
                }else runCatching{codecs.value.findDecoderForFormat(candidate)}.getOrNull()?.let{index to it}
            }?:error("IMPORT_AUDIO_DECODER")
            val format = extractor.getTrackFormat(track)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(track)
            val duration = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrNull()?.takeIf { it > 0 }
            return AudioImportSegments(stage, singlePart = singlePart).use { wave ->
                var untilCheck = 0L
                val append: (ShortArray, Int) -> Unit = { samples, count ->
                    checkCurrent()
                    if (untilCheck < count * 2L) {
                        untilCheck = 1024L * 1024
                        check(stage.usableSpace >= MIN_FREE_BYTES + untilCheck) { "LOW_STORAGE" }
                    }
                    untilCheck -= count * 2L
                    wave.append(samples, count)
                    report(wave.samples, duration)
                }
                val gaps = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) raw(extractor, format, append, checkCurrent)
                else decode(extractor, format, requireNotNull(decoder), append, checkCurrent)
                check(wave.samples > 0) { "IMPORT_AUDIO_EMPTY" }
                checkCurrent()
                wave.finish(gaps)
            }
        } finally {
            extractor.release()
        }
    }

    private fun raw(extractor: MediaExtractor, format: MediaFormat, append: (ShortArray, Int) -> Unit, checkCurrent: () -> Unit): List<SampleRange> {
        val pcm = converter(format, append)
        val buffer = ByteBuffer.allocateDirect(256 * 1024)
        while (extractor.sampleTrackIndex >= 0) {
            checkCurrent()
            buffer.clear()
            val size = read(extractor, buffer)
            if(size == -1)break
            check(size > 0) { "IMPORT_AUDIO_TRUNCATED" }
            buffer.position(0)
            buffer.limit(size)
            pcm.push(buffer, extractor.sampleTime)
            if(!extractor.advance())break
        }
        pcm.finish()
        return pcm.timelineGaps
    }

    private fun decode(extractor: MediaExtractor, format: MediaFormat, decoderName: String, append: (ShortArray, Int) -> Unit, checkCurrent: () -> Unit): List<SampleRange> {
        val codec = MediaCodec.createByCodecName(decoderName)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var pcm: ImportPcm? = null
            var outputShape: PcmShape? = null
            var inputFinished = false
            var outputFinished = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (!outputFinished) {
                checkCurrent()
                if (!inputFinished) {
                    val input = codec.dequeueInputBuffer(CODEC_WAIT_US)
                    if (input >= 0) {
                        inputFinished = feed(extractor, codec, input)
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                when (val output = codec.dequeueOutputBuffer(info, CODEC_WAIT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val next = shape(codec.outputFormat)
                        check(outputShape == null || next == outputShape) { "IMPORT_PCM_FORMAT_CHANGED" }
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                    else -> if (output >= 0) {
                        try {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val buffer = requireNotNull(codec.getOutputBuffer(output)).duplicate()
                                check(info.offset >= 0 && info.size <= buffer.capacity() - info.offset) { "IMPORT_PCM_FRAME" }
                                buffer.clear()
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                if (pcm == null) {
                                    val current = shape(codec.getOutputFormat(output))
                                    outputShape = current
                                    pcm = ImportPcm(current.rate, current.channels, current.encoding, append)
                                }
                                pcm.push(buffer, info.presentationTimeUs)
                                lastProgress = SystemClock.elapsedRealtime()
                            }
                            outputFinished = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        } finally {
                            codec.releaseOutputBuffer(output, false)
                        }
                    }
                }
                check(outputFinished || SystemClock.elapsedRealtime() - lastProgress < NO_PROGRESS_MS) { "IMPORT_DECODER_TIMEOUT" }
            }
            pcm?.finish()
            return pcm?.timelineGaps.orEmpty()
        } finally {
            codec.release()
        }
    }

    private fun feed(extractor: MediaExtractor, codec: MediaCodec, index: Int): Boolean {
        val buffer = requireNotNull(codec.getInputBuffer(index))
        buffer.clear()
        if (extractor.sampleTrackIndex < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return true
        }
        val size = read(extractor, buffer)
        check(size > 0 && extractor.sampleTime >= 0) { "IMPORT_AUDIO_TRUNCATED" }
        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
        extractor.advance()
        return false
    }

    private fun read(extractor: MediaExtractor, buffer: ByteBuffer): Int {
        val flags = extractor.sampleFlags
        check(flags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0) { "IMPORT_AUDIO_PROTECTED_OR_FRAGMENTED" }
        val size = extractor.readSampleData(buffer, 0)
        check(size <= buffer.capacity()) { "IMPORT_PACKET_LIMIT" }
        return size
    }

    private data class PcmShape(val rate: Int, val channels: Int, val encoding: ImportPcm.Encoding)

    private fun shape(format: MediaFormat): PcmShape {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            else AudioFormat.ENCODING_PCM_16BIT
        return PcmShape(
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
            when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> ImportPcm.Encoding.SIGNED_16
                AudioFormat.ENCODING_PCM_FLOAT -> ImportPcm.Encoding.FLOAT
                else -> error("IMPORT_PCM_FORMAT")
            },
        )
    }

    private fun converter(format: MediaFormat, append: (ShortArray, Int) -> Unit): ImportPcm {
        val shape = shape(format)
        return ImportPcm(shape.rate, shape.channels, shape.encoding, append)
    }
}
