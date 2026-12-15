package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalHistoryState
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import cn.anran.aiassistant.direct.data.SessionMetadata
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONObject

internal object LogicalHistoryRepository {
    fun rename(context: Context, logical: String, generation: Long, expectedTitle: String, title: String) {
        val clean = title.trim()
        require(clean.length <= HistoryTitlePolicy.MANUAL_LIMIT && clean.none(Char::isISOControl))
        withCurrentGroup(context, logical, generation) { store ->
            val metadata = store.business().metadata(logical) ?: SessionMetadata(logical, revision = 0)
            check(metadata.title == expectedTitle) { "标题已变化，请重新打开" }
            if (metadata.title != clean) {
                store.edits().insert(cn.anran.aiassistant.direct.data.ConversationEdit(logicalId = logical,
                    generation = generation, kind = "TITLE_OVERRIDE", recordingId = null, utteranceId = null,
                    sourceRevision = null, beforeValue = metadata.title, afterValue = clean))
                store.business().metadata(metadata.copy(title = clean, revision = Math.addExact(metadata.revision, 1)))
            }
        }
        if (clean != expectedTitle) runCatching {
            cn.anran.aiassistant.direct.sheets.SheetsJobs.corrected(context,logical,generation)
        }
    }

    fun updateNotes(context: Context, logical: String, generation: Long, expectedRevision: Int, labels: String, notes: String) {
        require(labels.length <= 1000 && notes.length <= 4000)
        withCurrentGroup(context, logical, generation) { store ->
            val metadata = store.business().metadata(logical) ?: SessionMetadata(logical, revision = 0)
            check(metadata.revision == expectedRevision) { "会话信息已变化，请重新打开" }
            if (metadata.labels == labels && metadata.notes == notes) return@withCurrentGroup
            store.business().metadata(metadata.copy(labels = labels, notes = notes, revision = Math.addExact(metadata.revision, 1)))
        }
    }

    fun setPinned(context: Context, logical: String, generation: Long, selected: Boolean) =
        updateFlags(context, logical, generation) { state ->
            state.copy(pinnedAt = if (selected) state.pinnedAt ?: System.currentTimeMillis() else null)
        }

    fun setFavorite(context: Context, logical: String, generation: Long, selected: Boolean) =
        updateFlags(context, logical, generation) { state ->
            state.copy(favoritedAt = if (selected) state.favoritedAt ?: System.currentTimeMillis() else null)
        }

    private fun updateFlags(context: Context, logical: String, generation: Long, change: (LogicalHistoryState) -> LogicalHistoryState) =
        withCurrentGroup(context, logical, generation) { store ->
            val old = store.business().historyState(logical) ?: LogicalHistoryState(logical)
            val next = change(old)
            if (next != old) store.business().putHistoryState(next)
        }

    private fun withCurrentGroup(context: Context, logical: String, generation: Long, change: (LocalStore) -> Unit) =
        OperationGate.shared {
            val store = LocalStore.get(context)
            store.runInTransaction {
                check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
                check(store.business().hasGroup(logical) > 0) { "会话已经不存在" }
                change(store)
            }
        }

    fun recordCompletedTitle(store: LocalStore, job: LogicalSummaryJob, request: LogicalSummaryRequest, output: JSONObject) {
        check(store.inTransaction())
        if (store.summaries().hasNewerCompletedVersion(job.logicalId, job.generation, job.createdAt, job.id)) return
        val title = HistoryTitlePolicy.generated(output)
        val old = store.business().historyState(job.logicalId) ?: LogicalHistoryState(job.logicalId)
        val next = old.copy(autoTitle = title, titleJobId = job.id.takeIf { title != null },
            titleRequestId = request.id.takeIf { title != null })
        if (next != old) store.business().putHistoryState(next)
    }
}
