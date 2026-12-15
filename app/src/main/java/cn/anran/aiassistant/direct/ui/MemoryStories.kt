package cn.anran.aiassistant.direct.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.domain.*
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.*

@Composable internal fun MemoryCandidates(deck: MemoryDeck, view: MemoryView, route: MemoryRoute) {
    val first = view.lines[route.key]
    val story = view.stories.firstOrNull { it.id == route.story }
    val endOnly = route.page == MemoryPage.END
    if (!endOnly && (first?.person == null || route.story.isNotEmpty() && story == null)) {
        Unavailable()
        return
    }
    val existing = story?.quotes?.mapNotNull(view.lines::get) ?: listOfNotNull(first)
    val earlier = existing.lastOrNull()
    var offset by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    val app = LocalContext.current.applicationContext
    val loaded = if (route.logical.isBlank()) Result.success(view.lines.values.sortedBy { it.time } to false)
    else key(route.logical, offset, retry) {
        val flow = remember { deck.feed.repo.watchPage(speakerScopeChanges(app), route.logical, offset) }
        flow.collectAsStateWithLifecycle(null).value
    }
    if (loaded == null) { Text("正在查找原话…"); return }
    if (loaded.isFailure) {
        Text("原话暂时不可用")
        TextButton({ retry++ }) { Text("重试") }
        return
    }
    val (items, more) = loaded.getOrThrow()
    if (earlier != null) Text("和${earlier.name} · 在${memoryTime(earlier.time)}之后的另一次对话")
    val available = items.filter { item ->
        endOnly || earlier != null && item.person == earlier.person && item.person != null &&
            item.time > earlier.time && item.record.endedAt != null &&
            existing.none { it.quote.logical == item.quote.logical } &&
            view.book.stories.values.none { other -> other.quotes.zipWithNext().contains(earlier.key to item.key) }
    }
    if (available.isEmpty()) Text(if (endOnly) "本页还没有可珍藏的终稿。" else
        "本页没有可连接的原话。请核对发言人、时间和转写进度。不同录音段可能属于同一场对话。")
    key(offset) {
        MemorySlice(available) { line ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(memoryTime(line.time) + " · " + line.name, Modifier.weight(1f), fontSize = 13.sp)
                if (endOnly) MemoryHeart(line.row)
            }
            Text(line.row.displayText)
            if (!endOnly) TextButton({ deck.open(MemoryPage.LINK, route.key, route.story, target = line) }) {
                Text(if (line.key in view.lines) "选择这句" else "选择并一起珍藏")
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
        }
    }
    if (more || offset != 0) Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton({ offset -= 30 }, enabled = offset > 0) { Text("上一组原话") }
        TextButton({ offset += 30 }, enabled = more) { Text("下一组原话") }
    }
}

@Composable internal fun MemoryStoryForm(
    deck: MemoryDeck, view: MemoryView, route: MemoryRoute, dirty: (Boolean) -> Unit,
) {
    val book = view.book
    val editing = route.page == MemoryPage.EDIT
    val previous = view.stories.firstOrNull { it.id == route.story }
    val initial = route.originalStory ?: previous?.also { route.originalStory = it }
    val app = LocalContext.current.applicationContext
    if (route.target != null) {
        val valid by remember(route.target) {
            deck.feed.repo.watchTarget(speakerScopeChanges(app), route.target)
        }.collectAsStateWithLifecycle(null)
        if (valid != true) {
            if (valid == null) Text("正在核对原话…") else Unavailable()
            return
        }
    }
    val first = previous?.quotes?.firstOrNull() ?: route.key
    val person = view.lines[first]?.person
    if (person == null || previous != initial || route.story.isNotEmpty() && previous == null) {
        Unavailable()
        return
    }
    val current = previous?.quotes?.mapNotNull(view.lines::get) ?: listOfNotNull(view.lines[first])
    val lines = current + listOfNotNull(route.target)
    val id = remember { previous?.id ?: UUID.randomUUID().toString() }
    var title by remember(route) { route.name ?: mutableStateOf(previous?.title ?: "").also { route.name = it } }
    var note by remember(route) { route.note ?: mutableStateOf(previous?.note ?: "").also { route.note = it } }
    var art by remember(route) { route.art ?: mutableIntStateOf(previous?.art ?: 0).also { route.art = it } }
    val story = MemoryStory(id, person, lines.map { it.key }, title.trim(), note.trim(), art, System.currentTimeMillis())
    val confirmed = route.originalLines ?: lines.also { route.originalLines = it }
    if (confirmed != lines || !MemoryBook.ordered(story, lines)) { Unavailable(); return }
    val cue = view.cues[person]?.takeIf { !editing && it.quote == first }
    val shownCue = remember { cue }
    if (shownCue != cue) { Unavailable(); return }
    var retire by remember(route) { route.retire ?: mutableStateOf(cue != null).also { route.retire = it } }
    Text("和${lines.first().name} · ${lines.size} 次对话")
    MemorySlice(lines) { line ->
        Text(memoryTime(line.time), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("“${line.row.displayText}”", Modifier.padding(bottom = 10.dp), fontFamily = FontFamily.Serif)
    }
    if (lines.any { it.key !in view.lines }) Text("保存时会同时珍藏所选原话，其他珍藏不变。")
    if (cue != null) Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(retire, onCheckedChange = { retire = it; dirty(true) })
        Text("保存后停止这句的见面提醒，保留留言")
    }
    MemoryInput("标题（选填）", title, 120) { title = it; dirty(true) }
    MemoryInput("留一句给自己（选填）", note, 2000) { note = it; dirty(true) }
    MemoryArt(art, Modifier.fillMaxWidth().height(112.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("窗边的茶", "第一排", "一起包饺子", "湖边").forEachIndexed { index, text ->
            FilterChip(art == index, { art = index; dirty(true) }, { Text(text) })
        }
    }
    Button({
        val updated = runCatching { book.link(story.copy(updated = System.currentTimeMillis()), lines, cue?.takeIf { retire }) }.getOrNull()
        if (updated == null) deck.error = "这两句已有连接，或来源已变化。请重新选择。"
        else deck.change(view, updated, lines) {
            deck.close()
            deck.open(MemoryPage.STORY, story = id)
        }
    }, enabled = !deck.busy) { Text(if (editing) "保存修改" else "确认记下后来") }
}

/** The initial reveal is presentation-only. No timer here commits data or starts audio. */
@Composable private fun Modifier.memoryArrival(id: String, index: Int): Modifier {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    val reduced = LocalReducedMotion.current
    val progress = remember(id, index) { Animatable(if (reduced) 1f else 0f) }
    var entered by remember(id, index) { mutableStateOf(false) }
    LaunchedEffect(id, index, reduced, state) {
        if (entered || reduced || !state.isAtLeast(Lifecycle.State.RESUMED)) {
            progress.snapTo(1f)
        } else {
            entered = true
            progress.animateTo(1f, tween(if (index == -1) 550 else 400,
                delayMillis = if (index == -1) 0 else 230 + 145 * index.coerceAtMost(1)))
        }
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1 - progress.value) * 10.dp.toPx()
    }
}

@Composable internal fun MemoryStoryPage(deck: MemoryDeck, view: MemoryView, story: MemoryStory) {
    val lines = story.quotes.map(view.lines::getValue)
    val zone = ZoneId.systemDefault()
    fun date(line: MemoryLine) = Instant.ofEpochMilli(line.time).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(date(lines.first()), date(lines.last()))
    MemoryArt(story.art, Modifier.fillMaxWidth().height(170.dp).memoryArrival(story.id, -1))
    Text("和${lines.first().name}  ·  " + if (days == 0L) "同一天" else "相隔 $days 天",
        Modifier.padding(vertical = 8.dp), fontSize = 14.sp)
    Text(story.title.ifBlank { "后来" }, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Serif)
    val playing = deck.playing.isNotEmpty()
    val playable = lines.all { it.playable }
    Button({ if (playing) deck.stop() else deck.play(lines, story) }, enabled = playable || playing) {
        Icon(if (playing) JournalIcons["Square"] else JournalIcons["Play"], null)
        Text(if (playing) "停止回顾" else "连续回听 · ${lines.size} 段原话")
    }
    if (!playable) Text("部分原音不可用，请分别回听可用的片段。")
    var shown by remember(story.id) { mutableIntStateOf(12) }
    lines.take(shown).forEachIndexed { index, line ->
        Column(if (index < 2) Modifier.memoryArrival(story.id, index) else Modifier) {
            MemoryQuoteCard(deck, view, line, more = false, story = story)
            HorizontalDivider()
        }
    }
    if (shown < lines.size) TextButton({ shown += 12 }) { Text("继续读") }
    if (story.note.isNotBlank()) {
        Surface(color = memoryPaper, shape = MaterialTheme.shapes.large) {
            Text("写给自己的话\n" + story.note, Modifier.fillMaxWidth().padding(16.dp))
        }
    }
    MemoryEntry(JournalIcons["Pencil"], if (story.note.isBlank()) "编辑标题 · 留一句给自己" else "编辑标题和留言") {
        deck.open(MemoryPage.EDIT, story = story.id)
    }
    if (lines.size < 128) MemoryEntry(Icons.Outlined.Add, "再连一句") {
        deck.open(MemoryPage.COMPARE, lines.first().key, story.id)
    }
    TextButton({ deck.open(MemoryPage.UNLINK, story = story.id) }) { Text("解除关联") }
}
