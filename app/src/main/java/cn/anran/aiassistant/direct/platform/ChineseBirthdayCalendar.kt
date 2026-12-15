package cn.anran.aiassistant.direct.platform

import android.icu.util.Calendar
import android.icu.util.TimeZone
import android.icu.util.ULocale
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

object ChineseBirthdayCalendar {
 private val offset=ZoneOffset.ofHours(8)

 fun exactDate(year:Int,month:Int,day:Int,leapMonth:Boolean):LocalDate?{
  if(year !in 1..9999||month !in 1..12||day !in 1..30)return null
  val calendar=Calendar.getInstance(TimeZone.getTimeZone("GMT+08:00"),ULocale("zh_CN@calendar=chinese"))
  calendar.timeInMillis=LocalDate.of(year,7,1).atTime(LocalTime.NOON).toInstant(offset).toEpochMilli()
  val extendedYear=calendar.get(Calendar.EXTENDED_YEAR)
  calendar.clear()
  calendar.isLenient=false
  calendar.set(Calendar.EXTENDED_YEAR,extendedYear)
  calendar.set(Calendar.MONTH,month-1)
  calendar.set(Calendar.IS_LEAP_MONTH,if(leapMonth)1 else 0)
  calendar.set(Calendar.DAY_OF_MONTH,day)
  calendar.set(Calendar.HOUR_OF_DAY,12)
  val millis=try{calendar.timeInMillis}catch(_:IllegalArgumentException){return null}
  if(calendar.get(Calendar.EXTENDED_YEAR)!=extendedYear||calendar.get(Calendar.MONTH)!=month-1||
   calendar.get(Calendar.DAY_OF_MONTH)!=day||(calendar.get(Calendar.IS_LEAP_MONTH)==1)!=leapMonth)return null
  return Instant.ofEpochMilli(millis).atOffset(offset).toLocalDate()
 }
}
