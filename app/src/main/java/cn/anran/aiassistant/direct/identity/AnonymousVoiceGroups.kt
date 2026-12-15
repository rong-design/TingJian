package cn.anran.aiassistant.direct.identity

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.capture.CheckedRecordingSource
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.capture.checkedRecordingSource
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal object AnonymousVoiceGroups {
    private fun key(id: String, generation: Long) = "voice-anonymous-groups:$generation:$id"

    data class Part(val recording: Recording, val source: CheckedRecordingSource, val modified: Long)
    data class Plan(val logical: String, val parts: Map<String, Part>, val banks: List<AnonymousGroupPolicy.Bank>, val digest: String)
    data class Progress(val next: Int, val links: MutableMap<AnonymousGroupPolicy.Slot, AnonymousGroupPolicy.Slot>)

    internal fun part(context: Context, store: LocalStore, recording: Recording, generation: Long): Part? {
        if (recording.endedAt == null || recording.samples !in 1..WaveHeader.MAX_DATA / 2) return null
        val source = try {
            checkedRecordingSource(File(context.filesDir, "audio"), recording, generation, store.recoveries()::find).also {
                WaveExcerpt(it.file, 0, recording.samples, recording.samples).use { }
            }
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        val modified = source.file.lastModified()
        if (modified <= 0 || source.file.length() != 44 + 2 * recording.samples) return null
        return Part(recording, source, modified)
    }

    internal fun continuousRotation(before: Recording, after: Recording, last: AnonymousGroupPolicy.Bank,
                                   first: AnonymousGroupPolicy.Bank, gaps: List<CaptureGap>,
                                   breaks: Map<String, List<SampleRange>>): Boolean {
        val end = before.endedAt ?: return false
        if (before.endReason != "ROTATED" || after.endReason == AudioImportRepository.IMPORTED ||
            after.endReason == "ORPHAN_RECOVERED_TIME_ESTIMATE" ||
            after.startedAt < end || after.startedAt - end > 2000) return false
        if (breaks[before.id].orEmpty().any { it.end >= last.end } ||
            breaks[after.id].orEmpty().any { it.start <= first.start }) return false
        return gaps.none { gap ->
            (gap.beforeRecordingId == null && gap.afterRecordingId == null) ||
            (gap.beforeRecordingId == before.id && gap.afterRecordingId != before.id) ||
            (gap.afterRecordingId == after.id && gap.beforeRecordingId != after.id)
        }
    }

    private fun plan(context: Context, store: LocalStore, logical: String, generation: Long, recordings: List<Recording>,
                     byRecording: Map<String, List<Utterance>>, gaps: List<CaptureGap>, breaks: Map<String, List<SampleRange>>,
                     overlap: Map<String, SpeakerOverlapFrames>): Plan? {
        val parts = mutableMapOf<String, Part>()
        val banks = mutableListOf<AnonymousGroupPolicy.Bank>()
        val shape = JSONArray().put(5).put(logical).put(generation)
        var previous: Part? = null
        var section = 0
        for (recording in recordings) {
            val rows = byRecording[recording.id].orEmpty()
            val local = AnonymousGroupPolicy.banks(AnonymousGroupPolicy.sealedTurns(rows, recording.samples),
                breaks[recording.id].orEmpty(), overlap[recording.id], observedRows = rows)
            val part = if (local.isEmpty()) null else part(context, store, recording, generation)
            if (part == null) {
                previous = null
                continue
            }
            val lastPart = previous
            val rotation = lastPart != null && continuousRotation(lastPart.recording, recording, banks.last(),
                local.first(), gaps, breaks)
            parts[recording.id] = part
            val fields = JSONArray().put(recording.id).put(recording.path).put(recording.samples)
                .put(recording.endedAt).put(part.modified).put(part.source.recoveredSha256.orEmpty())
            for ((index, bank) in local.withIndex()) {
                val joined = if (index == 0) rotation else AnonymousGroupPolicy.neighbors(local[index-1], bank)
                if (!joined) section++
                banks += bank.copy(section = section, followsRotation = index == 0 && rotation)
                val data = JSONArray().put(bank.epoch).put(bank.cut).put(bank.start).put(bank.end).put(section)
                    .put(bank.soleObservedTag ?: -1)
                for ((tag, ranges) in bank.ranges) {
                    val samples = JSONArray().put(tag)
                    for (range in ranges) samples.put(range.start).put(range.end)
                    data.put(samples)
                }
                fields.put(data)
            }
            shape.put(fields)
            previous = part
        }
        if (banks.zipWithNext().none { (a,b) -> AnonymousGroupPolicy.comparable(a,b) }) return null
        return Plan(logical, parts, banks, TosSigning.hash(shape.toString().toByteArray()))
    }

    fun load(context: Context, store: LocalStore, logical: String, generation: Long): Plan? {
        val records = store.business().conversationSegmentsNow(logical)
        val ids = records.map { it.id }
        val gaps = ids.chunked(400).flatMap { store.gaps().historyBoundaries(it, generation) } +
            listOfNotNull(store.gaps().unanchoredInConversation(logical, generation))
        val boundaries = HistorySpeakerPolicy.recordedBreaks(gaps)
        val playback = AssistantPlaybackProtection.read(store, ids)
        val breaks = ids.associateWith { Coverage.merge(boundaries[it].orEmpty() + playback.byRecording[it].orEmpty()) }
        val overlap = records.mapNotNull { r -> SpeakerOverlapIndex.read(store,r,generation)?.let { r.id to it } }.toMap()
        return plan(context, store, logical, generation, records, store.business().transcriptNow(logical).groupBy { it.recordingId },
            gaps, breaks, overlap)
    }

    private fun decode(raw: String?, plan: Plan): Progress? = raw?.let { runCatching {
        val json = JSONObject(it)
        if (json.getString("plan") != plan.digest) return null
        val next = json.getInt("next")
        require(next in 1..plan.banks.size)
        val rows = json.getJSONArray("links")
        val links = mutableMapOf<AnonymousGroupPolicy.Slot, AnonymousGroupPolicy.Slot>()
        val used = mutableSetOf<Pair<Int, AnonymousGroupPolicy.Slot>>()
        for (i in 0 until rows.length()) {
            val line = rows.getJSONArray(i)
            val child = AnonymousGroupPolicy.Slot(line.getInt(0), line.getInt(1))
            val root = AnonymousGroupPolicy.Slot(line.getInt(2), line.getInt(3))
            require(root.bank in 0 until child.bank && child.bank < next)
            val from = plan.banks[child.bank]
            val to = plan.banks[root.bank]
            require(from.section == to.section && child.tag in from.ranges && root.tag in to.ranges &&
                used.add(child.bank to root) && links.put(child, root) == null)
        }
        require(links.values.none { root -> root in links })
        Progress(next, links)
    }.getOrNull() }

    fun receipt(store: LocalStore, plan: Plan, generation: Long): String? =
        store.maintenance().value(key(plan.logical, generation))

    fun progress(raw: String?, plan: Plan): Progress = decode(raw, plan) ?: Progress(1, mutableMapOf())

    fun progress(store: LocalStore, plan: Plan, generation: Long): Progress = progress(receipt(store, plan, generation), plan)

    fun save(store: LocalStore, plan: Plan, generation: Long, progress: Progress): String {
        val links = JSONArray()
        for ((child, root) in progress.links) links.put(JSONArray().put(child.bank).put(child.tag).put(root.bank).put(root.tag))
        val json = JSONObject().put("plan", plan.digest).put("next", progress.next).put("links", links)
        val value = json.toString()
        store.maintenance().put(LocalMeta(key(plan.logical, generation), value))
        return value
    }

    // The UI always verifies the plan digest against the current audio and turns before using links.
    // Never replace another job's newer progress or recreate a receipt after conversation deletion.
    fun checkpoint(store: LocalStore, plan: Plan, generation: Long, previous: String?, next: Progress): String? {
        check(store.inTransaction())
        if (receipt(store, plan, generation) != previous || ConversationDeletion.deletedLogical(store, generation, plan.logical)) return null
        return save(store, plan, generation, next)
    }

    fun captureIdle() = CaptureStatus.owner.get() == null && CaptureStatus.state.value.mode in setOf("OFF", "PAUSED")

    fun apply(context: Context, store: LocalStore, rows: List<Utterance>, gaps: List<CaptureGap>,
              breaks: Map<String, List<SampleRange>>, overlap: Map<String, SpeakerOverlapFrames>, protected: Set<String>,
              generation: Long, base: Map<String, HistorySpeakerDecision>): Map<String, HistorySpeakerDecision> {
        if (CloudOnlyVoiceMode.enabled) return base
        val permit = FileVoiceScope.shared.permit() ?: return base
        if (rows.isEmpty() || !ShortVoiceReview.authorized(context, generation)) return base
        val recording = store.recordings().find(rows.first().recordingId) ?: return base
        val logical = recording.logicalId.ifBlank { recording.id }
        val raw = store.maintenance().value(key(logical, generation)) ?: return base
        val byRecording = rows.groupBy { it.recordingId }
        val boundaries = gaps + listOfNotNull(store.gaps().unanchoredInConversation(logical, generation))
        val plan = plan(context, store, logical, generation, store.business().conversationSegmentsNow(logical),
            byRecording, boundaries, breaks, overlap) ?: return base
        val links = decode(raw, plan)?.links ?: return base
        if (links.isEmpty()) return base
        val output = base.toMutableMap()
        val valid = plan.parts.values.flatMap { p ->
            AnonymousGroupPolicy.sealedTurns(byRecording[p.recording.id].orEmpty(), p.recording.samples)
        }
        AnonymousGroupPolicy.project(valid, breaks, plan.banks, links, protected, output)
        return if (ShortVoiceReview.authorized(context, generation) && FileVoiceScope.shared.allows(permit)) output else base
    }

    fun remove(store: LocalStore, id: String, generation: Long) {
        store.maintenance().remove(key(id, generation))
        val logical = store.recordings().find(id)?.logicalId
        if (!logical.isNullOrBlank() && logical != id) store.maintenance().remove(key(logical, generation))
    }

    fun schedule(context: Context, id: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        if (!ShortVoiceReview.authorized(context, generation)) return
        val record = LocalStore.get(context).recordings().find(id) ?: return
        scheduleConversation(context, record.logicalId.ifBlank { id }, generation)
    }

    fun scheduleConversation(context: Context, logical: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        if (!ShortVoiceReview.authorized(context, generation)) return
        ShortAnonymousArchive.schedule(context, logical, generation)
        val store = LocalStore.get(context)
        val digest = if (captureIdle()) {
            store.runInTransaction(Callable {
                val plan = load(context, store, logical, generation) ?: return@Callable null
                plan.digest.takeUnless { progress(store, plan, generation).next == plan.banks.size }
            }) ?: return
        } else null
        val request = OneTimeWorkRequestBuilder<AnonymousGroupWorker>()
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setInputData(workDataOf("logical" to logical, "generation" to generation, "plan" to digest)).build()
        WorkManager.getInstance(context).enqueueUniqueWork(key(logical, generation) + ":" + (digest ?: "idle"), ExistingWorkPolicy.KEEP, request)
    }
}

class AnonymousGroupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private class InterruptedReview : Exception()

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val logical = inputData.getString("logical") ?: return@withContext Result.failure()
        val expected = inputData.getString("plan")
        val generation = inputData.getLong("generation", -1)
        val context = applicationContext
        fun authorized() = ShortVoiceReview.authorized(context, generation)
        if (!authorized()) return@withContext Result.success()
        val epoch = OperationGate.epoch.get()
        val permit = FileVoiceScope.shared.permit() ?: return@withContext Result.retry()
        fun current() = !isStopped && authorized() && FileVoiceScope.shared.allows(permit) && OperationGate.epoch.get() == epoch &&
            !OperationGate.busy && AnonymousVoiceGroups.captureIdle()
        fun checkReading(): Boolean {
            if (!current()) throw InterruptedReview()
            return true
        }
        var locked = false
        try {
            if (!current() || !LocalVoiceEncoders.lock.tryLock()) return@withContext Result.retry()
            locked = true
            val store = LocalStore.get(context)
            val (plan, initialReceipt) = store.runInTransaction(Callable {
                if (!current()) throw InterruptedReview()
                val plan = AnonymousVoiceGroups.load(context, store, logical, generation) ?: return@Callable null
                plan to AnonymousVoiceGroups.receipt(store, plan, generation)
            }) ?: return@withContext Result.success()
            if (expected != null && plan.digest != expected) {
                AnonymousVoiceGroups.scheduleConversation(context, logical, generation)
                return@withContext Result.success()
            }
            var lastReceipt = initialReceipt
            val progress = AnonymousVoiceGroups.progress(initialReceipt, plan)
            if (progress.next == plan.banks.size) return@withContext Result.success()
            var lastSavedAt = progress.next
            val proofs = mutableMapOf<String, Map<SampleRange, ByteArray>>()
            val first = LocalVoiceEncoders.open(context, "eres2net-base")
            try {
                val second = LocalVoiceEncoders.open(context, "campplus-advanced")
                try {
                    val cache = object : LinkedHashMap<Int, Map<Int, AnonymousGroupPolicy.Signature>>(8, .75f, true) {
                        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Map<Int, AnonymousGroupPolicy.Signature>>?) = size > 6
                    }
                    fun voices(index: Int): Map<Int, AnonymousGroupPolicy.Signature> = cache.getOrPut(index) {
                        val signatures = mutableMapOf<Int, AnonymousGroupPolicy.Signature>()
                        val bank = plan.banks[index]
                        val part = plan.parts.getValue(bank.recording)
                        WaveExcerpt(part.source.file, 0, part.recording.samples, part.recording.samples).use { source ->
                            val hashes = part.source.recoveredSha256?.let { digest ->
                                proofs.getOrPut(bank.recording) {
                                    val ranges = plan.banks.filter { it.recording == bank.recording }.flatMap { it.ranges.values.flatten() }
                                    source.verifiedCropHashes(ranges, digest, ::checkReading) ?: throw InterruptedReview()
                                }
                            }
                            for ((tag, ranges) in bank.ranges) {
                                val pcm = source.readVerifiedCrops(ranges, 6 * 64_000L, hashes, ::checkReading) ?: throw InterruptedReview()
                                val points = ranges.mapNotNull { LocalVoiceEncoders.embed(first, second, pcm.getValue(it), ::checkReading) }
                                val signature = AnonymousGroupPolicy.signature(points) ?: return@getOrPut emptyMap()
                                signatures[tag] = signature
                            }
                        }
                        signatures
                    }
                    for (index in progress.next until plan.banks.size) {
                        if (!current()) return@withContext Result.retry()
                        AnonymousGroupPolicy.extend(index, plan.banks, progress.links) { a, b ->
                            AnonymousGroupPolicy.match(plan.banks[a], plan.banks[b], voices(a), voices(b))
                        }
                        if (!current()) return@withContext Result.retry()
                        val next = index + 1
                        if (next - lastSavedAt < 4 && next < plan.banks.size) continue
                        val receipt = OperationGate.shared {
                            store.runInTransaction(Callable {
                                if (!current()) throw InterruptedReview()
                                AnonymousVoiceGroups.checkpoint(store, plan, generation, lastReceipt, progress.copy(next = next))
                            })
                        } ?: return@withContext Result.retry()
                        lastReceipt = receipt
                        lastSavedAt = next
                    }
                } finally { second.release() }
            } finally { first.release() }
            if (!current()) return@withContext Result.retry()
            plan.parts.keys.firstOrNull()?.let { id ->
                runCatching { WholeConversationSpeakers.refreshRequested(context, id, generation) }
            }
            val latest = store.runInTransaction(Callable { AnonymousVoiceGroups.load(context, store, logical, generation)?.digest })
            if (latest != null && latest != plan.digest) AnonymousVoiceGroups.scheduleConversation(context, logical, generation)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InterruptedReview) {
            Result.retry()
        } catch (_: MaintenanceBusy) {
            Result.retry()
        } catch (_: LinkageError) {
            Result.failure()
        } catch (_: Exception) {
            Result.failure()
        } finally { if (locked) LocalVoiceEncoders.lock.unlock() }
    }
}
