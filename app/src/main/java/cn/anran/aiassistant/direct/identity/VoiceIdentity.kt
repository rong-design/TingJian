package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.capture.readSealedRecordingPcm
import cn.anran.aiassistant.direct.cloud.*
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import cn.anran.aiassistant.direct.capture.ActiveRecordingPcm
import org.json.*
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.summary.SummarySourceGate

object VoiceIdentity {
 internal fun recentRegistrations(context:Context,generation:Long)=LocalStore.get(context).voices().verifiedRegistrations(generation)
  .map{rows->rows.associate{it.personId to it.verifiedAt}}
 val status=MutableStateFlow("尚未发起本轮声纹比对")
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 fun configId(cfg:JSONObject)=TosSigning.hash(cfg.optString("speech_api_key").toByteArray())
 fun roster(context:Context,configuration:JSONObject?=null,reportStatus:Boolean=true,participants:Set<String>?=null):List<VoiceReference>{
  val prefs=context.getSharedPreferences("settings",0);if(!prefs.getBoolean("cloud_voice",false))return emptyList()
  val cfg=configuration?:ProviderVault(context).read();val limit=matchCapacity(cfg)
  val store=LocalStore.get(context);val cfgId=configId(cfg);val selection=PersonMatchPreferences.read(prefs)
  val people=store.voices().allPeople();val byId=people.associateBy{it.id};val parents=PersonRepository.parents(people)
  val requested=participants?.mapTo(mutableSetOf()){cn.anran.aiassistant.direct.domain.PersonGraph.resolve(it,parents)}
  val all=(store.voices().ready()+CloudTestSeed.ready(store,prefs.getLong("generation",0))).mapNotNull{sample->
   val person=byId[sample.personId]?:return@mapNotNull null
   val canonical=cn.anran.aiassistant.direct.domain.PersonGraph.resolve(person.id,parents);val head=byId[canonical]?:return@mapNotNull null
   if((requested!=null&&canonical !in requested)||!matchingAllowed(context,store,sample)||head.deleted||head.revokedAt!=null||person.deleted||person.revokedAt!=null||person.consentAt==null||person.consentVersion!=sample.consentVersion||sample.generation!=prefs.getLong("generation",0)||sample.voiceConfigId!=cfgId||sample.providerId==null||!IdentityPolicy.inSelectedScope(canonical,selection.selected,parents,selection.excluded))return@mapNotNull null
   VoiceReference(sample.id,person.id,sample.providerId,sample.alias,sample.consentVersion,cfgId)
  }
  if(reportStatus)status.value=if(all.size>limit)"本轮均衡选择${limit}个样本，${all.size-limit}个未参与；可在人物页选择参与者或调整匹配上限"else "本轮${all.map{it.personId}.distinct().size}个人物、${all.size}个样本；匹配上限${limit}，命中仍为云候选"
  val original=all.associateBy{it.sampleId}
  return IdentityPolicy.balancedRoster(all.map{it.copy(personId=cn.anran.aiassistant.direct.domain.PersonGraph.resolve(it.personId,parents))},limit).map{original.getValue(it.sampleId)}
 }
 fun matchCapacity(cfg:JSONObject)=VoiceCapacityPolicy.configured(if(cfg.has("voice_match_capacity"))cfg.get("voice_match_capacity")else null)
 fun groupCapacity(cfg:JSONObject)=VoiceCapacityPolicy.configured(if(cfg.has("voice_group_capacity"))cfg.get("voice_group_capacity")else null)
 fun usable(context:Context,reference:VoiceReference):Boolean=checks(context,LocalStore.get(context)).usable(reference)
 internal fun checks(context:Context,store:LocalStore):VoiceReferenceChecks{
  val prefs=context.getSharedPreferences("settings",0)
  val voices=store.voices()
  return VoiceReferenceChecks(
   readScope={val selection=PersonMatchPreferences.read(prefs);VoiceReferenceScope(prefs.getBoolean("cloud_voice",false),prefs.getLong("generation",0),selection.selected,selection.excluded)},
   readPeople=voices::allPeople,
   readSample={id->voices.sample(id)?:CloudTestSeed.sample(store,id)},
   readConfigurationId={configId(ProviderVault(context).read())},
   sampleAllowed={matchingAllowed(context,store,it)},
  )
 }
 private fun detachedBlockKey(sample:VoiceSample)="voice-detached-block:${sample.generation}:${sample.id}"
 internal fun keepMatchingDisabledAfterDeletion(store:LocalStore,sample:VoiceSample){
  check(store.inTransaction()&&sample.recordingId.isEmpty())
  store.maintenance().put(LocalMeta(detachedBlockKey(sample),"1"))
  if(sample.state=="WAITING_CONFIG")store.maintenance().put(LocalMeta(FileProviderConfiguration.voiceWaitKey(sample),
   FileProviderConfiguration.voiceWaitMarker(sample.copy(state="SOURCE_DELETED_DISABLED",error=null))))
 }
 internal fun matchingDisabledAfterDeletion(store:LocalStore,sample:VoiceSample)=
  sample.recordingId.isEmpty()&&store.maintenance().value(detachedBlockKey(sample))=="1"
 private fun matchingAllowed(context:Context,store:LocalStore,sample:VoiceSample)=
  !matchingDisabledAfterDeletion(store,sample)&&(sample.recordingId.isEmpty()||VoiceSuggestions.sampleAllowed(context,sample))
 private class ExistingCandidates(private val access:VoiceReferenceChecks,private val generation:Long){
  private val checked=mutableMapOf<Pair<String,String>,VoiceReference?>()
  fun canonical(person:String)=access.canonical(person)
  fun reference(row:Utterance,old:IdentityAssignment?,conflicting:Boolean):VoiceReference?{
   if(old==null||!IdentityPolicy.currentCloudCandidate(row,old,generation,conflicting))return null
   return reference(requireNotNull(old.sampleId),requireNotNull(old.personId))
  }
  fun sampleUsable(sampleId:String,personId:String)=reference(sampleId,personId)!=null
  private fun reference(sampleId:String,personId:String):VoiceReference?{
   val key=sampleId to personId
   if(key in checked)return checked[key]
   val sample=access.sample(sampleId)
   val reference=if(sample!=null&&sample.personId==personId&&sample.providerId!=null&&sample.voiceConfigId!=null)
    VoiceReference(sample.id,personId,sample.providerId,sample.alias,sample.consentVersion,sample.voiceConfigId).takeIf{runCatching{access.usable(it)}.getOrDefault(false)}
   else null
   checked[key]=reference
   return reference
  }
 }
 internal fun fileClaims(context:Context,store:LocalStore,rows:List<Utterance>,assignments:Map<String,IdentityAssignment>,generation:Long):VoiceClaims{
  check(store.inTransaction())
  val candidates=ExistingCandidates(checks(context,store),generation)
  val playback=AssistantPlaybackProtection.read(store,rows.map{it.recordingId})
  if(CloudOnlyVoiceMode.enabled)return VoiceClaims(rows.mapNotNull{row->
   if(!row.final||row.hidden||playback.overlaps(row))return@mapNotNull null
   val old=assignments[row.id]?:return@mapNotNull null
   if(IdentityPolicy.cloudConflict(row,old,generation))return@mapNotNull null
   val reference=candidates.reference(row,old,store.speech().speakerConflict(row.id))?:return@mapNotNull null
   VoiceClaim(row.id,row.startSample,row.endSample,candidates.canonical(reference.personId),reference,mayCarry=true)
  },emptyMap())
  val overlap=SpeakerOverlapIndex.Lookup(store,generation)
  val cloudIds=assignments.values.filter{StreamVoiceReviewPolicy.requiresLocalReview(it.source)}.mapTo(mutableSetOf()){it.utteranceId}
  val streamReview=StreamVoiceReview.decisions(context,store,rows,assignments,cloudIds,schedule=false)
  val rejected=streamReview.rejectedAssignments
  return VoiceClaims(rows.mapNotNull{row->
   if(!row.final||playback.overlaps(row)||overlap.withholds(row))return@mapNotNull null
   val old=assignments[row.id]?:return@mapNotNull null
   if(IdentityPolicy.cloudConflict(row,old,generation))return@mapNotNull VoiceClaim(row.id,row.startSample,row.endSample,null)
   if(row.hidden)return@mapNotNull null
   if(row.id in rejected)return@mapNotNull null
   val reference=candidates.reference(row,old,store.speech().speakerConflict(row.id))?:return@mapNotNull null
   VoiceClaim(row.id,row.startSample,row.endSample,candidates.canonical(reference.personId),reference,
    mayCarry=row.id in streamReview.supported)
  },rejected)
 }
 /** Apply only explicit labels returned by the provider for these turns. */
 internal fun applyProviderLabels(context:Context,store:LocalStore,rows:List<Utterance>,
  roster:List<VoiceReference>,generation:Long,source:String){
  check(store.inTransaction())
  if(rows.isEmpty()||roster.isEmpty())return
  val access=checks(context,store)
  val voices=store.voices()
  for(row in rows){
   val old=voices.assignment(row.id)
   if(old?.source=="HUMAN")continue
   val reference=IdentityPolicy.cloudCandidate(row.sourceSpeaker,roster)?.takeIf{access.usable(it)}?:continue
   val next=IdentityPolicy.cloudAssignment(row,old,reference,source,generation)?:continue
   voices.assign(next)
   voices.revision(IdentityRevision(utteranceId=row.id,personId=next.personId,source=next.source,state=next.state))
  }
 }

 internal fun applyCloudTurns(context:Context,store:LocalStore,rows:List<Utterance>,roster:List<VoiceReference>,generation:Long,
  source:String,prior:VoiceClaims,keepCurrentFileMatch:Boolean=false,isCurrent:()->Boolean={true}):Boolean{
  check(store.inTransaction())
  if(rows.isEmpty()||!isCurrent())return false
  val access=checks(context,store)
  val candidates=ExistingCandidates(access,generation)
  val used=mutableSetOf<VoiceReference>()
  val changes=linkedMapOf<String,IdentityAssignment>()
  val overlap=SpeakerOverlapIndex.Lookup(store,generation)
  val playback=AssistantPlaybackProtection.read(store,rows.map{it.recordingId})
  for(row in rows){
   if(row.hidden||!row.final||row.endSample-row.startSample<SpeakerAttributionPolicy.MIN_SAMPLES||playback.overlaps(row))continue
   val old=changes[row.id]?:store.voices().assignment(row.id)
   if(!IdentityPolicy.mayReplace(old?.source))continue
   val conflicting=store.speech().speakerConflict(row.id)
   val incoming=IdentityPolicy.cloudCandidate(row.sourceSpeaker,roster)?.takeIf{
    SpeakerAttribution.automatic(row,conflicting)&&runCatching{access.usable(it)}.getOrDefault(false)
   }
   val proposed=incoming?.let{candidates.canonical(it.personId)}
   val knownConflict=hasRecordedConflict(store,row,generation)||(source=="CLOUD_FILE"&&overlap.withholds(row))
   val assessment=prior.assess(row,proposed,knownConflict)
   val disagreement=knownConflict||assessment.conflicts.isNotEmpty()
   val carry=assessment.carry?.reference?.takeIf{SpeakerAttribution.assignment(row,source,conflicting)}
   val reference=incoming?:carry
   if(roster.isEmpty()&&reference==null&&!disagreement)continue
   val previous=candidates.reference(row,old,conflicting)?.takeUnless{source=="CLOUD_FILE"&&prior.rejectedPrior(row,old)}
   val assignment=IdentityPolicy.cloudAssignment(row,old,reference,source,generation,
    previous?.let{candidates.canonical(it.personId)},proposed?:assessment.carry?.person,disagreement,keepCurrentFileMatch||source=="CLOUD_STREAM")
   if(assignment!=null)changes[row.id]=assignment
   incoming?.let{used+=it}
   carry?.let{used+=it}
   previous?.let{used+=it}
   for(claim in assessment.conflicts){
    claim.reference?.let{used+=it}
    val earlier=store.speech().row(claim.id)?:continue
    if(earlier.hidden||earlier.startSample!=claim.start||earlier.endSample!=claim.end||playback.overlaps(earlier))continue
    val previousAssignment=changes[earlier.id]?:store.voices().assignment(earlier.id)
    val marker=IdentityPolicy.cloudAssignment(earlier,previousAssignment,null,source,generation,disagreement=true)?:continue
    changes[earlier.id]=marker
   }
  }
  val recheck=checks(context,store)
  val stillAuthorized=runCatching{recheck.allUsable(used)}.getOrDefault(false)&&isCurrent()
  if(!stillAuthorized){check(source!="CLOUD_FILE"){"FILE_VOICE_ROSTER_CHANGED_DURING_COMMIT"};return false}
  changes.values.forEach{storeAssignment(store,it)}
  return changes.isNotEmpty()
 }
 /** Preserve the narrower transcript when available, and avoid carrying a name over a proven change. */
 internal fun withholdMergedTurns(context:Context,store:LocalStore,targets:List<Utterance>,segments:List<Utterance>,
  roster:List<VoiceReference>,generation:Long):Boolean{
  check(store.inTransaction())
  if(CloudOnlyVoiceMode.enabled)return false
  if(targets.isEmpty()||segments.size<2)return false
  val access=checks(context,store)
  val playback=AssistantPlaybackProtection.read(store,segments.map{it.recordingId}.distinct())
  val usable=segments.filter{it.overrideText==null&&TranscriptReducer.hasAudioAnchor(it)&&!playback.overlaps(it)}
  val tags=usable.mapNotNullTo(mutableSetOf()){it.sourceSpeaker}
  val people=roster.filter{it.providerId in tags||it.alias in tags}.flatMap{ref->
   val person=if(access.usable(ref))access.canonical(ref.personId) else null
   listOf(ref.alias to person,ref.providerId to person)
  }.groupBy({it.first},{it.second}).mapValues{(_,ids)->ids.distinct().singleOrNull()}
  val changes=FileSpeakerChanges(usable.map(SpeakerAttribution::turn),people)
  var changed=false
  for(row in targets){
   if(!changes.spans(SpeakerAttribution.turn(row))||row.overrideText!=null||!TranscriptReducer.hasAudioAnchor(row)||playback.overlaps(row))continue
   val old=store.voices().assignment(row.id)
   val marker=IdentityPolicy.cloudAssignment(row,old,null,"CLOUD_FILE",generation,disagreement=true)?:continue
   storeAssignment(store,marker)
   changed=true
  }
  return changed
 }

 /** The worker commits these candidates and their task state in the same transaction. */
 internal fun backfill(context:Context,store:LocalStore,job:CloudJob,evidence:List<Pair<Utterance,VoiceReference>>,
  incoming:List<Utterance>,roster:List<VoiceReference>):Boolean{
  check(store.inTransaction())
  val recording=job.recordingId;val generation=job.generation
  val targets=store.speech().voiceBackfillTurns(recording,job.startSample,job.endSample)
  var changed=withholdMergedTurns(context,store,targets,incoming,roster,generation)
  if(evidence.isEmpty())return changed
  val playback=AssistantPlaybackProtection.read(store,listOf(recording))
  val access=checks(context,store)
  val references=evidence.map{it.second}.distinct().filter(access::usable).associateBy{it.sampleId}.toMutableMap()
  if(references.isEmpty())return changed
  val canonicalPeople=references.values.associate{it.personId to access.canonical(it.personId)}
  val ranges=evidence.mapNotNull{(turn,ref)->
   if(references[ref.sampleId]!=ref||playback.overlaps(recording,turn.startSample,turn.endSample))null
   else IdentityEvidence(turn.startSample,turn.endSample,canonicalPeople.getValue(ref.personId),ref.sampleId)
  }
  if(ranges.isEmpty())return changed
  val parent=FileVoiceEvidenceJournal.parentId(job)?.let(store.speech()::job)
  val journalScope=parent?.let{FileVoiceEvidenceJournal.scope(job,it)}
  val parentRoster=if(journalScope==null)emptyMap()else parse(checkNotNull(parent).voiceRoster).associateBy{FileVoiceEvidenceJournal.sampleToken(it.sampleId)}
  val used=mutableSetOf<VoiceReference>()
  val candidates=ExistingCandidates(access,generation)
  val overlap=SpeakerOverlapIndex.Lookup(store,generation)
  val oldAssignments=targets.map{it.id}.chunked(400).flatMap(store.voices()::contextAssignments).associateBy{it.utteranceId}
  val oldCloudIds=if(CloudOnlyVoiceMode.enabled) emptySet() else oldAssignments.values
   .filter{StreamVoiceReviewPolicy.requiresLocalReview(it.source)}.mapTo(mutableSetOf()){it.utteranceId}
  val rejected=if(CloudOnlyVoiceMode.enabled)emptyMap()else StreamVoiceReview.decisions(context,store,targets,oldAssignments,oldCloudIds,schedule=false)
   .rejectedAssignments
  for(row in targets){
   val old=oldAssignments[row.id]
   val conflicting=store.speech().speakerConflict(row.id)
   if(!IdentityPolicy.mayReplace(old?.source)||!SpeakerAttribution.assignment(row,"CLOUD_FILE",conflicting)||playback.overlaps(row))continue
   val recordedConflict=hasRecordedConflict(store,row,generation)||overlap.withholds(row)
   val journalKey=journalScope?.takeIf{!recordedConflict&&FileVoiceEvidenceJournal.crosses(job,row.startSample,row.endSample)}
    ?.let{FileVoiceEvidenceJournal.anchor(it,row,generation)}
   val combined=if(journalKey!=null){
    val current=ranges.mapNotNull{item->
     val left=maxOf(item.start,row.startSample);val right=minOf(item.end,row.endSample)
     val planned=parentRoster[FileVoiceEvidenceJournal.sampleToken(item.sampleId)]
     if(left>=right||planned==null||planned!=references.getValue(item.sampleId))null else item.copy(start=left,end=right)
    }
    if(current.isEmpty())continue
    val legacyJournalKey=journalScope?.let{FileVoiceEvidenceJournal.legacyAnchorPrefix(row,generation)+it}
    val previous=(store.maintenance().value(journalKey)?:legacyJournalKey?.let(store.maintenance()::value))?.let{value->
     FileVoiceEvidenceJournal.decode(value,row.startSample,row.endSample).mapNotNull{item->
      if(playback.overlaps(recording,item.start,item.end))return@mapNotNull null
      val ref=parentRoster[item.sampleToken]?.takeIf(access::usable)?:return@mapNotNull null
      references[ref.sampleId]=ref
      IdentityEvidence(item.start,item.end,access.canonical(ref.personId),ref.sampleId)
     }
    }.orEmpty()
    (previous+current).distinct().also{joined->
     store.maintenance().put(LocalMeta(journalKey,FileVoiceEvidenceJournal.encode(joined)))
     legacyJournalKey?.let(store.maintenance()::remove)
     joined.forEach{used+=references.getValue(it.sampleId)}
    }
   }else ranges
   val assessment=IdentityPolicy.backfill(row.startSample,row.endSample,combined)
   if(!recordedConflict&&assessment.candidate==null&&assessment.conflicting.isEmpty())continue
   val reference=assessment.candidate?.let{references.getValue(it.sampleId)}
   val previous=candidates.reference(row,old,conflicting)?.takeUnless{rejected[row.id]==old}
   val assignment=IdentityPolicy.cloudAssignment(row,old,reference,"CLOUD_FILE",generation,
    previous?.let{candidates.canonical(it.personId)},assessment.candidate?.personId,recordedConflict||assessment.conflicting.isNotEmpty())
   if(assignment!=null){
    storeAssignment(store,assignment)
    changed=true
   }
   val candidate=assignment?:old
   if(reference!=null&&candidate?.source=="CLOUD_FILE"&&candidate.sampleId==reference.sampleId&&
    IdentityPolicy.currentCloudCandidate(row,candidate,generation,conflicting)){
    // Persist the unsliced interval, so two rows aligned to a single cloud result cannot count as two matches.
    val direct=ranges.firstOrNull{it.sampleId==reference.sampleId&&AlignedVoiceSpan(it.start,it.end).supports(row)}
    if(direct!=null){
     val key=historyAnchorKey(row,generation)
     // Retain a valid receipt on equal-assignment replays, including differently cut file windows.
     val value=HistorySpeakerPolicy.newAnchor(store.maintenance().value(key),candidate.revision,row,AlignedVoiceSpan(direct.start,direct.end))
     if(value!=null)store.maintenance().put(LocalMeta(key,value))
    }
   }
   reference?.let{used+=it}
   assessment.conflicting.forEach{used+=references.getValue(it.sampleId)}
   previous?.let{used+=it}
  }
  // Preference and credential changes can occur while the Room transaction is open.
  val recheck=checks(context,store)
  check(recheck.allUsable(used)){"FILE_VOICE_ROSTER_CHANGED_DURING_COMMIT"}
  return changed
 }
 private fun storeAssignment(store:LocalStore,assignment:IdentityAssignment){
  store.voices().assign(assignment)
  store.voices().revision(IdentityRevision(utteranceId=assignment.utteranceId,personId=assignment.personId,source=assignment.source,state=assignment.state))
  store.speech().row(assignment.utteranceId)?.let{CloudNameReviewJournal.changed(store,it.recordingId,assignment)}
  if(assignment.source==IdentityPolicy.CLOUD_CONFLICT){
   val row=checkNotNull(store.speech().row(assignment.utteranceId))
   check(IdentityPolicy.matchesAnchor(row,assignment,assignment.generation))
   store.maintenance().put(LocalMeta(IdentityPolicy.conflictAnchorKey(row,assignment.generation),"1"))
   discardFileEvidence(store,row,assignment.generation)
  }
 }
 private fun discardFileEvidence(store:LocalStore,row:Utterance,generation:Long){
  for(prefix in listOf(FileVoiceEvidenceJournal.anchorPrefix(row,generation),FileVoiceEvidenceJournal.legacyAnchorPrefix(row,generation)))
   store.maintenance().removeOperationalRange(prefix,prefix.dropLast(1)+";")
 }
 internal fun hasRecordedConflict(store:LocalStore,row:Utterance,generation:Long)=
  store.maintenance().value(IdentityPolicy.conflictAnchorKey(row,generation))=="1"||
   store.maintenance().value(IdentityPolicy.legacyConflictAnchorKey(row,generation))=="1"
 private fun historyAnchorKey(row:Utterance,generation:Long)=
  "voice-history-anchor:$generation:${row.recordingId}:"+TosSigning.hash(row.id.toByteArray(Charsets.UTF_8))

 internal fun localReviewClaims(context:Context,store:LocalStore,rows:List<Utterance>,
  assignments:Map<String,IdentityAssignment>,conflicts:Set<String>,generation:Long):List<ShortVoiceClaim>{
  check(store.inTransaction())
  if(CloudOnlyVoiceMode.enabled)return emptyList()
  val candidates=ExistingCandidates(checks(context,store),generation)
  val playback=AssistantPlaybackProtection.read(store,rows.map{it.recordingId})
  return rows.mapNotNull{row->
   if(playback.overlaps(row))return@mapNotNull null
   val assignment=assignments[row.id]?.takeIf{it.source=="CLOUD_FILE"&&it.sourceRevision==row.revision}?:return@mapNotNull null
   val ref=candidates.reference(row,assignment,row.id in conflicts)?:return@mapNotNull null
   val span=if(row.sourceSpeaker==ref.alias||row.sourceSpeaker==ref.providerId)SampleRange(row.startSample,row.endSample)
    else HistorySpeakerPolicy.readAnchor(store.maintenance().value(historyAnchorKey(row,generation)),assignment.revision,row)
     ?.takeIf{it.start==row.startSample&&it.end==row.endSample}?.let{SampleRange(it.start,it.end)}
   span?.let{ShortVoiceClaim(row.id,row.revision,assignment.revision,candidates.canonical(ref.personId),ref,it)}
  }
 }

 internal fun removeRecordingEvidence(store:LocalStore,recording:String,generation:Long){
  StreamAnonymousEvidence.clear()
  check(store.inTransaction())
  SpeakerOverlapIndex.remove(store,recording,generation)
  ShortVoiceReview.remove(store,recording,generation)
  ShortAnonymousArchive.remove(store,recording,generation)
  WholeConversationSpeakers.remove(store,recording,generation)
  AnonymousVoiceGroups.remove(store,recording,generation)
  val meta=store.maintenance()
  meta.remove(CloudNameReviewJournal.key(recording,generation))
  for(prefix in listOf(StreamVoiceReview.prefix(recording,generation),"voice-history-anchor:$generation:$recording:",IdentityPolicy.conflictRecordingPrefix(generation,recording),FileVoiceEvidenceJournal.recordingPrefix(generation,recording)))
   meta.removeOperationalRange(prefix,prefix.dropLast(1)+";")
  for(row in store.speech().recording(recording)){
   meta.remove(CloudNameReviewJournal.enforcedKey(row.id,generation))
   meta.remove(IdentityPolicy.legacyConflictAnchorKey(row,generation))
   val prefix=FileVoiceEvidenceJournal.legacyAnchorPrefix(row,generation)
   meta.removeOperationalRange(prefix,prefix.dropLast(1)+";")
  }
  for(job in store.speech().recordingJobs(recording)){
   meta.remove(scopedFileKey(job))
   FileJobResume.automaticIdentityKey(job)?.let(meta::remove)
  }
 }
 /** Scope old keys while their exact recording and coordinates are still known. */
 internal fun scopeLegacyEvidence(store:LocalStore,row:Utterance,generation:Long){
  check(store.inTransaction())
  val meta=store.maintenance()
  val legacyConflict=IdentityPolicy.legacyConflictAnchorKey(row,generation)
  if(meta.value(legacyConflict)=="1"){
   meta.put(LocalMeta(IdentityPolicy.conflictAnchorKey(row,generation),"1"));meta.remove(legacyConflict)
  }
  val prefix=FileVoiceEvidenceJournal.legacyAnchorPrefix(row,generation)
  val destination=FileVoiceEvidenceJournal.anchorPrefix(row,generation)
  var after=""
  while(true){
   val batch=meta.operationalKeys(prefix,prefix.dropLast(1)+";",after)
   if(batch.isEmpty())return
   for(legacy in batch){
    val key=destination+legacy.removePrefix(prefix)
    if(meta.value(key)==null)meta.value(legacy)?.let{meta.put(LocalMeta(key,it))}
    meta.remove(legacy)
   }
   after=batch.last()
  }
 }

 internal fun historySpeakers(context:Context,store:LocalStore,rows:List<Utterance>,
  assignments:Map<String,IdentityAssignment>,conflicts:Set<String>,generation:Long,
  liveGroups:LiveAnonymousGroups?=null,
  scheduleReview:Boolean=true,
  localShortGroups:Boolean=false,
  onBeforeShortGroups:((Map<String,HistorySpeakerDecision>)->Unit)?=null,
  onGroupEvidence:((HistorySpeakerPolicy.GroupEvidence)->Unit)?=null):Map<String,HistorySpeakerDecision>{
  check(store.inTransaction())
  if(CloudOnlyVoiceMode.enabled) return cloudOnlyHistorySpeakers(context,store,rows,assignments,generation)
  val people=store.voices().allPeople().associateBy{it.id}
  val parents=people.mapValues{it.value.mergedInto}
  val candidates=ExistingCandidates(checks(context,store),generation)
  val recordingIds=rows.map{it.recordingId}.distinct()
  val playback=AssistantPlaybackProtection.read(store,recordingIds)
  val playbackRows=rows.filter{it.final&&!it.hidden&&playback.overlaps(it)}.mapTo(mutableSetOf()){it.id}
  val named=mutableMapOf<String,ConversationSpeaker.Person>()
  val blocked=conflicts.toMutableSet()
  val receipts=mutableMapOf<String,String>()
  val anchorRows=rows.filter{it.id !in playbackRows&&assignments[it.id]?.source=="CLOUD_FILE"&&HistorySpeakerPolicy.cluster(it)!=null}
  val receiptKeys=anchorRows.associate{it.id to historyAnchorKey(it,generation)}
  receiptKeys.values.chunked(400).forEach{keys->store.maintenance().values(keys).forEach{receipts[it.id]=it.value}}
  val anchors=mutableMapOf<String,AlignedVoiceSpan>()
  for(row in rows){
   val assignment=assignments[row.id]?:continue
   if(row.id in playbackRows&&assignment.source!="HUMAN")continue
   val direct=ConversationSpeakers.key(ReviewedTurn(row,assignment),generation,row.id in conflicts,
    canonical={id->people[id]?.takeUnless{it.deleted}?.let{cn.anran.aiassistant.direct.domain.PersonGraph.resolve(id,parents)}?.takeIf{people[it]?.deleted==false}},
    cloudPerson={u,a,c->candidates.reference(u,a,c)?.let{candidates.canonical(it.personId)}}) as? ConversationSpeaker.Person
   if(direct==null){
    if(assignment.source=="HUMAN"||assignment.personId!=null||IdentityPolicy.cloudConflict(row,assignment,generation))blocked+=row.id
    continue
   }
   named[row.id]=direct
   val span=HistorySpeakerPolicy.readAnchor(receiptKeys[row.id]?.let(receipts::get),assignment.revision,row)
   if(span!=null)anchors[row.id]=span
  }
  val gaps=recordingIds.chunked(400).flatMap{store.gaps().historyBoundaries(it,generation)}.distinctBy{it.id}
  val overlap=recordingIds.mapNotNull{id->
   val recording=store.recordings().find(id)?:return@mapNotNull null
   SpeakerOverlapIndex.read(store,recording,generation)?.let{id to it}
  }.toMap()
  val manual=rows.filter{IdentityPolicy.manualAnchor(it,assignments[it.id],generation)}.mapTo(mutableSetOf()){it.id}
  val recordedBreaks=HistorySpeakerPolicy.recordedBreaks(gaps)
  val breaks=(recordedBreaks.keys+playback.byRecording.keys).associateWith{
   Coverage.merge(recordedBreaks[it].orEmpty()+playback.byRecording[it].orEmpty())
  }
  val cloudNames=named.keys.filterTo(mutableSetOf()){StreamVoiceReviewPolicy.requiresLocalReview(assignments[it]?.source)}
  val streamReview=StreamVoiceReview.decisions(context,store,rows,assignments,cloudNames,schedule=scheduleReview)
  val unverified=StreamVoiceReviewPolicy.unverified(cloudNames,assignments,streamReview.supported+streamReview.compatible)
  val withheld=ShortVoiceReview.currentWithheld(context,store,rows,assignments-playbackRows,conflicts,generation,overlap,breaks)
  val base=HistorySpeakerPolicy.resolve(rows,named-withheld-unverified,anchors-withheld-unverified-streamReview.compatible,blocked+unverified,breaks,overlap,manual,withheld,playbackRows,onGroupEvidence)
   .mapValues{(id,decision)->if(id in streamReview.compatible&&decision.speaker is ConversationSpeaker.Person)decision.copy(legacyCloudName=true)else decision}
  val protected=assignments.filterValues{it.source=="HUMAN"||it.source==IdentityPolicy.CLOUD_CONFLICT||it.personId!=null}.keys+withheld
  val sealed=AnonymousVoiceGroups.apply(context,store,rows,gaps,breaks,overlap,protected,generation,base)
  val excluded=protected+blocked+playbackRows
  val projected=liveGroups?.project(store,rows,breaks,overlap,excluded,sealed,shortTurns=localShortGroups)
   ?:LiveAnonymousGroups.applyLatest(context,generation,store,rows,breaks,overlap,excluded,sealed)
  val anonymous=StreamAnonymousEvidence.project(store,streamReview.rejected,projected,blocked+playbackRows,breaks)
  onBeforeShortGroups?.invoke(anonymous)
  return if(localShortGroups)ShortAnonymousArchive.apply(context,store,rows,breaks,overlap,excluded,generation,anonymous)else anonymous
 }

 // For both the transcript and the compact history query, callers first check the audio/revision anchor.
 internal fun cloudHistoryPerson(access:VoiceReferenceChecks,sampleId:String):String?{
  val sample=access.sample(sampleId)?:return null
  val reference=VoiceReference(sample.id,sample.personId,sample.providerId?:return null,sample.alias,
   sample.consentVersion,sample.voiceConfigId?:return null)
  return if(runCatching{access.usable(reference)}.getOrDefault(false))access.canonical(sample.personId) else null
 }

 private fun cloudOnlyHistorySpeakers(context:Context,store:LocalStore,rows:List<Utterance>,
  assignments:Map<String,IdentityAssignment>,generation:Long):Map<String,HistorySpeakerDecision>{
  val access=checks(context,store)
  
  val decisions=linkedMapOf<String,HistorySpeakerDecision>()
  for(row in rows.sortedWith(compareBy<Utterance>{it.startSample}.thenBy{it.id})){
   if(!row.final||row.hidden){
    decisions[row.id]=HistorySpeakerDecision(null)
    continue
   }
   val assignment=assignments[row.id]
   val person=when {
    assignment?.source=="HUMAN"&&IdentityPolicy.manualAnchor(row,assignment,generation)&&assignment.state=="CONFIRMED" ->
     assignment.personId?.let(access::canonical)
    assignment?.source in setOf("CLOUD_STREAM","CLOUD_FILE")&&assignment!=null&&IdentityPolicy.matchesAnchor(row,assignment,generation) ->
     assignment.sampleId?.let{cloudHistoryPerson(access,it)}
    else->null
   }
   val cluster=row.providerSpeaker()?.takeUnless{assignment?.source=="HUMAN"||person!=null}
   val number=cluster?.providerTag?.toIntOrNull()
   decisions[row.id]=HistorySpeakerDecision(person?.let(ConversationSpeaker::Person)?:cluster,
    anonymousNumber=number,supportedGroup=cluster!=null)
  }
  return decisions
 }

 /** Profile fields must follow the same direct-name verdict as history, including short-turn and playback vetoes. */
 internal fun directlyVerifiedCloudTurns(context:Context,store:LocalStore,sources:List<Utterance>,generation:Long):Set<String>{
  check(store.inTransaction())
  if(sources.isEmpty())return emptySet()
  val directAssignments=sources.map{it.id}.chunked(400).flatMap(store.voices()::contextAssignments).associateBy{it.utteranceId}
  if(CloudOnlyVoiceMode.enabled){
   val wanted=sources.mapTo(mutableSetOf()){it.id}
   val rows=sources.map{it.recordingId}.distinct().flatMap{store.speech().recording(it)}
   val assignments=rows.map{it.id}.chunked(400).flatMap(store.voices()::contextAssignments).associateBy{it.utteranceId}
   val logical=rows.map{it.recordingId}.distinct().mapNotNull(store.recordings()::find).map{it.logicalId.ifBlank{it.id}}.distinct()
   val conflicts=logical.flatMap(store.speech()::speakerConflictsNow).toHashSet()
   val resolved=historySpeakers(context,store,rows,assignments,conflicts,generation,scheduleReview=false)
   return resolved.filter{(id,decision)->id in wanted&&assignments[id]?.source?.startsWith("CLOUD_")==true&&
    decision.speaker is ConversationSpeaker.Person}.keys
  }
  val cloud=sources.filter{StreamVoiceReviewPolicy.requiresLocalReview(directAssignments[it.id]?.source)}.mapTo(mutableSetOf()){it.id}
  val positive=StreamVoiceReview.decisions(context,store,sources,directAssignments,cloud,schedule=false).supported
  if(positive.isEmpty())return emptySet()
  val wanted=sources.mapTo(mutableSetOf()){it.id}
  val rows=sources.map{it.recordingId}.distinct().flatMap{store.speech().recording(it)}
  val assignments=rows.map{it.id}.chunked(400).flatMap(store.voices()::contextAssignments).associateBy{it.utteranceId}
  val logical=rows.map{it.recordingId}.distinct().mapNotNull(store.recordings()::find).map{it.logicalId.ifBlank{it.id}}.distinct()
  val conflicts=logical.flatMap(store.speech()::speakerConflictsNow).toHashSet()
  val resolved=historySpeakers(context,store,rows,assignments,conflicts,generation,scheduleReview=false)
  return resolved.filter{(id,decision)->id in wanted&&StreamVoiceReviewPolicy.requiresLocalReview(assignments[id]?.source)&&
   StreamVoiceReviewPolicy.directNameMayProvideBackground(decision)}.keys
 }
 internal fun correctionScope(context:Context,expected:Utterance,generation:Long):CorrectionScope {
  val store=LocalStore.get(context)
  return store.runInTransaction(java.util.concurrent.Callable {
   correctionReview(context,store,expected,generation).first
  })
 }
 private fun correctionReview(context:Context,store:LocalStore,expected:Utterance,generation:Long):
  Pair<CorrectionScope,WholeConversationSpeakers.Plan?> {
   check(context.getSharedPreferences("settings",0).getLong("generation",0)==generation)
   val row=checkNotNull(store.speech().row(expected.id))
   require(row==expected&&row.final&&!row.hidden&&
    (CloudOnlyVoiceMode.enabled||TranscriptReducer.hasAudioAnchor(row))){"话轮已变化，请重新打开"}
   val record=checkNotNull(store.recordings().find(row.recordingId))
   val logical=record.logicalId.ifBlank{record.id}
   val assignments=store.business().historyAssignmentsNow(logical,generation).associateBy{it.utteranceId}
   val transcript=store.business().transcriptNow(logical)
   if(CloudOnlyVoiceMode.enabled)return ConversationSpeakers.providerReview(logical,generation,row,transcript,assignments){
    store.voices().batchCorrectedTurns(row.recordingId,row.epoch,generation).toHashSet()
   } to null
   val source=ReviewedTurn(row,assignments[row.id])
   val conflicts=store.speech().speakerConflictsNow(logical).toHashSet()
   val rows=transcript.map{ReviewedTurn(it,assignments[it.id])}
   val base=historySpeakers(context,store,transcript,assignments,conflicts,generation,localShortGroups=record.endedAt!=null)
   val plan=if(record.endedAt!=null&&WholeConversationSpeakers.hasReceipt(store,logical,generation))
    WholeConversationSpeakers.plan(context,store,logical,generation,transcript,assignments,conflicts,base) else null
   val decisions=if(plan!=null)
    WholeConversationSpeakers.apply(context,store,logical,generation,transcript,assignments,conflicts,base,preparedPlan=plan)
   else base
   return ConversationSpeakers.review(logical,generation,source,rows){
    ConversationSpeakers.correctionKey(it.row.id,decisions[it.row.id])
   } to plan
 }
 internal fun correctReviewed(context:Context,expected:CorrectionScope,person:Person?,all:Boolean,explicitHistory:Boolean):String =
  cn.anran.aiassistant.direct.maintenance.OperationGate.shared {
   val store=LocalStore.get(context)
   val (count,refresh,edited)=store.runInTransaction(java.util.concurrent.Callable {
    val (fresh,before)=correctionReview(context,store,expected.source.row,expected.generation)
    val members=ConversationSpeakers.targets(expected,fresh,all)
    if(person!=null)require(store.voices().person(person.id)==person&&!person.deleted&&person.mergedInto==null){"目标人物已变化"}
    val changed=members.count{writeManual(store,it,person?.id,expected.generation,all)}
    if(changed>0)cn.anran.aiassistant.direct.project.invalidateProjectSources(store,fresh.source.row.recordingId,expected.generation)
    if(changed>0&&before!=null){
     val (_,after)=correctionReview(context,store,fresh.source.row,expected.generation)
     if(after!=null)WholeConversationSpeakers.retainAfterCorrection(store,fresh.logical,expected.generation,before,after)
    }
    if(changed==0 && person!=null){
     // Explicitly confirming even the same person on one turn takes it out of future batches.
     store.voices().revision(IdentityRevision(utteranceId=fresh.source.row.id,personId=person.id,source="HUMAN",
      state=if(all)"REAFFIRMED_BATCH" else "REAFFIRMED"))
    }
    Triple(members.size,changed>0&&before!=null,changed>0)
   })
   if(refresh)runCatching{WholeConversationSpeakers.refreshRequested(context,expected.source.row.recordingId,expected.generation)}
   cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
   if(edited){
    runCatching{cn.anran.aiassistant.direct.summary.SummaryRepository.invalidate(context,expected.source.row.recordingId)}
    runCatching{cn.anran.aiassistant.direct.sheets.SheetsJobs.corrected(context,expected.logical,expected.generation)}
   }
   val row=expected.source.row
   val capture=cn.anran.aiassistant.direct.capture.CaptureStatus.state.value
   val live=cn.anran.aiassistant.direct.capture.ConversationActivity.matches(capture.mode,capture.sessionId?:capture.outputSourceRecording,capture.logicalId,row.recordingId,expected.logical,true)
   val feedback=if(person!=null&&TranscriptReducer.hasAudioAnchor(row)&&(live||explicitHistory))
    runCatching{VoiceSuggestions.request(context,row.id,live,explicitHistory)}.getOrDefault("取样建议未生成") else ""
   val skipped=if(all&&expected.protectedCount>0)"，已保留 ${expected.protectedCount} 段人工更正" else ""
   (if(edited)"已更正" else "已确认")+" $count 段"+skipped+if(feedback.isEmpty())"" else "。$feedback"
  }
 internal fun writeManual(store:LocalStore,turn:ReviewedTurn,personId:String?,generation:Long,batch:Boolean=false):Boolean{
  check(store.inTransaction())
  require(!batch||!turn.protectedFromBatch(generation))
  val row=turn.row;val old=turn.assignment
  if(IdentityPolicy.manualAnchor(row,old,generation)&&old?.sourceRevision==row.revision&&old.personId==personId)return false
  fun identityValue(person:String?,source:String?,state:String?)=JSONObject()
   .put("person_id",person?:JSONObject.NULL).put("source",source?:JSONObject.NULL).put("state",state?:JSONObject.NULL).toString()
  val effectiveOld=old?.takeIf{IdentityPolicy.matchesAnchor(row,it,generation)}
  val before=identityValue(effectiveOld?.personId,effectiveOld?.source,effectiveOld?.state)
  val after=identityValue(personId,"HUMAN",if(personId==null)"UNKNOWN"else "CONFIRMED")
  if(before!=after){
   val recording=checkNotNull(store.recordings().find(row.recordingId))
   store.edits().insert(cn.anran.aiassistant.direct.data.ConversationEdit(logicalId=recording.logicalId.ifBlank{recording.id},
    generation=generation,kind="IDENTITY",recordingId=recording.id,utteranceId=row.id,sourceRevision=row.revision,
    beforeValue=before,afterValue=after))
  }
  store.suggestions().invalidateSource(row.id,"HUMAN_ASSIGNMENT_CHANGED",System.currentTimeMillis())
  val next=IdentityAssignment(row.id,row.revision,personId,null,"HUMAN",if(personId==null)"UNKNOWN"else "CONFIRMED",
   Math.addExact(old?.revision?:0,1),generation,audioStart=row.startSample,audioEnd=row.endSample)
  store.voices().assign(next)
  store.voices().revision(IdentityRevision(utteranceId=row.id,personId=personId,source="HUMAN",
   state=if(batch&&personId!=null)"CONFIRMED_BATCH" else "CONFIRMED_SCOPE_ONLY",createdAt=next.createdAt))
  discardFileEvidence(store,row,generation)
  return true
 }
 fun createPerson(context:Context,name:String,notes:String,consent:Boolean):String{
  val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
  return PersonRepository.save(context,null,cn.anran.aiassistant.direct.domain.PersonFields(name,notes),consent,generation)
 }
 fun updatePerson(context:Context,id:String,name:String,notes:String){
  require(name.trim().length in 1..40&&notes.length<=4000)
  val store=LocalStore.get(context)
  store.personVocabularyTransaction{
   val dao=store.voices()
   val old=dao.person(id)?:return@personVocabularyTransaction
   dao.update(old.copy(name=name.trim(),notes=notes,revision=old.revision+1))
   cn.anran.aiassistant.direct.domain.PersonContextRepository.invalidate(store,listOf(id))
  }
  cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
 }
 fun grant(context:Context,id:String){
  val store=LocalStore.get(context)
  DirectSpeech.get(context).changeVoiceScope{
   store.personVocabularyTransaction{
    val old=store.voices().person(id)?:return@personVocabularyTransaction
    grantInTransaction(store,old)
   }
  }
  cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
 }
 internal fun grantInTransaction(store:LocalStore,person:Person,now:Long=System.currentTimeMillis()):Person{
  check(store.inTransaction())
  require(!person.deleted&&person.mergedInto==null&&store.voices().person(person.id)==person){"人物或授权已变化，请重新选择"}
  cn.anran.aiassistant.direct.domain.PersonContextRepository.invalidate(store,listOf(person.id))
  store.suggestions().invalidatePeople(listOf(person.id),"CONSENT_CHANGED",now)
  for(sample in store.voices().personSamples(person.id))LiveEnrollmentClips.remove(store,sample)
  val updated=person.copy(consentAt=now,revokedAt=null,consentVersion=Math.addExact(person.consentVersion,1),revision=Math.addExact(person.revision,1))
  store.voices().update(updated)
  return updated
 }
 fun revoke(context:Context,id:String,deletePerson:Boolean=false){
  cn.anran.aiassistant.direct.capture.LocalPlayback.interrupt();val store=LocalStore.get(context);val dao=store.voices();val now=System.currentTimeMillis()
  DirectSpeech.get(context).changeVoiceScope{store.personVocabularyTransaction{
   val people=dao.allPeople();val members=PersonRepository.members(id,people)
   cn.anran.aiassistant.direct.domain.PersonContextRepository.invalidate(store,members,now,deletePerson)
   if(deletePerson){
    val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
    val projects=cn.anran.aiassistant.direct.project.ProjectIndex(store.maintenance(),generation)
    members.forEach(projects::forgetPerson)
    cn.anran.aiassistant.direct.domain.MemoryIndex(store.maintenance(),generation).forget(people=members.toSet())
   }
   if(deletePerson)members.chunked(120).forEach(store.personRelationMerges()::removePeople)
   if(deletePerson)members.chunked(400).forEach{ids->
    store.profiles().removeRelationCandidateHistory(ids)
    store.profiles().removeRelationCandidateFacts(ids)
    store.profiles().removeRelationCandidates(ids)
    store.personRelationEvents().removePeople(ids)
    store.personRelations().removePeople(ids)
   }
   if(deletePerson)members.chunked(400).forEach(store.personBirthdays()::remove)
   if(deletePerson)members.chunked(400).forEach(store.personAvatars()::remove)
   if(deletePerson)members.forEach{personId->store.maintenance().remove("portrait:"+personId)}
   SeedVoiceClips.revoke(context,store,context.getSharedPreferences("settings",0).getLong("generation",0),members.toSet())
   store.suggestions().invalidatePeople(members.toList(),"CONSENT_REVOKED_OR_PERSON_REMOVED",now)
   for(old in people.filter{it.id in members}){
    dao.update(old.copy(name=if(deletePerson)"已移除人物"else old.name,notes=if(deletePerson)""else old.notes,aliases=if(deletePerson)""else old.aliases,company=if(deletePerson)""else old.company,position=if(deletePerson)""else old.position,profession=if(deletePerson)""else old.profession,revokedAt=now,deleted=deletePerson||old.deleted,revision=old.revision+1))
    for(sample in dao.personSamples(old.id)){
     LiveEnrollmentClips.remove(store,sample)
     RegisteredVoiceTemplates.remove(store,sample)
     if(sample.state!="DELETED"){File(context.cacheDir,"voice-clips/${sample.id}.wav").delete();clearAuditions(context,sample.id);dao.requestDelete(sample.id,now)}
    }
   }
  }}
  CloudTestSeed.refreshLocal(store,context.getSharedPreferences("settings",0).getLong("generation",0))
  if(deletePerson){
   cn.anran.aiassistant.direct.platform.BirthdayNotifications.schedule(context,replaceRefresh=true)
   cn.anran.aiassistant.direct.platform.BirthdayCalendarSync.request(context,replaceRefresh=true)
  }
  cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context);VoiceSuggestions.cancelAuditions(context);if(cn.anran.aiassistant.direct.capture.CaptureStatus.state.value.mode.startsWith("ENROLL"))cn.anran.aiassistant.direct.capture.CaptureService.command(context,"STOP");VoiceJobs.scheduleCleanup(context)
 }
 fun removeSample(context:Context,id:String){
  val store=LocalStore.get(context);val dao=store.voices()
  if(dao.sample(id)==null)return
  DirectSpeech.get(context).changeVoiceScope{
   store.runInTransaction {
    dao.sample(id)?.let { LiveEnrollmentClips.remove(store,it);RegisteredVoiceTemplates.remove(store,it) }
    dao.requestDelete(id,System.currentTimeMillis())
   }
  }
  cn.anran.aiassistant.direct.capture.LocalPlayback.interrupt()
  File(context.cacheDir,"voice-clips/$id.wav").delete();clearAuditions(context,id)
  cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
  VoiceJobs.scheduleCleanup(context);VoiceJobs.schedule(context)
 }
 internal fun addFromRecording(context:Context,personId:String,recordingId:String,start:Long,end:Long,id:String=UUID.randomUUID().toString(),confirmedPerson:Person?=null,expectedGeneration:Long?=null):VoiceSample{
  val store=LocalStore.get(context)
  val settings=context.getSharedPreferences("settings",0)
  val generation=settings.getLong("generation",0)
  val person=store.voices().person(personId)?:error("人物不存在")
  require(confirmedPerson==null || (confirmedPerson==person && expectedGeneration==generation)){"人物或授权已变化，请重新选择"}
  require((person.consentAt!=null||confirmedPerson!=null)&&person.revokedAt==null&&!person.deleted&&person.mergedInto==null){"请先获得声纹处理授权"}
  val recording=store.recordings().find(recordingId)?:error("原音不存在")
  fun checkPlayback(){
   require(!AssistantPlaybackProtection.read(store,listOf(recordingId)).overlaps(recordingId,start,end)){
    "所选片段可能收进小听播报，请选择播报时段以外的原音"
   }
  }
  checkPlayback()
  val pcm=readPcm(context,recording,start,end)
  val quality=try{VoiceQualityPolicy.inspect(pcm)}finally{pcm.fill(0)}
  val sample=store.personVocabularyCall(java.util.concurrent.Callable {
   val dao=store.voices()
   require(settings.getLong("generation",0)==generation&&store.recordings().find(recordingId)==recording){"原音已变化"}
   checkPlayback()
   val fresh=dao.person(personId)
   require(fresh!=null && fresh.consentVersion==person.consentVersion && fresh.consentAt==person.consentAt &&
    fresh.revokedAt==null && !fresh.deleted && fresh.mergedInto==null && (confirmedPerson==null || confirmedPerson==fresh)){"授权已变化"}
   val owner=if(fresh.consentAt==null)grantInTransaction(store,fresh)else fresh
   val sample=VoiceSample(id,personId,recordingId,start,end,"aid_"+id.replace("-",""),generation,
    owner.consentVersion,requireNotNull(owner.consentAt),if(quality.eligible)"LOCAL_REVIEW"else "QUALITY_REJECTED",
    qualityJson(quality).toString(),quality.pcmHash)
   require(VoiceSuggestions.acousticApprovalAllowed(store,sample)){"此语音片段有多人发言，请选择可单独辨认的原音"}
   require(dao.duplicate(quality.pcmHash).none{it.id!=id}){"此片段已经关联样本，请勿重复注册"}
   val existing=dao.sample(id)
   require(existing==null||(existing.state=="CAPTURING"&&existing.deleteRequestedAt==null&&
    existing.consentVersion==person.consentVersion&&existing.generation==generation)){"旧授权或已删除采样不能重新启用"}
   if(existing==null)dao.add(sample)else dao.update(sample)
   sample
  })
  if(person.consentAt==null)cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
  return sample
 }
 fun approve(context:Context,id:String){
  val store=LocalStore.get(context)
  store.runInTransaction{approveInTransaction(context,store,id)}
  VoiceJobs.schedule(context)
 }
 internal fun approveInTransaction(context:Context,store:LocalStore,id:String){
  check(store.inTransaction())
  val dao=store.voices()
  val sample=dao.sample(id)?:error("样本不存在")
  require(sample.state=="LOCAL_REVIEW"&&sample.deleteRequestedAt==null&&VoiceSuggestions.sampleAllowed(context,sample))
  require(VoiceSuggestions.acousticApprovalAllowed(store,sample)){"此语音片段有多人发言，请选择可单独辨认的原音"}
  val person=dao.person(sample.personId)?:error("人物不存在")
  require(!person.deleted&&person.revokedAt==null&&person.consentAt==sample.consentAt&&person.consentVersion==sample.consentVersion)
  require(sample.generation==context.getSharedPreferences("settings",0).getLong("generation",0))
  val next=if(store.recordings().find(sample.recordingId)?.endedAt==null&&!LiveEnrollmentClips.has(store,sample))"WAITING_SOURCE_SEAL" else "QUEUED"
  dao.update(sample.copy(state=next,reviewedAt=System.currentTimeMillis()))
 }
 fun ended(context:Context,recording:String){VoiceSuggestions.sealed(context,recording)}
 private fun fileBackfillTurns(context:Context,store:LocalStore,recording:String,start:Long,end:Long,generation:Long):Sequence<Utterance>{
  val checked=ExistingCandidates(checks(context,store),generation)
  val playback=AssistantPlaybackProtection.read(store,listOf(recording))
  val rows=store.speech().voiceBackfillTurns(recording,start,end)
  val assignments=rows.map{it.id}.chunked(400).flatMap(store.voices()::contextAssignments).associateBy{it.utteranceId}
  val streams=assignments.values.filter{it.source=="CLOUD_STREAM"}.mapTo(mutableSetOf()){it.utteranceId}
  val rejected=StreamVoiceReview.decisions(context,store,rows,assignments,streams,schedule=false)
   .rejectedAssignments.keys
  return rows.asSequence().filter{row->
   TranscriptReducer.hasAudioAnchor(row)&&!playback.overlaps(row)&&!hasRecordedConflict(store,row,generation)&&IdentityPolicy.needsFileBackfill(row,store.voices().assignment(row.id),
    generation,store.speech().speakerConflict(row.id),row.id in rejected,checked::sampleUsable)
  }
 }
 internal fun needsFileBackfill(context:Context,store:LocalStore,job:CloudJob)=
  fileBackfillTurns(context,store,job.recordingId,job.startSample,job.endSample,job.generation).any()

 private fun recordingBackfillTurns(context:Context,store:LocalStore,recording:Recording,generation:Long)=
  fileBackfillTurns(context,store,recording.id,0,recording.samples,generation)
   .filter{it.startSample>=0&&it.endSample<=recording.samples}

 internal fun hasImportBackfillTarget(context:Context,store:LocalStore,recording:Recording,generation:Long)=
  recording.endedAt!=null&&recording.samples>=SpeakerAttributionPolicy.MIN_SAMPLES&&
   recordingBackfillTurns(context,store,recording,generation).any()

 private fun scopedFileKey(job:CloudJob)="voice-scoped-file:${job.generation}:${job.id}"

 private fun enqueueScopedParts(dao:SpeechData,root:CloudJob,targets:List<SampleRange>,existing:List<CloudJob>,playback:List<SampleRange>):Boolean{
  val previousCoverage=existing.filterNot{
   it.errorCode==FileJobResume.ASSISTANT_PLAYBACK&&FileJobResume.canRequeueIdentity(it,root.generation)
  }
  val uncovered=IdentityFilePlanning.clips(SampleRange(root.startSample,root.endSample),targets,
   previousCoverage.map{SampleRange(it.startSample,it.endSample)}+playback)
  val known=existing.associateBy{it.id}
  for(part in uncovered){
   val id="${root.id}:${part.start}"
   val replacement=root.copy(id=id,startSample=part.start,endSample=part.end)
   if(known[id]?.let{it.errorCode==FileJobResume.ASSISTANT_PLAYBACK&&FileJobResume.canRequeueIdentity(it,root.generation)}==true){
    dao.updateJob(replacement)
   }else check(dao.enqueue(replacement)!=-1L)
  }
  return uncovered.isNotEmpty()
 }

 fun queueBackfill(context:Context,recordingId:String,explicit:Boolean):String{
  if(CloudOnlyVoiceMode.enabled)return "发言人以实时和导入识别返回为准"
  val prefs=context.getSharedPreferences("settings",0);val generation=prefs.getLong("generation",0)
  fun allowed()=prefs.getBoolean("cloud_voice",false)&&
   (explicit||(prefs.getBoolean("voice_backfill",false)&&prefs.getBoolean("cloud_storage",false)))&&
   prefs.getLong("generation",0)==generation
  if(!allowed())return "未开启云人物比对或自动文件回填，未提交"
  val store=LocalStore.get(context);val recording=store.recordings().find(recordingId)?:return "原音不存在"
  if(recording.endedAt==null||recording.samples<16000||recording.endReason.startsWith("VOICE_SAMPLE"))
   return "请先等待对话录音封口并完成至少一个已授权样本"
  val refs=roster(context)
  if(refs.isEmpty())return "请先等待录音封口并完成至少一个已授权样本"
  val currentRefs=refs.filter(checks(context,store)::usable)
  if(!allowed()||currentRefs.isEmpty())return "数据空间、人物范围或授权已变化，未提交"
  val rosterText=json(currentRefs).toString();val fingerprint=TosSigning.hash(rosterText.toByteArray())
  val planned=CloudJob("identity:$recordingId:$fingerprint",recordingId,"IDENTITY_BACKFILL",0,recording.samples,generation=generation,voiceRoster=rosterText)
  val declined=store.runInTransaction<String?>{
   if(!allowed()||store.recordings().find(recordingId)!=recording)return@runInTransaction "授权、数据空间或原音已变化，未提交"
   if(!explicit&&VoiceBackfillPlanner.isImportHeld(store,recordingId,generation))return@runInTransaction "本次会话的人物识别已暂缓"
   if(!explicit&&SummarySourceGate.waitingForRecording(context,store,recordingId,generation))throw VoiceBackfillSourcesPending()
   val targets=if(explicit)listOf(SampleRange(0,recording.samples))else{
    recordingBackfillTurns(context,store,recording,generation)
     .map{SampleRange(it.startSample,it.endSample)}.toList()
   }
   if(targets.isEmpty())return@runInTransaction "没有需要自动身份回填的合格话轮，未新建付费任务"
   if(!allowed())return@runInTransaction "授权或数据空间已变化，未提交"
   val dao=store.speech()
   val protection=AssistantPlaybackProtection.read(store,listOf(recordingId))
   val playback=protection.byRecording[recordingId].orEmpty()
   val sliced=protection.overlaps(recordingId,0,recording.samples)
   val previous=dao.job(planned.id)
   if(previous==null){
    if(explicit&&!sliced)check(dao.enqueue(planned)!=-1L)
    else{
     if(!enqueueScopedParts(dao,planned,targets,emptyList(),playback))
      return@runInTransaction "没有可用于人物识别的独立音频片段，未提交"
     check(dao.enqueue(planned.copy(state="SPLIT"))!=-1L)
     if(!explicit)VoiceBackfillPlanner.markAutomaticFile(store,planned)
     store.maintenance().put(LocalMeta(scopedFileKey(planned),"1"))
    }
    return@runInTransaction null
   }
   if(previous.generation!=generation)return@runInTransaction "已有历史处理记录，未重复提交"
   val automatic=VoiceBackfillPlanner.isAutomaticFile(store,planned)
   if(explicit)VoiceBackfillPlanner.markManualFile(store,planned)
   if(previous.state=="SPLIT"&&(automatic||explicit)){
    val lower=planned.id+":";val upper=planned.id+";"
    var queued=false
    val existing=dao.identityFileParts(recordingId,generation,lower,upper)
    if(store.maintenance().value(scopedFileKey(planned))=="1"||sliced||
     explicit&&existing.any{it.errorCode==FileJobResume.ASSISTANT_PLAYBACK}){
     queued=enqueueScopedParts(dao,planned,targets,existing,playback)
    }
    val parts=dao.deferredIdentityParts(recordingId,generation,lower,upper,
     FileJobResume.AUTOMATIC_VOICE_COVERED,FileJobResume.NO_IDENTITY_ROSTER,explicit,FileJobResume.AUTOMATIC_VOICE_OFF)
    for(part in parts){
     if(!FileJobResume.canRequeueIdentity(part,generation)||protection.overlaps(recordingId,part.startSample,part.endSample)||
      (!explicit&&!needsFileBackfill(context,store,part)))continue
     dao.updateJob(planned.copy(id=part.id,startSample=part.startSample,endSample=part.endSample))
     queued=true
    }
    if(queued)return@runInTransaction null
   }
   val canRetryCovered=previous.errorCode==FileJobResume.AUTOMATIC_VOICE_COVERED&&automatic
   if((!explicit&&!canRetryCovered)||!FileJobResume.canRequeueIdentity(previous,generation))
    return@runInTransaction "已有相同范围和名册的处理记录，可查看云处理状态"
   if(sliced){
    if(!enqueueScopedParts(dao,planned,targets,emptyList(),playback))
     return@runInTransaction "没有可用于人物识别的独立音频片段，未提交"
    dao.updateJob(planned.copy(state="SPLIT"))
    store.maintenance().put(LocalMeta(scopedFileKey(planned),"1"))
    return@runInTransaction null
   }
   dao.updateJob(planned)
   null
  }
  if(declined!=null)return declined
  CloudJobs.schedule(context)
  return if(prefs.getBoolean("cloud_storage",false))"身份回填已排队；原请求会去重，结果未知不重复提交"else "已排队等待临时云音频处理授权，当前不会上传"
 }
 fun readPcm(context:Context,recording:Recording,start:Long,end:Long,reviewLive:Boolean=false):ByteArray{
  if(reviewLive&&recording.endedAt==null){
   val generation=context.getSharedPreferences("settings",0).getLong("generation",0)
   require(start>=0&&end>start&&end-start in 80000..480000)
   return requireNotNull(ActiveRecordingPcm.read(context,recording,generation,start,end,480000)){"原音仍在写入或录音已切换，请重新选择"}
  }
  require(recording.endedAt!=null&&start>=0&&end<=recording.samples&&end-start in 80000..480000){"请选择已封口录音内5至30秒片段"}
  val prefs=context.getSharedPreferences("settings",0)
  val generation=prefs.getLong("generation",0)
  val store=LocalStore.get(context)
  check(store.recordings().find(recording.id)==recording)
  val pcm=readSealedRecordingPcm(File(context.filesDir,"audio"),recording,generation,start,end,480000,store.recoveries()::find)
  check(prefs.getLong("generation",0)==generation&&store.recordings().find(recording.id)==recording)
  return pcm
 }
 fun clip(context:Context,sample:VoiceSample,audition:Boolean=false):File{
  LiveEnrollmentClips.beginProcess(context)
  val store=LocalStore.get(context)
  val recording=store.recordings().find(sample.recordingId)?:throw ProviderFailure("VOICE_SOURCE_MISSING")
  val liveSample=LiveEnrollmentClips.hasProof(store,sample)
  fun requireUsableClip(){
   val fresh=store.voices().sample(sample.id)
   val owner=store.voices().person(sample.personId)
   check(fresh!=null&&fresh.deleteRequestedAt==null&&(audition||fresh.reviewedAt!=null)&&
    LiveEnrollmentClipCodec.proof(fresh)==LiveEnrollmentClipCodec.proof(sample)&&
    owner!=null&&!owner.deleted&&owner.revokedAt==null&&owner.consentAt==sample.consentAt&&owner.consentVersion==sample.consentVersion&&
    context.getSharedPreferences("settings",0).getLong("generation",0)==sample.generation&&
    VoiceSuggestions.sampleAllowed(context,fresh)&&((audition&&!liveSample)||VoiceSuggestions.acousticApprovalAllowed(store,fresh))){
    "原音或人物授权已变化，请重新选择"}
  }
  val registeredClip=liveSample||!audition||store.voices().sample(sample.id)!=null
  if(registeredClip)requireUsableClip()
  val pcm=(if(liveSample)LiveEnrollmentClips.read(store,sample)else null)
   ?:readPcm(context,recording,sample.startSample,sample.endSample,reviewLive=audition&&liveSample)
  val file=if(audition)File(context.cacheDir,"voice-audition/${sample.id}-${UUID.randomUUID()}.wav")else File(context.cacheDir,"voice-clips/${sample.id}.wav")
  try{
   require(TosSigning.hash(pcm)==sample.pcmHash)
   fun write(){
    file.parentFile!!.mkdirs()
    RandomAccessFile(file,"rw").use{it.setLength(0);it.write(WaveHeader.bytes(pcm.size.toLong()));it.write(pcm);it.fd.sync()}
   }
   // Revocation/deletion acquires this same transaction before removing the plaintext upload or audition file.
   if(registeredClip)store.runInTransaction{requireUsableClip();write()}else write()
   return file
  }catch(error:Throwable){file.delete();throw error}finally{pcm.fill(0)}
 }
 internal fun clearAuditions(context:Context,id:String){File(context.cacheDir,"voice-audition").listFiles()?.filter{it.isFile&&it.name.startsWith("$id-")&&it.extension=="wav"}?.forEach{it.delete()}}
 fun qualityJson(q:VoiceQuality)=JSONObject().put("duration_ms",q.durationMs).put("rms_dbfs",q.rmsDbfs).put("peak_dbfs",q.peakDbfs).put("clipped_fraction",q.clippedFraction).put("energy_active_ms",q.energyActiveMs).put("reasons",JSONArray(q.reasons)).put("speech_verified",false).put("single_speaker_verified",false).put("method","energy_heuristics_v1")
 fun json(roster:List<VoiceReference>)=JSONArray(roster.map{JSONObject().put("sampleId",it.sampleId).put("personId",it.personId).put("providerId",it.providerId).put("alias",it.alias).put("consentVersion",it.consentVersion).put("voiceConfigId",it.voiceConfigId)})
 fun parse(text:String):List<VoiceReference>{val rows=JSONArray(text);require(rows.length()<=50);return (0 until rows.length()).map{val row=rows.getJSONObject(it);VoiceReference(row.getString("sampleId"),row.getString("personId"),row.getString("providerId"),row.getString("alias"),row.getInt("consentVersion"),row.getString("voiceConfigId"))}}
}
