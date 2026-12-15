package cn.anran.aiassistant.direct.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdded
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Success is scoped to this wave writer. Changing tabs never changes the target to a historical row. */
internal data class MomentNotice(val text:String,val saved:Boolean)

@Composable internal fun MarkMeetingMoment(state:CaptureView,generation:Long,enabled:Boolean,
                                          notice:MutableState<MomentNotice?>){
    val app=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    val logical=state.logicalId
    val recording=state.sessionId
    var busy by remember(generation,logical,recording){mutableStateOf(false)}
    val saved=notice.value?.saved==true
    IconButton(enabled=enabled&&!busy&&!saved&&state.bookmarkReady(),onClick={
        if(busy||notice.value?.saved==true||logical==null||recording==null)return@IconButton
        val current=CaptureStatus.state.value
        if(!current.bookmarkReady()||current.sessionId!=recording||current.logicalId!=logical){
            notice.value=MomentNotice("录音已切换，请重新标记",false)
            return@IconButton
        }
        busy=true
        scope.launch {
            try {
                val (_,anchor)=MeetingBookmarks.mark(app,logical,recording,generation)
                val sample=(current.conversationSamples-current.capturedSamples).coerceAtLeast(0)+anchor.sample
                notice.value=MomentNotice("已标记 "+recordingTime(sample/16000),true)
            }catch(e:CancellationException){throw e}
            catch(_:Exception){notice.value=MomentNotice("标记未保存，请重试",false)}
            finally{busy=false}
        }
    },modifier=Modifier.width(51.dp).heightIn(min=48.dp)){
        if(busy)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
        else Icon(if(saved)Icons.Outlined.BookmarkAdded else Icons.Outlined.BookmarkBorder,
            when{saved->notice.value?.text;enabled&&state.bookmarkReady()->"标记当前录音";else->"录音未写入，暂不可标记"},
            Modifier.size(22.dp),tint=if(saved||enabled&&state.bookmarkReady())MaterialTheme.colorScheme.primary else LocalContentColor.current)
    }
}

@Composable internal fun LiveBookmarks(logical:String,generation:Long,segments:List<Recording>,paused:Boolean,inlineList:Boolean=false,onPlay:()->Unit){
    val app=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var error by remember(logical,generation){mutableStateOf<String?>(null)}
    HistoryBookmarks(logical,generation,segments,allowPlay=paused,inlineList=inlineList){audio->
        scope.launch{
            try{
                val ticket=LocalPlayback.request(app)
                val file=withContext(Dispatchers.IO){
                    check(OutputIsolation.broker.awaitStopped())
                    checkedHistoryAudio(app,logical,generation,audio)
                }
                val current=CaptureStatus.state.value
                check(current.pausedEndLogical==logical && AudioRecoveries.generation(app)==generation)
                check(HistoryPlaybackPolicy.canStart(HistoryPlayStage.WAIT_PAUSE,current.mode,current.inputRecovering,CaptureStatus.owner.get()==null))
                val offset=conversationSampleOffsets(segments.map{it.id to it.samples})[audio.recording.id]
                LocalPlayback.play(app,file,ticket,recordingRange=audio.start until audio.end,recordingSamples=audio.recording.samples,
                    label="标记原音",timelineStartSample=offset?.plus(audio.start))
                onPlay()
            }catch(e:CancellationException){throw e}
            catch(_:Exception){error="无法回听，请确认录音已暂停、原音仍可用。"}
        }
    }
    error?.let{message->AlertDialog(onDismissRequest={error=null},text={Text(message)},confirmButton={TextButton(onClick={error=null}){Text("知道了")}})}
}

@Composable internal fun HistoryBookmarks(logical: String, generation: Long, segments: List<Recording>,
                                          allowPlay:Boolean=true,inlineList:Boolean=false,play: (HistoryAudioSelection) -> Unit) {
    val context = LocalContext.current
    val rows by remember(logical, generation) { LocalStore.get(context).bookmarks().observe(logical) }.collectAsStateWithLifecycle(emptyList())
    var listOpen by rememberSaveable(logical, generation) { mutableStateOf(false) }
    var selected by rememberSaveable(logical, generation) { mutableStateOf<String?>(null) }
    if (rows.isEmpty()) {
        if(inlineList) Text("尚未标记，点击顶部书签记录当前原音位置。")
        return
    }
    if(inlineList){
        val starts=remember(segments){conversationSampleOffsets(segments.map{it.id to it.samples})}
        for(row in rows){
            val label=starts[row.recordingId]?.let{recordingTime((it+row.sample)/16000)}?:"录音位置待核对"
            TextButton(onClick={selected=row.id}){Text(label+if(row.photo)" · 附照片" else " · 查看或添加照片")}
        }
    } else TextButton(onClick = { listOpen = true }) { Text("标记 " + rows.size) }
    if (listOpen && selected == null) AlertDialog(onDismissRequest = { listOpen = false },
        title = { Text("录音标记") }, text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                for (row in rows) {
                    val i = segments.indexOfFirst { it.id == row.recordingId }
                    val label = if (i >= 0) recordingTime((segments.take(i).sumOf { it.samples } + row.sample) / 16_000) else "录音位置待核对"
                    TextButton(onClick = { selected = row.id }) { Text(label + if (row.photo) " · 附照片" else "") }
                }
            }
        }, confirmButton = { TextButton(onClick = { listOpen = false }) { Text("关闭") } })
    rows.find { it.id == selected }?.let { row ->
        val audio = segments.find { it.id == row.recordingId }?.let { MeetingBookmarks.replay(row, it) }
        BookmarkDialog(row, logical, generation, onClose = { selected = null }, requirePause=!allowPlay,
            onPlay = audio?.takeIf{allowPlay}?.let { { selected = null; listOpen = false; play(it) } })
    }
}

@Composable internal fun BookmarkDialog(row: BookmarkSummary, logical: String, generation: Long,
                                       onClose: () -> Unit, requirePause:Boolean=false, onPlay: (() -> Unit)? = null) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember(row.id) { mutableStateOf(false) }
    var message by remember(row.id) { mutableStateOf<String?>(null) }
    var bitmap by remember(row.id) { mutableStateOf<Bitmap?>(null) }
    val candidates = remember(row.candidates) { MeetingBookmarks.terms(row.candidates) }
    val chosen = remember(row.selected) { MeetingBookmarks.terms(row.selected) }
    val capture by CaptureStatus.state.collectAsStateWithLifecycle()
    fun action(work: () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try { message = withContext(BookmarkPhoto.dispatcher) { work() } }
            catch (e: CancellationException) { throw e }
            catch (_: OutOfMemoryError) { message = "可用内存不足，请稍后再处理照片。" }
            catch (e: Exception) { message = "本机处理未完成，可稍后重试。" }
            finally { busy = false }
        }
    }
    fun recognize(): String {
        val result = BookmarkPhoto.recognize(context, row.id, logical, generation)
        return if (result.isEmpty()) "照片已保存，未提取到可选术语。" else "本机识别完成。"
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) action {
            BookmarkPhoto.attach(context, uri, row.id, logical, generation)
            "照片已保存在本机。"
        }
    }
    LaunchedEffect(row.id, row.photo) {
        if (row.photo) bitmap = withContext(BookmarkPhoto.dispatcher) {
            runCatching { BookmarkPhoto.load(context, row.id, logical, generation) }.getOrNull()
        }
    }
    AlertDialog(onDismissRequest = onClose, title = { Text("已记住这里") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Text("本段原音 " + recordingTime(row.sample / 16_000))
            if(requirePause)Text("暂停录音后可回听。",style=MaterialTheme.typography.bodySmall)
            bitmap?.let { Image(it.asImageBitmap(), "标记所附照片", Modifier.fillMaxWidth().heightIn(max = 220.dp)) }
            if (!row.photo) TextButton(enabled = !busy, onClick = { picker.launch("image/*") }) { Text("添加白板或投影照片") }
            if (row.photo && candidates.isEmpty()) TextButton(enabled = !busy, onClick = { action { recognize() } }) { Text("识别照片文字") }
            if (chosen.isNotEmpty()) Text("本场术语 · " + chosen.joinToString("、"))
            if (capture.mode == "ACTIVE" && capture.logicalId == logical && candidates.any { it !in chosen }) {
                Text("选择要加入本场的术语", style = MaterialTheme.typography.labelMedium)
                candidates.filterNot { it in chosen }.forEach { term ->
                    TextButton(enabled = !busy, onClick = { action {
                        MeetingBookmarks.choose(context, generation, logical, row.id, term)
                        "已加入本场术语"
                    } }) { Text(term) }
                }
            }
            if (busy) Text("正在本机处理…")
            message?.let { Text(it) }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
        dismissButton = { onPlay?.let { TextButton(onClick = it) { Text("回听原音") } } })
}
