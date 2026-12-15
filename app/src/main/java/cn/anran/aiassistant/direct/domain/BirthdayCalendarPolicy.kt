package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.PersonBirthday
import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID

data class BirthdayCalendarLink(val calendarId:Long,val accountTag:String,val ownerToken:String,val generation:Long,val enabled:Boolean,val scope:String="birthday"){
 val prefix:String get()="aiassistant-direct://$scope/$ownerToken/"
 fun marker(personId:String)=prefix+BirthdayCalendarPolicy.digest(personId)
}

data class BirthdayCalendarEntry(val marker:String,val title:String,val day:LocalDate,val reminders:Set<Int>)

object BirthdayCalendarPolicy {
 fun digest(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}

 fun validate(link:BirthdayCalendarLink){
  require(link.calendarId>=0&&link.generation>=0&&link.accountTag.matches(Regex("[a-f0-9]{64}")))
  require(UUID.fromString(link.ownerToken).toString()==link.ownerToken)
  require(link.scope in setOf("birthday","task"))
 }

 fun owns(link:BirthdayCalendarLink,calendarId:Long,pkg:String?,expectedPackage:String,marker:String?):Boolean =
  pkg==expectedPackage&&calendarId==link.calendarId&&marker!=null&&marker.startsWith(link.prefix)&&
   marker.removePrefix(link.prefix).matches(Regex("[a-f0-9]{64}"))

 fun entry(link:BirthdayCalendarLink,row:PersonBirthday,name:String,today:LocalDate,lunar:LunarDateResolver):BirthdayCalendarEntry?{
  val reminders=listOfNotNull(row.remindBeforeDays?.times(1440),0.takeIf{row.remindOnDay}).toSet()
  if(reminders.isEmpty())return null
  val date=BirthdayPolicy.upcoming(row,today,lunar)?:return null
  return BirthdayCalendarEntry(link.marker(row.personId),"生日 · $name",date,reminders)
 }
}
