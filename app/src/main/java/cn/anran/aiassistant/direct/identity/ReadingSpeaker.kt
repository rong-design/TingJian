package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.Utterance

internal val historySpeakerTables = arrayOf(
 "recordings","utterances","identity_assignments","people","voice_samples","voice_suggestions","capture_gaps","local_meta","meeting_assistant_turns","capture_events"
)

internal fun HistorySpeakerDecision?.canDisplayTalkSource(personId:String):Boolean =
 this!=null&&speaker==ConversationSpeaker.Person(personId)&&!withheldByLocalReview&&
  !simultaneousSpeech&&!overlapsAssistantPlayback&&!automaticNameWithOverlap

internal data class ReadingSpeakerKey(val person:String?=null,val recording:String?=null,val epoch:String?=null,val tag:String?=null,val continuityStart:Long=0)
internal data class ReadingSpeaker(val label:String,val key:ReadingSpeakerKey,val filterName:String,val counted:Boolean=key!=ReadingSpeakerKey(),
 val provisional:Boolean=false){
 val identity:String? get()=key.person
 val name:String get()=label
}

internal data class ReadingSpeakerOption(val speaker: ReadingSpeaker, val segmentCount: Int) {
    val label: String get() = "${speaker.filterName} ($segmentCount)"
}

internal fun readingSpeakerOptions(
    turns: List<Utterance>,
    speakersByTurn: Map<String, ReadingSpeaker>,
): List<ReadingSpeakerOption> = turns.mapNotNull { speakersByTurn[it.id] }
    .groupBy { it.key }.values.map { ReadingSpeakerOption(it.first(), it.size) }

internal fun personShortCode(person:Person,people:List<Person>):String{
 val peers=people.filter{it.id!=person.id&&it.name==person.name&&!it.deleted&&it.mergedInto==null}
 if(peers.isEmpty())return ""
 val length=(6..person.id.length).firstOrNull{size->peers.none{it.id.take(size)==person.id.take(size)}}?:person.id.length
 return person.id.take(length)
}

internal fun personChoiceLabel(person:Person,people:List<Person>):String{
 val code=personShortCode(person,people)
 if(code.isEmpty())return person.name
 return listOf(person.name,person.company,person.position,code).filter{it.isNotBlank()}.joinToString(" · ")
}

internal fun readingSpeakers(decisions:Map<String,HistorySpeakerDecision>,people:List<Person>):Map<String,ReadingSpeaker>{
 if(decisions.isEmpty())return emptyMap()
 val peopleById by lazy(LazyThreadSafetyMode.NONE){people.filterNot{it.deleted}.associateBy{it.id}}
 val namesakes by lazy(LazyThreadSafetyMode.NONE){peopleById.values.filter{it.mergedInto==null}.groupBy{it.name}}
 val filterNames=mutableMapOf<String,String>()
 return decisions.mapValues{(turnId,decision)->
  if(decision.overlapsAssistantPlayback)return@mapValues ReadingSpeaker("可能含播报",ReadingSpeakerKey(tag="assistant-playback"),"可能含播报",counted=false)
  if(decision.simultaneousSpeech)return@mapValues ReadingSpeaker("多人同时说话",ReadingSpeakerKey(tag="simultaneous"),"多人同时说话",counted=false)
  val speaker=decision.speaker
  if(speaker is ConversationSpeaker.Person){
   val person=peopleById[speaker.id]
   if(person!=null){
    val label = if(decision.automaticNameWithOverlap) "${person.name} · 可能含重叠发言" else person.name
    val filterName=filterNames.getOrPut(person.id){personChoiceLabel(person,namesakes[person.name].orEmpty())}
    return@mapValues ReadingSpeaker(label,ReadingSpeakerKey(person=person.id),filterName)
   }
  }
  val cluster=speaker as? ConversationSpeaker.Cluster
  val tag=cluster?.providerTag
  if(cluster!=null&&!tag.isNullOrBlank()){
   val label="发言人 $tag"
   ReadingSpeaker(label,ReadingSpeakerKey(recording=cluster.recording,epoch=cluster.epoch,
    tag=tag,continuityStart=cluster.continuityStart),label)
  }else ReadingSpeaker("未标注发言人",ReadingSpeakerKey(tag="unassigned:$turnId"),"未标注发言人",counted=false)
 }
}
