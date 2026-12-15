package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.project.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Composable
internal fun rememberProjectRepository(generation: Long): ProjectRepository {
    val app = LocalContext.current.applicationContext
    return remember(app, generation) { ProjectRepository(app, generation) }
}

@Composable
internal fun <T : Any> projectData(
    repo: ProjectRepository, owner: Any, vararg tables: String, load: ProjectRepository.() -> T,
): State<Result<T>?> {
    val context = LocalContext.current
    val source = remember(repo, owner) {
        LocalStore.get(context).invalidationTrackerFlow("local_meta", *tables).conflate().map {
            try { Result.success(repo.load()) }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { Result.failure<T>(e) }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }
    return key(source) { source.collectAsState(initial = null) }
}

internal class ProjectWrites(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf(false)
        private set

    fun <T> save(action: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        error = false
        scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { action() }
                done(value)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }

    @Composable fun Status() {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error) Text("保存失败，请核对项目状态后重试。", color = MaterialTheme.colorScheme.error)
    }
}

@Composable internal fun rememberProjectWrites(key: Any): ProjectWrites {
    val scope = rememberCoroutineScope()
    return remember(key, scope) { ProjectWrites(scope) }
}

internal fun Project.caption(all: List<Project>): String {
    val prefix = all.asSequence().filter { it.id != id && it.name.equals(name, ignoreCase = true) }
        .maxOfOrNull { it.id.commonPrefixWith(id).length + 1 }
    val suffix = if (prefix != null) " · " + id.take(maxOf(8, prefix)) else ""
    return name + suffix + if (archived) "（已归档）" else ""
}

internal fun Project.matches(query: String) = listOf(name, code, description, id.take(8)).any {
    it.contains(query.trim(), ignoreCase = true)
}

internal fun changedChecks(before: Set<String>, after: Set<String>) =
    ((before - after) + (after - before)).associateWith { it in after }

@Composable
internal fun EditProject(
    repo: ProjectRepository, item: Project?, onDismiss: () -> Unit, onSaved: (Project) -> Unit,
) {
    var name by remember(item) { mutableStateOf(item?.name.orEmpty()) }
    var description by remember(item) { mutableStateOf(item?.description.orEmpty()) }
    var code by remember(item) { mutableStateOf(item?.code.orEmpty()) }
    val writes = rememberProjectWrites(repo)
    val valid = name.isNotBlank() && name.length <= 120 && code.length <= 80 && description.length <= 2000
    AlertDialog(onDismissRequest = { if (!writes.busy) onDismiss() },
        title = { Text(if (item == null) "新建项目" else "编辑项目") },
        text = { FormBody {
            OutlinedTextField(name, { name = it }, label = { Text("项目名称") }, singleLine = true,
                isError = name.length > 120, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(code, { code = it }, label = { Text("项目代号 · 可选") }, singleLine = true,
                isError = code.length > 80, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(description, { description = it }, label = { Text("项目说明 · 可选") },
                isError = description.length > 2000, minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
            if (!valid && name.isNotBlank()) Text("名称、代号和说明最多分别填写 120、80 和 2000 个字符。")
            if (item != null && (name.trim() != item.name || code.trim() != item.code))
                Text("更名或改代号会解除原有自动归入和建议。手动关联会保留。")
            writes.Status()
        } },
        dismissButton = { TextButton(onDismiss, enabled = !writes.busy) { Text("取消") } },
        confirmButton = { Button(enabled = valid && !writes.busy, onClick = {
            val n = name.trim()
            val d = description.trim()
            val c = code.trim()
            writes.save({ if (item == null) repo.create(n, d, c) else repo.edit(item, n, d, c) }, onSaved)
        }) { Text("保存") } })
}

@Composable
internal fun ProjectPicker(selected: Set<String>, onDismiss: () -> Unit, onSave: (Set<String>) -> Unit) {
    val generation = LocalContext.current.getSharedPreferences("settings", 0).getLong("generation", 0)
    val repo = rememberProjectRepository(generation)
    var query by remember(repo) { mutableStateOf("") }
    var draft by remember(repo) { mutableStateOf(selected) }
    var creating by remember(repo) { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val result by projectData(repo, attempt) { projects() }
    val all = result?.getOrNull().orEmpty()
    val visible = all.filter { (!it.archived || it.id in selected) && it.matches(query) }
    val accepted = draft.intersect(all.mapTo(hashSetOf()) { it.id })
    AlertDialog(onDismissRequest = onDismiss, title = { Text("关联项目") }, text = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("搜索已有项目") }, leadingIcon = { Icon(Icons.Outlined.Search, null) })
            when {
                result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                result?.isFailure == true -> TextButton({ attempt++ }) { Text("读取失败，重试") }
                visible.isEmpty() -> Text(if (query.isBlank()) "还没有可选项目" else "没有匹配的项目")
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(visible, key = { it.id }) { project ->
                    val checked = project.id in draft
                    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                        draft = if (it) draft + project.id else draft - project.id
                    }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(project.caption(all), style = MaterialTheme.typography.titleSmall)
                            val detail = listOf(project.code, project.description).filter { it.isNotBlank() }.joinToString(" · ")
                            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Checkbox(checked, onCheckedChange = null)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton({ creating = true }) { Icon(Icons.Outlined.Add, null); Text("新建项目") }
                if (draft.isNotEmpty()) TextButton({ draft = emptySet() }) { Text("清空") }
            }
        }
    }, dismissButton = { TextButton(onDismiss) { Text("取消") } }, confirmButton = {
        Button({ onSave(accepted) }, enabled = result?.isSuccess == true && draft.all { it in accepted }) {
            Text("确定" + if (accepted.isEmpty()) "" else "（${accepted.size}）")
        }
    })
    if (creating) EditProject(repo, null, { creating = false }) {
        creating = false
        query = ""
        draft = draft + it.id
        attempt++
    }
}

@Composable
internal fun ProjectField(selected: Set<String>, compact:Boolean=false, inSheet:Boolean=false, onChange: (Set<String>) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val generation = LocalContext.current.getSharedPreferences("settings", 0).getLong("generation", 0)
    val repo = rememberProjectRepository(generation)
    val projects = if (selected.isNotEmpty()) projectData(repo, Unit) { projects() }.value?.getOrNull() else emptyList()
    if (compact) ConversationChoice(false,projects?.filter { it.id in selected }
        ?.joinToString("、") { it.caption(projects.orEmpty()) }?:"读取中…") { picking = true }
    else if(inSheet)SettingRow("关联项目",if(selected.isEmpty())"未选择" else projects?.filter{it.id in selected}?.joinToString("、"){it.caption(projects.orEmpty())}?.ifBlank{"请重新选择"}?:"读取中…",JournalIcons["Folder"]){picking=true}
    else Row(Modifier.fillMaxWidth().clickable { picking = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Outlined.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
        Text("关联项目")
        Text(if (selected.isEmpty()) "可选" else projects?.filter { it.id in selected }
            ?.joinToString("、") { it.caption(projects.orEmpty()) }?.ifBlank { "请重新选择" } ?: "读取中…",
            Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Outlined.ExpandMore, null)
    }
    if (picking) ProjectPicker(selected, { picking = false }) { picking = false; onChange(it) }
}
