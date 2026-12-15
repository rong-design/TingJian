package cn.anran.aiassistant.direct.export

import android.content.Context
import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.capture.conversationSampleOffsets
import cn.anran.aiassistant.direct.capture.MeetingWakeQuestionResolver
import cn.anran.aiassistant.direct.capture.MeetingContextPolicy
import cn.anran.aiassistant.direct.capture.MeetingContextExcerpt
import cn.anran.aiassistant.direct.capture.hasCurrentContinuation
import cn.anran.aiassistant.direct.cloud.WakeSearchProtocol
import cn.anran.aiassistant.direct.data.AssistantSourceEvidence
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.TaskCandidate
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.withCurrentAssistantContext
import cn.anran.aiassistant.direct.domain.ChapterReadState
import cn.anran.aiassistant.direct.domain.ConversationChapterRepository
import cn.anran.aiassistant.direct.domain.ConversationMindMap
import cn.anran.aiassistant.direct.domain.ConversationMindMapRepository
import cn.anran.aiassistant.direct.domain.ConversationMindMapSnapshot
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.domain.TaskEvidencePolicy
import cn.anran.aiassistant.direct.domain.TaskAmendments
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.MinutesTemplate
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.PostMeetingSelection
import cn.anran.aiassistant.direct.summary.SummarySource
import cn.anran.aiassistant.direct.summary.completedSummaryResult
import cn.anran.aiassistant.direct.summary.completedSummaryMapSources
import cn.anran.aiassistant.direct.summary.summaryAudioSource
import cn.anran.aiassistant.direct.identity.ReadingSpeakerKey
import cn.anran.aiassistant.direct.identity.readingSpeakers
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable

internal enum class ConversationExportFormat(val extension: String, val mimeType: String) {
    WORD("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    TXT("txt", "text/plain"),
    CSV("csv", "text/csv"),
    PNG("png", "image/png"),
    OPML("opml", "text/x-opml"),
}

internal sealed interface ConversationExportSelection {
    data class Transcript(val speaker: ReadingSpeakerKey?) : ConversationExportSelection
    data class Minutes(
        val displayedVersion: ExportMinutesVersion?, val template: MinutesTemplate = MinutesTemplate.RECORD,
        val external: Boolean = false, val omitted: Set<String> = emptySet(),
    ) : ConversationExportSelection
    data object Tasks : ConversationExportSelection
    data class Chapters(val displayedRequest: String?) : ConversationExportSelection
    data class Map(val draft: MindMapExportDraft? = null) : ConversationExportSelection
}

internal data class ExportMinutesVersion(val jobId: String, val requestId: String) {
    fun matches(job: LogicalSummaryJob, stamp: ConversationExportStamp) =
        job.id == jobId && job.finalRequestId == requestId && job.logicalId == stamp.logicalId && job.generation == stamp.generation
}

internal class MindMapExportDraft private constructor(private val base: ConversationMindMapSnapshot, val document: ConversationMindMap) {
    fun rename(nodeId: String, title: String) = MindMapExportDraft(base, document.rename(nodeId, title))
    fun addChild(parentId: String, title: String) = MindMapExportDraft(base, document.addChild(parentId, title))
    fun removeBranch(nodeId: String) = MindMapExportDraft(base, document.removeBranch(nodeId))

    fun documentFor(stamp: ConversationExportStamp, current: ConversationMindMapSnapshot): ConversationMindMap {
        check(base.logicalId == stamp.logicalId && current.logicalId == stamp.logicalId && stamp.matches(base.generation, base.epoch) &&
            stamp.matches(current.generation, current.epoch) && base.revision == current.revision &&
            base.document.encode() == current.document.encode()) { "导图版本已变化，请重新打开" }
        return document
    }

    companion object {
        fun open(base: ConversationMindMapSnapshot) = MindMapExportDraft(base, base.document)
    }
}

internal data class ConversationExportStamp(val logicalId: String, val generation: Long, val epoch: Long) {
    fun matches(currentGeneration: Long, currentEpoch: Long) = generation == currentGeneration && epoch == currentEpoch
}

internal sealed interface ConversationExportContent {
    data class Text(val paragraphs: List<ExportParagraph>, val briefItems: List<BriefItem> = emptyList()) : ConversationExportContent
    data class Tasks(val rows: List<ExportTaskRow>) : ConversationExportContent
    data class Map(val document: ConversationMindMap) : ConversationExportContent
}

internal data class PreparedConversationExport(val stamp: ConversationExportStamp, val title: String, val content: ConversationExportContent)
internal data class ConversationTaskRecords(val confirmed: List<UserTask>, val pending: List<TaskCandidate>)

/** Reads a local snapshot; generation stays separate from publishing to a document provider. */
internal object ConversationExportRepository {
    fun stamp(context: Context, logicalId: String) = ConversationExportStamp(logicalId, generation(context), OperationGate.epoch.get())

    fun prepare(context: Context, stamp: ConversationExportStamp, selection: ConversationExportSelection): PreparedConversationExport =
        OperationGate.shared {
            checkCurrent(context, stamp)
            val store = LocalStore.get(context)
            store.runInTransaction(Callable {
                val logical = stamp.logicalId
                val segments = store.business().conversationSegmentsNow(logical)
                check(segments.isNotEmpty()) { "会话已不存在" }
                val ordinals = segments.mapIndexed { index, row -> row.id to index + 1 }.toMap()
                val offsets = conversationSampleOffsets(segments.map { it.id to it.samples })
                val title = HistoryTitlePolicy.display(store.business().displayTitleNow(logical), segments.minOf { it.startedAt })
                val content = when (selection) {
                    is ConversationExportSelection.Transcript -> transcript(context, store, stamp, title, segments, ordinals, offsets, selection.speaker)
                    is ConversationExportSelection.Minutes -> minutes(store, stamp, title, segments, ordinals, offsets, selection)
                    ConversationExportSelection.Tasks -> tasks(context, store, stamp)
                    is ConversationExportSelection.Chapters -> chapters(context, store, stamp, title, segments, ordinals, offsets, selection.displayedRequest)
                    is ConversationExportSelection.Map -> map(context, stamp, selection.draft)
                }
                PreparedConversationExport(stamp, title, content)
            })
        }

    /** A later user-selected save must recheck the stamp. This step cannot write to that destination. */
    fun generate(context: Context, export: PreparedConversationExport, format: ConversationExportFormat): File = OperationGate.shared {
        checkCurrent(context, export.stamp)
        check(LocalStore.get(context).business().hasGroup(export.stamp.logicalId) > 0) { "会话已不存在" }
        val directory = exportCache(context)
        Files.createDirectories(directory.toPath())
        check(directory.canonicalFile == directory) { "无法准备本机导出文件" }
        val file = File.createTempFile("conversation-", ".${format.extension}", directory)
        try {
            writeContent(export.content, format, file)
            file
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    private fun writeContent(content: ConversationExportContent, format: ConversationExportFormat, file: File) {
        when (content) {
            is ConversationExportContent.Text -> when (format) {
                ConversationExportFormat.WORD -> ConversationExportFiles.writeWord(file, content.paragraphs.asSequence())
                ConversationExportFormat.TXT -> ConversationExportFiles.writeText(file, content.paragraphs.asSequence())
                else -> error("所选格式与视图不匹配")
            }
            is ConversationExportContent.Tasks -> {
                check(format == ConversationExportFormat.CSV) { "待办导出使用 CSV" }
                ConversationExportFiles.writeTasks(file, content.rows.asSequence())
            }
            is ConversationExportContent.Map -> when (format) {
                ConversationExportFormat.PNG -> ConversationMapPng.write(file, content.document)
                ConversationExportFormat.OPML -> ConversationExportFiles.writeOutline(file, content.document)
                else -> error("导图导出使用 PNG 或 OPML")
            }
        }
    }

    private fun transcript(
        context: Context, store: LocalStore, stamp: ConversationExportStamp, title: String, segments: List<Recording>,
        ordinals: Map<String, Int>, offsets: Map<String, Long>, selected: ReadingSpeakerKey?,
    ): ConversationExportContent.Text {
        val recordingById = segments.associateBy { it.id }
        val rows = store.business().transcriptNow(stamp.logicalId)
        val assignments = store.business().historyAssignmentsNow(stamp.logicalId, stamp.generation).associateBy { it.utteranceId }
        val conflicts = store.speech().speakerConflictsNow(stamp.logicalId).toSet()
        val people = store.voices().allPeople()
        val assistant = if (selected == null)
            currentAssistantReplies(store.meetingAssistant().replies(stamp.logicalId), rows, conflicts) else emptyMap()
        val resolved = VoiceIdentity.historySpeakers(context, store, rows, assignments, conflicts,
            stamp.generation, localShortGroups = true)
        val decisions = cn.anran.aiassistant.direct.identity.WholeConversationSpeakers.apply(
            context, store, stamp.logicalId, stamp.generation, rows, assignments, conflicts, resolved)
        val speakers = readingSpeakers(decisions, people)
        val visible = rows.filter { row ->
            row.recordingId in recordingById && row.final && !row.hidden && row.displayText.isNotBlank() &&
                (selected == null || speakers.getValue(row.id).key == selected)
        }
        check(visible.isNotEmpty()) { "当前范围没有可导出的转写" }
        val period = recordingPeriod(segments, recoveryClocks(store, segments, stamp.generation))
        val participants = TranscriptHeading.people(store, visible, decisions, people)
        val paragraphs = buildList {
            addAll(transcriptHeader(title, period, participants))
            for (row in visible) {
                val record = recordingById.getValue(row.recordingId)
                val speaker = speakers.getValue(row.id)
                val position = turnPosition(row, record, ordinals.getValue(record.id), offsets.getValue(record.id))
                add(heading(if (speaker.label.isEmpty()) position else "${speaker.label}　$position"))
                add(ExportParagraph(row.displayText))
                assistant[row.id]?.let { reply ->
                    add(heading(assistantReplyLabel(reply)))
                    add(ExportParagraph(reply.answer))
                    addAll(assistantSearchReferences(reply))
                }
            }
        }
        return ConversationExportContent.Text(paragraphs)
    }

    // HistoryGroup uses MIN(startedAt) and MAX(endedAt), with an open end if any segment is open.
    private fun endpoints(segments: List<Recording>): Pair<Recording, Recording> {
        val last = segments.lastOrNull { it.endedAt == null } ?: segments.asReversed().maxBy { checkNotNull(it.endedAt) }
        return segments.minBy { it.startedAt } to last
    }

    internal fun recoveryClocks(store: LocalStore, segments: List<Recording>, generation: Long): Map<String,RecordingClock> {
        val endpoints = endpoints(segments).toList().distinctBy { it.id }
        return endpoints.filter { it.endReason == "RECOVERED_REVIEW" }.associate { segment ->
            val importKey = cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy.importKey(segment.id)
            val imported = store.maintenance().value(importKey) != null
            val evidence = store.openHelper.readableDatabase.query(
                "SELECT mode, timeBasis, recordingId FROM audio_recoveries WHERE targetRecordingId=? AND generation=? AND state='COMMITTED'",
                arrayOf(segment.id, generation)
            ).use { cursor -> buildList {
                while (cursor.moveToNext()) add(RecoveryClockEvidence(cursor.getString(0), cursor.getString(1), cursor.getString(2) == segment.id))
            } }
            segment.id to recoveredClock(imported, evidence)
        }
    }

    internal data class RecoveryClockEvidence(val mode: String, val basis: String, val sameRecording: Boolean)
    internal enum class RecordingClock { UNKNOWN, START_ONLY, BOTH }

    internal fun recoveredClock(imported: Boolean, evidence: List<RecoveryClockEvidence>): RecordingClock {
        if (imported || evidence.isEmpty() || evidence.any { !it.sameRecording || it.mode !in setOf("AUTO_KNOWN", "USER_REPAIR") })
            return RecordingClock.UNKNOWN
        if (evidence.all { it.basis == "KNOWN_RECORD_WALL" }) return RecordingClock.BOTH
        // Known-row repair preserves the original start even when it must estimate the missing end.
        return if (evidence.all { it.basis in setOf("KNOWN_RECORD_WALL", "FILE_MTIME_ESTIMATE") })
            RecordingClock.START_ONLY else RecordingClock.UNKNOWN
    }

    internal fun transcriptHeader(title: String, period: RecordingPeriod, people: List<String>,
                                  zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<ExportParagraph> =
        TranscriptHeading.lines(title, period.start, period.end, people, zone).mapIndexed { index, text ->
            val style = when (index) {
                0 -> ExportParagraphStyle.TITLE
                3 -> ExportParagraphStyle.HEADING
                else -> ExportParagraphStyle.BODY
            }
            ExportParagraph(text, style, compact = true)
        }

    internal data class RecordingPeriod(val start: Long?,val end: Long?)

    internal fun recordingPeriod(segments: List<Recording>,verifiedRecovery: Map<String,RecordingClock>):RecordingPeriod {
        fun clock(row: Recording) = when (row.endReason) {
            "ORPHAN_RECOVERED_TIME_ESTIMATE" -> RecordingClock.UNKNOWN
            "RECOVERED_REVIEW" -> verifiedRecovery[row.id] ?: RecordingClock.UNKNOWN
            else -> RecordingClock.BOTH
        }
        val (first, last) = endpoints(segments)
        val start = first.takeIf { clock(it) != RecordingClock.UNKNOWN }?.startedAt
        val end = last.takeIf { clock(it) == RecordingClock.BOTH }?.endedAt
        return RecordingPeriod(start?.takeIf { it > 0 },end?.takeIf { it > 0 })
    }

    internal fun currentAssistantReplies(replies: List<MeetingAssistantTurn>, rows: List<Utterance>,
                                        conflicts: Set<String>): Map<String, MeetingAssistantTurn> {
        if (replies.isEmpty()) return emptyMap()
        val sources = rows.groupBy { it.recordingId }
        val sourcesById = rows.associateBy { it.id }
        val repliesById = replies.associateBy { it.sourceId }
        val valid = replies.filter { reply ->
            val recording = sources[reply.recordingId].orEmpty()
            reply.sourceId !in conflicts && MeetingWakeQuestionResolver.hasCurrentSource(reply, recording) &&
                MeetingContextPolicy.current(reply, sourcesById::get, conflicts::contains) &&
                reply.hasCurrentContinuation(repliesById::get, sourcesById::get) { start, end ->
                    recording.filter { it.startSample <= end && it.endSample >= start }
                }
        }
        return valid.withCurrentAssistantContext().associateBy { it.sourceId }
    }

    private fun assistantReplyLabel(reply: MeetingAssistantTurn): String = when (reply.delivery) {
        "SENT" -> "小听 · 语音答复"
        "INTERRUPTED" -> "小听 · 答复（播报中断）"
        "TEXT_ONLY" -> "小听 · 文字答复"
        else -> "小听 · 答复（播报状态未确认）"
    }

    private fun assistantSearchReferences(reply: MeetingAssistantTurn): List<ExportParagraph> {
        val timestamp = reply.searchedAt ?: return emptyList()
        val date = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(timestamp))
        return listOf(ExportParagraph("检索日期 $date（UTC）")) +
            WakeSearchProtocol.readReferences(reply.publicSources).map { ExportParagraph(it.title + "　" + it.url) }
    }

    private fun minutes(
        store: LocalStore, stamp: ConversationExportStamp, title: String, segments: List<Recording>, ordinals: Map<String, Int>,
        offsets: Map<String, Long>, selection: ConversationExportSelection.Minutes,
    ): ConversationExportContent.Text {
        val logical = stamp.logicalId
        val displayedVersion = selection.displayedVersion
        val job = if (displayedVersion == null) {
            store.summaries().latestReadable(logical, stamp.generation, includeHistory = true) ?: error("没有可导出的纪要")
        } else {
            store.summaries().job(displayedVersion.jobId)?.takeIf { displayedVersion.matches(it, stamp) }
                ?: error("纪要版本已变化，请重新打开")
        }
        val raw = completedSummaryResult(store, job, logical, stamp.generation, allowHistoricalEvidence = true)
            ?: error("纪要不可读，请重新打开核对")
        val result = PostMeetingSelection.minutesBody(job, raw)
        if (selection.external) {
            val items = buildList {
                if (job.state == "COMPLETE") {
                    val decisions = MinutesTemplate.RECORD.present(result).first { it.field == "decisions" }
                    for (item in decisions.items) {
                        if (item.citations.isNotEmpty() && item.citations.all { store.summaryAudioSource(logical, it) != null }) {
                            add(BriefItem("${job.finalRequestId}/${item.id}", "已确认决定", item.text))
                        }
                    }
                }
                val amendments = TaskAmendments(store)
                for (task in store.business().conversationTasksNow(logical, stamp.generation)) {
                    val row = task.sourceId?.let(store.speech()::row)
                    confirmedBriefTask(amendments.display(task), row)?.let(::add)
                }
            }
            return externalBrief(items, selection.omitted)
        }
        val paragraphs = buildList {
            add(title(selection.template.title, title))
            if (job.state != "COMPLETE") add(ExportParagraph("历史纪要 · 来源需核对"))
            if (SummaryPolicy.isPartial(result)) add(ExportParagraph("部分完成 · 仅包含通过原话核对的条目"))
            for (section in selection.template.present(result)) {
                if (section.items.isEmpty()) continue
                add(heading(section.label))
                for (item in section.items) {
                    add(ExportParagraph(item.text))
                    val found = item.citations.mapNotNull { cite ->
                        val source = store.summaryAudioSource(logical, cite) ?: return@mapNotNull null
                        val ordinal = ordinals[source.recording.id] ?: return@mapNotNull null
                        turnPosition(source.turn, source.recording, ordinal, offsets.getValue(source.recording.id))
                    }
                    val note = found.distinct() + if (found.size < item.citations.size) listOf("部分或全部来源待核对") else emptyList()
                    add(ExportParagraph("来源 ${note.joinToString("；")}"))
                }
            }
            addAll(assistantAppendix(store, job, segments, ordinals, offsets))
        }
        check(paragraphs.any { it.style == ExportParagraphStyle.HEADING }) { "当前纪要格式没有可导出的内容" }
        return ConversationExportContent.Text(paragraphs)
    }

    private fun assistantAppendix(
        store: LocalStore, job: LogicalSummaryJob, segments: List<Recording>,
        ordinals: Map<String, Int>, offsets: Map<String, Long>,
    ): List<ExportParagraph> {
        val logical = job.logicalId
        val stored = store.meetingAssistant().replies(logical)
        if (stored.isEmpty()) return emptyList()
        val rows = store.business().transcriptNow(logical)
        val available = currentAssistantReplies(stored, rows, store.speech().speakerConflictsNow(logical).toSet())
        if (available.isEmpty()) return emptyList()
        val replies = assistantRepliesForVersion(available, rows, completedSummaryMapSources(job, store.summaries()::request))
        if (replies.isEmpty()) return emptyList()
        val recordingById = segments.associateBy { it.id }
        return buildList {
            add(heading("助手问答"))
            for (row in rows) {
                val reply = replies[row.id] ?: continue
                val recording = recordingById[row.recordingId] ?: continue
                val position = turnPosition(row, recording, ordinals.getValue(recording.id), offsets.getValue(recording.id))
                add(ExportParagraph("$position 提问：${reply.question}"))
                add(ExportParagraph("${assistantReplyLabel(reply)}：${reply.answer}"))
                addAll(assistantSearchReferences(reply))
            }
        }
    }

    private fun tasks(context: Context, store: LocalStore, stamp: ConversationExportStamp): ConversationExportContent.Tasks {
        val (confirmed, pending) = taskRecords(context, store, stamp)
        val confirmedRows = confirmed.map { confirmedTaskRow(it, it.sourceId?.let(store.speech()::row)) }
        val pendingRows = pending.mapNotNull { candidateTaskRow(it, store.speech().row(it.sourceId)) { true } }
        check(confirmedRows.isNotEmpty() || pendingRows.isNotEmpty()) { "本次会话没有可导出的待办" }
        return ConversationExportContent.Tasks(confirmedRows + pendingRows)
    }

    fun taskRecords(context: Context, stamp: ConversationExportStamp): ConversationTaskRecords = OperationGate.shared {
        checkCurrent(context, stamp)
        val store = LocalStore.get(context)
        store.runInTransaction(Callable { taskRecords(context, store, stamp) })
    }

    private fun taskRecords(context: Context, store: LocalStore, stamp: ConversationExportStamp): ConversationTaskRecords {
        val business = store.business()
        val current = mutableMapOf<String, Boolean>()
        val amendments = TaskAmendments(store)
        val confirmed = business.conversationTasksNow(stamp.logicalId, stamp.generation).map(amendments::display)
        val pending = business.conversationPendingTasksNow(stamp.logicalId, stamp.generation).mapNotNull { candidate ->
            val turn = store.speech().row(candidate.sourceId)
            val exportable = candidateTaskRow(candidate, turn) {
                val belongs = if (candidate.runId.startsWith("logical:")) {
                    store.summaries().job(candidate.runId.removePrefix("logical:"))?.let {
                        it.logicalId == stamp.logicalId && it.generation == stamp.generation
                    } == true
                } else store.analysis().find(candidate.runId)?.let {
                    it.recordingId == candidate.recordingId && it.generation == stamp.generation
                } == true
                belongs && current.getOrPut(candidate.runId) { TaskRepository.contextEvidenceCurrent(context, candidate.runId) }
            }
            if (exportable == null) null else amendments.visible(candidate, turn)
        }
        return ConversationTaskRecords(confirmed, pending)
    }

    private fun chapters(
        context: Context, store: LocalStore, stamp: ConversationExportStamp, title: String, segments: List<Recording>, ordinals: Map<String, Int>,
        offsets: Map<String, Long>, displayedRequest: String?,
    ): ConversationExportContent.Text {
        val snapshot = ConversationChapterRepository.load(context, stamp.logicalId)
        check(displayedRequest == null || snapshot.requestId == displayedRequest) { "章节版本已变化，请重新打开" }
        check(snapshot.chapters.isNotEmpty()) { "没有可导出的章节" }
        val job = snapshot.jobId?.let(store.summaries()::job)
            ?.takeIf { it.logicalId == stamp.logicalId && it.generation == stamp.generation && it.finalRequestId == snapshot.requestId }
        return ConversationExportContent.Text(buildList {
            add(title("章节", title))
            if (snapshot.state == ChapterReadState.HISTORICAL) add(ExportParagraph("根据历史纪要整理 · 来源需核对"))
            for (chapter in snapshot.chapters) {
                add(heading(chapter.title))
                chapter.points.forEach { add(ExportParagraph(it)) }
                val anchor = chapter.anchor?.position
                val ordinal = anchor?.let { ordinals[it.recordingId] }
                val position = if (anchor != null && ordinal != null)
                    "第 $ordinal 段 ${recordingTime((offsets.getValue(anchor.recordingId) + anchor.startSample) / 16000)}" else "原话位置待核对"
                add(ExportParagraph(if (chapter.playbackAvailable) position else "$position · 原音不可回听"))
            }
            if (job != null) addAll(assistantAppendix(store, job, segments, ordinals, offsets))
        })
    }

    private fun map(context: Context, stamp: ConversationExportStamp, draft: MindMapExportDraft?): ConversationExportContent.Map {
        val current = ConversationMindMapRepository.load(context, stamp.logicalId)
        check(current.revision > 0) { "请先生成导图" }
        return ConversationExportContent.Map(draft?.documentFor(stamp, current) ?: current.document)
    }

    private fun title(view: String, name: String) = ExportParagraph("$name · $view", ExportParagraphStyle.TITLE)
    private fun heading(text: String) = ExportParagraph(text, ExportParagraphStyle.HEADING)
    private fun generation(context: Context) = context.getSharedPreferences("settings", 0).getLong("generation", 0)
    internal fun checkCurrent(context: Context, stamp: ConversationExportStamp) {
        check(stamp.matches(generation(context), OperationGate.epoch.get())) { "数据空间已变化，请重新导出" }
    }

    internal fun exportCache(context: Context) = File(context.cacheDir.canonicalFile, "conversation-exports")
}

/** A full current turn and all of its context must be covered by the selected version. */
internal fun assistantRepliesForVersion(
    available: Map<String, MeetingAssistantTurn>, rows: List<Utterance>, mapped: Set<SummarySource>,
): Map<String, MeetingAssistantTurn> {
    val originals = rows.associateBy { it.id }
    val coverage = mutableMapOf<AssistantSourceEvidence, Boolean>()
    fun covered(source: AssistantSourceEvidence): Boolean = coverage.getOrPut(source) {
        val row = originals[source.utterance] ?: return@getOrPut false
        if (row.recordingId != source.recording || row.revision != source.revision ||
            !row.final || row.hidden || row.displayText.isBlank()) return@getOrPut false
        SummaryPolicy.split(row.recordingId, row.id, row.revision, row.displayText).all(mapped::contains)
    }
    return available.filterValues { turn ->
        covered(turn.sourceEvidence) && MeetingContextExcerpt.decode(turn.meetingContext).all { covered(it.evidence) } &&
            AssistantSourceEvidence.decode(turn.contextSources).all { dependency ->
                covered(dependency) && (available[dependency.utterance]?.let { earlier ->
                    MeetingContextExcerpt.decode(earlier.meetingContext).all { covered(it.evidence) }
                } == true)
            }
    }
}

internal fun turnPosition(row: Utterance, record: Recording, ordinal: Int, offsetSamples: Long = 0): String =
    if (row.recordingId == record.id && TranscriptReducer.hasAudioAnchor(row) && row.endSample <= record.samples)
        "第 $ordinal 段 ${recordingTime((offsetSamples + row.startSample) / 16000)}"
    else "第 $ordinal 段 · 时间未定位"

internal fun matchesTaskSource(row: Utterance?, record: String?, source: String?, revision: Int?, quote: String): Boolean =
    row != null && !row.hidden && row.final && record == row.recordingId && source == row.id && revision == row.revision &&
        quote.isNotBlank() && row.displayText.contains(quote)

internal fun confirmedTaskRow(task: UserTask, turn: Utterance?): ExportTaskRow {
    val status = when (task.status) { "TODO" -> "已确认 · 待办"; "DOING" -> "已确认 · 进行中"; "DONE" -> "已确认 · 完成"; else -> "已确认" }
    val evidence = when {
        task.sourceId == null -> "人工录入"
        task.evidenceState == "VALID" && matchesTaskSource(turn, task.recordingId, task.sourceId, task.sourceRevision, task.quote) -> "已核对"
        else -> "原话待核对"
    }
    return ExportTaskRow(task.title, status, task.owner, task.dueDate, task.dueText, task.notes, evidence)
}

internal fun candidateTaskRow(candidate: TaskCandidate, turn: Utterance?, currentContext: () -> Boolean): ExportTaskRow? =
    if (candidate.status == "PENDING" && TaskEvidencePolicy.matches(candidate, turn) && currentContext()) {
        ExportTaskRow(candidate.text, "待审核候选", candidate.ownerText, null, candidate.dueText, "", "候选依据已核对")
    } else null
