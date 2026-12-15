package cn.anran.aiassistant.direct.capture

import android.content.*
import android.media.*
import android.net.*
import android.os.*
import org.json.*

/** Observers live only during a user-started capture run, including its short isolated output windows. */
class CaptureTelemetry(private val app:Context,private val onNetworkValidated:()->Unit,private val context:()->CaptureEventContext){
 @Volatile private var writer:CaptureEventWriter?=null
 private var devices:AudioDeviceCallback?=null;private var receiver:BroadcastReceiver?=null;private var network:ConnectivityManager.NetworkCallback?=null
 private val handler=Handler(Looper.getMainLooper());private var batteryLevel:Int?=null;private var charging:Boolean?=null
 fun start(){
  writer?.let{it.lifecycle("CAPTURE_STARTED");return}
  batteryLevel=null;charging=null
  val sink=CaptureEventWriter(app,context);writer=sink;sink.lifecycle("RUN_START");sink.lifecycle("CAPTURE_STARTED")
  val callback=object:AudioDeviceCallback(){
   private fun event(values:Array<out AudioDeviceInfo>,add:Boolean){if(writer!==sink)return;sink.offer("DEVICE",JSONObject().put("added_inputs",if(add)values.count{it.isSource}else 0).put("removed_inputs",if(add)0 else values.count{it.isSource}).put("added_outputs",if(add)values.count{it.isSink}else 0).put("removed_outputs",if(add)0 else values.count{it.isSink}))}
   override fun onAudioDevicesAdded(values:Array<out AudioDeviceInfo>){event(values,true)}
   override fun onAudioDevicesRemoved(values:Array<out AudioDeviceInfo>){event(values,false)}
  }
  runCatching{app.getSystemService(AudioManager::class.java).registerAudioDeviceCallback(callback,handler);devices=callback}.onFailure{error(sink,"DEVICE")}
  val battery=object:BroadcastReceiver(){override fun onReceive(c:Context?,intent:Intent?){if(writer!==sink)return
   if(intent?.action==Intent.ACTION_BATTERY_CHANGED){batteryLevel=CaptureEventPolicy.battery(intent.getIntExtra(BatteryManager.EXTRA_LEVEL,-1),intent.getIntExtra(BatteryManager.EXTRA_SCALE,-1));charging=when(intent.getIntExtra(BatteryManager.EXTRA_STATUS,-1)){BatteryManager.BATTERY_STATUS_CHARGING,BatteryManager.BATTERY_STATUS_FULL->true;BatteryManager.BATTERY_STATUS_DISCHARGING,BatteryManager.BATTERY_STATUS_NOT_CHARGING->false;else->null}}
   power(sink)
  }}
  runCatching{val filter=IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply{addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)};if(Build.VERSION.SDK_INT>=33)app.registerReceiver(battery,filter,Context.RECEIVER_NOT_EXPORTED)else app.registerReceiver(battery,filter);receiver=battery;power(sink)}.onFailure{error(sink,"POWER")}
  val manager=app.getSystemService(ConnectivityManager::class.java)
  val order=DefaultNetworkOrder<Network>()
  fun net(state:String,caps:NetworkCapabilities?=null,force:Boolean=false){
   if(writer!==sink)return
   val types=mutableListOf<String>();if(caps!=null){for((type,label) in listOf(NetworkCapabilities.TRANSPORT_WIFI to "WIFI",NetworkCapabilities.TRANSPORT_CELLULAR to "CELLULAR",NetworkCapabilities.TRANSPORT_ETHERNET to "ETHERNET",NetworkCapabilities.TRANSPORT_VPN to "VPN",NetworkCapabilities.TRANSPORT_BLUETOOTH to "BLUETOOTH"))if(caps.hasTransport(type))types+=label;if(types.isEmpty())types+="OTHER"}
   sink.offer("NETWORK",JSONObject().put("state",state).put("transports",JSONArray(types)).put("internet",caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)?:JSONObject.NULL).put("validated",caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)?:JSONObject.NULL).put("metered",caps?.let{!it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}?:JSONObject.NULL),force=force)
  }
  val connectivity=object:ConnectivityManager.NetworkCallback(){
   override fun onAvailable(value:Network){if(writer===sink){order.available(value);net("AVAILABLE",force=true)}}
   override fun onCapabilitiesChanged(value:Network,caps:NetworkCapabilities){
    if(writer!==sink||!order.accepts(value))return
    net("AVAILABLE",caps)
    val validated=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    if(order.validationRestored(value,validated))onNetworkValidated()
   }
   override fun onLost(value:Network){if(writer===sink&&order.lost(value))net("LOST")}
  }
  runCatching{manager.registerDefaultNetworkCallback(connectivity,handler);network=connectivity;if(manager.activeNetwork==null)net("NONE")}.onFailure{error(sink,"NETWORK")}
 }
 private fun error(sink:CaptureEventWriter,component:String){runCatching{sink.offer("OBSERVER_ERROR",JSONObject().put("component",component))}}
 private fun power(sink:CaptureEventWriter){runCatching{val power=app.getSystemService(PowerManager::class.java);sink.offer("POWER",JSONObject().put("level",batteryLevel?:JSONObject.NULL).put("charging",charging?:JSONObject.NULL).put("power_save",power.isPowerSaveMode).put("device_idle",power.isDeviceIdleMode))}.onFailure{error(sink,"POWER")}}
 fun input(request:String,actual:AudioDeviceInfo?){val sink=writer?:return;val family=when{request==InputPolicy.SYSTEM->"SYSTEM";request=="builtin"->"BUILTIN";request.startsWith("wired:")->"WIRED";request.startsWith("usb:")->"USB";request.startsWith("bluetooth:")->"BLUETOOTH";else->"UNKNOWN"};sink.offer("INPUT",JSONObject().put("requested",family).put("actual_type",actual?.type?:JSONObject.NULL).put("matched",if(request==InputPolicy.SYSTEM||actual==null)JSONObject.NULL else InputPolicy.key(AudioInputs.endpoint(actual))==request))}
 fun storage(bytes:Long){writer?.offer("STORAGE",JSONObject().put("status",CaptureEventPolicy.storage(bytes)).put("available_mib",if(bytes<0)JSONObject.NULL else bytes/(1024*1024)))}
 fun health(reason:String){writer?.health(reason)}
 internal fun assistantClock(counts:MeetingPlaybackTiming.Counts,snapshot:CaptureEventContext){
  writer?.offer("ASSISTANT_AUDIO_CLOCK",JSONObject().put("during_reply",counts.duringSpeech)
   .put("outside_reply",counts.outsideSpeech).put("missing_input_clock",counts.noInputClock)
   .put("missing_output_clock",counts.noOutputClock),snapshot,force=true)
 }
 fun lifecycle(stage:String,reason:String="NONE",snapshot:CaptureEventContext?=null){writer?.lifecycle(stage,reason,snapshot)}
 fun checkpoint(frameAge:Long?,wake:Boolean){writer?.offer("CHECKPOINT",JSONObject().put("frame_age_ms",frameAge?:JSONObject.NULL).put("wake_held",wake),force=true)}
 fun close(reason:String){val sink=writer?:return;writer=null
  devices?.let{runCatching{app.getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(it)}.onFailure{error(sink,"DEVICE")}};devices=null
  receiver?.let{runCatching{app.unregisterReceiver(it)}.onFailure{error(sink,"POWER")}};receiver=null
  network?.let{runCatching{app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)}.onFailure{error(sink,"NETWORK")}};network=null
  sink.close(CaptureEventPolicy.reason(reason))
 }
}
