package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.SessionParticipants
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import java.text.Normalizer
import java.util.Locale

internal object ImportPeople {
 private fun norm(s:String)=Normalizer.normalize(s,Normalizer.Form.NFKC).lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
 private data class Hit(val key:String,val id:String,val start:Int,val name:Boolean){
  val end get()=start+key.length
 }
 fun match(file:String,people:List<Person>):Set<String>{
  val part=norm(file.substringAfterLast('/').substringBeforeLast('.')).replace(Regex("^(通话|录音机|微信)[_-]"),"")
    .replace(Regex("[-_]?20[0-9]{6,12}$"),"")
  val hits=people.filter{!it.deleted&&it.mergedInto==null}.flatMap{person->
   (listOf(person.name)+person.aliases.lines()).mapIndexedNotNull{i,n->
    val key=norm(n)
    if(key.length<2||key.none(Char::isLetter))return@mapIndexedNotNull null
    val index=part.indexOf(key)
    if(index<0)null else Hit(key,person.id,index,i==0)
   }
  }
  val accepted=mutableListOf<Hit>()
  val result=linkedSetOf<String>()
  for(group in hits.groupBy{it.key}.values.sortedByDescending{it.first().key.length}){
   val h=group.first()
   if(accepted.any{it.start<h.end&&h.start<it.end})continue
   accepted+=h
   group.filter{it.name}.ifEmpty{group}.map{it.id}.distinct().singleOrNull()?.let{result+=it}
  }
  return result
 }
 fun preselect(app:Context,file:String):Pair<Set<String>,Boolean>{
  val people=LocalStore.get(app).voices().allPeople()
  val self=SessionParticipants.self(app)
  val ids=match(file,people).filterNot{it==self}.toSet()
  if(ids.isEmpty())return emptySet<String>() to false
  val parents=PersonRepository.parents(people)
  val eligible=VoiceIdentity.roster(app,reportStatus=false,participants=ids+listOfNotNull(self))
    .map{PersonGraph.resolve(it.personId,parents)}.toSet().intersect(ids)
  return eligible to (eligible!=ids)
 }
}
