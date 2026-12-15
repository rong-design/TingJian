package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.identity.SessionParticipants
import kotlinx.coroutines.*

@Composable internal fun MemoryPanel(deck: MemoryDeck, view: MemoryView) {
    val route = deck.routes.last()
    var dirty by route.dirty
    var discard by remember(route) { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(action: () -> Unit) {
        if (!deck.busy) {
            if (dirty) discard = action else action()
        }
    }
    WorkbenchBottomPanel(title = if (route.page == MemoryPage.ALBUM && route.logical.isNotEmpty())
        "选上次说过的话" else route.page.heading,
        onClose = deck::close,
        beforeClose = {
            if (!deck.busy && dirty) discard = deck::close
            !deck.busy && !dirty
        },
        onBack = if (deck.routes.size > 1 || dirty) ({ leave(deck::back) }) else null) {
        key(route) {
            if (deck.error.isNotBlank()) Text(deck.error, color = MaterialTheme.colorScheme.error)
            if (deck.busy) Text("正在保存…")
            val book = view.book
            val line = view.lines[route.key]
            val story = view.stories.firstOrNull { it.id == route.story }
            when (route.page) {
                MemoryPage.ALBUM -> MemoryAlbum(deck, view, route)
                MemoryPage.PREFS -> RecallOptions(deck, view, false)
                MemoryPage.MENU -> if (line == null) Unavailable() else {
                    MemoryQuoteCard(deck, view, line, more = false)
                    MemoryEntry(JournalIcons["Pencil"], "为这句命名") { deck.open(MemoryPage.NAME, line.key) }
                    val home = view.featured?.key == line.key
                    MemoryEntry(Icons.Outlined.Home, if (home) "从首页隐藏" else "设为首页回顾") {
                        deck.change(view, book.copy(prefs = view.prefs.copy(
                            featured = if (home) "" else line.key,
                            featuredPerson = if (home) "" else line.person.orEmpty())), listOf(line))
                    }
                    if (!view.prefs.show) Text("主动展示已关闭，可在回顾偏好里开启。", fontSize = 13.sp)
                    val id = line.person
                    if (id != null) {
                        if (id != SessionParticipants.self(LocalContext.current)) {
                            MemoryEntry(Icons.Outlined.BookmarkBorder, "下次见面提醒我") {
                                deck.open(MemoryPage.CUE, line.key)
                            }
                            if (view.cues[id]?.quote == line.key) MemoryEntry(Icons.Outlined.VisibilityOff, "不再提醒") {
                                deck.open(MemoryPage.RETIRE, id)
                            }
                        }
                        if (line.record.endedAt != null) MemoryEntry(Icons.Outlined.AutoStories, "记下后来") {
                            deck.open(MemoryPage.COMPARE, line.key)
                        }
                    } else Text("确认发言人后可连接两次对话、设置见面留言。", fontSize = 13.sp)
                    MemoryEntry(JournalIcons["Heart"], "取消珍藏") { deck.open(MemoryPage.REMOVE, line.key) }
                }
                MemoryPage.NAME, MemoryPage.CUE -> if (line == null) Unavailable() else {
                    val naming = route.page == MemoryPage.NAME
                    val person = line.person
                    val previous = book.cues[person]
                    val initial = if (naming) line.quote.title else previous?.takeIf { it.quote == line.key }?.note.orEmpty()
                    if (!naming && person == null) Unavailable() else {
                        if (route.originalLine == null) {
                            route.originalLine = line
                            route.originalCue = previous
                        }
                        if (route.originalLine != line || (!naming && route.originalCue != previous)) Unavailable()
                        else {
                            if (!naming && previous != null && previous.quote != line.key)
                                Text("已给${line.name}留过一句话。保存将替换原来的提醒和留言，原珍藏保留。")
                            Text(line.row.displayText)
                            var draft by remember(route) { route.name ?: mutableStateOf(initial).also { route.name = it } }
                            MemoryInput(if (naming) "这句话的名字" else "给下次见面的自己留句话", draft, if (naming) 120 else 2000) {
                                draft = it
                                dirty = it != initial
                            }
                            Button({
                                val after = if (naming) book.copy(quotes = book.quotes +
                                    (line.key to line.quote.copy(title = draft.trim()))) else {
                                    val cue = MemoryCue(requireNotNull(person), line.key, draft.trim())
                                    book.copy(cues = book.cues + (cue.person to cue))
                                }
                                deck.change(view, after, listOf(line))
                            }, enabled = !deck.busy) { Text(if (!naming && previous != null && previous.quote != line.key) "确认替换" else "保存") }
                        }
                    }
                }
                MemoryPage.REMOVE -> if (route.key !in book.quotes) Unavailable() else {
                    Text("首页和相关提醒将收起，关联的「后来」会隐藏。个人留言保留，可重新珍藏或单独解除。原话和整场收藏不变。")
                    Button({ deck.change(view, book.release(route.key), listOfNotNull(line)) {
                        deck.back()
                        if (deck.routes.lastOrNull()?.page == MemoryPage.MENU) deck.back()
                    } }, enabled = !deck.busy) { Text("取消这句珍藏") }
                }
                MemoryPage.NOTES -> MemoryNotes(deck,view)
                MemoryPage.RETIRE, MemoryPage.DELETE_CUE -> {
                    val cue = book.cues[route.key]
                    val shown = remember { cue }
                    val remove = route.page == MemoryPage.DELETE_CUE
                    if (cue == null || cue != shown) Unavailable() else {
                        Text(if (remove) "删除这条见面留言及其提醒？珍藏和原话保留。" else "此后见面时不再提示，保留留言和珍藏。仍可在回顾偏好中重新开启。")
                        Button({
                            val after = if (remove) book.cues - cue.person else book.cues + (cue.person to cue.copy(active = false))
                            deck.change(view, book.copy(cues = after))
                        }, enabled = !deck.busy) { Text(if (remove) "删除留言" else "不再提醒") }
                    }
                }
                MemoryPage.STORIES -> {
                    MemorySlice(view.stories) { s ->
                        val first = view.lines.getValue(s.quotes.first())
                        MemoryEntry(Icons.Outlined.AutoStories, s.title.ifBlank { "和${first.name}的后来" },
                            "${s.quotes.size} 段原话") { deck.open(MemoryPage.STORY, story = s.id) }
                    }
                    if (view.stories.isEmpty()) Text("从同一个人两次对话里的珍藏开始，亲手为它们记下后来。")
                    MemoryEntry(JournalIcons["Heart"], "挑一句珍藏") { deck.filter = null; deck.open(MemoryPage.ALBUM) }
                    MemoryEntry(Icons.Outlined.VisibilityOff, "已收起的回顾") { deck.open(MemoryPage.HIDDEN) }
                }
                MemoryPage.HIDDEN -> {
                    val hidden = book.stories.values.filter { it !in view.stories }
                    if (hidden.isEmpty() && book.quotes.values.none { it.active && it.key !in view.lines }) Text("没有已收起的回顾。")
                    MemorySlice(hidden) { s ->
                        Text("人物、原话、时间或珍藏状态已变化。回顾暂时收起。")
                        Text(s.title.ifBlank { "后来" })
                        if (s.note.isNotBlank()) Text(s.note)
                        if (s.quotes.all { view.resolved[it]?.person == s.person }) {
                            s.quotes.mapNotNull(view.resolved::get).filterNot { it.quote.active }.forEach {
                                RestoreQuote(deck, view, it)
                            }
                        }
                        TextButton({ deck.open(MemoryPage.UNLINK, story = s.id) }) { Text("解除这段关联") }
                    }
                    MemorySlice(book.quotes.values.filter { it.active && it.key !in view.lines }) { quote ->
                        Text("原话已失效 · ${memoryTime(quote.created)} 珍藏")
                        TextButton({ deck.open(MemoryPage.REMOVE, quote.key) }) { Text("取消珍藏") }
                    }
                }
                MemoryPage.UNLINK -> {
                    val shown = remember { book.stories[route.story] }
                    if (shown == null || shown != book.stories[route.story]) Unavailable() else {
                        Text("解除会移除这一段「后来」的标题和给自己的留言。原话、珍藏和其他关联不变。")
                        Button({ deck.change(view, book.copy(stories = book.stories - route.story)) {
                            deck.back()
                            if (deck.routes.lastOrNull()?.page == MemoryPage.STORY) deck.back()
                        } }, enabled = !deck.busy) { Text("解除关联") }
                    }
                }
                MemoryPage.STORY -> if (story != null) MemoryStoryPage(deck, view, story) else Unavailable()
                MemoryPage.EDIT, MemoryPage.LINK -> MemoryStoryForm(deck, view, route) { dirty = it }
                MemoryPage.COMPARE, MemoryPage.END -> MemoryCandidates(deck, view, route)
            }
        }
    }
    discard?.let { action ->
        AlertDialog(onDismissRequest = { discard = null }, title = { Text("放弃未保存的修改？") },
            confirmButton = { TextButton({ discard = null; action() }) { Text("放弃修改") } },
            dismissButton = { TextButton({ discard = null }) { Text("继续编辑") } })
    }
}

@Composable internal fun MemoryInput(label: String, text: String, limit: Int, change: (String) -> Unit) {
    OutlinedTextField(text, { change(it.replace("\u0000", "").take(limit)) },
        Modifier.fillMaxWidth().padding(vertical = 8.dp), label = { Text(label) }, maxLines = 6)
}

@Composable internal fun Unavailable() {
    Text("原话、人物或授权已变化，请返回核对。")
}

@Composable internal fun <T> MemorySlice(data: List<T>, block: @Composable (T) -> Unit) {
    val offsets = LocalMemoryRoute.current?.offsets ?: remember { mutableStateMapOf<Int,Int>() }
    val slot = currentCompositeKeyHash
    val from = offsets[slot] ?: 0
    val page = from.coerceAtMost((data.size - 1).coerceAtLeast(0) / 12 * 12)
    data.drop(page).take(12).forEach { block(it) }
    if (data.size > 12) Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton({ offsets[slot] = page - 12 }, enabled = page > 0) { Text("上一页") }
        Text("${page / 12 + 1} / ${(data.size + 11) / 12}")
        TextButton({ offsets[slot] = page + 12 }, enabled = page + 12 < data.size) { Text("下一页") }
    }
}

@Composable private fun RestoreQuote(deck: MemoryDeck, view: MemoryView, line: MemoryLine) {
    Text(memoryTime(line.time) + " · " + line.row.displayText)
    TextButton({ deck.change(view, view.book.save(line.quote.copy(active = true)), listOf(line)) {} }) {
        Text("重新珍藏这句")
    }
}

@Composable private fun MemoryAlbum(deck: MemoryDeck, view: MemoryView, route: MemoryRoute) {
    val forEnd = route.logical.isNotEmpty()
    val entries = view.lines.values.filter { !forEnd || it.person != null && it.quote.logical != route.logical }
        .sortedByDescending { it.time }
    val people = entries.filter { it.person != null }.distinctBy { it.person }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(deck.filter == null, { deck.filter = null }, { Text("全部") })
        people.forEach { line -> FilterChip(deck.filter == line.person, { deck.filter = line.person }, { Text(line.name) }) }
        if (!forEnd) IconButton({ deck.open(MemoryPage.PREFS) }) { Icon(JournalIcons["SlidersHorizontal"], "回顾偏好") }
    }
    val visible = entries.filter { deck.filter == null || it.person == deck.filter }
    if (visible.isEmpty()) Text(if (forEnd) "先在另一次对话里珍藏一句已确认发言人的原话。" else "在原话旁点爱心，就能把声音留在这里。")
    key(deck.filter) {
        MemorySlice(visible) { line ->
            MemoryQuoteCard(deck, view, line, more = !forEnd)
            if (forEnd) TextButton({ deck.open(MemoryPage.COMPARE, line.key, logical = route.logical) }) { Text("选这次的下文") }
            HorizontalDivider()
        }
    }
}


@Composable internal fun MemoryNotes(deck: MemoryDeck, view: MemoryView) {
    val book = view.book
    MemoryEntry(JournalIcons["Heart"], "从珍藏中选择") {
        deck.filter=null
        deck.open(MemoryPage.ALBUM)
    }
    if (book.cues.isEmpty()) Text("还没有见面留言。在一句已确认发言人的珍藏里选择「下次见面提醒我」。")
    MemorySlice(book.cues.values.toList()) { cue ->
        val source = view.resolved[cue.quote]?.takeIf { it.person == cue.person }
        Text(source?.name ?: "人物或原话已变化，提醒已收起")
        Text(cue.note.ifBlank { "未写留言" })
        if (source != null) {
            if (source.quote.active) {
                MemoryEntry(JournalIcons["Pencil"], if (cue.active) "修改留言" else "重新提醒") {
                    deck.open(MemoryPage.CUE, cue.quote)
                }
                if (cue.active) MemoryEntry(Icons.Outlined.VisibilityOff, "不再提醒") {
                    deck.open(MemoryPage.RETIRE, cue.person)
                }
            } else RestoreQuote(deck, view, source)
        }
        TextButton({ deck.open(MemoryPage.DELETE_CUE, cue.person) }) { Text("删除留言") }
        HorizontalDivider()
    }
}
