package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.ReminderMediaControls
import cn.anran.aiassistant.direct.maintenance.*

@Composable fun MediaFeedbackSettings(){
 val context=LocalContext.current;val prefs=remember{context.getSharedPreferences("settings",0)};val generation=remember{prefs.getLong("generation",0)}
 var enabled by remember{mutableStateOf(prefs.getBoolean("reminder_media_feedback",false))};var confirm by remember{mutableStateOf(false)};var error by remember{mutableStateOf("")}
 val status by ReminderMediaControls.state.collectAsState()
 fun set(value:Boolean){if(OperationGate.busy||MaintenanceLedger.pending(context)||prefs.getLong("generation",0)!=generation){error="数据或维护状态已变化，请重新打开设置";return};prefs.edit().putBoolean("reminder_media_feedback",value).apply();enabled=value;error="";if(!value)ReminderMediaControls.stop()}
 SettingsToggle("短按耳机键停止播报",
  if(!enabled||status.phase=="OFF")"仅在已确认的蓝牙耳机播报提醒时生效，同时会把这条提醒标成无用。"else status.message,
  enabled,onChange={if(it)confirm=true else set(false)})
 status.receivedAt?.let{Text("上次按键 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))}",
  Modifier.padding(horizontal=14.dp,vertical=8.dp),style=MaterialTheme.typography.bodySmall)}
 if(error.isNotBlank())Text(error,Modifier.padding(horizontal=14.dp,vertical=8.dp),color=MaterialTheme.colorScheme.error)
 if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("允许耳机按键反馈？")},text={DialogText("开启后，在私密提醒播报期间，播放/暂停或耳机短按会标记这一条提醒无用并停止播报，不控制其他音乐。系统播放键也可能触发。长按或重复按键不会重复反馈。能否响应取决于设备支持。按键不会在待机时开启录音，也不会修改规则或训练模型。播报后恢复录音，云端费用仍按原授权计算。")},confirmButton={TextButton(onClick={confirm=false;set(true)}){Text("同意并开启")}},dismissButton={TextButton(onClick={confirm=false}){Text("取消")}})
}
