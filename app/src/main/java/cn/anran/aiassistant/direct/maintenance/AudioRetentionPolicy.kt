package cn.anran.aiassistant.direct.maintenance

import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal object AudioRetentionPolicy {
    val periods = setOf(0, 7, 30, 60, 90, 180)
    internal val sealedReasons = setOf("USER_ENDED", "MONITOR_STOPPED", "AUTO_SILENCE", "ROTATED", "IMPORTED_AUDIO")

    fun duration(days: Int, configuredGeneration: Long, generation: Long) =
        days.takeIf { it in periods && generation >= 0 && configuredGeneration == generation } ?: 0

    fun retentionStart(row: Recording, session: String?): Long? {
        val end = row.endedAt ?: return null
        if (row.endReason !in sealedReasons || row.samples <= 0 || row.startedAt <= 0 || end < row.startedAt) return null
        // Old sessions without a trustworthy date of addition are not automatic deletion candidates.
        val info = session?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val source = info.optString("source")
        if (row.endReason == "IMPORTED_AUDIO") {
            if (source != "IMPORT") return null
        } else if (source !in setOf("AUTO", "MANUAL")) return null
        val added = info.opt("addedAt")
        if (added !is Long && added !is Int) return null
        return (added as Number).toLong().takeIf { it > 0 }?.let { maxOf(it, end) }
    }

    fun expired(start: Long, days: Int, now: Long) =
        days in periods && days > 0 && start > 0 && now >= start && now - start >= days * 86_400_000L

    /** Only sealed, ordinary, app-owned files. Recovery copies and links are never targets. */
    fun original(root: File, row: Recording): File? {
        if (runCatching { BackupManifest.uuid(row.id) }.isFailure) return null
        val file = File(root, row.id + ".wav")
        if (file.absolutePath != row.path || !AudioInventory.inside(root, file) ||
            !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.notExists(File(root, file.name + ".part").toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return file.takeIf {
            val inspected = AudioInventory.inspect(root, it)
            inspected.code == "STRUCTURE_VALID" && inspected.samples == row.samples
        }
    }

    fun jobsSettled(jobs: List<CloudJob>, generation: Long, imported: Boolean): Boolean {
        if (jobs.isEmpty()) return !imported
        return jobs.all { job ->
            job.generation == generation && job.kind == "BACKFILL_ASR" &&
                job.objectKey == null && job.errorCode == null &&
                when (job.state) {
                    "SUCCEEDED" -> job.cleanupState == "VERIFIED" && !job.requestId.isNullOrBlank()
                    "SPLIT" -> job.cleanupState == "NOT_NEEDED" && job.requestId == null
                    else -> false
                }
        } && jobs.any { it.state == "SUCCEEDED" }
    }

    // Also re-run inside the commit transaction. No authority over system files comes from these rows.
    internal const val CHECK = """
        SELECT
         EXISTS (SELECT 1 FROM utterances u WHERE u.recordingId=r.id AND u.hidden=0 AND u.final=1
             AND u.startSample>=0 AND u.endSample>u.startSample AND u.endSample<=r.samples
             AND length(trim(coalesce(u.overrideText,u.rawText)))>0)
         AND NOT EXISTS (SELECT 1 FROM utterances u WHERE u.recordingId=r.id AND u.hidden=0 AND u.final=0)
         AND NOT EXISTS (SELECT 1 FROM voice_samples s WHERE s.recordingId=r.id)
         AND NOT EXISTS (SELECT 1 FROM voice_suggestions s WHERE s.recordingId=r.id
             AND s.state IN ('WAITING_SEAL','READY','ACCEPTED'))
         AND NOT EXISTS (SELECT 1 FROM audio_recoveries a WHERE a.recordingId=r.id OR a.targetRecordingId=r.id
             OR a.sourceRelative=r.id||'.wav' OR a.sourceRelative=r.id||'.wav.part')
         AND NOT EXISTS (SELECT 1 FROM recordings o WHERE o.id!=r.id AND o.path=r.path)
        FROM recordings r WHERE r.id=?
    """
}
