package cn.anran.aiassistant.direct.identity

import android.content.Context
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.concurrent.Callable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Keep only recording-bound proof of each match in the local database. */
internal object ShortAnonymousArchive {
    data class Plan(val part: AnonymousVoiceGroups.Part, val probes: List<ShortAnonymousTurns.Probe>, val stamp: String)
    data class Progress(val next: Int, val matched: Set<Int>, val refreshPending: Boolean = false)

    private fun key(recording: String, generation: Long) = "voice-short-anonymous:$generation:$recording"

    private fun plan(context: Context, store: LocalStore, recording: Recording, generation: Long, rows: List<Utterance>,
                     breaks: List<SampleRange>, overlap: SpeakerOverlapFrames?): Plan? {
        val probes = ShortAnonymousTurns.probes(rows, recording.samples, breaks, overlap)
        if (probes.isEmpty() || recording.endReason.startsWith("VOICE_SAMPLE")) return null
        val part = AnonymousVoiceGroups.part(context, store, recording, generation) ?: return null
        val fields = JSONArray().put(1).put(generation).put(recording.id).put(recording.endedAt).put(recording.samples)
            .put(part.source.file.path).put(part.modified).put(part.source.recoveredSha256.orEmpty())
        for (probe in probes) {
            for (row in listOf(probe.before, probe.short, probe.after)) {
                fields.put(JSONArray().put(row.id).put(row.epoch).put(row.startSample).put(row.endSample).put(row.sourceSpeaker))
            }
        }
        return Plan(part, probes, TosSigning.hash(fields.toString().toByteArray()))
    }

    fun load(context: Context, store: LocalStore, recording: Recording, generation: Long): Plan? {
        val gaps = store.gaps().historyBoundaries(listOf(recording.id), generation)
        val boundaries = HistorySpeakerPolicy.recordedBreaks(gaps)[recording.id].orEmpty()
        val playback = AssistantPlaybackProtection.read(store, listOf(recording.id)).byRecording[recording.id].orEmpty()
        return plan(context, store, recording, generation, store.speech().recording(recording.id),
            Coverage.merge(boundaries + playback), SpeakerOverlapIndex.read(store, recording, generation))
    }

    fun read(store: LocalStore, plan: Plan, generation: Long): Progress =
        decode(store.maintenance().value(key(plan.part.recording.id, generation)), plan.stamp, plan.probes.size)

    fun decode(raw: String?, stamp: String, probeCount: Int): Progress = raw?.let {
        runCatching {
            val json = JSONObject(it)
            require(json.getString("stamp") == stamp)
            val next = json.getInt("next")
            require(next in 0..probeCount)
            val matches = json.getJSONArray("matches")
            require(matches.length() <= next)
            val accepted = (0 until matches.length()).map(matches::getInt).toSet()
            require(accepted.all { index -> index in 0 until next })
            Progress(next, accepted, json.optBoolean("refresh_pending"))
        }.getOrNull()
    } ?: Progress(0, emptySet())

    fun encode(stamp: String, progress: Progress): String = JSONObject().put("stamp", stamp).put("next", progress.next)
        .put("matches", JSONArray(progress.matched.sorted())).put("refresh_pending", progress.refreshPending).toString()

    fun save(context: Context, store: LocalStore, plan: Plan, generation: Long, next: Progress): Boolean {
        val recording = store.recordings().find(plan.part.recording.id) ?: return false
        if (ConversationDeletion.deletedRecording(store, generation, recording.id) ||
            load(context, store, recording, generation)?.stamp != plan.stamp ||
            read(store, plan, generation).next > next.next
        ) return false
        store.maintenance().put(LocalMeta(key(recording.id, generation), encode(plan.stamp, next)))
        return true
    }

    fun remove(store: LocalStore, recording: String, generation: Long) {
        store.maintenance().remove(key(recording, generation))
    }

    fun schedule(context: Context, logical: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        enqueuePending(context, logical, generation)
    }

    suspend fun scheduleAndConfirm(context: Context, logical: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        enqueuePending(context, logical, generation).forEach { it.await() }
    }

    private fun enqueuePending(context: Context, logical: String, generation: Long): List<Operation> {
        if (!ShortVoiceReview.authorized(context, generation)) return emptyList()
        val store = LocalStore.get(context)
        val pending = store.runInTransaction(Callable {
            if (ConversationDeletion.deletedLogical(store, generation, logical)) return@Callable emptyList()
            store.business().conversationSegmentsNow(logical).mapNotNull { recording ->
                if (recording.endedAt == null || ConversationDeletion.deletedRecording(store, generation, recording.id))
                    return@mapNotNull null
                val plan = load(context, store, recording, generation) ?: return@mapNotNull null
                val progress = read(store, plan, generation)
                plan.takeIf { progress.next < it.probes.size || progress.refreshPending }
                    ?.let { recording.id to it.stamp }
            }
        })
        return pending.map { (id, stamp) ->
            val work = OneTimeWorkRequestBuilder<ShortAnonymousWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .setInputData(workDataOf("recording" to id, "generation" to generation, "stamp" to stamp))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("${key(id, generation)}:$stamp", ExistingWorkPolicy.KEEP, work)
        }
    }

    fun apply(context: Context, store: LocalStore, rows: List<Utterance>, breaks: Map<String, List<SampleRange>>,
              overlap: Map<String, SpeakerOverlapFrames>, protected: Set<String>, generation: Long,
              base: Map<String, HistorySpeakerDecision>): Map<String, HistorySpeakerDecision> {
        val permit = FileVoiceScope.shared.permit() ?: return base
        if (!ShortVoiceReview.authorized(context, generation) || OperationGate.busy) return base
        val matched = mutableListOf<ShortAnonymousTurns.Probe>()
        for ((id, turns) in rows.groupBy { it.recordingId }) {
            val raw = store.maintenance().value(key(id, generation)) ?: continue
            val recording = store.recordings().find(id) ?: continue
            val plan = plan(context, store, recording, generation, turns, breaks[id].orEmpty(), overlap[id]) ?: continue
            decode(raw, plan.stamp, plan.probes.size).matched.forEach { matched += plan.probes[it] }
        }
        return if (FileVoiceScope.shared.allows(permit) && ShortVoiceReview.authorized(context, generation))
            ShortAnonymousTurns.project(matched, base, protected) { true } else base
    }
}

class ShortAnonymousWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val id = inputData.getString("recording") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation", -1)
        val context = applicationContext
        if (!ShortVoiceReview.authorized(context, generation)) return@withContext Result.success()
        val permit = FileVoiceScope.shared.permit() ?: return@withContext Result.retry()
        val epoch = OperationGate.epoch.get()
        fun current() = !isStopped && !OperationGate.busy && OperationGate.epoch.get() == epoch &&
            ShortVoiceReview.authorized(context, generation) && FileVoiceScope.shared.allows(permit) && AnonymousVoiceGroups.captureIdle()
        if (!current()) return@withContext Result.retry()
        val store = LocalStore.get(context)
        val (plan, progress) = try {
            store.runInTransaction(Callable {
                if (ConversationDeletion.deletedRecording(store, generation, id)) return@Callable null
                val plan = store.recordings().find(id)?.let { ShortAnonymousArchive.load(context, store, it, generation) }
                    ?: return@Callable null
                plan to ShortAnonymousArchive.read(store, plan, generation)
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext Result.retry()
        } ?: return@withContext Result.success()
        if (plan.stamp != inputData.getString("stamp")) return@withContext Result.success()
        if (progress.refreshPending) {
            return@withContext confirmRefresh(context, store, plan, progress, generation, ::current)
        }
        if (progress.next == plan.probes.size) return@withContext Result.success()
        if (!current() || !LocalVoiceEncoders.lock.tryLock()) return@withContext Result.retry()
        val updated: ShortAnonymousArchive.Progress
        try {
            val part = plan.part
            val matched = progress.matched.toMutableSet()
            val deadline = SystemClock.elapsedRealtime() + 120_000
            var next = progress.next
            val first = LocalVoiceEncoders.open(context, "eres2net-base")
            try {
                val second = LocalVoiceEncoders.open(context, "campplus-advanced")
                try {
                    WaveExcerpt(part.source.file, 0, part.recording.samples, part.recording.samples).use { audio ->
                        val hashes = part.source.recoveredSha256?.let {
                            audio.verifiedCropHashes(plan.probes.drop(next).flatMap { probe -> probe.ranges }, it, ::current)
                                ?: return@withContext Result.retry()
                        }
                        while (next < plan.probes.size && current() && (next == progress.next || SystemClock.elapsedRealtime() < deadline)) {
                            val probe = plan.probes[next]
                            val pcm = audio.readVerifiedCrops(probe.ranges, 128_000, hashes, ::current)
                                ?: return@withContext Result.retry()
                            try {
                                val embeddings = pcm.mapValues { LocalVoiceEncoders.embed(first, second, it.value, ::current) }
                                if (!current()) return@withContext Result.retry()
                                if (ShortAnonymousTurns.matches(probe, embeddings::get)) matched += next
                                next++
                            } finally { pcm.values.forEach { it.fill(0) } }
                        }
                    }
                } finally { second.release() }
            } finally { first.release() }
            if (!current()) return@withContext Result.retry()
            updated = ShortAnonymousArchive.Progress(next, matched, refreshPending = matched != progress.matched)
            val saved = OperationGate.shared {
                store.runInTransaction(Callable {
                    current() && ShortAnonymousArchive.save(context, store, plan, generation, updated)
                })
            }
            if (!saved) return@withContext Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MaintenanceBusy) {
            return@withContext Result.retry()
        } catch (_: LinkageError) {
            return@withContext Result.failure()
        } catch (_: Exception) {
            return@withContext Result.failure()
        } finally { LocalVoiceEncoders.lock.unlock() }
        if (updated.refreshPending) confirmRefresh(context, store, plan, updated, generation, ::current)
        else if (updated.next < plan.probes.size) Result.retry() else Result.success()
    }

    private suspend fun confirmRefresh(context: Context, store: LocalStore, plan: ShortAnonymousArchive.Plan,
                                       progress: ShortAnonymousArchive.Progress, generation: Long,
                                       current: () -> Boolean): Result {
        if (!current()) return Result.retry()
        val recording = plan.part.recording
        return try {
            if (ConversationDeletion.deletedRecording(store, generation, recording.id)) return Result.success()
            WholeConversationSpeakers.refreshRequested(context, recording.id, generation)?.await()
            if (!current()) return Result.retry()
            val logical = recording.logicalId.ifBlank { recording.id }
            cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(context, logical, generation)?.await()
            val saved = OperationGate.shared {
                store.runInTransaction(Callable {
                    current() && ShortAnonymousArchive.save(context, store, plan, generation, progress.copy(refreshPending = false))
                })
            }
            if (!saved || progress.next < plan.probes.size) Result.retry() else Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
