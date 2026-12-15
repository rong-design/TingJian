package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import cn.anran.aiassistant.direct.project.ProjectLink
import cn.anran.aiassistant.direct.project.ProjectRepository

private const val blockSize = 8

// Header, search results and loaders have their own keys. Do not infer row numbers from their height.
internal fun historyBlocks(index: Map<String, Int>, keys: List<Any>): Set<Int> =
    keys.mapNotNullTo(sortedSetOf()) { index[it as? String ?: return@mapNotNullTo null]?.div(blockSize) }

internal data class HistoryRowDetails(
    val names: String, val checkProgress: Boolean, val suggestions: List<ProjectLink>,
    val titles: Map<String, String>, val repo: ProjectRepository,
) {
    @Composable fun Suggestions(owner: String) {
        if (suggestions.isEmpty()) return
        val writes = rememberProjectWrites(owner)
        ProjectSuggestions(suggestions, titles, writes) { changes ->
            writes.save({ repo.associate(owner, changes) }) {}
        }
        writes.Status()
    }
}

internal fun historyNames(ids: List<String>, people: Map<String, Person>, namesakes: Map<String, List<Person>>, self: String?) =
    ids.distinct().mapNotNull(people::get).filter { !it.deleted && it.mergedInto == null }
        .sortedBy { it.id != self }.joinToString(" ") { person ->
            if (person.id == self) "我" else personChoiceLabel(person, namesakes[person.name].orEmpty())
        }

/** The history list can grow to thousands of rows. Mount observers only for blocks on screen.
 * Adjacent rows reuse the same identity checks and project catalog. Leaving a block disposes both. */
@Composable
internal fun rememberHistoryRows(
    scroll: LazyListState, groups: List<HistoryGroup>, people: List<Person>, generation: Long, voiceRevision: Int,
): Map<String, HistoryRowDetails> {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { LocalStore.get(context) }
    val repo = rememberProjectRepository(generation)
    val self = rememberSelfContact()
    val persons = remember(people) { people.associateBy { it.id } }
    val namesakes = remember(people) { people.groupBy { it.name } }
    val blocks by remember(scroll, groups) {
        val index = groups.indices.associateBy { "group:" + groups[it].logicalId }
        derivedStateOf { historyBlocks(index, scroll.layoutInfo.visibleItemsInfo.map { it.key }) }
    }
    val details = mutableMapOf<String, HistoryRowDetails>()
    for (block in blocks) {
        val start = block * blockSize
        val rows = groups.subList(start, minOf(start + blockSize, groups.size))
        val ids = rows.map { it.logicalId }
        key(generation, ids) {
            val speakers by key(voiceRevision) {
                remember { confirmedHistoryPeople(context, store, ids, generation) }
                    .collectAsStateWithLifecycle(initialValue = emptyMap())
            }
            val projects by projectData(repo, ids, "recordings") { historySuggestions(ids) }
            val links = projects?.getOrNull()?.second.orEmpty()
            val titles = remember(projects) {
                val all = projects?.getOrNull()?.first.orEmpty()
                val suggested = links.values.flatten().mapTo(hashSetOf()) { it.projectId }
                all.filter { it.id in suggested }.associate { it.id to it.caption(all) }
            }
            val imports = remember(rows) {
                rows.filter { it.sessionInfo()?.optString("source") == "IMPORT" }.map { it.logicalId }
            }
            val settled = if (imports.isEmpty()) emptyList() else key(imports) {
                remember { store.business().quietHistoryImports(imports, generation) }
                    .collectAsStateWithLifecycle(initialValue = null).value
            }
            val names = remember(speakers, persons, self) {
                speakers.mapValues { historyNames(it.value, persons, namesakes, self) }
            }
            for (id in ids) details[id] = HistoryRowDetails(names[id].orEmpty(),
                settled != null && id in imports && id !in settled, links[id].orEmpty(), titles, repo)
        }
    }
    return details
}
