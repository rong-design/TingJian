package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.PersonDetails
import java.time.LocalDate
import java.time.Period

data class PersonDetailsInput(
 val gender:String="",
 val phone:String="",
 val birthDate:String="",
 val observedAge:String="",
 val observedOn:String="",
){
 fun toRecord(personId:String,today:LocalDate?=null):PersonDetails{
  val genderValue=gender.trim()
  require(genderValue.length<=24&&genderValue.none{it.isISOControl()}){"性别请填写不超过 24 字的说明"}
  val phoneValue=phone.trim()
  require(phoneValue.length<=64&&phoneValue.none{it.isISOControl()}&&
   (phoneValue.isEmpty()||phoneValue.any{it.isDigit()})){"请填写有效的电话号码"}
  val birthday=parseDate(birthDate,"生日",today)
  val observation=parseDate(observedOn,"观察日期",today)
  val age=observedAge.trim().takeIf{it.isNotEmpty()}?.let{
   it.toIntOrNull()?.takeIf{number->number in 0..150}?:throw IllegalArgumentException("观察年龄须为 0 到 150 的整数")
  }
  require((age==null)==(observation==null)){"观察年龄和观察日期需要一起填写"}
  require(birthday==null||observation==null||!observation.isBefore(birthday)){"观察日期不能早于生日"}
  return PersonDetails(personId,genderValue.ifEmpty{null},phoneValue.ifEmpty{null},birthday?.toString(),age,observation?.toString())
 }

 private fun parseDate(text:String,label:String,today:LocalDate?):LocalDate?{
  val value=text.trim()
  if(value.isEmpty())return null
  val parsed=value.takeIf{it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))}
   ?.let{runCatching{LocalDate.parse(it)}.getOrNull()}
  require(parsed!=null&&parsed.year>0){"${label}须填写有效公历日期，格式 YYYY-MM-DD"}
  require(today==null||!parsed.isAfter(today)){"${label}不能晚于今天"}
  return parsed
 }
}

object PersonDetailsPolicy {
 fun ageOn(details:PersonDetails,today:LocalDate):Int? {
  val birthday=details.birthDate?.let{runCatching{LocalDate.parse(it)}.getOrNull()}?:return null
  return if(birthday.isAfter(today))null else Period.between(birthday,today).years
 }

 fun fromBackup(row:Map<String,Any?>):PersonDetails {
  val observedAge=row["observedAge"]
  require(observedAge==null||observedAge is Int||observedAge is Long)
  return PersonDetailsInput(
   gender=(row["gender"] as String?).orEmpty(),
   phone=(row["phone"] as String?).orEmpty(),
   birthDate=(row["birthDate"] as String?).orEmpty(),
   observedAge=observedAge?.toString().orEmpty(),
   observedOn=(row["observedOn"] as String?).orEmpty(),
  ).toRecord(row.getValue("personId") as String)
 }

 fun empty(details:PersonDetails)=listOf(details.gender,details.phone,details.birthDate,details.observedAge,details.observedOn).all{it==null}
}
