package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.publication.*
import org.json.JSONObject
import java.io.IOException

internal data class SheetsGroup(val key:String,val versions:Boolean,val rows:List<List<String>>)
internal data class SheetObservation(val rows:Map<String,List<List<String>>>,val markers:Set<String>?)
internal interface SheetsTransport {
 fun marked(key:String):Boolean
 fun read(group:SheetsGroup):List<List<String>>
 fun readMany(groups:List<SheetsGroup>):Map<String,List<List<String>>> = groups.associate{it.key to read(it)}
 /** Append cells and create the unique namedRangeId in ONE atomic Sheets batchUpdate. */
 fun create(group:SheetsGroup)
 fun observe(groups:List<SheetsGroup>,opening:Boolean)=SheetObservation(readMany(groups),null)
 fun batches(groups:List<SheetsGroup>):Sequence<List<SheetsGroup>> = groups.asSequence().map{listOf(it)}
 fun createMany(groups:List<SheetsGroup>)=create(groups.single())
}

/** Same source publication, component versions, original pin and predecessors as the existing inbox. */
internal object SheetsPublish {
 val headers=listOf("幂等标识","来源记录键","会话来源ID","内容类型","分片号","分片数","内容校验","原始结构","可读正文","来源","录音开始时间","录音结束时间")
 fun chunks(value:String):List<String>{
  if(value.isEmpty())return listOf("")
  val result=mutableListOf<String>();var at=0
  while(at<value.length){var end=minOf(at+40_000,value.length)
   if(end<value.length&&Character.isHighSurrogate(value[end-1]))end--
   result+=value.substring(at,end);at=end
  };return result
 }
 fun group(row:InboxRow, publication:InboxContent.Publication):SheetsGroup{
  fun objectText(values:Map<String,*>)=values.toSortedMap().entries.joinToString(",","{","}"){(key,value)->
   JSONObject.quote(key)+":"+when(value){is String->JSONObject.quote(value);is Number->JSONObject.numberToString(value);else->error("SHEETS_SCALAR_REQUIRED")}}
  val encoded="{\"values\":"+objectText(row.values)+",\"reading\":"+objectText(row.sealedReading())+"}"
  val digest=InboxContent.hash(encoded)
  val key=InboxContent.hash("sheets-v1|${row.key}|$digest")
  val pieces=chunks(encoded)
  val body=row.reading["reading_body"].orEmpty()
  val reading=chunks(when{
   publication.transcriptHeader!=null && row.table==InboxTableKind.VERSIONS ->
    listOfNotNull(body,row.reading["reading_minutes"]?.takeIf{publication.minutes!=null}).joinToString("\n\n")
   publication.transcriptHeader!=null && body.startsWith(publication.transcriptHeader+"\n\n转写正文\n") -> body
   else -> listOfNotNull(row.reading["reading_title"],row.reading["reading_minutes"],body)
    .filter{it.isNotBlank()}.joinToString("\n\n")
  })
  val count=maxOf(pieces.size,reading.size)
  val rows=List(count){i->listOf(key,row.key,publication.conversation,row.table.name,(i+1).toString(),count.toString(),digest,
   pieces.getOrElse(i){""},reading.getOrElse(i){""},InboxContent.sourceLabel,
   publication.recordingPeriod?.start?.takeIf{row.table==InboxTableKind.VERSIONS}?.let{java.time.Instant.ofEpochMilli(it).toString()}.orEmpty(),
   publication.recordingPeriod?.end?.takeIf{row.table==InboxTableKind.VERSIONS}?.let{java.time.Instant.ofEpochMilli(it).toString()}.orEmpty())}
  return SheetsGroup(key,row.table==InboxTableKind.VERSIONS,rows)
 }
 fun publish(publication:InboxContent.Publication,transport:SheetsTransport,active:()->Boolean={true},budget:()->Boolean={true},
             beforeManifest:()->Boolean={true},progress:(Int,Int)->Unit={_,_->}){
  require(publication.publishable)
  val groups=publication.parts.map{group(InboxRow.from(publication,it,true),publication)}+
   group(InboxRow.manifest(publication,true),publication)
  val head=groups.last()
  val parts=groups.dropLast(1)
  check(groups.map{it.key}.distinct().size==groups.size){"SHEETS_READBACK_CONFLICT"}
  fun current(){check(active()){"SHEETS_ACCESS_CHANGED"}}
  fun inspect(wanted:List<SheetsGroup>,opening:Boolean=false):SheetObservation{
   current()
   val observed=transport.observe(wanted,opening)
   current()
   return observed
  }
  // Exact legacy rows can have lost an external marker. They are never rewritten.
  fun present(group:SheetsGroup,seen:SheetObservation):Boolean{
   val rows=seen.rows[group.key].orEmpty()
   if(rows.isNotEmpty()){
    check(rows==group.rows){"SHEETS_READBACK_CONFLICT"}
    return true
   }
   if(seen.markers!=null){
    check(group.key !in seen.markers){"SHEETS_MARKER_WITHOUT_DATA"}
    return false
   }
   if(!transport.marked(group.key))return false
   check(transport.read(group)==group.rows){"SHEETS_MARKER_WITHOUT_DATA"}
   return true
  }
  // This is a count, not a contiguous prefix. Reused rows may occur anywhere in a publication.
  var verifiedParts=0
  fun verified(count:Int){
   if(count<=0)return
   verifiedParts+=count
   progress(verifiedParts,groups.size)
  }
  fun commit(batch:List<SheetsGroup>){
   var pending=batch
   while(pending.isNotEmpty()){
    current()
    if(!budget())throw IOException("SHEETS_YIELD")
    if(pending.singleOrNull()?.versions==true && !beforeManifest())throw IOException("SHEETS_SOURCE_CHANGED")
    current()
    val failure=try{transport.createMany(pending);null}catch(error:IOException){
     if(error is SheetsSourceChanged)throw error // Rejected locally before HTTP dispatch.
     // Definitive refusal: do not spend the provider's retry interval polling for a receipt.
     if(error is SheetsProblem && (error.quota || error.authorization ||
       error.status in 400..499 && error.status !in setOf(400,408,409)))throw error
     if(!active())throw error
     error
    }
    // Always read after an attempt, even when the response was malformed or lost.
    val stored=inspect(pending)
    val absent=pending.filterNot{group->
     val rows=stored.rows[group.key].orEmpty()
     val stamped=stored.markers?.contains(group.key)
     if(rows.isEmpty()){
      check(stamped!=true){"SHEETS_MARKER_WITHOUT_DATA"}
      false
     }else{
      check(rows==group.rows && stamped!=false){"SHEETS_READBACK_CONFLICT"}
      true
     }
    }
    // A competing write can leave a verified subset. Only the remainder enters the next attempt.
    if(!pending.first().versions)verified(pending.size-absent.size)
    if(absent.isEmpty())return
    if(failure==null)error("SHEETS_READBACK_CONFLICT")
    // A competing writer can cause an atomic rejection by committing a subset of our keys.
    // Only a definite rejection with new, verified receipts permits a smaller conditional batch.
    if(failure !is SheetsProblem || failure.status !in setOf(400,409) || absent.size==pending.size)throw failure
    pending=absent
   }
  }
  val initial=inspect(groups,true)
  val existingHead=initial.rows[head.key].orEmpty()
  if(existingHead.isNotEmpty()){
   check(existingHead==head.rows){"SHEETS_READBACK_CONFLICT"}
   check(parts.all{initial.rows[it.key]==it.rows}){"SHEETS_PARTS_CHANGED"}
   progress(groups.size,groups.size)
   return
  }
  check(head.key !in initial.markers.orEmpty()){"SHEETS_MARKER_WITHOUT_DATA"}
  // Reject a conflicting row anywhere in the existing data before writing even the first missing key.
  if(initial.markers!=null)verified(parts.count{present(it,initial)})
  for(page in parts.chunked(10)){
   val candidates=if(initial.markers==null)page else page.filter{initial.rows[it.key].isNullOrEmpty()}
   for(batch in transport.batches(candidates)){
    val missing=if(initial.markers==null)batch.filterNot{present(it,initial)}else batch
    if(initial.markers==null)verified(batch.size-missing.size)
    if(missing.isNotEmpty())commit(missing)
   }
  }
  val finalCheck=inspect(groups)
  check(parts.all{finalCheck.rows[it.key]==it.rows}){"SHEETS_PARTS_CHANGED"}
  if(!present(head,finalCheck))commit(listOf(head))
  current()
  progress(groups.size,groups.size)
 }
}
