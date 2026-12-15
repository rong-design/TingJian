package cn.anran.aiassistant.direct.strategy

import android.content.Context
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.ConversationActivity
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.RuleAlert
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate

/** Both local and model reminders use one atomic source/cooldown commit. Never plays audio. */
object ReminderLedger {
 fun insert(context:Context,alert:RuleAlert,cooldownMs:Long,recipe:List<List<String>>,semanticChange:Boolean?=null,additionalGuard:()->Boolean={true}):RuleAlert? {
  require(cooldownMs in 0..3600000)
  if(!OperationGate.enter())return null
  try{val store=LocalStore.get(context);var accepted:RuleAlert?=null
  store.runInTransaction{
   val now=System.currentTimeMillis();val settings=context.getSharedPreferences("settings",0)
   if(OperationGate.busy||MaintenanceLedger.pending(context)||settings.getLong("generation",0)!=alert.generation||StrategyRepository.get(context).revisions.value!=alert.configRevision||!additionalGuard())return@runInTransaction
   val row=store.speech().row(alert.sourceId)?:return@runInTransaction
   val recording=store.recordings().find(row.recordingId)?:return@runInTransaction
   if(row.hidden||row.recordingId!=alert.recordingId||row.revision!=alert.sourceRevision||alert.evidence.isBlank()||!row.displayText.contains(alert.evidence)||recording.logicalId.ifBlank{recording.id}!=alert.logicalId)return@runInTransaction
   var candidate=alert
   if(alert.state=="ACTIVE"){
    if(!row.final||now>=alert.expiresAt)return@runInTransaction
    val capture=CaptureStatus.state.value
    if(!ConversationActivity.acceptsReminder(capture,alert.recordingId,alert.logicalId))return@runInTransaction
    if(semanticChange!=null){
     val previous=store.reminders().latestSemantic(alert.logicalId,alert.topic,alert.generation,alert.configRevision)
     if(previous!=null){
      val previousRow=store.speech().row(previous.sourceId)?:return@runInTransaction
      val previousRecording=store.recordings().find(previous.recordingId)?:return@runInTransaction
      val previousOrder=LiveSourceOrder(previousRecording.startedAt,previous.recordingId,previousRow.startSample,previous.sourceRevision)
      val incomingOrder=LiveSourceOrder(recording.startedAt,row.recordingId,row.startSample,alert.sourceRevision)
      if(incomingOrder<=previousOrder||!LiveAnalysis.mayRepeatAlert(previous.text,previous.evidence,alert.text,alert.evidence,semanticChange))return@runInTransaction
     }
    }
    val history=if(cooldownMs>0)store.reminders().cooldownHistory(alert.logicalId,alert.topic,alert.level,alert.generation,now-cooldownMs)else emptyList()
    if(history.isNotEmpty()){
     val independent=UrgentEventPolicy.independent(alert.level,alert.evidence,history.map{CooldownEvidence(it.evidence,it.configRevision)},recipe,alert.configRevision)
     if(!independent)return@runInTransaction
     candidate=alert.copy(id=alert.id+":urgent-event:"+UrgentEventPolicy.key(alert.evidence,recipe))
    }
    if(semanticChange==null&&alert.channel=="PRIVATE_AUDIO"){
     val previous=store.reminders().latestRuleFact(alert.logicalId,alert.ruleId,alert.ruleVersion,alert.configRevision,alert.generation)
     if(previous!=null&&LiveAnalysis.sameRuleFact(previous.evidence,alert.evidence)){
      candidate=candidate.copy(deliveryStatus="TEXT_REPEATED_FACT")
     }
    }
    if(candidate.channel=="PRIVATE_AUDIO"&&candidate.deliveryStatus=="TEXT"){
     candidate=candidate.copy(deliveryStatus="PRIVATE_AUDIO_PENDING")
    }
   }
   if(store.reminders().insert(candidate)!=-1L){
    if(semanticChange!=null)store.reminders().replaceSemantic(alert.logicalId,alert.topic,alert.generation,alert.configRevision,candidate.id)
    accepted=candidate
   }
  };accepted?.let{cn.anran.aiassistant.direct.capture.ReminderHaptics.accepted(context,it)};return accepted}finally{OperationGate.leave()}
 }
}
