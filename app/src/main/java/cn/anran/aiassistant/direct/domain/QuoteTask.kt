package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.TaskRevision
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.platform.TaskCalendarSync
import java.time.ZoneId

internal fun taskSourceAvailable(row: Utterance): Boolean =
    row.final && !row.hidden && row.displayText.isNotBlank() && !TranscriptReducer.provisionalAggregate(row)

// A direct user action, independent of pending analysis and its model-generated candidates.
internal fun confirmedQuoteTask(
    id: String, logical: String, generation: Long, expected: Utterance, current: Utterance?,
    currentLogical: String?, title: String, owner: String?, due: String?, status: String, notes: String,
): UserTask {
    require(logical.isNotBlank() && logical == currentLogical && current == expected)
    require(taskSourceAvailable(expected))
    TaskPolicy.validate(title, owner, due, status, notes)
    return UserTask(
        id, title.trim(), owner?.trim()?.takeIf { it.isNotEmpty() }, due, null, ZoneId.systemDefault().id,
        status = status, notes = notes, generation = generation, evidenceState = "VALID",
        sourceId = expected.id, recordingId = expected.recordingId, sourceRevision = expected.revision,
        quote = expected.displayText,
    )
}

internal fun TaskRepository.createFromQuote(
    context: Context, id: String, logical: String, generation: Long, expected: Utterance,
    title: String, owner: String?, due: String?, status: String, notes: String,
): Boolean = OperationGate.shared {
    val store = LocalStore.get(context)
    store.runInTransaction {
        check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
        val recording = store.recordings().find(expected.recordingId)
            ?.takeUnless { it.endReason.startsWith("VOICE_SAMPLE") }
        val task = confirmedQuoteTask(id, logical, generation, expected, store.speech().row(expected.id),
            recording?.let { it.logicalId.ifBlank { it.id } }, title, owner, due, status, notes)
        val dao = store.business()
        // Each editor has one ID. A delayed second confirmation cannot create a second task.
        dao.task(task)
        dao.revision(TaskRevision(taskId = id, revision = task.revision, snapshot = json(task).toString(), actor = "HUMAN_EDIT"))
    }
    // A downstream calendar failure must not invite another insert.
    runCatching { TaskCalendarSync.request(context, replaceRefresh = true) }.isSuccess
}
