package cn.anran.aiassistant.direct.capture

import org.json.JSONArray
import org.json.JSONObject

data class RememberedOutput(val key:String,val label:String)
/** Connection evidence is not actual routing or a private-output grant. */
object OutputPreferencePolicy {
 internal const val TEXT_ONLY="text_only"
 internal fun automaticHeadset(port:OutputEndpoint)=port.sink&&port.type in setOf(3,4,22,23,26)
 internal fun unclassifiedBluetooth(port:OutputEndpoint)=port.sink&&port.type in setOf(7,8)
 internal fun knownBluetoothSpeaker(port:OutputEndpoint,connected:List<OutputEndpoint>):Boolean{
  val key=OutputRoutePolicy.key(port)?:return false
  return connected.any{it.sink&&it.type==27&&OutputRoutePolicy.key(it)==key}
 }
 internal fun conversationCueHeadset(port:OutputEndpoint,connected:List<OutputEndpoint>,confirmedHeadset:Boolean=false):Boolean{
  if(port !in connected||!port.sink||knownBluetoothSpeaker(port,connected))return false
  if(automaticHeadset(port))return true
  if(!unclassifiedBluetooth(port))return false
  if(confirmedHeadset)return true
  val key=OutputRoutePolicy.key(port)?:return false
  return connected.any{automaticHeadset(it)&&OutputRoutePolicy.key(it)==key}
 }
 internal fun selectedHeadset(port:OutputEndpoint,connected:List<OutputEndpoint>,confirmationKey:String?):Boolean =
  conversationCueHeadset(port,connected,confirmationKey!=null&&OutputRoutePolicy.key(port)==confirmationKey)
 internal fun temporaryPorts(endpoints:List<OutputEndpoint>,trusted:Set<String>)=
  endpoints.filter{automaticHeadset(it)||unclassifiedBluetooth(it)||OutputRoutePolicy.isSpeaker(it)||OutputRoutePolicy.key(it) in trusted}
 internal fun temporaryTarget(key:String,endpoints:List<OutputEndpoint>,trusted:Set<String>):OutputEndpoint?{
  if(key==TEXT_ONLY)return null
  val permitted=temporaryPorts(endpoints,trusted)
  return runCatching{OutputRoutePolicy.target(true,key,permitted,setOf(key))}.getOrNull()
 }
 private val keyPattern=Regex("(?:bluetooth|wired|usb-headset):[0-9a-f]{64}")
 fun encode(rows:List<RememberedOutput>):String {
  require(rows.size<=64&&rows.map{it.key}.distinct().size==rows.size)
  return JSONArray(rows.map{require((it.key==OutputRoutePolicy.SPEAKER||keyPattern.matches(it.key))&&it.label.isNotBlank()&&it.label.length<=160&&it.label.none(Char::isISOControl));JSONObject().put("key",it.key).put("label",it.label)}).toString()
 }
 fun decode(text:String):List<RememberedOutput>{require(text.toByteArray(Charsets.UTF_8).size<=40000);val array=JSONArray(text);require(array.length()<=64)
  return (0 until array.length()).map{val o=array.getJSONObject(it);require(o.keys().asSequence().toSet()==setOf("key","label"));RememberedOutput(o.getString("key"),o.getString("label"))}.also{encode(it)}
 }
 fun fingerprint(devices:List<OutputEndpoint>):Set<String> = devices.filter{it.sink&&OutputRoutePolicy.genericType(it.type)}.map{OutputRoutePolicy.key(it)?:"system:${it.type}:${it.id}"}.toSet()
 fun afterRemoval(previous:List<OutputEndpoint>,current:List<OutputEndpoint>,removed:List<OutputEndpoint>):List<OutputEndpoint> {
  if(removed.isEmpty())return current
  val removedIds=removed.map{it.id}.toSet()
  val detached=fingerprint(previous)-fingerprint(previous.filterNot{it.id in removedIds})
  val seenIds=previous.map{it.id}.toSet()
  val replacedPorts=removed.filter{it.id !in seenIds}.mapNotNull{port->
   OutputRoutePolicy.key(port)?.takeIf{key->current.any{it.id !in removedIds&&it.type==port.type&&OutputRoutePolicy.key(it)==key}}
  }
  val lost=detached+replacedPorts
  return current.filterNot{it.id in removedIds||fingerprint(listOf(it)).any(lost::contains)}
 }
 fun notifyTopology(previous:Set<String>,current:Set<String>,notifiedLosses:Set<String>)=
  (current-previous).isNotEmpty()||(previous-current).any{it !in notifiedLosses}
 fun defaultEligible(key:String?,remembered:List<RememberedOutput>,choices:List<OutputChoice>,trusted:Set<String>):Boolean=key!=null&&key in trusted&&remembered.any{it.key==key}&&choices.any{it.key==key&&it.persistent}

 fun reminderTarget(
  endpoints:List<OutputEndpoint>,default:String?,remembered:List<RememberedOutput>,trusted:Set<String>
 ):OutputEndpoint? {
  if(default!=null){
   if(!defaultEligible(default,remembered,OutputRoutePolicy.choices(endpoints),trusted))return null
   return OutputRoutePolicy.target(true,default,endpoints,trusted)
  }
  val safeEndpoints=endpoints.filter(::automaticHeadset)
  val keys=safeEndpoints.mapNotNull(OutputRoutePolicy::key).toSet()
  if(keys.isEmpty())return null
  return OutputRoutePolicy.target(true,OutputRoutePolicy.AUTO,safeEndpoints,keys)
 }
}
