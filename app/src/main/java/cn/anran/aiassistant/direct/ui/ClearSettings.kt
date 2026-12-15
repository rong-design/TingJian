package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.*

@Composable fun ClearSettings(){
 val context=LocalContext.current;val state by ClearCoordinator.state.collectAsState();val backup by BackupCoordinator.state.collectAsState();val restore by RestoreCoordinator.state.collectAsState()
 var open by remember{mutableStateOf(false)};var phrase by remember{mutableStateOf("")};var cleanup by remember{mutableStateOf(true)};var forget by remember{mutableStateOf(false)}
 var showCleanup by remember{mutableStateOf(false)}
 SettingGroup("清除操作"){
  SettingNote("清除听见内的录音、转写、人物、任务、分析结果、个人设置和缓存。手机原文件、已导出的备份和外部表格不受影响。")
  if(state.message.isNotBlank())Text(state.message,style=MaterialTheme.typography.bodySmall)
  SettingRow("清除本机数据",icon=JournalIcons["Trash2"],detail="确认后无法撤销",danger=true,
   enabled=!state.busy&&!state.pending&&!backup.busy&&!restore.busy&&!restore.pending&&restore.review==null){
    phrase="";cleanup=true;forget=false;open=true
  }
  SettingRow("核对云端清理记录",if(showCleanup)"收起" else "",JournalIcons["Cloud"]){showCleanup=!showCleanup}
 }
 if(open)AlertDialog(onDismissRequest={open=false},title={Text("清除听见的本机数据？")},text={FormBody{
  Text("请先备份需要保留的资料。确认后会停止录音和播报，清除无法撤销。为防止已删除的资料重新出现，部分旧备份可能无法恢复。")
  Text("只保留核对云端清理所需的编号与状态，以及防止误恢复的记录。清除本机数据无法保证服务商已永久删除所有副本。")
  Text("系统日历同步会关闭。已写入的生日或任务事件可在「我的」相应设置中单独确认移除。")
  CheckOption("同时清理本机记录的云端声纹与临时音频",checked=cleanup,onCheckedChange={cleanup=it})
  Text("旧备份带入的云端记录需要逐条授权。无法自动删除的声纹分组或服务商任务，请在清理记录中逐项核对。")
  CheckOption("同时移除本机保存的云服务密钥",checked=forget,onCheckedChange={forget=it})
  if(forget)Text("移除后，尚未完成的清理会暂停，需重新提供原账号配置才能继续。听见不会另存密钥。")
  OutlinedTextField(value=phrase,onValueChange={phrase=it},label={Text("输入“清除全部”确认")},modifier=Modifier.fillMaxWidth(),singleLine=true)
 }},confirmButton={TextButton(enabled=phrase=="清除全部",onClick={open=false;phrase="";ClearCoordinator.start(context,cleanup,forget)}){Text("停止采集并清除")}},dismissButton={TextButton(onClick={open=false}){Text("取消")}})
 if(showCleanup)SettingsSection("云端清理",inset=true){CleanupSettings()}
}
@Composable fun ClearProgressPanel(state:ClearStatus){val context=LocalContext.current;Text(state.message);if(state.busy)LinearProgressIndicator(Modifier.fillMaxWidth())else if(state.pending){Button(onClick={ClearCoordinator.retry(context)}){Text("按原记录继续清除收尾")};CleanupSettings(readOnly=true)}}

@Composable private fun CleanupSettings(readOnly:Boolean=false){
 val context=LocalContext.current;val scope=rememberCoroutineScope();val revision by CleanupLedger.revision.collectAsState()
 var summary by remember{mutableStateOf("正在读取清理记录…")};var page by remember{mutableIntStateOf(0)};var total by remember{mutableIntStateOf(0)}
 var items by remember{mutableStateOf<List<JSONObject>>(emptyList())};var confirm by remember{mutableStateOf<JSONObject?>(null)};var acknowledged by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("")}
 LaunchedEffect(revision,page){withContext(Dispatchers.IO){runCatching{
  val tasks=CleanupLedger.tasks(context);val jobs=tasks.associateBy{it.id};val refs=MaintenanceLedger.refs(context);val records=(0 until refs.length()).map{refs.getJSONObject(it)}
  val counts=tasks.groupingBy{it.state}.eachCount();Triple(counts,records.size,records.drop(page*20).take(20).map{JSONObject(it.toString()).put("displayState",jobs[it.getString("id")]?.state?:"EXTERNAL_REVIEW").put("displayCode",jobs[it.getString("id")]?.code?:"")})
 }.onSuccess{(counts,count,rows)->summary=if(count==0&&counts.isEmpty())"暂无云端清理记录。" else "已授权 ${counts.values.sum()} 项。已查不到的临时文件 ${counts["VERIFIED_ABSENT"]?:0} 项，已从列表移除的声纹 ${counts["SOFT_DELETE_NOT_LISTED"]?:0} 项。等待配置或授权 ${(counts["WAITING_CONFIG"]?:0)+(counts["WAITING_AUTH"]?:0)} 项，待人工核对 ${counts["MANUAL_REVIEW"]?:0} 项。";total=count;items=rows}.onFailure{summary="无法读取清理记录。请保留应用数据，稍后重新核对。";items=emptyList()}}}
 Text(summary)
 SettingNote("只保留编号、账号配置标识和处理状态，不含姓名、录音、转写或密钥。查不到文件或声纹，仍无法确定历史版本、回收站、副本及服务商记录已永久删除。卸载听见后将无法继续核对。")
 TextButton(enabled=!readOnly,onClick={scope.launch(Dispatchers.IO){runCatching{OperationGate.shared{CleanupLedger.retryWaiting(context)};CleanupJobs.schedule(context)}.onSuccess{message="已请求继续核对原配置；不会重新注册或上传"}.onFailure{message="维护中或账本异常，未重试"}}}){Text("原配置已恢复，继续待配置项")}
 val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->if(uri!=null)scope.launch(Dispatchers.IO){runCatching{val bytes=CleanupLedger.export(context).toString(2).toByteArray();context.contentResolver.openOutputStream(uri,"wt")!!.use{it.write(bytes)}}.onSuccess{message="已导出待核对清单，不含Key；此文件不会恢复成自动删除授权，也不是完成证明"}.onFailure{message="清单导出未完成"}}}
 TextButton(onClick={export.launch("听见-云清理待核对清单.json")}){Text("导出待核对清单")}
 items.forEach{item->Card(Modifier.fillMaxWidth()){Column(Modifier.padding(10.dp)){
  val type=when(item.getString("kind")){"VOICE"->"声纹";"OBJECT"->"临时文件";"GROUP"->"声纹分组";else->"云端任务"}
  val label=when(item.getString("displayState")){
   "EXTERNAL_REVIEW","MANUAL_REVIEW"->"待人工核对"
   "VERIFIED_ABSENT"->"已查不到"
   "SOFT_DELETE_NOT_LISTED"->"已从列表移除"
   "WAITING_CONFIG"->"等待原账号配置"
   "WAITING_AUTH"->"等待授权"
   else->"待处理"
  }
  var show by remember(item){mutableStateOf(false)}
  SettingRow(type,label){show=!show}
  if(show){
   Text("编号 "+item.getString("id").take(16))
   Text(item.getString("kind")+" · "+item.getString("displayState")+" · "+item.optString("displayCode"))
   Text("配置标识 "+(item.optString("voiceConfigId").ifBlank{item.optString("objectConfigId")}).take(16).ifBlank{"缺失，需人工核对"})
  }
  if(!readOnly&&(item.getString("displayState")=="EXTERNAL_REVIEW"||(item.getString("displayState")=="MANUAL_REVIEW"&&item.getString("kind") in setOf("VOICE","OBJECT"))))TextButton(onClick={confirm=JSONObject(item.toString()).also{it.remove("displayState");it.remove("displayCode")};acknowledged=false}){Text("核对此条并授权清理 / 再次核查")}
 }}}
 if(total>20)Row{TextButton(enabled=page>0,onClick={page--}){Text("上一页")};Text("${page+1} · 共 $total 项");TextButton(enabled=(page+1)*20<total,onClick={page++}){Text("下一页")}}
 if(message.isNotBlank())Text(message)
 confirm?.let{reference->AlertDialog(onDismissRequest={confirm=null},title={Text("授权此条云资源清理")},text={FormBody{
  Text("请核对这是你要移除的本项目资源及原账号。当前凭据指纹不匹配时等待配置；声纹还需核对原分组/内部别名，未知结果只查询，绝不重新注册。")
  Text("类型：${reference.getString("kind")}\n内部ID：${reference.getString("id")}\n对象：${reference.optString("objectKey")}\n声纹：${reference.optString("providerId")}\n分组：${reference.optString("groupId")}")
  CheckOption("已核对来源、账号与删除意图",checked=acknowledged,onCheckedChange={acknowledged=it})
 }},confirmButton={TextButton(enabled=acknowledged,onClick={confirm=null;scope.launch(Dispatchers.IO){runCatching{OperationGate.shared{CleanupLedger.authorize(context,JSONArray().put(reference),System.currentTimeMillis(),renew=true)};CleanupJobs.schedule(context)}.onFailure{message="授权未完成，请核对账本或维护状态"}}}){Text("授权此条")}},dismissButton={TextButton(onClick={confirm=null}){Text("取消")}})}
}
