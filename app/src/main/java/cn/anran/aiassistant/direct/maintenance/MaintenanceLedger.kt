package cn.anran.aiassistant.direct.maintenance
import android.content.Context
import android.util.AtomicFile
import org.json.*
import java.io.File

/** Outside business backup/clear tables; no raw names, transcripts or credentials. */
object MaintenanceLedger {
 private fun file(context:Context,name:String)=AtomicFile(File(context.filesDir,"maintenance/$name").also{it.parentFile!!.mkdirs()})
 @Synchronized internal fun read(context:Context,name:String):String? {require(name in names);val value=file(context,name);if(!value.baseFile.exists()&&!File(value.baseFile.path+".bak").exists())return null;return value.openRead().use{input->val out=java.io.ByteArrayOutputStream();val bytes=ByteArray(8192);while(true){val n=input.read(bytes);if(n<0)break;check(out.size()+n<=16*1024*1024);out.write(bytes,0,n)};String(out.toByteArray(),Charsets.UTF_8)}}
 @Synchronized internal fun write(context:Context,name:String,value:String){require(name in names&&value.toByteArray().size<=16*1024*1024);val atomic=file(context,name);val stream=atomic.startWrite();try{stream.write(value.toByteArray());atomic.finishWrite(stream)}catch(error:Exception){atomic.failWrite(stream);throw error}}
 private val names=setOf("fences.json","lineage.json","cloud-references.json","restore.json","clear.json","last-clear.json","cleanup-jobs.json")
 fun fences(context:Context)=BackupManifest.longMap(read(context,"fences.json")?.let{JSONObject(it)})
 fun lineage(context:Context)=BackupManifest.longMap(read(context,"lineage.json")?.let{JSONObject(it)})
 @Synchronized fun mergeFences(context:Context,values:Map<String,Long>){write(context,"fences.json",BackupManifest.mapJson(RestorePolicy.mergeFences(fences(context),values)).toString())}
 @Synchronized fun mergeLineage(context:Context,values:Map<String,Long>){write(context,"lineage.json",BackupManifest.mapJson(RestorePolicy.mergeFences(lineage(context),values)).toString())}
 fun refs(context:Context):JSONArray=(read(context,"cloud-references.json")?.let{JSONArray(it)}?:JSONArray()).also{for(i in 0 until it.length())CloudReferencePolicy.validate(it.getJSONObject(i))}
 @Synchronized fun addRefs(context:Context,values:JSONArray){write(context,"cloud-references.json",CloudReferencePolicy.merge(refs(context),values).toString())}
 fun pending(context:Context)=runCatching{restore(context)!=null||clear(context)!=null}.getOrDefault(true)
 fun restore(context:Context):JSONObject?=read(context,"restore.json")?.let{JSONObject(it)}
 fun restore(context:Context,value:JSONObject){write(context,"restore.json",value.toString())}
 @Synchronized fun clearRestore(context:Context){file(context,"restore.json").delete()}
 fun clear(context:Context):JSONObject?=read(context,"clear.json")?.let{JSONObject(it)}
 fun clear(context:Context,value:JSONObject){write(context,"clear.json",value.toString())}
 @Synchronized fun finishClear(context:Context,value:JSONObject){write(context,"last-clear.json",value.toString());file(context,"clear.json").delete();check(clear(context)==null)}
 @Synchronized fun referenceStatus(context:Context,id:String,status:String){val refs=refs(context);for(i in 0 until refs.length())if(refs.getJSONObject(i).getString("id")==id){refs.getJSONObject(i).put("status",status);CloudReferencePolicy.validate(refs.getJSONObject(i))};write(context,"cloud-references.json",refs.toString())}
}
