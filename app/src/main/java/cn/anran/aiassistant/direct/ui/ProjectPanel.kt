package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.domain.SearchPolicy
import cn.anran.aiassistant.direct.identity.historySpeakerTables
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import cn.anran.aiassistant.direct.project.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.text.DateFormat
import java.util.Date

@Composable
internal fun ProjectTabs(labels: List<String>, selected: Int, onChange: (Int) -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(3.dp)) {
            labels.forEachIndexed { index, label ->
                Surface(selected = index == selected, onClick = { onChange(index) },
                    shape = MaterialTheme.shapes.small, modifier = Modifier.weight(1f),
                    color = if (selected == index) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer) {
                    Box(Modifier.heightIn(min = 42.dp), contentAlignment = Alignment.Center) {
                        Text(label, style = MaterialTheme.typography.titleSmall,
                            color = if (selected == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

@Composable
internal fun ProjectDirectory(generation: Long, people: List<Person>, onOpen: (String) -> Unit) {
    val repo = rememberProjectRepository(generation)
    var query by rememberSaveable { mutableStateOf("") }
    var archived by rememberSaveable { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val result by projectData(repo, retry, "people") { directory() }
    val data = result?.getOrNull().orEmpty()
    val all = data.map { it.project }
    val shown = data.filter { (p, _) -> p.archived == archived && p.matches(query) }
    if (creating) EditProject(repo, null, { creating = false }) {
        creating = false
        archived = false
        query = ""
        onOpen(it.id)
    }
    val state = key(query, archived) { rememberLazyListState() }
    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, null) }, placeholder = { Text("搜索项目") })
                IconButton({ creating = true }) { Icon(Icons.Outlined.Add, "新建项目") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (archived) "已归档项目" else "最近活动", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton({ archived = !archived }) { Text(if (archived) "查看进行中" else "查看归档") }
            }
        }
        if (result == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (result?.isFailure == true) item { TextButton({ retry++ }) { Text("读取失败，重试") } }
        else if (shown.isEmpty()) item {
            Text(when {
                query.isNotBlank() -> "没有匹配的项目"
                archived -> "暂无已归档项目"
                else -> "可将相关对话放在同一项目中，查看进展和参与人物。"
            }, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(shown, key = { it.project.id }) { detail ->
            val p = detail.project
            val who = detail.people.mapNotNull { personId -> people.firstOrNull { it.id == personId } }
            val names = who.take(3).joinToString("、") { personChoiceLabel(it, people) }
            ListItem(modifier = Modifier.clickable { onOpen(p.id) },
                leadingContent = { Icon(Icons.Outlined.FolderOpen, null, tint = MaterialTheme.colorScheme.primary) },
                headlineContent = { Text(p.caption(all), style = MaterialTheme.typography.titleMedium) },
                supportingContent = {
                    Column {
                        Text("${detail.count} 场对话" + if (names.isBlank()) "" else " · $names",
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(date(detail.lastActivity))
                    }
                })
            HorizontalDivider()
        }
        item { Button({ creating = true }, Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Add, null); Text("新建项目") } }
    }
}

@Composable
internal fun ProjectDetail(
    id: String, generation: Long, people: List<Person>, peopleLoaded: Boolean, canImport: Boolean,
    onBack: () -> Unit, onStart: () -> Unit, onImport: () -> Unit, onSource: (HistoryFocus) -> Unit,
    onConversation: (String) -> Unit,
) {
    val repo = rememberProjectRepository(generation)
    var tab by rememberSaveable(id) { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    val state by projectData(repo, id to retry, "recordings", "session_metadata", "user_tasks", "people",
        "logical_history_state", "logical_summary_jobs", "logical_summary_requests") {
        val all = projects()
        val current = all.firstOrNull { it.id == id }
        Triple(all, current, current?.let { details(id) })
    }
    val all = state?.getOrNull()?.first.orEmpty()
    val project = state?.getOrNull()?.second
    val detail = state?.getOrNull()?.third
    val writes = rememberProjectWrites(id)
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Project?>(null) }
    var deleting by remember { mutableStateOf<Project?>(null) }
    var choosingPeople by remember { mutableStateOf<Set<String>?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<HistoryGroup?>(null) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回上一页") }
        Text("项目详情", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        if (project != null) Box {
            IconButton({ menu = true }, enabled = !writes.busy) { Icon(Icons.Outlined.MoreHoriz, "项目设置") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("修改项目资料") }, { menu = false; editing = project })
                DropdownMenuItem({ Text(if (project.archived) "恢复项目" else "归档项目") }, {
                    menu = false
                    writes.save({ repo.archive(project, !project.archived) }) {}
                })
                DropdownMenuItem({ Text("删除项目", color = MaterialTheme.colorScheme.error) },
                    { menu = false; deleting = project })
            }
        }
    }
    writes.Status()
    if (project == null || detail == null) {
        when {
            state == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            state?.isFailure == true -> TextButton({ retry++ }) { Text("读取项目失败，重试") }
            else -> Text("项目已移除", Modifier.padding(16.dp))
        }
        return
    }
    val manual = detail.people.mapTo(linkedSetOf()) { it.ownerId }
    val conversations = detail.conversations
    val scroll = key(tab) { rememberLazyListState() }
    LazyColumn(Modifier.fillMaxSize(), scroll, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(project.caption(all), style = MaterialTheme.typography.headlineSmall)
            if (project.code.isNotBlank()) Text("代号 · ${project.code}", style = MaterialTheme.typography.bodySmall)
            Text("${conversations.size} 场对话 · ${date(detail.lastActivity)}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!project.archived) Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onStart, Modifier.weight(1f)) { Text("开始对话") }
                OutlinedButton(onImport, Modifier.weight(1f), enabled = canImport) { Text("导入录音") }
            } else TextButton({ writes.save({ repo.archive(project, false) }) {} }, enabled = !writes.busy) { Text("恢复项目") }
            ProjectTabs(listOf("概览", "对话", "人物"), tab) { tab = it }
        }
        when (tab) {
            0 -> {
                if (project.description.isNotBlank()) item { Text(project.description) }
                if (conversations.isEmpty()) item { Text("关联对话后可在这里查看项目进展。") }
                else item { Column { ProjectEvidencePanel(id, generation, onSource) } }
                if (detail.tasks.isNotEmpty()) item {
                    PersonDetailHeading("关联对话中的未完成待办")
                    detail.tasks.forEach { task ->
                        Text("· " + task.title + if (task.evidenceState == "NEEDS_REVIEW") " · 依据待核对" else "",
                            Modifier.padding(vertical = 4.dp))
                    }
                }
                item { Column { ProjectTerms(id) } }
            }
            1 -> {
                if (!project.archived) item {
                    TextButton({ adding = true }, enabled = !writes.busy) { Text("关联已有对话") }
                }
                if (conversations.isEmpty()) item { Text("还没有关联对话") }
                items(conversations, key = { it.logicalId }) { group ->
                    ListItem(modifier = Modifier.clickable { onConversation(group.logicalId) },
                        headlineContent = { Text(group.projectTitle()) },
                        supportingContent = { Text(date(group.startedAt)) },
                        trailingContent = { TextButton({ removing = group }, enabled = !writes.busy) { Text("移除") } })
                }
            }
            2 -> {
                item {
                    if (!project.archived) TextButton({ choosingPeople = manual }, enabled = peopleLoaded && !writes.busy) {
                        Text(if (manual.isEmpty()) "添加相关人物" else "管理相关人物")
                    }
                    ProjectPeople(generation, repo, people, manual, conversations)
                }
            }
        }
    }
    editing?.let { seen -> EditProject(repo, seen, { editing = null }) { editing = null } }
    deleting?.let { seen ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除「${seen.name}」？") },
            text = { DialogText("移除项目关联、项目专属词汇和提醒设置。保留对话、原音、人物、个人词汇和已确认待办。") },
            dismissButton = { TextButton({ deleting = null }) { Text("取消") } },
            confirmButton = { TextButton({
                deleting = null
                writes.save({ repo.delete(seen) }) { onBack() }
            }) { Text("删除", color = MaterialTheme.colorScheme.error) } })
    }
    if (adding) ExistingConversationPicker(generation, conversations.mapTo(hashSetOf()) { it.logicalId },
        { adding = false }) { logical ->
        adding = false
        writes.save({ repo.associate(logical, id, true) }) {}
    }
    removing?.let { group ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("移除关联？") },
            text = { DialogText("「${group.projectTitle()}」仍保留在历史中，后续不会自动归入本项目。") },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } },
            confirmButton = { TextButton({
                removing = null
                writes.save({ repo.associate(group.logicalId, id, false) }) {}
            }) { Text("移除") } })
    }
    choosingPeople?.let { original ->
        PersonGridDialog(people, original, { choosingPeople = null }, { ids ->
            choosingPeople = null
            val changed = changedChecks(original, ids)
            if (changed.isNotEmpty()) writes.save({ repo.changePeople(id, changed) }) {}
        }, multiple = true, title = "相关人物", hint = "仅关联项目，不会加入识别人员或确认发言身份。", allowEmpty = true)
    }
}

private fun HistoryGroup.projectTitle() = title.ifBlank { sessionInfo()?.optString("name").orEmpty().ifBlank { "未命名对话" } }

@Composable
private fun ExistingConversationPicker(
    generation: Long, linked: Set<String>, dismiss: () -> Unit, add: (String) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    var query by remember { mutableStateOf("") }
    var needle by remember { mutableStateOf("%%") }
    LaunchedEffect(query) { delay(250); needle = SearchPolicy.like(query) }
    var count by remember(needle) { mutableIntStateOf(30) }
    var retry by remember { mutableIntStateOf(0) }
    val source = remember(needle, count, retry) {
        HistoryCriteria(needle, emptySet(), false, "", false, generation, null)
            .groups(context, store, 0L, Long.MAX_VALUE, count + 1)
            .map { Result.success(it) }.catch { emit(Result.failure(it)) }
    }
    val result by key(source) { source.collectAsState(initial = null) }
    val groups = result?.getOrNull().orEmpty()
    AlertDialog(onDismissRequest = dismiss, title = { Text("关联已有对话") },
        text = {
            Column {
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("搜索标题或原话") })
                Text("点击关联整场对话，保留原有项目。", style = MaterialTheme.typography.bodySmall)
                if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (result?.isFailure == true) TextButton({ retry++ }) { Text("读取失败，重试") }
                else if (groups.isEmpty()) Text("暂无匹配的对话")
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(groups.take(count), key = { it.logicalId }) { group ->
                        val included = group.logicalId in linked
                        ListItem(modifier = Modifier.clickable(enabled = !included && needle == SearchPolicy.like(query)) {
                            add(group.logicalId)
                        }, headlineContent = { Text(group.projectTitle()) },
                            supportingContent = { Text(date(group.startedAt) + if (included) " · 已关联" else "") })
                    }
                    if (groups.size > count) item { TextButton({ count += 30 }) { Text("显示更多") } }
                }
            }
        }, confirmButton = { TextButton(dismiss) { Text("关闭") } })
}

@Composable
private fun ProjectPeople(
    generation: Long, repo: ProjectRepository, people: List<Person>, manual: Set<String>, groups: List<HistoryGroup>,
) {
    val app = LocalContext.current.applicationContext
    val store = remember(app) { LocalStore.get(app) }
    val revision = rememberVoiceSettingsRevision()
    val ids = groups.map { it.logicalId }
    val participants by projectData(repo, ids to revision, *historySpeakerTables.filterNot { it == "local_meta" }.toTypedArray(), "audio_recoveries") {
        ids.flatMap { logical ->
            historyParticipantIds(conversationSpeakerDecisions(app, store, logical, generation, false).values)
        }.groupingBy { it }.eachCount()
    }
    val counts = participants?.getOrNull().orEmpty()
    Text("已确认发言仅表示参与过相关整场对话，不代表承担项目角色。", style = MaterialTheme.typography.bodySmall)
    if (participants == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (participants?.isFailure == true) Text("发言记录暂时无法读取，请重新打开人物页。")
    people.filter { it.id in manual || it.id in counts }.forEach { person ->
        val note = listOfNotNull("手动添加".takeIf { person.id in manual },
            counts[person.id]?.let { "已确认发言 · $it 场对话" }).joinToString(" · ")
        ListItem(leadingContent = { PersonAvatarBadge(person, size = 38.dp) },
            headlineContent = { Text(personChoiceLabel(person, people)) }, supportingContent = { Text(note) })
    }
}
