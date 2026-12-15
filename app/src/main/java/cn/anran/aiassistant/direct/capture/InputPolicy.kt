package cn.anran.aiassistant.direct.capture

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Android type numbers are a platform ABI, never user-facing microphone levels. */
data class InputEndpoint(val id:Int,val type:Int,val name:String,val address:String="",val source:Boolean=true)
data class InputChoice(val key:String,val label:String,val endpointIds:List<Int>)
object InputPolicy {
 const val SYSTEM="system"
 private fun normalized(s:String)=Normalizer.normalize(s,Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
 private fun family(type:Int)=when(type){15->"builtin";3->"wired";11,12,22->"usb";7,26->"bluetooth";else->null}
 fun key(endpoint:InputEndpoint):String? {
  if(!endpoint.source)return null
  val family=family(endpoint.type)?:return null
  if(family=="builtin")return "builtin"
  // Same name without an address is an ambiguous group, not proof of one physical device.
  val identity=normalized(endpoint.address).ifBlank{"name:"+normalized(endpoint.name)}
  val hash=MessageDigest.getInstance("SHA-256").digest("$family\u0000$identity".toByteArray()).joinToString(""){"%02x".format(it)}
  return "$family:$hash"
 }
 fun choices(endpoints:List<InputEndpoint>):List<InputChoice> {
  val groups=endpoints.filter{key(it)!=null}.groupBy{key(it)!!}
  val result=groups.map{(key,ports)->
   val family=family(ports.first().type)!!
   val prefix=when(family){"builtin"->"手机内置麦克风";"wired"->"有线耳机麦克风";"usb"->"USB 麦克风";else->"蓝牙麦克风"}
   val name=ports.sortedBy{it.id}.first().name.filter{!it.isISOControl()}.trim()
   InputChoice(key,if(family=="builtin"||name.isBlank())prefix else "$prefix · $name",ports.map{it.id}.distinct().sorted())
  }.sortedWith(compareBy<InputChoice>{if(it.key=="builtin")0 else 1}.thenBy{it.label}.thenBy{it.key})
  // Identical display names on distinct addresses must remain separately selectable.
  val counts=result.groupingBy{it.label}.eachCount();val seen=mutableMapOf<String,Int>()
  return listOf(InputChoice(SYSTEM,"系统默认",emptyList()))+result.map{
   if(counts[it.label]!!<=1)it else {val index=(seen[it.label]?:0)+1;seen[it.label]=index;it.copy(label="${it.label}（$index）")}
  }
 }
 fun actualLabel(endpoint:InputEndpoint?):String=endpoint?.let{e->choices(listOf(e)).firstOrNull{it.key!=SYSTEM}?.label
  ?:"系统其他输入（类型 ${e.type}）"}?:"系统实际输入待确认"
}

object RotationPolicy {
 const val DEFAULT_MINUTES=30
 val OPTIONS=listOf(15,30,60)
 fun minutes(value:Int)=value.takeIf{it in OPTIONS}?:DEFAULT_MINUTES
 fun limitSamples(value:Int)=minutes(value)*60L*WaveHeader.RATE
 fun shouldRotate(samples:Long,incoming:Int,value:Int):Boolean {
  require(samples>=0&&incoming>=0)
  return samples>0&&(samples+incoming>limitSamples(value)||(samples+incoming)*2>WaveHeader.MAX_DATA)
 }
}
