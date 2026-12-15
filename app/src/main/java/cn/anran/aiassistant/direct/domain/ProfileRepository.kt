package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.cloud.personVocabularyTransaction
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*
import java.util.UUID

/** Local ingestion/review only. No provider, microphone, permission or background-profile writes. */
object ProfileRepository {
 val status=MutableStateFlow("AI提议不会自动写入人物档案；请逐条核实")
 private fun generation(context:Context)=context.getSharedPreferences("settings",0).getLong("generation",0)
 private fun checkGeneration(context:Context,expected:Long){check(generation(context)==expected){"PROFILE_SPACE_CHANGED"}}
 private fun uid()=UUID.randomUUID().toString()
 private fun now(row:ProfileCandidateRecord?=null)=maxOf(System.currentTimeMillis(),row?.lastEvidenceAt?:0)
 private fun sources(context:Context,row:ProfileCandidateRecord,proposal:ProfileProposal=ProfileRecordPolicy.ticket(row).proposal):List<ProfileEvidenceSource>{
  val store=LocalStore.get(context)
  return proposal.evidence.mapNotNull{ref->val source=store.speech().row(ref.sourceId.substringBefore("#part:"))?:return@mapNotNull null
   val text=if(ref.sourceId.contains("#part:")){val index=ref.sourceId.substringAfter("#part:").toIntOrNull()?:return@mapNotNull null;if(row.originKind=="LOGICAL")SummaryPolicy.parts(source.displayText).getOrNull(index)else source.displayText.chunked(4000).getOrNull(index)}else source.displayText
   text?.let{ProfileEvidenceSource(ref.sourceId,source.recordingId,source.revision,it,generation(context),source.final,source.hidden)}
  }
 }
 private fun runCurrent(context:Context,row:ProfileCandidateRecord):Boolean=runCatching{
  val store=LocalStore.get(context)
  if(row.runId.startsWith("restored:")||row.runId.startsWith("reviewed:"))return@runCatching store.profiles().reopenReceipt(row.id,row.generation)!=null
  if(row.originKind=="LOGICAL"){val job=store.summaries().job(row.runId.removePrefix("logical:"))?:return false;job.generation==row.generation&&job.state=="COMPLETE"&&SummaryRepository.current(context,job)}
  else{val run=store.analysis().find(row.runId)?:return false;run.generation==row.generation&&run.state=="COMPLETE"&&PersonContextRepository.current(context,JSONObject(run.policy.ifBlank{"{}"}))}
 }.getOrDefault(false)
 fun evidenceCurrent(context:Context,row:ProfileCandidateRecord):Boolean=runCatching{row.generation==generation(context)&&runCurrent(context,row)&&ProfileCandidatePolicy.evidenceCurrent(ProfileRecordPolicy.ticket(row).proposal,sources(context,row),row.generation)}.getOrDefault(false)
 private fun factEvidenceCurrent(context:Context,row:ProfileCandidateRecord):Boolean=runCatching{row.generation==generation(context)&&ProfileCandidatePolicy.evidenceCurrent(ProfileRecordPolicy.ticket(row).proposal,sources(context,row),row.generation)}.getOrDefault(false)
 private fun adopt(store:LocalStore,change:ProfileAdoption){if(change.changed){store.voices().update(change.after);PersonContextRepository.invalidate(store,listOf(change.after.id))}}
 private fun meta(row:ProfileCandidateRecord)=JSONObject().put("run_id",row.runId).put("origin_kind",row.originKind).put("model_ref",row.modelRef?:JSONObject.NULL)
 private fun factJson(f:ProfileFactRecord)=JSONObject().put("id",f.id).put("personId",f.personId).put("fieldKey",f.fieldKey).put("value",f.value).put("candidateId",f.candidateId).put("generation",f.generation).put("revision",f.revision).put("evidenceState",f.evidenceState).put("deleted",if(f.deleted)1 else 0).put("createdAt",f.createdAt).put("updatedAt",f.updatedAt)
 private fun history(store:LocalStore,before:ProfileCandidateRecord?,after:ProfileCandidateRecord,actor:String,factBefore:ProfileFactRecord?=null,factAfter:ProfileFactRecord?=null,checks:JSONObject?=null,linked:String?=null,adoption:ProfileAdoption?=null){
  val proof=JSONObject().put("before",before?.let(::meta)?:JSONObject.NULL).put("after",meta(after)).put("fact_before",factBefore?.let(::factJson)?:JSONObject.NULL).put("fact_after",factAfter?.let(::factJson)?:JSONObject.NULL).put("checks",checks?:JSONObject.NULL)
  linked?.let{proof.put("linked_candidate_id",it)}
  adoption?.let{proof.put("profile_change",ProfileAdoptionPolicy.json(it))}
  val time=maxOf(now(after),factBefore?.updatedAt?:0,factAfter?.updatedAt?:0)
  val log=ProfileReviewRecord(uid(),after.id,factAfter?.personId?:after.subjectId,factAfter?.id?:after.acceptedFactId,after.generation,actor,before?.snapshot,after.snapshot,time,proof.toString());ProfileRecordPolicy.review(log);store.profiles().review(log)
 }
 private fun materialize(context:Context,runId:String,origin:String,model:String?,gen:Long,proposals:List<ProfileProposal>){
  val store=LocalStore.get(context);checkGeneration(context,gen)
  for(proposal in proposals){
   val draft=ProfileRecordPolicy.record(ProfileCandidateTicket(uid(),gen,1,proposal,ProfileCandidateState.PENDING,0,0),runId,origin,model)
   if(!evidenceCurrent(context,draft))continue
   check(context.filesDir.usableSpace>16L*1024*1024){"PROFILE_STORAGE_LOW"}
   val ticket=ProfileCandidatePolicy.create(draft.id,proposal,sources(context,draft),gen,now());val row=ProfileRecordPolicy.record(ticket,runId,origin,model)
   if(store.profiles().insert(row)!=-1L)history(store,null,row,"MODEL_PROPOSAL")
  }
  store.profiles().ingested(ProfileIngestion(runId,gen,now()))
 }
 fun sync(context:Context,reviewHistory:Boolean=true){
  val app=context.applicationContext;val store=LocalStore.get(app);val gen=generation(app)
  while(true){val batch=store.profiles().pendingRuns();if(batch.isEmpty())break
   for(run in batch)OperationGate.shared{store.runInTransaction{checkGeneration(app,gen)
    val actual=store.analysis().find(run.id)?:return@runInTransaction
    val proposals=if(actual.generation==gen&&actual.state=="COMPLETE"&&PersonContextRepository.current(app,JSONObject(actual.policy.ifBlank{"{}"})))ProfileProposals.realtime(JSONObject(actual.result),actual.recordingId,StrategyAnalysis.parseSources(actual.sources))else emptyList()
    materialize(app,actual.id,"REALTIME",AnalysisProvenance.read(actual.policy)?.requestedModel,gen,proposals)
   }}
  }
  while(true){val batch=store.profiles().pendingSummaries();if(batch.isEmpty())break
   for(job in batch)OperationGate.shared{store.runInTransaction{checkGeneration(app,gen);val actual=store.summaries().job(job.id)?:return@runInTransaction
    val request=actual.finalRequestId?.let{store.summaries().request(it)}
    val proposals=if(actual.generation==gen&&actual.state=="COMPLETE"&&request?.state=="COMPLETE"&&SummaryRepository.current(app,actual)&&SummaryPolicy.validate(JSONObject(request.output),JSONObject(request.input)))ProfileProposals.summary(JSONObject(request.output))else emptyList()
    materialize(app,"logical:"+actual.id,"LOGICAL",actual.model,gen,proposals)
   }}
  }
  if(reviewHistory)reconcile(app,gen)
 }
 /** Called by the existing invalidation transaction after the originating result was marked stale. */
 fun reconcileInvalidatedRun(context:Context,store:LocalStore,runId:String){
  val gen=generation(context)
  var after=""
  while(true){
   val batch=store.profiles().affectedRun(runId,gen,after)
   if(batch.isEmpty())return
   batch.forEach{reconcileRow(context,store,it,gen)}
   after=batch.last().id
  }
 }
 private fun reconcileRow(context:Context,store:LocalStore,actual:ProfileCandidateRecord,expected:Long){
  if(actual.generation!=expected||actual.state in setOf("REJECTED","SOURCE_DELETED"))return
  val ticket=ProfileRecordPolicy.ticket(actual)
  val person=actual.subjectId?.let{store.voices().person(it)}
  val subjectCurrent=actual.subjectId==null||(person!=null&&!person.deleted&&person.mergedInto==null)
  val relation=if(ticket.state==ProfileCandidateState.ACCEPTED)store.personRelationEvents().fromCandidate(actual.id)else null
  val otherCurrent=relation==null||listOf(relation.personA,relation.personB).filter{it!=actual.subjectId}.all{id->
   store.voices().person(id)?.let{!it.deleted&&it.mergedInto==null}==true
  }
  val factValid=subjectCurrent&&otherCurrent&&factEvidenceCurrent(context,actual)
  if(ticket.state in setOf(ProfileCandidateState.PENDING,ProfileCandidateState.ARCHIVED)){
   val valid=factValid&&runCurrent(context,actual)
   val next=if(!valid)ProfileCandidatePolicy.invalidate(ticket)
    else ProfileCandidatePolicy.archiveDue(ticket,now(actual),store.profiles().lastHumanReviewAt(actual.id,expected))
   if(next!=ticket){
    val changed=ProfileRecordPolicy.update(actual,next)
    store.profiles().update(changed)
    history(store,actual,changed,if(valid)"ARCHIVE_30_DAYS" else "SOURCE_CHANGED")
   }
  }
  if(factValid)return
  for(fact in store.profiles().candidateFacts(actual.id)){
   if(fact.evidenceState in setOf("NEEDS_REVIEW","RESTORED_REVIEW"))continue
   val changed=fact.copy(
    evidenceState="NEEDS_REVIEW",
    revision=Math.addExact(fact.revision,1),
    updatedAt=maxOf(now(actual),fact.updatedAt),
   )
   ProfileRecordPolicy.fact(changed)
   store.profiles().update(changed)
   history(store,actual,actual,"SOURCE_CHANGED",fact,changed)
  }
 }
 fun reconcile(context:Context,expected:Long=generation(context)){
  val store=LocalStore.get(context);var after=""
  while(true){val batch=store.profiles().page(after);if(batch.isEmpty())break
   OperationGate.shared{store.runInTransaction{checkGeneration(context,expected)
    for(row in batch){
     val actual=store.profiles().find(row.id)?:continue
     reconcileRow(context,store,actual,expected)
    }
   }};after=batch.last().id
  };status.value="候选来源已核对；未知归属须人工认领，未处理满30天归档"
 }
 fun reject(context:Context,id:String,revision:Int,gen:Long){OperationGate.shared{
  val store=LocalStore.get(context);store.runInTransaction{checkGeneration(context,gen);val old=store.profiles().find(id)?:error("PROFILE_MISSING");require(store.personRelationEvents().fromCandidate(id)==null){"PROFILE_RELATION_ALREADY_REVIEWED"};val next=ProfileRecordPolicy.update(old,ProfileCandidatePolicy.reject(ProfileRecordPolicy.ticket(old),revision,gen));store.profiles().update(next);history(store,old,next,"HUMAN_REJECT")}
 }}
 fun fieldFacts(context:Context,person:String,field:String)=LocalStore.get(context).profiles().fieldFacts(person,field)
 fun accept(context:Context,id:String,revision:Int,personId:String,personRevision:Int,field:String,value:String,attestation:ProfileReviewAttestation,ackConflicts:Boolean,choice:ProfileAdoptionChoice,gen:Long){OperationGate.shared{
  var profileChanged=false
  require(field in ProfileRecordPolicy.fields&&value.isNotBlank()&&value.length<=1200)
  val store=LocalStore.get(context);store.personVocabularyTransaction{checkGeneration(context,gen);val old=store.profiles().find(id)?:error("PROFILE_MISSING");require(evidenceCurrent(context,old)){"PROFILE_SOURCE_CHANGED"}
   require(store.profiles().candidateFacts(id).isEmpty()){ "PROFILE_EXISTING_FACT_REQUIRES_REVIEW" }
   val person=store.voices().person(personId)?:error("PROFILE_PERSON_MISSING");val adoption=ProfileAdoptionPolicy.apply(person,field,value,choice);val factId=uid()
   val accepted=ProfileCandidatePolicy.accept(ProfileRecordPolicy.ticket(old),ProfileReviewPerson(person.id,person.revision,person.deleted,person.mergedInto),personRevision,factId,attestation,sources(context,old),revision,gen)
   val previous=store.profiles().fieldFacts(personId,field).filter{it.generation==gen&&it.evidenceState in setOf("VALID","CONFLICT")}
   val conflicts=if(field=="other_fact")emptyList()else ProfileCandidatePolicy.conflicts(personId,field,value,gen,previous.map{ProfileConfirmedValue(it.id,it.personId,it.fieldKey,it.value,it.generation,it.revision)})
   require(conflicts.isEmpty()||ackConflicts){"PROFILE_CONFLICT_REQUIRES_CONFIRMATION"}
   for(ref in conflicts){val fact=previous.first{it.id==ref.id};val source=store.profiles().find(fact.candidateId)?:error("PROFILE_FACT_SOURCE_MISSING");val changed=fact.copy(evidenceState="CONFLICT",revision=Math.addExact(fact.revision,1),updatedAt=maxOf(now(old),fact.updatedAt));ProfileRecordPolicy.fact(changed);store.profiles().update(changed);history(store,source,source,"CONFLICT_DETECTED",fact,changed)}
   val time=now(old);val fact=ProfileFactRecord(factId,personId,field,value.trim(),id,gen,1,if(conflicts.isEmpty()&&!adoption.retainedConflict)"VALID"else "CONFLICT",false,time,time);ProfileRecordPolicy.fact(fact)
   adopt(store,adoption);profileChanged=adoption.changed
   val changed=ProfileRecordPolicy.update(old,accepted);store.profiles().fact(fact);store.profiles().update(changed)
   val checks=JSONObject().put("subject_verified",attestation.subjectVerified).put("fact_based",attestation.factBased).put("not_sensitive",attestation.notSensitive).put("not_stable_trait",attestation.notStableTrait).put("person_revision",personRevision)
   history(store,old,changed,"HUMAN_ACCEPT",factAfter=fact,checks=checks,adoption=adoption.takeIf{field!="other_fact"})
  };if(profileChanged)PersonContextRepository.changed(context)
 }}
 fun acceptRelation(
  context:Context,id:String,revision:Int,self:Person,other:Person,otherToSelf:String,selfToOther:String,
  attestation:ProfileReviewAttestation,decision:RelationReviewDecision,expected:PersonRelationOptions,gen:Long,
 ){OperationGate.shared{
  val store=LocalStore.get(context)
  store.runInTransaction{
   checkGeneration(context,gen)
   val old=store.profiles().find(id)?:error("PROFILE_MISSING")
   require(evidenceCurrent(context,old)){"PROFILE_SOURCE_CHANGED"}
   require(store.profiles().candidateFacts(id).isEmpty()&&store.personRelationEvents().fromCandidate(id)==null){"PROFILE_EXISTING_FACT_REQUIRES_REVIEW"}
   val options=PersonRelationRepository.reviewOptions(store,self,other)
   require(options==expected){"PROFILE_RELATION_CHANGED"}
   val time=now(old)
   val proposed=PersonRelationPolicy.create(uid(),self.id,other.id,otherToSelf,selfToOther,time)
   require(decision in options.decisions(proposed)){"PROFILE_RELATION_CHANGED"}
   val factId=uid()
   val accepted=ProfileCandidatePolicy.accept(
    ProfileRecordPolicy.ticket(old),ProfileReviewPerson(self.id,self.revision),self.revision,factId,
    attestation,sources(context,old),revision,gen,
   )
   val eventAction=when(decision){
    RelationReviewDecision.ADD->"ACCEPTED_CREATED"
    RelationReviewDecision.LINK->"ACCEPTED_LINKED"
    RelationReviewDecision.KEEP->"RETAINED_CONFLICT"
   }
   val observed=if(decision==RelationReviewDecision.LINK)requireNotNull(options.exact(proposed))else proposed
   val fact=ProfileFactRecord(
    factId,self.id,ProfileRecordPolicy.RELATION_FIELD,PersonRelationReviewPolicy.snapshot(observed),id,gen,1,
    if(decision==RelationReviewDecision.KEEP)"CONFLICT"else "VALID",false,time,time,
   )
   ProfileRecordPolicy.fact(fact)
   if(decision==RelationReviewDecision.ADD)store.personRelations().add(observed)
   store.profiles().fact(fact)
   PersonRelationRepository.record(store,eventAction,null,observed,id,fact.id,PersonRelationReviewPolicy.alternatives(proposed,self.id,options))
   val changed=ProfileRecordPolicy.update(old,accepted)
   store.profiles().update(changed)
   val checks=JSONObject().put("subject_verified",attestation.subjectVerified).put("fact_based",attestation.factBased)
    .put("not_sensitive",attestation.notSensitive).put("not_stable_trait",attestation.notStableTrait).put("person_revision",self.revision)
   history(store,old,changed,"HUMAN_ACCEPT",factAfter=fact,checks=checks)
  }
 }}
 fun reopenHistory(context:Context,id:String,revision:Int,subjectVerified:Boolean,gen:Long){OperationGate.shared{
  val store=LocalStore.get(context);store.runInTransaction{checkGeneration(context,gen);val old=store.profiles().find(id)?:error("PROFILE_MISSING");val ticket=ProfileRecordPolicy.ticket(old)
   require(store.personRelationEvents().fromCandidate(id)==null){"PROFILE_RELATION_ALREADY_REVIEWED"}
   val reopened=if(ticket.state==ProfileCandidateState.RESTORED_REVIEW)ProfileCandidatePolicy.reopenRestored(ticket,subjectVerified,sources(context,old),revision,gen)else ProfileCandidatePolicy.reopenStale(ticket,subjectVerified,sources(context,old),revision,gen)
   val changed=ProfileRecordPolicy.update(old,reopened).copy(runId="reviewed:"+old.runId.removePrefix("restored:").removePrefix("reviewed:"));ProfileRecordPolicy.ticket(changed);store.profiles().update(changed);history(store,old,changed,"HUMAN_REOPEN_HISTORY")
  }
 }}
 fun attachTargets(context:Context,proposal:ProfileProposal,exclude:String):List<ProfileCandidateRecord>{val store=LocalStore.get(context);val results=mutableListOf<ProfileCandidateRecord>();var after="";val gen=generation(context)
  while(true){val batch=store.profiles().page(after);if(batch.isEmpty())break
   results+=batch.filter{it.id!=exclude&&it.generation==gen&&it.state in setOf("PENDING","ARCHIVED","STALE")&&ProfileCandidatePolicy.normalized(ProfileRecordPolicy.ticket(it).proposal.text)==ProfileCandidatePolicy.normalized(proposal.text)}
   after=batch.last().id
  };return results
 }
 private fun seenProof(store:LocalStore,target:ProfileCandidateRecord,proposal:ProfileProposal):Set<ProfileEvidence>{
  val seen=ProfileRecordPolicy.ticket(target).proposal.evidence.toMutableSet();var after=""
  while(!seen.containsAll(proposal.evidence)){val page=store.profiles().historyPage(target.id,after);if(page.isEmpty())break
   for(log in page)for(raw in listOfNotNull(log.beforeSnapshot,log.afterSnapshot)){val old=ProfileCandidateCodec.decode(raw);seen+=old.proposal.evidence.filter{it in proposal.evidence}}
   after=page.last().id
  };return seen
 }
 fun attach(context:Context,freshId:String,freshRevision:Int,targetId:String,targetRevision:Int,personId:String,personRevision:Int,subjectVerified:Boolean,gen:Long){OperationGate.shared{
  val store=LocalStore.get(context);store.runInTransaction{checkGeneration(context,gen);require(freshId!=targetId)
   val fresh=store.profiles().find(freshId)?:error("PROFILE_MISSING");val target=store.profiles().find(targetId)?:error("PROFILE_MISSING");val incoming=ProfileRecordPolicy.ticket(fresh)
   require(incoming.state==ProfileCandidateState.PENDING&&incoming.revision==freshRevision&&incoming.generation==gen&&evidenceCurrent(context,fresh))
   val person=store.voices().person(personId)?:error("PROFILE_PERSON_MISSING");require(person.revision==personRevision&&!person.deleted&&person.mergedInto==null)
   val update=ProfileCandidatePolicy.attachEvidence(ProfileRecordPolicy.ticket(target),incoming.proposal,personId,subjectVerified,seenProof(store,target,incoming.proposal),sources(context,fresh),targetRevision,gen,now(target))
   require(update.priorProposal!=null){"PROFILE_EVIDENCE_ALREADY_SEEN"}
   val changed=ProfileRecordPolicy.update(target,update.ticket).copy(runId=fresh.runId,originKind=fresh.originKind,modelRef=fresh.modelRef);ProfileRecordPolicy.ticket(changed)
   val consumed=ProfileRecordPolicy.update(fresh,ProfileCandidatePolicy.reject(incoming,freshRevision,gen).copy(subjectId=personId))
   store.profiles().update(changed);store.profiles().update(consumed);history(store,target,changed,"HUMAN_ATTACH_EVIDENCE",linked=freshId);history(store,fresh,consumed,"HUMAN_ATTACH_EVIDENCE",linked=targetId)
  }
 }}
 fun removeFact(context:Context,id:String,revision:Int,gen:Long){OperationGate.shared{val store=LocalStore.get(context);store.runInTransaction{
  checkGeneration(context,gen);val old=store.profiles().fact(id)?:error("PROFILE_FACT_MISSING");require(old.revision==revision&&old.generation==gen&&!old.deleted&&old.fieldKey!=ProfileRecordPolicy.RELATION_FIELD);val candidate=store.profiles().find(old.candidateId)?:error("PROFILE_MISSING")
  val changed=old.copy(deleted=true,revision=Math.addExact(old.revision,1),updatedAt=maxOf(now(candidate),old.updatedAt));ProfileRecordPolicy.fact(changed);store.profiles().update(changed);history(store,candidate,candidate,"HUMAN_REMOVE_FACT",old,changed)
 }}}
 fun editFact(context:Context,id:String,revision:Int,personRevision:Int,value:String,checks:ProfileReviewAttestation,ackConflicts:Boolean,choice:ProfileAdoptionChoice,gen:Long){OperationGate.shared{val store=LocalStore.get(context);var profileChanged=false;store.personVocabularyTransaction{
  checkGeneration(context,gen);require(value.isNotBlank()&&value.length<=1200&&checks.subjectVerified&&checks.factBased&&checks.notSensitive&&checks.notStableTrait)
  val old=store.profiles().fact(id)?:error("PROFILE_FACT_MISSING");require(old.generation==gen&&old.revision==revision&&!old.deleted&&old.fieldKey!=ProfileRecordPolicy.RELATION_FIELD)
  val person=store.voices().person(old.personId)?:error("PROFILE_PERSON_MISSING");require(!person.deleted&&person.mergedInto==null&&person.revision==personRevision)
  val source=store.profiles().find(old.candidateId)?:error("PROFILE_MISSING");require(factEvidenceCurrent(context,source)){"PROFILE_SOURCE_CHANGED"};val adoption=ProfileAdoptionPolicy.apply(person,old.fieldKey,value,choice)
  val others=store.profiles().fieldFacts(old.personId,old.fieldKey).filter{it.id!=id&&it.generation==gen&&it.evidenceState in setOf("VALID","CONFLICT")}
  val conflicts=if(old.fieldKey=="other_fact")emptyList()else others.filter{ProfileCandidatePolicy.normalized(it.value)!=ProfileCandidatePolicy.normalized(value)}
  require(conflicts.isEmpty()||ackConflicts){"PROFILE_CONFLICT_REQUIRES_CONFIRMATION"}
  for(fact in conflicts)if(fact.evidenceState!="CONFLICT"){val candidate=store.profiles().find(fact.candidateId)?:error("PROFILE_MISSING");val changed=fact.copy(evidenceState="CONFLICT",revision=Math.addExact(fact.revision,1),updatedAt=maxOf(now(candidate),fact.updatedAt));ProfileRecordPolicy.fact(changed);store.profiles().update(changed);history(store,candidate,candidate,"CONFLICT_DETECTED",fact,changed)}
  val changed=old.copy(value=value.trim(),evidenceState=if(conflicts.isEmpty()&&!adoption.retainedConflict)"VALID"else "CONFLICT",revision=Math.addExact(old.revision,1),updatedAt=maxOf(now(source),old.updatedAt));ProfileRecordPolicy.fact(changed);store.profiles().update(changed);adopt(store,adoption);profileChanged=adoption.changed
  val audit=JSONObject().put("subject_verified",true).put("fact_based",true).put("not_sensitive",true).put("not_stable_trait",true).put("person_revision",personRevision)
  history(store,source,source,"HUMAN_EDIT_FACT",old,changed,checks=audit,adoption=adoption.takeIf{old.fieldKey!="other_fact"})
 };if(profileChanged)PersonContextRepository.changed(context)}}
 fun resolve(context:Context,id:String,selectedRevision:Int,personRevision:Int,expected:Map<String,Int>,choice:ProfileAdoptionChoice,gen:Long){OperationGate.shared{val store=LocalStore.get(context);var profileChanged=false;store.personVocabularyTransaction{
  checkGeneration(context,gen);val selected=store.profiles().fact(id)?:error("PROFILE_FACT_MISSING");require(selected.generation==gen&&!selected.deleted&&selected.fieldKey!=ProfileRecordPolicy.RELATION_FIELD)
  val all=store.profiles().fieldFacts(selected.personId,selected.fieldKey)
  val person=store.voices().person(selected.personId)?:error("PROFILE_PERSON_MISSING");require(!person.deleted&&person.mergedInto==null)
  val source=store.profiles().find(selected.candidateId)?:error("PROFILE_MISSING")
  val adoption=ProfileAdoptionPolicy.apply(person,selected.fieldKey,selected.value,choice)
  val changes=ProfileFactReviewPolicy.resolve(id,selectedRevision,ProfileReviewPerson(person.id,person.revision,person.deleted,person.mergedInto),personRevision,expected,all,gen,factEvidenceCurrent(context,source),now(source),adoption.retainedConflict)
  adopt(store,adoption);profileChanged=adoption.changed
  for(changed in changes){val fact=all.first{it.id==changed.id};val candidate=store.profiles().find(fact.candidateId)?:error("PROFILE_MISSING")
   store.profiles().update(changed);history(store,candidate,candidate,"HUMAN_RESOLVE_CONFLICT",fact,changed,adoption=adoption.takeIf{changed.id==id&&selected.fieldKey!="other_fact"})
  }
  if(changes.none{it.id==id})history(store,source,source,"HUMAN_RESOLVE_CONFLICT",selected,selected,adoption=adoption.takeIf{selected.fieldKey!="other_fact"})
 };if(profileChanged)PersonContextRepository.changed(context)}}
}
