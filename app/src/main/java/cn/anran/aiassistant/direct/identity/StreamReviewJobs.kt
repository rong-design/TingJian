package cn.anran.aiassistant.direct.identity

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object StreamReviewJobs {
    private data class Ticket(val recording: String, val generation: Long, val epoch: Long, val permit: Long)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = StreamReviewQueue<Ticket>()
    private fun authorizationKey(generation:Long)="cloud-name-authorization-v3:$generation"
    private fun authorizationStamp(context:Context):String{
        val prefs=context.getSharedPreferences("settings",0)
        val selected=PersonMatchPreferences.read(prefs)
        val account=VoiceIdentity.configId(cn.anran.aiassistant.direct.security.ProviderVault(context).read())
        return cn.anran.aiassistant.direct.cloud.TosSigning.hash(listOf(account,selected.selected?.sorted()?.joinToString(",")?:"ALL",
            selected.excluded.sorted().joinToString(",")).joinToString("|").toByteArray(Charsets.UTF_8))
    }

    /** Reopening a person scope/account is a local operation, never another ASR request. */
    fun reauthorized(context: Context, people: Set<String>? = null) {
        if (CloudOnlyVoiceMode.enabled) return
        val app = context.applicationContext
        val generation = app.getSharedPreferences("settings",0).getLong("generation",0)
        val epoch = OperationGate.epoch.get()
        val permit = FileVoiceScope.shared.permit() ?: return
        fun current() = !OperationGate.busy && OperationGate.epoch.get()==epoch &&
            FileVoiceScope.shared.allows(permit) && ShortVoiceReview.authorized(app,generation)
        scope.launch {
            try {
                if (!current()) return@launch
                val store = cn.anran.aiassistant.direct.data.LocalStore.get(app)
                val scopeStamp=authorizationStamp(app)
                val ids = people?.toList() ?: store.voices().allPeople().filter { !it.deleted && it.revokedAt==null }.map { it.id }
                for (members in ids.chunked(400)) {
                    var after = ""
                    while (current()) {
                        val records = store.voices().sealedCloudNameRecordingsForPeople(generation,members,after)
                        if (records.isEmpty()) break
                        for (id in records) {
                            if (!current()) return@launch
                            val wake = OperationGate.shared { store.runInTransaction<Boolean> {
                                if (!current()) return@runInTransaction false
                                val rows = store.speech().recording(id)
                                val assignments = rows.map { it.id }.chunked(400).flatMap(store.voices()::contextAssignments).associateBy { it.utteranceId }
                                val access = VoiceIdentity.checks(app,store)
                                val eligible = rows.filter { row ->
                                    val a=assignments[row.id] ?: return@filter false
                                    if (a.personId !in members || !StreamVoiceReviewPolicy.currentCloudTurn(row,a,id,generation,store.speech().speakerConflict(row.id))) return@filter false
                                    val s=a.sampleId?.let(store.voices()::sample) ?: return@filter false
                                    val ref=VoiceReference(s.id,s.personId,s.providerId ?: return@filter false,s.alias,s.consentVersion,s.voiceConfigId ?: return@filter false)
                                    a.personId==s.personId && access.usable(ref)
                                }.mapTo(mutableSetOf()) { it.id }
                                val checked=StreamVoiceReview.decisions(app,store,rows,assignments,eligible,schedule=false).checked
                                val key=CloudNameReviewJournal.key(id,generation)
                                val pending=CloudNameReviewJournal.reauthorized(store.maintenance().value(key),
                                    (eligible-checked).isNotEmpty(),java.util.UUID.randomUUID().toString())
                                if (pending!=null && current()) store.maintenance().put(cn.anran.aiassistant.direct.data.LocalMeta(key,pending))
                                pending!=null
                            } }
                            if (wake && current()) schedule(app,id,generation,sealed=true)
                        }
                        after=records.last()
                    }
                }
                if(people==null && current() && authorizationStamp(app)==scopeStamp)OperationGate.shared{
                    store.runInTransaction{if(current())store.maintenance().put(cn.anran.aiassistant.direct.data.LocalMeta(authorizationKey(generation),scopeStamp))}
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* A missing local review never approves a name. */ }
        }
    }

    /** Revision rows survive a death between the identity commit and the WorkManager wakeup. */
    fun resumeSealed(context: Context) {
        if (CloudOnlyVoiceMode.enabled) return
        val generation = context.getSharedPreferences("settings",0).getLong("generation",0)
        val store = cn.anran.aiassistant.direct.data.LocalStore.get(context)
        val epoch = OperationGate.epoch.get()
        if(ShortVoiceReview.authorized(context,generation)&&store.maintenance().value(authorizationKey(generation))!=authorizationStamp(context))
            reauthorized(context)
        // Resume durable new-candidate intents only. Opening the app does not enroll all old history.
        var after = ""
        val prefix = CloudNameReviewJournal.prefix(generation)
        while (!OperationGate.busy && OperationGate.epoch.get() == epoch && ShortVoiceReview.authorized(context,generation)) {
            val keys = store.maintenance().pendingOperationalIntents(prefix,prefix.dropLast(1)+";",after)
            if (keys.isEmpty()) return
            for (key in keys) {
                if (OperationGate.busy || OperationGate.epoch.get() != epoch || !ShortVoiceReview.authorized(context,generation)) return
                val id = key.removePrefix(prefix)
                if (store.recordings().find(id)?.endedAt == null) continue
                schedule(context,id,generation,sealed=true)
            }
            after = keys.last()
        }
    }

    // Coalesce commits from the same recording. The actual work list is the ordered Room revision log.
    fun changed(context: Context, recording: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        val app = context.applicationContext
        if (!ShortVoiceReview.authorized(app,generation)) return
        val ticket = Ticket(recording,generation,OperationGate.epoch.get(),FileVoiceScope.shared.permit() ?: return)
        when (queue.signal(ticket)) {
            StreamReviewQueue.Action.START -> scope.launch { drain(app) }
            StreamReviewQueue.Action.OVERFLOW -> schedule(app,recording,generation,sealed = false)
            StreamReviewQueue.Action.QUEUED -> Unit
        }
    }

    private fun drain(app: Context) {
        while (true) {
            val (ticket,after) = queue.take() ?: return
            fun current() = !OperationGate.busy && OperationGate.epoch.get() == ticket.epoch &&
                FileVoiceScope.shared.allows(ticket.permit) && ShortVoiceReview.authorized(app,ticket.generation)
            if (!current()) continue
            try {
                val page = StreamVoiceReview.reviewPage(app,ticket.recording,ticket.generation,after,::current) ?: continue
                queue.advance(ticket,page.next,page.complete)
            } catch (_:Exception) {
                if (current()) runCatching { schedule(app,ticket.recording,ticket.generation,sealed = false) }
            } catch (_:LinkageError) {
                // Reading text remains available on devices unable to load the local speaker models.
            }
        }
    }

    fun schedule(context: Context, recording: String, generation: Long, sealed: Boolean) {
        if (CloudOnlyVoiceMode.enabled) return
        if (!ShortVoiceReview.authorized(context,generation)) return
        if(sealed){
            val store=cn.anran.aiassistant.direct.data.LocalStore.get(context)
            val legacyOnly=store.runInTransaction(java.util.concurrent.Callable {
                if(store.voices().hasEnforcedCloudName(recording,generation))false else {
                    CloudNameReviewJournal.finish(store,recording,generation,store.maintenance().value(CloudNameReviewJournal.key(recording,generation)))
                    true
                }
            })
            if(legacyOnly)return
        }
        val pending = if (sealed) cn.anran.aiassistant.direct.data.LocalStore.get(context).maintenance()
            .value(CloudNameReviewJournal.key(recording,generation)) else null
        if (sealed && pending?.startsWith("done:") == true) return
        val job = OneTimeWorkRequestBuilder<StreamNameReviewWorker>()
            .setInputData(workDataOf("recording" to recording,"generation" to generation))
            .build()
        val phase = if (sealed) "sealed" else "live"
        // A newer durable token gets its own work name, so KEEP on an exiting older job cannot swallow it.
        val token = if (sealed) pending?.removePrefix("pending:") ?: "scan" else "live"
        WorkManager.getInstance(context).enqueueUniqueWork("stream-name-review:$phase:$generation:$recording:$token",ExistingWorkPolicy.KEEP,job)
    }
}

class StreamNameReviewWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context,parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val id = inputData.getString("recording") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation",-1)
        if (!ShortVoiceReview.authorized(applicationContext,generation)) return@withContext Result.success()
        val epoch = OperationGate.epoch.get()
        val permit = FileVoiceScope.shared.permit() ?: return@withContext Result.retry()
        val store = cn.anran.aiassistant.direct.data.LocalStore.get(applicationContext)
        val wake = store.maintenance().value(CloudNameReviewJournal.key(id,generation))
        if(!store.voices().hasEnforcedCloudName(id,generation)){
            store.runInTransaction{CloudNameReviewJournal.finish(store,id,generation,wake)}
            return@withContext Result.success()
        }
        val initialRecording = store.recordings().find(id)
        val initialStamp = initialRecording?.let(StreamVoiceReview::stamp)
        fun current() = !isStopped && !OperationGate.busy && OperationGate.epoch.get() == epoch &&
            FileVoiceScope.shared.allows(permit) && ShortVoiceReview.authorized(applicationContext,generation)
        try {
            var after = 0L
            var unfinished = false
            while (current()) {
                val page = StreamVoiceReview.reviewPage(applicationContext,id,generation,after,::current) ?: break
                after = page.next
                unfinished = unfinished || page.needsRetry
                if (page.complete) {
                    return@withContext when {
                        !unfinished -> {
                            // An active scan cannot consume the final-audio wakeup created at sealing.
                            if (initialRecording?.endedAt == null) return@withContext Result.success()
                            if (initialStamp == null) return@withContext Result.failure()
                            val done = OperationGate.shared { store.runInTransaction<Boolean> {
                                current() && store.recordings().find(id)?.let(StreamVoiceReview::stamp)==initialStamp &&
                                    CloudNameReviewJournal.finish(store,id,generation,wake)
                            } }
                            if (done) Result.success() else Result.retry()
                        }
                        runAttemptCount < 3 -> Result.retry()
                        else -> Result.failure()
                    }
                }
            }
            if (ShortVoiceReview.authorized(applicationContext,generation)) Result.retry() else Result.success()
        } catch (error:CancellationException) {
            throw error
        } catch (_:Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } catch (_:LinkageError) {
            Result.failure()
        }
    }
}
