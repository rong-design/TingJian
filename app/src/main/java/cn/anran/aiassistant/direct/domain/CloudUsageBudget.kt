package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.DailyCloudUsage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class UsageDay(val date:LocalDate,val start:Long,val end:Long){
 companion object {
  fun at(now:Long,zone:ZoneId=ZoneId.systemDefault()):UsageDay {
   val date=Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
   return UsageDay(date,date.atStartOfDay(zone).toInstant().toEpochMilli(),
    date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
  }
 }
}

internal data class CloudUsageBudget(val audioMinutes:Int=0,val textRequests:Int=0){
 val enabled:Boolean get()=audioMinutes>0||textRequests>0

 fun reached(usage:DailyCloudUsage):UsageThresholds=UsageThresholds(
  audioMinutes>0&&usage.audioSeconds>=audioMinutes*60.0,
  textRequests>0&&usage.textRequests>=textRequests
 )

 companion object {
  const val AUDIO_LIMIT="usage_budget_audio_minutes"
  const val TEXT_LIMIT="usage_budget_text_requests"
  const val AUDIO_NOTICED_DAY="usage_budget_audio_noticed_day"
  const val TEXT_NOTICED_DAY="usage_budget_text_noticed_day"

  fun parseThreshold(input:String):Int? {
   val value=input.trim()
   return if(value.isEmpty())0 else value.toIntOrNull()?.takeIf{it in 0..99999&&value.all(Char::isDigit)}
  }
 }
}

internal data class UsageThresholds(val audio:Boolean,val text:Boolean)
