package cn.anran.aiassistant.direct.project

import cn.anran.aiassistant.direct.summary.SummarySource
import cn.anran.aiassistant.direct.summary.SummaryOutput
import cn.anran.aiassistant.direct.domain.PersonGraph
import java.util.Locale

internal data class Project(
    val id: String, val name: String, val description: String, val code: String,
    val archived: Boolean, val createdAt: Long, val updatedAt: Long, val revision: Long = 1,
) {
    init {
        require(name.isNotBlank() && name.length <= 120 && description.length <= 2000 && code.length <= 80)
        require(listOf(name, description, code).all { it == it.trim() && '\u0000' !in it })
        require(revision > 0 && createdAt >= 0 && updatedAt >= 0)
    }
}

internal enum class ProjectDecision { MANUAL, EXCLUDED, AUTOMATIC, SUGGESTED }

/** Merge for display only. A decision on the active profile wins over inherited links.
 * Preserve source IDs in storage so undo never has to reverse a destructive re-parenting. */
internal fun projectPersonLinks(links: List<ProjectLink>, parents: Map<String, String?>): List<ProjectLink> {
    return links.filter { it.ownerId in parents }.groupBy {
        it.projectId to PersonGraph.resolve(it.ownerId, parents)
    }.map { (key, rows) ->
        val root = key.second
        val decision = rows.firstOrNull { it.ownerId == root }
            ?: rows.firstOrNull { it.included } ?: rows.first()
        decision.copy(ownerId = root)
    }
}

internal data class ProjectEvidence(
    val recordingId: String, val utteranceId: String, val revision: Int,
    val catalogHash: String, val projectRevision: Long,
)

internal data class ProjectLink(
    val projectId: String, val ownerId: String, val decision: ProjectDecision,
    val updatedAt: Long, val evidence: ProjectEvidence? = null,
) {
    val manual get() = decision == ProjectDecision.MANUAL || decision == ProjectDecision.EXCLUDED
    val included get() = decision == ProjectDecision.MANUAL || decision == ProjectDecision.AUTOMATIC
    init { require(manual == (evidence == null)) }
}

/** Purely local, literal matches. Names in the roster, titles and project descriptions are never input. */
internal object ProjectPolicy {
    private fun Char.wordChar() = this in 'a'..'z' || this in '0'..'9' || this == '_'
    private val uncertain = Regex("""不是|不属于|不涉及|无关|别算|不算|排除|不要|不谈|不聊|不确定|还是|或者|是否|可能|比如|举例|例如|假如|假设|[?？]""")
    private val generic = setOf("项目", "工作", "产品", "开发", "业务", "会议", "测试", "公司", "合同", "报价", "合同签订")

    private data class Hit(val term: String, val start: Int) {
        fun overlaps(other: Hit) = start < other.start + other.term.length && other.start < start + term.length
    }

    private fun hits(text: String, term: String): Sequence<Hit> = sequence {
        var from = 0
        while (from < text.length) {
            val position = text.indexOf(term, from)
            if (position == -1) break
            val next = position + term.length
            val left = position > 0 && term.first().wordChar() && text[position - 1].wordChar()
            val right = next < text.length && term.last().wordChar() && text[next].wordChar()
            if (!left && !right && SummaryOutput.hasTokenBoundaries(text, position, next)) yield(Hit(term, position))
            from = next
        }
    }

    // Bound comparisons to the nearby terms even on a long repetitive transcript.
    private fun overlapping(matches: List<Hit>, position: Int): Sequence<Hit> = sequence {
        val hit = matches[position]
        var i = position - 1
        while (i >= 0 && matches[i].start > hit.start - 120) yield(matches[i--])
        i = position + 1
        while (i < matches.size && matches[i].start < hit.start + hit.term.length) yield(matches[i++])
    }

    fun propose(
        projects: List<Project>, logicalId: String, sources: List<SummarySource>, catalogHash: String,
        existing: List<ProjectLink>, now: Long,
    ): List<ProjectLink> {
        require(existing.all { it.ownerId == logicalId })
        val decidedIds = existing.filter { it.manual }.mapTo(hashSetOf()) { it.projectId }
        val manualScope = existing.any { it.decision == ProjectDecision.MANUAL }
        // Archived homonyms still make a name ambiguous. They can never be returned as candidates.
        val owners = projects.flatMap { project ->
            setOf(project.name.lowercase(Locale.ROOT), project.code.lowercase(Locale.ROOT))
                .filter { it.length >= 2 && it !in generic }.map { it to project }
        }.groupBy({ it.first }, { it.second })
        if (owners.isEmpty()) return emptyList()
        val found = linkedMapOf<String, ProjectLink>()
        val conflicts = mutableSetOf<String>()
        for (source in sources) {
            val text = source.text.lowercase(Locale.ROOT)
            val matches = owners.keys.flatMap { hits(text, it).toList() }.sortedBy { it.start }
            if (matches.isEmpty()) continue
            val doubtful = uncertain.containsMatchIn(text)
            for ((position, match) in matches.withIndex()) {
                val candidates = owners.getValue(match.term)
                val ambiguous = candidates.size != 1 || overlapping(matches, position).any { other ->
                    other.term != match.term && match.overlaps(other) &&
                        owners.getValue(other.term).any { it.id != candidates.first().id }
                }
                for (project in candidates) {
                    if (project.archived || project.id in decidedIds) continue
                    if (doubtful) conflicts.add(project.id)
                    val strong = !manualScope && !ambiguous && match.term.length >= 3 &&
                        match.term.any(Char::isLetter)
                    if (found[project.id]?.included == true) continue
                    val evidence = ProjectEvidence(source.recording, source.id.substringBeforeLast("#part:", source.id),
                        source.revision, catalogHash, project.revision)
                    found[project.id] = ProjectLink(project.id, logicalId,
                        if (strong) ProjectDecision.AUTOMATIC else ProjectDecision.SUGGESTED, now, evidence)
                }
            }
        }
        return found.values.map { if (it.projectId in conflicts) it.copy(decision = ProjectDecision.SUGGESTED) else it }
    }
}
