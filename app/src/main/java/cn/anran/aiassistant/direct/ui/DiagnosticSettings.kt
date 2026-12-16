package cn.anran.aiassistant.direct.ui

import android.text.format.Formatter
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

internal val DiagnosticSnapshot.wholeApplication:Boolean get()=voiceConversation==null&&audio.inspected

internal val DiagnosticSnapshot.exportTitle:String
 get()=when{
  !audio.inspected->"当前流快照"
  voiceConversation!=null->"单场脱敏诊断"
  else->"全部诊断"
 }

internal fun diagnosticLogSummary(logs:JSONObject?):String=when{
 logs==null||logs.optLong("entries",-1)<0->
  "本次未能读取应用日志，请重新检查。"
 logs.optBoolean("unavailable")->"部分运行记录未能读取。已收录 ${logs.optLong("entries")} 条，可先导出或重新检查。"
 logs.optBoolean("truncated")->"已收录 ${logs.optLong("entries")} 条应用日志，部分记录未能收录。"
 else->"已收录 ${logs.optLong("entries")} 条应用日志。"
}

private fun DiagnosticSnapshot.sheetsNote(sheets:JSONObject?):String=when{
 !audio.inspected->"当前流快照不含 Google Sheets 上传任务明细。"
 sheets==null||sheets.optBoolean("unavailable")->"本次未能完整读取 Google Sheets 上传状态。"
 sheets.optString("connection")=="NOT_CONFIGURED"->"尚未连接 Google Sheets。"
 sheets.optBoolean("truncated")->"已收录各任务最近的上传尝试，较早的部分请求记录已过期。"
 voiceConversation!=null->"Google Sheets 上传记录仅针对所选对话，另含连接与调度状态。"
 else->"包含 Google Sheets 上传状态和已记录的失败原因。"
}

internal fun DiagnosticSnapshot.matchesPreview(latest:DiagnosticSnapshot?,selected:String?) =
 this===latest&&voiceConversation==selected

@Composable internal fun DiagnosticSettings(voiceConversation:String?,selectionVersion:Int,expanded:Boolean=false,all:Boolean=false){
 val context=LocalContext.current;val status by DiagnosticsCoordinator.state.collectAsState();val capture by CaptureStatus.state.collectAsState()
 val airtableVisibility by LibraryAccess.visibility.collectAsState()
 var preview by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 var pending by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 var expired by remember(voiceConversation,selectionVersion){mutableStateOf(false)}
 var advanced by remember{mutableStateOf(false)}
 var requested by remember(voiceConversation,selectionVersion){mutableStateOf(false)}
 var beforeCheck by remember(voiceConversation,selectionVersion){mutableStateOf<DiagnosticSnapshot?>(null)}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
  val snapshot=pending;pending=null
  if(uri!=null){
   val latest=DiagnosticsCoordinator.state.value
   if(snapshot!=null&&!latest.busy&&snapshot.matchesPreview(latest.snapshot,voiceConversation)&&DiagnosticsCoordinator.current(context,snapshot))
    DiagnosticsCoordinator.export(context,uri,snapshot)
   else expired=true
  }
 }
 val automatic=voiceConversation!=null||all
 val report=status.snapshot?.takeIf{it.voiceConversation==voiceConversation&&it.airtableVisibility==airtableVisibility&&
  (!all||it.wholeApplication)&&(!automatic||requested&&it!==beforeCheck)&&DiagnosticsCoordinator.current(context,it)}
 val document=remember(report){report?.let{JSONObject(it.json)}}
 val voiceReport=document?.optJSONObject("voice_identity")
 val sheetsNote=report?.sheetsNote(document?.optJSONObject("google_sheets"))
 val canCheck=!status.busy&&capture.mode=="OFF"&&CaptureStatus.owner.get()==null
 fun checkReport(){
  if(canCheck){
   expired=false
   beforeCheck=DiagnosticsCoordinator.state.value.snapshot
   requested=true
   DiagnosticsCoordinator.scan(context,voiceConversation=voiceConversation)
  }
 }
 LaunchedEffect(voiceConversation,selectionVersion,canCheck,all){
  if(automatic&&!requested)checkReport()
 }
 if(automatic){
  when{
   status.busy->Text(status.message,style=MaterialTheme.typography.bodySmall)
   report!=null->{
    if(all)SettingNote(diagnosticLogSummary(document?.optJSONObject("app_logs")))
    else{
     SelectedReportSummary(voiceReport)
     sheetsNote?.let{SettingNote(it)}
    }
    Text("检查时间 ${java.text.DateFormat.getTimeInstance().format(java.util.Date(report.createdAt))}",style=MaterialTheme.typography.bodySmall)
    Text(status.message,style=MaterialTheme.typography.bodySmall)
   }
   !canCheck->Text(if(all)"停止采集后会自动检查整个应用。" else "停止采集后会自动检查所选会话。",style=MaterialTheme.typography.bodySmall)
   requested->Text(status.message,style=MaterialTheme.typography.bodySmall)
  }
  ActionRow{
   Button(enabled=report!=null&&!status.busy&&(all||voiceReport?.selectedEntry()?.optJSONObject("source_counts")!=null),
    onClick={preview=report}){Text(if(all)"导出全部诊断" else "导出单场脱敏诊断")}
   TextButton(enabled=canCheck,onClick=::checkReport){Text(if(!all&&report==null)"检查会话" else "重新检查")}
  }
 }else{
  if(!expanded)TextButton(onClick={advanced=!advanced}){Text(if(advanced)"收起高级诊断" else "高级诊断")}
  if(advanced||expanded)AdvancedDiagnostics(status,report,document,canCheck,onPreview={preview=it})
 }
 if(expired)SettingNote("诊断范围或数据已变更，未写入报告。请重新预览后再保存。")
 preview?.takeIf{it===report}?.let{snapshot->
  AlertDialog(onDismissRequest={preview=null},title={Text("导出${snapshot.exportTitle}")},text={FormBody{
   Text("检查时间 ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(snapshot.createdAt))}")
   if(snapshot.voiceConversation!=null)SelectedReportSummary(voiceReport)
   if(snapshot.wholeApplication){
    val logs=document?.optJSONObject("app_logs")
    Text(diagnosticLogSummary(logs))
    if(logs!=null&&!logs.optBoolean("unavailable")&&logs.optLong("entries")>0)
     Text("预览为摘要，导出的 JSON 附带逐条脱敏记录。")
    Text("应用日志不按会话筛选。发言统计最多检查最近四场对话。")
   }
   sheetsNote?.let{Text(it)}
   Text(if(snapshot.audio.inspected)"另含本机运行、任务队列及原音检查结果。"
    else "包含本机运行和队列统计，未检查原音和历史会话。")
   Text("导出文件大小 ${Formatter.formatShortFileSize(context,snapshot.exportBytes)}")
   Text("报告已脱敏，不含原音、转写、姓名或凭据。只保存到你选择的位置。")
   if(!snapshot.wholeApplication)PagedDiagnosticPreview(snapshot)
  }},confirmButton={TextButton(enabled=!status.busy&&DiagnosticsCoordinator.current(context,snapshot),onClick={
   preview=null;expired=false;pending=snapshot;picker.launch(context.getString(R.string.app_name)+"-${snapshot.exportTitle}.json")
  }){Text("选择保存位置")}},dismissButton={TextButton(onClick={preview=null}){Text("取消")}})
 }
}

@Composable private fun PagedDiagnosticPreview(snapshot:DiagnosticSnapshot){
 var page by remember(snapshot){mutableIntStateOf(-1)}
 val length=1600
 val last=snapshot.json.lastIndex.coerceAtLeast(0)/length
 TextButton(onClick={page=if(page<0)0 else -1}){Text(if(page<0)"查看脱敏明细" else "收起脱敏明细")}
 if(page>=0){
  ActionRow{
   TextButton(enabled=page>0,onClick={if(page>0)page--}){Text("上一页")}
   Text("${page+1} / ${last+1}")
   TextButton(enabled=page<last,onClick={if(page in 0 until last)page++}){Text("下一页")}
  }
  Text(snapshot.json.substring(page*length,minOf(snapshot.json.length,(page+1)*length)))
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

@Composable private fun AdvancedDiagnostics(status:DiagnosticView,report:DiagnosticSnapshot?,document:JSONObject?,canCheck:Boolean,onPreview:(DiagnosticSnapshot)->Unit){
 val context=LocalContext.current
 val stream=DirectSpeech.get(context).diagnostic(foregroundElapsed())
 SettingNote("在本机检查应用运行记录、原音和最近四场对话。")
 ActionRow{
  Button(enabled=canCheck,onClick={DiagnosticsCoordinator.scan(context)}){Text("检查原音与最近四场会话")}
  if(report!=null)OutlinedButton(enabled=!status.busy,onClick={onPreview(report)}){Text("导出${report.exportTitle}")}
 }
 if(!canCheck&&!status.busy)SettingNote("停止采集并释放麦克风后可生成全部诊断。录音期间仍可生成当前流快照。")
 Text(status.message,style=MaterialTheme.typography.bodySmall)
 if(report!=null){
  Text("${report.exportTitle} · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(report.createdAt))}")
  if(report.wholeApplication)SettingNote(diagnosticLogSummary(document?.optJSONObject("app_logs")))
 }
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
 report?.let{snapshot->
   val issues=snapshot.audio.findings.filter{it.code !in setOf("STRUCTURE_VALID","PRESERVED_META_MATCH")}
   Text(if(snapshot.audio.inspected)"已检查 ${snapshot.audio.referencesChecked} 条原音引用、${snapshot.audio.entriesChecked} 个目录项；异常/待核对 ${issues.size}${if(snapshot.audio.incomplete)"，扫描不完整"else ""}"else "当前流快照：原音与运行日志未检查，0条不代表没有问题")
   issues.take(20).forEach{row->Text("${row.code} · 诊断引用 ${DiagnosticPolicy.alias(snapshot.aliasSalt,row.localReference)}")}
   val runtime=document?.optJSONObject("runtime_journal")
   Text("运行日志：${runtime?.optString("lease")?:"未测"} · 无效Gap ${runtime?.optInt("invalid_gaps")?:0} · 悬空锚点 ${runtime?.optInt("dangling_gap_anchors")?:0}")
   val voice=document?.optJSONObject("voice_identity")
   when(voice?.optString("scope")){
    "RECENT_HISTORY","SELECTED_CONVERSATION"->{
     val eligible=if(voice.isNull("available_for_next_request"))"未测" else voice.optInt("available_for_next_request").toString()
     Text("声纹诊断 · 云注册就绪 ${voice.optInt("ready_samples")} 条 · 登记未确认 ${voice.optInt("registration_pending_or_unknown")} 条 · 当前可供下一次请求 $eligible 条")
     Text("已收录 ${voice.optJSONArray("file_requests")?.length()?:0} 条文件请求、${voice.optJSONArray("conversations")?.length()?:0} 个会话的脱敏统计。")
    }
    "LIVE_ONLY"->Text("当前流快照未检查历史声纹记录")
    else->Text("本次快照未能读取历史声纹记录")
   }
   Text("这里只检查，不修改原音。已丢失的声音无法补回。若要恢复，请到原音恢复逐项确认。")
 }
}

