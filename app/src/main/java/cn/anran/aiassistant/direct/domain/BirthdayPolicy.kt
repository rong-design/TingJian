package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.PersonBirthday
import java.time.LocalDate
import java.time.MonthDay
import java.time.Period

typealias LunarDateResolver=(year:Int,month:Int,day:Int,leapMonth:Boolean)->LocalDate?

object BirthdayPolicy {
 const val LUNAR_ENTRY_ENABLED=false

 fun dateReadOnly(row:PersonBirthday?)=!LUNAR_ENTRY_ENABLED&&row?.calendar=="LUNAR"

 fun allowsUserEdit(original:PersonBirthday?,next:PersonBirthday?):Boolean {
  if(next==null||!dateReadOnly(original)&&!dateReadOnly(next))return true
  return original?.copy(remindBeforeDays=next.remindBeforeDays,remindOnDay=next.remindOnDay)==next
 }

 fun legacy(personId:String,value:String?):PersonBirthday?{
  val birth=value?.let{runCatching{LocalDate.parse(it)}.getOrNull()}?:return null
  return PersonBirthday(personId,"SOLAR",birth.year,birth.monthValue,birth.dayOfMonth,false)
 }

 fun validate(row:PersonBirthday){
  require(row.calendar in setOf("SOLAR","LUNAR"))
  require(row.year==null||row.year in 1..9999){"年份须为 1 到 9999，未知年份可留空"}
  require(row.month in 1..12){"月份须为 1 到 12"}
  if(row.calendar=="SOLAR"){
   val date=runCatching{MonthDay.of(row.month,row.day)}.getOrNull()
   require(!row.leapMonth&&date!=null&&(row.year==null||date.isValidYear(row.year))){"请填写有效的公历生日"}
  }else require(row.day in 1..30){"农历日期须为 1 到 30"}
  require(row.remindBeforeDays==null||row.remindBeforeDays in 1..365){"提前提醒天数须为 1 到 365"}
 }

 fun occurrence(row:PersonBirthday,year:Int,lunar:LunarDateResolver):LocalDate?{
  if(row.year!=null&&year<row.year)return null
  return when(row.calendar){
   "SOLAR"->runCatching{LocalDate.of(year,row.month,row.day)}.getOrNull()
   "LUNAR"->lunar(year,row.month,row.day,row.leapMonth)
   else->null
  }
 }

 fun birthDate(row:PersonBirthday,lunar:LunarDateResolver):LocalDate?=row.year?.let{occurrence(row,it,lunar)}

 fun upcoming(row:PersonBirthday,today:LocalDate,lunar:LunarDateResolver):LocalDate? {
  val end=today.plusYears(1)
  val first=if(row.calendar=="LUNAR")today.year-1 else today.year
  return (first..end.year).mapNotNull{occurrence(row,it,lunar)}.filter{it in today..end}.minOrNull()
 }

 fun verifiedBirthDate(row:PersonBirthday,today:LocalDate?,lunar:LunarDateResolver):LocalDate?{
  validate(row)
  val birth=birthDate(row,lunar)
  require(row.year==null||birth!=null){"该年没有这个农历日期，请核对年份、闰月和日期"}
  require(today==null||birth==null||!birth.isAfter(today)){"生日不能晚于今天"}
  return birth
 }

 fun ageOn(row:PersonBirthday,today:LocalDate,lunar:LunarDateResolver):Int?{
  val birth=birthDate(row,lunar)?:return null
  return if(birth.isAfter(today))null else Period.between(birth,today).years
 }

 fun matchingDates(row:PersonBirthday,today:LocalDate,lunar:LunarDateResolver):List<LocalDate>{
  val targets=listOfNotNull(today.takeIf{row.remindOnDay},row.remindBeforeDays?.let{today.plusDays(it.toLong())})
  return targets.filter{target->
   val first=if(row.calendar=="LUNAR")target.year-1 else target.year
   (first..target.year).any{year->occurrence(row,year,lunar)==target}
  }
 }

 fun fromBackup(fields:Map<String,Any?>):PersonBirthday{
  fun optionalInt(key:String):Int?{
   val value=fields.getValue(key)?:return null
   require(value is Int||value is Long)
   val number=(value as Number).toLong()
   require(number in 0..Int.MAX_VALUE.toLong())
   return number.toInt()
  }
  fun flag(key:String):Boolean{
   val value=optionalInt(key)
   require(value==0||value==1)
   return value==1
  }
  return PersonBirthday(fields.getValue("personId") as String,fields.getValue("calendar") as String,
   optionalInt("year"),requireNotNull(optionalInt("month")),requireNotNull(optionalInt("day")),flag("leapMonth"),
   optionalInt("remindBeforeDays"),flag("remindOnDay")).also(::validate)
 }
}
