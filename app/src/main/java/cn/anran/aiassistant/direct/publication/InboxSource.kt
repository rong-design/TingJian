package cn.anran.aiassistant.direct.publication

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.publication.InboxContent.Kind
import cn.anran.aiassistant.direct.publication.InboxContent.MinutesState
import cn.anran.aiassistant.direct.publication.InboxContent.SourceTime
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.conversationSampleOffsets
import cn.anran.aiassistant.direct.cloud.MixedLanguageFinal
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.export.ConversationExportRepository
import cn.anran.aiassistant.direct.export.TranscriptHeading
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.identity.IdentityPolicy
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.WholeConversationSpeakers
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy
import cn.anran.aiassistant.direct.summary.SummaryRepository
import cn.anran.aiassistant.direct.summary.PostMeetingSelection
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.SummarySourceJournal
import cn.anran.aiassistant.direct.summary.SummarySourceGate
import cn.anran.aiassistant.direct.identity.readingSpeakers
import org.json.JSONObject

/** Freezes the exact on-device source material. Reading this source never asks the model to reprocess a conversation. */
internal object InboxSource {
    sealed interface Preparation {
        data class Ready(val publication: InboxContent.Publication) : Preparation
        enum class Waiting : Preparation { CAPTURE, TRANSCRIPT, NO_TRANSCRIPT, OUTSIDE_SCOPE }
    }

    fun dispatchMaterial(preparation: Preparation, previous: InboxSpoolEntry?): InboxContent.Publication? =
        when (preparation) {
            is Preparation.Ready -> preparation.publication
            Preparation.Waiting.TRANSCRIPT, Preparation.Waiting.NO_TRANSCRIPT ->
                previous?.takeIf { it.possiblyPublished }?.publication
            else -> null
        }

    internal fun correctedTurn(
        base: InboxContent.Turn, row: Utterance, textEditedAt: Long?, assignment: IdentityAssignment?,
        generation: Long, people: Map<String, Person>, displayPersonId: String?,
    ): InboxContent.Turn {
        val manual = assignment?.takeIf {
            IdentityPolicy.manualAnchor(row, it, generation) &&
                it.state in setOf("CONFIRMED", "UNKNOWN")
        }
        fun available(id: String?) = people[id]?.takeUnless { it.deleted || it.revokedAt != null }
        // A text edit preserves the manual audio anchor. Both the original and merged person must still be available.
        val person = if (manual?.state == "CONFIRMED" && available(manual.personId) != null)
            available(displayPersonId)?.name else null
        val corrected = base.corrected(row.displayText, textEditedAt, manual?.state, manual?.createdAt, person)
        return corrected
    }

    fun prepare(
        context: Context, logical: String, generation: Long, namespace: String, eligibleSince: Long,
        checkpoint: InboxContent.Checkpoint? = null,
        historyScope: InboxHistoryScope? = null,
    ): Preparation = OperationGate.shared {
        val settings = context.getSharedPreferences("settings", 0)
        val store = LocalStore.get(context)
        store.runInTransaction<Preparation> {
            val conversation = InboxContent.conversationKey(namespace, logical)
            if (checkpoint != null && !checkpoint.matches(conversation, generation, eligibleSince))
                return@runInTransaction Preparation.Waiting.OUTSIDE_SCOPE
            val pinnedOriginal = checkpoint?.original
            if (settings.getLong("generation", 0) != generation || ConversationDeletion.deletedLogical(store, generation, logical))
                return@runInTransaction Preparation.Waiting.OUTSIDE_SCOPE
            val database = store.openHelper.readableDatabase
            val sessionInfo = store.maintenance().value(SessionInfo.key(logical))
            val edited = database.query("SELECT 1 FROM conversation_edits WHERE logicalId=? AND generation=? AND createdAt>=? LIMIT 1",
                arrayOf(logical, generation, eligibleSince)).use { it.moveToFirst() }
            val started = database.query(
                """SELECT MIN(startedAt),COUNT(endedAt),COUNT(*),
                          MAX(CASE WHEN endReason IN ('AUTO_SILENCE','CALL_OCCUPIED','SYSTEM_SILENCED') THEN endedAt END)
                   FROM recordings
                   WHERE COALESCE(NULLIF(logicalId,''),id)=? AND endReason NOT LIKE 'VOICE_SAMPLE%'""".trimIndent(),
                arrayOf(logical),
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0) ||
                    !InboxEligibility.allows(cursor.getLong(0), sessionInfo, eligibleSince, edited))
                    return@runInTransaction Preparation.Waiting.OUTSIDE_SCOPE
                if (cursor.getLong(1) != cursor.getLong(2) ||
                    (!cursor.isNull(3) && System.currentTimeMillis() - cursor.getLong(3) <= 180_000))
                    return@runInTransaction Preparation.Waiting.CAPTURE
                cursor.getLong(0)
            }
            if (CaptureStatus.inboxUnsettled(logical, generation, SystemClock.elapsedRealtime()))
                return@runInTransaction Preparation.Waiting.CAPTURE
            val continuing = database.query(
                "SELECT 1 FROM capture_gaps WHERE logicalId=? AND generation=? AND state='OPEN' LIMIT 1",
                arrayOf(logical, generation),
            ).use { it.moveToFirst() }
            if (continuing) return@runInTransaction Preparation.Waiting.CAPTURE
            if (SummarySourceGate.waiting(context, store, logical, generation, requireAllImports = false))
                return@runInTransaction Preparation.Waiting.TRANSCRIPT
            val sourceTime = database.query(
                """SELECT r.endReason,
                          EXISTS(SELECT 1 FROM local_meta m WHERE m.id=?||r.id),
                          EXISTS(SELECT 1 FROM audio_recoveries a WHERE a.targetRecordingId=r.id AND a.generation=?
                                 AND a.state='COMMITTED' AND a.mode IN ('USER_ORPHAN','USER_INDEPENDENT')
                                 AND a.timeBasis='FILE_MTIME_ESTIMATE')
                   FROM recordings r WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND r.endReason NOT LIKE 'VOICE_SAMPLE%'
                   ORDER BY r.startedAt,r.id LIMIT 1""".trimIndent(),
                arrayOf(StrategySnapshotPolicy.importKey(""), generation, logical),
            ).use { row ->
                check(row.moveToFirst())
                when {
                    row.getString(0) == "IMPORTED_AUDIO" || row.getInt(1) != 0 -> SourceTime.FILE_IMPORTED_AT
                    row.getString(0) == "ORPHAN_RECOVERED_TIME_ESTIMATE" || row.getInt(2) != 0 -> SourceTime.RECOVERY_ESTIMATE
                    row.getString(0) == "RECOVERED_REVIEW" -> checkpoint?.sourceTimeAt(started)
                    else -> SourceTime.CAPTURE_STARTED
                }
            }
            val segments = store.business().conversationSegmentsNow(logical)
            val lengths = segments.associate { it.id to it.samples }
            val speakerRows = store.business().transcriptNow(logical).filter { it.recordingId in lengths }
            val rows = speakerRows.filter { row ->
                (row.overrideText != null || (row.final && !row.hidden && row.endSample <= lengths.getValue(row.recordingId))) && (row.rawText.isNotBlank() || row.displayText.isNotBlank())
            }
            if (rows.isEmpty()) return@runInTransaction Preparation.Waiting.NO_TRANSCRIPT
            val unlocated = rows.filter {
                !TranscriptReducer.hasAudioAnchor(it) || it.endSample > lengths.getValue(it.recordingId)
            }.mapTo(hashSetOf()) { it.id }
            val conflicts = store.speech().speakerConflictsNow(logical).toSet()
            val replies = ConversationExportRepository.currentAssistantReplies(store.meetingAssistant().replies(logical), rows, conflicts)
            val offsets = conversationSampleOffsets(segments.map { it.id to it.samples })
            val assignments = store.business().historyAssignmentsNow(logical, generation).associateBy { it.utteranceId }
            val people = store.voices().allPeople()
            val peopleById = people.associateBy { it.id }
            val resolved=VoiceIdentity.historySpeakers(context,store,speakerRows,assignments,conflicts,generation,localShortGroups=true)
            val decisions=WholeConversationSpeakers.apply(context,store,logical,generation,speakerRows,assignments,conflicts,resolved)
            val speakers=readingSpeakers(decisions,people)
            val originalLabels=rows.associate { row->row.id to (row.sourceSpeaker?.let{"发言人 $it"} ?: "未标注发言人") }
            val correctedLabels=speakers.mapValues{it.value.label}
            val rawTurns = mutableListOf<InboxContent.Turn>()
            val correctedTurns = mutableListOf<InboxContent.Turn>()
            for (row in rows) {
                val role = if (row.id in replies) "ASSISTANT_QUESTION" else "PARTICIPANT"
                val revisions by lazy { store.speech().revisionsFor(row.id) }
                val fileSource = when {
                    TranscriptReducer.isFileWordRecovery(row) -> "FILE_ASR_RECOVERED"
                    row.epoch.startsWith("backfill:") && row.rawText.any { it in 'A'..'Z' || it in 'a'..'z' } &&
                        revisions.firstOrNull { it.actor != "HUMAN" }?.actor == MixedLanguageFinal.FILE_RETAINED_ENGLISH_ACTOR ->
                        InboxContent.FILE_RETAINED_ENGLISH_SOURCE
                    row.epoch.startsWith("backfill:") -> "FILE_ASR"
                    else -> null
                }
                val position = when {
                    row.id in unlocated -> "UNLOCATED"
                    InboxContent.fileClipAggregate(row.id) -> "FILE_CLIP_RANGE"
                    else -> null
                }
                val base = InboxContent.Turn(row.id, row.recordingId, row.startSample, row.endSample,
                    row.sourceSpeaker, role, row.rawText, row.revision, textSource = fileSource, positionKind = position)
                rawTurns += base
                val textEdit = if (row.overrideText == null) null
                    else revisions.firstOrNull { it.revision == row.revision }?.createdAt
                correctedTurns += correctedTurn(base, row, textEdit, assignments[row.id], generation, peopleById,
                    speakers[row.id]?.identity)
                replies[row.id]?.let { reply ->
                    val answer = base.copy(id = "assistant:${row.id}", role = "ASSISTANT_REPLY", speaker = null,
                        text = reply.answer, revision = reply.sourceRevision, positionKind = "QUESTION_ANCHOR")
                    rawTurns += answer
                    correctedTurns += answer
                }
            }
            val catalog = SummaryRepository.catalog(context, logical)
            val job = store.summaries().latestReadable(logical, generation)
            val final = job?.takeIf { it.state == "COMPLETE" && SummaryRepository.matchesSources(context,it,catalog) }?.let { ready ->
                ready.finalRequestId?.let(store.summaries()::request)?.takeIf {
                    it.state == "COMPLETE" && it.kind == "FINAL" && it.logicalId == logical && it.generation == generation &&
                        it.configRevision == ready.configRevision && it.model == ready.model && it.providerFingerprint == ready.providerFingerprint
                }
            }
            val minutes = final?.let {
                val body = JSONObject(it.output)
                val input = JSONObject(it.input)
                require(it.output == SummaryPolicy.encode(body) && SummaryPolicy.validate(body, input))
                val ready = checkNotNull(job)
                val visible = PostMeetingSelection.minutesBody(ready, body)
                if (JSONObject(ready.plan).has("publishedOutputs")) visible.remove("title")
                InboxContent.minutes(SummaryPolicy.encode(visible), input)
            }
            val latestJob = store.summaries().latestForInput(logical, generation, catalog.hash)
            val state = when {
                minutes != null -> MinutesState.READY
                catalog.sources.isEmpty() -> MinutesState.NO_SOURCES
                !PostMeetingSettings.authorized(context, generation) -> MinutesState.DISABLED
                latestJob == null && (!PostMeetingSettings.auto(context, PostMeetingSettings.MINUTES) ||
                    PostMeetingSettings.MINUTES !in SummarySourceJournal.selected(SummarySourceJournal.pendingToken(store, logical, generation))) ->
                    MinutesState.DISABLED
                latestJob?.state in
                    setOf("WAITING_BUDGET", "WAITING_CONFIG", "NEEDS_REVIEW", "UNKNOWN", "PAUSED") -> MinutesState.PAUSED
                else -> MinutesState.WAITING
            }
            val corrected = InboxContent.turns(Kind.CORRECTED, correctedTurns)
            var reusedEnglish = false
            val original = if (pinnedOriginal == null) InboxContent.turns(Kind.ORIGINAL, rawTurns)
                else InboxContent.extendOriginal(pinnedOriginal, rawTurns) { reusedEnglish = true }
            // A pinned raw turn can outlive its visible row, while the edited view uses current speaker groups.
            val pinnedReading = checkpoint?.publication?.reading
            val originalReadingLabels = if (reusedEnglish)
                InboxReading.frozenOriginalSpeakers(checkNotNull(pinnedOriginal),pinnedReading)
            else pinnedReading?.originalSpeakers.orEmpty()
            val clocks = ConversationExportRepository.recoveryClocks(store,segments,generation)
            val period = ConversationExportRepository.recordingPeriod(segments,clocks)
            val title = store.business().displayTitleNow(logical)
            val header = TranscriptHeading.lines(HistoryTitlePolicy.display(title, started), period.start, period.end,
                TranscriptHeading.people(store, rows, decisions, people)).joinToString("\n")
            val candidate = InboxContent.Publication(conversation, started, original, corrected, minutes, state,
                null, sourceTime,
                title,
                InboxReading.Local(offsets, originalLabels, unlocated, reviewedSpeakers = true,
                    correctedSpeakers = correctedLabels, originalSpeakers = originalReadingLabels), period, segments.map { segment ->
                    val time = ConversationExportRepository.recordingPeriod(listOf(segment),clocks)
                    InboxContent.RecordingSource(segment.id,time.start,time.end,segment.samples)
                }, transcriptHeader = header)
            val history = historyScope?.takeIf { it.generation == generation }?.let { scope ->
                val events=store.edits().forUpload(logical,generation,scope.afterSequence)
                InboxContent.history(events,scope)
            }
            Preparation.Ready(InboxContent.incremental(candidate.copy(history=history), checkpoint))
        }
    }
}
