package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import java.time.*
import java.time.format.DateTimeFormatter
import org.json.JSONObject

private val origins = mapOf("AUTO" to "智能感知", "MANUAL" to "手动录音", "PHONE" to "电话通话",
    "APPS" to "应用通话", "WECHAT" to "　微信", "QQ" to "　QQ", "OTHER" to "　其他应用",
    "LOCAL" to "本地导入", "RECORDER" to "系统录音机")
private val clock = DateTimeFormatter.ofPattern("HH:mm")
internal fun Long.dayAt(zone: ZoneId): LocalDate = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()
internal fun LocalDate.midnight(zone: ZoneId): Long = atStartOfDay(zone).toInstant().toEpochMilli()

internal fun historyDayTitle(day: LocalDate, today: LocalDate): String = when (day) {
    today -> "今天"
    today.minusDays(1) -> "昨天"
    else -> (if (day.year != today.year) "${day.year}年" else "") + "${day.monthValue}月${day.dayOfMonth}日"
}

internal fun historyMonthTitle(month:YearMonth) = "${month.year}年${month.monthValue}月"

@Composable
internal fun HistoryMonthButton(month:YearMonth, onOpen:(YearMonth)->Unit) {
    TextButton(onClick={onOpen(month)}, contentPadding=PaddingValues(horizontal=4.dp),
        modifier=Modifier.heightIn(min=48.dp)) {
        Text(historyMonthTitle(month), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        Icon(JournalIcons["ChevronDown"],"打开月历",Modifier.size(18.dp))
    }
}

@Composable
internal fun HistoryBar(
    filters: HistoryCriteria, people: List<Person>, dates: String, query: String, search: Boolean,
    month: YearMonth, onCalendar: (YearMonth) -> Unit, clearDates: () -> Unit, onPerson: (String?) -> Unit,
    onSource: (String) -> Unit, onFavorite: (Boolean) -> Unit, toggleSearch: () -> Unit, onQuery: (String) -> Unit,
    canImport: Boolean, onImport: () -> Unit, onImportTasks: () -> Unit,
) {
    var choosePeople by remember { mutableStateOf(false) }
    var sourceMenu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val active = filters.people
    if (choosePeople) PersonGridDialog(people, active, { choosePeople = false }, {
        onPerson(it.singleOrNull())
        choosePeople = false
    }, multiple = false, title = "筛选人物", allowEmpty = true)
    Column(Modifier.fillMaxWidth().background(colors.background).padding(start = 16.dp, end = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) { HistoryMonthButton(month, onCalendar) }
            IconButton(onClick = { choosePeople = true }) {
                Icon(JournalIcons["UserRound"], "筛选人物", tint = if (active.isEmpty()) colors.onSurfaceVariant else colors.primary)
            }
            Box {
                IconButton(onClick = { sourceMenu = true }) {
                    Icon(JournalIcons["ListFilter"], "筛选来源", tint = if (filters.source.isEmpty()) colors.onSurfaceVariant else colors.primary)
                }
                DropdownMenu(expanded = sourceMenu, onDismissRequest = { sourceMenu = false }) {
                    (mapOf("" to "不限来源") + origins).forEach { (key, name) ->
                        DropdownMenuItem(text = { Text(name) }, onClick = { onSource(key); sourceMenu = false },
                            trailingIcon = { if (filters.source == key) Icon(JournalIcons["Check"], "已选择") })
                    }
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("仅显示整场收藏") }, onClick = { onFavorite(!filters.favorites); sourceMenu = false },
                        leadingIcon = { Icon(Icons.Outlined.StarBorder, null) },
                        trailingIcon = { if (filters.favorites) Icon(JournalIcons["Check"], "已选择") })
                    DropdownMenuItem(text = { Text("导入任务") }, onClick = { sourceMenu = false; onImportTasks() })
                }
            }
            IconButton(enabled = canImport, onClick = onImport) { Icon(JournalIcons["FolderInput"], "导入本地音频") }
        }
        if (search) OutlinedTextField(value = query, onValueChange = onQuery, label = { Text("搜索原话、标题、标签或分析") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), trailingIcon = {
                IconButton(onClick = { onQuery(""); toggleSearch() }) { Icon(JournalIcons["X"], "清空并收起搜索") }
            })
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (dates.isNotEmpty()) HistoryChip(dates, clearDates)
            origins[filters.source]?.let { HistoryChip(it) { onSource("") } }
            if (filters.favorites) HistoryChip("整场收藏") { onFavorite(false) }
            if (!search && query.isNotBlank()) HistoryChip(query) { onQuery("") }
            active.forEach { id ->
                val entry = people.firstOrNull { it.id == id }
                HistoryChip(entry?.let { personChoiceLabel(it, people) } ?: "所选人物") { onPerson(null) }
            }
        }
    }
}

@Composable
private fun HistoryChip(text: String, clear: () -> Unit) {
    InputChip(selected = true, onClick = clear, label = {
        Text(text, maxLines = 1, modifier = Modifier.widthIn(max = 200.dp), overflow = TextOverflow.Ellipsis)
    }, trailingIcon = { Icon(JournalIcons["X"], "取消筛选", Modifier.size(16.dp)) })
}

@Composable
internal fun HistoryCalendar(
    initial: YearMonth, filters: HistoryCriteria, zone: ZoneId, onDismiss: () -> Unit,
    onLocate: (LocalDate) -> Unit, onDates: (LocalDate, LocalDate) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    var month by rememberSaveable { mutableStateOf(initial) }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var first by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    val marked by key(month, filters, zone) {
        remember(month, filters, zone) { filters.calendar(context, store, month, zone) }.collectAsState(initial = null)
    }
    val today = LocalDate.now(zone)
    fun pick(date: LocalDate) {
        val anchor = first
        when {
            mode == 0 -> onLocate(date)
            mode == 1 -> onDates(date, date)
            anchor == null -> { first = date; month = YearMonth.from(date) }
            else -> onDates(minOf(anchor, date), maxOf(anchor, date))
        }
    }
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp).widthIn(max = 440.dp),
            shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    IconButton(enabled = month > YearMonth.of(1, 1), onClick = { month = month.minusMonths(1) }) {
                        Icon(JournalIcons["ChevronLeft"], "上个月")
                    }
                    Text("${month.year}年${month.monthValue}月", style = MaterialTheme.typography.titleMedium)
                    IconButton(enabled = month < YearMonth.of(9999, 12), onClick = { month = month.plusMonths(1) }) {
                        Icon(JournalIcons["ChevronRight"], "下个月")
                    }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("定位", "单日", "区间").forEachIndexed { index, label ->
                        FilterChip(selected = mode == index, onClick = { mode = index; first = null }, label = { Text(label) })
                    }
                }
                Text(when (mode) {
                    0 -> "点日期定位，向上或向下查看更多"
                    1 -> "只显示选中日期的会话"
                    else -> first?.let { "已选 $it，请点结束日期" } ?: "请点起始日期，可跨月"
                }, style = MaterialTheme.typography.bodySmall)

                Row { "一二三四五六日".forEach {
                    Box(Modifier.weight(1f).heightIn(min = 30.dp), contentAlignment = Alignment.Center) {
                        Text(it.toString(), style = MaterialTheme.typography.labelMedium)
                    }
                } }
                val offset = month.atDay(1).dayOfWeek.value - 1
                repeat((offset + month.lengthOfMonth() + 6) / 7) { week ->
                    Row {
                        repeat(7) { weekday ->
                            val day = week * 7 + weekday - offset + 1
                            if (day in 1..month.lengthOfMonth()) {
                                val date = month.atDay(day)
                                val dot = marked?.contains(date) == true
                                val selected = date == first
                                Box(Modifier.weight(1f).heightIn(min = 48.dp)
                                    .background(if (selected) colors.primaryContainer else androidx.compose.ui.graphics.Color.Transparent, CircleShape)
                                    .semantics { contentDescription = date.toString() + if (dot) " 有会话" else "" }
                                    .clickable { pick(date) }, contentAlignment = Alignment.Center) {
                                    Text(day.toString(), color = if (date == today) colors.primary else colors.onSurface)
                                    if (dot) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp).size(5.dp)
                                        .background(colors.primary, CircleShape))
                                }
                            } else Spacer(Modifier.weight(1f))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (marked == null) "读取日期中…" else "圆点表示有会话", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { pick(today) }) { Text("今天") }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
            }
        }
    }
}

internal fun HistoryGroup.sessionInfo(): JSONObject? = info?.let { runCatching { JSONObject(it) }.getOrNull() }

@Composable
internal fun HistorySubtitle(group: HistoryGroup, names: String, place: String, zone: ZoneId, imported: Boolean) {
    val start = Instant.ofEpochMilli(group.startedAt).atZone(zone)
    val end = group.endedAt?.let { Instant.ofEpochMilli(it).atZone(zone) }
    val time = buildString {
        if (imported || group.startedAt != group.sortAt) append("${start.monthValue}月")
        append("${start.dayOfMonth}日 ${clock.format(start)}")
        if (end != null) {
            append("–")
            if (start.toLocalDate() != end.toLocalDate()) append("${end.monthValue}月${end.dayOfMonth}日 ")
            append(clock.format(end))
        }
    }
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
        ProvideTextStyle(MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp)) {
            val scroll = key(group.logicalId) { rememberScrollState() }
            Row(Modifier.fillMaxWidth().horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                Text(time, maxLines = 1, softWrap = false)
                if (names.isNotBlank()) Text(" · $names", maxLines = 1, softWrap = false)
                if (place.isNotBlank()) {
                    Text(" · ")
                    Icon(JournalIcons["MapPin"], "地点", Modifier.size(14.dp))
                    Text(place, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
