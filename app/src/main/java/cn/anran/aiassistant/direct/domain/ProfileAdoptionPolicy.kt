package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.Person
import org.json.JSONObject

enum class ProfileAdoptionChoice { FILL_EMPTY,KEEP_EXISTING,REPLACE_EXISTING }
data class ProfileAdoption(val before:Person,val after:Person,val field:String,val proposedValue:String,val choice:ProfileAdoptionChoice,val retainedConflict:Boolean){val changed:Boolean get()=before!=after}

/** A human-accepted value may change local fields, never voice consent or cloud background approval. */
object ProfileAdoptionPolicy {
 fun value(person:Person,field:String):String=when(field){"name"->person.name;"company"->person.company;"position"->person.position;"profession"->person.profession;"other_fact"->"";else->error("PROFILE_FIELD_UNSUPPORTED")}
 fun limit(field:String)=when(field){"name"->40;"company","position","profession"->120;"other_fact"->1200;else->0}
 fun conflict(person:Person,field:String,value:String)=field!="other_fact"&&this.value(person,field).isNotBlank()&&this.value(person,field)!=value.trim()
 fun apply(person:Person,field:String,value:String,choice:ProfileAdoptionChoice):ProfileAdoption{
  require(!person.deleted&&person.mergedInto==null&&person.revision in 1 until Int.MAX_VALUE)
  val text=value.trim();require(text.isNotBlank()&&text.length<=limit(field))
  if(field=="other_fact")return ProfileAdoption(person,person,field,text,choice,false)
  val conflict=conflict(person,field,text)
  require(!conflict||choice!=ProfileAdoptionChoice.FILL_EMPTY){"PROFILE_FIELD_CONFLICT_REQUIRES_CHOICE"}
  if(conflict&&choice==ProfileAdoptionChoice.KEEP_EXISTING)return ProfileAdoption(person,person,field,text,choice,true)
  if(this.value(person,field)==text)return ProfileAdoption(person,person,field,text,choice,false)
  val next=when(field){"name"->person.copy(name=text);"company"->person.copy(company=text);"position"->person.copy(position=text);"profession"->person.copy(profession=text);else->error("PROFILE_FIELD_UNSUPPORTED")}.copy(revision=Math.addExact(person.revision,1))
  require(next.revision<Int.MAX_VALUE)
  return ProfileAdoption(person,next,field,text,choice,false)
 }
 fun personJson(person:Person)=JSONObject().put("id",person.id).put("revision",person.revision).put("name",person.name).put("company",person.company).put("position",person.position).put("profession",person.profession)
 fun json(change:ProfileAdoption)=JSONObject().put("before",personJson(change.before)).put("after",personJson(change.after)).put("field",change.field).put("proposed_value",change.proposedValue).put("choice",change.choice.name).put("retained_conflict",change.retainedConflict)
 fun validate(value:JSONObject){
  require(value.keys().asSequence().toSet()==setOf("before","after","field","proposed_value","choice","retained_conflict"))
  fun person(key:String):Person{val row=value.getJSONObject(key);require(row.keys().asSequence().toSet()==setOf("id","revision","name","company","position","profession"));for(field in listOf("id","name","company","position","profession"))require(row.get(field) is String)
   val revision=row.get("revision");require((revision is Int||revision is Long)&&(revision as Number).toLong() in 1L until Int.MAX_VALUE.toLong())
   require(row.getString("id").length in 1..512&&row.getString("name").length in 1..40&&listOf("company","position","profession").all{row.getString(it).length<=120})
   return Person(row.getString("id"),row.getString("name"),revision=(revision as Number).toInt(),createdAt=0,company=row.getString("company"),position=row.getString("position"),profession=row.getString("profession"))
  }
  val before=person("before");val after=person("after");require(before.id==after.id&&value.get("field") is String&&value.get("choice") is String&&value.get("retained_conflict") is Boolean)
  require(value.get("proposed_value") is String)
  val field=value.getString("field");val choice=ProfileAdoptionChoice.valueOf(value.getString("choice"));val expected=apply(before,field,value.getString("proposed_value"),choice)
  require(expected.after==after&&expected.retainedConflict==value.getBoolean("retained_conflict"))
 }
}
