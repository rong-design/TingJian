package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.BuildConfig
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.diagnostics.*
import org.json.JSONObject

@Composable internal fun DiagnosticSettings(voiceConversation:String?,selectionVersion:Int,expanded:Boolean=false){
 val context=LocalContext.current;val status by DiagnosticsCoordinator.state.collectAsState();val capture by CaptureStatus.state.collectAsState()
 val airtableVisibility by LibraryAccess.visibility.collectAsState()
 var preview by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 var pending by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 var advanced by remember{mutableStateOf(false)}
 var requested by remember(voiceConversation,selectionVersion){mutableStateOf(false)}
 var beforeCheck by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
  val snapshot=pending;pending=null
  if(uri!=null&&snapshot!=null&&snapshot.matchesVoiceConversation(voiceConversation))
   DiagnosticsCoordinator.export(context,uri,snapshot)
 }
 val report=status.snapshot?.takeIf{it.voiceConversation==voiceConversation&&it.airtableVisibility==airtableVisibility&&
  (voiceConversation==null||requested&&it!==beforeCheck)&&DiagnosticsCoordinator.current(context,it)}
 val voiceReport=remember(report){report?.let{JSONObject(it.json).optJSONObject("voice_identity")}}
 val canCheck=!status.busy&&capture.mode=="OFF"&&CaptureStatus.owner.get()==null
 fun checkSelected(){
  if(canCheck){
   beforeCheck=DiagnosticsCoordinator.state.value.snapshot
   requested=true
   DiagnosticsCoordinator.scan(context,voiceConversation=voiceConversation)
  }
 }
 LaunchedEffect(voiceConversation,selectionVersion,canCheck){
  if(voiceConversation!=null&&!requested)checkSelected()
 }
 if(voiceConversation!=null){
  when{
   status.busy->Text("正在核对会话…",style=MaterialTheme.typography.bodySmall)
   report!=null->{
    SelectedReportSummary(voiceReport)
    Text("检查时间 ${java.text.DateFormat.getTimeInstance().format(java.util.Date(report.createdAt))}",style=MaterialTheme.typography.bodySmall)
    Text(status.message,style=MaterialTheme.typography.bodySmall)
   }
   !canCheck->Text("停止采集后会自动检查所选会话。",style=MaterialTheme.typography.bodySmall)
   requested->Text(status.message,style=MaterialTheme.typography.bodySmall)
  }
  ActionRow{
   Button(enabled=voiceReport?.selectedEntry()?.optJSONObject("source_counts")!=null&&!status.busy,onClick={preview=report}){Text("导出脱敏诊断")}
   TextButton(enabled=canCheck,onClick=::checkSelected){Text(if(report==null)"检查会话" else "重新检查")}
  }
 }else{
  if(!expanded)TextButton(onClick={advanced=!advanced}){Text(if(advanced)"收起高级诊断" else "高级诊断")}
  if(advanced||expanded)AdvancedDiagnostics(status,report,canCheck,onPreview={preview=it})
 }
 preview?.takeIf{it===report}?.let{snapshot->
  var raw by remember(snapshot){mutableStateOf(false)}
  AlertDialog(onDismissRequest={preview=null},title={Text("导出脱敏日志")},text={FormBody{
   if(snapshot.voiceConversation!=null)SelectedReportSummary(voiceReport)
   Text("日志包含诊断计数和随机引用。原音、转写、姓名和凭据不会写入日志。文件只保存到你选择的位置。")
   TextButton(onClick={raw=!raw}){Text(if(raw)"收起日志明细" else "查看日志明细")}
   if(raw)Text(snapshot.json)
  }},confirmButton={TextButton(enabled=DiagnosticsCoordinator.current(context,snapshot),onClick={
   preview=null;pending=snapshot;picker.launch(context.getString(R.string.app_name)+"-脱敏诊断.json")
  }){Text("选择保存位置")}},dismissButton={TextButton(onClick={preview=null}){Text("取消")}})
 }
}

private fun JSONObject.selectedEntry():JSONObject? = optJSONArray("conversations")?.takeIf{
 optString("scope")=="SELECTED_CONVERSATION"&&it.length()==1
}?.optJSONObject(0)

@Composable private fun SelectedReportSummary(voice:JSONObject?){
 val entry=voice?.selectedEntry()
 val sources=entry?.optJSONObject("source_counts")
 if(entry==null||sources==null){
  Text(if(voice?.optString("scope")=="SELECTED_CONVERSATION")"所选会话已不可用。" else "无法读取会话发言统计，可重新检查。")
 }else{
  Text("${sources.optLong("recording_fragments")} 段录音 · ${sources.optLong("final_audio_turns")} 条有时间的终稿")
  Text("有定位终稿的来源 · 实时流 ${sources.optLong("realtime_streams_with_final_turns")} 条 · 补转写 ${sources.optLong("file_jobs_with_final_turns")} 批",
   style=MaterialTheme.typography.bodySmall)
  val identities=entry.optJSONObject("history_display_counts")
  if(identities!=null)Text("${identities.optLong("named_people")} 位已识别人物 · ${identities.optLong("numbered_groups")} 个编号分组",
   style=MaterialTheme.typography.bodySmall)
  else if(entry.optString("attribution_scope")=="OVER_LIMIT")Text("话轮超过归属统计上限，已保留整场来源统计。",style=MaterialTheme.typography.bodySmall)
 }
}

@Composable private fun AdvancedDiagnostics(status:DiagnosticView,report:DiagnosticSnapshot?,canCheck:Boolean,onPreview:(DiagnosticSnapshot)->Unit){
 val context=LocalContext.current
 val stream=DirectSpeech.get(context).diagnostic(foregroundElapsed())
 Text("运行诊断（本机）",style=MaterialTheme.typography.titleMedium)
 Text("版本 ${BuildConfig.VERSION_NAME}",style=MaterialTheme.typography.bodySmall)
 Text("音频队列 ${stream.optLong("queued_audio_ms")} ms · WebSocket待发送 ${stream.optLong("websocket_queued_bytes")} 字节 · ${if(stream.optBoolean("active"))"当前物理流"else "没有当前活动流"}")
 fun observed(key:String)=if(stream.isNull(key))"未测"else "${stream.optLong(key)} ms"
 Text("最近出队等待：${observed("last_dequeue_wait_ms")}；最近带时间戳结果的音频位置差：${observed("last_result_audio_lag_ms")}")
 Text("距发送、响应、保存与显示：${observed("send_age_ms")} / ${observed("response_age_ms")} / ${observed("persist_age_ms")} / ${observed("ui_age_ms")}")
 Text("最近字幕写入等待 ${observed("last_write_queue_wait_ms")} · 本机提交 ${observed("last_write_transaction_ms")}")
 Text(if(stream.isNull("acknowledged_voice_sample_count"))"当前流尚无已确认的声纹请求" else
  "当前流请求携带 ${stream.optInt("acknowledged_voice_sample_count")} 条样本，已收到语音云初始化响应")
 Text("位置差不是逐字转写时延；无时间戳或观测过期显示未测。以上只读计数，不探活、不打开麦克风。")
 OutlinedButton(enabled=!status.busy,onClick={DiagnosticsCoordinator.scan(context,includeAudio=false)}){Text("生成当前流脱敏快照（不检查原音）")}
 Button(enabled=canCheck,onClick={DiagnosticsCoordinator.scan(context)}){Text("检查原音与最近四场会话")}
 Text(status.message)
 report?.let{snapshot->
   Text("检查时间：${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(snapshot.createdAt))}；这是当时快照，不自动刷新")
   val issues=snapshot.audio.findings.filter{it.code !in setOf("STRUCTURE_VALID","PRESERVED_META_MATCH")}
   Text(if(snapshot.audio.inspected)"已检查 ${snapshot.audio.referencesChecked} 条原音引用、${snapshot.audio.entriesChecked} 个目录项；异常/待核对 ${issues.size}${if(snapshot.audio.incomplete)"，扫描不完整"else ""}"else "当前流快照：原音与运行日志未检查，0条不代表没有问题")
   issues.take(20).forEach{row->Text("${row.code} · 诊断引用 ${DiagnosticPolicy.alias(snapshot.aliasSalt,row.localReference)}")}
   val report=JSONObject(snapshot.json)
   val runtime=report.optJSONObject("runtime_journal")
   Text("运行日志：${runtime?.optString("lease")?:"未测"} · 无效Gap ${runtime?.optInt("invalid_gaps")?:0} · 悬空锚点 ${runtime?.optInt("dangling_gap_anchors")?:0}")
   val voice=report.optJSONObject("voice_identity")
   when(voice?.optString("scope")){
    "RECENT_HISTORY","SELECTED_CONVERSATION"->{
     val eligible=if(voice.isNull("available_for_next_request"))"未测" else voice.optInt("available_for_next_request").toString()
     Text("声纹诊断 · 云注册就绪 ${voice.optInt("ready_samples")} 条 · 登记未确认 ${voice.optInt("registration_pending_or_unknown")} 条 · 当前可供下一次请求 $eligible 条")
     Text("${voice.optJSONArray("file_requests")?.length()?:0} 条文件请求、${voice.optJSONArray("conversations")?.length()?:0} 个会话的脱敏详情可在下方预览。")
    }
    "LIVE_ONLY"->Text("当前流快照未检查历史声纹记录")
    else->Text("本次快照未能读取历史声纹记录")
   }
   Text("这里只检查，不修改原音。已丢失的声音无法补回。若要恢复，请到原音恢复逐项确认。")
   TextButton(enabled=!status.busy,onClick={onPreview(snapshot)}){Text("导出日志")}
 }
}

private fun DiagnosticSnapshot.matchesVoiceConversation(selected:String?) = voiceConversation==selected
