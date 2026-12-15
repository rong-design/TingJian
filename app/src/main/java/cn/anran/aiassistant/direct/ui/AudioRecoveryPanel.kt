package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.diagnostics.DiagnosticsCoordinator

private data class RecoveryAction(val first:String,val second:String,val stamp:RecoveryStamp)
private fun recoveryTime(samples:Long):String {
 val seconds=samples/16000
 val millis=(samples%16000)*1000/16000
 return "${seconds/60}:${(seconds%60).toString().padStart(2,'0')}.${millis.toString().padStart(3,'0')}"
}

@Composable fun AudioRecoveryPanel(records:List<Recording>){
 val context=LocalContext.current;val store=remember{LocalStore.get(context)};val view by AudioRecoveryCoordinator.state.collectAsState()
 val receipts by store.recoveries().observe().collectAsState(initial=emptyList());val diagnostic by DiagnosticsCoordinator.state.collectAsState()
 var action by remember{mutableStateOf<RecoveryAction?>(null)};var acknowledged by remember{mutableStateOf(false)};var exportId by remember{mutableStateOf<RecoveryAction?>(null)}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->val id=exportId;exportId=null;if(uri!=null&&id!=null)AudioRecoveryCoordinator.exportOriginal(context,uri,id.second,id.stamp)}
 SettingNote("核对前会暂停录音和播报。保留原件，另存并核验副本，请预留足够空间。丢失的声音无法补回，不会自动识别、训练或上传。")
 if(view.message.isNotBlank()&&view.message!=cn.anran.aiassistant.direct.capture.AudioRecoveryView().message)SettingNote(view.message)
 if(!view.busy&&records.none{it.endedAt==null||it.endReason=="RECOVERY_DEFERRED"}&&receipts.isEmpty()&&
    diagnostic.snapshot?.audio?.findings.orEmpty().none{it.code !in setOf("STRUCTURE_VALID","PRESERVED_META_MATCH")})
     SettingHint("没有待核对的录音记录","如怀疑原音缺失，可先到技术详情检查原音。",JournalIcons["ShieldCheck"])
 records.filter{it.endedAt==null||it.endReason=="RECOVERY_DEFERRED"}.sortedBy{if(it.endReason.endsWith("RECOVERY_DEFERRED"))1 else 0}.take(20).forEach{row->
  Text((if(row.endReason.endsWith("RECOVERY_DEFERRED"))"暂缓恢复" else "尚未结束")+
    " · "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(row.startedAt)))
  TextButton(enabled=!view.busy,onClick={action=RecoveryAction("SOURCES",row.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("停止录音并核对原件")}
  TextButton(enabled=!view.busy,onClick={action=RecoveryAction("DEFER",row.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("保留原件，稍后核对")}
 }
 diagnostic.snapshot?.takeIf{DiagnosticsCoordinator.current(context,it)&&it.audio.inspected}?.audio?.findings?.filter{it.code!="STRUCTURE_VALID"}?.take(40)?.forEach{finding->
  val row=records.firstOrNull{it.id==finding.localReference}
  if(row!=null&&row.endedAt!=null)TextButton(enabled=!view.busy,onClick={action=RecoveryAction("SOURCES",row.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("核对原音 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(row.startedAt))}")}
  else if(finding.code.startsWith("UNREFERENCED")&&AudioRecoveryPolicy.sourceRelative(finding.localReference))TextButton(enabled=!view.busy,onClick={action=RecoveryAction("ORPHAN",finding.localReference,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("核对未关联原件 · ${finding.localReference.takeLast(8)}")}
 }
 view.choices.forEach{relative->TextButton(enabled=!view.busy,onClick={AudioRecoveryCoordinator.prepare(context,view.recordingId,relative)}){Text("核对原件 · ${relative.substringAfterLast('/').takeLast(12)}")}}
 view.preview?.let{preview->
  Text("可播放约 ${preview.image.samples/16000} 秒 · ${android.text.format.Formatter.formatFileSize(context,preview.image.bytes.toLong())}")
  Text("会完整保留原件。录音时间可能根据文件修改时间估算。")
  if(view.requiredSamples>preview.image.samples)Text("可播放部分短于文字、任务或声纹引用的范围。请另存为独立对话，或保留原件稍后核对。")
  Button(enabled=!view.busy&&view.requiredSamples<=preview.image.samples,onClick={action=RecoveryAction("CONFIRM",preview.operationId,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("保存副本并关联原对话")}
  OutlinedButton(enabled=!view.busy,onClick={action=RecoveryAction("INDEPENDENT",preview.operationId,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("另存独立历史，不改原会话")}
 }
 var showAdvanced by remember{mutableStateOf(false)}
 SettingRow("恢复遇到问题",if(showAdvanced)"收起" else "",JournalIcons["Info"]){showAdvanced=!showAdvanced}
 if(showAdvanced){
  SettingNote("仅在恢复记录损坏、无法继续录音时使用。原音和文字会保留，未写入的更新将取消。")
  SettingRow("隔离损坏的恢复记录",icon=JournalIcons["FileAudio"],danger=true,enabled=!view.busy){
   action=RecoveryAction("QUARANTINE","",AudioRecoveryCoordinator.stamp(context));acknowledged=false
  }
 }
 receipts.take(30).forEach{receipt->
  var detail by remember(receipt.id){mutableStateOf(false)}
  val progress=when(receipt.state){"COMMITTED"->"已完成";"PLANNED"->"等待恢复";"COPY_VERIFIED"->"已核对副本";else->"查看详情"}
  SettingRow("恢复记录",progress,JournalIcons["History"]){detail=!detail}
  if(detail){
   Text("${receipt.id.take(8)} · ${receipt.mode} · ${receipt.state} · ${receipt.timeBasis}")
   receipt.error?.let{Text(it)}
  }
  if(receipt.mode in AudioRecoveryPolicy.copyModes&&receipt.state in setOf("PLANNED","COPY_VERIFIED")){
   receipt.sourceRelative?.let{relative->TextButton(enabled=!view.busy,onClick={AudioRecoveryCoordinator.prepare(context,receipt.recordingId,relative)}){Text("重新预检此原件，再明确选择")}}
   TextButton(enabled=!view.busy,onClick={action=RecoveryAction("CANCEL_ATTEMPT",receipt.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("取消此尝试并保留文件")}
  }
  if(receipt.mode in AudioRecoveryPolicy.copyModes&&receipt.copySha256!=null){
   TextButton(enabled=!view.busy,onClick={action=RecoveryAction("EXPORT",receipt.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("导出原始文件（未加密）")}
   if(receipt.state=="COMMITTED"&&receipt.targetRecordingId!=null){
    val backfill=view.backfill?.takeIf{it.receiptId==receipt.id}
    if(backfill==null)TextButton(enabled=!view.busy,modifier=Modifier.heightIn(min=48.dp),onClick={action=RecoveryAction("ASR_PREVIEW",receipt.id,AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("核对待补转写尾段")}
    else if(backfill.ranges.isNotEmpty()){
     Text("${backfill.ranges.size} 段待补 · 合计 ${recoveryTime(backfill.ranges.sumOf{it.end-it.start})}",style=MaterialTheme.typography.bodyMedium)
     TextButton(enabled=!view.busy,modifier=Modifier.heightIn(min=48.dp),onClick={action=RecoveryAction("ASR",receipt.id,backfill.stamp);acknowledged=false}){Text("查看区间并确认上传")}
    }
   }
   if(receipt.targetRecordingId==null)TextButton(enabled=!view.busy,onClick={action=RecoveryAction("ORPHAN","recovered/${receipt.id}.wav",AudioRecoveryCoordinator.stamp(context));acknowledged=false}){Text("明确核对此保全副本，另存历史")}
  }
 }
 if(receipts.size>30)Text("当前最多显示30条，待处理优先；处理后显示下一批，完整回执随加密备份保存")
 action?.let{intent->val kind=intent.first;val id=intent.second;val message=when(kind){
  "DEFER"->"保留未封口原音、原文和原范围，暂缓自动恢复以便继续核对；这不是恢复成功，不能播放/完整备份此问题记录。损坏运行日志仍需另行隔离，期间不删除任何原件。"
  "CANCEL_ATTEMPT"->"只取消该恢复尝试，不删除原件或已存在的副本；未封口原记录同时明确暂缓，仍未恢复、仍可能阻止完整备份。残留临时副本和未关联原音继续保留供核对，不当作垃圾自动清理。"
  "QUARANTINE"->"停止录音并隔离损坏的运行记录，保留原音、文字和已有中断记录。未确认的中断会标为未知，旧记录不再用于新录音，尚未写入的更新也会取消。恢复备份时不会重新启用这份运行记录。"
  "CONFIRM"->"将核验过的原件另存副本并关联到历史，保留重建原件所需的完整内容。恢复后请核对声音是否连续、人物是否正确。未关联录音的时间和分组可能是估算值。"
  "INDEPENDENT"->"将可读音频另存为独立对话，不更改原会话、引用或分组。时间按文件修改时间估算。原录音仍需核对，暂缓处理时可能无法完整备份。"
  "EXPORT"->"导出内容含个人录音，保持原始字节（可能仍是未封口/坏尺寸头），不加密。你选择的位置可能在第三方存储，本机全清不会删除外部文件；不会自动上传到模型或发给他人。"
  "ASR_PREVIEW"->"将先停止当前采集，再核对本机录音的尾段、终稿及已有文件任务。确认上传前，原音留在手机。"
  "ASR"->"按下列区间上传原音并补转写，可能收费。已有任务继续按原进度处理。历史提醒不会播报。"
  else->"将先停止当前采集与输出，再只读预检本机原件。预检不改引用或原音，只有后续明确确认才提交恢复副本。"}
  val asr=view.backfill?.takeIf{kind=="ASR"&&it.receiptId==id&&it.stamp==intent.stamp}
  val title=when(kind){"ASR_PREVIEW"->"核对待补转写尾段";"ASR"->"确认上传待补区间";else->"核对原音保全操作"}
  AlertDialog(onDismissRequest={action=null},title={Text(title)},text={FormBody{
   Text(message)
   if(asr!=null){
    Text("${asr.ranges.size} 段 · 合计 ${recoveryTime(asr.ranges.sumOf{it.end-it.start})}",style=MaterialTheme.typography.titleSmall)
    if(asr.reservedCount>0)Text("跳过 ${asr.reservedCount} 项已有任务覆盖的范围")
    asr.ranges.take(10).forEach{range->Text("${recoveryTime(range.start)} 至 ${recoveryTime(range.end)}")}
    if(asr.ranges.size>10)Text("另有 ${asr.ranges.size-10} 段包含在上方总时长内。")
   }
   CheckOption("我已核对上述范围与状态",checked=acknowledged,onCheckedChange={acknowledged=it})
  }},confirmButton={TextButton(enabled=acknowledged&&!view.busy&&(kind!="ASR"||asr!=null),onClick={action=null;when(kind){
   "SOURCES"->AudioRecoveryCoordinator.sources(context,id,intent.stamp)
   "ORPHAN"->AudioRecoveryCoordinator.prepare(context,null,id,intent.stamp)
   "DEFER"->AudioRecoveryCoordinator.defer(context,id,intent.stamp)
   "CANCEL_ATTEMPT"->AudioRecoveryCoordinator.cancelAttempt(context,id,intent.stamp)
   "QUARANTINE"->AudioRecoveryCoordinator.quarantine(context,intent.stamp)
   "CONFIRM"->view.preview?.takeIf{it.operationId==id}?.let{AudioRecoveryCoordinator.confirm(context,it)}
   "INDEPENDENT"->view.preview?.takeIf{it.operationId==id}?.let{AudioRecoveryCoordinator.independent(context,it)}
   "ASR_PREVIEW"->AudioRecoveryCoordinator.prepareBackfill(context,id,intent.stamp)
   "ASR"->asr?.let{AudioRecoveryCoordinator.backfill(context,it)}
   "EXPORT"->{exportId=intent;picker.launch("${context.getString(R.string.app_name)}-保全原件-$id.wav.part")}
  }}){Text(when(kind){"ASR_PREVIEW"->"核对尾段";"ASR"->"排入补转写";else->"确认"})}},dismissButton={TextButton(onClick={action=null}){Text("取消")}})
 }
}
