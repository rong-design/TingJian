package cn.anran.aiassistant.direct.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.TaskProgressRule
import cn.anran.aiassistant.direct.data.TaskRevision
import cn.anran.aiassistant.direct.data.UserTask
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

@Composable internal fun TaskProgressRuleDialog(
 task:UserTask,rule:TaskProgressRule?,busy:Boolean,error:String,onDismiss:()->Unit,
 onSave:(Boolean,Boolean,Boolean)->Unit,
){
 var enabled by remember(task.id){mutableStateOf(rule?.armedAt!=null)}
 var start by remember(task.id){mutableStateOf(rule?.allowStart==true)}
 var complete by remember(task.id){mutableStateOf(rule?.allowComplete==true)}
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text("任务进度规则")},text={FormBody{
  Text(task.title,style=MaterialTheme.typography.titleSmall)
  SettingsToggle("自动跟进这件事","仅对这项任务生效",enabled,JournalIcons["ListChecks"],enabled=!busy){enabled=it}
  SettingsToggle("标为进行中","听到已开始的原话时",start,enabled=!busy){start=it}
  if(start)Text("例如，完整地说「${task.title}已开始」",style=MaterialTheme.typography.bodySmall)
  SettingsToggle("标为完成","适用于待办和进行中的任务",complete,enabled=!busy){complete=it}
  if(complete)Text("例如，完整地说「${task.title}已完成」",style=MaterialTheme.typography.bodySmall)
  Text("从下一段录音起，听见会根据转写定稿更新进度，并将原话保存在修订记录中。",style=MaterialTheme.typography.bodySmall)
  if(enabled&&!start&&!complete)SettingNote("请至少选择一种进度变化。")
  if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite})
 }},confirmButton={TextButton(enabled=!busy&&(!enabled||start||complete),onClick={onSave(start,complete,enabled)}){Text(if(busy)"保存中"else "保存规则")}},
 dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}

@Composable internal fun TaskRevisionDialog(
 taskId:String,rows:List<TaskRevision>,onDismiss:()->Unit,onSource:(String,String)->Unit,
){
 val context=LocalContext.current
 val store=remember{LocalStore.get(context)}
 val timeline by remember(taskId){store.taskProgress().timeline(taskId)}.collectAsState(initial=null)
 val byRevision=remember(timeline){timeline.orEmpty().associateBy{it.event.taskRevision}}
 AlertDialog(onDismissRequest=onDismiss,title={Text("任务修订记录")},text={FormBody{
  if(rows.isEmpty())SettingNote("这件事还没有修订记录。")
  rows.forEach{row->key(row.id){
   val value=remember(row.id){runCatching{JSONObject(row.snapshot)}.getOrNull()}
   Text( "第 ${row.revision} 次记录 · "+DateFormat.getDateTimeInstance().format(Date(row.createdAt)),style=MaterialTheme.typography.labelMedium)
   Text(value?.optString("title").orEmpty())
   val evidence=byRevision[row.revision]
   if(evidence!=null){
    val event=evidence.event
    Text("自动进度  ${statusName(event.fromStatus)} → ${statusName(event.toStatus)}")
    Text(event.quote,style=MaterialTheme.typography.bodySmall)
    val state=when{
     event.restored->"恢复的历史依据"
     !evidence.current->"原话已修订或不可用，请核对当前进度"
     else->null
    }
    state?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    if(evidence.current)TextButton(onClick={onSource(event.recordingId,event.sourceId)}){Text("回到原话与原音")}
   }else{
    Text(statusName(value?.optString("status").orEmpty()))
    value?.optString("notes")?.takeIf{it.isNotBlank()}?.let{SettingNote(it)}
    if(row.actor=="AUTO_PROGRESS")Text(if(timeline==null)"正在读取进度依据"else "原话依据不可用",style=MaterialTheme.typography.bodySmall)
    else value?.optString("quote")?.takeIf{it.isNotBlank()}?.let{Text("当时原话 $it",style=MaterialTheme.typography.bodySmall)}
   }
   SettingsDivider()
  }}
 }},confirmButton={TextButton(onClick=onDismiss){Text("关闭")}})
}
