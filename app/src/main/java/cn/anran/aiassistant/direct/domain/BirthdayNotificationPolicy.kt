package cn.anran.aiassistant.direct.domain

import java.time.Duration
import java.time.ZonedDateTime

object BirthdayNotificationPolicy {
 val alertHours=setOf(-1,9,12,18)
 val advanceDays=setOf(0,1,3,7)
 fun nextDelay(now:ZonedDateTime,hour:Int):Long?{
  if(hour<0||hour !in alertHours)return null
  val slot=now.toLocalDate().atTime(hour,0).atZone(now.zone)
  return Duration.between(now,if(slot>now)slot else slot.plusDays(1)).toMillis().coerceAtLeast(1)
 }
 fun reached(hour:Int,now:ZonedDateTime)=hour !in alertHours||hour<0||now.hour>=hour

 enum class Decision { IGNORE, DISMISS, KEEP, POST }
 private const val HISTORY_DAYS=8

 fun decision(currentGeneration:Boolean,enabled:Boolean,systemAllows:Boolean,due:Boolean,day:Long,history:List<Long>):Decision=when{
  !currentGeneration->Decision.IGNORE
  !enabled||!systemAllows||!due->Decision.DISMISS
  day in history->Decision.KEEP
  else->Decision.POST
 }

 fun decode(raw:String?)=raw.orEmpty().split(',').mapNotNull(String::toLongOrNull).distinct().takeLast(HISTORY_DAYS)
 fun record(history:List<Long>,day:Long)=(history.filterNot{it==day}+day).takeLast(HISTORY_DAYS).joinToString(",")
}
