package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.phonesync.*
import cn.anran.aiassistant.direct.project.ProjectIndex
import cn.anran.aiassistant.direct.strategy.VocabularySources
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONObject
import java.util.Locale

internal object SessionInfo {
 fun key(logical:String)="session-info:"+logical
 // History's Android 8 SQLite query reads this stable prefix without JSON1.
 private fun empty(source:String,at:Long)=JSONObject().put("source",source).put("addedAt",at)
 fun imported(store:LocalStore,logical:String,addedAt:Long,name:String,projectIds:Set<String>,generation:Long,stamp:PhoneStamp?=null,estimated:Boolean=false){
  enroll(store,logical,addedAt,projectIds,generation)
  val info=empty("IMPORT",addedAt).put("postMeeting",1)
  val media=stamp?.source ?: CallRules.parse(name).source
  if(media in callSources)info.put("mediaOrigin",media)
  if(stamp!=null){
   check(stamp.generation==generation && stamp.source in callSources)
   info.put("autoSync",true).put("syncFolder",stamp.folder).put("syncHistory",stamp.history)
    .put("syncRevision",stamp.revision).put("syncSheets",stamp.sheets).put("syncGeneration",generation)
  }
  if(estimated)info.put("estimated",true)
  store.maintenance().put(LocalMeta(key(logical),info.put("name",name.take(255)).toString()))
 }
 private fun enroll(store:LocalStore,logical:String,now:Long,ids:Set<String>,generation:Long){
  val index=ProjectIndex(store.maintenance(),generation)
  index.enroll(logical)
  if(ids.isNotEmpty())for(project in index.projects()){
   if(!project.archived&&project.id in ids)index.decide(logical,project.id,true,false,now)
  }
 }
 fun recorded(store:LocalStore,logical:String,automatic:Boolean,now:Long,context:Context){
  val g=VocabularySources.generation(context)
  enroll(store,logical,now,VocabularySources.takeNext(g),g)
  store.maintenance().put(LocalMeta(key(logical),empty(if(automatic)"AUTO" else "MANUAL",now).put("postMeeting",1).toString()))
 }
 fun place(raw:String?)=raw?.let{runCatching{JSONObject(it).optString("place")}.getOrNull()}.orEmpty()
 fun cell(lat:Double,lon:Double)=String.format(Locale.ROOT,"%.3f, %.3f",lat,lon)
 // Store the rounded fallback first. Android address resolution never holds a database lock.
 fun locate(app:Context,logical:String,generation:Long,cell:String,accuracy:Float,valid:()->Boolean):Boolean {
  if(PlaceNames.coordinates(cell)==null)return false
  return OperationGate.tryShared {
   val prefs=app.getSharedPreferences("settings",0)
   val db=LocalStore.get(app)
   db.runInTransaction<Boolean>{
    if(!valid()||prefs.getLong("generation",0)!=generation)return@runInTransaction false
    val meta=db.maintenance()
    val info=JSONObject(meta.value(key(logical))?:return@runInTransaction false)
    if(!PlaceNames.live(info)||info.optDouble("accuracy",Double.MAX_VALUE)<=accuracy)return@runInTransaction false
    val alias=prefs.getString("place:$generation:$cell",null)?.takeIf{it.isNotBlank()}
    val same=cell==info.optString("cell")
    val label=alias ?: if(same)info.optString("place").ifBlank{cell} else cell
    info.put("place",label).put("cell",cell).put("accuracy",accuracy.toDouble())
    meta.put(LocalMeta(key(logical),info.toString()))
    !same && alias==null
   }
  }==true
 }
 fun pendingPlace(app:Context,logical:String,generation:Long,cell:String):Boolean = OperationGate.tryShared {
  val prefs=app.getSharedPreferences("settings",0)
  if(prefs.getLong("generation",0)!=generation||prefs.contains("place:$generation:$cell"))return@tryShared false
  val raw=LocalStore.get(app).maintenance().value(key(logical))?:return@tryShared false
  PlaceNames.pending(JSONObject(raw),cell)
 }==true

 fun resolved(app:Context,logical:String,generation:Long,cell:String,name:String,valid:()->Boolean) {
  OperationGate.tryShared {
   val prefs=app.getSharedPreferences("settings",0)
   val db=LocalStore.get(app)
   db.runInTransaction{
    if(!valid()||prefs.getLong("generation",0)!=generation)return@runInTransaction
    val meta=db.maintenance()
    val info=JSONObject(meta.value(key(logical))?:return@runInTransaction)
    if(!PlaceNames.pending(info,cell))return@runInTransaction
    val label=prefs.getString("place:$generation:$cell",null)?:name
    meta.put(LocalMeta(key(logical),info.put("place",label).toString()))
   }
  }
 }
 data class Draft(val rows:List<Recording>,val raw:String?)
 fun read(db:LocalStore,logical:String)=Draft(db.business().conversationSegmentsNow(logical),db.maintenance().value(key(logical)))
 fun save(app:Context,generation:Long,logical:String,old:Draft,start:Long,place:String,remember:Boolean)=OperationGate.shared{
  val db=LocalStore.get(app)
  val prefs=app.getSharedPreferences("settings",0)
  val info=old.raw?.let{JSONObject(it)}?:empty(if(old.rows.first().endReason=="IMPORTED_AUDIO")"IMPORT" else "UNKNOWN",0)
  val alias=place.trim().take(48)
  val changePlace=alias!=info.optString("place")||remember
  db.runInTransaction{
   val current=read(db,logical)
   check(prefs.getLong("generation",0)==generation && current.rows==old.rows &&
    (current.raw==old.raw || PlaceNames.automaticChange(old.raw,current.raw)))
   if(!changePlace && current.raw!=old.raw)info.put("place",SessionInfo.place(current.raw))
   if(start!=old.rows.first().startedAt){
    info.remove("estimated")
    // Preserve the old authorization boundary before changing a legacy display date.
    // An import without admission evidence still requires an explicit text/identity edit.
    if(info.optLong("addedAt")<=0&&info.optString("source")!="IMPORT")
     info.put("addedAt",old.rows.first().startedAt)
   }
   if(start!=old.rows.first().startedAt)require(start>0)
   val offset=Math.subtractExact(start,old.rows.first().startedAt)
   for(row in old.rows){
    val end=checkNotNull(row.endedAt)
    if(offset!=0L){
     val adjusted=if(row.endReason=="IMPORTED_AUDIO")maxOf(end,row.startedAt+row.samples/16) else end
     check(db.recordings().changeTime(row.id,Math.addExact(row.startedAt,offset),Math.addExact(adjusted,offset))==1)
    }
   }
   if(changePlace){
    info.put("manual",true).put("place",alias)
    if(alias.isBlank()){info.remove("cell");info.remove("accuracy")}
   }
   if(changePlace || start!=old.rows.first().startedAt)
    db.maintenance().put(LocalMeta(key(logical),info.toString()))
  }
  if(remember&&alias.isNotBlank()&&info.has("cell"))prefs.edit().putString("place:$generation:"+info.getString("cell"),alias).apply()
  if(start!=old.rows.first().startedAt)runCatching{
   cn.anran.aiassistant.direct.sheets.SheetsJobs.wake(app,logical,generation)
  }
  Unit
 }
}
