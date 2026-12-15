package cn.anran.aiassistant.direct.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.cloud.WakeQuestionDispatch
import cn.anran.aiassistant.direct.cloud.WakeSearchProtocol
import cn.anran.aiassistant.direct.cloud.WakeSearchSource
import cn.anran.aiassistant.direct.cloud.WakeSearchState
import cn.anran.aiassistant.direct.data.MeetingAssistantTurn
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.export.ConversationExportRepository
import cn.anran.aiassistant.direct.export.assistantRepliesForVersion
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.WakeReplyAudioState
import cn.anran.aiassistant.direct.summary.completedSummaryMapSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Callable

@Composable internal fun rememberAssistantReplies(logical: String?, generation: Long,
                                                   version: LogicalSummaryJob? = null): Map<String, MeetingAssistantTurn> {
    val context = LocalContext.current
    val flow = remember(context, logical, generation, version) {
        logical?.let { id ->
            val store = LocalStore.get(context)
            store.invalidationTrackerFlow("utterances", "meeting_assistant_turns", "recordings",
                "logical_summary_requests", "logical_summary_jobs").map {
                runCatching {
                    OperationGate.shared {
                        store.runInTransaction(Callable {
                            if (context.getSharedPreferences("settings", 0).getLong("generation", 0) != generation)
                                return@Callable emptyMap<String, MeetingAssistantTurn>()
                            val stored = store.meetingAssistant().replies(id)
                            if (stored.isEmpty()) return@Callable emptyMap<String, MeetingAssistantTurn>()
                            val rows = store.business().transcriptNow(id)
                            val current = ConversationExportRepository.currentAssistantReplies(
                                stored, rows, store.speech().speakerConflictsNow(id).toSet())
                            if (version == null || current.isEmpty()) current else {
                                val job = store.summaries().job(version.id)?.takeIf {
                                    it.logicalId == id && it.generation == generation && it.finalRequestId == version.finalRequestId
                                } ?: return@Callable emptyMap<String, MeetingAssistantTurn>()
                                assistantRepliesForVersion(current, rows, completedSummaryMapSources(job, store.summaries()::request))
                            }
                        })
                    }
                }.getOrDefault(emptyMap())
            }.distinctUntilChanged().flowOn(Dispatchers.IO)
        }
    } ?: return emptyMap()
    return key(flow) { flow.collectAsStateWithLifecycle(emptyMap()).value }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun LocalWakeSettings(state: CaptureView, canStart: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", 0) }
    val scope = rememberCoroutineScope()
    var revision by remember(prefs) { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    DisposableEffect(prefs) {
        val keys = setOf(LocalWakeAccess.SETTING, LocalWakeAccess.TEXT_SETTING, LocalWakeAccess.SEARCH_SETTING,
            LocalWakeAccess.HISTORY_SETTING, "cloud_asr", "cloud_ai", "generation")
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in keys) revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        revision++
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val mode = remember(prefs, revision) { LocalWakeAccess.scope(prefs.getString(LocalWakeAccess.SETTING, null)) }
    val wakeDetection by CaptureStatus.lastWakeDetection.collectAsState()
    val wakeTime = wakeDetection?.takeIf { it.generation == prefs.getLong("generation", 0) }?.at
    val text = remember(prefs, revision) { prefs.getBoolean(LocalWakeAccess.TEXT_SETTING, false) }
    val search = remember(prefs, revision) { prefs.getBoolean(LocalWakeAccess.SEARCH_SETTING, false) }
    val history = remember(prefs, revision) { prefs.getBoolean(LocalWakeAccess.HISTORY_SETTING, false) }
    val speech = remember(prefs, revision) { prefs.getBoolean("cloud_asr", false) }
    val analysis = remember(prefs, revision) { prefs.getBoolean("cloud_ai", false) }
    fun save(write: SharedPreferences.Editor.() -> Unit) {
        if (saving) return
        val generation = prefs.getLong("generation", 0)
        saving = true
        error = false
        scope.launch {
            val committed = withContext(Dispatchers.IO) {
                runCatching {
                    OperationGate.shared {
                        check(prefs.getLong("generation", 0) == generation)
                        WakeQuestionDispatch.app.configurationChange { prefs.edit().apply(write).commit() }
                    }
                }.getOrDefault(false)
            }
            revision++
            error = !committed
            saving = false
        }
    }
    val modes = listOf(
        Triple(LocalWakeAccess.OFF, "关闭", "停用「小听小听」唤醒。"),
        Triple(LocalWakeAccess.CAPTURE_ONLY, "仅智能感知或录音时", "在已开启的采集期间可唤醒。"),
        Triple(LocalWakeAccess.STANDBY, "后台待命也可唤醒", "主动开始待命后，离开页面或锁屏可继续等待。"),
    )
    var panel by remember { mutableStateOf<String?>(null) }
    SettingsSection("小听小听") {
        SettingsEntry("唤醒范围", modes.first { it.first == mode }.second) { panel = "唤醒范围" }
        if (mode == LocalWakeAccess.STANDBY) {
            SettingsDivider()
            if (state.mode == "WAKE_STANDBY") {
                SettingsEntry("停止待命", state.captureLabel(), onClick = onStop)
            } else SettingsEntry("开始待命", "本机检测唤醒词", onClick = onStart.takeIf { canStart && !saving })
        }
        SettingsDivider()
        SettingsEntry("小听 · 分项授权", "云端问答、公开联网搜索、本机资料") { panel = "小听 · 分项授权" }
        if (mode != LocalWakeAccess.OFF) {
            val readiness = when {
                state.wakeUnavailable -> "本机检测暂不可用，正在重试"
                state.wakeReady -> "本机检测已就绪"
                state.mode in setOf("MONITORING", "ACTIVE", "WAKE_STANDBY") -> "正在准备本机检测"
                else -> "等待开启智能感知或录音"
            }
            val latest = wakeTime?.let { " · 最近检测 ${DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(it))}" }.orEmpty()
            Text(readiness + latest, Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall)
        }
        if (error) Text("设置未保存，请重试。", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error)
    }
    val shown = panel ?: return
    ModalBottomSheet(onDismissRequest = { panel = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Text(shown, style = MaterialTheme.typography.titleLarge)
            if (shown == "唤醒范围") {
        modes.forEachIndexed { index, (value, title, details) ->
            if (index != 0) SettingsDivider()
            WakeScopeOption(title, details, mode == value, !saving) {
                if (mode != value) save {
                    putString(LocalWakeAccess.SETTING, value)
                    putString(LocalWakeAccess.STANDBY_REVISION, java.util.UUID.randomUUID().toString())
                }
            }
        }
        if (!speech && mode != LocalWakeAccess.OFF) Text(
            "语音提问还需在「模型与分项授权」开启语音转写。", style = MaterialTheme.typography.bodySmall)
            } else {
        SettingsToggle("云端问答", "发送本次明确交给小听的问题。讨论时可按你的提问引用本轮原话。",
            text, enabled = !saving) { on -> save { putBoolean(LocalWakeAccess.TEXT_SETTING, on) } }
        if (text && !analysis) Text("云端问答还需开启 AI 分析授权。", style = MaterialTheme.typography.bodySmall)
        SettingsDivider()
        SettingsToggle("公开联网搜索", "明确查询公开资料时，只发送整理后的公开检索词。",
            search, enabled = !saving && text) { on -> save { putBoolean(LocalWakeAccess.SEARCH_SETTING, on) } }
        SettingsDivider()
        SettingsToggle("查找本机资料", "用已保存的本机历史或离线 Google Sheets 副本答复。",
            history, enabled = !saving) { on -> save { putBoolean(LocalWakeAccess.HISTORY_SETTING, on) } }
            }
            if (error) Text("设置未保存，请重试。", color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable private fun WakeScopeOption(title: String, details: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 8.dp, top = 6.dp, bottom = 6.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable internal fun WakeQuestionCard(view: WakeQuestionView, onConversation: (String, cn.anran.aiassistant.direct.data.Utterance?, Long?) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val answered = (view.answer != null && !view.failed && view.history == null) ||
                view.history == WakeHistoryState.FOUND
            Text(if (answered) "小听已答复" else "小听小听", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
            view.text?.let { Text("你 · $it", style = MaterialTheme.typography.bodyMedium) }
            view.answer?.let { Text(if (answered) "小听 · $it" else it, style = MaterialTheme.typography.bodyLarge) }
            val status = when {
                view.failureReason != null -> view.failureReason.notice
                view.search == WakeSearchState.NEEDS_KEYWORD -> "请说出具体城市、型号或可公开查询的关键词。"
                view.search == WakeSearchState.NEEDS_PERMISSION -> "请在设备与对话中开启公开联网搜索授权。"
                view.search == WakeSearchState.UNVERIFIED -> "这次未获得可核对的联网结果。"
                view.history == WakeHistoryState.NEEDS_PERMISSION -> "请先开启查找本机资料授权。"
                view.history == WakeHistoryState.NEEDS_KEYWORD -> "请说出要查的资料范围和关键词。"
                view.history == WakeHistoryState.NO_MATCH -> "这次未找到匹配的本机资料。"
                view.history == WakeHistoryState.UNAVAILABLE && view.answer == null -> "当前无法读取本机资料。"
                view.textConsentRequired -> "请先开启小听云端问答和 AI 分析授权。"
                view.failed && view.answer == null -> "这次问答未完成，可重新唤醒再试。"
                view.answer == null && view.history == null -> if (view.text == null) "正在听取这次提问…" else "正在回答…"
                view.audio == WakeReplyAudioState.PREPARING -> "正在准备语音…"
                view.audio == WakeReplyAudioState.INTERRUPTED -> "播报已中断，仍可阅读文字。"
                else -> null
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            WakeSearchLinks(view.searchSources, view.searchedAt)
            view.historySources.forEach { source ->
                val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(source.time))
                if (source.conversation != null) TextButton(onClick = { onConversation(source.conversation, source.quote?.turn, source.quote?.generation) }) {
                    Column {
                        Text(source.title)
                        source.quote?.let { hit ->
                            Text(listOf(hit.speaker, cn.anran.aiassistant.direct.capture.recordingTime(hit.position / 16_000)).filter(String::isNotBlank).joinToString(" · "))
                            Text(hit.turn.displayText, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                }
                else Text(source.title, style = MaterialTheme.typography.bodyMedium)
                Text(if (source.airtable == null) date else "离线同步 $date", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("这次答复短时显示。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun WakeSearchLinks(sources: List<WakeSearchSource>, searchedAt: Long?) {
    val links = LocalUriHandler.current
    var openError by remember(sources) { mutableStateOf(false) }
    if (searchedAt != null) Text("检索日期 " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(searchedAt)),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    sources.forEach { source ->
        TextButton(onClick = { openError = runCatching { links.openUri(source.url) }.isFailure }) { Text(source.title) }
    }
    if (openError) Text("无法打开来源链接。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

@Composable internal fun MeetingAnswerCard(reply: MeetingAssistantTurn, showQuestion: Boolean = false) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("助手问答 · 小听", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (showQuestion) Text("提问者 · " + reply.question, style = MaterialTheme.typography.bodyMedium)
            Text(reply.answer, style = MaterialTheme.typography.bodyLarge)
            val delivery = when (reply.delivery) {
                "SENT" -> "已播报"
                "INTERRUPTED" -> "播报已中断"
                "TEXT_ONLY" -> "文字答复"
                "UNKNOWN" -> "播报状态未确认"
                else -> null
            }
            delivery?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (reply.searchedAt != null) WakeSearchLinks(WakeSearchProtocol.readReferences(reply.publicSources), reply.searchedAt)
        }
    }
}
