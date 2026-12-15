package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.strategy.VoiceAuditionStatus
import cn.anran.aiassistant.direct.strategy.VoiceOutputAudition
import cn.anran.aiassistant.direct.strategy.liveAuditionRecording
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.NotificationManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable internal fun reminderMediaBlock(selected:Boolean):String? {
 val context=LocalContext.current
 var reason by remember(context,selected){mutableStateOf<String?>(null)}
 if(selected)LifecycleResumeEffect(context){
  fun refresh(){reason=runCatching{NativeOutputPlayer.mediaBlockReason(context)}.getOrElse{"系统媒体状态暂不可用"}}
  val observer=object:ContentObserver(Handler(Looper.getMainLooper())){override fun onChange(selfChange:Boolean)=refresh()}
  val receiver=object:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent)=refresh()}
  val filter=IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED).apply{
   addAction(NotificationManager.ACTION_NOTIFICATION_POLICY_CHANGED)
   addAction("android.media.VOLUME_CHANGED_ACTION")
  }
  val observed=runCatching{context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI,true,observer)}.isSuccess
  val listening=runCatching{ContextCompat.registerReceiver(context,receiver,filter,ContextCompat.RECEIVER_NOT_EXPORTED)}.isSuccess
  refresh()
  onPauseOrDispose{
   if(observed)context.contentResolver.unregisterContentObserver(observer)
   if(listening)context.unregisterReceiver(receiver)
  }
 }
 return reason
}

@Composable fun AudioOutputStatus(){
 val routes by AudioDeviceState.get(LocalContext.current).state.collectAsState()
 val selected=routes.reminderOutput?.label?:routes.remembered.firstOrNull{it.key==routes.defaultOutput}?.label
 Text(if(selected==null)"提醒输出 · 仅文字"else "提醒输出 · $selected")
 reminderMediaBlock(routes.reminderOutput!=null)?.let{Text("$it，保留文字提醒",style=MaterialTheme.typography.bodySmall)}
 if(routes.playing)Text("正在播放 · ${routes.actual}",style=MaterialTheme.typography.bodySmall)
}

@Composable internal fun OutputAuditionControl(state:DeviceState,compact:Boolean=false){
 val context=LocalContext.current
 val generation=state.generation
 val capture by CaptureStatus.state.collectAsState()
 val voice by VoiceOutputAudition.state.collectAsState()
 val auditioning=voice==VoiceAuditionStatus.PREPARING||voice==VoiceAuditionStatus.PLAYING
 DisposableEffect(Unit){onDispose{VoiceOutputAudition.stop()}}
 val available=state.reminderOutput
 val mediaBlock=reminderMediaBlock(available!=null)
 val deviceName=available?.label?:state.remembered.firstOrNull{it.key==state.defaultOutput}?.label
 val idle=capture.mode in setOf("OFF","PAUSED")&&!capture.inputRecovering
 val live=liveAuditionRecording(capture)!=null
 val canAudition=auditioning||available!=null&&mediaBlock==null&&(idle||live)&&state.error==null&&voice!=VoiceAuditionStatus.RELEASE_UNCONFIRMED
 Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
  Column(Modifier.weight(1f)){
   Text(if(compact)"试听提醒"else "播放输出",style=MaterialTheme.typography.titleMedium)
   if(!compact)deviceName?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
  }
  IconButton(
   modifier=Modifier.size(48.dp),
   enabled=canAudition,
   onClick={if(auditioning)VoiceOutputAudition.stop()else VoiceOutputAudition.play(context,generation)}
  ){
   Surface(shape=CircleShape,color=MaterialTheme.colorScheme.surfaceVariant){
    Box(Modifier.size(32.dp),contentAlignment=Alignment.Center){
     Icon(if(auditioning)Icons.Filled.Stop else Icons.Filled.PlayArrow,
      contentDescription=if(auditioning)"停止试听"else "试听提醒",
      tint=MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=if(canAudition)1f else 0.38f))
    }
   }
  }
  Text(if(available!=null)"已连接"else "未连接",style=MaterialTheme.typography.bodySmall)
 }
 when{
  voice==VoiceAuditionStatus.RELEASE_UNCONFIRMED->Text("播放设备释放未确认。请先保存并结束当前录音，再完全关闭并重新打开听见。",style=MaterialTheme.typography.bodySmall)
  state.error!=null->Text(state.error!!,color=MaterialTheme.colorScheme.error)
  mediaBlock!=null->Text("$mediaBlock，保留文字提醒。",style=MaterialTheme.typography.bodySmall)
  available==null->Text(if(state.defaultOutput!=null)"默认设备不可用，提醒保留为文字。"else "可连接耳机，也可手动选择手机扬声器。",style=MaterialTheme.typography.bodySmall)
  capture.mode=="CALL_WAITING"->Text(capture.captureLabel(),style=MaterialTheme.typography.bodySmall)
  !idle&&!live->Text(if(capture.mode=="MONITORING")"开始对话或暂停智能感知后可试听。"else "当前采集状态暂时无法试听。",style=MaterialTheme.typography.bodySmall)
  voice==VoiceAuditionStatus.ROUTE_UNAVAILABLE->Text("所选设备的播放连接不可用，请确认设备连接后再试听。",style=MaterialTheme.typography.bodySmall)
  voice==VoiceAuditionStatus.UNAVAILABLE->Text("试听未完成，请检查输出设备、媒体音量和勿扰媒体设置。",style=MaterialTheme.typography.bodySmall)
  voice==VoiceAuditionStatus.PREPARING->Text("正在连接播放设备…",style=MaterialTheme.typography.bodySmall)
  live&&available.key==OutputRoutePolicy.SPEAKER->Text("扬声器试听声可能录入本次对话。",style=MaterialTheme.typography.bodySmall)
 }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun AudioOutputSettings(inline:Boolean=false,settingsRow:Boolean=false){
 val context=LocalContext.current
 val registry=remember{AudioDeviceState.get(context)}
 val state by registry.state.collectAsState()
 var show by remember(inline){mutableStateOf(inline)}
 var confirm by remember(state.generation){mutableStateOf<OutputChoiceConfirmation?>(null)}
 var error by remember{mutableStateOf("")}
 val generation=state.generation
 if(settingsRow){
  val connected=state.reminderOutput
  val mediaBlock=reminderMediaBlock(connected!=null)
  val saved=state.remembered.firstOrNull{it.key==state.defaultOutput}
  val summary=when{
   connected!=null->connected.label
   saved!=null->"${saved.label} · 未连接"
   else->"仅文字提醒"
  }
  SettingRow("提醒输出",summary,Icons.Outlined.Headphones,state.error?:mediaBlock.orEmpty()){registry.refresh();show=true}
 }else if(!inline)OutlinedButton(onClick={registry.refresh();show=true},modifier=Modifier.fillMaxWidth()){Text("选择提醒输出设备")}
 fun saveDefault(key:String?,headset:Boolean=false){
  error=""
  runCatching{registry.default(key,generation,headset)}.onFailure{error="设备状态已变化，请重新选择"}
 }
 fun ask(choice:OutputChoice){
  val capture=CaptureStatus.state.value
  val service=if(capture.mode=="OFF")null else CaptureStatus.service.get()
  confirm=OutputChoiceConfirmation(choice,state.routeEpoch,service)
 }
 val controls:@Composable ()->Unit={
  Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp)){
   OutputAuditionControl(state)
   if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
   Text("默认设备",style=MaterialTheme.typography.titleMedium)
   if(state.defaultOutput==null){
    Text("自动选择耳机",style=MaterialTheme.typography.bodyMedium)
   }else{
    TextButton(onClick={saveDefault(null)}){Text("取消默认，自动选择耳机")}
   }
   state.choices.filter{it.persistent}.forEach{choice->
    TextButton(enabled=choice.key!=state.defaultOutput||choice.key in state.unclassifiedBluetoothKeys,onClick={ask(choice)}){
     Text(choice.label+if(choice.key==state.defaultOutput)" · 默认"else "")
    }
   }
   state.remembered.firstOrNull{it.key==state.defaultOutput&&state.choices.none{choice->choice.key==it.key}}?.let {
    TextButton(enabled=false,onClick={}){Text("${it.label} · 未连接")}
   }
   state.temporaryOutputChoices.filterNot{it.persistent}.forEach { choice ->
    TextButton(onClick={ask(choice)}){Text("${choice.label} · 本次连接")}
   }
   val remembered=state.remembered.filter{it.key!=state.defaultOutput}
   if(remembered.isNotEmpty()){
    Text("常用设备",style=MaterialTheme.typography.titleMedium)
    remembered.forEach{saved->
     Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
      val connected=state.choices.any{it.key==saved.key}
      Text(saved.label+if(connected)""else " · 未连接",Modifier.weight(1f),
       color=if(connected)LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=.6f))
      TextButton(onClick={runCatching{registry.revoke(saved.key,generation)}.onFailure{error="设备未移除，请重试"}}){Text("移除")}
     }
    }
   }
  }
 }
 if(show){if(inline)controls()else WorkbenchBottomPanel("提醒输出",onClose={show=false}){controls()}}
 confirm?.let{ticket->
  val choice=ticket.device
  fun use(headset:Boolean){
   if(choice.persistent)saveDefault(choice.key,headset)
   else {
    runCatching{registry.selectTemporaryOutput(choice.key,generation,ticket.service,headset,ticket.epoch)}.onFailure{error="设备连接已变化，请重新选择。"}
   }
   confirm=null
  }
  if(choice.key in state.unclassifiedBluetoothKeys) BluetoothOutputConfirmation(choice.label,choice.persistent,{confirm=null},::use)
  else AlertDialog(
   onDismissRequest={confirm=null},
   title={Text(if(choice.persistent)"设为默认播放设备"else "选择本次连接设备")},
   text={DialogText(if(choice.key==OutputRoutePolicy.SPEAKER)"新的语音提醒将从手机扬声器播放，附近的人可以听到。"
    else if(choice.persistent)"${choice.label}连接后会播放新的语音提醒。请先确认这台设备适合播放提醒。"else "${choice.label}仅用于本次连接。")},
   confirmButton={TextButton(onClick={use(false)}){Text(if(choice.persistent)"设为默认"else "选择")}},
   dismissButton={TextButton(onClick={confirm=null}){Text("取消")}}
  )
 }
}

@Composable fun SilenceTimeoutSettings(){
 val context=LocalContext.current;val prefs=remember{context.getSharedPreferences("settings",0)};val capture by CaptureStatus.state.collectAsState()
 var selected by remember{mutableLongStateOf(SilenceSettingsPolicy.normalized(prefs.getLong("silence_ms",120000)))}
 val generation=remember{prefs.getLong("generation",0)}
 var custom by remember{mutableStateOf((selected/1000).toString())};var error by remember{mutableStateOf("")}
 fun save(value:Long){if(cn.anran.aiassistant.direct.maintenance.OperationGate.busy||cn.anran.aiassistant.direct.maintenance.MaintenanceLedger.pending(context)||prefs.getLong("generation",0)!=generation){error="数据或维护状态已变化，请重新打开设置";return};selected=value;custom=(value/1000).toString();prefs.edit().putLong("silence_ms",value).apply();error=""}

 Text("只影响智能感知开始的对话。下次自动开始或恢复录音时生效。${if(capture.mode in setOf("ACTIVE","OUTPUT_ISOLATED")&&capture.automaticEnd)"本场安静 ${silenceTime(capture.silenceMs/1000)} 后结束。"else "手动开始的对话由你结束。"}自动结束后继续感知，已开始的云端处理可能继续计费。")
 ActionRow{listOf(30L,60L,120L,300L).forEach{seconds->FilterChip(selected=selected==seconds*1000,onClick={save(seconds*1000)},label={Text(silenceTime(seconds))})}}
 OutlinedTextField(value=custom,onValueChange={custom=it;error=""},label={Text("自定义时长（1–3600 秒）")},singleLine=true,isError=error.isNotBlank(),modifier=Modifier.fillMaxWidth(),
  keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(keyboardType=androidx.compose.ui.text.input.KeyboardType.Number))
 TextButton(onClick={val value=SilenceSettingsPolicy.seconds(custom);if(value==null)error="请输入1–3600的整数秒"else save(value)}){Text("保存时长")}
 if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
}
