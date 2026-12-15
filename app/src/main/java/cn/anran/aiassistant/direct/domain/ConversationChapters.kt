package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.capture.hasRecordingPlaybackFile
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.SummaryAudioSource
import cn.anran.aiassistant.direct.summary.DisplayedSummaryReference
import cn.anran.aiassistant.direct.summary.checkedSummaryReference
import cn.anran.aiassistant.direct.summary.SummaryCitation
import cn.anran.aiassistant.direct.summary.SummaryClaimPolicy
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.completedSummaryResult
import cn.anran.aiassistant.direct.summary.summaryAudioSource
import cn.anran.aiassistant.direct.summary.summaryItemCitations
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Callable

internal data class ChapterPosition(
    val recordingStartedAt: Long,
    val recordingId: String,
    val startSample: Long,
    val endSample: Long,
)
internal data class ChapterAnchor(val citation: SummaryCitation, val position: ChapterPosition)
internal data class ConversationChapter(
    val id: String,
    val title: String,
    val points: List<String>,
    val anchor: ChapterAnchor?,
    val playbackAvailable: Boolean = false,
)

internal enum class ChapterReadState { NOT_GENERATED, SUMMARY_UNAVAILABLE, READY, HISTORICAL }

internal data class ConversationChapterSnapshot(
    val logicalId: String,
    val generation: Long,
    val epoch: Long,
    val jobId: String?,
    val requestId: String?,
    val state: ChapterReadState,
    val chapters: List<ConversationChapter>,
    val newerSummary: Boolean = false,
)

internal data class ChapterPlaybackSource(
    val snapshot: ConversationChapterSnapshot, val chapterId: String, val source: SummaryAudioSource,
) {
    fun matches(logical: String?, current: SummaryAudioSource?) = logical == snapshot.logicalId && source == current
}

internal object ConversationChapters {
    private data class Point(val id: String, val body: String, val anchor: ChapterAnchor?)
    private data class TurnKey(val recordingId: String, val turnId: String, val revision: Int)

    fun isNewerSummary(candidate: LogicalSummaryJob, selected: LogicalSummaryJob): Boolean =
        candidate.createdAt > selected.createdAt || (candidate.createdAt == selected.createdAt && candidate.id > selected.id)

    /** Project a checked final summary as a topic index. A timestamp refers to one source utterance. */
    fun project(output: JSONObject, ordinals: Map<String, Int> = emptyMap(),
                resolve: (SummaryCitation) -> ChapterPosition?): List<ConversationChapter> {
        val byPosition = compareBy<ChapterPosition>(
            { ordinals[it.recordingId] ?: Int.MAX_VALUE }, { it.recordingStartedAt }, { it.recordingId }, { it.startSample },
        )
        val byAnchor = compareBy<ChapterAnchor, ChapterPosition>(byPosition) { it.position }
        val points = SummaryPolicy.fields.flatMap { field ->
            val items = output.getJSONArray(field)
            SummaryClaimPolicy.itemIndices(field, items).map { index ->
                val id = "$field:$index"
                val anchor = summaryItemCitations(output, id).mapNotNull { cite ->
                    resolve(cite)?.let { ChapterAnchor(cite, it) }
                }.minWithOrNull(byAnchor)
                Point(id, items.getJSONObject(index).getString("text"), anchor)
            }
        }
        val grouped = points.filter { it.anchor != null }.groupBy { point ->
            val cite = requireNotNull(point.anchor).citation
            TurnKey(cite.recording, cite.source.substringBefore("#part:"), cite.revision)
        }
        val ordered = grouped.values.map { group ->
            val primary = group.first()
            ConversationChapter(primary.id, title(primary.body), group.map { it.body }.distinct(), primary.anchor)
        }.sortedWith { left, right ->
            val position = byPosition.compare(requireNotNull(left.anchor).position, requireNotNull(right.anchor).position)
            if (position == 0) left.id.compareTo(right.id) else position
        }
        return ordered + points.filter { it.anchor == null }.map { point ->
            ConversationChapter(point.id, title(point.body), listOf(point.body), null)
        }
    }

    private fun title(text: String): String {
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val sentence = line.takeWhile { it !in "。！？!?" }.ifBlank { line }
        val max = 44
        return if (sentence.codePointCount(0, sentence.length) <= max) sentence
            else sentence.substring(0, sentence.offsetByCodePoints(0, max)).trimEnd() + "…"
    }
}

internal object ConversationChapterRepository {
    fun marker(generation: Long, logical: String) = "chapter-selection:$generation:$logical"

    fun hasGenerated(store: LocalStore, logical: String, generation: Long): Boolean {
        val id = store.maintenance().value(marker(generation, logical)) ?: return false
        val job = store.summaries().job(id) ?: return false
        val output = completedSummaryResult(store, job, logical, generation, allowHistoricalEvidence = true) ?: return false
        return SummaryPolicy.fields.any { field -> SummaryClaimPolicy.itemIndices(field, output.getJSONArray(field)).isNotEmpty() }
    }

    fun load(context: Context, logical: String): ConversationChapterSnapshot = OperationGate.shared {
        val generation = generation(context)
        val epoch = OperationGate.epoch.get()
        val store = LocalStore.get(context)
        store.runInTransaction(Callable {
            check(store.business().hasGroup(logical) > 0) { "会话已不存在" }
            val empty = ConversationChapterSnapshot(logical, generation, epoch, null, null, ChapterReadState.NOT_GENERATED, emptyList())
            val selected = store.maintenance().value(marker(generation, logical)) ?: return@Callable empty
            val job = store.summaries().job(selected)
            val latest = store.summaries().latestAnalysis(logical, generation)
            if (job == null) return@Callable empty.copy(state = ChapterReadState.SUMMARY_UNAVAILABLE)
            val view = project(context, store, empty, job, newer = latest != null && ConversationChapters.isNewerSummary(latest, job))
            view ?: empty.copy(state = ChapterReadState.SUMMARY_UNAVAILABLE)
        })
    }

    fun generate(context: Context, logical: String, expectedGeneration: Long, job: LogicalSummaryJob): ConversationChapterSnapshot? = OperationGate.shared {
        val generation = generation(context)
        check(generation == expectedGeneration) { "数据空间已变化" }
        val epoch = OperationGate.epoch.get()
        val store = LocalStore.get(context)
        store.runInTransaction(Callable {
            check(store.business().hasGroup(logical) > 0) { "会话已不存在" }
            check(store.summaries().job(job.id) == job && job.logicalId == logical && job.generation == generation)
            val marker = marker(generation, logical)
            val selected = store.maintenance().value(marker)?.let(store.summaries()::job)
            if (selected != null && selected.id != job.id && !ConversationChapters.isNewerSummary(job, selected) &&
                hasGenerated(store, logical, generation)) return@Callable null
            val empty = ConversationChapterSnapshot(logical, generation, epoch, null, null, ChapterReadState.NOT_GENERATED, emptyList())
            val view = project(context, store, empty, job, newer = false)?.takeIf { it.chapters.isNotEmpty() }
                ?: return@Callable null
            store.maintenance().put(LocalMeta(marker, job.id))
            view
        })
    }

    private fun project(context: Context, store: LocalStore, empty: ConversationChapterSnapshot,
                        job: LogicalSummaryJob, newer: Boolean): ConversationChapterSnapshot? {
        val logical = empty.logicalId
        val generation = empty.generation
        val result = completedSummaryResult(store, job, logical, generation, allowHistoricalEvidence = true) ?: return null
        val recordings = mutableMapOf<String, Recording>()
        val ordinals = store.business().conversationSegmentsNow(logical).mapIndexed { index, segment -> segment.id to index }.toMap()
        val indexed = ConversationChapters.project(result, ordinals) { cite ->
            val source = store.summaryAudioSource(logical, cite) ?: return@project null
            recordings[source.recording.id] = source.recording
            source.chapterPosition()
        }
        val audio = mutableMapOf<String, ChapterAudio>()
        val chapters = indexed.map { chapter ->
            val position = chapter.anchor?.position ?: return@map chapter
            val record = recordings.getValue(position.recordingId)
            val availability = audio.getOrPut(record.id) { checkAudio(context, store, record, generation) }
            chapter.copy(playbackAvailable = availability.allows(position))
        }
        val state = if (job.state == "COMPLETE" && !newer) ChapterReadState.READY else ChapterReadState.HISTORICAL
        return empty.copy(jobId = job.id, requestId = job.finalRequestId, state = state, chapters = chapters, newerSummary = newer)
    }

    /** Recheck the exact displayed anchor without substituting a different utterance after a revision. */
    fun source(context: Context, snapshot: ConversationChapterSnapshot, chapterId: String): SummaryAudioSource? =
        checkedSource(context, snapshot, chapterId, playback = false)

    fun playbackSource(context: Context, snapshot: ConversationChapterSnapshot, chapterId: String): SummaryAudioSource? =
        checkedSource(context, snapshot, chapterId, playback = true)

    fun selectPlayback(context: Context, snapshot: ConversationChapterSnapshot, chapterId: String): ChapterPlaybackSource? =
        playbackSource(context, snapshot, chapterId)?.let { ChapterPlaybackSource(snapshot, chapterId, it) }

    private fun checkedSource(context: Context, snapshot: ConversationChapterSnapshot, chapterId: String, playback: Boolean): SummaryAudioSource? =
        OperationGate.shared {
            if (generation(context) != snapshot.generation || OperationGate.epoch.get() != snapshot.epoch) return@shared null
            val chapter = snapshot.chapters.firstOrNull { it.id == chapterId } ?: return@shared null
            val expected = chapter.anchor ?: return@shared null
            val reference = DisplayedSummaryReference(
                snapshot.logicalId, snapshot.generation, snapshot.epoch, snapshot.jobId ?: return@shared null,
                snapshot.requestId ?: return@shared null, chapterId, expected.citation,
            )
            val store = LocalStore.get(context)
            store.runInTransaction(Callable {
                if (store.maintenance().value(marker(snapshot.generation, snapshot.logicalId)) != snapshot.jobId)
                    return@Callable null
                store.checkedSummaryReference(reference)?.takeIf {
                    it.chapterPosition() == expected.position &&
                        (!playback || checkAudio(context, store, it.recording, snapshot.generation).allows(expected.position))
                }
            })
        }

    private fun checkAudio(context: Context, store: LocalStore, recording: Recording, generation: Long): ChapterAudio {
        val intact = hasRecordingPlaybackFile(File(context.filesDir, "audio"), recording, generation, store.recoveries()::find)
        return ChapterAudio(intact, if (intact) store.gaps().anchored(recording.id) else emptyList())
    }

    private fun SummaryAudioSource.chapterPosition() = ChapterPosition(recording.startedAt, recording.id, turn.startSample, turn.endSample)
    private fun generation(context: Context) = context.getSharedPreferences("settings", 0).getLong("generation", 0)
}

internal data class ChapterAudio(val intact: Boolean, val gaps: List<CaptureGap>) {
    fun allows(position: ChapterPosition): Boolean = intact && gaps.size <= 1000 && gaps.none { gap ->
        val before = gap.beforeSample.takeIf { gap.beforeRecordingId == position.recordingId }
        val after = gap.afterSample.takeIf { gap.afterRecordingId == position.recordingId }
        if (before != null && after != null) {
            minOf(before, after) < position.endSample && maxOf(before, after) > position.startSample
        } else {
            val boundary = before ?: after
            boundary != null && boundary > position.startSample && boundary < position.endSample
        }
    }
}
