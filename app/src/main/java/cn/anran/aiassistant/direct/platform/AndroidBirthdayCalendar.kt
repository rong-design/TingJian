package cn.anran.aiassistant.direct.platform

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.OperationApplicationException
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.core.content.ContextCompat
import cn.anran.aiassistant.direct.domain.BirthdayCalendarEntry
import cn.anran.aiassistant.direct.domain.BirthdayCalendarLink
import cn.anran.aiassistant.direct.domain.BirthdayCalendarPolicy
import cn.anran.aiassistant.direct.domain.TaskCalendarValue
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy
import java.time.ZoneOffset

data class BirthdayCalendarChoice(val id:Long,val label:String,val accountTag:String)

internal class BirthdayCalendarEventLedger(private val prefs:SharedPreferences){
 fun id(marker:String)=prefs.getLong("event:$marker",-1).takeIf{it>=0}
 fun pending(marker:String)=prefs.getBoolean("insert:$marker",false)
 fun reserve(marker:String){check(prefs.edit().remove("event:$marker").putBoolean("insert:$marker",true).commit())}
 fun record(marker:String,id:Long){check(id>=0&&prefs.edit().putLong("event:$marker",id).remove("insert:$marker").commit())}
 fun remove(marker:String){prefs.edit().remove("event:$marker").remove("insert:$marker").apply()}
}

/** All writes are scoped to the user-selected calendar and the current link's opaque marker. */
internal class AndroidBirthdayCalendar(context:Context){
 private val resolver=context.contentResolver
 private val packageName=context.packageName

 private data class Destination(val choice:BirthdayCalendarChoice,val account:String,val type:String,val max:Int,val methods:Set<Int>){
  val alertMethod:Int? get()=when{
   Reminders.METHOD_ALERT in methods->Reminders.METHOD_ALERT
   Reminders.METHOD_DEFAULT in methods->Reminders.METHOD_DEFAULT
   else->null
  }
 }

 internal data class Owned(val id:Long,val marker:String,val title:String?,val start:Long,val end:Long,val allDay:Boolean,val zone:String?,val rule:String?,val dates:String?){
  val recurrence:Boolean get()=!rule.isNullOrBlank()||!dates.isNullOrBlank()
 }

 private fun destinations():List<Destination> = requireNotNull(resolver.query(Calendars.CONTENT_URI,
  arrayOf(Calendars._ID,Calendars.CALENDAR_DISPLAY_NAME,Calendars.ACCOUNT_NAME,Calendars.ACCOUNT_TYPE,Calendars.MAX_REMINDERS,Calendars.ALLOWED_REMINDERS),
  "${Calendars.CALENDAR_ACCESS_LEVEL}>=?",arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),null)).use{cursor->
  buildList{while(cursor.moveToNext()){
   val account=cursor.getString(2).orEmpty()
   val type=cursor.getString(3).orEmpty()
   if(account.isBlank()||type.isBlank())continue
   val name=cursor.getString(1).orEmpty().ifBlank{"日历 ${cursor.getLong(0)}"}
   val local=type==CalendarContract.ACCOUNT_TYPE_LOCAL
   val label=if(local)"$name · 本机"else "$name · $account"
   val methods=cursor.getString(5)?.split(',')?.mapNotNull{it.trim().toIntOrNull()}?.toSet()?:setOf(Reminders.METHOD_ALERT)
   add(Destination(BirthdayCalendarChoice(cursor.getLong(0),label,BirthdayCalendarPolicy.digest("$type\u0000$account")),account,type,
    if(cursor.isNull(4))5 else cursor.getInt(4),methods))
  }}
 }

 fun choices()=destinations().map{it.choice}
 private fun target(link:BirthdayCalendarLink)=destinations().firstOrNull{it.choice.id==link.calendarId&&it.choice.accountTag==link.accountTag}
 fun ensureTarget(link:BirthdayCalendarLink){check(target(link)!=null){"CALENDAR_TARGET_UNAVAILABLE"}}

 private fun owned(link:BirthdayCalendarLink):List<Owned> = requireNotNull(resolver.query(Events.CONTENT_URI,
  arrayOf(Events._ID,Events.CALENDAR_ID,Events.CUSTOM_APP_PACKAGE,Events.CUSTOM_APP_URI,Events.TITLE,Events.DTSTART,Events.DTEND,Events.ALL_DAY,Events.EVENT_TIMEZONE,Events.RRULE,Events.RDATE),
  "${Events.CALENDAR_ID}=? AND ${Events.CUSTOM_APP_PACKAGE}=? AND ${Events.CUSTOM_APP_URI} LIKE ? AND ${Events.DELETED}=0",
  arrayOf(link.calendarId.toString(),packageName,link.prefix+"%"),Events._ID)).use{cursor->
  buildList{while(cursor.moveToNext()){
   val marker=cursor.getString(3)
   if(!BirthdayCalendarPolicy.owns(link,cursor.getLong(1),cursor.getString(2),packageName,marker))continue
   add(Owned(cursor.getLong(0),marker,cursor.getString(4),cursor.getLong(5),cursor.getLong(6),cursor.getInt(7)==1,
    cursor.getString(8),cursor.getString(9),cursor.getString(10)))
  }}
 }

 fun verifiedRows(link:BirthdayCalendarLink,ledger:BirthdayCalendarEventLedger):Map<String,Owned>{
  return owned(link).groupBy{it.marker}.mapValues{(marker,rows)->
   check(rows.size==1){"CALENDAR_MARKER_CONFLICT"}
   val event=rows.single()
   if(ledger.id(marker)==null&&ledger.pending(marker))ledger.record(marker,event.id)
   check(ledger.id(marker)==event.id){"CALENDAR_MARKER_CONFLICT"}
   event
  }
 }

 fun publish(link:BirthdayCalendarLink,ledger:BirthdayCalendarEventLedger,desired:List<BirthdayCalendarEntry>,continueWork:()->Boolean):Int{
  val calendar=target(link)?:error("CALENDAR_TARGET_UNAVAILABLE")
  val method=calendar.alertMethod
  require(desired.all{it.reminders.size<=calendar.max&&method!=null}){"CALENDAR_REMINDERS_UNSUPPORTED"}
  val existing=verifiedRows(link,ledger)
  for(entry in desired){
   check(continueWork()){"CALENDAR_CANCELLED"}
   require(BirthdayCalendarPolicy.owns(link,link.calendarId,packageName,packageName,entry.marker))
   val old=existing[entry.marker]
   val start=entry.day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
   val end=entry.day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
   val reminders=entry.reminders.map{it to requireNotNull(method)}.toSet()
   if(old==null||old.title!=entry.title||old.start!=start||old.end!=end||!old.allDay||old.zone!="UTC"||old.recurrence||readReminders(old.id)!=reminders){
    write(calendar,link,ledger,entry,start,end,old,reminders)
   }
  }
  val keep=desired.mapTo(mutableSetOf()){it.marker}
  for((marker,obsolete) in existing){
   if(marker !in keep){
    check(continueWork()){"CALENDAR_CANCELLED"}
    remove(calendar,link,obsolete)
    ledger.remove(marker)
   }
  }
  return desired.size
 }

 fun clearOwned(link:BirthdayCalendarLink,ledger:BirthdayCalendarEventLedger){
  val rows=verifiedRows(link,ledger).values
  if(rows.isEmpty())return
  val calendar=target(link)?:error("CALENDAR_TARGET_UNAVAILABLE")
  rows.forEach{remove(calendar,link,it)}
  check(owned(link).isEmpty()){"CALENDAR_CLEANUP_PENDING"}
 }

 fun changeTask(link:BirthdayCalendarLink,ledger:BirthdayCalendarEventLedger,marker:String,old:Owned?,newValue:TaskCalendarValue?,minutes:Int=-1){
  require(link.scope=="task"&&BirthdayCalendarPolicy.owns(link,link.calendarId,packageName,packageName,marker))
  require(old==null||(old.marker==marker&&ledger.id(marker)==old.id))
  val calendar=target(link)?:error("CALENDAR_TARGET_UNAVAILABLE")
  if(newValue==null){
   if(old!=null){remove(calendar,link,old,true);ledger.remove(marker)}
   return
  }
  val day=newValue.due
  val alerts=TaskCalendarPolicy.insertionReminder(minutes,old!=null)?.let{
   val method=calendar.alertMethod
   check(calendar.max>=1&&method!=null){"CALENDAR_REMINDERS_UNSUPPORTED"}
   setOf(it to method)
  }
  val entry=BirthdayCalendarEntry(marker,newValue.title,day,emptySet())
  write(calendar,link,ledger,entry,day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
   day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),old,alerts,true)
 }

 private val eventScope="${Events._ID}=? AND ${Events.CALENDAR_ID}=? AND ${Events.CUSTOM_APP_PACKAGE}=? AND ${Events.CUSTOM_APP_URI}=? AND ${Events.DELETED}=0"
 private fun eventArgs(link:BirthdayCalendarLink,event:Owned)=arrayOf(event.id.toString(),link.calendarId.toString(),packageName,event.marker)
 private fun assertCalendar(calendar:Destination)=ContentProviderOperation.newAssertQuery(Calendars.CONTENT_URI)
  .withSelection("${Calendars._ID}=? AND ${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CALENDAR_ACCESS_LEVEL}>=?",
   arrayOf(calendar.choice.id.toString(),calendar.account,calendar.type,Calendars.CAL_ACCESS_CONTRIBUTOR.toString())).withExpectedCount(1).build()

 private fun assertUnchanged(link:BirthdayCalendarLink,event:Owned)=ContentProviderOperation.newAssertQuery(Events.CONTENT_URI)
  .withSelection(eventScope,eventArgs(link,event)).withExpectedCount(1).withValues(ContentValues().apply{
   put(Events.TITLE,event.title);put(Events.DTSTART,event.start);put(Events.DTEND,event.end)
   put(Events.ALL_DAY,if(event.allDay)1 else 0);put(Events.EVENT_TIMEZONE,event.zone);put(Events.RRULE,event.rule);put(Events.RDATE,event.dates)
  }).build()

 private fun remove(calendar:Destination,link:BirthdayCalendarLink,event:Owned,compare:Boolean=false){
  require(BirthdayCalendarPolicy.owns(link,calendar.choice.id,packageName,packageName,event.marker))
  val operations=arrayListOf(assertCalendar(calendar))
  if(compare)operations+=assertUnchanged(link,event)
  operations+=ContentProviderOperation.newDelete(Events.CONTENT_URI).withSelection(eventScope,eventArgs(link,event)).withExpectedCount(1).build()
  resolver.applyBatch(CalendarContract.AUTHORITY,operations)
 }

 private fun readReminders(id:Long):Set<Pair<Int,Int>> = requireNotNull(resolver.query(Reminders.CONTENT_URI,arrayOf(Reminders.MINUTES,Reminders.METHOD),
  "${Reminders.EVENT_ID}=?",arrayOf(id.toString()),null)).use{cursor->buildSet{while(cursor.moveToNext()) add(cursor.getInt(0) to cursor.getInt(1))}}

 private fun write(calendar:Destination,link:BirthdayCalendarLink,ledger:BirthdayCalendarEventLedger,entry:BirthdayCalendarEntry,start:Long,end:Long,old:Owned?,reminders:Set<Pair<Int,Int>>?,compare:Boolean=false){
  val values=ContentValues().apply{
   put(Events.TITLE,entry.title);put(Events.DTSTART,start);put(Events.DTEND,end);put(Events.ALL_DAY,1)
   put(Events.EVENT_TIMEZONE,"UTC");put(Events.EVENT_END_TIMEZONE,"UTC");put(Events.ACCESS_LEVEL,Events.ACCESS_PRIVATE)
   put(Events.AVAILABILITY,Events.AVAILABILITY_FREE)
   putNull(Events.RRULE);putNull(Events.RDATE);putNull(Events.DURATION)
  }
  val operations=arrayListOf(assertCalendar(calendar))
  if(old==null){
   ledger.reserve(entry.marker)
   operations+=ContentProviderOperation.newAssertQuery(Events.CONTENT_URI).withSelection(
    "${Events.CALENDAR_ID}=? AND ${Events.CUSTOM_APP_PACKAGE}=? AND ${Events.CUSTOM_APP_URI}=? AND ${Events.DELETED}=0",
    arrayOf(link.calendarId.toString(),packageName,entry.marker)).withExpectedCount(0).build()
   values.put(Events.CALENDAR_ID,link.calendarId);values.put(Events.CUSTOM_APP_PACKAGE,packageName);values.put(Events.CUSTOM_APP_URI,entry.marker)
   operations+=ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(values).build()
   operations+=ContentProviderOperation.newAssertQuery(Events.CONTENT_URI).withSelection(eventScope,arrayOf("",link.calendarId.toString(),packageName,entry.marker))
    .withSelectionBackReference(0,2).withExpectedCount(1).build()
  }else{
   if(compare)operations+=assertUnchanged(link,old)
   operations+=ContentProviderOperation.newUpdate(Events.CONTENT_URI).withSelection(eventScope,eventArgs(link,old)).withValues(values).withExpectedCount(1).build()
   if(reminders!=null)operations+=ContentProviderOperation.newDelete(Reminders.CONTENT_URI).withSelection("${Reminders.EVENT_ID}=?",arrayOf(old.id.toString())).build()
  }
  for((minutes,method) in reminders.orEmpty()){
   val operation=ContentProviderOperation.newInsert(Reminders.CONTENT_URI).withValue(Reminders.MINUTES,minutes).withValue(Reminders.METHOD,method)
   if(old==null)operation.withValueBackReference(Reminders.EVENT_ID,2)else operation.withValue(Reminders.EVENT_ID,old.id)
   operations+=operation.build()
  }
  val result=try{resolver.applyBatch(CalendarContract.AUTHORITY,operations)}catch(rejected:OperationApplicationException){
   if(old==null)ledger.remove(entry.marker)
   throw rejected
  }
  check(ownedMarkerExists(link,entry.marker)){"CALENDAR_MARKER_NOT_PERSISTED"}
  if(old==null)ledger.record(entry.marker,requireNotNull(result[2].uri?.lastPathSegment?.toLongOrNull()))
 }

 private fun ownedMarkerExists(link:BirthdayCalendarLink,marker:String):Boolean=requireNotNull(resolver.query(Events.CONTENT_URI,arrayOf(Events._ID),
  "${Events.CALENDAR_ID}=? AND ${Events.CUSTOM_APP_PACKAGE}=? AND ${Events.CUSTOM_APP_URI}=? AND ${Events.DELETED}=0",
  arrayOf(link.calendarId.toString(),packageName,marker),null)).use{it.moveToFirst()}

 companion object {
  val permissions=arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR)
  fun permitted(context:Context)=permissions.all{ContextCompat.checkSelfPermission(context,it)==PackageManager.PERMISSION_GRANTED}
 }
}
