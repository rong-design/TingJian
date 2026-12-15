package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.SessionVocabulary
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import java.util.UUID

internal data class BookmarkAnchor(val logical: String, val recording: String, val sample: Long, val generation: Long) {
    companion object {
        fun written(logical: String, recording: String, writer: WaveFile, generation: Long): BookmarkAnchor? =
            writer.samples.takeIf { it > 0 }?.let { BookmarkAnchor(logical, recording, it, generation) }
    }
}

internal object MeetingBookmarks {
    fun terms(json: String): List<String> {
        require(json.length <= 16_384)
        val array = JSONArray(json)
        require(array.length() <= 200)
        return (0 until array.length()).map { array.get(it) as String }
    }

    fun vocabulary(store: LocalStore, logical: String): List<String> =
        store.bookmarks().selections(logical).flatMap(::terms).fold(emptyList(), SessionVocabulary::add)

    fun replay(row: BookmarkSummary, recording: Recording): HistoryAudioSelection? {
        if (recording.id != row.recordingId || recording.endedAt == null || recording.samples <= 0 ||
            row.sample !in 0..recording.samples) return null
        return HistoryAudioSelection(recording, (row.sample - 48_000).coerceAtLeast(0),
            minOf(recording.samples, row.sample + 80_000), null)
    }

    suspend fun mark(context: Context, logical: String): String =
        mark(context,logical,null,null).first

    suspend fun mark(context: Context, logical: String, recording:String?, generation:Long?): Pair<String,BookmarkAnchor> {
        val anchor = checkNotNull(CaptureStatus.bookmarkAnchor.get()?.invoke(logical)) { "此刻没有可标记的原音" }
        check(anchor.logical==logical && anchor.sample>0 &&
            (generation==null||anchor.generation==generation) && (recording==null||anchor.recording==recording))
        val id = UUID.randomUUID().toString()
        val at = System.currentTimeMillis()
        val result = CompletableDeferred<Result<String>>()
        // Same FIFO as the immutable recording's initial index. No disk or OCR on the microphone thread.
        LocalStore.observation {
            result.complete(runCatching {
                write(context, anchor.generation) { store ->
                    val source = checkNotNull(store.recordings().find(anchor.recording))
                    check(source.logicalId.ifBlank { source.id } == logical && !source.endReason.startsWith("VOICE_SAMPLE"))
                    check(ConversationDeletion.mayWriteRecording(store, anchor.generation, source.id))
                    check(source.endedAt == null || anchor.sample <= source.samples)
                    store.bookmarks().insert(MeetingBookmark(id, logical, source.id, anchor.sample, at))
                }
                id
            })
        }
        return result.await().getOrThrow() to anchor
    }

    fun choose(context: Context, generation: Long, logical: String, id: String, term: String) {
        val changed = write(context, generation) { store ->
            val row = checkNotNull(store.bookmarks().find(id))
            require(row.logicalId == logical && term in terms(row.candidates))
            val before = vocabulary(store, logical)
            val after = SessionVocabulary.add(before, term)
            val selected = SessionVocabulary.add(terms(row.selected), term)
            check(store.bookmarks().select(id, JSONArray(selected).toString()) == 1)
            before != after
        }
    }

    fun <T> write(context: Context, generation: Long, block: (LocalStore) -> T): T =
        OperationGate.shared {
            check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
            val store = LocalStore.get(context)
            store.runInTransaction(java.util.concurrent.Callable { block(store) })
        }
}
