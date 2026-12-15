package cn.anran.aiassistant.direct.ui

import android.media.AudioDeviceCallback
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger

/** One Material surface; list only physical source groups, never raw platform port levels. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun AudioInputSettings(inline:Boolean=false,settingsRow:Boolean=false,onSystemAudioEnabled:()->Unit){
 val context=LocalContext.current
 val manager=remember{context.getSystemService(AudioManager::class.java)}
 val shared=remember{AudioDeviceState.get(context)}
 val deviceState by shared.state.collectAsState()
 val selected=deviceState.inputKey
 val (choices,scanError)=rememberInputChoices(manager)
 var error by remember{mutableStateOf("")}
 var show by remember(inline){mutableStateOf(inline)}
 val capture by CaptureStatus.state.collectAsState()
 var priority by remember{mutableStateOf(shared.inputPriorities())}
 val systemAudio=rememberSystemAudioSelected(deviceState.generation)
 val deviceLabel=choices.firstOrNull{it.key==selected}?.label
  ?:priority.firstOrNull{it.key==selected}?.let{"${it.label} · 未连接"}?:"已选设备未连接"
 val selectedLabel=if(systemAudio)"$deviceLabel +系统内声音"else deviceLabel
 if(settingsRow){
  val detail=if(capture.receiving&&capture.input!=deviceLabel)"正在使用 ${capture.input}" else ""
  SettingRow("录音输入",selectedLabel.replace("手机内置麦克风","手机麦克风"),Icons.Outlined.Mic,detail){show=true}
 }else{
  if(!inline)OutlinedButton(onClick={show=true},modifier=Modifier.fillMaxWidth()){Text("录音输入：$selectedLabel")}
  Text("当前请求 · ${capture.inputRequest}　实际输入 · ${capture.input}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 }
 if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
 scanError?.let{Text(it,color=MaterialTheme.colorScheme.error)}
 val controls:@Composable ()->Unit={
  Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)){
   if(inline)Text("选择录音输入",style=MaterialTheme.typography.titleLarge)
   Text("选择后立即保存。外设不可用时按优先级切换，最后使用手机麦克风。",style=MaterialTheme.typography.bodySmall)
   if(choices.none{it.key==selected})Text("所选外设未连接。将按顺序尝试常用设备，最后使用手机麦克风。",style=MaterialTheme.typography.bodySmall)
   choices.forEach{choice->Row(Modifier.fillMaxWidth().selectable(selected==choice.key,role=Role.RadioButton,onClick={runCatching{shared.input(choice.key,deviceState.generation)}.onSuccess{priority=shared.inputPriorities();if(!inline)show=false}.onFailure{error="数据或维护状态已变化，请重新打开设备选择"}}).padding(vertical=12.dp),horizontalArrangement=Arrangement.spacedBy(12.dp)){
    RadioButton(selected=selected==choice.key,onClick=null)
    Text(choice.label,Modifier.weight(1f))
   }}
   HorizontalDivider()
   SystemAudioOption(deviceState.generation,systemAudio,onSystemAudioEnabled=onSystemAudioEnabled)
   Text("常用输入优先级",style=MaterialTheme.typography.titleSmall)
   Text("优先使用上方选中的设备。自动选择时按以下顺序尝试，最后使用手机麦克风。无法区分的外设只在本次使用。切换时若有中断，会记在历史中。",style=MaterialTheme.typography.bodySmall)
   fun change(key:String,delta:Int?){runCatching{shared.prioritizeInput(key,delta,deviceState.generation)}.onSuccess{priority=shared.inputPriorities()}.onFailure{error="优先级未保存，请重新打开设置"}}
   priority.forEachIndexed{i,row->Column{
    val connected=choices.any{it.key==row.key}
    Text("${i+1}. ${row.label}${if(!connected)" · 未连接"else ""}",style=MaterialTheme.typography.bodyMedium,
     color=if(connected)LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=.6f))
    ActionRow{TextButton(enabled=i>0,onClick={change(row.key,-1)}){Text("上移")};TextButton(enabled=i<priority.lastIndex,onClick={change(row.key,1)}){Text("下移")};TextButton(onClick={change(row.key,null)}){Text("从常用移除")}}
   }}
   if(priority.isEmpty())Text("选择有稳定标识的外设后加入常用列表。",style=MaterialTheme.typography.bodySmall)

  }
 }
 if(show){if(inline)controls()else WorkbenchBottomPanel("录音输入",onClose={show=false}){controls()}}
}

@Composable internal fun rememberInputChoices(manager:AudioManager):Pair<List<InputChoice>,String?>{
 var choices by remember(manager){mutableStateOf(emptyList<InputChoice>())}
 var error by remember(manager){mutableStateOf<String?>(null)}
 DisposableEffect(manager){
  fun refresh(){runCatching{AudioInputs.choices(manager)}.onSuccess{choices=it;error=null}.onFailure{
   choices=emptyList();error="暂时无法读取输入设备"
  }}
  val callback=object:AudioDeviceCallback(){
   override fun onAudioDevicesAdded(addedDevices:Array<out AudioDeviceInfo>){refresh()}
   override fun onAudioDevicesRemoved(removedDevices:Array<out AudioDeviceInfo>){refresh()}
  }
  refresh()
  val registered=runCatching{manager.registerAudioDeviceCallback(callback,Handler(Looper.getMainLooper()))}.isSuccess
  onDispose{if(registered)manager.unregisterAudioDeviceCallback(callback)}
 }
 return choices to error
}

internal const val SYSTEM_AUDIO_DENIED = "系统声音未授权，仅使用麦克风。"

@Composable internal fun rememberSystemAudioSelected(generation:Long):Boolean{
 val context=LocalContext.current
 val settings=remember(context){context.getSharedPreferences("settings",0)}
 fun readSelection()=Build.VERSION.SDK_INT>=29&&settings.getBoolean(SystemAudioMix.PREFERENCE,false)
 var selected by remember(settings,generation){mutableStateOf(readSelection())}
 DisposableEffect(settings,generation){
  val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,key->
   if(key==null||key==SystemAudioMix.PREFERENCE)selected=readSelection()
  }
  settings.registerOnSharedPreferenceChangeListener(listener)
  selected=readSelection()
  onDispose{settings.unregisterOnSharedPreferenceChangeListener(listener)}
 }
 return selected
}

@Composable internal fun SystemAudioOption(generation:Long,systemAudio:Boolean,compact:Boolean=false,onSystemAudioEnabled:()->Unit){
 val context=LocalContext.current
 val settings=remember(context){context.getSharedPreferences("settings",0)}
 val systemAudioState by CaptureStatus.systemAudio.collectAsState()
 var error by remember(generation){mutableStateOf(false)}
 CheckOption("录制系统内的声音",systemAudio&&Build.VERSION.SDK_INT>=29,enabled=Build.VERSION.SDK_INT>=29){enabled->
  error=runCatching{OperationGate.shared{
   check(settings.getLong("generation",0)==generation&&!MaintenanceLedger.pending(context))
   check(settings.edit().putBoolean(SystemAudioMix.PREFERENCE,enabled).commit())
  }}.onSuccess{if(enabled)onSystemAudioEnabled()}.isFailure
 }
 if(compact&&!error&&!systemAudio&&Build.VERSION.SDK_INT>=29)return
 Text(when{
  error->"录音选项未保存，请重新打开设备选择。"
  Build.VERSION.SDK_INT<29->"需要 Android 10 或更高版本。"
  systemAudio&&systemAudioState==SystemAudioState.DENIED->SYSTEM_AUDIO_DENIED
  systemAudio&&systemAudioState==SystemAudioState.RECORDING->"系统媒体采集已开启，允许录制的声音会与麦克风一起保存。"
  systemAudio&&systemAudioState==SystemAudioState.READY->"已获系统授权，开始对话录音时接入。"
  systemAudio&&systemAudioState==SystemAudioState.UNAVAILABLE->"系统声音已停止或不可用，麦克风继续录音。"
  else->"勾选后需要系统授权。录入允许采集的媒体声音与麦克风，电话等受保护通话由系统决定。"
 },style=MaterialTheme.typography.bodySmall,color=if(error)MaterialTheme.colorScheme.error else LocalContentColor.current)
}

@Composable fun RecordingRotationSettings(){
 val context=LocalContext.current
 val prefs=remember{context.getSharedPreferences("settings",0)}
 var minutes by remember{mutableIntStateOf(RotationPolicy.minutes(prefs.getInt("recording_rotation_minutes",RotationPolicy.DEFAULT_MINUTES)))}

 Text("每 $minutes 分钟保存一段，整场对话仍显示在一起。下次开始或继续录音时生效。",style=MaterialTheme.typography.bodySmall)
 ActionRow{
  RotationPolicy.OPTIONS.forEach{value->FilterChip(selected=minutes==value,onClick={minutes=value;prefs.edit().putInt("recording_rotation_minutes",value).apply()},label={Text("$value 分钟")})}
 }
}
