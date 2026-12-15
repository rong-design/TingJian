package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import cn.anran.aiassistant.direct.identity.ReadingSpeakerOption

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.anran.aiassistant.direct.identity.ReadingSpeakerKey
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only transform the new list. Never hold a second recording view, or replay motion while typing. */
@Composable
internal fun readingMotion(view: ConversationView, speaker: ReadingSpeakerKey?, context: String?): Modifier {
    val target = Triple(view, speaker, context)
    var previous by remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }
    val state by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val reduced = LocalReducedMotion.current || !android.animation.ValueAnimator.areAnimatorsEnabled() ||
        !state.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(target, reduced) {
        val changed = previous != target
        previous = target
        if (changed && !reduced) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(250))
        } else progress.snapTo(1f)
    }
    return Modifier.graphicsLayer {
        val value = if (reduced) 1f else progress.value
        alpha = .64f + .36f * value
        translationY = 7.dp.toPx() * (1f - value)
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun TranscriptParagraph(
    row: Utterance, speaker: ReadingSpeaker, time: String, focused: Boolean, search: String,
    sampleAvailable: Boolean, onCorrect: () -> Unit, onSample: () -> Unit, onPlay: () -> Unit,
    onEdit: () -> Unit, onContext: (() -> Unit)?, onRevisions: () -> Unit, onTask: () -> Unit,
    onOnly: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val editable = row.final && !row.hidden
    val allowTask = cn.anran.aiassistant.direct.domain.taskSourceAvailable(row)
    val query = search.trim()
    val marked = remember(row.displayText, query, colors.primaryContainer, colors.onPrimaryContainer) {
        buildAnnotatedString {
            append(row.displayText)
            if (query.isNotEmpty()) {
                var pos = 0
                while (pos < row.displayText.length) {
                    val match = row.displayText.indexOf(query, pos, ignoreCase = true)
                    if (match < 0) break
                    pos = match + query.length
                    addStyle(SpanStyle(background = colors.primaryContainer, color = colors.onPrimaryContainer), match, pos)
                }
            }
        }
    }
    var more by remember(row) { mutableStateOf(false) }
    val playLabel = if (TranscriptReducer.hasAudioAnchor(row)) "播放本段原音" else "查看原音状态"
    Surface(color = if (focused) colors.primaryContainer.copy(alpha = .6f) else Color.Transparent) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), verticalArrangement = Arrangement.Center,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                        .clickable(enabled = editable, role = Role.Button, onClickLabel = "纠正这段的发言人", onClick = onCorrect),
                        contentAlignment = Alignment.CenterStart) {
                        Surface(shape = RoundedCornerShape(50),
                            color = if (speaker.identity != null) colors.primaryContainer else colors.surfaceVariant,
                            contentColor = if (speaker.identity != null) colors.onPrimaryContainer else colors.onSurfaceVariant) {
                            Text("• " + speaker.name.ifBlank { "未标注" }, style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp))
                        }
                    }
                    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                        .clickable(role = Role.Button, onClickLabel = playLabel, onClick = onPlay),
                        contentAlignment = Alignment.Center) {
                        Text(time, style = TimeTypography, color = colors.onSurfaceVariant)
                    }
                    if (sampleAvailable) SampleEnrollmentButton(onSample)
                    if (editable && (row.overrideText != null || row.revision > 1)) {
                        IconButton(onClick = onRevisions) {
                            Icon(Icons.Outlined.EditNote, "查看本段修订", Modifier.size(18.dp), tint = colors.primary)
                        }
                    }
                    // Append the contextual action without moving or squeezing the first three controls.
                    if (onContext != null) TextButton(onContext, contentPadding = PaddingValues(horizontal = 2.dp)) {
                        Text("上下文", style = MaterialTheme.typography.labelMedium)
                        Icon(Icons.Outlined.NorthEast, null, Modifier.size(13.dp))
                    }
                }
                if (editable) MemoryHeart(row)
                if (editable) IconButton(onClick = { more = true }) {
                    Icon(Icons.Outlined.MoreHoriz, "这句话的更多操作", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                }
            }
            Text(marked, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                    .combinedClickable(role = Role.Button, onClickLabel = playLabel,
                        onLongClickLabel = "修改这段文字".takeIf { editable },
                        onLongClick = onEdit.takeIf { editable }, onClick = onPlay)
                    .padding(bottom = 12.dp))
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
    if (more) WorkbenchBottomPanel("这句话", onClose = { more = false }) {
        Text(row.displayText, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { more = false; onPlay() }, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.PlayArrow, null); Text("回听片段")
            }
            if (editable) MemoryHeart(row)
        }
        if (allowTask) DropdownMenuItem(text = { Text("记为任务") }, onClick = { more = false; onTask() },
            leadingIcon = { Icon(Icons.Outlined.TaskAlt, null) })
        DropdownMenuItem(text = { Text("纠正发言人") }, onClick = { more = false; onCorrect() },
            leadingIcon = { Icon(Icons.Outlined.PersonOutline, null) })
        if (sampleAvailable) DropdownMenuItem(text = { Text("选为样本") }, onClick = { more = false; onSample() },
            leadingIcon = { Icon(Icons.Outlined.Mic, null) })
        DropdownMenuItem(text = { Text("修改文字") }, onClick = { more = false; onEdit() },
            leadingIcon = { Icon(Icons.Outlined.Edit, null) })
        DropdownMenuItem(text = { Text("本段修订记录") }, onClick = { more = false; onRevisions() },
            leadingIcon = { Icon(Icons.Outlined.History, null) })
        if (onOnly != null) DropdownMenuItem(text = { Text("只看" + speaker.name + "的发言") },
            onClick = { more = false; onOnly() }, leadingIcon = { Icon(Icons.Outlined.FilterList, null) })
    }
}

@Composable
internal fun TranscriptToolbar(
    speakers: List<ReadingSpeakerOption>, selected: ReadingSpeakerOption?, total: Int, count: Int,
    searching: Boolean, query: String, context: Boolean, onContextBack: () -> Unit, onShowAll: () -> Unit,
    onSearch: (Boolean) -> Unit, onQuery: (String) -> Unit, onSelect: (ReadingSpeaker?) -> Unit,
    onRevisions: () -> Unit, onInsights: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val labels = remember(speakers) { speakerMenuLabels(speakers) }
    val name = selected?.let { labels[it.speaker.key] }
    val colors = MaterialTheme.colorScheme
    val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 360 ||
        androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.25f
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            context -> {
                TextButton(onContextBack, Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
                    Text(if (query.isNotBlank()) "返回搜索结果" else "返回「${name ?: "筛选结果"}」",
                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onShowAll) { Text("查看全部") }
            }
            searching -> {
                val focus = remember { FocusRequester() }
                OutlinedTextField(query, onQuery, Modifier.weight(1f).focusRequester(focus),
                    placeholder = { Text(name?.let { "搜索${it}的发言" } ?: "搜索本次转写", maxLines = 1) },
                    trailingIcon = {
                        if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) {
                            Icon(Icons.Outlined.Close, "清空搜索")
                        }
                    }, singleLine = true)
                LaunchedEffect(focus) { focus.requestFocus() }
                Text(" $count 段", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                TextButton(onClick = { onSearch(false) }) { Text("取消") }
            }
            else -> {
                TextButton(onClick = { expanded = true }, modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(0.dp)) {
                    Text(name ?: "全部发言人", Modifier.weight(1f, fill = false),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (name == null) colors.onSurface else colors.primary)
                    Icon(Icons.Outlined.ExpandMore, "筛选发言人", Modifier.size(16.dp))
                }
                Text("$count 段", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
                if (selected != null && !narrow) IconButton(onClick = { onSelect(null) }) {
                    Icon(Icons.Outlined.Cancel, "取消发言人筛选", Modifier.size(18.dp))
                }
                IconButton(onClick = { onSearch(true) }) { Icon(Icons.Outlined.Search, "搜索转写", Modifier.size(20.dp)) }
                if (narrow) {
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreHoriz, "修订与提示") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem({ Text("文字修订记录") }, { menu = false; onRevisions() })
                            DropdownMenuItem({ Text("当时提醒与实时重点") }, { menu = false; onInsights() })
                        }
                    }
                } else {
                    IconButton(onClick = onRevisions) { Icon(Icons.Outlined.History, "本次对话的文字修订记录", Modifier.size(20.dp)) }
                    IconButton(onClick = onInsights) { Icon(Icons.Outlined.NotificationsNone, "当时提醒与实时重点", Modifier.size(20.dp)) }
                }
            }
        }
    }
    if (expanded) {
        AlertDialog(onDismissRequest = { expanded = false }, title = { Text("筛选发言人") }, text = {
            val initial = speakers.indexOfFirst { it.speaker.key == selected?.speaker?.key } + 1
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), state = rememberLazyListState(initial)) {
                item { SpeakerChoice("全部发言人", total, selected == null) { expanded = false; onSelect(null) } }
                items(speakers) { option ->
                    SpeakerChoice(labels.getValue(option.speaker.key), option.segmentCount,
                        selected?.speaker?.key == option.speaker.key) { expanded = false; onSelect(option.speaker) }
                }
            }
        }, confirmButton = { TextButton(onClick = { expanded = false }) { Text("取消") } })
    }
}

@Composable
private fun SpeakerChoice(name: String, count: Int, chosen: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, Modifier.weight(1f), color = if (chosen) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
        Text("$count 段", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (chosen) Icon(Icons.Outlined.Check, "已选择", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable internal fun ConversationRevisionDialog(logical:String,store:LocalStore,onDismiss:()->Unit){
 var snapshot by remember(logical){mutableStateOf<Long?>(null)}
 LaunchedEffect(logical){snapshot=withContext(Dispatchers.IO){store.business().revisionSnapshot(logical)}}
 AlertDialog(onDismissRequest=onDismiss,title={Text("文字修订记录")},text={
  val cap=snapshot
  if(cap==null)Text("正在读取") else key(logical,cap){
   val revisions by remember(logical,cap){store.business().conversationRevisions(logical,cap)}.collectAsState(initial=null)
   val rows=revisions
   if(rows==null)Text("正在读取") else if(rows.isEmpty())Text("暂无文字修订记录")
   else LazyColumn(Modifier.fillMaxWidth().heightIn(max=500.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
    items(rows,key={it.id}){entry->
     Text(java.text.DateFormat.getTimeInstance().format(java.util.Date(entry.startedAt))+" 录音 · "+revisionPosition(entry)+" · 修订 "+entry.revision+" · "+revisionSource(entry.actor),style=MaterialTheme.typography.labelSmall)
     Text(entry.text);HorizontalDivider()
    }
   }
  }
 },confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
}

internal fun revisionPosition(entry:ConversationRevision):String{
 if(!TranscriptReducer.hasAudioAnchor(entry.utteranceId,entry.epoch,entry.startSample,entry.endSample) ||
  (entry.sealedSamples!=null && entry.endSample>entry.sealedSamples))return "时间未定位"
 val from=recordingTime(entry.startSample/16000)
 return if(entry.utteranceId.startsWith("backfill:")&&entry.utteranceId.endsWith(":aggregate"))
  "$from–${recordingTime(entry.endSample/16000)}（音频范围）" else from
}

internal fun revisionSource(actor:String)=when(actor){
 "HUMAN"->"人工更正"
 "CLOUD_ASR","CLOUD_ASR_WAKE"->"实时转写"
 "BACKFILL_ASR","BACKFILL_UNCOVERED"->"会后补转写"
 "BACKFILL_CONFLICT"->"会后转写冲突"
 "BACKFILL_PRESERVED_SPLIT","BACKFILL_SUPERSEDED_SPLIT"->"保留已定位分段"
 cn.anran.aiassistant.direct.cloud.MixedLanguageFinal.FILE_RETAINED_ENGLISH_ACTOR->"保留实时英文"
 "ASSISTANT_PLAYBACK_ECHO"->"助手播报回声"
 else->"其他修订"
}

@Composable internal fun SampleEnrollmentButton(onSample:()->Unit){
 val colors=MaterialTheme.colorScheme
 TextButton(onClick=onSample,contentPadding=PaddingValues(0.dp)){
      Surface(shape=RoundedCornerShape(50),color=colors.primaryContainer,contentColor=colors.onPrimaryContainer){
       Row(Modifier.padding(horizontal=8.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically){
        Icon(Icons.Outlined.Mic,null,Modifier.size(15.dp));Spacer(Modifier.width(3.dp));Text("选为样本",style=MaterialTheme.typography.labelMedium)
       }
      }
     }
}
