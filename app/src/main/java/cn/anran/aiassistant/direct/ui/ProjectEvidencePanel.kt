package cn.anran.aiassistant.direct.ui

import android.app.KeyguardManager
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.invalidationTrackerFlow
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import cn.anran.aiassistant.direct.project.*
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.strategy.VocabularySources
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate

@Composable
internal fun SessionFocusAction(logical: String) {
    val analysis = StrategyAnalysis.get(LocalContext.current)
    val selected by analysis.sessionFocus.collectAsStateWithLifecycle()
    val current = selected?.takeIf { it.logical == logical }?.text.orEmpty()
    var text by remember(logical) { mutableStateOf<String?>(null) }
    var failed by remember(logical) { mutableStateOf(false) }
    TextButton(onClick = { text = current; failed = false }, contentPadding = PaddingValues(horizontal = 4.dp)) {
        Text(if (current.isBlank()) "设置关注" else "已设关注", style = MaterialTheme.typography.labelMedium)
    }
    val value = text ?: return
    fun save(next: String) {
        if (analysis.setSessionFocus(logical, next)) text = null else failed = true
    }
    AlertDialog(onDismissRequest = { text = null }, title = { Text("本场关注") }, text = {
        FormBody {
            Text("默认随谈话调整。填写后，仅随本场后续的新终稿发送给已授权的云端分析，不重跑前文。")
            OutlinedTextField(value, { if (it.length <= 160) text = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text("例如，关注交期和付款承诺") }, supportingText = { Text("${value.length} / 160") })
            if (current.isNotBlank()) TextButton(onClick = { save("") }) { Text("恢复自动关注") }
            if (failed) Text("请确认本场对话仍在进行，并已开启云端分析后重试。", color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { TextButton(onClick = { save(value) }) { Text("确定") } },
        dismissButton = { TextButton(onClick = { text = null }) { Text("取消") } })
}

private data class EvidenceRefresh(val grant: Long, val changes: Long, val library: Long, val person: Long)

@Composable
private fun evidenceRefresh(active: Boolean): EvidenceRefresh? {
    if (!active) return null
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val settings = remember(context) { context.getSharedPreferences("settings", 0) }
    var changes by remember { mutableLongStateOf(0) }
    DisposableEffect(settings) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.startsWith("vocab:") || key in setOf("cloud_ai", "cloud_voice", "generation")) changes++
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if (lifecycle != Lifecycle.State.RESUMED || !VocabularySources.reminders(context) ||
        !settings.getBoolean("cloud_ai", false) || context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
    val person by PersonContextRepository.changes.collectAsStateWithLifecycle()
    val library by LibraryAccess.visibility.collectAsStateWithLifecycle()
    LaunchedEffect(context) {
        LocalStore.get(context).invalidationTrackerFlow("analysis_runs", "logical_summary_jobs", "local_meta", "people",
            "identity_assignments", "session_metadata", "voice_samples", "person_contexts")
            .conflate().collect { changes++ }
    }
    return EvidenceRefresh(VocabularySources.reminderRevision(context), changes, library, person)
}

@Composable
internal fun ProjectEvidencePanel(projectId: String, generation: Long, onSource: (HistoryFocus) -> Unit) {
    val context = LocalContext.current
    val refresh = evidenceRefresh(true)
    if (refresh == null) {
        Text("开启云端分析和跨会话提醒后，这里会显示后续对话中可核实的进展。", style = MaterialTheme.typography.bodySmall)
        return
    }
    key(projectId, generation, refresh.grant, refresh.library, refresh.person) {
        var entries by remember { mutableStateOf<List<EvidenceEntry>?>(null) }
        var failed by remember { mutableStateOf(false) }
        var retry by remember { mutableIntStateOf(0) }
        LaunchedEffect(refresh, retry) {
            val result = withContext(Dispatchers.IO) { runCatching { EvidenceLookup(context, generation).overview(projectId) } }
            entries = result.getOrNull()
            failed = result.isFailure
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("近期进展与待确认事项", style = MaterialTheme.typography.titleSmall)
            when {
                failed -> TextButton(onClick = { failed = false; retry++ }) { Text("暂时无法核对来源，点击重试") }
                entries == null -> Text("正在核对原话…")
                entries.isNullOrEmpty() -> Text("暂无可核实的新进展。", style = MaterialTheme.typography.bodySmall)
                else -> entries.orEmpty().forEach { entry ->
                    Text("${entry.state.label} · ${entry.reference.quote}")
                    EvidenceSourceActions(entry, onSource) {
                        val lookup = EvidenceLookup(context, generation)
                        if (entry in lookup.overview(projectId)) lookup.row(entry) else null
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun EvidenceSourceActions(entry: EvidenceEntry, onSource: (HistoryFocus) -> Unit, resolve: () -> Utterance?) {
    val scope = rememberCoroutineScope()
    val ref = entry.reference
    val generation = ref.version.generation
    var notice by remember(entry) { mutableStateOf<String?>(null) }
    var checking by remember(entry) { mutableStateOf(false) }
    fun open(play: Boolean) {
        if (checking) return
        checking = true
        scope.launch {
            val row = withContext(Dispatchers.IO) { runCatching(resolve).getOrNull() }
            checking = false
            when {
                row == null -> notice = "来源或授权已变化，请重新核对。"
                // HistoryPanel owns WAIT_CONSENT -> CHECK_SOURCE -> WAIT_PAUSE -> READY.
                // Pass the verified source before pausing so the card is not the playback ticket.
                else -> onSource(HistoryFocus(row.recordingId, row.id, verified = row,
                    verifiedGeneration = generation, playNow = play))
            }
        }
    }
    Text(listOfNotNull(ref.sourceLabel, ref.speaker).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
    ActionRow {
        TextButton(onClick = { open(false) }, enabled = !checking) { Text("查看原话") }
        TextButton(onClick = { open(true) }, enabled = !checking) { Text("播放原音") }
    }
    if (checking) Text("正在核对来源…")
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/** Main-thread ledger. No quotes, names or audio. Never repeat the same evidence during this session. */
private class EvidenceDelivery(val logical: String, val generation: Long) {
    val seen = mutableMapOf<EvidenceReminderId, Long>()
    val ignored = mutableSetOf<EvidenceMatter>()
    var lastVisible: EvidenceReminderId? = null
    companion object {
        private var last: EvidenceDelivery? = null
        fun current(logical: String, generation: Long) =
            last?.takeIf { it.logical == logical && it.generation == generation }
                ?: EvidenceDelivery(logical, generation).also { last = it }
    }
}

internal data class LiveProjectCard(val id:EvidenceReminderId,val title:String,val visible:Modifier,val details:@Composable ()->Unit)

@Composable
internal fun rememberLiveProjectCard(logical: String, generation: Long, runs: List<AnalysisRun>, paused: Boolean,
                                onSource: (HistoryFocus) -> Unit):LiveProjectCard? {
    val context = LocalContext.current
    val delivery = remember(logical, generation) { EvidenceDelivery.current(logical, generation) }
    val candidate = if (paused) delivery.lastVisible != null else remember(runs, generation) {
        runs.any { it.generation == generation && it.state == "COMPLETE" &&
            System.currentTimeMillis() - it.createdAt in 0L..90000L && "\"project_facts\":[" in it.result }
    }
    val refresh = evidenceRefresh(candidate)
    if (refresh == null) return null
    return key(logical, generation, refresh.grant, refresh.library, refresh.person) {
        val ledger = delivery
        var card by remember { mutableStateOf<EvidenceReminder?>(null) }
        LaunchedEffect(refresh, runs, paused) {
            val visible = card?.id ?: ledger.lastVisible?.takeIf { paused }
            val seen = ledger.seen.toMap()
            val ignored = ledger.ignored.toSet()
            val found = withContext(Dispatchers.IO) {
                runCatching { EvidenceLookup(context, generation).reminder(logical, ignored, seen, visible) }.getOrNull()
            }
            card = found?.takeIf { it.id.current.matter !in ledger.ignored && (!paused || it.id == visible) }
        }
        val item = card
        if (item == null) null else {
            val ref = item.previous.reference
            val seen = ledger.seen.toMap()
            val ignored = ledger.ignored.toSet()
            LaunchedEffect(item.id) {
                delay((item.validUntil - System.currentTimeMillis()).coerceIn(0L, 90_000L))
                if (card?.id == item.id) card = null
                if (ledger.lastVisible == item.id) ledger.lastVisible = null
            }
            val visible=Modifier.onGloballyPositioned { coordinates ->
                if (coordinates.isAttached && !coordinates.boundsInWindow().isEmpty && card?.id == item.id) {
                    ledger.seen.putIfAbsent(item.id, System.currentTimeMillis())
                    ledger.lastVisible = item.id
                }
            }
            val title=if(item.crossProject)"跨项目 · ${ref.sourceLabel}" else item.reason
            LiveProjectCard(item.id,title,visible) {
                Column(Modifier.fillMaxWidth().padding(8.dp)) {
                    Text(if (item.crossProject) "跨项目核对" else "此前对话", style = MaterialTheme.typography.labelMedium)
                    Text(item.reason)
                    Text("本次${item.current.state.label}「${item.current.reference.quote}」")
                    Text("此前${item.previous.state.label}「${ref.quote}」")
                    EvidenceSourceActions(item.previous, onSource) {
                        val lookup = EvidenceLookup(context, generation)
                        if (lookup.reminder(logical, ignored, seen, item.id) == item) lookup.row(item.previous) else null
                    }
                    TextButton(onClick = { ledger.ignored += item.id.current.matter; ledger.lastVisible = null; card = null }) { Text("本场忽略此事项") }
                }
            }
        }
    }
}
