package cn.anran.aiassistant.direct.ui
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import cn.anran.aiassistant.direct.maintenance.BackupHistory
import cn.anran.aiassistant.direct.maintenance.BackupStamp
import cn.anran.aiassistant.direct.maintenance.BackupStatus
import android.text.format.Formatter
import java.time.*
import java.time.format.DateTimeFormatter
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.maintenance.BackupCoordinator
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.SeedVoiceClips
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun backupReceipts():List<BackupStamp>{
 val context=LocalContext.current
 val state by BackupCoordinator.state.collectAsState()
 val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
 return remember(state,generation){ BackupHistory.read(context.getSharedPreferences("maintenance_private",0)) }
}

internal fun backupDate(at:Long):String{
 val whenSaved=Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
 val today=LocalDate.now()
 return DateTimeFormatter.ofPattern(when {
  whenSaved.toLocalDate()==today->"今天 HH:mm"
  whenSaved.year==today.year->"M 月 d 日 HH:mm"
  else->"yyyy 年 M 月 d 日 HH:mm"
 }).format(whenSaved)
}

@Composable internal fun BackupLanding(){
 val nav=LocalSettingsNav.current
 val app=LocalContext.current
 val receipts=backupReceipts()
 val latest=receipts.firstOrNull()
 val state by BackupCoordinator.state.collectAsState()
 SettingHero(latest?.let{backupDate(it.createdAt)}?:"还没有备份记录",
  latest?.let{ "保存时已核验 · "+Formatter.formatShortFileSize(app,it.bytes) }?:"将对话、原音和个人资料加密保存",
  "最近的加密备份", Icons.Outlined.Lock, warm=true, landscape=true)
 val generation=app.getSharedPreferences("settings",0).getLong("generation",0)
 val revision by SeedVoiceClips.revision.collectAsState()
 // 备份前仍需告知缺失的片段，已恢复的试听和登记沿用原有存储。
 val missing by key(generation,revision){produceState<Int?>(null){
  value=withContext(Dispatchers.IO){
   runCatching{SeedVoiceClips.missingCount(app,LocalStore.get(app),generation)}.getOrDefault(-1)
  }
 }}
 BackupSettings(ready=missing!=null,missing=missing?:-1)
 if(!state.busy&&state.message.isNotBlank()&&state!=BackupStatus()&&!state.verified)
  SettingRow("核对原音",icon=Icons.Outlined.GraphicEq){nav.open("recoveryM")}
 SettingRow("备份记录",if(receipts.isEmpty())"暂无" else "${receipts.size} 次",Icons.Outlined.History){nav.open("backupListM")}
 SettingRow("从备份恢复",icon=JournalIcons["ArchiveRestore"]){nav.open("restoreM")}
 SettingGroup("资料与隐私"){
  SettingRow("资料使用范围",icon=Icons.Outlined.HealthAndSafety){nav.open("privacyM")}
  SettingRow("位置记录",conversationBrief("locM"),Icons.Outlined.LocationOn){nav.open("locM")}
 }
 SettingGroup("管理数据"){SettingRow("清除与重置",icon=JournalIcons["Trash2"]){nav.open("clearM")}}
 SettingNote("备份含对话、原音和个人资料。请保管好文件与口令。")
}

@Composable internal fun BackupList(){
 val nav=LocalSettingsNav.current
 val app=LocalContext.current
 val receipts=backupReceipts()
 SettingGroup("本机备份记录"){
  if(receipts.isEmpty())SettingNote("没有已核验的备份记录。仍可选择自己保存的备份文件。")
  receipts.forEach { stamp->
   SettingRow(backupDate(stamp.createdAt),Formatter.formatShortFileSize(app,stamp.bytes),JournalIcons["FileLock2"]){
    nav.open("restoreM")
   }
  }
 }
 SettingNote("这里只记录最近 30 次通过核验的时间与大小。文件由你保管，可能已移动或删除。恢复前需自行选择文件并核对备份时间。")
 SettingButton("选择备份并核对",JournalIcons["ArchiveRestore"]){nav.open("restoreM")}
}

@Composable fun BackupSettings(ready:Boolean=true,missing:Int=0){
 var acknowledge by remember(missing){mutableStateOf(false)}
 val context=LocalContext.current;val status by BackupCoordinator.state.collectAsState();val capture by CaptureStatus.state.collectAsState()
 var prompt by remember{mutableStateOf(false)};var password by remember{mutableStateOf("")};var repeat by remember{mutableStateOf("")};var pending by remember{mutableStateOf<CharArray?>(null)}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->val chars=pending;pending=null;if(uri!=null&&chars!=null)BackupCoordinator.start(context,uri,chars)else chars?.fill('\u0000')}
 var error by remember{mutableStateOf("")}
 val canStart=ready&&!status.busy&&capture.mode=="OFF"&&CaptureStatus.owner.get()==null&&pending==null
 SettingButton(if(status.busy)"正在创建备份" else "创建加密备份",JournalIcons["FolderLock"],primary=true,enabled=canStart){
  password="";repeat="";error="";if(missing==0)prompt=true else acknowledge=true
 }
 if(status.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
 if(status!=BackupStatus()&&status.message.isNotBlank())SettingNote(status.message)
 if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
 if(acknowledge)AlertDialog(onDismissRequest={acknowledge=false},title={Text("仍要创建备份？")},
  text={Text((if(missing>0)"有 $missing 条声纹登记缺少试听原音。" else "未能核对声纹试听原音。")+"本次只备份现有数据，缺少的原音无法从这份备份中恢复。")},
  confirmButton={TextButton(enabled=canStart,onClick={acknowledge=false;prompt=true}){Text("仅备份现有数据")}},
  dismissButton={TextButton(onClick={acknowledge=false}){Text("返回")}})
 if(capture.mode!="OFF")Text("停止采集并释放麦克风后可备份。",style=MaterialTheme.typography.bodySmall)
 if(prompt)AlertDialog(properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),onDismissRequest={prompt=false;password="";repeat=""},title={Text("设置备份口令")},text={FormBody{
  Text("请设置 12 至 128 个字符的口令，遗忘后无法找回。对话、原音和人物资料会加密，文件名和表名仍可见。备份不含服务密钥。")
  SettingNote("备份时暂停云端处理，已提交的请求可能继续计费。")
  OutlinedTextField(value=password,onValueChange={password=it},label={Text("备份口令")},modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),visualTransformation=PasswordVisualTransformation(),singleLine=true)
  OutlinedTextField(value=repeat,onValueChange={repeat=it},label={Text("再次输入")},modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),visualTransformation=PasswordVisualTransformation(),singleLine=true,
   isError=repeat.isNotEmpty()&&repeat!=password,supportingText={if(repeat.isNotEmpty()&&repeat!=password)Text("两次输入的口令不同")})
 }},confirmButton={TextButton(enabled=canStart&&password.length in 12..128&&password==repeat,onClick={pending=password.toCharArray();password="";repeat="";prompt=false;runCatching{picker.launch(context.getString(R.string.app_name)+"-备份-"+java.text.SimpleDateFormat("yyyyMMdd-HHmmss",java.util.Locale.US).format(java.util.Date())+".aidbackup")}.onFailure{pending?.fill('\u0000');pending=null;error="无法打开文件选择器，请检查文件管理器后重试。"}}){Text("选择位置")}},dismissButton={TextButton(onClick={prompt=false;password="";repeat=""}){Text("取消")}})
 DisposableEffect(Unit){onDispose{pending?.fill('\u0000')}}
}
