package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.*

/** Not restored as authority. This private ledger survives business clear and contains no credentials. */
object CleanupLedger {
 val revision=MutableStateFlow(0L)
 @Synchronized fun tasks(context:Context):List<CleanupTask>{val data=MaintenanceLedger.read(context,"cleanup-jobs.json")?.let{JSONArray(it)}?:JSONArray();require(data.length()<=50000);return (0 until data.length()).map{CleanupTask.parse(data.getJSONObject(it))}.also{require(it.map{t->t.id}.distinct().size==it.size)}}
 private fun save(context:Context,tasks:List<CleanupTask>){require(tasks.size<=50000);MaintenanceLedger.write(context,"cleanup-jobs.json",JSONArray(tasks.map{it.json()}).toString());revision.value++}
 @Synchronized fun authorize(context:Context,refs:JSONArray,now:Long,renew:Boolean=false){require(now>0);val old=tasks(context).associateBy{it.id}.toMutableMap();for(i in 0 until refs.length()){val ref=refs.getJSONObject(i);CloudReferencePolicy.validate(ref);val id=ref.getString("id");val prior=old[id];if(prior==null||(renew&&prior.state in setOf("MANUAL_REVIEW","WAITING_CONFIG","WAITING_AUTH")))old[id]=CleanupTask(JSONObject(ref.toString()),authorizedAt=now)};MaintenanceLedger.addRefs(context,refs);save(context,old.values.toList())}
 @Synchronized fun claim(context:Context,now:Long):CleanupTask?{val all=tasks(context).toMutableList();val index=all.indexOfFirst{CleanupPolicy.eligible(it,now)};if(index<0)return null;val task=all[index].copy(state="DELETING",attempts=Math.addExact(all[index].attempts,1),nextAt=now+60000);all[index]=task;save(context,all);return task}
 @Synchronized fun finish(context:Context,task:CleanupTask,result:CleanupOutcome,now:Long){
  require(result.state in CleanupTask.states);val all=tasks(context).associateBy{it.id}.toMutableMap();val current=all[task.id]?:return;check(current.authorizedAt==task.authorizedAt&&current.attempts==task.attempts)
  val children=JSONArray()
  for(id in result.discovered){val values=BackupManifest.keys(task.reference).filter{it !in setOf("id","kind","sourceBackup","status","providerId")}.associateWith{task.reference.getString(it)}+("providerId" to id);val ref=CloudReferencePolicy.reference("VOICE",task.reference.getString("sourceBackup"),values)!!;children.put(ref);all.putIfAbsent(ref.getString("id"),CleanupTask(ref,authorizedAt=task.authorizedAt))}
  if(children.length()>0)MaintenanceLedger.addRefs(context,children)
  all[task.id]=current.copy(state=result.state,nextAt=if(result.state=="RETRY")now+60000 else 0,code=result.code)
  save(context,all.values.toList())
  MaintenanceLedger.referenceStatus(context,task.id,when(result.state){"VERIFIED_ABSENT","SOFT_DELETE_NOT_LISTED"->"VERIFIED";"WAITING_CONFIG"->"WAITING_CONFIG";"MANUAL_REVIEW"->"MANUAL_REVIEW";else->"PENDING"})
 }
 @Synchronized fun retryWaiting(context:Context){save(context,tasks(context).map{if(it.state in setOf("WAITING_CONFIG","WAITING_AUTH","RETRY"))it.copy(state="PENDING",nextAt=0,code="")else it})}
 @Synchronized fun export(context:Context)=JSONObject().put("format","aiassistant-direct-cloud-cleanup-review").put("version",1).put("createdAt",System.currentTimeMillis()).put("credentialsIncluded",false).put("authorityRestorable",false).put("fences",BackupManifest.mapJson(MaintenanceLedger.fences(context))).put("references",MaintenanceLedger.refs(context)).put("cleanupJobs",JSONArray(tasks(context).map{it.json()})).put("lastClear",MaintenanceLedger.read(context,"last-clear.json")?.let{JSONObject(it)}?:JSONObject())
}
