package cn.anran.aiassistant.direct.maintenance

import cn.anran.aiassistant.direct.data.SavedConversationMindMap
import cn.anran.aiassistant.direct.domain.readDocument

/** Portable business restore rules. Operational cloud permissions are never restored. */
object RestorePolicy {
 val disabledSettings=setOf("cloud_asr","cloud_ai","cloud_summary","cloud_voice","voice_backfill","cloud_storage","rules_private_audio","rules_haptic","reminder_media_feedback")
 fun blocked(origin:String,generation:Long,fences:Map<String,Long>)=fences[origin]?.let{generation<=it}?:false
 fun mergeFences(current:Map<String,Long>,incoming:Map<String,Long>):Map<String,Long>{require(current.values.all{it>=0});val result=current.toMutableMap();for((key,value) in incoming){require(value>=0);result[key]=maxOf(result[key]?:-1,value)};require(result.size<=4096);return result}
 fun sanitize(table:String,original:Map<String,Any?>,generation:Long,now:Long,audioRoot:String):Map<String,Any?>{
  val row=original.toMutableMap();if(row.containsKey("generation"))row["generation"]=generation
  when(table){
   "meeting_bookmarks" -> {
    for(key in listOf("id","logicalId","recordingId"))BackupManifest.uuid(original.getValue(key) as String)
    require((original.getValue("sample") as Number).toLong() in 0..cn.anran.aiassistant.direct.capture.WaveHeader.MAX_DATA/2)
    require((original.getValue("createdAt") as Number).toLong()>=0)
    val photo=original["jpegBase64"] as String?
    photo?.let(cn.anran.aiassistant.direct.capture.BookmarkPhoto::validate)
    val candidates=cn.anran.aiassistant.direct.capture.MeetingBookmarks.terms(original.getValue("candidates") as String)
    val selected=cn.anran.aiassistant.direct.capture.MeetingBookmarks.terms(original.getValue("selected") as String)
    require(photo!=null||candidates.isEmpty())
    require(candidates.fold(emptyList<String>(),cn.anran.aiassistant.direct.strategy.SessionVocabulary::add)==candidates)
    require(selected.distinct()==selected&&selected.all{it in candidates})
   }
   "conversation_edits" -> {
    fun number(key:String)=(original.getValue(key) as Number).toLong()
    val edit=cn.anran.aiassistant.direct.data.ConversationEdit(
     id=number("id"),logicalId=BackupManifest.uuid(original.getValue("logicalId") as String),generation=generation,
     kind=original.getValue("kind") as String,recordingId=(original["recordingId"] as String?)?.let(BackupManifest::uuid),
     utteranceId=original["utteranceId"] as String?,sourceRevision=(original["sourceRevision"] as Number?)?.toLong()?.let { Math.toIntExact(it) },
     beforeValue=original.getValue("beforeValue") as String,afterValue=original.getValue("afterValue") as String,
     createdAt=number("createdAt"))
    require(edit.id>0)
    if(edit.kind=="IDENTITY"){
     val result=org.json.JSONObject(edit.afterValue)
     if(!result.isNull("person_id"))BackupManifest.uuid(result.getString("person_id"))
    }
   }
   "meeting_assistant_turns" -> {
    fun value(key:String)=original.getValue(key) as String
    fun number(key:String)=(original.getValue(key) as Number).toLong()
    fun optionalNumber(key:String)=(original[key] as? Number)?.toLong()
    cn.anran.aiassistant.direct.data.MeetingAssistantTurn(value("sourceId"),BackupManifest.uuid(value("logicalId")),
     BackupManifest.uuid(value("recordingId")),value("sourceEpoch"),Math.toIntExact(number("sourceRevision")),
     number("startSample"),number("endSample"),number("wakeStartSample"),number("wakeEndSample"),value("question"),value("answer"),number("createdAt"),
     value("delivery"),optionalNumber("playbackFrom"),optionalNumber("playbackUntil"),value("sourceKind"),
     value("publicSources"),optionalNumber("searchedAt"),value("contextSources"),original["continuationSource"] as String?,
     value("meetingContext"))
    if(value("delivery")=="PENDING")row["delivery"]="UNKNOWN"
   }
   "logical_history_state" -> {
    BackupManifest.uuid(original.getValue("logicalId") as String)
    for(field in listOf("pinnedAt","favoritedAt"))original[field]?.let{value->require(value is Number&&value.toLong()>0)}
    val title=original["autoTitle"] as String?
    val job=original["titleJobId"] as String?
    val request=original["titleRequestId"] as String?
    if(title==null)require(job==null&&request==null)
    else{
     require(title.isNotBlank()&&title.codePointCount(0,title.length)<=48&&title.none(Char::isISOControl))
     require(job?.matches(Regex("[a-f0-9]{64}"))==true&&request?.matches(Regex("[a-f0-9]{64}"))==true)
    }
   }
   "conversation_mind_maps" -> {
    val logical=original.getValue("logicalId") as String
    val revision=Math.toIntExact((original.getValue("revision") as Number).toLong())
    val document=original.getValue("document") as String
    SavedConversationMindMap(logical,revision,(original.getValue("updatedAt") as Number).toLong(),document).readDocument()
   }
   "task_progress_rules"->{
    cn.anran.aiassistant.direct.domain.TaskProgressPolicy.ruleFromMap(original)
    row["armedAt"]=null
   }
   "task_progress_events"->{
    cn.anran.aiassistant.direct.domain.TaskProgressPolicy.eventFromMap(original)
    row["restored"]=1L
   }
   "person_relation_merges"->cn.anran.aiassistant.direct.domain.PersonRelationMergePolicy.fromMap(original)
   "person_relation_events"->cn.anran.aiassistant.direct.domain.PersonRelationReviewPolicy.fromMap(original)
   "person_avatars"->{
    BackupManifest.uuid(original.getValue("personId") as String)
    cn.anran.aiassistant.direct.platform.PersonAvatarImages.stored(original.getValue("jpegBase64") as String).recycle()
   }
   "person_birthdays"->{
    val policy=cn.anran.aiassistant.direct.domain.BirthdayPolicy
    val birthday=policy.fromBackup(original)
    BackupManifest.uuid(birthday.personId)
    policy.verifiedBirthDate(birthday,null,cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar::exactDate)
   }
   "person_relations"->{
    fun integer(key:String):Long{
     val value=original.getValue(key)
     require(value is Int||value is Long)
     return (value as Number).toLong()
    }
    val revision=integer("revision")
    require(revision in 1L until Int.MAX_VALUE.toLong())
    cn.anran.aiassistant.direct.domain.PersonRelationPolicy.validate(cn.anran.aiassistant.direct.data.PersonRelation(
     BackupManifest.uuid(original.getValue("id") as String),
     BackupManifest.uuid(original.getValue("personA") as String),
     BackupManifest.uuid(original.getValue("personB") as String),
     original.getValue("bToA") as String,original.getValue("aToB") as String,
     revision.toInt(),integer("createdAt"),integer("updatedAt"),
    ))
   }
   "person_details"->{
    val details=cn.anran.aiassistant.direct.domain.PersonDetailsPolicy.fromBackup(original)
    BackupManifest.uuid(details.personId)
    row["gender"]=details.gender
    row["phone"]=details.phone
    row["birthDate"]=details.birthDate
    row["observedAge"]=details.observedAge
    row["observedOn"]=details.observedOn
   }
   "profile_candidates"->{return cn.anran.aiassistant.direct.domain.ProfileRecordPolicy.sanitizeCandidate(original,generation)}
   "profile_facts"->{cn.anran.aiassistant.direct.domain.ProfileRecordPolicy.factFromMap(original);if(row["evidenceState"]!="SOURCE_DELETED")row["evidenceState"]="RESTORED_REVIEW"}
   "profile_reviews"->{cn.anran.aiassistant.direct.domain.ProfileRecordPolicy.reviewFromMap(original);row["actor"]="RESTORED_HISTORY"}
   "profile_ingestions"->{require((original["runId"] as String).length in 1..256&&(original["createdAt"] as Number).toLong()>=0)}
   "person_contexts"->{cn.anran.aiassistant.direct.domain.PersonContextPolicy.fromMap(original);row["state"]="RESTORED_REVIEW";row["allowCloudCandidate"]=0L;row["approvedAt"]=null}
   "person_context_revisions"->{cn.anran.aiassistant.direct.domain.PersonContextPolicy.validateHistory(original);val snapshot=cn.anran.aiassistant.direct.domain.PersonContextPolicy.parse(org.json.JSONObject(original["snapshot"] as String)).copy(generation=generation,state="RESTORED_REVIEW",allowCloudCandidate=false,approvedAt=null);row["snapshot"]=cn.anran.aiassistant.direct.domain.PersonContextPolicy.json(snapshot).toString();row["actor"]="RESTORED_HISTORY|"+cn.anran.aiassistant.direct.domain.PersonContextPolicy.actor(original["actor"] as String)}
   "capture_events"->{cn.anran.aiassistant.direct.capture.CaptureEventPolicy.fromMap(original);row["scope"]="RESTORED_HISTORY"}
   "audio_recoveries"->{cn.anran.aiassistant.direct.capture.AudioRecoveryPolicy.fromMap(original);row["state"]="RESTORED_HISTORY";row["error"]="RESTORED_NO_RECOVERY_OR_CAPTURE_REPLAY"}
   "voice_suggestions"->{cn.anran.aiassistant.direct.identity.VoiceSuggestionPolicy.validateHistory(original);row["state"]="RESTORED_HISTORY";row["reason"]="RESTORED_NO_SAMPLE_OR_CLOUD_REPLAY"}
   "capture_gaps"->{cn.anran.aiassistant.direct.capture.GapPolicy.fromMap(original);row["state"]="RESTORED_HISTORY"}
   "logical_summary_jobs"->{row["state"]=if(row["state"] in setOf("COMPLETE","RESTORED_HISTORY"))"RESTORED_HISTORY"else "RESTORED_UNCONFIRMED";row["error"]="RESTORED_NO_AUTOMATIC_SUMMARY_REPLAY"}
   "logical_summary_requests"->{row["state"]=when(row["state"]){
    "COMPLETE","RESTORED_HISTORY"->"RESTORED_HISTORY"
    "RESTORED_INVALID_HISTORY"->"RESTORED_INVALID_HISTORY"
    else->"RESTORED_UNCONFIRMED"
   };row["error"]="RESTORED_NO_AUTOMATIC_PAID_REPLAY"}
   "recordings"->{val id=row["id"] as String;require(BackupPolicy.allowed("audio/$id.wav")&&row["path"]=="audio/$id.wav"&&row["endedAt"]!=null);row["path"]=audioRoot.trimEnd('/','\\')+"/$id.wav"}
   "people"->{BackupManifest.uuid(row["id"] as String);row["consentAt"]=null;row["revokedAt"]=row["revokedAt"]?:now;row["consentVersion"]=Math.addExact((row["consentVersion"] as Number).toInt(),1);row["revision"]=Math.addExact((row["revision"] as Number).toInt(),1)}
   "voice_groups"->{BackupManifest.uuid(row["id"] as String);row["state"]="RESTORED_REFERENCE";row["providerId"]=null;row["error"]="RESTORED_NO_CLOUD_AUTHORIZATION"}
   "voice_samples"->{BackupManifest.uuid(row["id"] as String);if(row["recordingId"]=="")require((row["startSample"] as Number).toLong()==0L&&(row["endSample"] as Number).toLong()==0L&&row["quality"]=="{}"&&row["pcmHash"]=="");row["state"]=if(row["state"]=="DELETED"||row["deleteRequestedAt"]!=null)"DELETED"else "RESTORED_REVIEW";for(key in listOf("groupId","providerId","voiceConfigId","objectConfigId","objectKey","reviewedAt","submitAt","deleteRequestedAt"))row[key]=null;row["providerCandidates"]="[]";row["cleanupState"]="NOT_NEEDED";row["providerDeleteState"]="RESTORED_EXTERNAL_REFERENCE_UNCONFIRMED";row["queryAttempts"]=0;row["nextAttemptAt"]=0L;row["error"]=if(row["recordingId"]=="")"SOURCE_DELETED_REQUIRES_NEW_SAMPLE"else "REQUIRES_NEW_CONSENT_AND_REVIEW"}
   "cloud_jobs"->{row["state"]="RESTORED_HISTORY";row["cleanupState"]="RESTORED_EXTERNAL_REVIEW";for(key in listOf("requestId","objectKey","configId"))row[key]=null;row["voiceRoster"]="[]";row["errorCode"]="RESTORED_NO_REPLAY"}
   "analysis_runs"->{if(row["state"]=="COMPLETE")row["state"]="RESTORED_REVIEW";if(row["state"]=="RUNNING"){row["state"]="UNKNOWN";row["error"]="RESTORED_UNCONFIRMED_NO_AUTORETRY"}}
   "task_candidates"->{if(row["status"]=="PENDING")row["status"]="STALE"}
   "rule_alerts"->{row["state"]="HISTORY_ONLY";row["expiresAt"]=0L;row["deliveryStatus"]="RESTORED_NO_REPLAY"}
   "identity_assignments"->{if(row["source"]!="HUMAN"){row["personId"]=null;row["sampleId"]=null;row["state"]="UNKNOWN";row["source"]="RESTORED_CLOUD_HISTORY"}}
   "context_suggestions"->{row["status"]="STALE";row["appliedRevision"]=null;row["targetSelection"]=""}
  };return row
 }
}

/** Idempotent after a power loss. Old versions created recovered/ even for an empty list. */
internal object RestoreDirectories {
 fun prepare(target:java.io.File,prefix:String,names:List<String>,preserved:Boolean){
  require(!java.nio.file.Files.isSymbolicLink(target.toPath()))
  if(names.isEmpty()&&!target.exists())return
  require(target.isDirectory||target.mkdirs())
  val allowed=names.flatMap{listOf(it,it+".new",it+".bak")}.toSet()
  for(child in checkNotNull(target.listFiles())){
   require(!java.nio.file.Files.isSymbolicLink(child.toPath()))
   if(prefix=="audio/"&&child.name=="recovered"){
    require(child.isDirectory&&(preserved||child.listFiles()?.isEmpty()==true))
   }else require(child.isFile&&child.name in allowed)
  }
 }
}
