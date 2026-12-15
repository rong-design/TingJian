package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.CloudJobs
import cn.anran.aiassistant.direct.security.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable fun ModelSettings(speechOnly:Boolean=false,onNotice:(String)->Unit={}){
 val context=LocalContext.current
 val vault=remember{ProviderVault(context)}
 val settings=remember{context.getSharedPreferences("settings",0)}
 val scope=rememberCoroutineScope()
 val generation=remember{settings.getLong("generation",0)}
 val capture by cn.anran.aiassistant.direct.capture.CaptureStatus.state.collectAsState()
 val nextConversation=if(capture.mode in setOf("ACTIVE","OUTPUT_ISOLATED"))"请结束当前对话，再重新开始，让新配置生效。"else if(capture.mode=="MONITORING")"下一次人声触发或手动开始对话时使用新配置。"else "请回到对话页开始一次对话，让新配置生效。"
 var storage by remember{mutableStateOf(CredentialSnapshot(CredentialStorage.EMPTY))}
 var checking by remember{mutableStateOf(true)}
 var importError by remember{mutableStateOf("")}
 var imported by remember{mutableStateOf<CredentialReceipt?>(null)}
 var fileError by remember{mutableStateOf<String?>(null)}
 var verified by remember{mutableStateOf(false)}
 var recheck by remember{mutableIntStateOf(0)}
 LaunchedEffect(recheck){checking=true;storage=withContext(Dispatchers.IO){vault.snapshot()};checking=false;verified=recheck>0}
 var enabled by remember{mutableStateOf(settings.getBoolean("cloud_asr",false))}
 var confirmCloud by remember{mutableStateOf(false)}
 var bytes by remember{mutableStateOf<ByteArray?>(null)}
 var password by remember{mutableStateOf("")}
 var secret by remember{mutableStateOf("")}
 var ark by remember{mutableStateOf("")}
 var realtimeModel by remember{mutableStateOf("")}
 var summaryModel by remember{mutableStateOf("")}
 var groupCapacity by remember{mutableStateOf("")}
 var matchCapacity by remember{mutableStateOf("")}
 var manual by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("")}
 var busy by remember{mutableStateOf(false)}
 LaunchedEffect(manual){if(manual){val limits=withContext(Dispatchers.IO){runCatching{val cfg=vault.read();cn.anran.aiassistant.direct.identity.VoiceIdentity.groupCapacity(cfg) to cn.anran.aiassistant.direct.identity.VoiceIdentity.matchCapacity(cfg)}.getOrNull()};if(limits!=null){groupCapacity=limits.first.toString();matchCapacity=limits.second.toString()}}}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->
  if(uri!=null)scope.launch{
   busy=true
   val result=withContext(Dispatchers.IO){runCatching{context.contentResolver.openInputStream(uri)!!.use{stream->
    val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(4096)
    while(true){val n=stream.read(buffer);if(n<0)break;require(out.size()+n<=65536);out.write(buffer,0,n)};out.toByteArray()
   }}}
   result.onSuccess{bytes?.fill(0);bytes=it;password="";importError=""}.onFailure{message="配置文件无法读取或超过大小限制";fileError=message;onNotice(message)};busy=false
  }
 }
 val nav=LocalSettingsNav.current
 val configState=when{
  checking->"读取中"
  storage.storage==CredentialStorage.EMPTY->"未配置"
  storage.storage==CredentialStorage.UNREADABLE->"无法读取"
  !storage.receipt.speech->"缺少语音密钥"
  !storage.receipt.ark->"缺少文字密钥"
  else->"已配置"
 }
 if(!speechOnly){
  SettingGroup("服务配置"){
   SettingRow("语音识别","豆包 2.0",Icons.Outlined.GraphicEq)
   SettingRow("文字分析","方舟",Icons.Outlined.Article)
   SettingRow("管理连接配置",configState,Icons.Outlined.Tune,enabled=!busy&&!checking){manual=true}
   SettingRow("导入加密配置",icon=Icons.Outlined.FolderOpen,enabled=!busy){
    runCatching{picker.launch("*/*")}.onFailure{fileError="无法打开文件选择器，请检查文件管理器后重试。"}
   }
  }
  if(message.isNotBlank())SettingNote(message)
  SettingGroup("排查问题"){
   SettingRow("检查服务配置",if(checking)"检查中" else "",Icons.Outlined.Refresh,enabled=!checking&&!busy){recheck++}
   if(verified&&!checking){
    SettingNote("本机配置 · $configState。语音服务只在实际转写时连接，本次检查没有上传内容。")
    ConnectionMeasureView()
   }
   SettingRow("会话诊断",icon=JournalIcons["Stethoscope"]){nav.open("testM")}
  }
  SettingGroup("当前文字模型"){
   SettingRow("实时提醒与重点",storage.realtimeModelName)
   SettingRow("会后整理",storage.summaryModelName.replace("经济版","经\u2060济\u2060版"))
   if(!checking&&!storage.receipt.ark)SettingNote("使用文字分析前，请在连接配置中填写方舟密钥。")
  }
 }else{
  SettingGroup("语音识别"){
   SettingsToggle("实时转写","由豆包识别。开启后从下一次对话起发送音频，关闭后立即断开实时转写。",enabled,Icons.Outlined.GraphicEq,enabled=!busy){on->
    if(on)confirmCloud=true else{enabled=false;DirectSpeech.get(context).setCloudRecognition(false);CloudJobs.schedule(context)}
   }
   TemporaryStorageSettings()
  }
  if(!checking&&(!storage.receipt.speech||!storage.receipt.temporaryObjects))
   SettingHint("检查语音配置",if(!storage.receipt.speech)"请先配置语音服务。" else "文件转写还需要临时上传配置。",Icons.Outlined.Tune,warm=true){nav.open("advM")}
  SettingNote("导入和补转写需要同时开启语音识别与临时上传。授权后音频交给豆包处理，可能产生费用。关闭后已提交的任务仍可能计费。")
 }
 if(confirmCloud)AlertDialog(onDismissRequest={confirmCloud=false},title={Text("授权云端语音处理")},text={DialogText("对话音频将交给已配置的豆包语音服务，可能按时长收费。请先告知参与者。等待感知时只在本机检测人声，声纹和文字分析需另行授权。")},confirmButton={TextButton(onClick={
  DirectSpeech.get(context).setCloudRecognition(true)
  enabled=true;confirmCloud=false
  CloudJobs.schedule(context)
  scope.launch(Dispatchers.IO){
   runCatching{cn.anran.aiassistant.direct.cloud.TranscriptTailRecovery.resumePending(context.applicationContext)}
   runCatching{cn.anran.aiassistant.direct.summary.LogicalSummaries.resumeAutomatic(context.applicationContext)}
   runCatching{cn.anran.aiassistant.direct.cloud.VoiceBackfillPlanner.resumePending(context.applicationContext)}
  }
 }){Text("同意并开启")}},dismissButton={TextButton(onClick={confirmCloud=false}){Text("取消")}})
 if(bytes!=null)AlertDialog(properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),onDismissRequest={if(!busy){bytes?.fill(0);bytes=null;password="";importError=""}},title={Text(if(busy)"正在保存并验证配置"else "解密并导入")},text={FormBody{
  Text("输入创建加密配置时使用的完整口令。保存后会在本机核验，不会自动开启云端处理。")
  OutlinedTextField(value=password,onValueChange={password=it;importError=""},enabled=!busy,visualTransformation=PasswordVisualTransformation(),label={Text("导入口令（区分大小写）")},singleLine=true,isError=importError.isNotBlank(),keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.None,autoCorrectEnabled=false,keyboardType=KeyboardType.Password),modifier=Modifier.fillMaxWidth())
  if(busy){LinearProgressIndicator(Modifier.fillMaxWidth());Text("正在解密、保存并读回校验…")}
  if(importError.isNotBlank())Text(importError,color=MaterialTheme.colorScheme.error)
 }},confirmButton={TextButton(enabled=!busy&&password.isNotEmpty(),onClick={
  val encrypted=bytes?:return@TextButton;val chars=password.toCharArray();password="";importError="";busy=true
  scope.launch{
   try{
    val result=withContext(Dispatchers.IO){runCatching{vault.import(encrypted,chars,generation)}}
    storage=withContext(Dispatchers.IO){vault.snapshot()};checking=false
    if(result.isSuccess){
     encrypted.fill(0);bytes=null;imported=result.getOrThrow()
     DirectSpeech.get(context).disconnect(resetMeasurement=true);CloudJobs.retryWaiting(context)
     message="配置已保存并核验。请检查实时转写授权，下一次对话会使用新配置。";onNotice(message)
    }else{
     importError=(result.exceptionOrNull() as? CredentialImportFailure)?.let{CredentialImportFlow.message(it.problem)}?:"无法确认配置是否保存，请重新进入高级配置核对。"
     message="配置未确认导入成功，请查看导入窗口中的原因。";onNotice(message)
    }
   }finally{chars.fill('\u0000');busy=false}
  }
 }){Text(if(busy)"验证中"else if(importError.isNotBlank())"重新导入"else "导入并验证")}},dismissButton={TextButton(enabled=!busy,onClick={bytes?.fill(0);bytes=null;password="";importError=""}){Text("取消")}})
 imported?.let{receipt->AlertDialog(onDismissRequest={imported=null},title={Text("配置导入成功")},text={FormBody{
  Text("语音配置已加密保存，并完成本机读回校验。")
  Text("方舟配置："+if(receipt.ark)"已填写"else "未填写")
  Text("临时上传配置："+if(receipt.temporaryObjects)"已填写"else "未填写")
  Text("云端实时转写："+if(enabled)"已授权。$nextConversation"else "尚未授权。下一步请开启实时转写并确认。$nextConversation")
 }},confirmButton={TextButton(onClick={imported=null;if(!enabled)confirmCloud=true}){Text(if(enabled)"知道了"else "开启实时转写")}})}
 fileError?.let{error->AlertDialog(onDismissRequest={fileError=null},title={Text("未能读取配置文件")},text={DialogText(error)},confirmButton={TextButton(onClick={fileError=null}){Text("知道了")}})}
 if(manual)AlertDialog(properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),onDismissRequest={if(!busy){manual=false;secret="";ark="";realtimeModel="";summaryModel=""}},title={Text("管理连接配置")},text={FormBody{
  Text("留空沿用现有配置。已保存的密钥不会显示，语音与方舟分别使用各自的密钥。")
  OutlinedTextField(value=secret,onValueChange={secret=it},label={Text("语音 API Key")},enabled=!busy,modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),visualTransformation=PasswordVisualTransformation(),singleLine=true)
  OutlinedTextField(value=ark,onValueChange={ark=it},label={Text("方舟 API Key")},enabled=!busy,modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false),visualTransformation=PasswordVisualTransformation(),singleLine=true)
  OutlinedTextField(value=realtimeModel,onValueChange={realtimeModel=it},label={Text("实时模型 / ep- ID")},placeholder={Text(storage.realtimeModelName)},enabled=!busy,modifier=Modifier.fillMaxWidth(),singleLine=true)
  OutlinedTextField(value=summaryModel,onValueChange={summaryModel=it},label={Text("会后模型 / ep- ID")},placeholder={Text(storage.summaryModelName)},enabled=!busy,modifier=Modifier.fillMaxWidth(),singleLine=true)
  Text("每组或每次比对可填 1 至 50，留空沿用原值。此处不限制人物可保存的样本总数，实际容量以账号权限为准。")
  OutlinedTextField(value=groupCapacity,onValueChange={groupCapacity=it},label={Text("账号每组声纹容量")},enabled=!busy,modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true)
  OutlinedTextField(value=matchCapacity,onValueChange={matchCapacity=it},label={Text("单次比对样本上限")},enabled=!busy,modifier=Modifier.fillMaxWidth(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),singleLine=true)
 }},confirmButton={TextButton(enabled=!busy&&listOf(groupCapacity,matchCapacity).all{it.isBlank()||it.toIntOrNull()?.let{value->value in 1..50}==true},onClick={
  val speechKey=secret.trim();val arkKey=ark.trim()
  val routes=listOf(ArkTextModels.REALTIME_FIELD to realtimeModel.trim(),ArkTextModels.SUMMARY_FIELD to summaryModel.trim())
  val groupLimit=groupCapacity.toIntOrNull();val matchLimit=matchCapacity.toIntOrNull()
  busy=true
  scope.launch{
   val changes=withContext(Dispatchers.IO){runCatching{
    val cfg=vault.read()
    val speechChanged=speechKey.isNotBlank()&&cfg.optString("speech_api_key")!=speechKey
    val voiceChanged=speechChanged||
     (groupLimit!=null&&groupLimit!=cn.anran.aiassistant.direct.identity.VoiceIdentity.groupCapacity(cfg))||
     (matchLimit!=null&&matchLimit!=cn.anran.aiassistant.direct.identity.VoiceIdentity.matchCapacity(cfg))
    if(speechKey.isNotBlank())cfg.put("speech_api_key",speechKey)
    if(arkKey.isNotBlank())cfg.put("ark_api_key",arkKey)
    routes.forEach{(field,id)->if(id.isNotBlank())cfg.put(field,id)}
    groupLimit?.let{cfg.put("voice_group_capacity",cn.anran.aiassistant.direct.identity.VoiceCapacityPolicy.configured(it))}
    matchLimit?.let{cfg.put("voice_match_capacity",cn.anran.aiassistant.direct.identity.VoiceCapacityPolicy.configured(it))}
    vault.save(cfg,generation)
    speechChanged to voiceChanged
   }.getOrNull()}
   storage=withContext(Dispatchers.IO){vault.snapshot()};checking=false;busy=false
   if(changes!=null){
    secret="";ark="";realtimeModel="";summaryModel="";manual=false
    if(changes.first)DirectSpeech.get(context).disconnect(resetMeasurement=true)
    if(changes.second)CloudJobs.retryWaiting(context)
    else withContext(Dispatchers.IO){runCatching{cn.anran.aiassistant.direct.summary.LogicalSummaries.resumeAutomatic(context.applicationContext)}}
    message=if(changes.first)"已保存。下一次对话使用新的语音配置。" else "已保存。新的分析批次和纪要任务将使用当前文本模型。"
   }else message="保存失败，请检查手机安全存储"
   onNotice(message)
  }
 }){Text("保存")}},dismissButton={TextButton(enabled=!busy,onClick={manual=false;secret="";ark="";realtimeModel="";summaryModel=""}){Text("取消")}})
 DisposableEffect(Unit){onDispose{bytes?.fill(0)}}
}
