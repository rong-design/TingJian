package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.export.ConversationExportRepository
import cn.anran.aiassistant.direct.export.ConversationExportSelection
import cn.anran.aiassistant.direct.export.ConversationTaskRecords
import cn.anran.aiassistant.direct.export.matchesTaskSource
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ConversationTaskPane(
    logical: String, generation: Long, sourceVersion: String, onSource: (Utterance) -> Unit,
    onInfo: () -> Unit, onExport: (ConversationExportSelection) -> Unit,
    onNotice: (String) -> Unit, onReady: (Boolean) -> Unit, onFromQuote: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val scope = rememberCoroutineScope()
    val changedTasks by remember { store.business().tasks() }.collectAsState(initial = emptyList())
    val changedCandidates by remember { store.business().candidates() }.collectAsState(initial = emptyList())
    val loadedJobs by remember(logical, generation) { store.summaries().observe(logical, generation) }.collectAsState(initial = null)
    val jobs = loadedJobs.orEmpty()
    val latest = remember(jobs) { jobs.forOutput(PostMeetingSettings.TASKS) }
    val rules by remember(generation) { store.taskProgress().observeRules(generation) }.collectAsState(initial = null)
    var data by remember(logical, generation, sourceVersion, changedTasks, changedCandidates, jobs) {
        mutableStateOf<Result<ConversationTaskRecords>?>(null)
    }
    LaunchedEffect(logical, generation, sourceVersion, changedTasks, changedCandidates, jobs) {
        data = withContext(Dispatchers.IO) {
            runCatching { ConversationExportRepository.taskRecords(context, ConversationExportRepository.stamp(context, logical)) }
        }
    }
    var form by remember { mutableStateOf<TaskForm?>(null) }
    var saveBusy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val rows = data?.getOrNull()
    SideEffect { onReady(loadedJobs != null && data != null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("会话待办", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        TextButton(onClick = onFromQuote) { Text("从原话记一件事") }
        WorkspaceActions(ConversationView.TASKS, onInfo, rows?.let { it.confirmed.isNotEmpty() || it.pending.isNotEmpty() } == true) {
            onExport(ConversationExportSelection.Tasks)
        }
    }
    HorizontalDivider()
    if (loadedJobs != null) PostMeetingAction(logical, generation, PostMeetingSettings.TASKS, "待办候选", latest,
        onNotice, empty = rows?.pending?.isEmpty() == true)
    when {
        data == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        rows == null -> Text("暂时无法读取待办")
        rows.confirmed.isEmpty() && rows.pending.isEmpty() -> {
            if (loadedJobs != null) emptySummaryTasksMessage(latest?.state)?.let { Text(it) }
        }
        else -> {
            for (task in rows.confirmed) TaskWorkspaceRow(
                task.title, "已确认 · ${statusName(task.status)}${task.owner?.let { " · $it" }.orEmpty()}" +
                    if (task.evidenceState == "NEEDS_REVIEW") " · 依据待核对" else "", task.status == "DONE",
            ) { form = TaskForm(existing = task, generation = generation); error = "" }
            for (candidate in rows.pending) TaskWorkspaceRow(
                candidate.text, "待确认${candidate.ownerText?.let { " · $it" }.orEmpty()}", false,
            ) {
                scope.launch {
                    val linked = withContext(Dispatchers.IO) { candidate.taskId?.let { store.business().task(it) } }
                    form = TaskForm(linked, candidate, generation)
                    error = ""
                }
            }
        }
    }
    form?.let { draft ->
        key(draft.existing?.id, draft.candidate?.id) {
            val sourceId = draft.candidate?.sourceId ?: draft.existing?.sourceId
            TaskEditor(
                draft, saveBusy, error, rules.orEmpty().any { it.taskId == draft.existing?.id && it.armedAt != null },
                onDismiss = { form = null }, onViewSource = sourceId?.let { id -> {
                    saveBusy = true
                    scope.launch {
                        try {
                            val candidate = draft.candidate
                            val task = draft.existing
                            val recording = candidate?.recordingId ?: task?.recordingId
                            val revision = candidate?.sourceRevision ?: task?.sourceRevision
                            val quote = candidate?.quote ?: task?.quote.orEmpty()
                            val row = withContext(Dispatchers.IO) {
                                runCatching { OperationGate.shared {
                                    check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == draft.generation)
                                    val current = store.speech().row(id)
                                    val source = recording?.let(store.recordings()::find)
                                    current?.takeIf { source?.let { it.logicalId.ifBlank { it.id } } == logical &&
                                        matchesTaskSource(it, recording, id, revision, quote) }
                                } }.getOrNull()
                            }
                            if (row == null) error = "原话版本已变化。上方保留当时的原话引用。"
                            else { form = null; onSource(row) }
                        } finally { saveBusy = false }
                    }
                } },
            ) { title, owner, date, status, notes ->
                saveBusy = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                if (draft.candidate != null) TaskRepository.accept(context, draft.candidate.id, title, owner, date, notes,
                                    draft.generation, draft.existing?.revision, draft.existing?.id)
                                else TaskRepository.save(context, draft.existing, title, owner, date, status, notes, draft.generation)
                            }
                        }
                        if (result.isSuccess) { form = null; onNotice("已保存任务") }
                        else error = "任务或原话已变化，请重新核对。"
                    } finally { saveBusy = false }
                }
            }
        }
    }
}

@Composable private fun TaskWorkspaceRow(title: String, status: String, done: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (done) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank, null,
            modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(19.dp))
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}
