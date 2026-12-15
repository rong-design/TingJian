package cn.anran.aiassistant.direct.capture

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import cn.anran.aiassistant.direct.data.RuleAlert
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.ReminderChannel

/** Best-effort phone vibration respecting silence/DND; never a sound or cloud call. */
object ReminderHaptics {
 private fun pulse(context:Context,generation:Long){
  if(OperationGate.busy||context.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return
  val audio=context.getSystemService(AudioManager::class.java);val notifications=context.getSystemService(NotificationManager::class.java)
  if(notifications.currentInterruptionFilter!=NotificationManager.INTERRUPTION_FILTER_ALL||audio.ringerMode==AudioManager.RINGER_MODE_SILENT)return
  runCatching{context.getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(80,VibrationEffect.DEFAULT_AMPLITUDE))}
 }
 fun deviceChanged(context:Context,generation:Long)=pulse(context,generation)
 fun accepted(context:Context,alert:RuleAlert){
  if(alert.state!="ACTIVE"||alert.channel!=ReminderChannel.PRIVATE_AUDIO.name||
   System.currentTimeMillis()>=alert.expiresAt||AudioDeviceState.get(context).state.value.reminderOutput!=null)return
  val capture=CaptureStatus.state.value
  if(ConversationActivity.matches(capture.mode,capture.sessionId,capture.logicalId,alert.recordingId,alert.logicalId,includeIsolation=true))pulse(context,alert.generation)
 }
}
