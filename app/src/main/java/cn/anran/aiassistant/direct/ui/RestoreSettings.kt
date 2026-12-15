package cn.anran.aiassistant.direct.ui
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.maintenance.*

@Composable fun RestoreSettings(){
 val context=LocalContext.current;val state by RestoreCoordinator.state.collectAsState();val backup by BackupCoordinator.state.collectAsState();val capture by CaptureStatus.state.collectAsState()
 var uri by remember{mutableStateOf<Uri?>(null)};var password by remember{mutableStateOf("")};var acknowledged by remember{mutableStateOf(false)}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){if(it!=null){uri=it;password="";acknowledged=false}}
 SettingNote("请选择自己保存的加密备份。核对时间与内容后，再决定是否恢复。")
 Text("只能恢复到没有现有资料的空间。恢复后，云端处理与人物声纹需重新授权。",style=MaterialTheme.typography.bodyMedium)
 if(state.message.isNotBlank())Text(state.message,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 var error by remember{mutableStateOf(false)}
 SettingButton("选择备份文件",Icons.Outlined.Unarchive,primary=true,enabled=!state.busy&&!state.pending&&state.review==null&&!backup.busy&&capture.mode=="OFF",onClick={error=runCatching{picker.launch("*/*")}.isFailure})
 if(error)SettingNote("无法打开文件选择器，请检查文件管理器后重试。")
 if(capture.mode!="OFF")Text("停止采集并释放麦克风后可预检。",style=MaterialTheme.typography.bodySmall)
 if(uri!=null)AlertDialog(properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),onDismissRequest={uri=null;password=""},title={Text("解密并核对备份")},text={FormBody{
  Text("不会修改原备份。旧云端资料是否已删除需要另行核对，不会自动上传或删除。确认恢复后，现有场景和行业设置会被替换。")
  OutlinedTextField(value=password,onValueChange={password=it},label={Text("备份口令")},modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),visualTransformation=PasswordVisualTransformation(),singleLine=true)
  CheckOption("我已核对来源并了解恢复范围",checked=acknowledged,onCheckedChange={acknowledged=it})
 }},confirmButton={TextButton(enabled=password.length in 12..128&&acknowledged,onClick={val file=uri!!;val chars=password.toCharArray();password="";uri=null;RestoreCoordinator.start(context,file,chars)}){Text("解密并核对")}},dismissButton={TextButton(onClick={uri=null;password=""}){Text("取消")}})

}
@Composable fun RestoreProgressPanel(state:RestoreStatus){
 val context=LocalContext.current;Text(state.message)
 if(state.busy){LinearProgressIndicator(Modifier.fillMaxWidth());if(!state.pending)TextButton(onClick={RestoreCoordinator.cancelPrepare()}){Text("取消预检")}}
 else if(state.pending){Text("已确认的恢复尚未完成，录音和云端处理已暂停。继续恢复不会重新上传或登记。");Button(onClick={RestoreCoordinator.retry(context)}){Text("继续恢复")}}
 else state.review?.let{prepared->
  Text("预检通过",style=MaterialTheme.typography.titleLarge)
  Text("备份时间："+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(prepared.payload.json.getLong("createdAt"))))
  Text("录音 ${prepared.payload.counts["recordings"]?:0} 条 · 人物 ${prepared.payload.counts["people"]?:0} 个 · 任务 ${prepared.payload.counts["user_tasks"]?:0} 项（含历史/删除记录）")
  Text("仅恢复到空数据空间。保留人工修订和任务进度，旧云任务和过期提醒不再执行。现有场景和行业设置将被替换，服务密钥不变。")
  Button(onClick={RestoreCoordinator.confirm(context)}){Text("确认恢复到空数据空间")}
  TextButton(onClick={RestoreCoordinator.cancelReview(context)}){Text("取消并保留原备份")}
 }
}
