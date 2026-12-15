package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.TaskProgressEvent
import cn.anran.aiassistant.direct.data.TaskProgressRule
import cn.anran.aiassistant.direct.data.UserTask
import cn.anran.aiassistant.direct.identity.SpeakerAttributionPolicy
import cn.anran.aiassistant.direct.maintenance.BackupManifest

data class TaskProgressStatement(val title:String,val toStatus:String)

object TaskProgressPolicy {
 const val MAX_QUOTE=400
 private val suffixes=linkedMapOf("已经开始" to "DOING","已开始" to "DOING","已经完成" to "DONE","已完成" to "DONE")

 fun statement(text:String):TaskProgressStatement?{
  if(text.length !in 1..MAX_QUOTE||text.any(Char::isISOControl))return null
  val sentence=TaskPolicy.normalized(text).trimEnd('。','.','!','！').trimEnd()
  val suffix=suffixes.keys.firstOrNull{sentence.endsWith(it)}?:return null
  val title=sentence.removeSuffix(suffix).trimEnd()
  if(title.isBlank())return null
  return TaskProgressStatement(title,suffixes.getValue(suffix))
 }

 fun match(statement:TaskProgressStatement,tasks:Collection<UserTask>):UserTask?=
  tasks.singleOrNull{!it.deleted&&TaskPolicy.normalized(it.title)==statement.title}

 fun validTitle(title:String):Boolean=statement(title+"已完成")?.title==TaskPolicy.normalized(title)

 fun transition(from:String,to:String):Boolean=
  when(to){"DOING"->from=="TODO";"DONE"->from in setOf("TODO","DOING");else->false}

 fun allowed(rule:TaskProgressRule,task:UserTask,toStatus:String):Boolean=
  rule.taskId==task.id&&task.generation==rule.generation&&rule.armedAt!=null&&!task.deleted&&
   transition(task.status,toStatus)&&if(toStatus=="DOING")rule.allowStart else rule.allowComplete

 fun sourceEligible(start:Long,end:Long,preRoll:Long,visibleFinal:Boolean,overlap:Boolean):Boolean =
  visibleFinal&&!overlap&&preRoll>=0&&start>=preRoll&&end>start&&end-start>=SpeakerAttributionPolicy.MIN_SAMPLES

 fun validate(rule:TaskProgressRule){
  BackupManifest.uuid(rule.taskId)
  require(rule.generation>=0&&rule.revision in 1 until Int.MAX_VALUE)
  rule.armedAt?.let{require(it>=0&&(rule.allowStart||rule.allowComplete))}
 }

 fun validate(event:TaskProgressEvent){
  listOf(event.id,event.taskId,event.recordingId).forEach(BackupManifest::uuid)
  require(event.sourceId.isNotBlank()&&event.sourceId.length<=512&&event.sourceId.none(Char::isISOControl))
  require(event.generation>=0&&event.taskRevision in 2 until Int.MAX_VALUE&&event.ruleRevision in 1 until Int.MAX_VALUE&&event.sourceRevision in 1 until Int.MAX_VALUE)
  require(event.createdAt>=0&&sourceEligible(event.audioStart,event.audioEnd,0,true,false))
  require(transition(event.fromStatus,event.toStatus)&&statement(event.quote)?.toStatus==event.toStatus)
 }

 fun ruleFromMap(fields:Map<String,Any?>):TaskProgressRule=TaskProgressRule(
  fields.getValue("taskId") as String,number(fields,"generation"),revision(fields,"revision"),
  bool(fields,"allowStart"),bool(fields,"allowComplete"),fields["armedAt"]?.let(::integer),
 ).also(::validate)

 fun eventFromMap(fields:Map<String,Any?>):TaskProgressEvent {
  fun text(key:String)=fields.getValue(key) as String
  return TaskProgressEvent(
   text("id"),text("taskId"),number(fields,"generation"),revision(fields,"taskRevision"),revision(fields,"ruleRevision"),
   text("recordingId"),text("sourceId"),revision(fields,"sourceRevision"),number(fields,"audioStart"),number(fields,"audioEnd"),
   text("quote"),text("fromStatus"),text("toStatus"),number(fields,"createdAt"),bool(fields,"restored"),
  ).also(::validate)
 }

 private fun integer(raw:Any):Long{
  require(raw is Int||raw is Long)
  return (raw as Number).toLong()
 }
 private fun number(fields:Map<String,Any?>,key:String)=integer(requireNotNull(fields[key]))
 private fun revision(fields:Map<String,Any?>,key:String)=number(fields,key).also{require(it in 1L until Int.MAX_VALUE.toLong())}.toInt()
 private fun bool(fields:Map<String,Any?>,key:String)=number(fields,key).also{require(it in 0L..1L)}==1L
}
