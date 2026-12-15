package cn.anran.aiassistant.direct.project

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.VocabularyDispatch
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.domain.PersonGraph
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.strategy.VocabularySources
import cn.anran.aiassistant.direct.maintenance.ConversationDeletion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.SummaryCatalog
import cn.anran.aiassistant.direct.summary.SummaryCatalogReader
import cn.anran.aiassistant.direct.summary.SummarySourceGate
import cn.anran.aiassistant.direct.summary.TopicWorker
import java.util.concurrent.Callable

/** Called from the transcript writer's transaction. Active audio cannot have a settled
 * association. A reopened session already discarded its derived links at segment insertion. */
internal fun invalidateProjectSources(store: LocalStore, recordingId: String, generation: Long) {
    check(store.inTransaction())
    val rec = store.recordings().find(recordingId) ?: return
    if (rec.endedAt == null) return
    val logical = rec.logicalId.ifBlank { rec.id }
    val index = ProjectIndex(store.maintenance(), generation)
    if (index.eligible(logical)) index.invalidateDerived(logical)
}

/** Synchronous IO API. Retain the generation captured at the start of the user operation. */
internal class ProjectRepository(context: Context, private val generation: Long) {
    private val app = context.applicationContext
    private val store get() = LocalStore.get(app)

    private fun <T> transaction(block: ProjectIndex.() -> T): T = OperationGate.shared {
        val db = store
        db.runInTransaction(Callable {
            check(app.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
            ProjectIndex(db.maintenance(), generation).block()
        })
    }

    private fun validSession(logicalId: String) =
        !ConversationDeletion.deletedLogical(store, generation, logicalId) &&
            store.business().conversationSegmentsNow(logicalId).isNotEmpty()

    private fun validPerson(personId: String) =
        store.voices().person(personId)?.let { !it.deleted && it.mergedInto == null } == true

    private fun parents() = PersonRepository.parents(store.voices().allPeople().filterNot { it.deleted })

    private fun <T> editScope(revokes: Boolean, block: ProjectIndex.() -> T): T =
        if (revokes && VocabularySources.enabled(app, "enabled"))
            VocabularyDispatch.change { transaction(block) }
        else transaction(block)

    fun projects() = transaction { this.projects() }
    fun create(name: String, description: String = "", code: String = "") =
        transaction { create(name, description, code, System.currentTimeMillis()) }

    fun edit(seen: Project, name: String, description: String = seen.description, code: String = seen.code) =
        editScope(seen.name != name || seen.code != code) {
            update(seen, name, description, code, seen.archived, System.currentTimeMillis())
        }

    fun archive(seen: Project, archived: Boolean = true) =
        editScope(archived) { update(seen, seen.name, seen.description, seen.code, archived, System.currentTimeMillis()) }

    fun delete(seen: Project) = editScope(true) {
        this.delete(seen)
        store.maintenance().remove("project-v1:$generation:prefs:${seen.id}")
    }

    /** Apply only changed checkboxes, together or not at all. Existing automatic links keep their origin. */
    fun changePeople(projectId: String, changes: Map<String, Boolean>) = transaction {
        val now = System.currentTimeMillis()
        changes.forEach { (id, include) ->
            check(validPerson(id))
            decide(id, projectId, include, true, now)
        }
    }

    fun changeProjects(personId: String, changes: Map<String, Boolean>) = transaction {
        check(validPerson(personId))
        val now = System.currentTimeMillis()
        changes.forEach { (id, include) -> decide(personId, id, include, true, now) }
    }

    data class Details(
        val people: List<ProjectLink>,
        val conversations: List<HistoryGroup>,
        val tasks: List<UserTask>,
        val lastActivity: Long,
    )

    data class DirectoryRow(val project: Project, val people: List<String>, val count: Int, val lastActivity: Long)

    /** The list needs only link counts and recent changes. Keep transcript and task reads on the detail page. */
    fun directory() = transaction {
        val graph = parents()
        projects().map { item ->
            val members = projectPersonLinks(people(item.id), graph).filter { it.included }
            val links = conversations(item.id).filter { it.included }
            DirectoryRow(item, members.map { it.ownerId }, links.size, maxOf(item.updatedAt,
                links.maxOfOrNull { it.updatedAt } ?: 0L, members.maxOfOrNull { it.updatedAt } ?: 0L))
        }.sortedByDescending { it.lastActivity }
    }

    /** Logical sessions only. Re-read the same title and original time used in History. */
    fun details(projectId: String) = transaction {
        val item = project(projectId)
        val members = projectPersonLinks(people(projectId), parents()).filter { it.included }
        val links = conversations(projectId).filter { link ->
            link.included && !ConversationDeletion.deletedLogical(store, generation, link.ownerId) &&
                (link.evidence == null || validEvidence(link, snapshot(link.ownerId)?.catalog))
        }
        val dao = store.business()
        val groups = links.mapNotNull { link ->
            val id = link.ownerId
            val rows = dao.conversationSegmentsNow(id)
            if (rows.isEmpty()) return@mapNotNull null
            val start = rows.minOf { it.startedAt }
            val end = if (rows.all { it.endedAt != null }) rows.maxOf { checkNotNull(it.endedAt) } else null
            HistoryGroup(id, start, end, rows.size, rows.sumOf { it.samples }, dao.displayTitleNow(id), "",
                info = store.maintenance().value(SessionInfo.key(id)))
        }.sortedByDescending { it.startedAt }
        val tasks = groups.flatMap {
            dao.conversationTasksNow(it.logicalId, generation)
        }.distinctBy { it.id }.filter { it.status != "DONE" }.sortedByDescending { it.updatedAt }
        Details(members, groups, tasks, maxOf(item.updatedAt, groups.firstOrNull()?.startedAt ?: 0L,
            links.maxOfOrNull { it.updatedAt } ?: 0L, members.maxOfOrNull { it.updatedAt } ?: 0L))
    }

    fun associate(logicalId: String, projectId: String, include: Boolean) =
        associate(logicalId, mapOf(projectId to include))

    /** Apply just the changed toggles. An explicit "remove" is a durable opt-out, including for suggestions. */
    fun associate(logicalId: String, changes: Map<String, Boolean>) = editScope(false in changes.values) {
        check(validSession(logicalId))
        val now = System.currentTimeMillis()
        changes.forEach { (projectId, include) -> decide(logicalId, projectId, include, false, now) }
    }

    fun relate(personId: String, projectId: String, include: Boolean) = transaction {
        check(validPerson(personId))
        decide(personId, projectId, include, true, System.currentTimeMillis())
    }

    private fun validEvidence(link: ProjectLink, catalog: SummaryCatalog?): Boolean {
        val evidence = link.evidence ?: return true
        if (catalog == null || evidence.catalogHash != catalog.hash) return false
        val source = store.speech().row(evidence.utteranceId) ?: return false
        if (source.recordingId != evidence.recordingId || source.revision != evidence.revision ||
            !source.final || source.hidden) return false
        val recording = store.recordings().find(source.recordingId) ?: return false
        return recording.logicalId.ifBlank { recording.id } == link.ownerId
    }

    /** Includes explicit exclusions and suggestions, so the picker can explain the current decision. */
    fun forConversation(logicalId: String) = transaction {
        if (!validSession(logicalId)) return@transaction emptyList<ProjectLink>()
        val links = this.forConversation(logicalId)
        val catalog = if (links.any { it.evidence != null }) snapshot(logicalId)?.catalog else null
        links.filter { validEvidence(it, catalog) }
    }

    // List rows only display suggestions. Read the project directory once for the window and
    // build evidence snapshots solely for owners with a suggestion, never for automatic links.
    fun historySuggestions(owners: List<String>) = transaction {
        val all = projects()
        val verified = suggestions(owners, all).groupBy { it.ownerId }.mapValues { (logical, links) ->
            if (!validSession(logical)) return@mapValues emptyList<ProjectLink>()
            val catalog = if (links.any { it.evidence != null }) snapshot(logical)?.catalog else null
            links.filter { validEvidence(it, catalog) }
        }.filterValues { it.isNotEmpty() }
        all to verified
    }

    fun forPerson(personId: String) = transaction {
        if (!validPerson(personId)) return@transaction emptyList<ProjectLink>()
        val graph = parents()
        projectPersonLinks(PersonGraph.members(personId, graph).flatMap { this.forPerson(it) }, graph)
    }

    fun conversations(projectId: String) = transaction {
        this.conversations(projectId).filter { link ->
            link.included && validSession(link.ownerId) &&
                (link.evidence == null || validEvidence(link, snapshot(link.ownerId)?.catalog))
        }
    }

    fun people(projectId: String) = transaction {
        projectPersonLinks(this.people(projectId), parents()).filter { it.included }
    }

    /** Invoke only from creation of a new logical session. Restores and old sessions do not get this marker. */
    fun enroll(logicalId: String) = transaction {
        check(validSession(logicalId))
        this.enroll(logicalId)
    }

    private data class Snapshot(val catalog: SummaryCatalog, val projects: List<Project>, val links: List<ProjectLink>)

    private fun ProjectIndex.snapshot(logicalId: String): Snapshot? {
        if (!eligible(logicalId) || !validSession(logicalId)) return null
        val projects = this.projects()
        if (CaptureStatus.inboxUnsettled(logicalId, generation, SystemClock.elapsedRealtime())) return null
        val last = store.business().conversationSegmentsNow(logicalId).last()
        if (TopicWorker.merging(last.endReason, last.endedAt, System.currentTimeMillis())) return null
        if (SummarySourceGate.waiting(app, store, logicalId, generation) ||
            store.summaries().physicalSources(logicalId, generation).any { it.tail != null }) return null
        val catalog = SummaryCatalogReader.read(logicalId, includeCloudFinals = true) { sql, args ->
            store.openHelper.readableDatabase.query(sql, args)
        }
        val coverage = catalog.coverage
        if (coverage.getInt("drafts_excluded") != 0 || coverage.getInt("pending_asr_at_snapshot") != 0) return null
        return Snapshot(catalog, projects, this.forConversation(logicalId).sortedBy { it.projectId })
    }

    /** Local only. No database lock during matching. False means incomplete, stale or not enrolled. */
    fun reconcile(logicalId: String): Boolean {
        val before = transaction { snapshot(logicalId) } ?: return false
        if (before.projects.none { !it.archived }) return false
        val proposals = ProjectPolicy.propose(before.projects, logicalId, before.catalog.sources,
            before.catalog.hash, before.links, System.currentTimeMillis())
        return transaction {
            val current = snapshot(logicalId) ?: return@transaction false
            if (before.catalog.hash != current.catalog.hash || before.projects != current.projects ||
                before.links != current.links || !proposals.all { validEvidence(it, current.catalog) }) return@transaction false
            reconcile(logicalId, proposals)
            true
        }
    }
}
