package cn.anran.aiassistant.direct.maintenance
import org.json.*
import java.util.UUID

data class BackupPayload(val json:JSONObject,val id:String,val origin:String,val generation:Long,val contentVersion:String,val counts:Map<String,Long>,val entries:List<BackupItem>,val fences:Map<String,Long>,val lineage:Map<String,Long>,val externalReferences:JSONArray)
object BackupManifest {
 private val required=setOf("format","formatVersion","schemaVersion","appVersion","contentVersion","backupId","installationNamespace","generation","createdAt","tables","cloudState","encryption","credentialsIncluded","entries")
 fun keys(json:JSONObject)=json.keys().asSequence().toSet()
 fun text(json:JSONObject,key:String,max:Int=256):String {val value=json.get(key);require(value is String&&value.length<=max);return value}
 fun integer(json:JSONObject,key:String,min:Long=0,max:Long=Long.MAX_VALUE):Long {val value=json.get(key);require(value is Int||value is Long);return (value as Number).toLong().also{require(it in min..max)}}
 fun uuid(value:String):String {require(UUID.fromString(value).toString()==value);return value}
 fun longMap(json:JSONObject?):Map<String,Long>{if(json==null)return emptyMap();require(json.length()<=4096);return keys(json).associate{key->uuid(key) to integer(json,key)}}
 fun mapJson(values:Map<String,Long>)=JSONObject().also{json->values.forEach{(k,v)->json.put(k,v)}}
 fun parse(bytes:ByteArray,tables:Set<String>,contentVersion:String):BackupPayload {
  require(bytes.size<=BackupPolicy.MAX_MANIFEST);val json=JSONObject(String(bytes,Charsets.UTF_8));val fieldNames=keys(json)
  require(fieldNames.containsAll(required)&&fieldNames.all{it in required||it in setOf("deletionFences","lineage","externalReferences")})
  val versionNumber=integer(json,"schemaVersion")
  require(text(json,"format")=="aiassistant-direct-backup"&&integer(json,"formatVersion")==1L&&versionNumber in 7L..26L)
  val withBookmarks=if(versionNumber<26L)tables-"meeting_bookmarks" else tables
  val withEdits=if(versionNumber<25L)withBookmarks-"conversation_edits" else withBookmarks
  val withAssistant=if(versionNumber<24L)withEdits-"meeting_assistant_turns" else withEdits
  val withHistoryState=if(versionNumber<23L)withAssistant-"logical_history_state" else withAssistant
  val withMindMaps=if(versionNumber<22L)withHistoryState-"conversation_mind_maps" else withHistoryState
  val withTaskProgress=if(versionNumber<21L)withMindMaps-setOf("task_progress_rules","task_progress_events")else withMindMaps
  val withRelationMerges=if(versionNumber<20L)withTaskProgress-"person_relation_merges" else withTaskProgress
  val withRelationHistory=if(versionNumber<19L)withRelationMerges-"person_relation_events" else withRelationMerges
  val withAvatars=if(versionNumber<18L)withRelationHistory-"person_avatars" else withRelationHistory
  val withBirthdays=if(versionNumber<17L)withAvatars-"person_birthdays" else withAvatars
  val withRelations=if(versionNumber<16L)withBirthdays-"person_relations" else withBirthdays
  val withDetails=if(versionNumber<15L)withRelations-"person_details" else withRelations
  val available=if(versionNumber<14L)withDetails-setOf("profile_candidates","profile_facts","profile_reviews","profile_ingestions")else withDetails
  val payloadTables=when(versionNumber){7L->available-setOf("logical_summary_jobs","logical_summary_requests","capture_gaps","voice_suggestions","audio_recoveries","capture_events","person_contexts","person_context_revisions");8L->available-setOf("capture_gaps","voice_suggestions","audio_recoveries","capture_events","person_contexts","person_context_revisions");9L->available-setOf("voice_suggestions","audio_recoveries","capture_events","person_contexts","person_context_revisions");10L->available-setOf("audio_recoveries","capture_events","person_contexts","person_context_revisions");11L->available-setOf("capture_events","person_contexts","person_context_revisions");12L->available-setOf("person_contexts","person_context_revisions");else->available}
  require(text(json,"encryption")=="AIDB1-PBKDF2-SHA256-310000+WINZIP-AES256"&&json.get("credentialsIncluded")==false)
  require(text(json,"cloudState")=="HISTORICAL_REFERENCES_ONLY_RESTORE_MUST_NOT_REPLAY")
  text(json,"appVersion",40);integer(json,"createdAt");val version=text(json,"contentVersion",128);require(version==contentVersion){"CONTENT_VERSION_MIGRATION_REQUIRED"}
  val counts=json.getJSONObject("tables");require(keys(counts)==payloadTables);val rowCounts=payloadTables.associateWith{integer(counts,it,0,1000000)}
  val array=json.getJSONArray("entries");require(array.length() in 1..BackupPolicy.MAX_FILES)
  val entries=(0 until array.length()).map{index->val item=array.getJSONObject(index);require(keys(item)==setOf("name","size","sha256"));BackupItem(text(item,"name",191),integer(item,"size",0,BackupPolicy.MAX_FILE),text(item,"sha256",64))}
  BackupPolicy.entries(entries);val names=entries.map{it.name}.toSet();require(names.containsAll(payloadTables.map{"tables/$it.ndjson"}+listOf("strategy.json","preferences.json")));require(entries.all{!it.name.startsWith("tables/")||it.name.removePrefix("tables/").removeSuffix(".ndjson") in payloadTables})
  if(versionNumber<11L)require(entries.none{it.name.startsWith("preserved/")})
  entries.singleOrNull{it.name==PortableDetails.FILE}?.let{
   require(versionNumber==26L && it.size in 1L..PortableDetails.MAX_BYTES)
  }
  if(BackupPolicy.PRESET_INDEX in names)require(versionNumber==26L && rowCounts.getValue("people")>0)
  val recordings=rowCounts.getValue("recordings")
  val wavs=entries.count{it.name.startsWith("audio/")}.toLong()
  require(wavs<=recordings && (wavs==recordings || PortableDetails.FILE in names))
  require(entries.count{it.name.startsWith("snapshots/")}<=recordings)
  val refs=if(json.has("externalReferences"))json.getJSONArray("externalReferences")else JSONArray();require(refs.length()<=50000);for(i in 0 until refs.length())CloudReferencePolicy.validate(refs.getJSONObject(i))
  return BackupPayload(json,uuid(text(json,"backupId")),uuid(text(json,"installationNamespace")),integer(json,"generation"),version,rowCounts,entries,longMap(if(json.has("deletionFences"))json.getJSONObject("deletionFences")else null),longMap(if(json.has("lineage"))json.getJSONObject("lineage")else null),refs)
 }
}
