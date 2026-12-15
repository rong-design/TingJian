package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SessionMetadata
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.domain.LogicalHistoryRepository
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import cn.anran.aiassistant.direct.maintenance.OriginalCleared
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun ConversationDiagnostics(
    recordings: List<Recording>, lastViewed: String?, chosen: String?, onChoose: (String?) -> Unit,
    onSource: (String, String) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val generation = context.getSharedPreferences("settings", 0).getLong("generation", 0)
    val conversations = remember(recordings) {
        recordings.filterNot { it.endReason.startsWith("VOICE_SAMPLE") }
            .groupBy { it.logicalId.ifBlank { it.id } }.mapValues { (_, rows) ->
            rows.sortedWith(compareBy(Recording::startedAt, Recording::id))
        }
    }
    var choosing by remember { mutableStateOf(false) }
    var selectionVersion by remember(generation) { mutableIntStateOf(0) }
    fun select(logical: String?) {
        selectionVersion++
        onChoose(logical)
        choosing = false
    }
    val selected = (chosen ?: lastViewed)?.takeIf { it in conversations }
    val title by key(selected, generation) {
        remember { store.business().displayTitle(selected.orEmpty()) }.collectAsState(initial = "")
    }
    if (conversations.isEmpty()) {
        SettingNote("还没有可检查的对话。完成录音或导入后可在这里核对。")
    } else {
        val latest = remember(conversations) { conversations.entries.sortedByDescending { it.value.first().startedAt }.take(3) }
        latest.forEach { (logical, parts) -> key(generation,logical) {
            val name by remember { store.business().displayTitle(logical) }.collectAsState(initial = "")
            val review = parts.any { it.endReason.endsWith("RECOVERY_DEFERRED") }
            SettingRow(HistoryTitlePolicy.display(name, parts.first().startedAt), when {
                logical == chosen -> "已选"
                review -> "待核对"
                parts.any { it.endedAt == null } -> "尚未结束"
                else -> recordingTime(parts.sumOf { it.samples } / 16000)
            }, JournalIcons["MessageSquareText"], positive = logical == chosen) { select(logical) }
        } }
        SettingRow("选择其他对话",icon=JournalIcons["List"]) { choosing = true }
        if (selected != null) SettingNote((if(chosen==null)"上次查看 · " else "正在查看 · ") +
            HistoryTitlePolicy.display(title, conversations.getValue(selected).first().startedAt))
        if (chosen != null && selected == null) SettingNote("所选对话已不可用，请重新选择。")
    }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false }, title = { Text("选择要诊断的对话") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                if (conversations.isEmpty()) item { Text("暂无会话") }
                if (chosen != null) item {
                    TextButton(onClick = { select(null) }) { Text("清除选择") }
                }
                items(conversations.entries.sortedByDescending { it.value.first().startedAt }, key = { it.key }) { (logical, rows) ->
                    val name by remember(logical, generation) { store.business().displayTitle(logical) }.collectAsState(initial = "")
                    val started = rows.first().startedAt
                    ListItem(
                        headlineContent = { Text(HistoryTitlePolicy.display(name, started), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text("${HistoryTitlePolicy.display("", started)} · ${recordingTime(rows.sumOf { it.samples } / 16000)}") },
                        modifier = Modifier.clickable { select(logical) },
                    )
                }
            }
        }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("关闭") } },
    )
    if (chosen != null && selected != null) DiagnosticSettings(chosen, selectionVersion)
    if (selected != null) key(selected, generation) {
        ConversationDiagnosticDetails(selected, conversations.getValue(selected), generation, onSource)
    }
}

@Composable
private fun ConversationDiagnosticDetails(logical: String, recordings: List<Recording>, generation: Long, onSource: (String, String) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val scope = rememberCoroutineScope()
    val capture by CaptureStatus.state.collectAsState()
    val playback by LocalPlayback.state.collectAsState()
    val playbackStatus by LocalPlayback.status.collectAsState()
    val prefix = "diagnostic:$logical:"
    val quiet = HistoryPlaybackPolicy.quiet(capture.mode, capture.inputRecovering, CaptureStatus.owner.get() == null)
    val metadata by remember { store.business().observeMetadata(logical) }.collectAsState(initial = null)
    var details by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var pendingPlayback by remember { mutableStateOf<Job?>(null) }
    var notesDraft by remember { mutableStateOf<SessionMetadata?>(null) }
    val ids = remember(recordings) { recordings.map { it.id } }
    DisposableEffect(logical) {
        onDispose { if (LocalPlayback.state.value.sourceId?.startsWith(prefix) == true) LocalPlayback.interrupt() }
    }
    fun play(row: Recording, start: Long = 0, end: Long = row.samples, sourceId: String = prefix + row.id) {
        if (!LocalPlayback.micQuiet()) { message = "请先在对话设置中暂停录音，再播放原音。"; return }
        val epoch = OperationGate.epoch.get()
        val request = LocalPlayback.request(context)
        val source = HistoryAudioSelection(row, start, end, null)
        pendingPlayback?.cancel()
        pendingPlayback = scope.launch {
            try {
                val file = runInterruptible(Dispatchers.IO) {
                    check(OutputIsolation.broker.awaitStopped())
                    checkedHistoryAudio(context, logical, generation, source)
                }
                check(epoch == OperationGate.epoch.get() && context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
                if (!details || !LocalPlayback.current(context, request)) return@launch
                LocalPlayback.play(context, file, request, recordingRange = start until end, recordingSamples = row.samples,
                    label = HistoryTitlePolicy.display("", row.startedAt), sourceId = sourceId)
                message = ""
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: OriginalCleared) {
                if (LocalPlayback.current(context, request)) message = "原音已按设置清理，文字记录仍保留。"
            } catch (_: Exception) {
                if (LocalPlayback.current(context, request)) message = "原音暂时无法播放，请确认录音已结束并检查播放设备。"
            }
        }
    }

    TextButton(onClick = {
        if (details) {
            pendingPlayback?.cancel()
            if (LocalPlayback.state.value.sourceId?.startsWith(prefix) == true) LocalPlayback.interrupt()
        }
        details = !details
    }) { Text(if (details) "收起会话资料" else "会话资料与原始录音") }
    if (details) {
        metadata?.let { data ->
            if (data.labels.isNotBlank()) Text("标签 · ${data.labels}")
            if (data.notes.isNotBlank()) Text("备注 · ${data.notes}")
        }
        TextButton(onClick = {
            scope.launch { notesDraft = withContext(Dispatchers.IO) { store.business().metadata(logical) ?: SessionMetadata(logical, revision = 0) } }
        }) { Text("编辑标签与备注") }
        CaptureEventTimeline(logical)
        CaptureGapTimeline(logical) { id, sample ->
            recordings.firstOrNull { it.id == id }?.let { row ->
                play(row, (sample - 48000).coerceAtLeast(0), minOf(row.samples, sample + 48000), prefix + "boundary:" + id)
            }
        }
        Text("原始录音", style = MaterialTheme.typography.titleMedium)
        if (!quiet) Text("暂停采集后可播放原音。", style = MaterialTheme.typography.bodySmall)
        recordings.forEachIndexed { index, row ->
            val marker by key(generation, row.id) {
                remember { store.maintenance().observeValue(AudioRetention.key(generation, row.id)) }.collectAsState(initial = null)
            }
            val cleared = marker == AudioRetention.CLEARED
            Text("录音片段 ${index + 1} · ${HistoryTitlePolicy.display("", row.startedAt)} · ${recordingTime(row.samples / 16000)} · ${if (row.endedAt == null) "待封口" else row.endReason}")
            ActionRow {
                TextButton(enabled = !cleared && quiet && row.endedAt != null && row.samples > 0, onClick = {
                    if (playback.sourceId == prefix + row.id) LocalPlayback.togglePause() else play(row)
                }) { Text(if (cleared) "原音已清理" else if (playback.sourceId == prefix + row.id && playback.playing) "暂停原音" else "播放本段") }
                TextButton(enabled = row.endedAt != null, onClick = {
                    StrategyAnalysis.get(context).summarize(row.id) { notice -> scope.launch { message = notice } }
                }) { Text("生成本段总结（可能计费）") }
                TextButton(enabled = !cleared && row.endedAt != null, onClick = {
                    scope.launch { message = withContext(Dispatchers.IO) { VoiceIdentity.queueBackfill(context, row.id, true) } }
                }) { Text("云身份回填") }
            }
        }
        if (playback.sourceId?.startsWith(prefix) == true) Text(playbackStatus)
        val jobs by key(ids) { remember { store.speech().jobsFor(ids) }.collectAsState(initial = emptyList()) }
        if (jobs.isNotEmpty()) Text("云处理状态", style = MaterialTheme.typography.titleMedium)
        jobs.forEach { row ->
            Text("${row.kind} · ${row.state} · 临时清理 ${row.cleanupState}${row.errorCode?.let { " · $it" }.orEmpty()}")
        }
        val analyses by key(ids) { remember { store.analysis().recordings(ids) }.collectAsState(initial = emptyList()) }
        AnalysisResults(analyses, null, listOf("summary", "keypoints"), allowRestored = true)
        var snapshot by remember { mutableLongStateOf(0) }
        suspend fun refresh() { snapshot = withContext(Dispatchers.IO) { store.reminders().timelineSnapshot(logical) } }
        LaunchedEffect(Unit) { refresh() }
        TextButton(onClick = { scope.launch { refresh() } }) { Text("刷新提醒时间线") }
        val alerts by key(snapshot) { remember { store.reminders().timeline(logical, snapshot) }.collectAsState(initial = emptyList()) }
        if (alerts.isEmpty()) Text("暂无提醒", style = MaterialTheme.typography.bodySmall)
        alerts.forEach { alert ->
            Text("${HistoryTitlePolicy.display("", alert.createdAt)} · ${alert.level} · ${alert.state}", style = MaterialTheme.typography.bodySmall)
            Text(alert.text)
            TextButton(onClick = { onSource(alert.recordingId, alert.sourceId) }) { Text("定位提醒依据") }
        }
    }
    notesDraft?.let { initial ->
        DiagnosticNotesDialog(initial, onDismiss = { notesDraft = null }) { labels, notes ->
            withContext(Dispatchers.IO) { LogicalHistoryRepository.updateNotes(context, logical, generation, initial.revision, labels, notes) }
        }
    }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DiagnosticNotesDialog(initial: SessionMetadata, onDismiss: () -> Unit, save: suspend (String, String) -> Unit) {
    val scope = rememberCoroutineScope()
    var labels by remember(initial) { mutableStateOf(initial.labels) }
    var notes by remember(initial) { mutableStateOf(initial.notes) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!saving) onDismiss() }, title = { Text("标签与备注") },
        text = { FormBody {
            OutlinedTextField(labels, { labels = it }, Modifier.fillMaxWidth(), label = { Text("标签") }, singleLine = true, enabled = !saving)
            OutlinedTextField(notes, { notes = it }, Modifier.fillMaxWidth(), label = { Text("备注") }, minLines = 3, enabled = !saving)
            if (error) Text("会话资料已变化，请关闭后重新打开。", color = MaterialTheme.colorScheme.error)
        } }, confirmButton = {
            TextButton(enabled = !saving && labels.length <= 1000 && notes.length <= 4000, onClick = {
                saving = true
                scope.launch {
                    try { save(labels, notes); onDismiss() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { error = true }
                    finally { saving = false }
                }
            }) { Text("保存") }
        }, dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } })
}
