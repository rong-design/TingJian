package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.HistoryAudioSelection
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.capture.LocalPlaybackTicket
import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.*
import cn.anran.aiassistant.direct.export.ConversationExportSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ConversationChapterPane(
    logical: String, generation: Long, sourceVersion: String, ordinals: Map<String, Int>, offsets: Map<String, Long>,
    onSource: (Utterance) -> Unit, onPlay: (HistoryAudioSelection, LocalPlaybackTicket) -> Unit,
    onInfo: () -> Unit, onExport: (ConversationExportSelection) -> Unit, onNotice: (String) -> Unit, onReady: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val jobs by remember(logical, generation) { store.summaries().observe(logical, generation) }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var reload by remember(logical, generation) { mutableIntStateOf(0) }
    var result by remember(logical, generation, sourceVersion, jobs, reload) { mutableStateOf<Result<ConversationChapterSnapshot>?>(null) }
    LaunchedEffect(logical, generation, sourceVersion, jobs, reload) {
        if (jobs == null) return@LaunchedEffect
        result = withContext(Dispatchers.IO) { runCatching { ConversationChapterRepository.load(context, logical) } }
    }
    var checking by remember(logical, generation) { mutableStateOf(false) }
    val latest = remember(jobs) { jobs.orEmpty().forOutput(PostMeetingSettings.CHAPTERS) }
    val snapshot = result?.getOrNull()
    SideEffect { onReady(result != null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(snapshot?.chapters?.takeIf { it.isNotEmpty() }?.let { "${it.size} 个章节" } ?: "章节",
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        WorkspaceActions(ConversationView.CHAPTERS, onInfo, snapshot?.chapters?.isNotEmpty() == true) {
            snapshot?.requestId?.let { onExport(ConversationExportSelection.Chapters(it)) }
        }
    }
    HorizontalDivider()
    if (jobs != null) PostMeetingAction(logical, generation, PostMeetingSettings.CHAPTERS, "章节", latest,
        onNotice, empty = snapshot?.chapters?.isEmpty() == true,
        allowGeneration = snapshot?.let { it.chapters.isEmpty() || it.newerSummary || it.state == ChapterReadState.HISTORICAL } == true,
        onLocalReady = { reload++ })
    when {
        result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        snapshot == null -> Text("暂时无法读取章节")
        snapshot.chapters.isEmpty() -> Unit
        else -> {
            if (latest?.id != snapshot.jobId) PartialAnalysisNotice(jobs?.firstOrNull { it.id == snapshot.jobId })
            if (snapshot.state == ChapterReadState.HISTORICAL) Text("历史章节 · 原话依据需核对", style = MaterialTheme.typography.labelMedium)
            for (chapter in snapshot.chapters) {
                val anchor = chapter.anchor
                val time = anchor?.position?.let { position ->
                    offsets[position.recordingId]?.let { offset ->
                        val clock = recordingTime((offset + position.startSample) / 16000)
                        if (ordinals.size > 1) "段 ${ordinals[position.recordingId] ?: "—"} · $clock" else clock
                    }
                }
                Column(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = !checking && chapter.playbackAvailable, onClick = {
                            val ticket = LocalPlayback.request(context)
                            checking = true
                            scope.launch {
                                try {
                                    val proof = withContext(Dispatchers.IO) {
                                        runCatching { ConversationChapterRepository.selectPlayback(context, snapshot, chapter.id) }.getOrNull()
                                    }
                                    if (proof == null) onNotice("原音已变化或不可回听")
                                    else if (LocalPlayback.current(context, ticket)) onPlay(HistoryAudioSelection.chapter(proof), ticket)
                                    else onNotice("播放设备或请求已变化，请重新选择播放")
                                } finally { checking = false }
                            }
                        }) { Icon(Icons.Outlined.PlayArrow, "播放章节原音", Modifier.size(19.dp)); Text(time ?: "未定位") }
                        Text(chapter.title, modifier = Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    }
                    chapter.points.forEach { Text(it, style = MaterialTheme.typography.bodyLarge) }
                    if (anchor != null) TextButton(enabled = !checking, onClick = {
                        checking = true
                        scope.launch {
                            try {
                                val source = withContext(Dispatchers.IO) {
                                    runCatching { ConversationChapterRepository.source(context, snapshot, chapter.id) }.getOrNull()
                                }
                                if (source == null) onNotice("原话已变化，请重新打开章节核对") else onSource(source.turn)
                            } finally { checking = false }
                        }
                    }) { Icon(Icons.Outlined.History, null, Modifier.size(17.dp)); Text("定位转写") }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

