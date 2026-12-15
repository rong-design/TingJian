package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.SampleRange
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.text.Normalizer
import java.util.Locale

internal data class ImportPart(val file: File, val samples: Long, val gaps: List<SampleRange>, val digest: String)

/** One continuous resampler feeds the sink. A frame on a boundary belongs to the next WAV. */
internal class AudioImportSegments(
    private val stage: File,
    private val limit: Long = FOUR_HOURS,
    private val singlePart: Boolean = false,
) : Closeable {
    companion object {
        const val FOUR_HOURS = 4L * 3600 * WaveHeader.RATE
    }

    init { require(limit in 1..FOUR_HOURS) }

    private val parts = mutableListOf<ImportPart>()
    private val digest = java.security.MessageDigest.getInstance("SHA-256")
    private var wave: WaveFile? = null
    var samples = 0L
        private set

    fun append(pcm: ShortArray, count: Int) {
        require(count in 0..pcm.size)
        var at = 0
        while (at < count) {
            check(!singlePart || parts.isEmpty()) { "SEGMENT_LIMIT" }
            val current = wave ?: WaveFile(File(stage, "part-" + parts.size + ".wav.part"),
                null, periodicCheckpoint = false, importedDigest = digest).also { wave = it }
            val take = minOf((count - at).toLong(), limit - current.samples).toInt()
            current.append(if (at == 0) pcm else pcm.copyOfRange(at, at + take), take)
            at += take
            samples += take
            if (current.samples == limit) seal(current)
        }
    }

    private fun seal(current: WaveFile) {
        parts += ImportPart(current.finish(), current.samples, emptyList(), WavePreservation.hex(digest.digest()))
        wave = null
    }

    fun finish(gaps: List<SampleRange>): List<ImportPart> {
        check(samples > 0) { "IMPORT_AUDIO_EMPTY" }
        wave?.let(::seal)
        check(parts.sumOf { it.samples } == samples)
        return parts.mapIndexed { index, part ->
            val start = index * limit
            part.copy(gaps = gaps.mapNotNull { gap ->
                val from = maxOf(gap.start, start)
                val to = minOf(gap.end, start + part.samples)
                if (to > from) SampleRange(from - start, to - start) else null
            })
        }
    }

    override fun close() { wave?.close() }
}

internal object AudioImportTime {
    // Require a complete date and time, never a bare date or digits embedded in a phone number.
    private val timestamp = Regex(
        """(?<![\d+])((?:19|20)\d{2})[-_.年]?(\d{2})[-_.月]?(\d{2})[日 Tt_-]*(\d{2})[:._时-]?(\d{2})(?:[:._分-]?(\d{2}))?(?:分|秒)?(?!\d)"""
    )
    private val extension = Regex("""\.[a-zA-Z][a-zA-Z0-9]{0,9}$""")
    private val compact = listOf("uuuuMMdd'T'HHmmss.SSSX", "uuuuMMdd'T'HHmmssX", "uuuuMMdd'T'HHmmss.SSSXXX",
        "uuuuMMdd'T'HHmmssXXX").map { DateTimeFormatter.ofPattern(it, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT) }

    private fun local(value: String, zone: ZoneId): Long? = timestamp.findAll(value).lastOrNull()?.let { match ->
        runCatching {
            require(match.range.last == value.lastIndex)
            val n = match.groupValues.drop(1).map { it.ifBlank { "0" }.toInt() }
            val date = LocalDateTime.of(n[0], n[1], n[2], n[3], n[4], n[5])
            val offset = zone.rules.getValidOffsets(date).single()
            date.toInstant(offset).toEpochMilli()
        }.getOrNull()
    }

    private fun metadataDate(value: String, zone: ZoneId): Long? =
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
            ?: compact.firstNotNullOfOrNull { formatter -> runCatching {
                Instant.from(formatter.parse(value)).toEpochMilli()
            }.getOrNull() }
            ?: local(value, zone)

    data class Start(val at: Long, val estimated: Boolean, val known: Boolean)

    fun fromName(name: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val stem = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).replace(extension, "").trimEnd()
        return local(stem, zone)?.takeIf { it in 1..now }
    }

    fun resolve(name: String, date: String?, modified: Long?, durationMs: Long, now: Long,
                zone: ZoneId = ZoneId.systemDefault()): Start {
        fun Long.valid() = this in 1..now
        val exact = fromName(name, now, zone) ?: date?.trim()?.let { metadataDate(it, zone) }?.takeIf { it.valid() }
        if (exact != null) return Start(exact, false, true)
        val fallback = modified?.takeIf { it.valid() && durationMs in 1 until it }?.minus(durationMs)
        return Start(fallback ?: now, true, fallback != null)
    }

    fun infer(name: String, date: String?, modified: Long?, samples: Long, now: Long,
              zone: ZoneId = ZoneId.systemDefault()): Long =
        resolve(name, date, modified, samples * 1000 / WaveHeader.RATE, now, zone).at
}
