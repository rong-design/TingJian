package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.TaskCandidate
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.data.Utterance

/** Read in the caller's transaction. Follow-ups are recalculated if their transcript changes. */
internal class TaskAmendments(
    private val store: LocalStore,
    private val sourceById: (String) -> Utterance? = store.speech()::row
) {
    private inner class Timeline(logical: String, segmentRows: List<Recording>) {
        val followUps = store.business().taskFollowUpsNow(logical)
        val turns by lazy(LazyThreadSafetyMode.NONE) { store.business().transcriptNow(logical) }
        val order = segmentRows.mapIndexed { i, row -> row.id to i }.toMap()
        private val segments = segmentRows.associateBy { it.id }

        fun timed(turn: Utterance): Boolean {
            val recording = segments[turn.recordingId] ?: return false
            return turn.final && !turn.hidden && TranscriptReducer.hasAudioAnchor(turn) &&
                (recording.endedAt == null || turn.endSample <= recording.samples)
        }
    }

    private val logicalByRecording = mutableMapOf<String, String?>()
    private val timelines = mutableMapOf<String, Timeline>()
    private val tasks = mutableMapOf<Pair<String, Long>, List<UserTask>>()
    private val speakerConflicts = mutableMapOf<String, Boolean>()

    private fun logical(recording: String): String? = logicalByRecording.getOrPut(recording) {
        store.recordings().find(recording)?.let { it.logicalId.ifBlank { it.id } }
    }

    private fun timeline(logical: String): Timeline = timelines.getOrPut(logical) {
        Timeline(logical, store.business().conversationSegmentsNow(logical))
    }

    private fun hasSpeakerConflict(turn: Utterance): Boolean =
        speakerConflicts.getOrPut(turn.id) { store.speech().speakerConflict(turn.id) }

    private fun later(timeline: Timeline, original: Utterance, followUp: Utterance): Boolean =
        timeline.timed(original) && timeline.timed(followUp) &&
            isLaterTaskTurn(original, followUp, timeline.order)

    private fun original(task: UserTask): Utterance? = task.sourceId?.takeIf { task.evidenceState == "VALID" }?.let(sourceById)?.takeIf { row ->
        row.recordingId == task.recordingId && row.revision == task.sourceRevision &&
            TaskEvidencePolicy.eligible(row, task.quote, task.title, task.dueText)
    }

    fun changes(original: Utterance, title: String, owner: String?, due: String?): Sequence<Utterance> {
        val scope = logical(original.recordingId)?.let(::timeline) ?: return emptySequence()
        return scope.followUps.asSequence().filter { next ->
            if (!later(scope, original, next)) return@filter false
            val change = TaskEvidencePolicy.followUp(title, owner, due, next.displayText) ?: return@filter false
            if (hasSpeakerConflict(next)) return@filter false
            change.namesOwner || scope.turns.none { prior ->
                prior.id != original.id && later(scope, prior, next) &&
                    TaskEvidencePolicy.containsExactAssignment(prior.displayText, title)
            }
        }
    }

    fun superseded(original: Utterance, title: String, owner: String?, due: String?) =
        changes(original, title, owner, due).any()

    fun visible(candidate: TaskCandidate, row: Utterance?): TaskCandidate? {
        if (row == null || !TaskEvidencePolicy.matches(candidate, row) ||
            superseded(row, candidate.text, candidate.ownerText, candidate.dueText)) return null
        if (candidate.taskId != null || candidate.ownerText == null || candidate.dueText == null) return candidate
        val logical = logical(row.recordingId) ?: return candidate
        val scope = timeline(logical)
        val linked = tasks.getOrPut(logical to candidate.generation) {
            store.business().conversationTasksNow(logical, candidate.generation)
        }.singleOrNull { task ->
            if (task.status == "DONE" || task.owner.isNullOrBlank() || task.owner != candidate.ownerText ||
                !TaskEvidencePolicy.sameActionAndObject(task.title, candidate.text)) return@singleOrNull false
            val previous = original(task) ?: return@singleOrNull false
            if (!later(scope, previous, row)) return@singleOrNull false
            val changes = scope.followUps.filter {
                later(scope, previous, it) && (it.id == row.id || later(scope, it, row)) && !hasSpeakerConflict(it)
            }
            changes.lastOrNull()?.id == row.id && TaskEvidencePolicy.connectsReschedule(task.title, task.owner,
                task.dueText, changes.map { it.displayText }, candidate.dueText)
        }
        return if (linked == null) candidate else candidate.copy(taskId = linked.id)
    }

    fun display(task: UserTask): UserTask = if (task.status != "DONE" && original(task)?.let {
        superseded(it, task.title, task.owner, task.dueText)
    } == true) task.copy(evidenceState = "NEEDS_REVIEW") else task
}

internal fun isLaterTaskTurn(original: Utterance, followUp: Utterance, order: Map<String, Int>): Boolean {
    if (TranscriptReducer.isPartialFileRecovery(original) || TranscriptReducer.isPartialFileRecovery(followUp)) return false
    val first = order[original.recordingId] ?: return false
    val next = order[followUp.recordingId] ?: return false
    return next > first || next == first && followUp.recordingId == original.recordingId &&
        followUp.startSample >= original.endSample
}
