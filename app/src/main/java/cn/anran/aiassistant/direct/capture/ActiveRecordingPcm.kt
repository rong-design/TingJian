package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Only the writer that completed fd.sync can publish a prefix. Never infer a limit from .part length. */
internal object ActiveRecordingPcm {
    fun writer(context: Context, recording: Recording, generation: Long): WaveFile? {
        if (recording.endedAt != null || recording.endReason != "ACTIVE" ||
            CaptureStatus.state.value.let { it.mode != "ACTIVE" || it.sessionId != recording.id || it.inputRecovering } ||
            CaptureStatus.owner.get() == null || context.getSharedPreferences("settings", 0).getLong("generation", 0) != generation)
            return null
        val file = File(context.filesDir, "audio/${recording.id}.wav.part")
        if (file.name != "${recording.id}.wav.part" || file.absolutePath != recording.path || Files.isSymbolicLink(file.toPath())) return null
        return WaveFile.writer(file)
    }

    fun checkpoint(context: Context, recording: Recording, generation: Long): Long? =
        writer(context, recording, generation)?.checkpointSamples

    fun read(context: Context, recording: Recording, generation: Long, start: Long, end: Long, maxSamples: Long): ByteArray? {
        val wave = writer(context, recording, generation) ?: return null
        val store = LocalStore.get(context)
        fun current() = writer(context, recording, generation) === wave && store.recordings().find(recording.id) == recording
        return readPrefix(File(recording.path), wave, start, end, maxSamples, ::current)
    }

    internal fun readPrefix(file: File, wave: WaveFile, start: Long, end: Long, maxSamples: Long, current: () -> Boolean): ByteArray? {
        if (start < 0 || end <= start || end > wave.checkpointSamples || end - start > maxSamples ||
            end - start > Int.MAX_VALUE / 2 || WaveFile.writer(file) !== wave || !current()) return null
        val pcm = ByteArray(((end - start) * 2).toInt())
        try {
            if (wave.readCheckpoint(start, pcm) && WaveFile.writer(file) === wave && current()) return pcm
        } catch (_: IOException) { /* A simultaneous seal can close the source. */ }
        pcm.fill(0)
        return null
    }
}
