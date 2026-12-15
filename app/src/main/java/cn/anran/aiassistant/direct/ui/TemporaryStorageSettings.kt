package cn.anran.aiassistant.direct.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.cloud.CloudJobs
import cn.anran.aiassistant.direct.cloud.VoiceJobs
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable fun TemporaryStorageSettings(){
 val context=LocalContext.current
 val prefs=remember{context.getSharedPreferences("settings",0)}
 var enabled by remember{mutableStateOf(prefs.getBoolean("cloud_storage",false))}
 var confirm by remember{mutableStateOf(false)}
 var explain by remember{mutableStateOf(false)}
 var retry by remember{mutableStateOf("")}
 var scopeAccepted by remember(enabled){mutableStateOf(false)}
 LaunchedEffect(enabled){
  scopeAccepted=withContext(Dispatchers.IO){prefs.getBoolean("tos_scope_acknowledged",false)||
   runCatching{ProviderVault(context).read().optBoolean("tos_scope_acknowledged",false)}.getOrDefault(false)}
 }
 SettingsToggle("导入录音与补转写","允许临时上传待处理的录音和声纹片段。",enabled,Icons.Outlined.FolderOpen){on->
  if(on)confirm=true else{enabled=false;prefs.edit().putBoolean("cloud_storage",false).apply();CloudJobs.schedule(context);VoiceJobs.schedule(context)}
 }
 val nav=LocalSettingsNav.current
 SettingRow("补齐中断的片段",icon=Icons.Outlined.History,detail="查看待恢复原音，核对后再补转写。"){nav.open("recoveryM")}
 SettingGroup("录音上传"){
  SettingRow("临时音频","处理后清理",Icons.Outlined.HealthAndSafety){explain=true}
  SettingRow("检查待处理任务",icon=Icons.Outlined.Refresh,detail="继续查询或重试等待配置的任务，已授权的处理可能计费。"){
   retry=runCatching{CloudJobs.retryWaiting(context);"已请求检查。可到会话诊断查看处理记录。"}.getOrDefault("检查未能开始，请稍后重试。")
  }
  if(retry.isNotBlank())SettingNote(retry)
 }
 if(explain)AlertDialog(onDismissRequest={explain=false},title={Text("临时音频")},text={DialogText(
  "导入、补转写或处理声纹时，只将必要片段放在私有临时存储中。结果保存后会请求删除并核验，待恢复和仍在处理的文件继续保留。手机原文件不受影响。"+
   if(scopeAccepted)"你已确认使用个人测试凭据，实际权限范围仍需核实。" else "请核对凭据权限，建议仅允许访问本项目使用的位置。"
 )},confirmButton={TextButton(onClick={explain=false}){Text("知道了")}})
 if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("允许临时上传音频？")},text={DialogText("必要片段会上传到私有对象存储，供文件识别或声纹处理，可能收费。听见只操作本项目的文件，不改旧文件和存储策略。当前凭据的实际权限范围尚未核实，关闭后已提交的任务和清理仍会继续。")},confirmButton={TextButton(onClick={prefs.edit().putBoolean("cloud_storage",true).putBoolean("tos_scope_acknowledged",true).apply();enabled=true;confirm=false;CloudJobs.retryWaiting(context)}){Text("同意个人测试并开启")}},dismissButton={TextButton(onClick={confirm=false}){Text("取消")}})
}
