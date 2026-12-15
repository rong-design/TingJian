package cn.anran.aiassistant.direct.strategy

import android.content.Context
import android.app.NotificationManager
import android.media.AudioManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import cn.anran.aiassistant.direct.capture.AudioDeviceState
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.ConversationActivity
import cn.anran.aiassistant.direct.data.*

/** Explicit local rules only; zero model calls. Source revisions are checked again. */
object LocalReminders {
 fun process(context:Context,rows:List<Utterance>,generation:Long,historical:Boolean=false){
  val app=context.applicationContext
  LocalStore.writes.execute{
   val repository=runCatching{StrategyRepository.get(app)}.getOrNull()?:return@execute
   processRows(app,repository,rows,generation,historical)
  }
 }
 internal fun processFileHistory(context:Context,rows:List<Utterance>,generation:Long){
  if(rows.isEmpty())return
  val app=context.applicationContext
  val repository=StrategyRepository.get(app)
  val revision=repository.revisions.value
  processRows(app,repository,rows,generation,historical=true)
  check(repository.revisions.value==revision){"FILE_HISTORY_RULES_CHANGED"}
 }
 private fun processRows(app:Context,repository:StrategyRepository,rows:List<Utterance>,generation:Long,historical:Boolean){
   val settings=app.getSharedPreferences("settings",Context.MODE_PRIVATE)
   if(settings.getLong("generation",0)!=generation)return
   val store=LocalStore.get(app)
   val snapshot=repository.ruleSnapshot()
   for(row in rows){
    val current=store.speech().row(row.id)?:continue
    store.reminders().invalidate(row.id,current.revision)
    if(current.hidden){store.reminders().invalidateHidden(row.id);continue}
    if(current.revision!=row.revision)continue
    if(!TranscriptReducer.hasAudioAnchor(current)){store.reminders().invalidateHidden(row.id);continue}
    val logical=store.recordings().find(row.recordingId)?.logicalId?.ifBlank{row.recordingId}?:row.recordingId
    val capture=CaptureStatus.state.value
    val live=!historical&&ConversationActivity.acceptsReminder(capture,row.recordingId,logical)
    val source=SourceText(row.id,row.displayText,row.revision,row.final,!live)
    val evaluation=LocalRuleEngine.evaluate(snapshot.rules,snapshot.context,source)
    for(match in evaluation.reminders){
     val now=System.currentTimeMillis();val elapsed=SystemClock.elapsedRealtime()
     val topic=RuleInheritance.topic(match.rule.topic)
     val sourceTime=store.recordings().find(row.recordingId)?.startedAt?.plus(row.endSample/16)?:now
     val age=(now-sourceTime).coerceAtLeast(0)
     // Source/TTL first; the shared ledger atomically checks cooldown and explicit events.
     val decision=ReminderDelivery.decide(match,DeliveryConditions(elapsed,elapsed-age))
     if(decision==DeliveryDecision.DROP)continue
     val state=when(decision){DeliveryDecision.HISTORY_ONLY->"HISTORY";DeliveryDecision.PREVIEW_ONLY->"PREVIEW";else->"ACTIVE"}
     if(repository.revisions.value!=snapshot.revision)break
     val id="${row.id}:${row.revision}:${match.rule.id}:${snapshot.revision}:$generation"
     val recipe=UrgentEventPolicy.recipe(snapshot.rules,snapshot.context,topic)
     val wantsSpeech=state=="ACTIVE"&&match.rule.channel==ReminderChannel.PRIVATE_AUDIO
     val route=if(wantsSpeech)runCatching{AudioDeviceState.get(app).targetReminder(generation)}.getOrNull()else null
     val inserted=ReminderLedger.insert(app,RuleAlert(id,row.recordingId,logical,row.id,row.revision,topic,match.rule.message,match.evidence,match.rule.level.name,match.rule.channel.name,now,sourceTime+match.rule.ttlMs,state,match.rule.id,match.rule.version,snapshot.revision,generation),match.rule.cooldownMs,recipe)
     if(inserted!=null&&wantsSpeech&&inserted.deliveryStatus!="TEXT_REPEATED_FACT")PrivateReminderAudio.offer(app,inserted,route,
      urgentRule=match.rule.layer==RuleLayer.USER&&match.rule.approval==Approval.APPROVED&&match.rule.level!=ReminderLevel.NORMAL)
     if(inserted!=null&&decision==DeliveryDecision.HAPTIC&&settings.getBoolean("rules_haptic",false)){
      val notifications=app.getSystemService(NotificationManager::class.java);val audio=app.getSystemService(AudioManager::class.java)
      if(notifications.currentInterruptionFilter==NotificationManager.INTERRUPTION_FILTER_ALL&&audio.ringerMode!=AudioManager.RINGER_MODE_SILENT)runCatching{app.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(80,VibrationEffect.DEFAULT_AMPLITUDE))}
     }
    }
   }
 }
}
