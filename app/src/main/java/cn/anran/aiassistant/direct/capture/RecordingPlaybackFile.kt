package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.AudioRecoveryReceipt
import cn.anran.aiassistant.direct.data.SampleRange
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal data class CheckedRecordingSource(val file: File, val recoveredSha256: String?)

/** Checks the local path and the sealed WAV without reading its PCM. */
internal fun checkedRecordingPlaybackFile(
    audioDirectory: File, recording: Recording, generation: Long, findRecovery: (String) -> AudioRecoveryReceipt?,
): File {
    val source = checkedRecordingSource(audioDirectory, recording, generation, findRecovery)
    WaveExcerpt(source.file, 0, recording.samples, recording.samples).use { }
    return source.file
}

internal fun checkedRecordingSource(
    audioDirectory: File, recording: Recording, generation: Long, findRecovery: (String) -> AudioRecoveryReceipt?,
): CheckedRecordingSource {
    require(recording.endedAt != null && recording.samples > 0)
    val original = File(recording.path)
    val root = audioDirectory.canonicalFile.toPath()
    val canonical = original.canonicalFile
    require(!Files.isSymbolicLink(original.toPath()) && canonical.toPath().startsWith(root) && canonical.isFile)
    val relative = root.relativize(canonical.toPath()).joinToString("/")
    require(AudioRecoveryPolicy.sourceRelative(relative))
    if (relative == "${recording.id}.wav") return CheckedRecordingSource(canonical, null)
    require(relative.startsWith("recovered/"))
    val receiptId = AudioRecoveryPolicy.orphanId(relative)
    val receipt = requireNotNull(findRecovery(receiptId))
    val digest = requireNotNull(receipt.copySha256)
    require(receipt.id == receiptId && receipt.targetRecordingId == recording.id && receipt.generation == generation &&
        receipt.state == "COMMITTED" && receipt.mode in AudioRecoveryPolicy.copyModes &&
        receipt.samples == recording.samples && digest.matches(Regex("[0-9a-f]{64}")))
    return CheckedRecordingSource(canonical, digest)
}

/** Reads a bounded, exact interval without producing an audition or upload file. */
internal fun readSealedRecordingPcm(
    audioDirectory: File,
    recording: Recording,
    generation: Long,
    start: Long,
    end: Long,
    maxSamples: Long,
    findRecovery: (String) -> AudioRecoveryReceipt?,
): ByteArray {
    require(start in 0 until end && end <= recording.samples && end - start <= maxSamples)
    val source = checkedRecordingSource(audioDirectory, recording, generation, findRecovery)
    return WaveExcerpt(source.file, start, end, recording.samples).use {
        it.readSealedPcm(maxSamples, source.recoveredSha256)
    }
}

internal fun readSealedRecordingPcmRanges(
    audioDirectory: File, recording: Recording, generation: Long, ranges: List<SampleRange>, maxSamples: Long,
    findRecovery: (String) -> AudioRecoveryReceipt?, current: () -> Boolean,
): Map<SampleRange, ByteArray>? {
    if (!current()) return null
    val source = checkedRecordingSource(audioDirectory, recording, generation, findRecovery)
    return WaveExcerpt(source.file, 0, recording.samples, recording.samples).use {
        it.readSealedPcmRanges(ranges, maxSamples, source.recoveredSha256, current)
    }
}

internal fun hasRecordingPlaybackFile(
    audioDirectory: File, recording: Recording, generation: Long, findRecovery: (String) -> AudioRecoveryReceipt?,
): Boolean = try {
    checkedRecordingPlaybackFile(audioDirectory, recording, generation, findRecovery)
    true
} catch (_: IOException) {
    false
} catch (_: IllegalArgumentException) {
    false
} catch (_: SecurityException) {
    false
}
