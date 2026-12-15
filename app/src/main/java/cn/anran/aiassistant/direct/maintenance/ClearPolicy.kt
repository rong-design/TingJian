package cn.anran.aiassistant.direct.maintenance

data class ClearPlan(val previous:Long,val generation:Long,val fences:Map<String,Long>)
object ClearPolicy {
 fun plan(namespace:String,current:Long,lineage:Map<String,Long>,existing:Map<String,Long>):ClearPlan {
  BackupManifest.uuid(namespace);require(current>=0)
  val covered=RestorePolicy.mergeFences(lineage,mapOf(namespace to current))
  return ClearPlan(current,Math.addExact(current,1),RestorePolicy.mergeFences(existing,covered))
 }
 fun mayResume(current:Long,previous:Long,target:Long)=previous>=0&&previous<Long.MAX_VALUE&&target==previous+1&&(current==previous||current==target)
}
