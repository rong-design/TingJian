package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.UserTask
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class TaskCalendarValue(val title:String,val due:LocalDate)

object TaskCalendarPolicy {
 val reminderChoices=setOf(-1,0,15,60,1440)

 // Leave the user's own reminder edits on existing events alone.
 fun insertionReminder(minutes:Int,existing:Boolean):Int?=minutes.takeIf{!existing&&it>=0&&it in reminderChoices}

 enum class Decision { AGREED, PUSH, PULL, CONFLICT }
 enum class Resolution { USE_APP, USE_CALENDAR, KEEP_TASK_ONLY }

 fun fromTask(task:UserTask):TaskCalendarValue?=task.dueDate?.takeUnless{task.deleted}?.let{
  TaskCalendarValue(task.title,LocalDate.parse(it))
 }

 fun fromEvent(title:String?,start:Long,end:Long,allDay:Boolean,zone:String?,recurring:Boolean):TaskCalendarValue?{
  if(title.isNullOrBlank()||title.length>300||!allDay||zone!="UTC"||recurring)return null
  val moment=Instant.ofEpochMilli(start).atOffset(ZoneOffset.UTC)
  val date=moment.toLocalDate()
  if(date.year !in 1..9999||moment.toLocalTime()!=java.time.LocalTime.MIDNIGHT||date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()!=end)return null
  return TaskCalendarValue(title,date)
 }

 fun decide(base:TaskCalendarValue?,local:TaskCalendarValue?,remote:TaskCalendarValue?,unsupported:Boolean):Decision=when{
  unsupported->Decision.CONFLICT
  local==remote->Decision.AGREED
  remote==base->Decision.PUSH
  remote==null||base==null->Decision.CONFLICT
  local==base->Decision.PULL
  else->Decision.CONFLICT
 }
}
