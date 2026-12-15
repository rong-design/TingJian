package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.AssistantPlaybackWindow
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.concurrent.ConcurrentHashMap

/** Playback timing is grounds to withhold automatic voice evidence. It does not classify the words as synthetic. */
internal class AssistantPlaybackProtection(windows: List<AssistantPlaybackWindow>) {
    private val windowsByRecording = windows.groupBy { it.recordingId }
    val byRecording = windowsByRecording.mapValues { (_, rows) ->
        Coverage.merge(rows.map { SampleRange(it.start, it.end) })
    }

    fun overlaps(recording: String, start: Long, end: Long): Boolean {
        if (end <= start) return false
        return byRecording[recording]?.any { it.start < end && start < it.end } == true
    }

    fun overlaps(row: Utterance) = overlaps(row.recordingId, row.startSample, row.endSample)

    fun blockedOnlyWhilePending(row: Utterance): Boolean {
        if (row.endSample <= row.startSample) return false
        val touching = windowsByRecording[row.recordingId].orEmpty()
            .filter { it.start < row.endSample && row.startSample < it.end }
        return touching.isNotEmpty() && touching.all { it.pending }
    }

    companion object {
        private data class Unindexed(val id: String, val epoch: Long)
        private val unindexed = ConcurrentHashMap<String, Unindexed>()

        fun openingTail(recording: String, id: String) {
            val epoch = OperationGate.epoch.get()
            unindexed.entries.removeIf { it.value.epoch != epoch }
            unindexed[recording] = Unindexed(id, epoch)
        }

        fun tailIndexed(recording: String, id: String) {
            unindexed[recording]?.takeIf { it.id == id }?.let { unindexed.remove(recording, it) }
        }

        fun read(store: LocalStore, recordings: Iterable<String>): AssistantPlaybackProtection {
            val parts = recordings.filter(String::isNotEmpty).distinct()
            val epoch = OperationGate.epoch.get()
            // Snapshot before SQLite so a concurrent transition to a durable row cannot drop both views.
            val opening = parts.mapNotNull { part ->
                unindexed[part]?.takeIf { it.epoch == epoch }?.let {
                    AssistantPlaybackWindow(part, 0, Long.MAX_VALUE, pending = true)
                }
            }
            return AssistantPlaybackProtection(opening + parts.chunked(400).flatMap(store.meetingAssistant()::playbackWindows))
        }
    }
}
