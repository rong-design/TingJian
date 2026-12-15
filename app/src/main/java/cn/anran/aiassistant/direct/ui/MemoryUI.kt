package cn.anran.aiassistant.direct.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.identity.SessionParticipants
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart

internal fun memoryTime(time: Long, pattern: String = "yyyy 年 M 月 d 日  HH:mm") =
    Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern(pattern))

internal val memoryPaper: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFF2A2D33) else Color(0xFFF7F3EE)
private val heartTint: Color @Composable get() = if (LocalDarkAppearance.current) Color(0xFFFD9984) else Color(0xFFD76153)

@Composable internal fun MemoryHeart(row: Utterance, modifier: Modifier = Modifier) {
    if (!MemoryQuote.stable(row)) return
    val feed = memoryFeed()
    val view by feed.state.collectAsStateWithLifecycle()
    val saved = view?.turns?.get(row.id)?.takeIf { it.row == row }?.quote
    val scope = rememberCoroutineScope()
    var writing by remember(row, feed) { mutableStateOf(false) }
    var wanted by remember(row, feed) { mutableStateOf(false) }
    var confirming by remember(row, feed) { mutableStateOf<MemoryQuote?>(null) }
    var error by remember(row, feed) { mutableStateOf(false) }
    val scale = remember(row.id) { Animatable(1f) }
    val reduced = LocalReducedMotion.current
    fun toggle(confirmed: MemoryQuote? = null) {
        if (writing) { wanted = !wanted; return }
        wanted = saved == null
        if (saved != null && confirmed == null &&
            (view?.book?.linked(saved.key) == true || view?.prefs?.featured == saved.key)) {
            confirming = saved
            return
        }
        if (confirmed != null && confirmed != saved) { error = true; return }
        writing = true
        scope.launch {
            var last = saved
            try {
                while (wanted != (last != null)) {
                    val previous = last
                    last = withContext(Dispatchers.IO) {
                        if (previous == null) feed.repo.save(row)
                        else { feed.repo.release(previous, confirmed == previous); null }
                    }
                }
                if (!reduced) scope.launch {
                    scale.snapTo(1f)
                    scale.animateTo(1.18f, tween(105))
                    scale.animateTo(1f, tween(145))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { writing = false }
        }
    }
    IconButton(onClick = { toggle() }, enabled = view != null, modifier = modifier.semantics {
        stateDescription = if (writing) "正在保存" else if (saved == null) "未珍藏" else "已珍藏"
    }) {
        Icon(if (saved == null) JournalIcons["Heart"] else Icons.Filled.Favorite,
            if (saved == null) "珍藏这句" else "取消珍藏",
            Modifier.size(19.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value },
            tint = if (saved == null) MaterialTheme.colorScheme.onSurfaceVariant else heartTint)
    }
    confirming?.let { expected ->
        AlertDialog(onDismissRequest = { confirming = null }, title = { Text("取消这句珍藏？") },
            text = { Text("首页和相关见面提醒将收起，关联的「后来」也会隐藏。个人留言保留，可重新珍藏或单独解除。原话、其他珍藏和整场收藏不变。") },
            confirmButton = { TextButton({ confirming = null; toggle(expected) }) { Text("取消珍藏") } },
            dismissButton = { TextButton({ confirming = null }) { Text("保留") } })
    }
    if (error) AlertDialog(onDismissRequest = { error = false }, title = { Text("珍藏未更新") },
        text = { Text("请等原话定稿后重新核对。备份或清理期间请稍后重试。") },
        confirmButton = { TextButton({ error = false }) { Text("知道了") } })
}

@Composable internal fun MemoryEntry(icon: ImageVector, label: String, detail: String = "", onClick: () -> Unit) {
    SettingRow(label, detail, icon, onClick = onClick)
}

@Composable internal fun MemoryHistoryStrip() = MemorySurface { deck, view ->
    if(view.lines.isEmpty() || !view.prefs.show) return@MemorySurface
    Surface(onClick={ deck.filter=null;deck.open(MemoryPage.ALBUM) },
        color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(14.dp),
        modifier=Modifier.fillMaxWidth().padding(vertical=5.dp)){
        Row(Modifier.heightIn(min=54.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(11.dp)){
            MemoryArt(view.stories.firstOrNull()?.art ?: 0, Modifier.size(78.dp,54.dp))
            Text("珍藏的声音",fontSize=14.sp,lineHeight=21.sp)
            Text("${view.lines.size} 句",Modifier.weight(1f),color=MaterialTheme.colorScheme.onSurfaceVariant,fontSize=13.sp)
            Icon(JournalIcons["ChevronRight"],null,Modifier.padding(end=12.dp).size(15.dp))
        }
    }
}

@Composable internal fun MemoryHistoryBadge(logical: String) {
    val view by memoryFeed().state.collectAsStateWithLifecycle()
    if (view?.sessions?.contains(logical) == true)
        Icon(Icons.Filled.Favorite, "有单句珍藏", Modifier.size(15.dp), tint = heartTint)
}

@Composable internal fun MemoryQuoteCard(deck: MemoryDeck, view: MemoryView, line: MemoryLine,
    heading: String = "", more: Boolean = true, story: MemoryStory? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        if (more) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(JournalIcons["Heart"],null,Modifier.padding(end=7.dp).size(15.dp),tint=MaterialTheme.colorScheme.primary)
                Text(heading.ifBlank { line.quote.title.ifBlank { "珍藏的声音" } }, Modifier.weight(1f),
                    fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                IconButton({ deck.open(MemoryPage.MENU, line.key) }) {
                    Icon(JournalIcons["Ellipsis"], "珍藏选项", Modifier.size(20.dp))
                }
            }
        }
        Text(memoryTime(line.time) + "  ·  " + line.name, color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp, lineHeight = 20.sp)
        Text("“${line.row.displayText}”", Modifier.fillMaxWidth().clickable(onClickLabel = "回到原话") {
            deck.locate(line, story = story)
        }.padding(vertical = 8.dp), fontSize = 19.sp, lineHeight = 30.sp, fontFamily = FontFamily.Serif)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            if (line.playable) {
                val playing = line in deck.playing
                TextButton({ if (playing) deck.stop() else deck.play(listOf(line), story) }) {
                    Icon(if (playing) JournalIcons["Square"] else JournalIcons["Play"], null, Modifier.size(18.dp))
                    val seconds=((line.row.endSample-line.row.startSample).coerceAtLeast(1L)+15999L)/16000L
                    Text(if (playing) "停止" else "回听原音 · $seconds 秒")
                }
            } else Text(when {
                line.cleared -> "原音已清理"
                line.record.endedAt == null -> "等待原音保存"
                else -> "这句没有可播放的区间"
            }, fontSize = 13.sp)
            TextButton({ deck.locate(line, story = story) }) { Text("回到原话") }
            if (story == null) view.stories.firstOrNull { line.key in it.quotes }?.let {
                TextButton({ deck.open(MemoryPage.STORY, story = it.id) }) { Text("看看后来") }
            }
        }
    }
}

@Composable private fun MemoryReminder(deck: MemoryDeck, view: MemoryView, available: List<MemoryCue>,
    logical: String?, dismiss: (String) -> Unit) {
    var opened by remember(available, logical, view.prefs) { mutableStateOf<String?>(
        available.singleOrNull()?.takeUnless { view.prefs.privateCue }?.person) }
    var list by remember(available, logical) { mutableStateOf(false) }
    val cue = available.firstOrNull { it.person == opened } ?: available.singleOrNull()
    Surface(shape = RoundedCornerShape(20.dp), color = memoryPaper) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp)) {
            if (cue == null) {
                MemoryEntry(Icons.Outlined.BookmarkBorder, "你给这次见面留了话", "${available.size} 人") { list = !list }
                if (list) available.forEach { item ->
                    MemoryEntry(JournalIcons["UserRound"], view.lines.getValue(item.quote).name) { opened = item.person }
                }
            } else {
                val line = view.lines.getValue(cue.quote)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("和${line.name} · 你给这次见面留了句话", Modifier.weight(1f)
                        .clickable { opened = if (opened == cue.person) null else cue.person }
                        .padding(vertical = 14.dp), fontSize = 14.sp)
                    IconButton({ if (logical == null) deck.open(MemoryPage.MENU, line.key) else dismiss(cue.person) }) {
                        Icon(if (logical == null) JournalIcons["Ellipsis"] else JournalIcons["X"],
                            if (logical == null) "提醒选项" else "仅收起本场")
                    }
                }
                if (opened == cue.person) {
                    if (cue.note.isNotBlank()) Text(cue.note)
                    MemoryQuoteCard(deck, view, line, more = false)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({ opened = null }) { Text("隐藏原话") }
                        TextButton({ deck.open(MemoryPage.RETIRE, cue.person) }) { Text("不再提醒") }
                    }
                }
            }
        }
    }
}

@Composable internal fun MemoryHome(selected: Collection<String>, onHistory: () -> Unit) = MemorySurface { deck, view ->
    val self = SessionParticipants.self(LocalContext.current)
    val reminders = view.reminders(selected.filter { it != self })
    val line = view.featured
    when {
        reminders.isNotEmpty() -> MemoryReminder(deck, view, reminders, null) {}
        view.prefs.show && line != null -> Surface(shape = RoundedCornerShape(22.dp), color = memoryPaper) {
            Box(Modifier.padding(horizontal = 16.dp)) {
                MemoryQuoteCard(deck, view, line, if (line.person == self && self != null) "那时的你" else "你珍藏的声音")
            }
        }
        else -> Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onHistory) { Icon(JournalIcons["History"], null, Modifier.size(18.dp)); Text(" 翻阅对话") }
            TextButton({ deck.filter = null; deck.open(MemoryPage.ALBUM) }) {
                Icon(JournalIcons["Heart"], null, Modifier.size(18.dp)); Text(" 我的珍藏")
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun MemoryLive(selected: Collection<String>, logical: String) = MemorySurface { deck, view ->
    val app = LocalContext.current.applicationContext
    val self = SessionParticipants.self(app)
    val relevant = view.reminders(selected.filter { it != self }).filter { view.lines[it.quote]?.quote?.logical != logical }
    var hidden by rememberSaveable(logical, view.generation) { mutableStateOf<List<String>>(emptyList()) }
    if (relevant.isNotEmpty()) key(logical, view.generation) {
        val participants by remember(logical, view.generation) {
            speakerScopeChanges(app).flatMapLatest {
                confirmedHistoryPeople(app, LocalStore.get(app), logical, view.generation)
                    .onStart { emit(emptyList()) }
            }
        }.collectAsStateWithLifecycle(emptyList())
        val eligible = relevant.filter { it.person in participants && it.person !in hidden }
        if (eligible.isNotEmpty()) MemoryReminder(deck, view, eligible, logical) { hidden = hidden + it }
    }
}

@Composable internal fun MemoryPerson(personId: String) = MemorySurface { deck, view ->
    val lines = view.lines.values.filter { it.person == personId }
    MemoryEntry(JournalIcons["Heart"], "相关珍藏", "${lines.size} 句") {
        deck.filter = personId
        deck.open(MemoryPage.ALBUM)
    }
    if (view.prefs.show) {
        view.stories.firstOrNull { it.person == personId }?.let { story ->
            MemoryEntry(Icons.Outlined.AutoStories, story.title.ifBlank { "后来" }, "${story.quotes.size} 段") {
                deck.open(MemoryPage.STORY, story = story.id)
            }
        }
        lines.maxByOrNull { it.time }?.let { MemoryQuoteCard(deck, view, it) }
    }
}

@Composable internal fun MemoryEnd(logical: String) = MemorySurface { deck, view ->
    val saved = view.lines.values.filter { it.quote.logical == logical }
    if (view.prefs.show) saved.maxByOrNull { it.time }?.let { MemoryQuoteCard(deck, view, it) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceEvenly) {
        TextButton({ deck.open(MemoryPage.END, logical = logical) }) { Text("珍藏一句") }
        TextButton({ deck.filter = null; deck.open(MemoryPage.ALBUM, logical = logical) }) { Text("记下后来") }
    }
}

@Composable internal fun MemoryPreferences() = MemorySurface { deck, view ->
    MemoryEntry(JournalIcons["SlidersHorizontal"], "回顾偏好", if (view.prefs.show) "已开启" else "关闭") {
        deck.open(MemoryPage.PREFS)
    }
}

