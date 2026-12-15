package cn.anran.aiassistant.direct.ui

import android.Manifest
import android.app.DatePickerDialog
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import java.util.Locale
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.capture.CaptureFailureNotifications.Permission
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.LocalStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class GuardDay(val today: LocalDate, val zone: ZoneId) {
    companion object {
        fun current(): GuardDay {
            val zone = ZoneId.systemDefault()
            return GuardDay(LocalDate.now(zone), zone)
        }
    }
}

@Composable
private fun currentGuardDay(): GuardDay {
    val owner = LocalLifecycleOwner.current
    var day by remember(owner) { mutableStateOf(GuardDay.current()) }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                day = GuardDay.current()
                delay(60_000 - System.currentTimeMillis().mod(60_000L))
            }
        }
    }
    return day
}

@Composable
private fun guardRows(generation: Long, date: LocalDate, zone: ZoneId): List<CaptureGap>? {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    return key(generation, date, zone) {
        val rows by remember {
            store.gaps().guardDay(generation, date.atStartOfDay(zone).toInstant().toEpochMilli(),
                date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
        }.collectAsStateWithLifecycle(null)
        rows
    }
}

private fun guardStatus(view: CaptureView, live: GuardNotice?): String = when {
    live != null && live.failure == null -> live.title
    live?.failure != null && view == live.failure -> live.title
    else -> view.captureLabel()
}

@Composable
internal fun guardSubtitle(): String {
    val context = LocalContext.current
    val day = currentGuardDay()
    val generation = context.getSharedPreferences("settings", 0).getLong("generation", 0)
    val rows = guardRows(generation, day.today, day.zone)
    val notice by CaptureFailureNotifications.live.collectAsStateWithLifecycle()
    val active = notice?.takeIf { it.generation == generation }
    val label by remember(active){
        CaptureStatus.state.map { view ->
            when {
                active!=null&&(active.failure==null||active.failure==view)->active.title
                view.mode in setOf("ACTIVE","PAUSED","CALL_WAITING","MONITORING")->guardStatus(view,active)
                else->null
            }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue=null)
    label?.let{return it}
    if (rows == null) return "正在读取"
    val totals = remember(rows, generation) { RecordingGuardPolicy.totals(rows, generation) }
    return when {
        totals.recordings > 0 -> "今日中断 ${totals.recordings} 次"
        totals.listening > 0 -> "监听受阻 ${totals.listening} 次"
        totals.starts > 0 -> "启动受阻 ${totals.starts} 次"
        else -> "查看记录"
    }
}

private val clockLabel = DateTimeFormatter.ofPattern("HH:mm")
private val guardTime = DateTimeFormatter.ofPattern("HH:mm:ss")
private val guardDateTime = DateTimeFormatter.ofPattern("M 月 d 日 HH:mm:ss")
private val weekLabel = DateTimeFormatter.ofPattern("E", Locale.CHINA)
private val dateLabel = DateTimeFormatter.ofPattern("M 月 d 日")

internal data class GuardConversation(val logical: String, val id: String, val start: Long,
                                      val samples: Long, val finished: Boolean)

internal fun guardConversations(records: List<Recording>, first: Long, end: Long): List<GuardConversation> =
    records.filter { it.startedAt in first until end && !it.endReason.startsWith("IMPORTED") &&
        !it.endReason.startsWith("VOICE_SAMPLE") && (it.samples > 0 || it.endedAt == null) }
        .groupBy { it.logicalId.ifBlank { it.id } }.map { (logical, parts) ->
            val row = parts.minBy { it.startedAt }
            GuardConversation(logical, row.id, row.startedAt, parts.sumOf { it.samples.coerceAtLeast(0) },
                parts.all { it.endedAt != null })
        }.sortedByDescending { it.start }

private data class GuardEntry(val time: Long, val conversation: GuardConversation? = null,
                              val gap: CaptureGap? = null, val recovery: Boolean = false)

internal fun guardRecoveryTime(gap: CaptureGap): Long? =
    gap.endedAt?.takeIf { gap.state == "RESUMED" && gap.reason != "START_OCCUPIED" && it >= gap.startedAt }

private fun guardDuration(samples: Long) = RecordingGuardPolicy.duration(samples / 16)

@Composable
internal fun RecordingGuard(onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val generation = context.getSharedPreferences("settings", 0).getLong("generation", 0)
    val day = currentGuardDay()
    var selected by rememberSaveable(generation) { mutableStateOf<Long?>(null) }
    val date = selected?.let { LocalDate.ofEpochDay(it) }?.coerceAtMost(day.today) ?: day.today
    val today = date == day.today
    val last = minOf(day.today, date.plusDays(3))
    val first = last.minusDays(6)
    val zone = day.zone
    val store = remember(context) { LocalStore.get(context) }
    fun start(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember(generation, first, zone, retry) { mutableStateOf(false) }
    val week by key(generation, first, zone, retry) {
        remember { store.gaps().guardDay(generation, start(first), start(last.plusDays(1))).catch { failed = true } }
            .collectAsStateWithLifecycle(null)
    }
    val talks by key(generation, date, zone, retry) {
        remember {
            store.recordings().observe().map { guardConversations(it, start(date), start(date.plusDays(1))) }
                .distinctUntilChanged().flowOn(Dispatchers.Default).catch { failed = true }
        }.collectAsStateWithLifecycle(null)
    }
    val byDate = remember(week, zone) { week.orEmpty().groupBy { Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalDate() } }
    val rows = byDate[date].orEmpty()
    val totals = remember(rows, generation) { RecordingGuardPolicy.totals(rows, generation) }
    val notice by CaptureFailureNotifications.live.collectAsStateWithLifecycle()
    val view by CaptureStatus.state.collectAsStateWithLifecycle()
    val current = notice?.takeIf { it.generation == generation && (it.failure == null || it.failure == view) }
    val alert = current != null || view.mode in setOf("CALL_WAITING", "AUDIO_INTERRUPTED")
    var info by remember { mutableStateOf(false) }
    var event by remember(date, generation) { mutableStateOf<String?>(null) }
    SettingAction(Icons.Outlined.Info, "守护记录说明") { info = true }
    if (info) AlertDialog(onDismissRequest = { info = false }, title = { Text("录音守护") }, text = {
        DialogText("按中断开始日期记录。只有手机实际观测到的中断时长才计入合计，无法判断期间说了多少话。主动暂停、播报、导入和单独的云端断线不计入。录制时间按当天开始的录音片段统计。麦克风恢复后会自动撤下通知。")
    }, confirmButton = { TextButton(onClick = { info = false }) { Text("知道了") } })
    val title = when {
        failed -> "记录暂时无法读取"
        today && alert -> guardStatus(view, current)
        talks == null || week == null -> "正在读取记录"
        totals.recordings > 0 -> "录音中断了 ${totals.recordings} 次"
        talks.isNullOrEmpty() && totals.starts > 0 -> "录音启动受阻"
        talks.isNullOrEmpty() && totals.listening > 0 -> "监听曾经受阻"
        talks.isNullOrEmpty() -> if (today) "今天还没有录音" else "这天没有录音"
        else -> "未发现录音中断"
    }
    val detail = when {
        failed -> "请稍后重试"
        talks == null -> ""
        talks.isNullOrEmpty() -> if (today) guardStatus(view, current) else "选择其他日期查看记录"
        else -> "共录制 ${guardDuration(talks.orEmpty().sumOf { it.samples })} · ${talks.orEmpty().size} 场对话"
    }
    SettingHero(title, detail, (if (today) "今天" else dateLabel.format(date)) + " · 守护记录",
        Icons.Outlined.HealthAndSafety, warm = totals.recordings > 0 || (today && alert), landscape = true)
    if (failed) SettingRow("重新读取", icon = Icons.Outlined.Refresh) { retry++ }
    if (!alert && today && view.mode != "OFF" && !talks.isNullOrEmpty()) SettingNote(guardStatus(view, current))
    if (alert) (current?.message ?: view.error)?.takeIf { it.isNotBlank() }?.let {
        SettingHint("当前录音状态", it, Icons.Outlined.MicOff, warm = true)
    }
    GuardNotificationSettings()
    SettingGroup("守护记录", action = {
        TextButton(onClick = {
            DatePickerDialog(context, { _, year, month, d ->
                selected = LocalDate.of(year, month + 1, d).takeUnless { it == day.today }?.toEpochDay()
            }, date.year, date.monthValue - 1, date.dayOfMonth).apply {
                datePicker.maxDate = System.currentTimeMillis()
                show()
            }
        }) {
            Text((if (date.year == day.today.year) "" else "${date.year} 年 ") + "${date.monthValue} 月")
            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp))
        }
    }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val minimum=maxOf(48.dp,(34 * androidx.compose.ui.platform.LocalDensity.current.fontScale).dp)
            val columns=(maxWidth / minimum).toInt().coerceIn(1,7)
            val cell=maxWidth / columns
            val daysScroll=rememberScrollState()
            val selectedOffset=with(androidx.compose.ui.platform.LocalDensity.current) {
                val index=(date.toEpochDay()-first.toEpochDay()).toInt()
                (index-columns/2).coerceIn(0,7-columns)*cell.roundToPx()
            }
            LaunchedEffect(date,selectedOffset,daysScroll.maxValue) {
                if(daysScroll.maxValue!=Int.MAX_VALUE)daysScroll.scrollTo(selectedOffset)
            }
            Row(Modifier.horizontalScroll(daysScroll)) {
                repeat(7) { offset ->
                    val d = first.plusDays(offset.toLong())
                    val marked = byDate[d].orEmpty().isNotEmpty()
                    val active = d == date
                    val bg = if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .56f) else Color.Transparent
                    Column(Modifier.width(cell).clip(MaterialTheme.shapes.medium).background(bg)
                        .selectable(active, role = Role.Tab) { selected = d.takeUnless { it == day.today }?.toEpochDay() }
                        .semantics { contentDescription = dateLabel.format(d) + if (marked) "，有中断或占用" else "" }
                        .padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (d == day.today) "今天" else weekLabel.format(d), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(d.dayOfMonth.toString(), style = MaterialTheme.typography.titleMedium,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        Box(Modifier.size(4.dp).background(if (marked) MaterialTheme.colorScheme.tertiary else Color.Transparent, CircleShape))
                    }
                }
            }
        }
        if (!today) TextButton(onClick = { selected = null }) { Text("回到今天") }
        val detailLine = listOfNotNull(
            if (totals.recordings > 0 && totals.confirmedMs != null) "已确认中断 " + RecordingGuardPolicy.duration(totals.confirmedMs) else null,
            if (totals.uncertain > 0) "${totals.uncertain} 次时长未确认" else null,
            if (totals.listening > 0) "监听受阻 ${totals.listening} 次" else null,
            if (totals.starts > 0) "启动受阻 ${totals.starts} 次" else null
        ).joinToString(" · ")
        if (detailLine.isNotBlank()) SettingNote(detailLine)
        val entries = remember(talks, rows) {
            buildList {
                talks.orEmpty().forEach { add(GuardEntry(it.start, it)) }
                rows.forEach { gap ->
                    add(GuardEntry(gap.startedAt, gap = gap))
                    guardRecoveryTime(gap)?.let { add(GuardEntry(it, gap = gap, recovery = true)) }
                }
            }.sortedByDescending { it.time }
        }
        if (entries.isEmpty() && !failed && week != null && talks != null) SettingNote("还没有录音或中断记录。")
        var page by rememberSaveable(generation, date.toEpochDay()) { mutableIntStateOf(0) }
        val maxPage = entries.lastIndex / 15
        val index = page.coerceIn(0, maxPage)
        for (entry in entries.drop(index * 15).take(15)) key(entry) {
            val talk = entry.conversation
            val gap = entry.gap
            val at = Instant.ofEpochMilli(entry.time).atZone(zone)
            val time = if (at.toLocalDate() == date) clockLabel.format(at) else dateLabel.format(at) + " " + clockLabel.format(at)
            if (talk != null) {
                val name by remember { store.business().displayTitle(talk.logical) }.collectAsStateWithLifecycle("")
                val summary = when {
                    week == null -> "中断记录待核对"
                    !talk.finished -> "尚未结束"
                    rows.any { it.logicalId == talk.logical && RecordingGuardPolicy.scope(it) == GuardScope.RECORDING } -> "有中断记录"
                    else -> "未记录到中断"
                }
                GuardTimeline(time, HistoryTitlePolicy.display(name, talk.start), guardDuration(talk.samples) + " · " + summary) { onOpen(talk.id) }
            } else if (gap != null) {
                val duration = RecordingGuardPolicy.duration(RecordingGuardPolicy.confirmed(gap))
                GuardTimeline(time, if (entry.recovery) RecordingGuardPolicy.outcome(gap, current?.gapId) else RecordingGuardPolicy.reason(gap.reason),
                    if (entry.recovery) duration else RecordingGuardPolicy.outcome(gap, current?.gapId) + " · " + duration,
                    !entry.recovery) { event = gap.id }
            }
        }
        if (maxPage > 0) Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { page = index - 1 }, enabled = index > 0) { Text("上一页") }
            Text("第 ${index + 1} / ${maxPage + 1} 页")
            TextButton(onClick = { page = index + 1 }, enabled = index < maxPage) { Text("下一页") }
        }
    }
    if (today) {
        val yesterday = day.today.minusDays(1)
        val previous = byDate[yesterday].orEmpty()
        if (previous.isNotEmpty()) SettingHint("昨天有 ${previous.size} 次中断或占用",
            RecordingGuardPolicy.reason(previous.first().reason) + " · " + RecordingGuardPolicy.outcome(previous.first(), current?.gapId),
            Icons.Outlined.History) { selected = yesterday.toEpochDay() }
    }
    rows.firstOrNull { it.id == event }?.let { gap ->
        GuardEvent(gap, zone, current?.gapId, { event = null }, onOpen)
    }
}

@Composable private fun GuardTimeline(time: String, title: String, detail: String, alert: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 68.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(time, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.size(9.dp).background(if (alert) MaterialTheme.colorScheme.tertiary else Color(0xFF427B71), CircleShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable private fun GuardEvent(gap: CaptureGap, zone: ZoneId, liveId: String?, dismiss: () -> Unit, onOpen: (String) -> Unit) {
    val owner = LocalLifecycleOwner.current
    var elapsed by remember(gap, liveId, owner) { mutableStateOf<Long?>(null) }
    LaunchedEffect(gap, liveId, owner) {
        if (gap.id == liveId && gap.state == "OPEN") owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                elapsed = RecordingGuardPolicy.waiting(gap, liveId, CaptureClock.now()) ?: break
                delay(1000)
            }
        }
    }
    val start = Instant.ofEpochMilli(gap.startedAt).atZone(zone)
    val end = guardRecoveryTime(gap)?.let { Instant.ofEpochMilli(it).atZone(zone) }
    val scope = RecordingGuardPolicy.scope(gap)
    val id = gap.beforeRecordingId?.takeIf { gap.logicalId != null && scope == GuardScope.RECORDING }
    AlertDialog(onDismissRequest = dismiss, title = { Text(RecordingGuardPolicy.reason(gap.reason)) }, text = {
        FormBody {
            val label = when (scope) {
                GuardScope.RECORDING -> "录音中断"
                GuardScope.LISTENING -> "监听受阻"
                GuardScope.START -> "启动受阻"
            }
            Text(guardDateTime.format(start) + " · " + label)
            val at = end?.let { (if (it.toLocalDate() == start.toLocalDate()) guardTime else guardDateTime).format(it) + " · " }.orEmpty()
            Text(at + RecordingGuardPolicy.outcome(gap, liveId))
            Text(elapsed?.let { "已等待 " + RecordingGuardPolicy.duration(it) } ?: RecordingGuardPolicy.duration(RecordingGuardPolicy.confirmed(gap)))
            if (scope == GuardScope.RECORDING) SettingNote("中断期间没有完整原音，前后的录音可在对话中核对。")
        }
    }, confirmButton = {
        if (id != null) TextButton(onClick = { dismiss(); onOpen(id) }) { Text("查看对话") }
        else TextButton(onClick = dismiss) { Text("知道了") }
    }, dismissButton = { if (id != null) TextButton(onClick = dismiss) { Text("关闭") } })
}

@Composable
private fun GuardNotificationSettings() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember { mutableStateOf(CaptureFailureNotifications.status(context)) }
    var error by remember { mutableStateOf(false) }
    fun update() {
        status = CaptureFailureNotifications.status(context)
        runCatching { CaptureFailureNotifications.deliver(context) }.onFailure { error = true }
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { update() }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) update() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val text = when (status) {
        Permission.READY -> ""
        Permission.OFF -> "不发送中断与占用通知，仍保留本机记录"
        Permission.REQUIRED -> "请允许系统通知，以便及时收到提醒"
        Permission.BLOCKED -> "系统已关闭本应用通知"
        Permission.CHANNEL_BLOCKED -> "系统已关闭「监听与录音故障」通知"
    }
    SettingsToggle("中断时提醒我", text, status != Permission.OFF, JournalIcons["Bell"]) { enable ->
        error = false
        runCatching { CaptureFailureNotifications.enable(context, enable) }.onFailure { error = true }
        update()
    }
    if (status !in setOf(Permission.OFF, Permission.READY)) {
        Row(Modifier.fillMaxWidth()) {
            if (status == Permission.REQUIRED && Build.VERSION.SDK_INT >= 33) TextButton(onClick = {
                request.launch(Manifest.permission.POST_NOTIFICATIONS)
            }) { Text("允许通知") }
            TextButton(onClick = {
                val channel = status == Permission.CHANNEL_BLOCKED
                val intent = Intent(if (channel) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                if (channel) intent.putExtra(Settings.EXTRA_CHANNEL_ID, CaptureFailureNotifications.CHANNEL)
                error = runCatching { context.startActivity(intent) }.isFailure
            }) { Text("打开系统通知设置") }
        }
    }
    if (error) Text("通知设置未能更新，请在手机设置中检查听见的通知权限。", color = MaterialTheme.colorScheme.error)
}
