package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import java.util.UUID
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.capture.LocalPlaybackTicket
import cn.anran.aiassistant.direct.capture.ActiveRecordingPcm
import cn.anran.aiassistant.direct.cloud.VoiceJobs
import cn.anran.aiassistant.direct.cloud.personVocabularyCall
import cn.anran.aiassistant.direct.maintenance.OperationGate

data class VoiceAudition(val file:java.io.File,val revision:Long,val operationEpoch:Long)

/** Suggestion discovery is local. An explicit sample review can queue cloud registration. */
object VoiceSuggestions {
 private val auditionRevision=java.util.concurrent.atomic.AtomicLong()
 fun cancelAuditions(context:Context){DetailVoiceAudition.stopAll();synchronized(LocalPlayback){auditionRevision.incrementAndGet();LocalPlayback.interrupt();LocalPlayback.clearOrphanAuditions(context)}}
 internal fun playAudition(context:Context,clip:VoiceAudition,ticket:LocalPlaybackTicket,sourceId:String?=null){synchronized(LocalPlayback){
  if(clip.revision!=auditionRevision.get()||clip.operationEpoch!=OperationGate.epoch.get()||OperationGate.busy){clip.file.delete();error("试听已取消，请重新选择")}
  LocalPlayback.play(context,clip.file,ticket,deleteAfter=true,sourceId=sourceId)
 }}
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 private fun proof(row:VoiceSuggestion)=VoiceSourceProof(row.generation,row.sourceRevision,row.assignmentRevision,row.personId,row.consentVersion,row.consentAt,row.sourceStart,row.sourceEnd)
 fun sourceCurrent(context:Context,suggestion:VoiceSuggestion):Boolean {
  val store=LocalStore.get(context);val source=store.speech().row(suggestion.utteranceId)?:return false
  val person=store.voices().person(suggestion.personId)?:return false
  val recording=store.recordings().find(suggestion.recordingId)?:return false
  if(source.recordingId!=recording.id||recording.endReason.startsWith("VOICE_SAMPLE"))return false
  if(suggestion.origin==VoiceSuggestionPolicy.HISTORY_SAMPLE_WINDOW){
   // The writer can be between closing this WAV and committing its final length. The reviewed
   // copy proves this interval was already readable. A sealed WAV still has to cover the source.
   val reviewedBeforeSeal=recording.endedAt==null&&suggestion.state=="ACCEPTED"&&
    suggestion.sampleId?.let(store.voices()::sample)?.let{it.state=="WAITING_SOURCE_SEAL"||LiveEnrollmentClips.hasProof(store,it)}==true
   if(!TranscriptReducer.hasAudioAnchor(source)||!reviewedBeforeSeal&&source.endSample>availableSamples(context,recording,suggestion.generation))return false
   val current=VoiceSourceProof(generation(context),source.revision,0,person.id,person.consentVersion,person.consentAt?:-1,source.startSample,source.endSample)
   return VoiceSuggestionPolicy.currentSampleWindow(proof(suggestion),current,source.final,source.hidden,!person.deleted&&person.revokedAt==null&&person.consentAt!=null,person.mergedInto==null)
  }
  val identity=store.voices().assignment(source.id)?:return false
  if(identity.sourceRevision!=source.revision||identity.audioStart!=source.startSample||identity.audioEnd!=source.endSample)return false
  val actual=VoiceSourceProof(generation(context),source.revision,identity.revision,identity.personId.orEmpty(),person.consentVersion,person.consentAt?:-1,source.startSample,source.endSample)
  return VoiceSuggestionPolicy.current(proof(suggestion),actual,source.final,source.hidden,identity.source=="HUMAN",identity.state=="CONFIRMED",!person.deleted&&person.revokedAt==null&&person.consentAt!=null,person.mergedInto==null)&&identity.generation==suggestion.generation
 }
 private fun safe(context:Context,suggestion:VoiceSuggestion,window:VoiceWindow,checkAcoustic:Boolean=true,checkPlayback:Boolean=true):Boolean =
  window.start>=suggestion.sourceStart&&window.end<=suggestion.sourceEnd&&safeWindow(LocalStore.get(context),suggestion.recordingId,suggestion.utteranceId,window,suggestion.generation,checkAcoustic,checkPlayback)
 private fun safeWindow(store:LocalStore,recording:String,source:String,window:VoiceWindow,generation:Long,checkAcoustic:Boolean=true,checkPlayback:Boolean=true):Boolean {
  if(checkPlayback&&AssistantPlaybackProtection.read(store,listOf(recording)).overlaps(recording,window.start,window.end))return false
  if(checkAcoustic&&acousticOverlap(store,recording,generation,window.start,window.end))return false
  val gaps=store.gaps().anchored(recording);if(gaps.size>1000)return false
  val boundaries=gaps.flatMap{gap->listOfNotNull(
   if(gap.beforeRecordingId==recording)listOf(gap.beforeSample)else null,
   if(gap.afterRecordingId==recording)listOf(gap.afterSample)else null).flatten()}
  val overlap=if(store.speech().overlaps(recording,source,window.start,window.end))listOf(window)else emptyList()
  return VoiceSuggestionPolicy.safe(window,overlap,boundaries)
 }
 private fun acousticOverlap(store:LocalStore,recording:String,generation:Long,start:Long,end:Long):Boolean {
  val recorded=store.recordings().find(recording)?:return false
  return SpeakerOverlapIndex.read(store,recorded,generation)?.intersects(start,end)==true
 }
 internal fun acousticApprovalAllowed(store:LocalStore,sample:VoiceSample):Boolean =
  CloudOnlyVoiceMode.enabled||!acousticOverlap(store,sample.recordingId,sample.generation,sample.startSample,sample.endSample)
 internal fun playbackApprovalAllowed(store:LocalStore,sample:VoiceSample):Boolean =
  !AssistantPlaybackProtection.read(store,listOf(sample.recordingId)).overlaps(sample.recordingId,sample.startSample,sample.endSample)
 internal data class DetailClip(val source:ReviewedTurn,val generation:Long,val window:VoiceWindow,val hash:String,val logical:String){
  val auditionId:String get()="detail-audition:$generation:${source.row.id}:${window.start}:${window.end}:$hash"
 }
 private fun availableSamples(context:Context,record:Recording,generation:Long):Long =
  if(record.endedAt!=null)record.samples else ActiveRecordingPcm.checkpoint(context,record,generation)?:0L
 internal fun detailSourceCurrent(context:Context,clip:DetailClip):Boolean{
  val store=LocalStore.get(context);val row=clip.source.row
  val record=store.recordings().find(row.recordingId)?:return false
  return generation(context)==clip.generation&&store.speech().row(row.id)==row&&store.voices().assignment(row.id)==clip.source.assignment&&
   row.endSample<=availableSamples(context,record,clip.generation)&&safeWindow(store,record.id,row.id,clip.window,clip.generation)
 }
 internal fun detailClip(context:Context,row:Utterance,record:Recording,expectedGeneration:Long):DetailClip? {
  if(!row.final||row.hidden||!TranscriptReducer.hasAudioAnchor(row)||TranscriptReducer.isFileWordRecovery(row)||
   row.id=="${row.epoch}:aggregate"||record.id!=row.recordingId||
   record.endReason.startsWith("VOICE_SAMPLE")||row.endSample>availableSamples(context,record,expectedGeneration))return null
  val store=LocalStore.get(context)
  if(store.speech().row(row.id)!=row||generation(context)!=expectedGeneration||
   cn.anran.aiassistant.direct.maintenance.AudioRetention.isCleared(store,expectedGeneration,record.id))return null
  val source=ReviewedTurn(row,store.voices().assignment(row.id))
  for(window in VoiceSuggestionPolicy.windows(row.startSample,row.endSample)){
   if(!safeWindow(store,record.id,row.id,window,expectedGeneration))continue
   val pcm=VoiceIdentity.readPcm(context,record,window.start,window.end,reviewLive=true)
   val quality=try{VoiceQualityPolicy.inspect(pcm)}finally{pcm.fill(0)}
   if(quality.eligible&&store.voices().duplicate(quality.pcmHash).isEmpty())return DetailClip(source,expectedGeneration,window,quality.pcmHash,record.logicalId.ifBlank{record.id})
  }
  return null
 }
 internal data class DetailRegistration(val sampleId:String,val status:String,val participant:SampleParticipant?=null,val deferred:Boolean=false){
  val liveIssue get()=listOfNotNull(status.takeIf{deferred},participant?.takeUnless{
   it==SampleParticipant.ADDED||it==SampleParticipant.SELECTED
  }?.message).joinToString("。").ifEmpty{null}
  val message get()=listOfNotNull(status,participant?.message).joinToString("。")
 }

 /** Rotation closes the writer before publishing the sealed row. Reread the same recording ID on IO. */
 private fun confirmedPcm(context:Context,clip:DetailClip):Pair<Recording,ByteArray>{
  val store=LocalStore.get(context)
  val row=clip.source.row
  repeat(41){attempt->
   require(generation(context)==clip.generation && store.speech().row(row.id)==row &&
    store.voices().assignment(row.id)==clip.source.assignment){"原话或人物归属已变化，请重新选择"}
   val recording=checkNotNull(store.recordings().find(row.recordingId)){"原音已移除"}
   require(!recording.endReason.startsWith("VOICE_SAMPLE"))
   if(recording.endedAt!=null){
    require(row.endSample<=recording.samples){"原话超出已保存录音"}
    return recording to VoiceIdentity.readPcm(context,recording,clip.window.start,clip.window.end)
   }
   if(row.endSample<=availableSamples(context,recording,clip.generation)){
    val bytes=ActiveRecordingPcm.read(context,recording,clip.generation,clip.window.start,clip.window.end,480_000)
    if(bytes!=null)return recording to bytes
   }
   if(attempt<40)Thread.sleep(25)
  }
  error("原音仍在收口，请稍后重试")
 }

 /** Confirm the owner, exact interval and cloud registration in one transaction. */
 internal fun registerDetailClip(context:Context,clip:DetailClip,target:DetailSampleTarget,grantIfNeeded:Boolean=false,
  live:LiveSampleSession?=null):DetailRegistration=OperationGate.shared {
  val session=live?.takeIf{it.generation==clip.generation&&it.logical==clip.logical&&it.current(context)}
  val store=LocalStore.get(context)
  val dao=store.voices()
  val row=clip.source.row
  val selected=target.person
  val needsGrant=selected.consentAt==null||selected.revokedAt!=null
  require(!selected.deleted&&selected.mergedInto==null&&(!needsGrant||grantIfNeeded)){"请先确认人物声纹授权"}
  val consentVersion=if(needsGrant)Math.addExact(selected.consentVersion,1)else selected.consentVersion
  val consentAt=if(needsGrant)System.currentTimeMillis()else requireNotNull(selected.consentAt)
  require(row.final&&!row.hidden&&TranscriptReducer.hasAudioAnchor(row)&&!TranscriptReducer.isFileWordRecovery(row)&&
   row.id!="${row.epoch}:aggregate"&&clip.window in VoiceSuggestionPolicy.windows(row.startSample,row.endSample))
  val id=UUID.nameUUIDFromBytes("detail-sample:${row.recordingId}:${clip.auditionId}:${row.revision}:${selected.id}:$consentVersion".toByteArray(Charsets.UTF_8)).toString()
  fun currentSource()=generation(context)==clip.generation&&store.speech().row(row.id)==row&&
   dao.assignment(row.id)==clip.source.assignment&&safeWindow(store,row.recordingId,row.id,clip.window,clip.generation)
  fun prior():DetailRegistration?{
   val prior=dao.sample(id)?:return null
   val owner=dao.person(selected.id)
   require(prior.reviewedAt!=null&&prior.deleteRequestedAt==null&&prior.personId==selected.id&&
    prior.recordingId==row.recordingId&&prior.startSample==clip.window.start&&prior.endSample==clip.window.end&&
    prior.pcmHash==clip.hash&&prior.generation==clip.generation&&prior.consentVersion==consentVersion&&
    owner!=null&&!owner.deleted&&owner.mergedInto==null&&owner.revokedAt==null&&owner.consentVersion==consentVersion&&owner.consentAt==prior.consentAt&&
    store.suggestions().forSample(id)?.state=="ACCEPTED"&&currentSource()){"原样本或授权已变化，请重新选择"}
   return DetailRegistration(id,"已保存这段样本，可查看登记进度")
  }
  store.runInTransaction(java.util.concurrent.Callable{prior()})?.let{return@shared it}
  target.requireCurrent(dao.person(selected.id))
  require(currentSource()){"人物、授权或片段已变化，请重新选择"}
  val (source,pcm)=confirmedPcm(context,clip)
  val sample:VoiceSample
  val encrypted:String?
  try{
   val quality=VoiceQualityPolicy.inspect(pcm)
   require(quality.eligible&&quality.pcmHash==clip.hash){"片段或音质已变化，请重新选择"}
   sample=VoiceSample(id,selected.id,source.id,clip.window.start,clip.window.end,"aid_"+id.replace("-",""),clip.generation,
    consentVersion,consentAt,quality=VoiceIdentity.qualityJson(quality).toString(),pcmHash=quality.pcmHash)
   encrypted=if(source.endedAt==null)LiveEnrollmentClips.prepare(store,sample,pcm)else null
  }finally{pcm.fill(0)}
  val existing=store.personVocabularyCall(java.util.concurrent.Callable{
   prior()?.let{return@Callable it}
   val current=store.recordings().find(source.id)
   require(current!=null&&current.startedAt==source.startedAt&&current.logicalId==source.logicalId&&
    (current==source||(source.endedAt==null&&current.endedAt!=null&&current.samples>=row.endSample))&&currentSource()){
    "原音、人物归属或取样范围已变化，请重新选择"}
   target.requireCurrent(dao.person(selected.id))
   require(dao.duplicate(sample.pcmHash).isEmpty()){"此片段已经关联样本，请勿重复登记"}
   if(target is DetailSampleTarget.Draft){
    target.requireUnique(dao.allPeople())
    dao.add(selected)
   }
   if(needsGrant)VoiceIdentity.grantInTransaction(store,selected,consentAt)
   dao.add(sample)
   if(encrypted!=null)LiveEnrollmentClips.save(store,sample,encrypted)
   val proposal=VoiceSuggestion(UUID.randomUUID().toString(),row.id,row.revision,0,selected.id,consentVersion,consentAt,
    source.id,row.startSample,row.endSample,clip.window.start,clip.window.end,clip.generation,
    VoiceSuggestionPolicy.HISTORY_SAMPLE_WINDOW,"ACCEPTED",quality=sample.quality,pcmHash=clip.hash,sampleId=id)
   check(store.suggestions().add(proposal)!=-1L)
   VoiceIdentity.approveInTransaction(context,store,id)
   // Preserve the legacy explicit match list, after every fallible sample check.
   if(target is DetailSampleTarget.Draft)PersonMatchPreferences.includeNewProfile(context.getSharedPreferences("settings",0),selected.id)
   null
  })
  if(existing!=null)return@shared existing
  if(needsGrant)runCatching{cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)}
  val participant=session?.let{runCatching{LiveSampleParticipants.join(context,it,id)}.getOrDefault(SampleParticipant.FAILED)}
  val scheduled=runCatching{VoiceJobs.schedule(context)}.isSuccess
  val enabled=context.getSharedPreferences("settings",0).getBoolean("cloud_storage",false)
  val status=when{
   !enabled->"样本已保存，开启「临时上传与文件补识别」后才能提交云端登记"
   !scheduled->"样本和登记任务已保存，等待后台恢复"
   else->"样本已保存，云端登记已排队"
  }
  DetailRegistration(id,status,participant,!enabled||!scheduled)
 }
 /** Called only after a human assignment, or the user's explicit history request. */
 fun request(context:Context,utteranceId:String,currentConversation:Boolean,explicitHistory:Boolean):String {
  if(!VoiceSuggestionPolicy.mayRequest(currentConversation,explicitHistory))return "仅保存人物纠正；历史取样需另行明确选择"
  val store=LocalStore.get(context);val source=store.speech().row(utteranceId)?:return "原话轮不存在"
  if(cn.anran.aiassistant.direct.maintenance.AudioRetention.isCleared(store,generation(context),source.recordingId))
   return "人物纠正已保存，原音已按设置清理，无法再取样。"
  val assignment=store.voices().assignment(utteranceId)?:return "请先确认此话轮人物"
  val person=assignment.personId?.let{store.voices().person(it)}?:return "匿名话轮不生成声纹建议"
  val windows=VoiceSuggestionPolicy.windows(source.startSample,source.endSample)
  if(windows.isEmpty()||!source.final||source.hidden)return "人物纠正已保存；建议需至少5秒可见终稿，不拼接或补长"
  if(person.consentAt==null||person.revokedAt!=null||person.deleted||person.mergedInto!=null)return "人物纠正已保存；请先在人物页记录当前声纹授权，再明确请求建议"
  val id=UUID.nameUUIDFromBytes("voice-suggestion:${generation(context)}:$utteranceId:${source.revision}:${assignment.revision}:${person.id}:${person.consentVersion}".toByteArray(Charsets.UTF_8)).toString()
  val row=VoiceSuggestion(id,source.id,source.revision,assignment.revision,person.id,person.consentVersion,person.consentAt,source.recordingId,source.startSample,source.endSample,windows.first().start,windows.first().end,generation(context),if(explicitHistory)"HISTORY_EXPLICIT"else "LIVE_CORRECTION","WAITING_SEAL")
  if(!sourceCurrent(context,row))return "人物或来源已变化，未生成建议"
  store.suggestions().add(row)
  evaluate(context,id)
  return when(store.suggestions().find(id)?.state){"READY"->"已生成本机取样建议，请到人物页试听审核；尚未上传";"WAITING_SEAL"->"人物纠正已保存，原音封口后检查取样建议；尚未上传";"ACCEPTED"->"此建议已转入样本审核，不重复创建";"DISMISSED"->"此建议已忽略，不自动重新提出";else->"人物纠正已保存；建议未通过检查，原因见人物页"}
 }
 private fun invalidate(context:Context,row:VoiceSuggestion,reason:String){LocalStore.get(context).suggestions().update(row.copy(state="STALE",reason=reason,updatedAt=System.currentTimeMillis()))}
 fun evaluate(context:Context,id:String){
  val store=LocalStore.get(context);val row=store.suggestions().find(id)?:return
  if(row.state !in VoiceSuggestionPolicy.activeStates)return
  if(!sourceCurrent(context,row)){invalidate(context,row,"SOURCE_OR_CONSENT_CHANGED");return}
  if(row.state!="WAITING_SEAL"){if(!safe(context,row,VoiceWindow(row.startSample,row.endSample),checkAcoustic=row.state!="ACCEPTED",checkPlayback=row.state!="ACCEPTED"))invalidate(context,row,"OVERLAP_OR_GAP_CHANGED");return}
  val recording=store.recordings().find(row.recordingId)?:return
  if(recording.endedAt==null)return
  if(row.sourceEnd>recording.samples){invalidate(context,row,"SOURCE_OUTSIDE_SAVED_AUDIO");return}
  data class Checked(val window:VoiceWindow,val quality:VoiceQuality)
  val checked=mutableListOf<Checked>();var unreadable=false
  for(window in VoiceSuggestionPolicy.windows(row.sourceStart,row.sourceEnd).filter{safe(context,row,it)}){
   runCatching{Checked(window,VoiceQualityPolicy.inspect(VoiceIdentity.readPcm(context,recording,window.start,window.end)))}.onSuccess{checked+=it}.onFailure{unreadable=true}
  }
  val ranked=checked.filter{it.quality.eligible}.sortedWith(compareByDescending<Checked>{it.quality.energyActiveMs.toDouble()/it.quality.durationMs}.thenBy{it.quality.clippedFraction}.thenBy{it.window.start})
  val best=ranked.firstOrNull{store.voices().duplicate(it.quality.pcmHash).isEmpty()}
  val fallback=ranked.firstOrNull()?:checked.firstOrNull()
  val now=System.currentTimeMillis()
  store.runInTransaction{
   val fresh=store.suggestions().find(id)?:return@runInTransaction
   if(fresh.state!="WAITING_SEAL")return@runInTransaction
   if(!sourceCurrent(context,fresh)){invalidate(context,fresh,"SOURCE_OR_CONSENT_CHANGED");return@runInTransaction}
   val chosen=best?:fallback
   if(chosen!=null&&!safe(context,fresh,chosen.window)){invalidate(context,fresh,"OVERLAP_OR_GAP_CHANGED");return@runInTransaction}
   val state=when{best!=null->"READY";ranked.isNotEmpty()->"DUPLICATE";checked.isNotEmpty()->"QUALITY_REJECTED";else->"UNAVAILABLE"}
   store.suggestions().update(fresh.copy(state=state,startSample=chosen?.window?.start?:fresh.startSample,endSample=chosen?.window?.end?:fresh.endSample,quality=chosen?.let{VoiceIdentity.qualityJson(it.quality).toString()}?:"{}",pcmHash=chosen?.quality?.pcmHash.orEmpty(),reason=when(state){"READY"->null;"DUPLICATE"->"EXACT_PCM_ALREADY_SAMPLED";"QUALITY_REJECTED"->"ENERGY_OR_CLIPPING_REJECTED";else->if(unreadable)"SOURCE_AUDIO_UNREADABLE"else "OVERLAP_OR_GAP_NO_SAFE_WINDOW"},updatedAt=now))
  }
 }
 fun sealed(context:Context,recording:String){
  val store=LocalStore.get(context);if(store.recordings().find(recording)?.endedAt==null)return
  do{val rows=store.suggestions().waiting(recording);rows.forEach{evaluate(context,it.id)}}while(rows.size==101)
 }
 fun reconcile(context:Context){LocalStore.get(context).suggestions().waitingRecordings().forEach{sealed(context,it)}}
 fun dismiss(context:Context,id:String){val dao=LocalStore.get(context).suggestions();val row=dao.find(id)?:return;require(row.state in setOf("WAITING_SEAL","READY","QUALITY_REJECTED","DUPLICATE","UNAVAILABLE","STALE"));dao.update(row.copy(state="DISMISSED",reason="USER_DISMISSED",updatedAt=System.currentTimeMillis()))}
 /** Explicit acceptance creates LOCAL_REVIEW only. Existing approval is a second action. */
 internal fun registerAudition(context:Context,reviewed:VoiceSuggestion) {
  val store=LocalStore.get(context)
  store.runInTransaction{
   check(reviewed.state=="READY"&&store.suggestions().find(reviewed.id)==reviewed)
   val sample=accept(context,reviewed.id)
   VoiceIdentity.approveInTransaction(context,store,sample.id)
  }
  VoiceJobs.schedule(context)
 }
 fun accept(context:Context,id:String):VoiceSample {
  val store=LocalStore.get(context);var result:VoiceSample?=null
  store.runInTransaction{
   val row=store.suggestions().find(id)?:error("建议不存在")
   if(row.state=="ACCEPTED"){require(sourceCurrent(context,row));result=row.sampleId?.let{store.voices().sample(it)}?:error("关联样本不存在");return@runInTransaction}
   val recording=store.recordings().find(row.recordingId)?:error("原音不存在")
   require(sourceCurrent(context,row)&&safe(context,row,VoiceWindow(row.startSample,row.endSample))){"来源、人物或授权已变化，请重新明确选择"}
   val q=VoiceQualityPolicy.inspect(VoiceIdentity.readPcm(context,recording,row.startSample,row.endSample))
   require(VoiceSuggestionPolicy.mayAccept(row.state,true,q.eligible,q.pcmHash==row.pcmHash,store.voices().duplicate(q.pcmHash).isNotEmpty())){"建议已失效、音质不合格或已有相同样本"}
   val sample=VoiceIdentity.addFromRecording(context,row.personId,row.recordingId,row.startSample,row.endSample,row.id)
   store.suggestions().update(row.copy(state="ACCEPTED",sampleId=sample.id,updatedAt=System.currentTimeMillis()));result=sample
  };return result!!
 }
 fun audition(context:Context,id:String):VoiceAudition {
  val revision=auditionRevision.get();val epoch=OperationGate.epoch.get()
  val store=LocalStore.get(context);val row=store.suggestions().find(id)?:error("建议不存在")
  require(row.state=="READY"&&sourceCurrent(context,row)&&safe(context,row,VoiceWindow(row.startSample,row.endSample)))
  val sample=VoiceSample(row.id,row.personId,row.recordingId,row.startSample,row.endSample,"",row.generation,row.consentVersion,row.consentAt,pcmHash=row.pcmHash)
  val file=VoiceIdentity.clip(context,sample,true)
  if(!sourceCurrent(context,row)||!safe(context,row,VoiceWindow(row.startSample,row.endSample))||revision!=auditionRevision.get()||epoch!=OperationGate.epoch.get()){file.delete();error("来源已变化")};return VoiceAudition(file,revision,epoch)
 }
 fun sampleAllowed(context:Context,sample:VoiceSample):Boolean =
  playbackApprovalAllowed(LocalStore.get(context),sample)&&sampleSourceCurrent(context,sample)

 internal fun sampleSourceCurrent(context:Context,sample:VoiceSample):Boolean {
  val store=LocalStore.get(context)
  val row=store.suggestions().forSample(sample.id)?:return true // Older, explicitly selected samples have no suggestion provenance.
  // Playback and local acoustic evidence can withhold use, but cannot revoke a registration.
  return VoiceSuggestionPolicy.sampleUsable(row.state,sourceCurrent(context,row)&&safe(context,row,VoiceWindow(row.startSample,row.endSample),checkAcoustic=false,checkPlayback=false),row.sampleId,sample.id)&&sample.personId==row.personId&&sample.recordingId==row.recordingId&&sample.startSample==row.startSample&&sample.endSample==row.endSample&&sample.pcmHash==row.pcmHash&&sample.generation==row.generation&&sample.consentVersion==row.consentVersion&&sample.consentAt==row.consentAt
 }
}
