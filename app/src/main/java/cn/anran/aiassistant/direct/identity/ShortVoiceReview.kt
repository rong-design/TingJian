package cn.anran.aiassistant.direct.identity

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.capture.readSealedRecordingPcmRanges
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.maintenance.MaintenanceBusy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class ShortVoiceClaim(
    val id: String, val rowRevision: Int, val assignmentRevision: Int,
    val person: String, val reference: VoiceReference, val range: SampleRange,
) {
    val digest get() = TosSigning.hash(toString().toByteArray())
}

internal data class ShortVoiceReviewReceipt(
    val contextDigest: String,
    val planDigest: String,
    val withheld: Map<String, String>,
) {
    fun currentWithheld(context: String, probes: Map<String, String>): Set<String> =
        if (context == contextDigest) withheld.filter { (id, digest) -> probes[id] == digest }.keys else emptySet()

    fun encode(): String = JSONObject().put("context", contextDigest).put("plan", planDigest)
        .put("withheld", JSONObject(withheld.toSortedMap())).toString()

    companion object {
        fun decode(raw: String): ShortVoiceReviewReceipt? = runCatching {
            val receipt = JSONObject(raw)
            val entries = receipt.getJSONObject("withheld")
            if (entries.length() > ShortVoiceReviewPolicy.MAX_PROBES) return null
            ShortVoiceReviewReceipt(receipt.getString("context"), receipt.getString("plan"),
                entries.keys().asSequence().associateWith(entries::getString))
        }.getOrNull()
    }
}

internal object ShortVoiceReview {
    internal data class Reference(val sample: VoiceSample, val recording: Recording, val stamp: String) {
        val range get() = SampleRange(sample.startSample, sample.endSample)
    }
    internal data class Registrations(val sources: List<Reference>, val primaryIds: Set<String> = emptySet()) {
        val paired get() = primaryIds.isNotEmpty()
        fun options(): Sequence<List<Reference>> = if (!paired) sequenceOf(sources) else sources.asSequence()
            .filter { it.sample.id in primaryIds }.flatMap { first ->
                sources.asSequence().filter { second -> ShortVoiceReviewPolicy.canPairRegistrations(first.sample, second.sample) }
                    .map { second -> listOf(first, second) }
            }.distinctBy { pair -> pair.map { it.sample.id }.sorted() }
    }
    internal data class Plan(
        val recording: Recording, val stamp: String, val generation: Long,
        val registered: Map<String, Registrations>, val contextual: Map<String, List<ShortVoiceClaim>>,
        val probes: List<ShortVoiceClaim>,
    ) {
        val contextDigest: String = if (registered.values.none { it.paired }) {
            val original = registered.mapValues { (_, references) -> references.sources.single() }
            TosSigning.hash("short-voice-v2|$stamp|${recording.path}|$generation|$original|$contextual".toByteArray())
        } else TosSigning.hash("short-voice-v3|$stamp|${recording.path}|$generation|$registered|$contextual".toByteArray())
        val probeDigests = probes.associate { it.id to it.digest }
        val digest = TosSigning.hash("$contextDigest|$probeDigests".toByteArray())
    }

    private fun key(recording: String, generation: Long) = "voice-short-review:$generation:$recording"
    private fun stamp(recording: Recording): String? {
        val ended = recording.endedAt ?: return null
        if (recording.samples !in 1..WaveHeader.MAX_DATA / 2) return null
        val file = File(recording.path)
        val modified = file.lastModified()
        if (modified <= 0 || file.length() != 44 + recording.samples * 2) return null
        return "${recording.id}:$ended:${recording.samples}:$modified"
    }

    private fun logical(recording: Recording) = recording.logicalId.ifBlank { recording.id }

    fun authorized(context: Context, generation: Long): Boolean {
        val settings = context.getSharedPreferences("settings", 0)
        return generation >= 0 && settings.getBoolean("cloud_voice", false) && settings.getLong("generation", 0) == generation
    }

    fun remove(store: LocalStore, recording: String, generation: Long) {
        store.maintenance().remove(key(recording, generation))
    }

    fun schedule(context: Context, recording: String, generation: Long) {
        if (CloudOnlyVoiceMode.enabled) return
        if (!authorized(context, generation)) return
        val request = OneTimeWorkRequestBuilder<ShortVoiceReviewWorker>()
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setInputData(workDataOf("recording" to recording, "generation" to generation))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(key(recording, generation), ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    private fun plan(
        context: Context, store: LocalStore, recording: Recording, generation: Long, rows: List<Utterance>,
        assignments: Map<String, IdentityAssignment>, conflicts: Set<String>, overlap: SpeakerOverlapFrames,
        breaks: List<SampleRange>,
    ): Plan? {
        if (breaks.isNotEmpty() || recording.endReason.startsWith("VOICE_SAMPLE")) return null
        val fingerprint = stamp(recording) ?: return null
        val claims = VoiceIdentity.localReviewClaims(context, store, rows, assignments, conflicts, generation)
        val groups = claims.groupBy { it.person }.toSortedMap()
        if (groups.size != 2) return null
        val named = claims.associateBy { it.id }

        fun clean(claim: ShortVoiceClaim, acousticRange: SampleRange = claim.range): Boolean {
            val (start, end) = claim.range
            return end <= recording.samples && SpeakerOverlapFrames.frameAtOrAfter(acousticRange.end) <= overlap.observed &&
                !overlap.intersects(acousticRange.start, acousticRange.end) && rows.none { other ->
                    other.id != claim.id && other.final && !other.hidden &&
                        other.startSample < end && start < other.endSample && named[other.id]?.person != claim.person
                }
        }

        fun pairs(choices: Map<String, List<ShortVoiceClaim>>) = choices.mapValues { (_, group) ->
            ShortVoiceReviewPolicy.anchorPair(group.map { it.range }).map { range -> group.first { it.range == range } }
        }
        val longClaims = groups.mapValues { (_, group) -> group.filter { it.range.end - it.range.start >= 64_000L } }
        val full = longClaims.mapValues { (_, group) -> group.filter { clean(it) } }
        val fullPairs = pairs(full)
        val (referenceChoices, contextual) = if (fullPairs.values.all { it.size == 2 }) {
            full to fullPairs
        } else {
            val centered = longClaims.mapValues { (_, group) ->
                group.filter { clean(it, ShortVoiceReviewPolicy.center(it.range)) }
            }
            val partial = pairs(centered).mapValues { (person, pair) ->
                pair.ifEmpty { centered.getValue(person).takeIf { it.size == 1 }.orEmpty() }
            }
            if (partial.values.map { it.size }.sorted() != listOf(1, 2)) return null
            centered to partial
        }
        fun reference(sample: VoiceSample): Reference? {
            if (sample.reviewedAt == null || sample.pcmHash.length != 64 || sample.recordingId.isBlank() ||
                sample.endSample - sample.startSample !in 80_000L..480_000L
            ) return null
            val source = store.recordings().find(sample.recordingId) ?: return null
            if (logical(source) == logical(recording) || sample.startSample < 0 || sample.endSample > source.samples) return null
            return stamp(source)?.let { Reference(sample, source, it) }
        }

        val access by lazy(LazyThreadSafetyMode.NONE) { VoiceIdentity.checks(context, store) }
        val candidatesByOwner = mutableMapOf<String, List<VoiceSample>>()
        fun companionRegistrations(first: Reference): Sequence<Reference> = candidatesByOwner.getOrPut(first.sample.personId) {
            store.voices().personSamples(first.sample.personId)
        }
            .asSequence().sortedBy { it.id }.filter { sample ->
                sample.state == "READY" && sample.generation == generation && sample.deleteRequestedAt == null &&
                    ShortVoiceReviewPolicy.canPairRegistrations(first.sample, sample)
            }.mapNotNull { sample ->
                val provider = sample.providerId ?: return@mapNotNull null
                val config = sample.voiceConfigId ?: return@mapNotNull null
                val source = VoiceReference(sample.id, sample.personId, provider, sample.alias, sample.consentVersion, config)
                if (!runCatching { access.usable(source) }.getOrDefault(false)) return@mapNotNull null
                reference(sample)
            }

        val registered = linkedMapOf<String, Registrations>()
        for ((person, candidates) in referenceChoices) {
            val available = candidates.map { it.reference.sampleId }.distinct().sorted()
                .mapNotNull { store.voices().sample(it)?.let(::reference) }
            val longer = available.firstOrNull { !ShortVoiceReviewPolicy.isShortRegistration(it.sample.endSample - it.sample.startSample) }
            if (longer != null) {
                registered[person] = Registrations(listOf(longer))
                continue
            }
            val eligible = available.associateWith { companionRegistrations(it).toList() }.filterValues { it.isNotEmpty() }
            if (eligible.isEmpty()) return null
            val sources = (eligible.keys + eligible.values.flatten()).distinctBy { it.sample.id }
            registered[person] = Registrations(sources, eligible.keys.mapTo(linkedSetOf()) { it.sample.id })
        }
        val referenceRanges = contextual.values.flatten().map { it.range }
        val probes = claims.sortedWith(compareBy({ it.range.start }, { it.id })).asSequence()
            .filter { claim -> contextual.any { (person, anchors) -> person != claim.person && anchors.size == 2 } &&
                ShortVoiceReviewPolicy.canProbe(claim.range, referenceRanges) && clean(claim) }
            .take(ShortVoiceReviewPolicy.MAX_PROBES).toList()
        return if (probes.isEmpty()) null else Plan(recording, fingerprint, generation, registered, contextual, probes)
    }

    fun loadPlan(context: Context, store: LocalStore, id: String, generation: Long): Plan? {
        val recording = store.recordings().find(id) ?: return null
        val overlap = SpeakerOverlapIndex.read(store, recording, generation) ?: return null
        val rows = store.speech().recording(id).filterNot { it.hidden }.sortedWith(compareBy({ it.startSample }, { it.id }))
        val assignments = rows.map { it.id }.chunked(200).flatMap(store.voices()::contextAssignments)
            .associateBy { it.utteranceId }
        val conflicts = store.speech().speakerConflictsNow(logical(recording)).toSet()
        val gaps = HistorySpeakerPolicy.recordedBreaks(store.gaps().historyBoundaries(listOf(id), generation))
        return plan(context, store, recording, generation, rows, assignments, conflicts, overlap, gaps[id].orEmpty())
    }

    fun hasResult(store: LocalStore, plan: Plan): Boolean =
        store.maintenance().value(key(plan.recording.id, plan.generation))?.let(ShortVoiceReviewReceipt::decode)
            ?.let { it.contextDigest == plan.contextDigest && it.planDigest == plan.digest } == true

    fun save(store: LocalStore, plan: Plan, withheld: Set<String>) {
        check(store.inTransaction())
        val value = ShortVoiceReviewReceipt(plan.contextDigest, plan.digest, plan.probeDigests.filterKeys { it in withheld }).encode()
        store.maintenance().put(LocalMeta(key(plan.recording.id, plan.generation), value))
    }

    fun sharesRegistrationAudio(sampleHash: String, targetAtSamePosition: ByteArray): Boolean =
        TosSigning.hash(targetAtSamePosition) == sampleHash

    fun containsExactVoice(registration: ByteArray, excerpt: ByteArray): Boolean {
        require(excerpt.size >= 2 && excerpt.size % 2 == 0 && registration.size % 2 == 0)
        val prefix = IntArray(excerpt.size)
        var matched = 0
        for (index in 1 until excerpt.size) {
            while (matched > 0 && excerpt[index] != excerpt[matched]) matched = prefix[matched - 1]
            if (excerpt[index] == excerpt[matched]) matched++
            prefix[index] = matched
        }
        matched = 0
        for ((index, value) in registration.withIndex()) {
            while (matched > 0 && value != excerpt[matched]) matched = prefix[matched - 1]
            if (value == excerpt[matched]) matched++
            if (matched == excerpt.size) {
                if ((index + 1 - matched) % 2 == 0) return true
                matched = prefix[matched - 1]
            }
        }
        return false
    }

    /** Both intervals are sample-aligned PCM16. Reject an exactly reused second at either boundary. */
    fun sharesVoiceBoundary(left: ByteArray, right: ByteArray): Boolean {
        fun suffixMatchesPrefix(tail: ByteArray, head: ByteArray): Boolean {
            val source = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val pattern = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val length = pattern.remaining()
            if (minOf(source.remaining(), length) < 16_000) return false
            val prefix = IntArray(length)
            var matched = 0
            for (i in 1 until length) {
                while (matched > 0 && pattern[i] != pattern[matched]) matched = prefix[matched - 1]
                if (pattern[i] == pattern[matched]) matched++
                prefix[i] = matched
            }
            matched = 0
            for (i in 0 until source.remaining()) {
                while (matched > 0 && source[i] != pattern[matched]) matched = prefix[matched - 1]
                if (source[i] == pattern[matched]) matched++
                if (matched == length) {
                    if (i == source.remaining() - 1) return true
                    matched = prefix[matched - 1]
                }
            }
            return matched >= 16_000
        }
        return suffixMatchesPrefix(left, right) || suffixMatchesPrefix(right, left)
    }

    fun currentWithheld(
        context: Context, store: LocalStore, rows: List<Utterance>, assignments: Map<String, IdentityAssignment>,
        conflicts: Set<String>, generation: Long, overlaps: Map<String, SpeakerOverlapFrames>,
        breaks: Map<String, List<SampleRange>>,
    ): Set<String> {
        val permit = FileVoiceScope.shared.permit() ?: return emptySet()
        if (!authorized(context, generation)) return emptySet()
        val withheld = rows.groupBy { it.recordingId }.flatMap { (id, turns) ->
            val result = store.maintenance().value(key(id, generation)) ?: return@flatMap emptyList()
            val current = store.recordings().find(id) ?: return@flatMap emptyList()
            val acoustic = overlaps[id] ?: return@flatMap emptyList()
            val review = plan(context, store, current, generation, turns.sortedWith(compareBy({ it.startSample }, { it.id })),
                assignments, conflicts, acoustic, breaks[id].orEmpty()) ?: return@flatMap emptyList()
            ShortVoiceReviewReceipt.decode(result)?.currentWithheld(review.contextDigest, review.probeDigests).orEmpty()
        }.toSet()
        return if (FileVoiceScope.shared.allows(permit) && authorized(context, generation)) withheld else emptySet()
    }
}

class ShortVoiceReviewWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        if (CloudOnlyVoiceMode.enabled) return@withContext Result.success()
        val id = inputData.getString("recording") ?: return@withContext Result.failure()
        val generation = inputData.getLong("generation", -1)
        fun authorized() = ShortVoiceReview.authorized(applicationContext, generation)
        if (!authorized()) return@withContext Result.success()
        val epoch = OperationGate.epoch.get()
        val permit = FileVoiceScope.shared.permit() ?: return@withContext Result.retry()
        fun current() = !isStopped && authorized() && OperationGate.epoch.get() == epoch && !OperationGate.busy &&
            FileVoiceScope.shared.allows(permit) && CaptureStatus.owner.get() == null &&
            CaptureStatus.state.value.mode in setOf("OFF", "PAUSED")
        if (!current() || !LocalVoiceEncoders.lock.tryLock()) return@withContext Result.retry()
        try {
            val context = applicationContext
            val store = LocalStore.get(context)
            val plan = store.runInTransaction(Callable { ShortVoiceReview.loadPlan(context, store, id, generation) })
                ?: return@withContext Result.success()
            if (ShortVoiceReview.hasResult(store, plan)) return@withContext Result.success()
            val withheld = infer(store, plan, ::current) ?: return@withContext Result.retry()
            val saved = OperationGate.shared {
                store.runInTransaction(Callable {
                    val check = ShortVoiceReview.loadPlan(context, store, id, generation)
                    if (!current() || check?.digest != plan.digest) return@Callable false
                    ShortVoiceReview.save(store, plan, withheld)
                    true
                })
            }
            if (saved || !authorized()) Result.success() else Result.retry()
        } catch (error: CancellationException) {
            throw error
        } catch (_: MaintenanceBusy) {
            Result.retry()
        } catch (_: LinkageError) {
            Result.failure()
        } catch (_: Exception) {
            Result.failure()
        } finally {
            LocalVoiceEncoders.lock.unlock()
        }
    }

    private fun infer(store: LocalStore, plan: ShortVoiceReview.Plan, current: () -> Boolean): Set<String>? {
        val context = applicationContext
        val audioDirectory = File(context.filesDir, "audio")
        fun read(recording: Recording, ranges: List<SampleRange>, maxSamples: Long): Map<SampleRange, ByteArray>? =
            readSealedRecordingPcmRanges(audioDirectory, recording, plan.generation, ranges, maxSamples,
                store.recoveries()::find, current)
        val anchors = plan.contextual.mapValues { (_, claims) -> claims.map { ShortVoiceReviewPolicy.center(it.range) } }
        val evidenceRanges = (anchors.values.flatten() + plan.probes.map { it.range }).distinct()
        val references = plan.registered.values.flatMap { it.sources }.distinctBy { it.sample.id }
        val usesShortRegistrations = plan.registered.values.any { it.paired }
        val comparisons = references.map { it.range }.filter { it.end <= plan.recording.samples }.distinct()
        val targetPcm = read(plan.recording, evidenceRanges, 1_728_000) ?: return null
        val targetHashes = mutableMapOf<SampleRange, String>()
        for (ranges in comparisons.chunked(6)) {
            val comparisonPcm = read(plan.recording, ranges, 1_536_000) ?: return null
            comparisonPcm.forEach { (range, pcm) -> targetHashes[range] = TosSigning.hash(pcm) }
        }
        val partsBySample = mutableMapOf<String, List<ByteArray>>()
        var registrationReadInterrupted = false
        for ((source, group) in references.groupBy { it.recording }) {
            for (ranges in group.chunked(6)) {
                val input = try {
                    read(source, ranges.map { it.range }, 1_536_000) ?: return null
                } catch (_: java.io.IOException) {
                    registrationReadInterrupted = true
                    break
                }
                catch (_: IllegalArgumentException) { break }
                catch (_: SecurityException) { break }
                for (reference in ranges) {
                    if (!current()) return null
                    val pcm = input.getValue(reference.range)
                    val hash = reference.sample.pcmHash
                    if (TosSigning.hash(pcm) != hash || targetHashes[reference.range] == hash) continue
                    val samples = pcm.size / 2L
                    val cuts = if (ShortVoiceReviewPolicy.isShortRegistration(samples)) {
                        listOf(ShortVoiceReviewPolicy.center(SampleRange(0, samples)))
                    } else ShortVoiceReviewPolicy.registeredWindows(samples)
                    val parts = cuts.map { pcm.copyOfRange((it.start * 2).toInt(), (it.end * 2).toInt()) }
                    val overlapsTarget = targetPcm.values.any { excerpt ->
                        if (!current()) return null
                        ShortVoiceReview.containsExactVoice(pcm, excerpt) || (usesShortRegistrations &&
                            parts.any { ShortVoiceReview.sharesVoiceBoundary(it, excerpt) })
                    }
                    if (!overlapsTarget) partsBySample[reference.sample.id] = parts
                }
            }
        }
        if (!current()) return null
        val first = LocalVoiceEncoders.open(applicationContext, "eres2net-base")
        try {
            val second = LocalVoiceEncoders.open(applicationContext, "campplus-advanced")
            try {
                fun embed(pcm: ByteArray) = LocalVoiceEncoders.embed(first, second, pcm, current)
                val vectors = mutableMapOf<String, List<ShortVoiceReviewPolicy.Embedding>?>()
                val sharedAudio = mutableMapOf<List<String>, Boolean>()
                fun sharesAudio(left: ShortVoiceReview.Reference, right: ShortVoiceReview.Reference): Boolean {
                    val leftId = left.sample.id
                    val rightId = right.sample.id
                    return sharedAudio.getOrPut(listOf(leftId, rightId).sorted()) {
                        partsBySample[leftId].orEmpty().any { lhs ->
                            partsBySample[rightId].orEmpty().any { rhs -> ShortVoiceReview.sharesVoiceBoundary(lhs, rhs) }
                        }
                    }
                }
                fun pair(samples: List<ShortVoiceReview.Reference>): ShortVoiceReviewPolicy.References? {
                    if (samples.any { it.sample.id !in partsBySample }) return null
                    if (samples.size == 2 && sharesAudio(samples[0], samples[1])) return null
                    val points = mutableListOf<ShortVoiceReviewPolicy.Embedding>()
                    for (sample in samples) {
                        val key = sample.sample.id
                        if (key !in vectors) {
                            val waveform = partsBySample.getValue(key)
                            vectors[key] = waveform.mapNotNull(::embed).takeIf { it.size == waveform.size }
                        }
                        points += vectors[key] ?: return null
                    }
                    if (points.size != 2) return null
                    return if (samples.size == 2) ShortVoiceReviewPolicy.pairedRegistration(points[0], points[1])
                    else ShortVoiceReviewPolicy.references(points[0], points[1])
                }
                val entries = plan.registered.entries.toList()
                val firstPerson = entries[0]
                val secondPerson = entries[1]
                val registered = firstPerson.value.options().firstNotNullOfOrNull chooseFirst@ { firstSamples ->
                    if (!current()) return null
                    val firstPair = pair(firstSamples) ?: return@chooseFirst null
                    secondPerson.value.options().firstNotNullOfOrNull chooseSecond@ { secondSamples ->
                        if (!current()) return null
                        val hashes = (firstSamples + secondSamples).map { it.sample.pcmHash }
                        if (hashes.size != hashes.distinct().size) return@chooseSecond null
                        if ((firstSamples.size == 2 || secondSamples.size == 2) && firstSamples.any { lhs ->
                                secondSamples.any { rhs -> sharesAudio(lhs, rhs) }
                            }) return@chooseSecond null
                        val secondPair = pair(secondSamples) ?: return@chooseSecond null
                        linkedMapOf(firstPerson.key to firstPair, secondPerson.key to secondPair)
                    }
                } ?: return if (current() && !registrationReadInterrupted) emptySet() else null
                val contextual = linkedMapOf<String, List<ShortVoiceReviewPolicy.Embedding>>()
                for (person in registered.keys) {
                    if (!current()) return null
                    contextual[person] = anchors.getValue(person).map { range ->
                        embed(targetPcm.getValue(range)) ?: return if (current()) emptySet() else null
                    }
                }
                val contextPairs = contextual.mapValues { (_, refs) ->
                    if (refs.size == 2) ShortVoiceReviewPolicy.references(refs[0], refs[1]) else null
                }
                val withheld = mutableSetOf<String>()
                for (probe in plan.probes) {
                    if (!current()) return null
                    val embedding = embed(targetPcm.getValue(probe.range)) ?: continue
                    val other = registered.keys.first { it != probe.person }
                    val otherContext = contextPairs[other] ?: continue
                    val claimed = registered.getValue(probe.person)
                    val rival = registered.getValue(other)
                    val claimContext = contextPairs[probe.person]
                    val reject = if (claimContext != null) {
                        ShortVoiceReviewPolicy.shouldWithhold(embedding, claimed, rival, claimContext, otherContext)
                    } else {
                        val single = contextual.getValue(probe.person).singleOrNull() ?: continue
                        ShortVoiceReviewPolicy.shouldWithholdWithSingleClaimedAnchor(embedding, claimed, rival, single, otherContext)
                    }
                    if (reject) withheld += probe.id
                }
                return if (current()) withheld else null
            } finally { second.release() }
        } finally { first.release() }
    }
}
