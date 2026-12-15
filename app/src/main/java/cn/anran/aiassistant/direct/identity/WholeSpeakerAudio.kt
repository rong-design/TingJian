package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.capture.CheckedRecordingSource
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.data.SampleRange
import java.io.IOException

/** Reads one physical part. The caller commits its evidence only after the entire part was checked. */
internal object WholeSpeakerAudio {
    fun read(
        source: CheckedRecordingSource,
        samples: Long,
        ranges: List<SampleRange>,
        current: () -> Boolean,
        consume: (index: Int, pcm: ByteArray) -> Unit,
    ): Boolean {
        val excerpt = checkedRead { WaveExcerpt(source.file, 0, samples, samples) } ?: return false
        try {
            val hashes = source.recoveredSha256?.let { expected ->
                checkedRead { excerpt.verifiedCropHashes(ranges, expected, current) } ?: return false
            }
            for ((index, range) in ranges.withIndex()) {
                if (!current()) return false
                val pcm = checkedRead { excerpt.readVerifiedCrops(listOf(range), 48_000, hashes, current) }
                    ?.get(range) ?: return false
                try {
                    consume(index, pcm)
                } finally {
                    pcm.fill(0)
                }
            }
            return true
        } finally {
            checkedRead { excerpt.close() }
        }
    }

    private fun <T> checkedRead(action: () -> T): T? = try {
        action()
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
