package cn.anran.aiassistant.direct.project

import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalMetaData
import org.json.JSONObject
import java.util.UUID

/** Caller holds the Room transaction. IDs belong to exactly one generation and one owner type. */
internal class ProjectIndex(private val meta: LocalMetaData, generation: Long) {
    private val root = "project-v1:$generation:"
    private val records = root + "record:"
    private val sessions = root + "session:"
    private val persons = root + "person:"
    init { require(generation >= 0) }

    private fun id(value: String) = value.also { require(it.isNotBlank() && ':' !in it && '\u0000' !in it) }
    private fun end(prefix: String) = prefix.removeSuffix(":") + ";"
    private fun rows(prefix: String): Sequence<LocalMeta> = sequence {
        var after = prefix
        while (true) {
            val keys = meta.operationalKeys(prefix, end(prefix), after)
            if (keys.isEmpty()) break
            yieldAll(meta.values(keys))
            after = keys.last()
        }
    }

    fun projects() = rows(records).map { decode(it.id.removePrefix(records), it.value) }
        .sortedWith(compareByDescending<Project> { it.updatedAt }.thenBy { it.id }).toList()

    fun project(projectId: String): Project = decode(projectId, checkNotNull(meta.value(records + id(projectId))))
    private fun decode(projectId: String, raw: String) = JSONObject(raw).let {
        Project(id(projectId), it.getString("name"), it.getString("description"), it.getString("code"),
            it.getBoolean("archived"), it.getLong("createdAt"), it.getLong("updatedAt"), it.getLong("revision"))
    }

    private fun save(project: Project): Project {
        val value = JSONObject().put("name", project.name).put("description", project.description)
            .put("code", project.code).put("archived", project.archived).put("createdAt", project.createdAt)
            .put("updatedAt", project.updatedAt).put("revision", project.revision)
        meta.put(LocalMeta(records + id(project.id), value.toString()))
        return project
    }

    fun create(name: String, description: String, code: String, now: Long) =
        save(Project(UUID.randomUUID().toString(), name.trim(), description.trim(), code.trim(), false, now, now))

    fun update(seen: Project, name: String, description: String, code: String, archived: Boolean, now: Long): Project {
        check(project(seen.id) == seen)
        val changed = seen.copy(name = name.trim(), description = description.trim(), code = code.trim(), archived = archived)
        if (changed == seen) return seen
        if (changed.name != seen.name || changed.code != seen.code || archived) {
            conversations(seen.id).filter {
                it.decision == ProjectDecision.SUGGESTED || it.decision == ProjectDecision.AUTOMATIC &&
                    (changed.name != seen.name || changed.code != seen.code)
            }.forEach { meta.remove(key(sessions, it.projectId, it.ownerId)) }
        }
        return save(changed.copy(updatedAt = now, revision = Math.addExact(seen.revision, 1L)))
    }

    fun delete(seen: Project) {
        check(project(seen.id) == seen)
        for (prefix in listOf(sessions, persons)) {
            val range = prefix + id(seen.id) + ":"
            meta.removeOperationalRange(range, end(range))
        }
        meta.remove(records + seen.id)
    }

    private fun key(prefix: String, projectId: String, ownerId: String) = prefix + id(projectId) + ":" + id(ownerId)
    private fun read(row: LocalMeta, prefix: String): ProjectLink {
        val suffix = row.id.removePrefix(prefix)
        val json = JSONObject(row.value)
        val evidence = json.optJSONObject("evidence")?.let {
            ProjectEvidence(it.getString("recording"), it.getString("utterance"), it.getInt("revision"),
                it.getString("catalogHash"), it.getLong("projectRevision"))
        }
        return ProjectLink(id(suffix.substringBefore(':')), id(suffix.substringAfter(':')),
            ProjectDecision.valueOf(json.getString("decision")), json.getLong("updatedAt"), evidence)
    }

    private fun put(prefix: String, link: ProjectLink) {
        val value = JSONObject().put("decision", link.decision.name).put("updatedAt", link.updatedAt)
        link.evidence?.let {
            value.put("evidence", JSONObject().put("recording", it.recordingId).put("utterance", it.utteranceId)
                .put("revision", it.revision).put("catalogHash", it.catalogHash).put("projectRevision", it.projectRevision))
        }
        meta.put(LocalMeta(key(prefix, link.projectId, link.ownerId), value.toString()))
    }

    fun decide(ownerId: String, projectId: String, include: Boolean, person: Boolean, now: Long) {
        val current = project(projectId)
        check(!include || !current.archived)
        put(if (person) persons else sessions, ProjectLink(projectId, ownerId,
            if (include) ProjectDecision.MANUAL else ProjectDecision.EXCLUDED, now))
    }

    private fun links(prefix: String, ownerId: String) = projects().map { key(prefix, it.id, ownerId) }
        .chunked(100).flatMap { meta.values(it) }.map { read(it, prefix) }
    fun forConversation(logicalId: String) = links(sessions, logicalId)
    fun suggestions(owners: List<String>, all: List<Project>): List<ProjectLink> = all.asSequence()
        .flatMap { project -> owners.asSequence().map { key(sessions, project.id, it) } }
        .chunked(100).flatMap { meta.values(it) }.map { read(it, sessions) }
        .filter { it.decision == ProjectDecision.SUGGESTED }.toList()
    fun forPerson(personId: String) = links(persons, personId)
    fun conversations(projectId: String) = rows(sessions + id(projectId) + ":").map { read(it, sessions) }.toList()
    fun people(projectId: String) = rows(persons + id(projectId) + ":").map { read(it, persons) }.toList()

    private fun marker(logicalId: String) = root + "eligible:" + id(logicalId)
    fun enroll(logicalId: String) = meta.put(LocalMeta(marker(logicalId), "1"))
    fun eligible(logicalId: String) = meta.value(marker(logicalId)) == "1"

    /** Transcript edits or a new physical segment can invalidate evidence elsewhere in the same session. */
    fun invalidateDerived(logicalId: String) {
        forConversation(logicalId).filterNot { it.manual }.forEach {
            meta.remove(key(sessions, it.projectId, logicalId))
        }
    }

    fun forgetConversation(logicalId: String) {
        forConversation(logicalId).forEach { meta.remove(key(sessions, it.projectId, logicalId)) }
        meta.remove(marker(logicalId))
    }

    fun forgetPerson(personId: String) {
        forPerson(personId).forEach { meta.remove(key(persons, it.projectId, personId)) }
    }

    /** Do not accept a computed link if a person has made a decision while the analysis was running. */
    fun reconcile(logicalId: String, proposed: List<ProjectLink>) {
        check(eligible(logicalId))
        val old = forConversation(logicalId).associateBy { it.projectId }
        require(proposed.all { it.ownerId == logicalId && !it.manual })
        val next = proposed.associateBy { it.projectId }
        require(next.size == proposed.size)
        for (link in proposed) {
            val prior = old[link.projectId]
            if (prior?.manual == true) continue
            val project = project(link.projectId)
            check(!project.archived && project.revision == checkNotNull(link.evidence).projectRevision)
            if (prior?.copy(updatedAt = link.updatedAt) != link) put(sessions, link)
        }
        old.values.filter { !it.manual && it.projectId !in next && !project(it.projectId).archived }
            .forEach { meta.remove(key(sessions, it.projectId, logicalId)) }
    }
}
