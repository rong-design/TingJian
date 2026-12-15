package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.os.bundleOf
import cn.anran.aiassistant.direct.identity.ReadingSpeakerKey

/** Stored offsets are relative to the transcript viewport. Shared across the full and single-speaker list. */
internal class TranscriptFilters {
    var speaker by mutableStateOf<ReadingSpeakerKey?>(null)
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")
    var context by mutableStateOf<String?>(null)
    var restore by mutableStateOf<ReadingAnchor?>(null)
    var pending by mutableStateOf<ReadingAnchor?>(null)
    var editing by mutableStateOf<ReadingAnchor?>(null)
    val filtered get() = speaker != null || query.isNotBlank()
    val interceptsBack get() = context != null || searching || filtered

    fun anchor(scroll: LazyListState, order: Map<String, Int>): ReadingAnchor? {
        for (item in scroll.layoutInfo.visibleItemsInfo) {
            val key = item.key as? String ?: continue
            if (!key.startsWith("turn:")) continue
            val id = key.removePrefix("turn:")
            val ordinal = order[id] ?: continue
            return ReadingAnchor(id, ordinal, -item.offset)
        }
        return pending
    }

    fun expand(row: ReadingAnchor, previous: ReadingAnchor?) {
        restore = previous ?: row
        context = row.id
        pending = row
    }

    fun back(anchor: ReadingAnchor?) {
        when {
            context != null -> {
                context = null
                pending = restore
                restore = null
            }
            searching || query.isNotEmpty() -> {
                pending = anchor
                searching = false
                query = ""
            }
            else -> reset(anchor)
        }
    }

    fun reset(anchor: ReadingAnchor? = null) {
        speaker = null
        searching = false
        query = ""
        context = null
        restore = null
        editing = null
        pending = anchor
    }

    companion object {
        private fun ReadingAnchor.bundle() = bundleOf("id" to id, "ordinal" to ordinal, "offset" to offset)
        private fun android.os.Bundle.anchor(key: String) = getBundle(key)?.let {
            ReadingAnchor(it.getString("id").orEmpty(), it.getInt("ordinal"), it.getInt("offset"))
        }
        val saver = Saver<TranscriptFilters, android.os.Bundle>(
            save = { state ->
                val key = state.speaker
                bundleOf("searching" to state.searching, "query" to state.query, "context" to state.context,
                    "return" to state.restore?.bundle(), "pending" to state.pending?.bundle(),
                    "speaker" to key?.let { bundleOf("person" to it.person, "recording" to it.recording,
                        "epoch" to it.epoch, "tag" to it.tag, "start" to it.continuityStart) })
            },
            restore = { saved ->
                TranscriptFilters().apply {
                    searching = saved.getBoolean("searching")
                    query = saved.getString("query").orEmpty()
                    context = saved.getString("context")
                    restore = saved.anchor("return")
                    pending = saved.anchor("pending")
                    speaker = saved.getBundle("speaker")?.let {
                        ReadingSpeakerKey(it.getString("person"), it.getString("recording"), it.getString("epoch"),
                            it.getString("tag"), it.getLong("start"))
                    }
                }
            },
        )
    }
}

@Composable
internal fun rememberTranscriptFilters(logical: String?, generation: Long) =
    rememberSaveable(logical, generation, saver = TranscriptFilters.saver) { TranscriptFilters() }
