package cn.anran.aiassistant.direct.identity

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.workDataOf
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.identity.WholeSpeakerMergeDiagnostic.Field
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Local reading projection. Acoustics and enrollment decisions never rewrite the original turns. */
internal object WholeConversationSpeakers {
    data class Crop(val row: Utterance, val range: SampleRange, val shortLink: Boolean = false) {
        val coversTurn get() = !shortLink && range.start == row.startSample && range.end == row.endSample
    }
    data class Group(val id: String, val rows: List<Utterance>, val crops: List<Crop>,
                     val attachmentOnly: Boolean = false, val anchorPerson: String? = null) {
        val hasIndependentTurns get() = crops.map { it.row.id }.distinct().size >= 2
    }
    data class Plan(val stamp: String, val parts: Map<String, AnonymousVoiceGroups.Part>, val groups: List<Group>,
                    val unreadable: Set<String>, val previousStamp: String? = null,
                    val diagnostic: Map<Field, Int> = emptyMap()) {
        fun matchesReceipt(stored: String) = stored == stamp || stored == previousStamp
    }
    data class Registration(val person: String, val sample: VoiceSample)
    data class Roster(val stamp: String, val registrations: List<Registration>)
    data class Outcome(val aliases: Map<String, String>, val names: Map<String, String>, val unreadable: Set<String> = emptySet(),
                       val diagnostic: Map<Field, Int> = emptyMap())
    data class ReceiptCounts(val merged: Int, val named: Int)

    fun workName(logical: String, generation: Long) = "whole-speakers:$generation:$logical"
    private fun receiptKey(logical: String, generation: Long) = "voice-whole-speakers:$generation:$logical"
    private fun latestJobKey(logical: String, generation: Long) = "voice-whole-speakers-job:$generation:$logical"
    private fun fileRefreshPrefix(generation: Long) = "voice-whole-file:$generation:"
    private val fileRefreshLock = Any()

    fun hasReceipt(store: LocalStore, logical: String, generation: Long) =
        store.maintenance().value(receiptKey(logical, generation)) != null

    fun observeLatestJob(context: Context, logical: String, generation: Long) =
        LocalStore.get(context).maintenance().observeValue(latestJobKey(logical, generation))

    fun markStarted(store: LocalStore, logical: String, generation: Long, id: String) {
        val key = latestJobKey(logical, generation)
        if (store.maintenance().value(key) != id) store.maintenance().put(LocalMeta(key, id))
    }

    fun schedule(context: Context, logical: String, generation: Long, automatic: Boolean, refresh: Boolean = false): Operation? {
        if (CloudOnlyVoiceMode.enabled) return null
        if (!ShortVoiceReview.authorized(context, generation)) return null
        return enqueue(WorkManager.getInstance(context), logical, generation, automatic, refresh)
    }

    private fun enqueue(manager: WorkManager, logical: String, generation: Long, automatic: Boolean, refresh: Boolean,
                        fileWorkId: UUID? = null): Operation {
        val builder = OneTimeWorkRequestBuilder<WholeConversationSpeakerWorker>()
            .setInputData(workDataOf("logical" to logical, "generation" to generation, "automatic" to automatic, "refresh" to refresh))
            .setInitialDelay(if (automatic) 20L else 0L, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
        fileWorkId?.let(builder::setId)
        // A source change after the previous receipt was committed still needs a successor.
        val policy = if (refresh) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        return manager.enqueueUniqueWork(workName(logical, generation), policy, builder.build())
    }

    fun importHeld(store: LocalStore, records: List<Recording>, generation: Long) = records.any {
        it.endReason == AudioImportRepository.IMPORTED && VoiceBackfillPlanner.isImportHeld(store, it.id, generation)
    }

    fun rememberFileRefresh(context: Context, store: LocalStore, recording: Recording, generation: Long, fileJobId: String): String? {
        check(store.inTransaction())
        if (CloudOnlyVoiceMode.enabled) return null
        if (recording.endedAt == null || !ShortVoiceReview.authorized(context, generation) ||
            importHeld(store, listOf(recording), generation)) return null
        val logical = recording.logicalId.ifBlank { recording.id }
        val key = fileRefreshPrefix(generation) + fileJobId
        store.maintenance().put(LocalMeta(key, "pending:$logical"))
        return key
    }

    fun dispatchFileRefresh(context: Context, store: LocalStore, generation: Long, key: String) = synchronized(fileRefreshLock) {
        val dao = store.maintenance()
        val logical = dao.value(key)?.removePrefix("pending:") ?: return@synchronized
        val records = store.business().conversationSegmentsNow(logical)
        if (ShortVoiceReview.authorized(context, generation) && records.isNotEmpty() &&
            !ConversationDeletion.deletedLogical(store, generation, logical) && !importHeld(store, records, generation)) {
            val manager = WorkManager.getInstance(context)
            val id = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8))
            if (manager.getWorkInfoById(id).get(5, TimeUnit.SECONDS) == null) {
                enqueue(manager, logical, generation, automatic = true, refresh = true, fileWorkId = id)
                    .result.get(5, TimeUnit.SECONDS)
            }
        }
        dao.remove(key)
    }

    fun resumeFileRefreshes(context: Context) = OperationGate.shared {
        if (CloudOnlyVoiceMode.enabled) return@shared
        val generation = context.getSharedPreferences("settings", 0).getLong("generation", 0)
        val store = LocalStore.get(context)
        val prefix = fileRefreshPrefix(generation)
        var after = prefix
        while (true) {
            val keys = store.maintenance().pendingOperationalIntents(prefix, "voice-whole-file:$generation;", after)
            if (keys.isEmpty()) break
            for (key in keys) runCatching { dispatchFileRefresh(context, store, generation, key) }
            after = keys.last()
        }
    }

    fun remove(store: LocalStore, recording: String, generation: Long) {
        val logical = store.recordings().find(recording)?.logicalId.orEmpty().ifBlank { recording }
        store.maintenance().remove(receiptKey(logical, generation))
        store.maintenance().remove(latestJobKey(logical, generation))
    }

    fun refreshRequested(context: Context, recording: String, generation: Long): Operation? {
        if (CloudOnlyVoiceMode.enabled) return null
        if (!ShortVoiceReview.authorized(context, generation)) return null
        val store = LocalStore.get(context)
        val logical = store.recordings().find(recording)?.logicalId.orEmpty().ifBlank { recording }
        return if (store.maintenance().value(receiptKey(logical, generation)) != null)
            schedule(context, logical, generation, automatic = true, refresh = true) else null
    }

    fun mayProcess() = CaptureStatus.state.value.let {
        !CloudOnlyVoiceMode.enabled && it.sessionId == null && !it.pausedConversation && it.mode in setOf("OFF", "MONITORING", "WAKE_STANDBY", "PAUSED", "AUDIO_INTERRUPTED")
    }

    fun plan(context: Context, store: LocalStore, logical: String, generation: Long, rows: List<Utterance>,
             assignments: Map<String, IdentityAssignment>, conflicts: Set<String>,
             base: Map<String, HistorySpeakerDecision>): Plan? {
        if (CloudOnlyVoiceMode.enabled) return null
        val records = store.business().conversationSegmentsNow(logical)
        if (records.isEmpty() || records.any { it.endedAt == null }) return null
        val parts = records.mapNotNull { record ->
            if (record.endReason.startsWith("VOICE_SAMPLE")) return@mapNotNull null
            AnonymousVoiceGroups.part(context, store, record, generation)?.let { record.id to it }
        }.toMap()
        if (parts.isEmpty()) return null
        val missing = records.filter { !it.endReason.startsWith("VOICE_SAMPLE") && it.samples > 0 && it.id !in parts }
        val simultaneous = overlappingTurns(rows)
        val stable = linkedMapOf<ConversationSpeaker.Cluster, MutableList<Utterance>>()
        val namedAnchors = linkedMapOf<String, MutableList<Utterance>>()
        val nameAccess by lazy { VoiceIdentity.checks(context, store) }
        val playback by lazy { AssistantPlaybackProtection.read(store, parts.keys) }
        val isolated = mutableListOf<Group>()
        var belowMinimum = 0
        fun isolatedCandidate(row: Utterance): Group? {
            val group = singleton(row)
            if (group == null) belowMinimum++
            return group
        }
        for (row in rows) {
            val decision = base[row.id] ?: continue
            val speaker = decision.speaker ?: continue
            val part = parts[row.recordingId] ?: continue
            val assignment = assignments[row.id]
            if (!row.final || row.hidden || !TranscriptReducer.hasAudioAnchor(row) || row.endSample > part.recording.samples ||
                decision.containsOverlap || decision.simultaneousSpeech || decision.overlapsAssistantPlayback ||
                decision.withheldByLocalReview || row.id in conflicts || row.id in simultaneous) continue
            if (speaker is ConversationSpeaker.Person) {
                if (!playback.overlaps(row) && decision.inheritedFrom.isEmpty() &&
                    !decision.legacyCloudName && !decision.automaticNameWithOverlap &&
                    assignment?.personId != null && nameAccess.canAnchorPerson(assignment.personId, speaker.id, generation))
                    namedAnchors.getOrPut(speaker.id) { mutableListOf() }.add(row)
                continue
            }
            if (assignment?.personId != null || assignment?.source in setOf("HUMAN", IdentityPolicy.CLOUD_CONFLICT)) continue
            if (speaker is ConversationSpeaker.Cluster && decision.supportedGroup && decision.anonymousNumber != null) {
                stable.getOrPut(speaker) { mutableListOf() }.add(row)
            } else if (row.endSample - row.startSample >= 112_000L) {
                val left = SampleRange(row.startSample + 4_000, row.startSample + 52_000)
                val right = SampleRange(row.endSample - 52_000, row.endSample - 4_000)
                isolated.add(Group(row.id, listOf(row), listOf(Crop(row, left), Crop(row, right))))
            } else {
                isolatedCandidate(row)?.let(isolated::add)
            }
        }
        fun representatives(turns: List<Utterance>): List<Crop> {
            val selected = mutableListOf<Crop>()
            val ranked = turns.sortedWith(compareByDescending<Utterance> { it.endSample - it.startSample in 32_000L..48_000L }
                .thenByDescending { it.endSample - it.startSample })
            for (row in ranked) {
                val length = minOf(48_000L, row.endSample - row.startSample)
                if (length < 32_000L) continue
                val start = row.startSample + (row.endSample - row.startSample - length) / 2
                val range = SampleRange(start, start + length)
                if (selected.any { it.row.recordingId == row.recordingId &&
                        range.start < it.range.end + 8_000 && it.range.start < range.end + 8_000 }) continue
                selected.add(Crop(row, range, base.getValue(row.id).shortNeighbors != null))
                if (selected.size == 4) break
            }
            return selected
        }
        val groups = stable.values.mapNotNull { turns ->
            val selected = representatives(turns)
            if (selected.size >= 2) Group(turns.first().id, turns, selected)
            else turns.singleOrNull()?.let(::isolatedCandidate)
        } + isolated + namedAnchors.mapNotNull { (person, turns) ->
            val selected = representatives(turns)
            if (selected.size >= 2) Group(turns.first().id, turns, selected, anchorPerson = person) else null
        }
        // Older receipts cannot attest to unselected physical parts.
        val shape = JSONArray().put(4).put(logical).put(generation)
        val previous = JSONArray().put(3).put(logical).put(generation)
        fun addPart(item: JSONArray) { shape.put(item); previous.put(item) }
        for ((id, part) in parts) {
            addPart(JSONArray().put(id).put(part.source.file.path).put(part.modified).put(part.recording.samples)
                .put(part.recording.endedAt).put(part.source.recoveredSha256))
        }
        for (record in missing) addPart(JSONArray().put("missing-audio").put(record.id).put(record.samples).put(record.endedAt))
        for (group in groups) {
            val members = JSONArray()
            for (row in group.rows) members.put(JSONArray().put(row.id).put(row.recordingId).put(row.startSample).put(row.endSample))
            val crops = JSONArray()
            for (crop in group.crops) crops.put(JSONArray().put(crop.row.id).put(crop.range.start).put(crop.range.end).put(crop.shortLink))
            shape.put(JSONArray().put(group.id).put(members).put(crops).put(group.attachmentOnly).put(group.anchorPerson))
            if (!group.attachmentOnly && group.anchorPerson == null)
                previous.put(JSONArray().put(group.id).put(members).put(crops))
        }
        val diagnostic = mapOf(
            Field.UNLOCATED_TURNS to rows.count { it.final && !it.hidden && !TranscriptReducer.hasAudioAnchor(it) },
            Field.BELOW_MINIMUM to belowMinimum,
        )
        return Plan(hash(shape), parts, groups, missing.mapTo(hashSetOf()) { it.id }, hash(previous), diagnostic)
    }

    private fun singleton(row: Utterance): Group? {
        val length = minOf(48_000L, row.endSample - row.startSample)
        if (length < 16_000L) return null
        val start = row.startSample + (row.endSample - row.startSample - length) / 2
        return Group(row.id, listOf(row), listOf(Crop(row, SampleRange(start, start + length))), attachmentOnly = true)
    }

    private fun overlappingTurns(rows: List<Utterance>): Set<String> = buildSet {
        val timed = rows.filter { it.final && !it.hidden && TranscriptReducer.hasAudioAnchor(it) }.groupBy { it.recordingId }
        for (file in timed.values) {
            val ordered = file.sortedBy { it.startSample }
            var earlierEnd = 0L
            for ((index, row) in ordered.withIndex()) {
                if (earlierEnd > row.startSample || ordered.getOrNull(index + 1)?.startSample?.let { it < row.endSample } == true)
                    add(row.id)
                earlierEnd = maxOf(earlierEnd, row.endSample)
            }
        }
    }

    fun roster(context: Context, store: LocalStore): Roster {
        val checks = VoiceIdentity.checks(context, store)
        val registrations = store.voices().ready().mapNotNull { sample ->
            val provider = sample.providerId ?: return@mapNotNull null
            val config = sample.voiceConfigId ?: return@mapNotNull null
            val reference = VoiceReference(sample.id, sample.personId, provider, sample.alias, sample.consentVersion, config)
            if (sample.reviewedAt == null || sample.pcmHash.length != 64 ||
                !runCatching {
                    checks.usable(reference) && VoiceSuggestions.acousticApprovalAllowed(store, sample) &&
                        VoiceSuggestions.playbackApprovalAllowed(store, sample)
                }.getOrDefault(false)
            ) return@mapNotNull null
            Registration(checks.canonical(sample.personId), sample)
        }.sortedBy { it.sample.id }
        val shape = JSONArray()
        for ((person, sample) in registrations) {
            shape.put(JSONArray().put(person).put(sample.id).put(sample.generation).put(sample.consentVersion)
                .put(sample.pcmHash).put(sample.recordingId).put(sample.startSample).put(sample.endSample)
                .put(sample.voiceConfigId).put(sample.reviewedAt))
        }
        return Roster(hash(shape), registrations)
    }

    fun write(store: LocalStore, logical: String, generation: Long, plan: Plan, roster: Roster, outcome: Outcome): Boolean {
        val key = receiptKey(logical, generation)
        val previous = store.maintenance().value(key)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val aliases = previous?.optJSONObject("aliases")
        val before = aliases?.let { old -> old.keys().asSequence().associateWith(old::optString) }.orEmpty()
        val value = JSONObject().put("plan", plan.stamp).put("roster", roster.stamp)
            .put("aliases", JSONObject(outcome.aliases)).put("names", JSONObject(outcome.names))
            .put("unreadable", outcome.unreadable.size)
            .put("unreadable_parts", JSONArray(outcome.unreadable.sorted()))
            .put("diagnostic", WholeSpeakerMergeDiagnostic.encode(plan.diagnostic + outcome.diagnostic))
            .put("singleton_policy", WholeSpeakerMatch.SINGLETON_POLICY_VERSION)
        store.maintenance().put(LocalMeta(key, value.toString()))
        return before != outcome.aliases || (outcome.aliases.isNotEmpty() &&
            (previous?.optString("plan") != plan.stamp || unreadableParts(previous) != outcome.unreadable))
    }

    fun diagnostic(store: LocalStore, logical: String, generation: Long): JSONObject? {
        val raw = store.maintenance().value(receiptKey(logical, generation)) ?: return null
        return JSONObject(raw).optJSONObject("diagnostic")?.let(WholeSpeakerMergeDiagnostic::export)
    }

    fun cachedCounts(store: LocalStore, logical: String, generation: Long, plan: Plan, roster: Roster): ReceiptCounts? {
        // Registration rows do not reflect every repair or temporary read failure of a reference audio file.
        if (roster.registrations.isNotEmpty()) return null
        val raw = store.maintenance().value(receiptKey(logical, generation)) ?: return null
        val value = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (value.optInt("singleton_policy") != WholeSpeakerMatch.SINGLETON_POLICY_VERSION ||
            !WholeSpeakerMergeDiagnostic.matchesPlan(value.optJSONObject("diagnostic"), plan.diagnostic)) return null
        return matchingCounts(raw, plan.stamp, roster.stamp)
    }

    fun matchingCounts(raw: String?, plan: String, roster: String): ReceiptCounts? {
        val value = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (value.optString("plan") != plan || value.optString("roster") != roster ||
            value.optInt("unreadable") != 0 || value.optBoolean("recheck")) return null
        val aliases = value.optJSONObject("aliases") ?: return null
        val names = value.optJSONObject("names") ?: return null
        return ReceiptCounts(aliases.length(), names.length())
    }

    /** A manual correction may remove a member without undoing other independently supported groups. */
    fun retainAfterCorrection(store: LocalStore, logical: String, generation: Long, before: Plan, after: Plan) {
        val key = receiptKey(logical, generation)
        val value = store.maintenance().value(key)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        if (!before.matchesReceipt(value.optString("plan")) ||
            before.parts != after.parts || before.unreadable != after.unreadable) return
        if (before.stamp == after.stamp) {
            if (before.diagnostic != after.diagnostic && value.remove("diagnostic") != null)
                store.maintenance().put(LocalMeta(key, value.toString()))
            return
        }
        val retained = unchangedGroups(before.groups, after.groups)
        val aliases = value.optJSONObject("aliases") ?: return
        val names = value.optJSONObject("names") ?: return
        val remainingAliases = JSONObject()
        val oldGroups = before.groups.associateBy { it.id }
        val sameCompetition = sameAttachmentCompetition(before.groups, after.groups)
        for (id in aliases.keys()) {
            val root = aliases.optString(id)
            if (id in retained && root in retained && (oldGroups[id]?.attachmentOnly != true || sameCompetition))
                remainingAliases.put(id, root)
        }
        val remainingNames = JSONObject()
        for (id in names.keys()) if (id in retained) remainingNames.put(id, names.optString(id))
        value.put("plan", after.stamp).put("aliases", remainingAliases).put("names", remainingNames)
        // Let a later background verification consider any new anchors introduced by the correction.
        value.put("recheck", true)
        value.remove("diagnostic")
        store.maintenance().put(LocalMeta(key, value.toString()))
    }

    internal fun unchangedGroups(before: List<Group>, after: List<Group>): Set<String> {
        val oldGroups = before.associateBy { it.id }
        return after.filter { current ->
            val old = oldGroups[current.id] ?: return@filter false
            old.crops == current.crops && old.anchorPerson == current.anchorPerson &&
                old.attachmentOnly == current.attachmentOnly && old.rows.containsAll(current.rows)
        }.mapTo(hashSetOf()) { it.id }
    }

    internal fun sameAttachmentCompetition(before: List<Group>, after: List<Group>): Boolean {
        fun evidence(groups: List<Group>) = groups.filterNot { it.attachmentOnly }
            .map { Triple(it.id, it.anchorPerson, it.crops) }
        return evidence(before) == evidence(after)
    }

    internal fun completeAttachmentCompetition(groups: List<Group>, encoded: Set<String>): Boolean =
        groups.filter { !it.attachmentOnly && it.hasIndependentTurns }.all { it.id in encoded }

    fun apply(context: Context, store: LocalStore, logical: String, generation: Long, rows: List<Utterance>,
              assignments: Map<String, IdentityAssignment>, conflicts: Set<String>,
              base: Map<String, HistorySpeakerDecision>, includeNames: Boolean = true,
              preparedPlan: Plan? = null): Map<String, HistorySpeakerDecision> {
        if (CloudOnlyVoiceMode.enabled) return base
        val raw = store.maintenance().value(receiptKey(logical, generation)) ?: return base
        if (!ShortVoiceReview.authorized(context, generation) || OperationGate.busy) return base
        val permit = FileVoiceScope.shared.permit() ?: return base
        val value = runCatching { JSONObject(raw) }.getOrNull() ?: return base
        val plan = preparedPlan ?: plan(context, store, logical, generation, rows, assignments, conflicts, base) ?: return base
        if (!plan.matchesReceipt(value.optString("plan"))) return base
        val groups = plan.groups.associateBy { it.id }
        val aliases = value.optJSONObject("aliases") ?: return base
        val unreadable = unreadableParts(value)
        val names = value.optJSONObject("names")?.takeIf {
            includeNames && it.length() > 0 && roster(context, store).stamp == value.optString("roster")
        }
        val nameAccess by lazy { VoiceIdentity.checks(context, store) }
        val roots = aliases.keys().asSequence().map(aliases::optString).toSet()
        var nextNumber = (base.values.maxOfOrNull { it.anonymousNumber ?: 0 } ?: 0) + 1
        val mergedSpeakers = mutableMapOf<String, Pair<ConversationSpeaker, Int>>()
        val output = base.toMutableMap()
        for (group in plan.groups) {
            val root = groups[aliases.optString(group.id)] ?: group
            if (group.anchorPerson != null) continue
            if (root.anchorPerson != null) {
                if (includeNames && group.attachmentOnly && root.crops.all { crop ->
                        crop.row.recordingId !in unreadable && assignments[crop.row.id]?.personId?.let {
                            nameAccess.canAnchorPerson(it, root.anchorPerson, generation)
                        } == true
                    }) {
                    for (row in applicableRows(group, unreadable)) {
                        output[row.id] = base.getValue(row.id).copy(speaker = ConversationSpeaker.Person(root.anchorPerson),
                            anonymousNumber = null, supportedGroup = false, inheritedFrom = root.crops.map { it.row.id })
                    }
                }
                continue
            }
            val name = names?.optString(group.id).orEmpty().takeIf { it.isNotEmpty() }
            if (root === group && root.id !in roots && name == null) continue
            val (alias, number) = mergedSpeakers.getOrPut(root.id) {
                val original = base.getValue(root.id)
                val row = root.rows.first()
                val key = if (original.anonymousNumber != null) checkNotNull(original.speaker)
                    else ConversationSpeaker.Cluster(row.recordingId, row.epoch, -2, row.startSample)
                key to (original.anonymousNumber ?: nextNumber++)
            }
            val verified = if (name == null) emptySet() else group.crops.filter { it.coversTurn }.mapTo(mutableSetOf()) { it.row.id }
            for (row in applicableRows(group, unreadable)) {
                val previous = base.getValue(row.id)
                val person = name.takeIf { row.id in verified }
                output[row.id] = previous.copy(
                    speaker = person?.let(ConversationSpeaker::Person) ?: alias,
                    anonymousNumber = number.takeIf { person == null },
                    supportedGroup = person == null,
                )
            }
        }
        return if (ShortVoiceReview.authorized(context, generation) && FileVoiceScope.shared.allows(permit) &&
            !OperationGate.busy) output else base
    }

    fun applicableRows(group: Group, unreadable: Set<String>): List<Utterance> =
        group.rows.filterNot { it.recordingId in unreadable }

    private fun unreadableParts(value: JSONObject?): Set<String> = value?.optJSONArray("unreadable_parts")?.let { parts ->
        (0 until parts.length()).mapTo(hashSetOf(), parts::optString)
    }.orEmpty()

    private fun hash(shape: JSONArray) = TosSigning.hash(shape.toString().toByteArray(Charsets.UTF_8))
}
