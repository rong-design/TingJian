package cn.anran.aiassistant.direct.strategy

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.*

data class ReminderFeedbackIntent(val alertId:String,val sourceRevision:Int,val configRevision:Long,val generation:Long,val epoch:Long,val origin:String){init{require(alertId.isNotBlank()&&alertId.length<=512&&sourceRevision>=1&&configRevision>=1&&generation>=0&&epoch>=0&&origin in setOf("SCREEN","MEDIA_CONTROL"))}}
object ReminderFeedback {
 fun intent(alert:RuleAlert,origin:String)=ReminderFeedbackIntent(alert.id,alert.sourceRevision,alert.configRevision,alert.generation,OperationGate.epoch.get(),origin)
 fun screen(context:Context,alert:RuleAlert){submit(context,intent(alert,"SCREEN"))}
 /** A captured accepted press may commit after its own cancellation stopped playback; source authority is rechecked. */
 fun submit(context:Context,intent:ReminderFeedbackIntent,result:(Boolean)->Unit={}){
  require(intent.origin in setOf("SCREEN","MEDIA_CONTROL"));val app=context.applicationContext
  LocalStore.writes.execute{var changed=false
   runCatching{OperationGate.queued(intent.epoch){
    if(!OperationGate.busy&&app.getSharedPreferences("settings",0).getLong("generation",0)==intent.generation&&StrategyRepository.get(app).revisions.value==intent.configRevision){
     changed=LocalStore.get(app).reminders().dismissCurrent(intent.alertId,intent.sourceRevision,intent.configRevision,intent.generation,System.currentTimeMillis(),if(intent.origin=="MEDIA_CONTROL")"USELESS_MEDIA_CONTROL"else "USELESS",intent.origin=="MEDIA_CONTROL")>0
    }
   }}
   result(changed)
  }
 }
}
