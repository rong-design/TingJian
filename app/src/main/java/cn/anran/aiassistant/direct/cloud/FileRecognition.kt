package cn.anran.aiassistant.direct.cloud

import android.util.JsonReader
import android.util.JsonToken
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class FileResult(val http:Int,val code:String,val body:JSONObject,val rosterRejected:Boolean=false,val hintsRejected:Boolean=false)
internal class VocabularyWithheld : java.io.IOException("VOCABULARY_CHANGED_BEFORE_BODY")
internal class FileSendWithheld(val reason:String):java.io.IOException("FILE_WITHHELD_BEFORE_BODY")

/** Check the phone source after DNS/TLS. Only our first, unwritten body can release a reservation. */
internal fun RequestBody.guardFileSend(check: (() -> String?)?): RequestBody {
 if(check==null)return this
 val body=this
 return object:RequestBody(){
  private val claimed=java.util.concurrent.atomic.AtomicBoolean()
  override fun contentType()=body.contentType()
  override fun contentLength()=body.contentLength()
  override fun isOneShot()=true
  override fun writeTo(sink:okio.BufferedSink){
   if(!claimed.compareAndSet(false,true))throw java.io.IOException("ONE_SHOT_BODY_ALREADY_CLAIMED")
   check()?.let{throw FileSendWithheld(it)}
   body.writeTo(sink)
  }
 }
}

internal fun fileRequestBody(action:String,body:JSONObject,hintsPermit:Long?=null):RequestBody{
 val payload=body.toString().toRequestBody("application/json".toMediaType())
 if(action!="submit")return payload
 if(hintsPermit==null)return CloudNetwork.oneShot(payload)
 // OkHttp can wait for DNS and TLS after registration. Claim this one-shot
 // body only at the write boundary. A later change cannot recall a sent body.
 return object:RequestBody(){
  private val claimed=java.util.concurrent.atomic.AtomicBoolean()
  override fun contentType()=payload.contentType()
  override fun contentLength()=payload.contentLength()
  override fun isOneShot()=true
  override fun writeTo(sink:okio.BufferedSink){
   if(!claimed.compareAndSet(false,true))throw java.io.IOException("ONE_SHOT_BODY_ALREADY_CLAIMED")
   if(!VocabularyDispatch.files.allows(hintsPermit))throw VocabularyWithheld()
   payload.writeTo(sink)
  }
 }
}

internal enum class ImportRecordingType(val speakerVersion: String) {
    AUTO("200"), CALL("200"), MEETING("300");

    companion object {
        /** Only old imports lack recordingType. A display label is never a scene ID. */
        fun fromSnapshot(snapshot: JSONObject?): ImportRecordingType {
            if (snapshot == null) return AUTO
            if (snapshot.has("recordingType")) {
                return entries.firstOrNull { it.name == snapshot.opt("recordingType") } ?: AUTO
            }
            val selection = snapshot.optJSONObject("selection") ?: snapshot
            val main = if (selection.has("mainScene")) selection.opt("mainScene") else selection.opt("main")
            return if (main == "scene-meeting") MEETING else AUTO
        }
    }
}

/** Shared by actual one-shot submission and host-side wire format tests. */
internal fun fileSubmission(
    url: String, corpus: JSONObject? = null, voiceprints: List<String> = emptyList(),
    speakerVersion: String = "200", speakerInfo: Boolean = true, hints: AsrHints = AsrHints.NONE,
): JSONObject {
    require(voiceprints.size <= 50)
    require(corpus == null || hints.empty)
    val request = JSONObject().put("model_name", "bigmodel").put("show_utterances", true)
        .put("enable_speaker_info", speakerInfo).put("enable_ddc", false)
    if (speakerInfo) {
        require(speakerVersion == "200" || speakerVersion == "300")
        request.put("ssd_version", speakerVersion)
    }
    (corpus ?: hints.corpus())?.takeIf { it.length() > 0 }?.let { request.put("corpus", it) }
    if (voiceprints.isNotEmpty()) request.put("voiceprints", JSONArray(voiceprints.map { JSONObject().put("id", it) }))
    return JSONObject().put("user", JSONObject().put("uid", "ai-assistant-direct"))
        .put("audio", JSONObject().put("url", url).put("format", "wav")).put("request", request)
}

class FileRecognition(private val key:String){
 private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).connectTimeout(12,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS).writeTimeout(15,TimeUnit.SECONDS).build().also{CloudNetwork.track(it)}
 private fun call(action:String,id:String,body:JSONObject,voicePermit:Long?=null,automaticVoicePermit:Long?=null,
  configurationPermit:Long?=null,importVoice:ImportVoiceDispatch.Lease?=null,readTranscript:Boolean=false,
  hintsPermit:Long?=null,sendBlock:(()->String?)?=null,beforeDispatch:()->Unit={}):FileResult {
  if(key.isBlank())throw ProviderFailure("SPEECH_KEY_MISSING")
  val builder=Request.Builder().url("https://openspeech.bytedance.com/api/v3/auc/bigmodel/$action")
   .header("X-Api-Key",key).header("X-Api-Resource-Id","volc.seedasr.auc").header("X-Api-Request-Id",id)
  if(action=="submit")builder.header("X-Api-Sequence","-1")
  val request=builder.post(fileRequestBody(action,body,hintsPermit).guardFileSend(sendBlock)).build()
  var ready=false
  try{return FileProviderConfiguration.dispatch.use(configurationPermit){registerConfiguration->
   FileVoiceScope.automatic.use(automaticVoicePermit){registerAutomatic->
   FileVoiceScope.shared.use(voicePermit){register->
   (importVoice?.scope?:FileVoiceScope.automatic).use(importVoice?.permit){registerImport->
   CloudNetwork.execute(client,request){call->
    beforeDispatch();register(call);registerAutomatic(call);registerImport(call);registerConfiguration(call)
    if(hintsPermit!=null&&!VocabularyDispatch.files.allows(hintsPermit))throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
    ready=true
   }.use{
    val status=it.header("X-Api-Status-Code").orEmpty()
    val transcript=if(readTranscript&&it.isSuccessful&&status=="20000000"){
     val body=it.body?:throw ProviderFailure("FILE_RESULT_SHAPE_INVALID")
     JsonReader(body.charStream()).use(::readFileResult)
    }else JSONObject()
    val reasons=if(action=="submit"&&SubmissionPolicy.classify(it.code,status)==SubmissionOutcome.REJECTED)
     listOf(it.header("X-Api-Message").orEmpty(),it.peekBody(4096).string()) else emptyList()
    val rejected=HintRejection.fileRoster(it.code,status,reasons)
    FileResult(it.code,status,transcript,rejected,HintRejection.file(it.code,status,reasons))
   }
   }
   }
   }
  }}catch(block:FileSendWithheld){
   throw ProviderFailure(block.reason)
  }catch(_:VocabularyWithheld){
   // Our own one-shot body rejected its first write, before consuming any bytes.
   throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
  }catch(failure:ProviderFailure){
   if(FileProviderConfiguration.cancelledBeforeExecute(failure,configurationPermit))
    throw ProviderFailure(FileJobResume.PROVIDER_CONFIGURATION_CHANGED)
   if(failure.code==CloudNetwork.CANCELLED_BEFORE_EXECUTE&&importVoice?.allows()==false)
    throw ProviderFailure(FileJobResume.AUTOMATIC_VOICE_OFF)
   throw failure
  }catch(failure:Exception){
   if(!ready)throw failure
   throw ProviderFailure("FILE_${action.uppercase()}_RESULT_UNKNOWN",action=="submit")
  }
 }
 internal fun submit(id:String,url:String,corpus:JSONObject?=null,voiceprints:List<String> = emptyList(),voicePermit:Long?=null,automaticVoicePermit:Long?=null,
  configurationPermit:Long?=null,importVoice:ImportVoiceDispatch.Lease?=null,speakerVersion:String="200",speakerInfo:Boolean=true,
  hints:AsrHints=AsrHints.NONE,hintsPermit:Long?=null,sendBlock:(()->String?)?=null,beforeDispatch:()->Unit):FileResult {
  require(hints.empty || hintsPermit!=null)
  val body=fileSubmission(url,corpus,voiceprints,speakerVersion,speakerInfo,hints)
  return call("submit",id,body,voicePermit,automaticVoicePermit,configurationPermit,importVoice,hintsPermit=hintsPermit,sendBlock=sendBlock,beforeDispatch=beforeDispatch)
 }
 fun query(id:String,configurationPermit:Long,readTranscript:Boolean)=
  call("query",id,JSONObject(),configurationPermit=configurationPermit,readTranscript=readTranscript)

}

// A long recording can return millions of word-level fields. Keep only the provider's
// utterance boundaries, text and speaker labels as the response stream is decoded.
private fun readFileResult(reader:JsonReader):JSONObject {
 val envelope=JSONObject()
 reader.beginObject()
 while(reader.hasNext()){
  if(reader.nextName()!="result"){reader.skipValue();continue}
  when(reader.peek()){
   JsonToken.BEGIN_OBJECT->envelope.put("result",readFileTranscript(reader))
   JsonToken.BEGIN_ARRAY->{
    reader.beginArray()
    if(reader.hasNext()&&reader.peek()==JsonToken.BEGIN_OBJECT)envelope.put("result",readFileTranscript(reader))
    while(reader.hasNext())reader.skipValue()
    reader.endArray()
   }
   else->reader.skipValue()
  }
 }
 reader.endObject()
 if(reader.peek()!=JsonToken.END_DOCUMENT)throw ProviderFailure("FILE_RESULT_SHAPE_INVALID")
 return envelope
}

private fun readFileTranscript(reader:JsonReader):JSONObject {
 val result=JSONObject()
 reader.beginObject()
 while(reader.hasNext()){
  when(val name=reader.nextName()){
   "text"->if(reader.peek()==JsonToken.STRING)result.put(name,reader.nextString()) else reader.skipValue()
   "utterances"->if(reader.peek()==JsonToken.BEGIN_ARRAY){
    val turns=JSONArray()
    reader.beginArray()
    while(reader.hasNext()){
     if(reader.peek()==JsonToken.BEGIN_OBJECT)turns.put(readFileTurn(reader))
     else{reader.skipValue();turns.put(JSONObject.NULL)}
    }
    reader.endArray()
    result.put(name,turns)
   }else reader.skipValue()
   else->reader.skipValue()
  }
 }
 reader.endObject()
 return result
}

private fun readFileTurn(reader:JsonReader):JSONObject {
 val turn=JSONObject()
 reader.beginObject()
 while(reader.hasNext()){
  when(val name=reader.nextName()){
   "text"->if(reader.peek()==JsonToken.STRING)turn.put(name,reader.nextString()) else reader.skipValue()
   "start_time","end_time"->if(reader.peek()==JsonToken.NUMBER)reader.nextString().toLongOrNull()?.let{turn.put(name,it)} else reader.skipValue()
   "additions"->if(reader.peek()==JsonToken.BEGIN_OBJECT){
    val labels=JSONObject()
    reader.beginObject()
    while(reader.hasNext()){
     val key=reader.nextName()
     if(key=="speaker_id"||key=="speaker"){
      when(reader.peek()){
       JsonToken.STRING->labels.put(key,reader.nextString())
       JsonToken.NUMBER->reader.nextString().toLongOrNull()?.let{labels.put(key,it)}
       else->reader.skipValue()
      }
     }else reader.skipValue()
    }
    reader.endObject()
    turn.put(name,labels)
   }else reader.skipValue()
   else->reader.skipValue()
  }
 }
 reader.endObject()
 return turn
}
