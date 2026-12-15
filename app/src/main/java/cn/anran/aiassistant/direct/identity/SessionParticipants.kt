package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.cloud.VocabularyDispatch

internal object SessionParticipants {
 private fun prefs(c:Context)=c.getSharedPreferences("settings",0)
 private fun prefix(c:Context)="participants:"+prefs(c).getLong("generation",0)+":"
 private fun key(c:Context,logical:String?)=prefix(c)+(logical?:"next")
 fun affectsSelection(c:Context,logical:String?,changed:String?)=affectsSelf(changed)||changed==key(c,logical)
 fun affectsSelf(key:String?) = key==null || key=="generation" || (key.startsWith("participants:") && key.endsWith(":self"))
 fun self(c:Context):String?=prefs(c).getString(prefix(c)+"self",null)
 fun bind(c:Context,id:String)=VocabularyDispatch.change{prefs(c).edit().putString(prefix(c)+"self",id).apply()}
 fun selected(c:Context,extras:Set<String>)=extras+listOfNotNull(self(c))
 @Synchronized fun extras(c:Context,logical:String?)=prefs(c).getStringSet(key(c,logical),emptySet()).orEmpty().toSet()
 // Merge only edits the user could see, preserving a concurrently registered sample.
 fun mergeSelection(current:Set<String>,shown:Set<String>,chosen:Set<String>) =
  (current-(shown-chosen))+(chosen-shown)
 @Synchronized fun applySelection(c:Context,logical:String?,shown:Set<String>,chosen:Set<String>):Set<String>{
  val merged=mergeSelection(extras(c,logical),shown,chosen)
  save(c,logical,merged)
  return extras(c,logical)
 }
 @Synchronized fun save(c:Context,logical:String?,ids:Set<String>){
  VocabularyDispatch.change{prefs(c).edit().putStringSet(key(c,logical),ids-listOfNotNull(self(c)).toSet()).apply()}
 }
 @Synchronized fun forgetDeleted(c:Context,generation:Long,logical:String){
  val settings=prefs(c)
  check(settings.getLong("generation",0)==generation&&logical!="self"&&logical!="next")
  val target=key(c,logical)
  if(settings.contains(target))check(settings.edit().remove(target).commit())
 }
 @Synchronized fun begin(c:Context,logical:String){
  val prefs=prefs(c)
  if(!prefs.contains(key(c,logical)))prefs.edit().putStringSet(key(c,logical),extras(c,null)).remove(key(c,null)).apply()
 }
}
