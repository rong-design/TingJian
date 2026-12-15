package cn.anran.aiassistant.direct.ui

import android.content.Context
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal val LocalMemorySource = staticCompositionLocalOf<(HistoryFocus) -> Unit> { {} }

/** A single query for all visible hearts and cards. Drop the hydrated rows as soon as the
 * last page stops observing. Neither the controller nor playback survives a generation change. */
internal class MemoryFeed private constructor(app: Context, val generation: Long) {
    val repo = MemoryRepository(app, generation)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val state: StateFlow<MemoryView?> = flow<MemoryView?> {
        emitAll(repo.changes(speakerScopeChanges(app)))
    }.retryWhen { _, _ ->
        emit(null)
        delay(1500)
        currentCoroutineContext().isActive && generation == app.getSharedPreferences("settings", 0).getLong("generation", 0)
    }.stateIn(scope, SharingStarted.WhileSubscribed(0L, 0L), null)

    companion object {
        private var previous: MemoryFeed? = null
        @Synchronized fun get(app: Context, g: Long): MemoryFeed {
            previous?.let {
                if (it.generation == g) return it
                it.scope.cancel()
            }
            return MemoryFeed(app, g).also { previous = it }
        }
    }
}

@Composable internal fun memoryFeed(): MemoryFeed {
    val app = LocalContext.current.applicationContext
    val g = app.getSharedPreferences("settings", 0).getLong("generation", 0)
    return remember(g, app) { MemoryFeed.get(app, g) }
}

internal enum class MemoryPage(val heading: String) {
    ALBUM("珍藏的声音"), MENU("这句珍藏"), PREFS("回顾偏好"), CUE("见面时提醒我"),
    NOTES("见面留言"), STORIES("全部后来"), STORY("后来"), NAME("为这句命名"),
    COMPARE("挑一句下文"), LINK("记下后来"), EDIT("编辑后来"), END("从这次对话里选"),
    REMOVE("取消珍藏"), UNLINK("解除关联"), RETIRE("不再提醒"), DELETE_CUE("删除留言"), HIDDEN("已收起的回顾")
}

internal data class MemoryRoute(
    val page: MemoryPage, val key: String = "", val story: String = "",
    val logical: String = "", val target: MemoryLine? = null,
) {
    // Kept only by the current Activity ViewModel. No plaintext drafts in Android saved-state bundles.
    val scroll = androidx.compose.foundation.ScrollState(0)
    val offsets = mutableStateMapOf<Int, Int>()
    val dirty = mutableStateOf(false)
    var name: MutableState<String>? = null
    var note: MutableState<String>? = null
    var art: MutableIntState? = null
    var retire: MutableState<Boolean>? = null
    var originalLine: MemoryLine? = null
    var originalCue: MemoryCue? = null
    var originalStory: MemoryStory? = null
    var originalLines: List<MemoryLine>? = null
}

internal class MemoryNavigation : androidx.lifecycle.ViewModel() {
    private var generation = Long.MIN_VALUE
    private var state = Stack()
    class Stack {
        val routes = mutableStateListOf<MemoryRoute>()
        var filter by mutableStateOf<String?>(null)
        var locating by mutableStateOf(false)
        var origin = 0
    }
    fun forGeneration(g: Long): Stack {
        if (g != generation) {
            generation = g
            state = Stack()
        }
        return state
    }
}

internal val LocalDeck = staticCompositionLocalOf<MemoryDeck?> { null }
internal val LocalMemoryRoute = staticCompositionLocalOf<MemoryRoute?> { null }

internal class MemoryDeck(
    val feed: MemoryFeed, val scope: CoroutineScope, private val context: Context,
    private val lifecycle: Lifecycle, val stack: MemoryNavigation.Stack, private val source: (HistoryFocus) -> Unit,
) {
    val routes get() = stack.routes
    var error by mutableStateOf("")
    var busy by mutableStateOf(false)
    var filter: String?
        get() = stack.filter
        set(value) {
            if (stack.filter != value) routes.lastOrNull()?.offsets?.clear()
            stack.filter = value
        }
    var playing by mutableStateOf<List<MemoryLine>>(emptyList())
    var playingStory by mutableStateOf<MemoryStory?>(null)
    private var job: Job? = null
    private var ticket: LocalPlaybackTicket? = null
    private val repo get() = feed.repo
    fun stop() {
        job?.cancel()
        ticket?.let { LocalPlayback.stopExcerpt(it) }
        ticket = null
        playing = emptyList()
        playingStory = null
    }
    fun back() { stop(); error = ""; if (routes.isNotEmpty()) routes.removeAt(routes.lastIndex) }
    fun close() { stop(); error = ""; routes.clear() }
    fun open(page: MemoryPage, key: String = "", story: String = "", logical: String = "", target: MemoryLine? = null) {
        stop()
        error = ""
        routes.add(MemoryRoute(page, key, story, logical, target))
    }

    fun change(view: MemoryView, after: MemoryBook, lines: List<MemoryLine> = emptyList(), done: () -> Unit = ::back) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                withContext(Dispatchers.IO) { repo.change(view.book, lines, after) }
                if (active()) done()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "未能保存。原话、人物或资料可能已变化，请重新打开核对。" }
            finally { busy = false }
        }
    }

    private fun active() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !OperationGate.busy &&
        context.getSharedPreferences("settings", 0).getLong("generation", 0) == feed.generation

    fun locate(line: MemoryLine, play: Boolean = false, story: MemoryStory? = null) {
        stop()
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { repo.verify(line, story) }
                if (isActive && active()) {
                    job = null
                    stack.locating = routes.isNotEmpty()
                    source(HistoryFocus(line.row.recordingId, line.row.id, verified = line.row,
                        verifiedGeneration = feed.generation, playNow = play))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "原话已变化，无法打开。请重新选择。" }
        }
    }

    fun play(lines: List<MemoryLine>, story: MemoryStory? = null) {
        stop()
        error = ""
        if (lines.isEmpty()) return
        if (!LocalPlayback.micQuiet()) {
            if (lines.size == 1) locate(lines.first(), play = true, story = story)
            else error = "请先暂停采集，再连续回听。"
            return
        }
        val request = LocalPlayback.request(context)
        val epoch = OperationGate.epoch.get()
        ticket = request
        playing = lines
        playingStory = story
        job = scope.launch {
            try {
                for (line in lines) {
                    val audio = HistoryAudioSelection(line.record, line.row.startSample, line.row.endSample, line.row)
                    val file = runInterruptible(Dispatchers.IO) {
                        check(OutputIsolation.broker.awaitStopped())
                        repo.verify(line, story)
                        checkedHistoryAudio(context, line.quote.logical, feed.generation, audio)
                    }
                    check(active() && LocalPlayback.current(context, request) && OperationGate.epoch.get() == epoch)
                    val finished = CompletableDeferred<Unit>()
                    LocalPlayback.play(context, file, request, label = "珍藏原音", sourceId = line.row.id,
                        recordingRange = audio.start until audio.end, recordingSamples = audio.recording.samples)
                    LocalPlayback.afterExcerpt(request) { finished.complete(Unit) }
                    LocalPlayback.state.first { it.sourceId != line.row.id }
                    // The player clears its visible state before notifying natural completion.
                    yield()
                    if (!finished.isCompleted) {
                        error = LocalPlayback.auditionFailure.value?.takeIf { it.sourceId == line.row.id }?.message.orEmpty()
                        break
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: cn.anran.aiassistant.direct.maintenance.OriginalCleared) { error = "原音已清理，文字仍可查看。" }
            catch (_: Exception) { error = "播放已停止。请核对原音、来源和播放设备。" }
            finally { if (ticket === request) stop() }
        }
    }
}

@Composable internal fun MemorySurface(content: @Composable (MemoryDeck, MemoryView) -> Unit) {
    val deck = LocalDeck.current ?: return
    val view by deck.feed.state.collectAsStateWithLifecycle()
    view?.let {
        content(deck, it)
        if (deck.routes.isEmpty() && deck.error.isNotEmpty()) Text(deck.error, color = MaterialTheme.colorScheme.error)
    }
}

@Composable internal fun MemoryHost(navigation: MemoryNavigation, page: Int, reading: Boolean,
                                     enabled: Boolean, content: @Composable () -> Unit) {
    val feed = memoryFeed()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val source by rememberUpdatedState(LocalMemorySource.current)
    val currentPage by rememberUpdatedState(page)
    val scope = rememberCoroutineScope()
    val stack = remember(feed, navigation) { navigation.forGeneration(feed.generation) }
    val deck = remember(feed, lifecycle, stack) {
        MemoryDeck(feed, scope, context, lifecycle, stack) {
            stack.origin = currentPage
            source(it)
        }
    }
    CompositionLocalProvider(LocalDeck provides deck) { content() }
    LaunchedEffect(page, reading, enabled) {
        if (stack.locating && !reading) {
            if (page != stack.origin) deck.close()
            stack.locating = false
        }
        if (!enabled || stack.locating || deck.routes.isEmpty()) deck.stop()
    }
    DisposableEffect(deck) { onDispose { deck.stop() } }
    if (!enabled || stack.locating || deck.routes.isEmpty() && deck.playing.isEmpty()) return
    val view by feed.state.collectAsStateWithLifecycle()
    val state by lifecycle.currentStateFlow.collectAsState()
    val current = view
    LaunchedEffect(state, current, deck.playing) {
        if (!state.isAtLeast(Lifecycle.State.STARTED) || current == null ||
            deck.playing.any { current.lines[it.key] != it } ||
            deck.playingStory?.let { it !in current.stories } == true) deck.stop()
    }
    if (current != null && deck.routes.isNotEmpty()) {
        CompositionLocalProvider(LocalMemoryRoute provides deck.routes.last()) {
            MemoryPanel(deck, current)
        }
    }
}
