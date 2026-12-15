package cn.anran.aiassistant.direct.cloud

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Volc v3 native frames: never prepend the NAS application's custom sample header. */
object SpeechProtocol {
 const val MAX_RESPONSE=2*1024*1024
 data class Response(val sequence:Int?,val last:Boolean,val providerCode:Long?,val json:ByteArray){
  internal var rejection=HintRejection.NONE
 }
 /** Native full responses can omit code. The binary error header takes precedence. */
 internal fun failureCode(response:Response,payload:JSONObject):Long?{
  response.providerCode?.let{return it}
  if(!payload.has("code"))return null
  val code=payload.get("code").toString().toLongOrNull()?.takeIf{it in 0..0xffffffffL}
   ?:error("INVALID_SPEECH_STATUS")
  return code.takeUnless{it==0L||it==20000000L}
 }
 private fun gzip(body:ByteArray)=ByteArrayOutputStream().also{out->GZIPOutputStream(out).use{it.write(body)}}.toByteArray()
 fun initial(json:ByteArray):ByteArray {require(json.size<=65536);val body=gzip(json);return ByteBuffer.allocate(12+body.size).put(byteArrayOf(0x11,0x11,0x11,0)).putInt(1).putInt(body.size).put(body).array()}
 fun audio(pcm:ByteArray,sequence:Int,last:Boolean=false):ByteArray {
  require(pcm.size<=6400&&pcm.size%2==0&&sequence>1)
  val body=gzip(pcm)
  return ByteBuffer.allocate(12+body.size).put(byteArrayOf(0x11,if(last)0x23 else 0x21,0x01,0)).putInt(if(last)-sequence else sequence).putInt(body.size).put(body).array()
 }
 fun parse(frame:ByteArray):Response {
  require(frame.size in 8..MAX_RESPONSE)
  val header=(frame[0].toInt() and 15)*4;require(frame[0].toInt() ushr 4==1&&header in 4..frame.size)
  val kind=(frame[1].toInt() and 255) ushr 4;val flags=frame[1].toInt() and 15
  val serialization=(frame[2].toInt() and 255) ushr 4;val compression=frame[2].toInt() and 15
  val input=ByteBuffer.wrap(frame).apply{position(header)}
  var sequence:Int?=null;var code:Long?=null
  when(kind){15->{require(input.remaining()>=8);code=input.int.toLong() and 0xffffffffL};9->{if(flags and 1!=0){require(input.remaining()>=8);sequence=input.int}};else->error("UNSUPPORTED_RESPONSE")}
  require(input.remaining()>=4);val size=input.int;require(size==input.remaining())
  val body=ByteArray(size).also{input.get(it)}
  val raw=when(compression){0->body;1->GZIPInputStream(ByteArrayInputStream(body)).use{stream->
   val out=ByteArrayOutputStream();val buffer=ByteArray(8192)
   while(true){val count=stream.read(buffer);if(count<0)break;require(out.size()+count<=MAX_RESPONSE);out.write(buffer,0,count)};out.toByteArray()
  };else->error("UNSUPPORTED_COMPRESSION")}
  if(code==null)require(serialization==1)
  return Response(sequence,flags and 2!=0,code,if(code==null)raw else byteArrayOf()).also {
   if(code==45000001L&&raw.size<=4096)it.rejection=HintRejection.parse(String(raw,Charsets.UTF_8))
  }
 }
}
