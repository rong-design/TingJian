package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.project.*

@Composable
internal fun ProjectSuggestions(
    suggestions: List<ProjectLink>, names: Map<String, String>, writes: ProjectWrites,
    save: (Map<String, Boolean>) -> Unit,
) {
    suggestions.forEach { link ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("可能与${names[link.projectId].orEmpty()}有关", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall)
            TextButton({ save(mapOf(link.projectId to true)) }, enabled = !writes.busy) { Text("加入") }
            TextButton({ save(mapOf(link.projectId to false)) }, enabled = !writes.busy) { Text("忽略") }
        }
    }
}

@Composable
internal fun ProjectLinks(
    owner: String, generation: Long, person: Boolean = false, compact: Boolean = false,
    onProject: (String) -> Unit = {},
) {
    val repo = rememberProjectRepository(generation)
    var retry by remember(owner) { mutableIntStateOf(0) }
    val loaded by projectData(repo, Triple(owner, person, retry), if (person) "people" else "recordings") {
        val all = projects()
        all to when {
            all.isEmpty() -> emptyList()
            person -> forPerson(owner)
            else -> forConversation(owner)
        }
    }
    val writes = rememberProjectWrites(owner)
    var editing by remember(owner) { mutableStateOf<Set<String>?>(null) }
    val pair = loaded?.getOrNull()
    if (pair == null) {
        if (!compact && loaded != null) TextButton({ retry++ }) { Text("读取项目失败，重试") }
        return
    }
    val (all, links) = pair
    val names = all.associate { it.id to it.caption(all) }
    val selected = links.filter { it.included }.mapTo(linkedSetOf()) { it.projectId }
    val suggestions = links.filter { it.decision == ProjectDecision.SUGGESTED }
    if (compact && suggestions.isEmpty()) return
    fun save(changes: Map<String, Boolean>) {
        if (changes.isNotEmpty()) writes.save({
            if (person) repo.changeProjects(owner, changes) else repo.associate(owner, changes)
        }) {}
    }
    Column(Modifier.fillMaxWidth()) {
        if (person) {
            PersonDetailHeading("相关项目") {
                TextButton({ editing = selected }, enabled = !writes.busy) { Text("管理") }
            }
            if (selected.isEmpty()) Text("尚未关联项目", style = MaterialTheme.typography.bodyMedium)
            selected.forEach { id ->
                Text(names[id].orEmpty(), Modifier.fillMaxWidth().clickable { onProject(id) }.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.primary)
            }
        } else {
            if (!compact) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val label = if (selected.isEmpty()) "关联项目" else "已归入 " + selected.mapNotNull(names::get).joinToString("、")
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                    TextButton({ editing = selected }, enabled = !writes.busy) {
                        Text(if (selected.isEmpty()) "选择" else "更改")
                    }
                }
                val automatic = links.filter { it.decision == ProjectDecision.AUTOMATIC }
                if (automatic.isNotEmpty()) TextButton({
                    save(automatic.associate { it.projectId to false })
                }, enabled = !writes.busy) { Text("撤销自动归入") }
            }
            ProjectSuggestions(suggestions, names, writes, ::save)
            if (!compact && links.any { it.decision == ProjectDecision.EXCLUDED })
                Text("已排除的项目不会再次自动归入，可手动重新选择。", style = MaterialTheme.typography.bodySmall)
        }
        writes.Status()
    }
    editing?.let { original ->
        ProjectPicker(original, { editing = null }) { next ->
            editing = null
            save(changedChecks(original, next))
        }
    }
}
