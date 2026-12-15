package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.content.SharedPreferences
import android.media.*
import android.os.*
import cn.anran.aiassistant.direct.maintenance.*
import kotlinx.coroutines.flow.MutableStateFlow

data class DeviceState(
 val generation:Long=0,
 val inputKey:String=InputPolicy.SYSTEM,
 val choices:List<OutputChoice> =emptyList(),
 val trusted:Set<String> =emptySet(),
 val actual:String="尚无实际播放路由",
 val playing:Boolean=false,
 val error:String?=null,
 val remembered:List<RememberedOutput> =emptyList(),
 val defaultOutput:String?=null,
 val reminderOutput:OutputChoice?=null,
 val temporaryOutputKey:String?=null,
 val temporaryOutputChoices:List<OutputChoice> =emptyList(),
 val unclassifiedBluetoothKeys:Set<String> =emptySet(),
 val routeEpoch:Long=0,
)
/** Preferences keep a bounded offline label. Connected devices always use the full platform name. */
internal fun rememberedDeviceLabel(label:String):String {
 if(label.length<=160)return label
 val prefix=label.take(111).dropLastWhile{it.isHighSurrogate()}
 val suffix=label.takeLast(48).dropWhile{it.isLowSurrogate()}
 return "$prefix…$suffix"
}

/** A menu opened for a prior service must not change the output of a later session. */
internal fun canSelectTemporaryOutput(capture:CaptureView,expectedService:String?,currentService:String?,microphoneOwner:String?):Boolean {
 if(expectedService==null)return capture.mode=="OFF" && microphoneOwner==null
 return currentService==expectedService && !capture.inputRecovering && capture.mode in setOf("MONITORING","ACTIVE","PAUSED")
}

internal data class PreparedOutputRoute(val preference:String?,val device:AudioDeviceInfo,val epoch:Long,val followsTemporary:Boolean,
 val privateHeadset:Boolean)
internal data class CueOutputSelection(val preference:String?,val port:OutputEndpoint,val epoch:Long)
internal data class TemporaryReminderOutput(val key:String,val endpoint:OutputEndpoint?,val owner:String?=null,val headsetConfirmed:Boolean=false){
 fun bind(service:String)=if(owner==null)copy(owner=service)else this
 fun release(service:String)=takeUnless{owner==service}
}
/** Local preferences only; audio side effects never hold the registry lock. */
class AudioDeviceState private constructor(private val app:Context){
 private val prefs=app.getSharedPreferences("settings",0);private val manager=app.getSystemService(AudioManager::class.java)
 private val handler=Handler(Looper.getMainLooper())
 private var known=emptyList<OutputEndpoint>();private var token:String?=null
 private var baseline:Set<String>?=null;private var epoch=0L
 private var notifiedRouteLosses=emptySet<String>()
 private var temporaryOutput:TemporaryReminderOutput?=null
 private var watchesOutputs=true
 val state=MutableStateFlow(DeviceState(generation=prefs.getLong("generation",0)))
 private val listener=SharedPreferences.OnSharedPreferenceChangeListener{_,key->if(key=="generation"||key?.startsWith("audio_")==true)handler.post{refresh()}}
 init{
  refresh()
  prefs.registerOnSharedPreferenceChangeListener(listener)
  val callback=object:AudioDeviceCallback(){
   override fun onAudioDevicesAdded(devices:Array<out AudioDeviceInfo>){refresh()}
   override fun onAudioDevicesRemoved(devices:Array<out AudioDeviceInfo>){refresh(devices.map(::endpoint))}
  }
  watchesOutputs=runCatching{manager.registerAudioDeviceCallback(callback,handler)}.isSuccess
  if(!watchesOutputs)refresh()
 }
 fun refresh()=refresh(emptyList())
 private fun refresh(removed:List<OutputEndpoint>){
  val found=runCatching{manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(::endpoint)}
  var notify=false;var mustStop=false;var recheckDefault=false;var generation=0L
  synchronized(this){
   val previous=state.value;generation=prefs.getLong("generation",0)
   val sameGeneration=previous.generation==generation
   if(!sameGeneration){token=null;baseline=null;notifiedRouteLosses=emptySet();temporaryOutput=null;epoch++;mustStop=true}
   val removedOutputs=removed.filter{it.sink}
   val previousPorts=known.filter{it.sink&&OutputRoutePolicy.genericType(it.type)}.toSet()
   known=OutputPreferencePolicy.afterRemoval(known,found.getOrDefault(emptyList()),removedOutputs)
   val currentPorts=known.filter{it.sink&&OutputRoutePolicy.genericType(it.type)}.toSet()
   val fingerprint=OutputPreferencePolicy.fingerprint(known);val old=baseline
   val changed=old!=null&&old!=fingerprint;baseline=fingerprint
   if(changed){
    notify=OutputPreferencePolicy.notifyTopology(old.orEmpty(),fingerprint,notifiedRouteLosses)
    notifiedRouteLosses-=old.orEmpty()-fingerprint
   }
   if(old!=null&&previousPorts!=currentPorts||found.isFailure){epoch++;mustStop=true}
   val choices=OutputRoutePolicy.choices(known)
   val trustedSetting=runCatching{prefs.getStringSet("audio_output_confirmed",emptySet()).orEmpty().toSet()}
   val defaultSetting=runCatching{prefs.getString("audio_output_default",null)}
   val remembered=runCatching{OutputPreferencePolicy.decode(prefs.getString("audio_output_remembered","[]")?:"[]")}
   val outputSettingsReadable=trustedSetting.isSuccess&&defaultSetting.isSuccess&&remembered.isSuccess
   if(!outputSettingsReadable){epoch++;mustStop=true}
   val default=defaultSetting.getOrNull()
   val trusted=trustedSetting.getOrDefault(emptySet())
   val rememberedRows=remembered.getOrDefault(emptyList())
   if(removedOutputs.isNotEmpty()&&default!=null&&default !in fingerprint&&found.isSuccess){
    recheckDefault=default in OutputPreferencePolicy.fingerprint(found.getOrThrow())
   }
   val permitted=OutputPreferencePolicy.temporaryPorts(known,trusted)
   val temporary=temporaryOutput
   if(temporary?.endpoint!=null&&temporary.endpoint !in permitted){
    temporaryOutput=temporary.copy(key=OutputPreferencePolicy.TEXT_ONLY,endpoint=null)
    epoch++;mustStop=true
   }
   val reminderPort=if(watchesOutputs&&found.isSuccess&&outputSettingsReadable){
    if(temporaryOutput==null)OutputPreferencePolicy.reminderTarget(known,default,rememberedRows,trusted)
    else temporaryOutput?.endpoint
   }else null
   state.value=DeviceState(
    generation=generation,
    inputKey=prefs.getString("audio_input_key",InputPolicy.SYSTEM)?:InputPolicy.SYSTEM,
    choices=choices, trusted=trusted, remembered=rememberedRows, defaultOutput=default,
    actual=if(sameGeneration)previous.actual else "尚无实际播放路由",
    playing=previous.playing&&sameGeneration,
    error=if(!watchesOutputs||found.isFailure||!outputSettingsReadable)"输出设备或常用配置无法读取，保持文字提醒"else null,
    reminderOutput=reminderPort?.let{port->choices.firstOrNull{port.id in it.ids}},
    temporaryOutputKey=temporaryOutput?.key,
    temporaryOutputChoices=choices.filter{choice->permitted.any{it.id in choice.ids}},
    unclassifiedBluetoothKeys=choices.filter{choice->
     known.any{it.id in choice.ids && OutputPreferencePolicy.unclassifiedBluetooth(it) && !OutputPreferencePolicy.knownBluetoothSpeaker(it,known)}&&
      known.none{it.id in choice.ids && OutputPreferencePolicy.automaticHeadset(it)}
    }.mapTo(mutableSetOf()){it.key},
    routeEpoch=epoch,
   )
  }
  if(mustStop)stopOutputs("OUTPUT_DEVICES_CHANGED")
  if(notify)ReminderHaptics.deviceChanged(app,generation)
  if(recheckDefault)handler.post{refresh()}
 }
 private fun guard(generation:Long){check(!OperationGate.busy&&!MaintenanceLedger.pending(app)&&prefs.getLong("generation",0)==generation)}
 private fun stopOutputs(reason:String){OutputIsolation.broker.cancelAll(reason);cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop();cn.anran.aiassistant.direct.strategy.VoiceOutputAudition.stop();LocalPlayback.interrupt()}
 private fun stopReminderOutputs(reason:String){
  OutputIsolation.broker.cancelAll(reason,OutputKind.PRIVATE_REMINDER)
  OutputIsolation.broker.cancelAll(reason,OutputKind.WAKE_REPLY)
  cn.anran.aiassistant.direct.strategy.PrivateReminderAudio.stop()
  cn.anran.aiassistant.direct.strategy.VoiceOutputAudition.stop()
 }
 fun input(key:String,generation:Long){OperationGate.shared{synchronized(this){
  guard(generation);val devices=AudioInputs.devices(manager).map(AudioInputs::endpoint);val choice=InputPolicy.choices(devices).single{it.key==key};val edit=prefs.edit().putString("audio_input_key",key)
  if(InputPriorityPolicy.persistent(choice,devices))edit.putString("audio_input_priorities",InputPriorityPolicy.encode(InputPriorityPolicy.promote(inputPriorities(),RememberedInput(key,rememberedDeviceLabel(choice.label)))))
  check(edit.commit());state.value=state.value.copy(inputKey=key)
 }}}
 fun inputPriorities()=runCatching{InputPriorityPolicy.decode(prefs.getString("audio_input_priorities","[]")?:"[]")}.getOrDefault(emptyList())
 fun prioritizeInput(key:String,delta:Int?,generation:Long){OperationGate.shared{synchronized(this){guard(generation);val rows=inputPriorities();val next=if(delta==null)rows.filter{it.key!=key}else InputPriorityPolicy.move(rows,key,delta);val edit=prefs.edit().putString("audio_input_priorities",InputPriorityPolicy.encode(next));if(delta==null&&state.value.inputKey==key){edit.putString("audio_input_key",InputPolicy.SYSTEM);state.value=state.value.copy(inputKey=InputPolicy.SYSTEM)};check(edit.commit())}}}
 fun default(key:String?,generation:Long,headsetConfirmed:Boolean=false){OperationGate.shared{
  refresh();val changed=synchronized(this){
   guard(generation)
   check(state.value.error==null)
   val confirmedKey=prefs.getString("audio_output_default_headset",null)
   val nextConfirmed=key?.takeIf{headsetConfirmed && it in state.value.unclassifiedBluetoothKeys}
   if(state.value.defaultOutput==key&&temporaryOutput==null&&confirmedKey==nextConfirmed)return@synchronized false
   val edit=prefs.edit()
   if(nextConfirmed==null)edit.remove("audio_output_default_headset")else edit.putString("audio_output_default_headset",nextConfirmed)
   if(key==null){
    edit.remove("audio_output_default").putString("audio_output_key",OutputRoutePolicy.AUTO)
   }else{
    val selected=state.value.choices.single{it.key==key&&it.persistent}
    val remembered=state.value.remembered.filter{it.key!=key}+RememberedOutput(key,rememberedDeviceLabel(selected.label))
    edit.putString("audio_output_default",key).putString("audio_output_key",key)
     .putStringSet("audio_output_confirmed",prefs.getStringSet("audio_output_confirmed",emptySet()).orEmpty()+key)
     .putString("audio_output_remembered",OutputPreferencePolicy.encode(remembered))
   }
   check(edit.commit())
   temporaryOutput=null
   epoch++;notifiedRouteLosses=emptySet()
   state.value=state.value.copy(defaultOutput=key,reminderOutput=null)
   true
  }
  if(changed)stopOutputs("DEFAULT_OUTPUT_CHANGED")
  refresh()
 }}
 internal fun selectTemporaryOutput(key:String?,generation:Long,service:String?=null,headsetConfirmed:Boolean=false,expectedEpoch:Long?=null){OperationGate.shared{
  refresh()
  val changed=synchronized(this){
   guard(generation)
   check(state.value.generation==generation&&state.value.error==null)
   check(expectedEpoch==null||expectedEpoch==epoch)
   check(canSelectTemporaryOutput(CaptureStatus.state.value,service,CaptureStatus.service.get(),CaptureStatus.owner.get()))
   val next=key?.let{
    val endpoint=OutputPreferencePolicy.temporaryTarget(key,known,state.value.trusted)
    check(key==OutputPreferencePolicy.TEXT_ONLY||endpoint!=null)
    TemporaryReminderOutput(key,endpoint,owner=service,headsetConfirmed=headsetConfirmed&&key in state.value.unclassifiedBluetoothKeys)
   }
   if(temporaryOutput==next)false else{
    temporaryOutput=next;epoch++;notifiedRouteLosses=emptySet()
    state.value=state.value.copy(reminderOutput=null)
    true
   }
  }
  if(changed)stopReminderOutputs("TEMPORARY_OUTPUT_CHANGED")
  refresh()
 }}
 @Synchronized private fun bindTemporaryOutput(owner:String){
  temporaryOutput=temporaryOutput?.bind(owner)
 }
 private fun releaseTemporaryOutput(owner:String){
  val changed=synchronized(this){
   val next=temporaryOutput?.release(owner)
   if(next===temporaryOutput)false else{
    temporaryOutput=next;epoch++;state.value=state.value.copy(reminderOutput=null);true
   }
  }
  if(changed){stopReminderOutputs("TEMPORARY_OUTPUT_ENDED");refresh()}
 }
 fun revoke(key:String,generation:Long){OperationGate.shared{
  synchronized(this){guard(generation);notifiedRouteLosses=emptySet();epoch++;val edit=prefs.edit().putStringSet("audio_output_confirmed",prefs.getStringSet("audio_output_confirmed",emptySet()).orEmpty()-key).putString("audio_output_remembered",OutputPreferencePolicy.encode(state.value.remembered.filter{it.key!=key}));if(prefs.getString("audio_output_default",null)==key)edit.remove("audio_output_default");if(prefs.getString("audio_output_key",null)==key)edit.putString("audio_output_key",OutputRoutePolicy.AUTO);check(edit.commit())
   temporaryOutput=temporaryOutput?.let{if(it.key==key)it.copy(key=OutputPreferencePolicy.TEXT_ONLY,endpoint=null)else it}
  }
  stopOutputs("OUTPUT_CONFIRMATION_REVOKED");refresh()
 }}
 @Synchronized internal fun blockLostRoute(id:String,generation:Long,prepared:PreparedOutputRoute,routes:Set<OutputEndpoint>):Boolean {
  if(!current(prepared,generation)||token?.let{it!=id}==true)return false
  epoch++
  val losses=OutputPreferencePolicy.fingerprint(routes.toList())
  val notify=!notifiedRouteLosses.containsAll(losses)
  notifiedRouteLosses+=losses
  return notify||losses.isEmpty()
 }
 @Synchronized internal fun targetReminder(generation:Long,followsTemporary:Boolean=true):PreparedOutputRoute{
  guard(generation)
  val selected=reminderSelection(generation,followsTemporary)
  val actual=manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).single{endpoint(it)==selected.port}
  return PreparedOutputRoute(selected.preference,actual,selected.epoch,followsTemporary,selectedHeadset(selected,followsTemporary))
 }
 private fun reminderSelection(generation:Long,followsTemporary:Boolean):CueOutputSelection{
  check(state.value.error==null&&state.value.generation==generation)
  val default=prefs.getString("audio_output_default",null)
  check(default==state.value.defaultOutput)
  val temporary=temporaryOutput.takeIf{followsTemporary}
  val selected=(if(temporary==null)OutputPreferencePolicy.reminderTarget(known,default,state.value.remembered,state.value.trusted)else temporary.endpoint)
   ?:error("NO_REMINDER_OUTPUT")
  return CueOutputSelection(temporary?.key?:default,selected,epoch)
 }
 private fun selectedHeadset(selection:CueOutputSelection,followsTemporary:Boolean):Boolean{
  val temporary=temporaryOutput.takeIf{followsTemporary}
  val confirmedKey=if(temporary!=null)temporary.key.takeIf{temporary.headsetConfirmed}
   else prefs.getString("audio_output_default_headset",null)?.takeIf{it==selection.preference}
  return OutputPreferencePolicy.selectedHeadset(selection.port,known,confirmedKey)
 }
 @Synchronized internal fun conversationCueSelection(generation:Long):CueOutputSelection{
  val selection=reminderSelection(generation,true)
  check(selectedHeadset(selection,true)){"NO_CONNECTED_HEADSET"}
  return selection
 }
 @Synchronized internal fun targetConversationCue(generation:Long,expected:CueOutputSelection):PreparedOutputRoute{
  check(conversationCueSelection(generation)==expected){"HEADSET_SELECTION_CHANGED"}
  return targetReminder(generation)
 }
 @Synchronized internal fun current(prepared:PreparedOutputRoute,generation:Long):Boolean{
  if(prepared.epoch!=epoch||state.value.error!=null||prefs.getLong("generation",0)!=generation||state.value.generation!=generation)return false
  val temporary=temporaryOutput.takeIf{prepared.followsTemporary}
  return (temporary?.key?:prefs.getString("audio_output_default",null))==prepared.preference
 }
 @Synchronized internal fun observed(id:String,devices:Set<OutputEndpoint>,generation:Long,prepared:PreparedOutputRoute){guard(generation);check(current(prepared,generation));token=id;state.value=state.value.copy(playing=true,actual=devices.joinToString(" / "){it.name.filter{c->!c.isISOControl()}.take(80).ifBlank{"系统输出"}})}
 @Synchronized fun stopped(id:String){if(token==id){token=null;state.value=state.value.copy(playing=false)}}
 fun forget(){stopOutputs("AUDIO_DEVICE_SPACE_RESET");synchronized(this){token=null;baseline=null;notifiedRouteLosses=emptySet();temporaryOutput=null;epoch++;state.value=DeviceState(generation=prefs.getLong("generation",0))}}
 companion object {
  @Volatile private var instance:AudioDeviceState?=null
  fun get(context:Context)=instance?:synchronized(this){instance?:AudioDeviceState(context.applicationContext).also{instance=it}}
  internal fun bindTemporaryOutput(owner:String){instance?.bindTemporaryOutput(owner)}
  internal fun currentRegistry():AudioDeviceState?=instance
  internal fun releaseTemporaryOutput(owner:String){instance?.releaseTemporaryOutput(owner)}
  fun endpoint(d:AudioDeviceInfo)=OutputEndpoint(d.id,d.type,d.productName?.toString().orEmpty(),if(Build.VERSION.SDK_INT>=28)runCatching{d.address}.getOrDefault("") else "",d.isSink)
  fun routed(track:AudioTrack):List<AudioDeviceInfo> = if(Build.VERSION.SDK_INT>=36){val raw=AudioRouting::class.java.getMethod("getRoutedDevices").invoke(track) as? List<*>?:error("OUTPUT_ROUTES_UNAVAILABLE");require(raw.all{it is AudioDeviceInfo});raw.filterIsInstance<AudioDeviceInfo>()}else listOfNotNull(track.routedDevice)
 }
}
