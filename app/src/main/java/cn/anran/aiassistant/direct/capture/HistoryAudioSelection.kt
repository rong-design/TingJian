package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.ChapterPlaybackSource
import cn.anran.aiassistant.direct.domain.ConversationChapterRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.SummaryAudioSource
import java.io.File

internal data class HistoryAudioSelection(
    val recording: Recording, val start: Long, val end: Long, val source: Utterance?,
    val chapter: ChapterPlaybackSource? = null,
) {
    fun matchesChapter(logical: String?, current: SummaryAudioSource?): Boolean {
        val selected = chapter ?: return false
        val turn = selected.source.turn
        return selected.matches(logical, current) && recording == selected.source.recording && source == turn &&
            start == turn.startSample && end == turn.endSample
    }

    companion object {
        fun chapter(source: ChapterPlaybackSource) = HistoryAudioSelection(
            source.source.recording, source.source.turn.startSample, source.source.turn.endSample, source.source.turn, source,
        )
    }
}

/** Called before sending PAUSE and again after microphone release, immediately before playback. */
internal fun checkedHistoryAudio(context: Context, logical: String?, generation: Long, selection: HistoryAudioSelection): File =
    OperationGate.shared {
        val store = LocalStore.get(context)
        val record = checkNotNull(store.recordings().find(selection.recording.id))
        require(record == selection.recording && record.endedAt != null && record.logicalId.ifBlank { record.id } == logical)
        if (cn.anran.aiassistant.direct.maintenance.AudioRetention.isCleared(store, generation, record.id))
            throw cn.anran.aiassistant.direct.maintenance.OriginalCleared()
        require(selection.start >= 0 && selection.start < selection.end && selection.end <= record.samples)
        selection.source?.let { source ->
            require(HistoryPlaybackPolicy.sourceStillPlayable(source, store.speech().row(source.id), record.id, selection.start, selection.end))
        }
        selection.chapter?.let { chapter ->
            val fresh = ConversationChapterRepository.playbackSource(context, chapter.snapshot, chapter.chapterId)
            require(selection.matchesChapter(logical, fresh))
        }
        checkedRecordingPlaybackFile(File(context.filesDir, "audio"), record, generation, store.recoveries()::find)
    }
