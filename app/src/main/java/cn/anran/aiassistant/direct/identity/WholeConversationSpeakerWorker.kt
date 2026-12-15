package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.identity.WholeSpeakerMergeDiagnostic.Field
import cn.anran.aiassistant.direct.identity.WholeSpeakerMatch.Attachment

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.readSealedRecordingPcm
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import java.io.File
import java.util.concurrent.Callable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class WholeConversationSpeakerWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private class Interrupted : Exception()
    private class StopDecision(val reason: String) : Exception()
    private data class KnownVoice(val registration: WholeConversationSpeakers.Registration, val template: RegistrationTemplate)
    private data class Probe(val embedding: ShortVoiceReviewPolicy.Embedding, val excludes: Set<String>) {
        fun wipe() { embedding.eres.fill(0f); embedding.camp.fill(0f) }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val logical = inputData.getString("logical") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation", -1)
        val context = applicationContext
        fun authorized() = ShortVoiceReview.authorized(context, generation)
        // Report a terminal analysis state without failing a queued recheck of newer source evidence.
        fun unavailable(reason: String) = Result.success(workDataOf("state" to reason))
        fun completed(merged: Int, named: Int, unreadable: Int = 0) =
            Result.success(workDataOf("merged" to merged, "named" to named, "unreadable" to unreadable))
        val store = try {
            LocalStore.get(context).takeIf { store ->
                OperationGate.shared {
                    store.runInTransaction(Callable {
                        if (isStopped || context.getSharedPreferences("settings", 0).getLong("generation", 0) != generation ||
                            ConversationDeletion.deletedLogical(store, generation, logical)) return@Callable false
                        WholeConversationSpeakers.markStarted(store, logical, generation, id.toString())
                        true
                    })
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the job pending until the UI can identify this attempt through its durable pointer.
            return@withContext Result.retry()
        } ?: return@withContext unavailable("UNAVAILABLE")
        if (!authorized()) return@withContext unavailable("AUTHORIZATION")
        val epoch = OperationGate.epoch.get()
        val permit = FileVoiceScope.shared.permit() ?: return@withContext Result.retry()
        fun current() = !isStopped && !OperationGate.busy && OperationGate.epoch.get() == epoch &&
            WholeConversationSpeakers.mayProcess() && authorized() && FileVoiceScope.shared.allows(permit)
        fun checkReading(): Boolean {
            if (!current()) throw Interrupted()
            return true
        }
        if (!inputData.getBoolean("automatic", false) && current()) {
            try {
                // A manual history run can be the first request to review its old short turns.
                ShortAnonymousArchive.scheduleAndConfirm(context, logical, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext Result.retry()
            }
        }
        if (!current() || !LocalVoiceEncoders.lock.tryLock()) return@withContext Result.retry()
        try {
            fun load(): WholeConversationSpeakers.Plan? {
                val records = store.business().conversationSegmentsNow(logical)
                if (ConversationDeletion.deletedLogical(store, generation, logical) || records.isEmpty())
                    throw StopDecision("UNAVAILABLE")
                if (records.any { it.endedAt == null }) throw Interrupted()
                if (inputData.getBoolean("automatic", false) && WholeConversationSpeakers.importHeld(store, records, generation))
                    throw StopDecision("IMPORT_HELD")
                val rows = store.business().transcriptNow(logical)
                if (rows.none { it.final } && inputData.getBoolean("automatic", false) && runAttemptCount < 4)
                    throw Interrupted()
                val assignments = store.business().historyAssignmentsNow(logical, generation).associateBy { it.utteranceId }
                val conflicts = store.speech().speakerConflictsNow(logical).toSet()
                val base = VoiceIdentity.historySpeakers(context, store, rows, assignments, conflicts, generation,
                    scheduleReview = false, localShortGroups = true)
                return WholeConversationSpeakers.plan(context, store, logical, generation, rows, assignments, conflicts, base)
            }
            val (plan, roster, cached) = store.runInTransaction(Callable {
                checkReading()
                val plan = load() ?: throw StopDecision("NO_AUDIO")
                val roster = if (plan.groups.isEmpty()) WholeConversationSpeakers.Roster("", emptyList())
                    else WholeConversationSpeakers.roster(context, store)
                val cached = if (inputData.getBoolean("refresh", false))
                    WholeConversationSpeakers.cachedCounts(store, logical, generation, plan, roster) else null
                Triple(plan, roster, cached)
            })
            if (cached != null) {
                checkReading()
                return@withContext completed(cached.merged, cached.named)
            }
            val outcome = if (plan.groups.isEmpty()) WholeConversationSpeakers.Outcome(emptyMap(), emptyMap(), plan.unreadable)
                else analyze(context, store, plan, roster, generation, ::checkReading)
            val aliasesChanged = OperationGate.shared {
                store.runInTransaction(Callable {
                    checkReading()
                    val livePlan = load() ?: return@Callable null
                    if (livePlan.stamp != plan.stamp || livePlan.diagnostic != plan.diagnostic) return@Callable null
                    val namesCurrent = outcome.names.isEmpty() || WholeConversationSpeakers.roster(context, store).stamp == roster.stamp
                    if (!namesCurrent) return@Callable null
                    WholeConversationSpeakers.write(store, logical, generation, plan, roster, outcome)
                })
            } ?: return@withContext Result.retry()
            if (aliasesChanged) runCatching {
                cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(context, logical, generation)
            }
            completed(outcome.aliases.size, outcome.names.size, outcome.unreadable.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (decision: StopDecision) {
            unavailable(decision.reason)
        } catch (_: Interrupted) {
            if (authorized()) Result.retry() else unavailable("AUTHORIZATION")
        } catch (_: MaintenanceBusy) {
            Result.retry()
        } catch (_: LinkageError) {
            unavailable("ENCODER")
        } catch (_: Exception) {
            unavailable("UNAVAILABLE")
        } finally { LocalVoiceEncoders.lock.unlock() }
    }

    private fun analyze(context: Context, store: LocalStore, plan: WholeConversationSpeakers.Plan,
                        roster: WholeConversationSpeakers.Roster, generation: Long, current: () -> Boolean): WholeConversationSpeakers.Outcome {
        val first = LocalVoiceEncoders.open(context, "eres2net-base")
        try {
            val second = LocalVoiceEncoders.open(context, "campplus-advanced")
            try {
                val enrolled = mutableListOf<KnownVoice>()
                val evidence = mutableMapOf<String, MutableList<Probe>>()
                try {
                    if (roster.registrations.isNotEmpty() && RegisteredVoiceTemplates.modelsMatch(context)) {
                        for (entry in roster.registrations) {
                            current()
                            readTemplate(context, store, entry, generation, first, second, current)
                                ?.let { enrolled.add(KnownVoice(entry, it)) }
                        }
                    }
                    // Missing comparison voices can hide a close rival. Aliases can still be consolidated.
                    val completeRoster = enrolled.takeIf { it.size == roster.registrations.size }.orEmpty()
                    val cropsByFile = plan.groups.flatMap { group -> group.crops.map { group.id to it } }
                        .groupBy { it.second.row.recordingId }
                    // The alias projection can reach beyond the chosen crops. Check every source it may label.
                    val recordings = plan.groups.flatMap { group -> group.rows.map { it.recordingId } }.distinct()
                    val unreadable = plan.unreadable.toMutableSet()
                    for (recording in recordings) {
                        current()
                        val part = plan.parts.getValue(recording)
                        val crops = cropsByFile[recording].orEmpty()
                        val pending = mutableListOf<Pair<String, Probe>>()
                        try {
                            val read = WholeSpeakerAudio.read(part.source, part.recording.samples, crops.map { it.second.range }, current) { index, pcm ->
                                val (id, crop) = crops[index]
                                if (!RegistrationCopyIndex.hasEnoughSignal(pcm)) return@read
                                val vector = LocalVoiceEncoders.embed(first, second, pcm, current) ?: return@read
                                try {
                                    val excludes = completeRoster.filter { ref ->
                                        val sample = ref.registration.sample
                                        !StreamVoiceReviewPolicy.separateSource(sample.recordingId,
                                            cn.anran.aiassistant.direct.data.SampleRange(sample.startSample, sample.endSample), recording, crop.range) ||
                                            ref.template.copies.compare(pcm) != RegistrationCopyEvidence.INDEPENDENT
                                    }.mapTo(mutableSetOf()) { it.registration.sample.id }
                                    pending.add(id to Probe(vector, excludes))
                                } catch (error: Throwable) {
                                    vector.eres.fill(0f); vector.camp.fill(0f)
                                    throw error
                                }
                            }
                            if (read) {
                                for ((id, probe) in pending) evidence.getOrPut(id) { mutableListOf() }.add(probe)
                                pending.clear()
                            } else unreadable.add(recording)
                        } finally {
                            pending.forEach { it.second.wipe() }
                        }
                    }
                    val complete = plan.groups.mapNotNull { group ->
                        evidence[group.id]?.takeIf { it.size == group.crops.size }?.let { group.id to it }
                    }.toMap()
                    val independentPairs = mutableMapOf<List<String>, Boolean>()
                    fun independent(first: KnownVoice, second: KnownVoice): Boolean {
                        val key = listOf(first.registration.sample.id, second.registration.sample.id).sorted()
                        return independentPairs.getOrPut(key) {
                            independentSources(context, store, generation, first, second, current) &&
                                independentSources(context, store, generation, second, first, current)
                        }
                    }
                    val names = plan.groups.mapNotNull { group ->
                        current()
                        if (group.anchorPerson != null || group.attachmentOnly ||
                            group.crops.count { it.coversTurn } < 2) return@mapNotNull null
                        complete[group.id]?.let { person(it, completeRoster, ::independent) }?.let { group.id to it }
                    }.toMap()
                    val vectors = complete.mapValues { (_, probes) -> probes.map { it.embedding } }
                    val comparable = plan.groups.filter { !it.attachmentOnly && it.anchorPerson == null && it.id in vectors }
                    val groups = WholeSpeakerMatch.groups(comparable.map { it.id }, checkpoint = { current() }) { a, b ->
                        val left = names[a]; val right = names[b]
                        (left == null || right == null || left == right) &&
                            WholeSpeakerMatch.sameAnonymousVoice(vectors.getValue(a), vectors.getValue(b))
                    }
                    val aliases = groups.flatMap { group -> group.drop(1).map { it to group.first() } }.toMap().toMutableMap()
                    val byId = comparable.associateBy { it.id }
                    val candidates = groups.mapNotNull { group ->
                        val witnesses = group.filter { byId.getValue(it).hasIndependentTurns }.map(vectors::getValue)
                        if (witnesses.isEmpty()) null else group.first() to witnesses
                    }.toMap().toMutableMap()
                    val anonymousCandidates = groups.filter { group -> group.none(names::containsKey) }
                        .mapTo(hashSetOf()) { it.first() }
                    for (anchor in plan.groups.filter { it.anchorPerson != null }) {
                        vectors[anchor.id]?.let { candidates[anchor.id] = listOf(it) }
                    }
                    val diagnostic = mutableMapOf<Field, Int>()
                    val competitionComplete = unreadable.isEmpty() &&
                        WholeConversationSpeakers.completeAttachmentCompetition(plan.groups, vectors.keys)
                    val unresolvedShorts = mutableListOf<Pair<String, ShortVoiceReviewPolicy.Embedding>>()
                    for (singleton in plan.groups.filter { it.attachmentOnly }) {
                        current()
                        val probe = vectors[singleton.id]?.singleOrNull()
                        val field = when {
                            probe == null -> Field.MISSING_PROBE
                            !competitionComplete -> Field.INCOMPLETE_COMPARISON
                            else -> {
                                val match = WholeSpeakerMatch.singletonResult(probe, candidates, anonymousCandidates)
                                match.target?.let { aliases[singleton.id] = it }
                                val selectedLength = singleton.crops.singleOrNull()?.range?.let { it.end - it.start }
                                val utteranceLength = singleton.rows.singleOrNull()?.let { it.endSample - it.startSample }
                                if (match.outcome != Attachment.ATTACHED && selectedLength != null && selectedLength >= 16_000L &&
                                    utteranceLength != null && utteranceLength in 16_000L..120_000L)
                                    unresolvedShorts += singleton.id to probe
                                when (match.outcome) {
                                    Attachment.NO_REFERENCE -> Field.NO_REFERENCE
                                    Attachment.LOW_SIMILARITY -> Field.LOW_SIMILARITY
                                    Attachment.AMBIGUOUS -> Field.AMBIGUOUS
                                    Attachment.ATTACHED -> Field.ATTACHED
                                }
                            }
                        }
                        diagnostic[field] = diagnostic.getOrDefault(field, 0) + 1
                    }
                    val recordingOrder = plan.parts.keys.withIndex().associate { it.value to it.index }
                    val singletonGroups = plan.groups.associateBy { it.id }
                    val shortAliases = if (competitionComplete)
                        WholeSpeakerMatch.shortAnonymousGroups(unresolvedShorts.sortedWith(
                            compareBy<Pair<String, ShortVoiceReviewPolicy.Embedding>> {
                                val row = singletonGroups[it.first]?.rows?.singleOrNull()
                                recordingOrder[row?.recordingId] ?: Int.MAX_VALUE
                            }.thenBy {
                                singletonGroups[it.first]?.rows?.singleOrNull()?.startSample ?: Long.MAX_VALUE
                            }.thenBy { it.first }
                        )) { current() }
                    else emptyList()
                    for (cluster in shortAliases) {
                        val root = cluster.first()
                        for (id in cluster.drop(1)) aliases[id] = root
                    }
                    return WholeConversationSpeakers.Outcome(aliases, names, unreadable, diagnostic)
                } finally {
                    evidence.values.forEach { probes -> probes.forEach(Probe::wipe) }
                    enrolled.forEach { it.template.wipeVectors() }
                }
            } finally { second.release() }
        } finally { first.release() }
    }

    private fun readTemplate(context: Context, store: LocalStore, entry: WholeConversationSpeakers.Registration,
                             generation: Long, first: SpeakerEmbeddingExtractor, second: SpeakerEmbeddingExtractor,
                             current: () -> Boolean): RegistrationTemplate? {
        val sample = entry.sample
        RegisteredVoiceTemplates.raw(store, sample)?.let { raw ->
            runCatching { RegisteredVoiceTemplates.open(sample, raw) }.getOrNull()?.let { return it }
        }
        val recording = store.recordings().find(sample.recordingId)?.takeIf { it.endedAt != null } ?: return null
        val ranges = StreamVoiceReviewPolicy.registration(sample.endSample - sample.startSample)
        if (ranges.size != 2) return null
        val pcm = try {
            readSealedRecordingPcm(File(context.filesDir, "audio"), recording, generation,
                sample.startSample, sample.endSample, 480_000, store.recoveries()::find)
        } catch (_: IllegalArgumentException) { return null }
          catch (_: java.io.IOException) { return null }
          catch (_: SecurityException) { return null }
        try {
            if (RegistrationTemplateCodec.digest(pcm) != sample.pcmHash) return null
            val vectors = mutableListOf<ShortVoiceReviewPolicy.Embedding>()
            try {
                for (range in ranges) {
                    val crop = pcm.copyOfRange((range.start * 2).toInt(), (range.end * 2).toInt())
                    try { vectors += LocalVoiceEncoders.embed(first, second, crop, current) ?: return null }
                    finally { crop.fill(0) }
                }
                return RegistrationTemplate(vectors.toList(), RegistrationCopyIndex.create(pcm)).also { vectors.clear() }
            } finally { vectors.forEach { it.eres.fill(0f); it.camp.fill(0f) } }
        } finally { pcm.fill(0) }
    }

    private fun independentSources(context: Context, store: LocalStore, generation: Long,
                                   first: KnownVoice, second: KnownVoice, current: () -> Boolean): Boolean {
        current()
        val a = first.registration.sample
        val b = second.registration.sample
        if (a.id == b.id || a.pcmHash == b.pcmHash || a.recordingId.isEmpty() || b.recordingId.isEmpty() ||
            (a.recordingId == b.recordingId && a.endSample > b.startSample && b.endSample > a.startSample)) return false
        val source = store.recordings().find(a.recordingId)?.takeIf { it.endedAt != null } ?: return false
        val pcm = try {
            readSealedRecordingPcm(File(context.filesDir, "audio"), source, generation, a.startSample, a.endSample,
                480_000, store.recoveries()::find)
        } catch (_: IllegalArgumentException) { return false }
          catch (_: java.io.IOException) { return false }
          catch (_: SecurityException) { return false }
        return try {
            current()
            RegistrationTemplateCodec.digest(pcm) == a.pcmHash &&
                second.template.copies.compare(pcm) == RegistrationCopyEvidence.INDEPENDENT
        } finally { pcm.fill(0) }
    }

    private fun person(probes: List<Probe>, enrolled: List<KnownVoice>, independent: (KnownVoice, KnownVoice) -> Boolean): String? {
        data class Match(val ref: KnownVoice, val scores: List<WholeSpeakerMatch.Score>, val ceilings: List<WholeSpeakerMatch.Score>)
        val vectors = probes.map { it.embedding }
        if (enrolled.size < 2 || probes.any { it.excludes.isNotEmpty() } || !WholeSpeakerMatch.equivalent(vectors, vectors)) return null
        val scores = enrolled.mapNotNull { ref ->
            if (ref.template.vectors.size != 2) return null
            val comparisons = probes.map { probe -> ref.template.vectors.map { WholeSpeakerMatch.score(probe.embedding, it) } }
            val matches = comparisons.map { scores -> scores.maxBy { minOf(it.eres, it.camp) } }
            val ceilings = comparisons.map { scores -> WholeSpeakerMatch.Score(scores.maxOf { it.eres }, scores.maxOf { it.camp }) }
            Match(ref, matches, ceilings)
        }
        val supported = scores.filter { it.scores.all { score -> score.reaches(.72, .67) } }
            .groupBy { it.ref.registration.person }
        return supported.entries.singleOrNull { (person, matches) ->
            val rivals = scores.filter { it.ref.registration.person != person }
            val clear = matches.filter { match -> rivals.all { rival ->
                match.scores.indices.all { index ->
                    val winner = match.scores[index]
                    val other = rival.ceilings[index]
                    winner.eres - other.eres >= .12 && winner.camp - other.camp >= .08
                }
            } }
            clear.any { a -> clear.any { b -> independent(a.ref, b.ref) } }
        }?.key
    }
}
