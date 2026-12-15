package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import cn.anran.aiassistant.direct.data.ConversationDeletionData
import cn.anran.aiassistant.direct.data.LocalStore
import org.json.*

/** Only opaque columns are read. Imported historical references remain separately unapproved. */
object ClearReferences {
 fun collect(context:Context,operationId:String,logical:String?=null):JSONArray {
  val database=LocalStore.get(context).openHelper.readableDatabase;val refs=JSONArray()
  val recordings="SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?"
  val sampleScope=if(logical==null)""else " AND s.recordingId IN ($recordings) AND NOT (${ConversationDeletionData.registeredSample("s.")})"
  val jobScope=if(logical==null)""else " AND recordingId IN ($recordings)"
  val args=logical?.let{arrayOf(it)}?:emptyArray<String>()
  fun add(kind:String,data:Map<String,String?>){CloudReferencePolicy.reference(kind,operationId,data)?.let{require(refs.length()<50000);refs.put(it)}}
  if(logical==null)database.query("SELECT alias,voiceConfigId,providerId,state FROM voice_groups WHERE state!='RESTORED_REFERENCE'").use{cursor->while(cursor.moveToNext()){
   if(!cursor.isNull(2)||cursor.getString(3) in setOf("CREATING","UNKNOWN","UNKNOWN_REPLACED_BY_USER"))add("GROUP_UNKNOWN",mapOf("groupAlias" to cursor.getString(0),"voiceConfigId" to cursor.getString(1),"groupId" to if(cursor.isNull(2))null else cursor.getString(2)))
  }}
  database.query("SELECT s.alias,s.voiceConfigId,s.providerId,s.providerCandidates,s.submitAt,s.objectKey,s.objectConfigId,g.providerId FROM voice_samples s LEFT JOIN voice_groups g ON g.id=s.groupId WHERE s.state!='RESTORED_REVIEW'"+sampleScope,args).use{cursor->while(cursor.moveToNext()){
   fun value(index:Int)=if(cursor.isNull(index))null else cursor.getString(index)
   val base=mapOf("alias" to value(0),"voiceConfigId" to value(1),"groupId" to value(7))
   if(!cursor.isNull(2)||!cursor.isNull(4))add("VOICE",base+("providerId" to value(2)))
   val candidates=JSONArray(value(3)?:"[]");require(candidates.length()<=50);for(i in 0 until candidates.length())add("VOICE",base+("providerId" to candidates.getString(i)))
   if(!cursor.isNull(5))add("OBJECT",mapOf("objectKey" to value(5),"objectConfigId" to value(6)))
  }}
  database.query("SELECT objectKey,configId,requestId FROM cloud_jobs WHERE state!='RESTORED_HISTORY'"+jobScope,args).use{cursor->while(cursor.moveToNext()){
   val config=if(cursor.isNull(1))null else cursor.getString(1)
   if(!cursor.isNull(0))add("OBJECT",mapOf("objectKey" to cursor.getString(0),"objectConfigId" to config))
   if(!cursor.isNull(2))add("FILE_REQUEST",mapOf("requestId" to cursor.getString(2),"objectConfigId" to config))
  }}
  return CloudReferencePolicy.merge(JSONArray(),refs)
 }
}
