package cn.anran.aiassistant.direct.identity

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.ActiveRecordingPcm
import cn.anran.aiassistant.direct.capture.readSealedRecordingPcmRanges
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import java.io.File

/** Independent local verification of every registered name proposed by streaming or file ASR. */
internal object StreamVoiceReview {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pending = linkedMapOf<String, Claim>()
    private val inFlight = mutableMapOf<String,String>()
    private val retries = StreamVoiceRetries()
    private var running = false
    private data class ReferenceAudio(val vectors: List<ShortVoiceReviewPolicy.Embedding>,
                                      val copies: RegistrationCopyIndex, val newEnvelope: String? = null)

    fun prefix(recording: String, generation: Long) = "stream-voice-check:$generation:$recording:"

    internal data class Claim(
        val row: Utterance, val assignment: IdentityAssignment, val sample: VoiceSample,
        val recording: Recording, val targetStamp: String, val referenceStamp: String, val permit: Long, val epoch: Long,
    ) {
        val key = prefix(recording.id, assignment.generation) + row.id
        private val sampleDigest = sample.pcmHash.ifEmpty { referenceStamp.substringAfter("template:") }
        val legacyStamp = listOf("v2", targetStamp, referenceStamp, row.revision, row.startSample, row.endSample, assignment.revision,
            sample.id, sample.personId, sample.consentVersion, sample.pcmHash).joinToString("|")
        val stamp = listOf("v3", targetStamp, referenceStamp, row.revision, row.startSample, row.endSample, assignment.source,
            assignment.revision, assignment.generation, sample.id, sample.personId, sample.consentVersion, sample.consentAt,
            sample.reviewedAt, sample.providerId, sample.voiceConfigId, sampleDigest).joinToString("|")
    }

    internal fun stamp(record: Recording): String? {
        if (record.endedAt == null) return if (record.endReason == "ACTIVE") "active:${record.startedAt}:${OperationGate.epoch.get()}" else null
        val file = File(record.path)
        val modified = file.lastModified()
        return if (modified > 0 && file.length() == 44 + 2 * record.samples)
            "${record.path}:${record.endedAt}:${record.samples}:$modified" else null
    }

    private fun claims(store: LocalStore, rows: List<Utterance>, assignments: Map<String, IdentityAssignment>,
               named: Set<String>,loadSample:(String)->VoiceSample?={store.voices().sample(it)}): List<Claim> {
        val permit = FileVoiceScope.shared.permit() ?: return emptyList()
        val epoch = OperationGate.epoch.get()
        val recordings = mutableMapOf<String, Pair<Recording,String>?>()
        val samples = mutableMapOf<String,VoiceSample?>()
        val templateStamps = mutableMapOf<String,String?>()
        fun record(id: String): Pair<Recording,String>? {
            if (id !in recordings) recordings[id] = store.recordings().find(id)?.let { r -> stamp(r)?.let { r to it } }
            return recordings[id]
        }
        return rows.mapNotNull { row ->
            val a = assignments[row.id] ?: return@mapNotNull null
            if (row.id !in named || !StreamVoiceReviewPolicy.requiresLocalReview(a.source) || a.sampleId == null || !TranscriptReducer.hasAudioAnchor(row))
                return@mapNotNull null
            val sample = samples.getOrPut(a.sampleId) { loadSample(a.sampleId) } ?: return@mapNotNull null
            if (sample.reviewedAt == null) return@mapNotNull null
            val target = record(row.recordingId) ?: return@mapNotNull null
            if (sample.recordingId.isEmpty()) {
                if (sample.id !in templateStamps) templateStamps[sample.id] = templateStamp(store,sample)
                val source = templateStamps[sample.id] ?: return@mapNotNull null
                return@mapNotNull Claim(row,a,sample,target.first,target.second,source,permit,epoch)
            }
            if (sample.pcmHash.length != 64 ||
                StreamVoiceReviewPolicy.registration(sample.endSample - sample.startSample).isEmpty()) return@mapNotNull null
            if (!StreamVoiceReviewPolicy.separateSource(sample.recordingId,SampleRange(sample.startSample,sample.endSample),
                    row.recordingId,SampleRange(row.startSample,row.endSample))) return@mapNotNull null
            val source = record(sample.recordingId) ?: return@mapNotNull null
            if (!StreamVoiceReviewPolicy.referenceAvailable(source.first,sample){LiveEnrollmentClips.hasProof(store,sample)}) return@mapNotNull null
            Claim(row, a, sample, target.first, target.second, source.second, permit, epoch)
        }
    }

    private fun templateStamp(store: LocalStore, sample: VoiceSample): String? =
        RegisteredVoiceTemplates.raw(store,sample)?.let { "template:" + RegisteredVoiceTemplates.stamp(it) }

    /** Callers have separately checked the active roster and the original assignment. */
    data class Results(val supported: Set<String>, val rejected: List<Claim>, val checked: Set<String> = emptySet(),
        val compatible:Set<String> = emptySet(),val enforced:Set<String> = emptySet(),val vetoed:Set<String> = emptySet(),
        val rejectedAssignments:Map<String,IdentityAssignment> = emptyMap())

    fun decisions(context: Context, store: LocalStore, rows: List<Utterance>, assignments: Map<String, IdentityAssignment>,
                  named: Set<String>, schedule: Boolean): Results {
        if (CloudOnlyVoiceMode.enabled) return Results(emptySet(), emptyList(), rejectedAssignments = emptyMap())
        if (named.isEmpty()) return Results(emptySet(),emptyList())
        val keys=rows.filter{it.id in named}.associate{it.id to (prefix(it.recordingId,assignments.getValue(it.id).generation)+it.id)}
        val required=named.associateWith{CloudNameReviewJournal.enforcedKey(it,assignments.getValue(it).generation)}
        val receipts = (keys.values+required.values).chunked(400).flatMap(store.maintenance()::values).associate { it.id to it.value }
        val enforced=required.filterValues{it in receipts}.keys
        val samples=mutableMapOf<String,VoiceSample?>()
        fun sample(id:String):VoiceSample?{if(!samples.containsKey(id))samples[id]=store.voices().sample(id);return samples[id]}
        val reviewIds=enforced+keys.filterValues{receipts[it]?.let{v->v.startsWith("1|")||v.startsWith("0|")}==true}.keys
        val claims = claims(store,rows,assignments,reviewIds,::sample)
        val rowReceipts=keys.mapValues{receipts[it.value]}
        val vetoed=StreamVoiceReviewPolicy.vetoes(rows,assignments,rowReceipts,::sample)
        if (schedule) enqueue(context.applicationContext, claims.filter { claim ->
            val value = receipts[claim.key]
            claim.row.id in enforced && !StreamVoiceReviewPolicy.currentReceipt(value,claim.stamp)
        })
        val currentClaims = claims.filter { FileVoiceScope.shared.allows(it.permit) && OperationGate.epoch.get() == it.epoch &&
            !OperationGate.busy && ShortVoiceReview.authorized(context,it.assignment.generation) }
        val supported=currentClaims.filter { receipts[it.key] == StreamVoiceReviewPolicy.SUPPORTED_RECEIPT+it.stamp }.mapTo(mutableSetOf()) { it.row.id }
        // Keep a formerly verified display name on the same authorized assignment while the
        // new copy check is pending. It cannot supply a name for another turn or person context.
        val oldSupported=currentClaims.filter { receipts[it.key] == "1|${it.stamp}" }.mapTo(mutableSetOf()) { it.row.id }
        val targetStamps=mutableMapOf<String,String?>()
        for (row in rows) {
            if(row.id !in enforced || row.id in supported || row.id in oldSupported)continue
            val receipt=rowReceipts[row.id]?.takeIf { it.startsWith("1|") } ?: continue
            val assignment=assignments[row.id] ?: continue
            val s=assignment.sampleId?.let(::sample)?.takeIf { it.recordingId.isEmpty() } ?: continue
            if (!targetStamps.containsKey(row.recordingId))
                targetStamps[row.recordingId]=store.recordings().find(row.recordingId)?.let(::stamp)
            val target=targetStamps[row.recordingId] ?: continue
            if(StreamVoiceReviewPolicy.detachedDisplayReceipt(receipt,row,assignment,s,target))oldSupported+=row.id
        }
        return Results(supported,
            currentClaims.filter { receipts[it.key] == "0|${it.stamp}" },
            currentClaims.filter { StreamVoiceReviewPolicy.currentReceipt(receipts[it.key],it.stamp) }
                .mapTo(mutableSetOf()) { it.row.id },StreamVoiceReviewPolicy.compatible(named,enforced,supported,vetoed)+oldSupported,enforced,vetoed,
                StreamVoiceReviewPolicy.rejectedAssignments(vetoed,rowReceipts,assignments))
    }

    @Synchronized private fun enqueue(context: Context, claims: List<Claim>) {
        if (claims.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        for (claim in claims) {
            if (inFlight[claim.key] == claim.stamp || !retries.ready(claim.key,claim.stamp,now)) continue
            if (pending.size < 128 || claim.key in pending) pending[claim.key] = claim
        }
        if (running || pending.isEmpty()) return
        running = true
        scope.launch {
            while (true) {
                val batch = synchronized(this@StreamVoiceReview) {
                    val next = pending.values.take(8)
                    if (next.isEmpty()) { running = false; return@launch }
                    next.forEach { pending.remove(it.key); inFlight[it.key] = it.stamp }
                    next
                }
                val saved = mutableSetOf<String>()
                try {
                    LocalVoiceEncoders.lock.lock()
                    try { process(context, batch, saved) } finally { LocalVoiceEncoders.lock.unlock() }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* An unavailable verifier never approves a name. */ }
                catch (_: LinkageError) { /* A device may not be able to load the local model. */ }
                finally {
                    synchronized(this@StreamVoiceReview) {
                        val wake = linkedMapOf<Long,MutableList<Claim>>()
                        for (c in batch) {
                            inFlight.remove(c.key)
                            if (c.key in saved) retries.success(c.key) else
                                retries.failed(c.key,c.stamp,SystemClock.elapsedRealtime())?.let { wait ->
                                    wake.getOrPut(wait) { mutableListOf() }.add(c)
                                }
                        }
                        for ((wait,list) in wake) scope.launch {
                            delay(wait)
                            val store = LocalStore.get(context)
                            enqueue(context,list.filter { OperationGate.epoch.get()==it.epoch && FileVoiceScope.shared.allows(it.permit) &&
                                store.speech().row(it.row.id)==it.row && store.voices().assignment(it.row.id)==it.assignment &&
                                store.recordings().find(it.row.recordingId)?.let(::stamp)==it.targetStamp })
                        }
                    }
                }
                yield()
            }
        }
    }

    internal data class Page(val next: Long, val complete: Boolean, val needsRetry: Boolean = false)

    /** Runs off the ASR and Room writers. Never holds a DB transaction while waiting for the encoders. */
    fun reviewPage(context: Context, recording: String, generation: Long, after: Long,
                   canRun: () -> Boolean): Page? {
        if (CloudOnlyVoiceMode.enabled) return Page(after, complete = true)
        val store = LocalStore.get(context)
        val (events,batch) = store.runInTransaction(java.util.concurrent.Callable {
            val events = store.voices().streamNameEvents(recording,after)
            val ids = events.map { it.utteranceId }.distinct()
            val batch = if (ids.isEmpty() || !canRun()) emptyList() else {
                val assignments = store.voices().contextAssignments(ids).associateBy { it.utteranceId }
                val rows = store.speech().contextRows(ids).filter { row ->
                    StreamVoiceReviewPolicy.currentCloudTurn(row,assignments[row.id],recording,generation,store.speech().speakerConflict(row.id))
                }.sortedBy { it.startSample }
                claims(store,rows,assignments,rows.mapTo(mutableSetOf()) { it.id })
                    .filter { referenceUsable(context,store,it) }
            }
            events to batch
        })
        if (!canRun()) return null
        val last = events.lastOrNull()?.sequence ?: return Page(after,true)
        var needsRetry = false
        if (batch.isNotEmpty()) {
            val saved = mutableSetOf<String>()
            LocalVoiceEncoders.lock.lock()
            try { process(context,batch,saved,canRun) } finally { LocalVoiceEncoders.lock.unlock() }
            if (!canRun()) return null
            // Follow live checkpoints even when the last final arrives before the WAV writer catches up.
            val unsettled = batch.filter { c -> c.key !in saved &&
                store.recordings().find(recording)?.let(::stamp) == c.targetStamp &&
                referenceUsable(context,store,c) &&
                (currentForAudio(store,c) || AssistantPlaybackProtection.read(store,listOf(recording)).blockedOnlyWhilePending(c.row)) }
            needsRetry = unsettled.isNotEmpty()
            enqueue(context,unsettled)
        }
        return Page(last,events.size < 8,needsRetry)
    }

    private fun currentForAudio(store: LocalStore, c: Claim): Boolean {
        val row = c.row
        return store.speech().row(row.id) == row && store.voices().assignment(row.id) == c.assignment &&
            !store.speech().speakerConflict(row.id) && !VoiceIdentity.hasRecordedConflict(store,row,c.assignment.generation) &&
            !AssistantPlaybackProtection.read(store,listOf(row.recordingId)).overlaps(row) &&
            !SpeakerOverlapIndex.Lookup(store,c.assignment.generation).withholds(row)
    }

    private fun referenceUsable(context: Context, store: LocalStore, c: Claim): Boolean {
        val s = c.sample
        val ref = VoiceReference(s.id,s.personId,s.providerId ?: return false,s.alias,s.consentVersion,s.voiceConfigId ?: return false)
        return store.voices().sample(s.id) == s && VoiceIdentity.checks(context,store).usable(ref)
    }

    private fun process(context: Context, batch: List<Claim>, saved: MutableSet<String>, canRun: () -> Boolean = { true }) {
        val store = LocalStore.get(context)
        val directory = File(context.filesDir, "audio")
        fun current(c: Claim): Boolean = canRun() && !OperationGate.busy && OperationGate.epoch.get() == c.epoch &&
            FileVoiceScope.shared.allows(c.permit) && ShortVoiceReview.authorized(context, c.assignment.generation)
        fun authorized(c: Claim): Boolean {
            if (!current(c)) return false
            return referenceUsable(context,store,c) &&
                currentForAudio(store,c) && store.recordings().find(c.row.recordingId)?.let(::stamp)==c.targetStamp &&
                (if (c.sample.recordingId.isEmpty()) templateStamp(store,c.sample)
                 else store.recordings().find(c.sample.recordingId)?.takeIf { reference ->
                    reference.endedAt != null || (LiveEnrollmentClips.hasProof(store,c.sample) && VoiceSuggestions.acousticApprovalAllowed(store,c.sample))
                 }?.let(::stamp)) == c.referenceStamp
        }
        val work = batch.filter { c ->
            val value = store.maintenance().value(c.key)
            if (StreamVoiceReviewPolicy.currentReceipt(value,c.stamp)) {
                saved += c.key
                false
            } else authorized(c) && (c.recording.endedAt != null ||
                (ActiveRecordingPcm.checkpoint(context,c.recording,c.assignment.generation) ?: -1L) >= c.row.endSample)
        }
        if (work.isEmpty()) return
        // Hash a recovered recording once for all target/reference crops in this batch.
        val rangesByRecording = linkedMapOf<Recording,MutableSet<SampleRange>>()
        val owners = mutableMapOf<Recording,MutableSet<Claim>>()
        val files = mutableMapOf<Recording,Map<SampleRange,ByteArray>>()
        fun request(record: Recording, ranges: List<SampleRange>, c: Claim) {
            rangesByRecording.getOrPut(record){ linkedSetOf() }.addAll(ranges)
            owners.getOrPut(record){ mutableSetOf() }.add(c)
        }
        for(c in work) {
            val s=c.sample
            store.recordings().find(s.recordingId)?.let {
                request(it,listOf(SampleRange(s.startSample,s.endSample)),c)
            }
            if(c.recording.endedAt!=null) request(c.recording,StreamVoiceReviewPolicy.utterance(c.row.startSample,c.row.endSample),c)
        }
        val backfillWake = mutableSetOf<Pair<String,Long>>()
        try {
            for ((record,ranges) in rangesByRecording) {
                val involved = owners.getValue(record)
                if (record.endedAt == null) {
                    // Only confirmed registration ranges are requested here. The probe for the new
                    // turn is read separately; it still passes the copy and dual-encoder checks.
                    val samples = mutableMapOf<SampleRange,ByteArray>()
                    files[record]=samples
                    for (range in ranges) {
                        if (involved.none { c -> c.sample.startSample==range.start && c.sample.endSample==range.end &&
                                authorized(c) }) continue
                        ActiveRecordingPcm.read(context,record,involved.first().assignment.generation,range.start,range.end,480_000)
                            ?.let { samples[range]=it }
                    }
                    continue
                }
                val input = try {
                    readSealedRecordingPcmRanges(directory,record,involved.first().assignment.generation,ranges.toList(),
                        4_608_000,store.recoveries()::find) { involved.all(::current) }
                } catch (_: java.io.IOException) { null }
                  catch (_: IllegalArgumentException) { null }
                  catch (_: SecurityException) { null }
                if(input!=null) files[record]=input
            }
            val first = LocalVoiceEncoders.open(context,"eres2net-base")
            try {
                val second = LocalVoiceEncoders.open(context,"campplus-advanced")
                val references = mutableMapOf<VoiceSample,ReferenceAudio>()
                try {
                    for (c in work) {
                        if (!authorized(c)) continue
                        try {
                            fun embed(pcm: ByteArray) = try {
                                LocalVoiceEncoders.embed(first,second,pcm) { current(c) }
                            } finally { pcm.fill(0) }
                            val s = c.sample
                            val known = references[s] ?: run {
                                if (s.recordingId.isEmpty()) {
                                    val raw = RegisteredVoiceTemplates.raw(store,s) ?: return@run null
                                    if ("template:" + RegisteredVoiceTemplates.stamp(raw) != c.referenceStamp ||
                                        !RegisteredVoiceTemplates.modelsMatch(context)) return@run null
                                    val template = RegisteredVoiceTemplates.open(s,raw)
                                    return@run ReferenceAudio(template.vectors,template.copies).also { references[s]=it }
                                }
                                val source = store.recordings().find(s.recordingId) ?: return@run null
                                val pcm = files[source]?.get(SampleRange(s.startSample,s.endSample)) ?: return@run null
                                if (TosSigning.hash(pcm) != s.pcmHash) return@run null
                                val embeddings = StreamVoiceReviewPolicy.registration(s.endSample-s.startSample).mapNotNull { r ->
                                    embed(pcm.copyOfRange((r.start*2).toInt(),(r.end*2).toInt()))
                                }
                                if (embeddings.size != 2) return@run null
                                val copies = RegistrationCopyIndex.create(pcm)
                                val envelope = runCatching {
                                    if (RegisteredVoiceTemplates.raw(store,s) == null && RegisteredVoiceTemplates.modelsMatch(context))
                                        RegisteredVoiceTemplates.snapshot(store,s,copies,embeddings) { authorized(c) } else null
                                }.getOrNull()
                                ReferenceAudio(embeddings,copies,envelope).also { references[s]=it }
                            } ?: continue
                            val ranges = StreamVoiceReviewPolicy.utterance(c.row.startSample,c.row.endSample)
                            var copied = false
                            var insufficient = false
                            val probes = ranges.mapNotNull { r ->
                                if (!current(c)) return@mapNotNull null
                                val record = store.recordings().find(c.recording.id) ?: return@mapNotNull null
                                if (stamp(record) != c.targetStamp) return@mapNotNull null
                                val pcm = if (record.endedAt == null) ActiveRecordingPcm.read(context,record,c.assignment.generation,r.start,r.end,32_000)
                                    else files[record]?.get(r)?.copyOf()
                                if (pcm == null) null
                                else when (known.copies.compare(pcm)) {
                                    RegistrationCopyEvidence.INDEPENDENT -> embed(pcm)
                                    RegistrationCopyEvidence.COPIED -> { copied=true; pcm.fill(0); null }
                                    RegistrationCopyEvidence.INSUFFICIENT -> { insufficient=true; pcm.fill(0); null }
                                }
                            }
                            if (!copied && !insufficient && (probes.size != ranges.size || probes.isEmpty())) continue
                            val verdict = when {
                                copied -> StreamVoiceReviewPolicy.COPY_RECEIPT
                                insufficient -> "U|"
                                StreamVoiceReviewPolicy.supports(known.vectors,probes) -> StreamVoiceReviewPolicy.SUPPORTED_RECEIPT
                                else -> "0|"
                            }
                            var wakeBackfill=false
                            val committed=OperationGate.shared {
                                store.runInTransaction<Boolean> {
                                    if (authorized(c) && store.recordings().find(c.recording.id)?.let(::stamp) == c.targetStamp) {
                                        val previous=store.maintenance().value(c.key)
                                        if (known.newEnvelope != null && RegisteredVoiceTemplates.raw(store,s) == null)
                                            RegisteredVoiceTemplates.cache(context,store,s,known.newEnvelope)
                                        store.maintenance().put(LocalMeta(c.key, verdict + c.stamp))
                                        if (verdict == "0|") StreamAnonymousEvidence.observe(c,probes,store)
                                        else StreamAnonymousEvidence.forget(c)
                                        wakeBackfill=StreamVoiceReviewPolicy.newlyRejected(previous,c.stamp,verdict,c.recording.endedAt!=null,c.assignment.source,c.legacyStamp) &&
                                            VoiceBackfillPlanner.saveLocalReviewIntent(context,store,c.recording,c.assignment.generation,
                                                TosSigning.hash((c.key+"|"+c.stamp).toByteArray(Charsets.UTF_8)))
                                        true
                                    } else false
                                }
                            }
                            if(committed){
                                saved += c.key
                                if(wakeBackfill)backfillWake += c.recording.id to c.assignment.generation
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Another claim may use a different, readable reference. */ }
                    }
                } finally {
                    references.values.forEach { reference ->
                        reference.vectors.forEach { it.eres.fill(0f); it.camp.fill(0f) }
                    }
                    second.release()
                }
            } finally { first.release() }
        } finally {
            files.values.forEach { crops -> crops.values.forEach { it.fill(0) } }
            // The Room intent survives a process exit before WorkManager accepts this wakeup.
            backfillWake.forEach { (recording,generation) -> runCatching { VoiceBackfillPlanner.schedule(context,recording,generation) } }
        }
    }
}
