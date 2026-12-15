package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.HistoryPlaybackPolicy
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import cn.anran.aiassistant.direct.identity.VoiceSuggestionPolicy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable fun VoiceSuggestionPanel(personIds:List<String>,busy:Boolean,action:(()->Unit)->Unit){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val scope=rememberCoroutineScope()
 val ids=remember(personIds){personIds.sorted()};val stream=remember(ids){store.suggestions().observe(ids)}
 val lifecycle=LocalLifecycleOwner.current.lifecycle;val currentIds by rememberUpdatedState(ids)
 val proposals by stream.collectAsState(initial=emptyList());val capture by CaptureStatus.state.collectAsState()
 var visible by remember(ids){mutableIntStateOf(20)};var error by remember(ids){mutableStateOf("")}
 LaunchedEffect(ids){LocalStore.writes.execute{runCatching{VoiceSuggestions.reconcile(context)}}}
 Text("纠正后的本机取样建议",style=MaterialTheme.typography.titleMedium)
 Text("建议只保存在本机。确认登记前，请试听并核对发言人。")
 if(proposals.isEmpty())Text("暂无建议。当前对话纠正已授权人物后可生成；历史需在纠正窗口明确请求，话轮至少5秒。")
 proposals.take(minOf(visible,100)).forEach{row->
  Column(Modifier.fillMaxWidth().padding(vertical=6.dp)){
   val label=when(row.state){"WAITING_SEAL"->"等待原音封口";"READY"->"待试听与确认";"ACCEPTED"->if(row.origin==VoiceSuggestionPolicy.HISTORY_SAMPLE_WINDOW)"已审核所选片段" else "已添加声纹样本";"QUALITY_REJECTED"->"能量或削波检查未通过";"DUPLICATE"->"已有相同原音样本";"UNAVAILABLE"->"无可用窗口或原音不可读取";"STALE"->"来源或授权变化，已失效";"DISMISSED"->"已忽略";"RESTORED_HISTORY"->"导入历史，不恢复审核或上传";else->"未知状态，不能使用"}
   Text(label,style=MaterialTheme.typography.labelLarge)
   Text("${if(row.origin=="LIVE_CORRECTION")"当前对话纠正"else "历史明确选择"} · 原音 ${row.recordingId.take(8)} · ${row.startSample/16000.0}–${row.endSample/16000.0}秒")
   Text("话轮修订 ${row.sourceRevision} / 人工身份修订 ${row.assignmentRevision} / 授权 v${row.consentVersion}")
   runCatching{JSONObject(row.quality)}.getOrNull()?.takeIf{it.has("energy_active_ms")}?.let{Text("能量活跃 ${it.optLong("energy_active_ms")/1000.0}秒；需人工确认清晰单人")}
   if(row.state=="READY"){
    val playback by LocalPlayback.state.collectAsState()
    val source="person-voice:suggestion:${row.id}"
    val playing=playback.sourceId==source
    var heard by remember(row){mutableStateOf(false)}
    var confirm by remember(row){mutableStateOf(false)}
    LaunchedEffect(playing,playback.playing){if(playing&&playback.playing)heard=true}
    TextButton(enabled=!busy&&HistoryPlaybackPolicy.quiet(capture.mode,capture.inputRecovering,CaptureStatus.owner.get()==null),onClick={
     if(playing){LocalPlayback.interrupt();return@TextButton}
     val ticket=LocalPlayback.request(context);scope.launch{
     var clip:cn.anran.aiassistant.direct.identity.VoiceAudition?=null;var handedOff=false
     try{withContext(Dispatchers.IO){OperationGate.shared{clip=VoiceSuggestions.audition(context,row.id)}};check(currentIds==ids&&lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED));VoiceSuggestions.playAudition(context,checkNotNull(clip),ticket,source);handedOff=true}
     catch(cancelled:CancellationException){throw cancelled}catch(_:Exception){error="试听未完成；请暂停采集并重新核对来源与授权"}finally{if(!handedOff)clip?.file?.delete()}
    }}){Text(if(playing)"停止试听" else "本机试听建议片段")}
    TextButton(enabled=!busy&&heard,onClick={confirm=true}){Text("登记声纹")}
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("登记这段声纹？")},text={
     DialogText("确认登记即表示已试听并取得本人同意，片段中只有此人清晰发言。将上传片段至豆包用于声纹登记及后续识别，可能产生费用。")
    },confirmButton={TextButton(enabled=!busy,onClick={confirm=false;LocalPlayback.interrupt();action{VoiceSuggestions.registerAudition(context,row)}}){Text("确认登记")}},
     dismissButton={TextButton(onClick={confirm=false}){Text("取消")}})
   }
   if(row.state in setOf("WAITING_SEAL","READY","ACCEPTED"))TextButton(enabled=!busy,onClick={action{VoiceSuggestions.evaluate(context,row.id)}}){Text("核对当前来源与授权")}
   if(row.state in setOf("WAITING_SEAL","READY","QUALITY_REJECTED","DUPLICATE","UNAVAILABLE","STALE"))TextButton(enabled=!busy,onClick={action{VoiceSuggestions.dismiss(context,row.id)}}){Text("忽略此建议")}
  }
 }
 if(proposals.size>visible&&visible<100)TextButton(onClick={visible=minOf(100,visible+20)}){Text("显示更多建议")}
 if(proposals.size>100)Text("仅展示该人物最近100条建议；旧记录保留在本机与加密备份中。")
 if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
}
