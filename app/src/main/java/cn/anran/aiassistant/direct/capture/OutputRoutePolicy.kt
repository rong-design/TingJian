package cn.anran.aiassistant.direct.capture

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

data class OutputEndpoint(val id:Int,val type:Int,val name:String,val address:String="",val sink:Boolean=true)
data class OutputChoice(val key:String,val label:String,val ids:List<Int>,val persistent:Boolean)
object OutputRoutePolicy {
 const val AUTO="auto_private"
 const val SPEAKER="builtin_speaker"
 private const val SPEAKER_TYPE=2
 private val bluetoothTypes=setOf(7,8,23,26,27)
 private val placeholderBluetoothAddresses=setOf("000000000000","020000000000","ffffffffffff")
 fun isSpeaker(endpoint:OutputEndpoint)=endpoint.sink&&endpoint.type==SPEAKER_TYPE
 fun silentProbeMillis(type:Int)=if(type in setOf(7,8,23,26,27))2500L else 500L
 fun privateType(type:Int)=type in setOf(3,4,7,8,11,22,23,26,27)
 fun genericType(type:Int)=privateType(type)||type in setOf(1,2,11,12)
 private fun clean(value:String)=Normalizer.normalize(value,Normalizer.Form.NFKC).filter{!it.isISOControl()}.trim().lowercase(Locale.ROOT)
 private fun stableAddress(port:OutputEndpoint):String {
  val address=clean(port.address)
  if(port.type in bluetoothTypes && address.replace(":","").replace("-","") in placeholderBluetoothAddresses)return ""
  return address
 }
 fun key(e:OutputEndpoint):String? {
  if(isSpeaker(e))return SPEAKER
  if(!e.sink||!privateType(e.type))return null
  val family=when(e.type){7,8,23,26,27->"bluetooth";11,22->"usb-headset";else->"wired"}
  val address=stableAddress(e)
  val identity=address.ifBlank{"connection:${e.id}:${clean(e.name)}"}
  return "$family:"+MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
 }
 fun choices(endpoints:List<OutputEndpoint>):List<OutputChoice> = endpoints.filter{key(it)!=null}.groupBy{key(it)!!}.map{(key,ports)->
  val e=ports.minBy{it.id};val name=e.name.filter{!it.isISOControl()}.trim()
  val family=when(e.type){SPEAKER_TYPE->"手机扬声器";7,8,23,26->"蓝牙音频设备";27->"蓝牙音箱";11->"USB 音频设备";22->"USB 耳机";else->"有线耳机"}
  OutputChoice(key,if(key==SPEAKER||name.isBlank())family else "$family · $name",ports.map{it.id}.sorted(),key==SPEAKER||ports.all{stableAddress(it).isNotBlank()})
 }.sortedWith(compareBy<OutputChoice>{if(it.key.startsWith("bluetooth:"))0 else 1}.thenBy{it.label}.thenBy{it.key}).let{rows->
  val duplicate=rows.groupingBy{it.label}.eachCount();val seen=mutableMapOf<String,Int>()
  rows.map{if(duplicate[it.label]==1)it else{val n=(seen[it.label]?:0)+1;seen[it.label]=n;it.copy(label="${it.label}（$n）")}}
 }
 fun target(privateOnly:Boolean,preference:String,endpoints:List<OutputEndpoint>,trusted:Set<String>):OutputEndpoint? {
  if(!privateOnly&&preference==AUTO)return null
  val choices=choices(endpoints);val selected=if(preference==AUTO)choices.firstOrNull{it.key!=SPEAKER&&it.key in trusted}else choices.firstOrNull{it.key==preference&&it.key in trusted}
  require(selected!=null){"NO_CONFIRMED_PRIVATE_OUTPUT"}
  return endpoints.filter{it.id in selected.ids}.minWith(compareBy<OutputEndpoint>{when(it.type){26->0;8->1;23->2;7->3;else->4}}.thenBy{it.id})
 }
 fun validRoutes(actual:List<OutputEndpoint>,privateOnly:Boolean,target:Int?)=actual.isNotEmpty()&&actual.all{it.sink&&(if(privateOnly)privateType(it.type)&&it.id==target else genericType(it.type)&&(target==null||it.id==target))}
 fun snapshot(actual:List<OutputEndpoint>,privateOnly:Boolean,target:OutputEndpoint?,allowSpeaker:Boolean=false):Set<OutputEndpoint>?{
  if(privateOnly&&allowSpeaker&&target!=null&&isSpeaker(target))
   return actual.takeIf{it.isNotEmpty()&&it.all{port->port==target}}?.toSet()
  if(!validRoutes(actual,privateOnly,target?.id)||target!=null&&actual.any{it!=target})return null
  return actual.toSet()
 }
}
