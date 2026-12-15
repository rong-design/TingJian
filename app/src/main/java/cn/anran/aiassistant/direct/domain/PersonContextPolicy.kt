package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*
import org.json.*
import java.security.MessageDigest

data class PersonContextSource(val recording:String,val id:String,val revision:Int)
data class PersonContextBinding(val source:PersonContextSource,val assignment:IdentityAssignment,val person:Person,val approval:PersonContext)
data class PersonContextSnapshot(val public:JSONObject,val local:JSONObject)
object PersonContextPolicy {
 val fields=listOf("name","aliases","company","position","profession","notes")
 val limits=mapOf("name" to 40,"aliases" to 900,"company" to 120,"position" to 120,"profession" to 120,"notes" to 4000)
 const val MAX_CHARACTERS=6000
 fun values(person:Person)=mapOf("name" to person.name,"aliases" to person.aliases,"company" to person.company,"position" to person.position,"profession" to person.profession,"notes" to person.notes)
 fun select(person:Person,selected:Set<String>):String {require(selected.isNotEmpty()&&selected.all{it in fields});val all=values(person);return JsonCanonical.encode(JSONObject().also{out->fields.filter{it in selected}.forEach{key->val value=all.getValue(key).trim();require(value.isNotBlank()&&value.length<=limits.getValue(key));out.put(key,value)}})}
 fun validate(row:PersonContext){
  BackupManifest.uuid(row.personId);require(row.personRevision>=1&&row.revision>=1&&row.generation>=0&&row.createdAt>=0&&row.updatedAt>=0&&row.approvedAt?.let{it>=0}!=false)
  require(row.state in setOf("ENABLED","DISABLED","STALE","RESTORED_REVIEW")&&(row.state!="ENABLED"||row.approvedAt!=null))
  require(row.fields.toByteArray(Charsets.UTF_8).size<=20000);val json=JSONObject(row.fields);val keys=BackupManifest.keys(json);require(keys.isNotEmpty()&&keys.all{it in fields})
  for(key in keys){val text=BackupManifest.text(json,key,limits.getValue(key));require(text.isNotBlank()&&text==text.trim())}
 }
 fun enabled(person:Person,row:PersonContext,generation:Long,basis:String):Boolean=runCatching{
  validate(row);!person.deleted&&person.mergedInto==null&&row.personId==person.id&&row.generation==generation&&row.state=="ENABLED"&&row.personRevision==person.revision&&row.fields==select(person,BackupManifest.keys(JSONObject(row.fields)))&&(basis=="HUMAN_CONFIRMED"||(basis=="CLOUD_CANDIDATE"&&row.allowCloudCandidate))
 }.getOrDefault(false)
 fun basis(identity:IdentityAssignment)=when{identity.source=="HUMAN"&&identity.state=="CONFIRMED"->"HUMAN_CONFIRMED";identity.source in setOf("CLOUD_FILE","CLOUD_STREAM")&&identity.state=="CLOUD_CANDIDATE"->"CLOUD_CANDIDATE";else->null}
 fun eligible(b:PersonContextBinding,generation:Long)=b.assignment.generation==generation&&b.assignment.utteranceId==b.source.id.substringBefore("#part:")&&b.assignment.sourceRevision==b.source.revision&&b.assignment.personId!=null&&b.assignment.audioStart>=0&&b.assignment.audioEnd>b.assignment.audioStart&&basis(b.assignment)?.let{enabled(b.person,b.approval,generation,it)}==true
 private fun hash(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
 fun fingerprint(public:JSONObject,refs:JSONArray)=hash(JsonCanonical.encode(public)+"|"+JsonCanonical.encode(refs))
 fun snapshotValid(public:JSONObject,local:JSONObject,generation:Long):Boolean=runCatching{
  require(BackupManifest.keys(local)==setOf("contract","generation","references","fingerprint")&&BackupManifest.integer(local,"contract",1,1)==1L&&BackupManifest.integer(local,"generation")==generation)
  val participants=public.getJSONArray("participants");val refs=local.getJSONArray("references");require(participants.length()<=8&&participants.toString().length<=MAX_CHARACTERS&&refs.length()<=64)
  require(BackupManifest.keys(public)==setOf("contract","participants","omitted_participants","omitted_bindings","participant_character_limit","priority")&&BackupManifest.integer(public,"contract",1,1)==1L&&BackupManifest.integer(public,"participant_character_limit",MAX_CHARACTERS.toLong(),MAX_CHARACTERS.toLong())==MAX_CHARACTERS.toLong()&&public.getString("priority")=="CURRENT_CONVERSATION_FACTS_FIRST_BACKGROUND_NOT_CITABLE")
  BackupManifest.integer(public,"omitted_participants");BackupManifest.integer(public,"omitted_bindings");require(local.getString("fingerprint")==fingerprint(public,refs))
  val sent=mutableListOf<String>();for(i in 0 until participants.length()){val item=participants.getJSONObject(i);require(BackupManifest.keys(item)==setOf("participant","reviewed_fields","source_bindings")&&item.getString("participant")=="participant_${i+1}");val fields=item.getJSONObject("reviewed_fields");require(fields.length() in 1..6);for(key in BackupManifest.keys(fields)){require(key in limits);require(BackupManifest.text(fields,key,limits.getValue(key)).isNotBlank())};val sources=item.getJSONArray("source_bindings");require(sources.length() in 1..8)
   for(j in 0 until sources.length()){val source=sources.getJSONObject(j);require(BackupManifest.keys(source)==setOf("recording_id","source_id","revision","identity_basis"));BackupManifest.uuid(source.getString("recording_id"));BackupManifest.integer(source,"revision",1,Int.MAX_VALUE.toLong());require(source.getString("source_id").length in 1..512&&source.getString("identity_basis") in setOf("HUMAN_CONFIRMED","CLOUD_CANDIDATE"));sent+=source.getString("source_id")+"|"+JsonCanonical.encode(fields)+"|"+source.getString("identity_basis")}
  }
  val bound=(0 until refs.length()).map{i->val ref=refs.getJSONObject(i);ref.getString("source_id")+"|"+JsonCanonical.encode(ref.getJSONObject("fields"))+"|"+ref.getString("identity_basis")};require(sent.size==bound.size&&sent.toSet()==bound.toSet()&&sent.distinct().size==sent.size);true
 }.getOrDefault(false)
 fun matches(ref:JSONObject,row:Utterance?,identity:IdentityAssignment?,original:Person?,person:Person?,approval:PersonContext?,root:String?,generation:Long,cloudAllowed:Boolean):Boolean=runCatching{
  require(BackupManifest.keys(ref)==setOf("person_id","person_revision","context_revision","fields","allow_cloud_candidate","recording_id","source_id","source_revision","identity_person_id","identity_revision","identity_basis","sample_id","audio_start","audio_end"))
  for(key in listOf("person_revision","context_revision","source_revision","identity_revision"))BackupManifest.integer(ref,key,1,Int.MAX_VALUE.toLong());for(key in listOf("audio_start","audio_end"))BackupManifest.integer(ref,key);require(ref.get("allow_cloud_candidate") is Boolean)
  val basis=identity?.let(::basis)
  row!=null&&!row.hidden&&row.final&&row.id==ref.getString("source_id").substringBefore("#part:")&&row.recordingId==ref.getString("recording_id")&&row.revision==ref.getInt("source_revision")&&identity!=null&&identity.utteranceId==row.id&&original!=null&&!original.deleted&&person!=null&&person.id==ref.getString("person_id")&&approval!=null&&root==person.id&&identity.personId==original.id&&original.id==ref.getString("identity_person_id")&&identity.revision==ref.getInt("identity_revision")&&identity.sampleId==(if(ref.isNull("sample_id"))null else ref.getString("sample_id"))&&identity.sourceRevision==row.revision&&identity.generation==generation&&identity.audioStart==row.startSample&&identity.audioEnd==row.endSample&&identity.audioEnd>identity.audioStart&&identity.audioStart==ref.getLong("audio_start")&&identity.audioEnd==ref.getLong("audio_end")&&basis==ref.getString("identity_basis")&&person.revision==ref.getInt("person_revision")&&approval.revision==ref.getInt("context_revision")&&approval.allowCloudCandidate==ref.getBoolean("allow_cloud_candidate")&&approval.fields==JsonCanonical.encode(ref.getJSONObject("fields"))&&enabled(person,approval,generation,basis!!)&&(basis!="CLOUD_CANDIDATE"||cloudAllowed)
 }.getOrDefault(false)
 fun compile(bindings:List<PersonContextBinding>,generation:Long):PersonContextSnapshot {
  require(bindings.size<=20000)
  val eligible=bindings.filter{eligible(it,generation)}.distinctBy{it.source}
  val grouped=eligible.asReversed().groupBy{it.person.id};val participants=JSONArray();val refs=JSONArray();var sent=0;var omittedPeople=0
  for((_,all) in grouped){
   if(participants.length()>=8){omittedPeople++;continue}
   val rows=all.take(8);val approval=rows.first().approval;val sourceList=JSONArray(rows.map{b->JSONObject().put("recording_id",b.source.recording).put("source_id",b.source.id).put("revision",b.source.revision).put("identity_basis",basis(b.assignment))})
   val item=JSONObject().put("participant","participant_${participants.length()+1}").put("reviewed_fields",JSONObject(approval.fields)).put("source_bindings",sourceList)
   val trial=JSONArray(participants.toString()).put(item)
   if(trial.toString().length>MAX_CHARACTERS){omittedPeople++;continue}
   participants.put(item);sent+=rows.size
   rows.forEach{b->refs.put(JSONObject().put("person_id",b.person.id).put("person_revision",b.person.revision).put("context_revision",b.approval.revision).put("fields",JSONObject(b.approval.fields)).put("allow_cloud_candidate",b.approval.allowCloudCandidate).put("recording_id",b.source.recording).put("source_id",b.source.id).put("source_revision",b.source.revision).put("identity_person_id",b.assignment.personId).put("identity_revision",b.assignment.revision).put("identity_basis",basis(b.assignment)).put("sample_id",b.assignment.sampleId?:JSONObject.NULL).put("audio_start",b.assignment.audioStart).put("audio_end",b.assignment.audioEnd))}
  }
  val public=JSONObject().put("contract",1).put("participants",participants).put("omitted_participants",omittedPeople).put("omitted_bindings",eligible.size-sent).put("participant_character_limit",MAX_CHARACTERS).put("priority","CURRENT_CONVERSATION_FACTS_FIRST_BACKGROUND_NOT_CITABLE")
  return PersonContextSnapshot(public,JSONObject().put("contract",1).put("generation",generation).put("references",refs).put("fingerprint",fingerprint(public,refs)))
 }
 /** A MAP/REDUCE/FINAL sends only background bound to its own raw evidence. Unrelated changes keep cache IDs stable. */
 fun forSources(policy:String,sources:List<PersonContextSource>):String {
  val root=runCatching{JSONObject(policy)}.getOrNull()?:return policy;if(!root.has("person_context"))return policy
  val local=root.getJSONObject("local_person_context");val refs=local.getJSONArray("references");val allowed=sources.toSet()
  val selected=(0 until refs.length()).map{refs.getJSONObject(it)}.filter{PersonContextSource(it.getString("recording_id"),it.getString("source_id"),it.getInt("source_revision")) in allowed}.sortedWith(compareBy<JSONObject>{it.getString("person_id")}.thenBy{it.getString("recording_id")}.thenBy{it.getString("source_id")})
  if(selected.isEmpty()){root.remove("person_context");root.remove("local_person_context");return JsonCanonical.encode(root)}
  val participants=JSONArray();for((_,rows) in selected.groupBy{it.getString("person_id")})participants.put(JSONObject().put("participant","participant_${participants.length()+1}").put("reviewed_fields",rows.first().getJSONObject("fields")).put("source_bindings",JSONArray(rows.map{ref->JSONObject().put("recording_id",ref.getString("recording_id")).put("source_id",ref.getString("source_id")).put("revision",ref.getInt("source_revision")).put("identity_basis",ref.getString("identity_basis"))})))
  val public=JSONObject().put("contract",1).put("participants",participants).put("priority","CURRENT_CONVERSATION_FACTS_FIRST_BACKGROUND_NOT_CITABLE");val limited=JSONArray(selected)
  root.put("person_context",public).put("local_person_context",JSONObject().put("contract",1).put("generation",local.getLong("generation")).put("references",limited).put("fingerprint",fingerprint(public,limited)))
  return JsonCanonical.encode(root)
 }
 fun json(row:PersonContext)=JSONObject().put("personId",row.personId).put("personRevision",row.personRevision).put("fields",row.fields).put("allowCloudCandidate",row.allowCloudCandidate).put("revision",row.revision).put("generation",row.generation).put("state",row.state).put("approvedAt",row.approvedAt?:JSONObject.NULL).put("createdAt",row.createdAt).put("updatedAt",row.updatedAt)
 fun fromMap(map:Map<String,Any?>):PersonContext {
  require(map.keys==setOf("personId","personRevision","fields","allowCloudCandidate","revision","generation","state","approvedAt","createdAt","updatedAt"))
  fun n(key:String):Long{val v=map[key];require(v is Int||v is Long);return (v as Number).toLong()}
  fun i(key:String)=n(key).also{require(it in 1..Int.MAX_VALUE)}.toInt()
  val cloud=map["allowCloudCandidate"];require(cloud==0L||cloud==1L||cloud==0||cloud==1||cloud is Boolean)
  return PersonContext(map["personId"] as String,i("personRevision"),map["fields"] as String,cloud==true||cloud==1L||cloud==1,i("revision"),n("generation"),map["state"] as String,if(map["approvedAt"]==null)null else n("approvedAt"),n("createdAt"),n("updatedAt")).also(::validate)
 }
 fun parse(value:JSONObject)=fromMap(BackupManifest.keys(value).associateWith{key->value.get(key).takeUnless{it===JSONObject.NULL}})
 val actors=setOf("HUMAN_APPROVE_FIELDS","HUMAN_DISABLE","PERSON_OR_MERGE_CHANGED")
 fun actor(value:String):String=value.removePrefix("RESTORED_HISTORY|").also{require(it in actors)}
 fun validateHistory(row:Map<String,Any?>){
  require(row.keys==setOf("id","personId","revision","snapshot","actor","generation","createdAt"));fun n(key:String):Long{val v=row[key];require(v is Int||v is Long);return (v as Number).toLong()}
  require(n("id")>=1&&n("revision") in 1..Int.MAX_VALUE&&n("generation")>=0&&n("createdAt")>=0);BackupManifest.uuid(row["personId"] as String);actor(row["actor"] as String)
  val raw=row["snapshot"] as String;require(raw.toByteArray(Charsets.UTF_8).size<=40000);val context=parse(JSONObject(raw));require(context.personId==row["personId"]&&context.revision.toLong()==n("revision")&&context.generation==n("generation"))
 }
}
