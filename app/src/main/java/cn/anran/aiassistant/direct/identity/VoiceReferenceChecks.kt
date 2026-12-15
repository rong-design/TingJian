package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.domain.PersonGraph
import cn.anran.aiassistant.direct.domain.PersonRepository

internal data class VoiceReferenceScope(val enabled:Boolean,val generation:Long,val selected:Set<String>?,val excluded:Set<String> = emptySet())

/** A single local validation pass. Build a new instance for the commit-time check. */
internal class VoiceReferenceChecks(
 readScope:()->VoiceReferenceScope,
 readPeople:()->List<Person>,
 private val readSample:(String)->VoiceSample?,
 readConfigurationId:()->String,
 private val sampleAllowed:(VoiceSample)->Boolean,
){
 private val scope by lazy(LazyThreadSafetyMode.NONE,readScope)
 private val people by lazy(LazyThreadSafetyMode.NONE){readPeople().associateBy{it.id}}
 private val parents by lazy(LazyThreadSafetyMode.NONE){PersonRepository.parents(people.values.toList())}
 private val configuration by lazy(LazyThreadSafetyMode.NONE){runCatching(readConfigurationId)}
 private val samples=mutableMapOf<String,VoiceSample?>()
 private val decisions=mutableMapOf<VoiceReference,Boolean>()

 fun canonical(person:String)=PersonGraph.resolve(person,parents)

 fun canAnchorPerson(person:String,expectedCanonical:String,generation:Long):Boolean {
  if(!scope.enabled||scope.generation!=generation)return false
  val source=people[person]?:return false
  val head=people[expectedCanonical]?:return false
  return canonical(person)==expectedCanonical&&listOf(source,head).all{!it.deleted&&it.consentAt!=null&&it.revokedAt==null}&&
   IdentityPolicy.inSelectedScope(expectedCanonical,scope.selected,parents,scope.excluded)
 }

 fun sample(id:String):VoiceSample?{
  if(id in samples)return samples[id]
  return readSample(id).also{samples[id]=it}
 }

 fun usable(reference:VoiceReference)=locallyUsable(reference)&&configuration.getOrThrow()==reference.voiceConfigId

 fun allUsable(references:Collection<VoiceReference>):Boolean{
  if(!references.all(::locallyUsable))return false
  return references.all{configuration.getOrThrow()==it.voiceConfigId}
 }

 private fun locallyUsable(reference:VoiceReference):Boolean=decisions.getOrPut(reference){
  if(!scope.enabled)return@getOrPut false
  val sample=sample(reference.sampleId)?:return@getOrPut false
  if(sample.personId!=reference.personId||sample.providerId!=reference.providerId||sample.alias!=reference.alias||
   sample.state!="READY"||sample.voiceConfigId!=reference.voiceConfigId||sample.consentVersion!=reference.consentVersion||
   sample.generation!=scope.generation||sample.deleteRequestedAt!=null)return@getOrPut false

  val person=people[reference.personId]?:return@getOrPut false
  val head=people[canonical(person.id)]?:return@getOrPut false
  if(person.deleted||head.deleted||head.revokedAt!=null||person.consentAt==null||person.revokedAt!=null||
   person.consentVersion!=reference.consentVersion||
   !IdentityPolicy.inSelectedScope(head.id,scope.selected,parents,scope.excluded))return@getOrPut false

  sampleAllowed(sample)
 }
}
