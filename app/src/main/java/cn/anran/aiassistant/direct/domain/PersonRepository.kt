package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.personVocabularyTransaction
import cn.anran.aiassistant.direct.identity.PersonMatchPreferences
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.platform.BirthdayNotifications
import cn.anran.aiassistant.direct.platform.BirthdayCalendarSync
import java.util.UUID

data class PersonFields(val name:String,val notes:String="",val aliases:String="",val company:String="",val position:String="",val profession:String=""){
 fun validate(){require(name.trim().length in 1..40&&notes.length<=4000);require(listOf(company,position,profession).all{it.length<=120});require(aliases.lines().filter{it.isNotBlank()}.let{it.size<=20&&it.all{line->line.length<=40}})}
}
object PersonRepository {
 fun parents(people:List<Person>)=people.associate{it.id to it.mergedInto}
 fun resolve(id:String,people:List<Person>)=PersonGraph.resolve(id,parents(people))
 fun members(id:String,people:List<Person>)=PersonGraph.members(id,parents(people))
 fun save(context:Context,id:String?,fields:PersonFields,consent:Boolean,expectedGeneration:Long,expectedRevision:Int?=null,details:PersonDetailsInput?=null,fromContact:Boolean=false,requireNewName:Boolean=false):String{
  fields.validate();val store=LocalStore.get(context);var result=""
  store.personVocabularyTransaction{
   check(context.getSharedPreferences("settings",0).getLong("generation",0)==expectedGeneration){"数据空间已变化，请重新打开"}
   val old=id?.let{store.voices().person(it)?:error("人物已不存在")};require(old?.deleted!=true&&old?.mergedInto==null)
   if(requireNewName){
    require(id==null)
    require(store.voices().allPeople().none{!it.deleted&&it.mergedInto==null&&it.name==fields.name.trim()}){"已有同名人物，请选择已有档案"}
   }
   if(old!=null)require(expectedRevision==old.revision){"人物资料已变化，请重新打开"}
   val next=(old?:Person(UUID.randomUUID().toString(),fields.name.trim(),consentAt=if(consent)System.currentTimeMillis()else null)).copy(name=fields.name.trim(),notes=fields.notes,aliases=fields.aliases.lines().map{it.trim()}.filter{it.isNotBlank()}.distinct().joinToString("\n"),company=fields.company.trim(),position=fields.position.trim(),profession=fields.profession.trim(),revision=(old?.revision?:0)+1)
   val savedBirthday=store.personBirthdays().get(next.id)
   val localDetails=details?.copy(birthDate=store.personDetails().get(next.id)?.birthDate.orEmpty())?.toRecord(next.id,java.time.LocalDate.now())
   val birth=savedBirthday?.let{BirthdayPolicy.birthDate(it,cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar::exactDate)}
   require(birth==null||localDetails?.observedOn==null||!java.time.LocalDate.parse(localDetails.observedOn).isBefore(birth)){"观察日期不能早于生日"}
   if(fromContact){
    require(old==null&&!consent)
    localDetails?.phone?.let{phone->
     val key=ContactImporter.phoneKey(phone)
     if(store.personDetails().phonesForName(next.name).any{ContactImporter.phoneKey(it)==key})throw ContactAlreadyImported()
    }
   }
   if(old==null)store.voices().add(next)else store.voices().update(next)
   if(localDetails!=null){
    if(PersonDetailsPolicy.empty(localDetails))store.personDetails().remove(listOf(next.id))
    else store.personDetails().put(localDetails)
   }
   PersonContextRepository.invalidate(store,listOf(next.id))
   if(old==null)PersonMatchPreferences.includeNewProfile(context.getSharedPreferences("settings",0),next.id)
   result=next.id
  };BirthdayCalendarSync.request(context,replaceRefresh=true);PersonContextRepository.changed(context);return result
 }
 fun merge(context:Context,from:String,to:String,expectedGeneration:Long){
  val store=LocalStore.get(context);DirectSpeech.get(context).changeVoiceScope{store.personVocabularyTransaction{
   require(context.getSharedPreferences("settings",0).getLong("generation",0)==expectedGeneration)
   val people=store.voices().allPeople();val source=people.first{it.id==from};val target=people.first{it.id==to}
   require(!source.deleted&&!target.deleted&&PersonGraph.mayMerge(from,to,parents(people))){"只可合并未删除的独立人物，不能循环"}
   val changed=source.copy(mergedInto=to,revision=source.revision+1)
   PersonContextRepository.invalidate(store,listOf(from,to));store.suggestions().invalidatePeople(listOf(from,to),"PERSON_MERGE_CHANGED",System.currentTimeMillis());store.voices().update(changed);store.business().merge(PersonMerge(UUID.randomUUID().toString(),from,to,expectedGeneration))
   PersonRelationRepository.personScopeChanged(store,people.map{if(it.id==changed.id)changed else it})
  }};BirthdayNotifications.schedule(context,replaceRefresh=true);BirthdayCalendarSync.request(context,replaceRefresh=true);PersonContextRepository.changed(context)
 }
 fun undo(context:Context,id:String,expectedGeneration:Long){
  val store=LocalStore.get(context);DirectSpeech.get(context).changeVoiceScope{store.personVocabularyTransaction{
   require(context.getSharedPreferences("settings",0).getLong("generation",0)==expectedGeneration)
   val log=store.business().merge(id)?:error("合并记录不存在");require(log.undoneAt==null&&log.generation==expectedGeneration)
   val source=store.voices().person(log.fromId)?:error("原人物不存在");val target=store.voices().person(log.toId)?:error("目标不存在")
   require(source.mergedInto==target.id&&!source.deleted&&!target.deleted){"人物已移除或映射变化，不能借撤销恢复已删资料"}
   PersonContextRepository.invalidate(store,listOf(source.id,target.id));store.suggestions().invalidatePeople(listOf(source.id,target.id),"PERSON_MERGE_UNDONE",System.currentTimeMillis());store.voices().update(source.copy(mergedInto=null,revision=source.revision+1));store.business().undo(id,System.currentTimeMillis())
   PersonRelationRepository.personScopeChanged(store,store.voices().allPeople())
  }};BirthdayNotifications.schedule(context,replaceRefresh=true);BirthdayCalendarSync.request(context,replaceRefresh=true);PersonContextRepository.changed(context)
 }
 fun matches(person:Person,query:String)=query.isBlank()||listOf(person.name,person.aliases,person.company,person.position,person.profession).any{it.contains(query.trim(),ignoreCase=true)}
 fun sort(people:List<Person>):List<Person>{val collator=android.icu.text.Collator.getInstance(android.icu.util.ULocale("zh@collation=pinyin"));return people.sortedWith{left,right->val compared=collator.compare(left.name,right.name);if(compared!=0)compared else left.id.compareTo(right.id)}}
}
