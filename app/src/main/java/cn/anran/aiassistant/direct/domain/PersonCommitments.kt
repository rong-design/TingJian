package cn.anran.aiassistant.direct.domain

import android.content.Context
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource
import cn.anran.aiassistant.direct.ui.conversationSpeakerDecisions
import cn.anran.aiassistant.direct.identity.historySpeakerTables
import cn.anran.aiassistant.direct.ui.speakerReadScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

internal data class PersonCommitment(val task: UserTask, val original: Utterance, val spokenAt: Long,
    val changes: List<Utterance>, val pending: Boolean)

internal object PersonCommitments {
    private val firstPerson = setOf("我", "本人", "我来")

    fun associated(owner: String?, clauses: List<String>, uniqueNames: Set<String>, direct: Boolean): Boolean {
        val assigned = owner?.trim().orEmpty()
        val self = direct && clauses.any { TaskEvidencePolicy.namesAssignee(it, "我") }
        if (assigned.isEmpty() || assigned in firstPerson) return self
        if (assigned !in uniqueNames) return false
        return clauses.any { TaskEvidencePolicy.namesAssignee(it,assigned) } || self
    }

    private fun names(person: Person) = (listOf(person.name) + person.aliases.lineSequence().map(String::trim))
        .filter { it.isNotBlank() }.toSet()

    fun observe(context: Context, person: Person, generation: Long): Flow<List<PersonCommitment>> {
        val store = LocalStore.get(context)
        return store.invalidationTrackerFlow(*historySpeakerTables, "user_tasks", "task_progress_events")
            .conflate().map {
                val scope = speakerReadScope(context)
                val people = store.voices().allPeople().filterNot { it.deleted || it.mergedInto != null }
                val current = people.firstOrNull { it.id == person.id } ?: return@map emptyList()
                val unique = names(current) - people.filter { it.id != current.id }.flatMap(::names).toSet()
                val decisions = mutableMapOf<String, Map<String,cn.anran.aiassistant.direct.identity.HistorySpeakerDecision>>()
                val amendments = TaskAmendments(store)
                fun identifies(logical: String, row: Utterance) = decisions.getOrPut(logical) {
                    conversationSpeakerDecisions(context, store, logical, generation, scheduleReview=false)
                }[row.id].canDisplayTalkSource(person.id)
                val items = store.business().personCommitmentCandidates(unique.toList(),generation).mapNotNull { task ->
                    val source = task.sourceId?.let(store.speech()::row) ?: return@mapNotNull null
                    val record = store.recordings().find(source.recordingId) ?: return@mapNotNull null
                    if (source.recordingId != task.recordingId || source.revision != task.sourceRevision ||
                        record.endedAt == null || source.endSample > record.samples || record.endReason.startsWith("VOICE_SAMPLE") ||
                        !TranscriptReducer.hasAudioAnchor(source) || !TaskEvidencePolicy.eligible(source, task.quote, task.title, task.dueText)) return@mapNotNull null
                    val logical = record.logicalId.ifBlank { record.id }
                    val clauses = TaskEvidencePolicy.assignmentClauses(source.displayText,task.quote,task.title,task.dueText)
                    if (clauses.isEmpty() || (!associated(task.owner,clauses,unique,false) &&
                        !associated(task.owner,clauses,unique,identifies(logical,source)))) return@mapNotNull null
                    val changes = amendments.changes(source,task.title,task.owner,task.dueText).toList()
                    val linked = changes.filter { next ->
                        val change = TaskEvidencePolicy.followUp(task.title,task.owner,task.dueText,next.displayText)
                        (change?.namesOwner == true && task.owner in unique && task.owner !in firstPerson) || identifies(logical,next)
                    }
                    val progress = store.taskProgress().timeline(task.id).first().filter { it.current &&
                        it.event.generation == generation && !it.event.restored }.mapNotNull {
                        store.speech().row(it.event.sourceId)?.takeIf(TranscriptReducer::hasAudioAnchor)
                    }
                    PersonCommitment(task,source,record.startedAt + source.startSample / 16,(progress + linked).distinctBy { it.id },
                        task.status in setOf("TODO","DOING") && changes.isEmpty())
                }
                if(context.getSharedPreferences("settings",0).getLong("generation",0) == generation &&
                    scope == speakerReadScope(context)) items.sortedByDescending { it.spokenAt } else emptyList()
            }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }
}
