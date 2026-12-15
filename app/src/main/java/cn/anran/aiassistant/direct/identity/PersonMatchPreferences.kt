package cn.anran.aiassistant.direct.identity

import android.content.SharedPreferences

internal data class PersonMatchScope(val selected:Set<String>?,val excluded:Set<String>){
 fun includesMember(id:String,parents:Map<String,String?>):Boolean {
  val head=runCatching { cn.anran.aiassistant.direct.domain.PersonGraph.resolve(id,parents) }.getOrNull() ?: return false
  return IdentityPolicy.inSelectedScope(head,selected,parents,excluded)
 }
 fun withMembers(members:Set<String>,include:Boolean)=PersonMatchScope(
  selected?.let{if(include)it+members else it-members},
  if(include)excluded-members else excluded+members,
 )
}

internal object PersonMatchPreferences {
 const val SELECTED="identity_person_ids"
 const val EXCLUDED="identity_excluded_person_ids"

 @Synchronized fun read(prefs:SharedPreferences)=PersonMatchScope(
  prefs.getStringSet(SELECTED,null)?.toSet(),prefs.getStringSet(EXCLUDED,null).orEmpty().toSet(),
 )
 @Synchronized fun setMembers(prefs:SharedPreferences,members:Set<String>,include:Boolean){
  val next=read(prefs).withMembers(members,include)
  prefs.edit().putStringSet(SELECTED,next.selected).putStringSet(EXCLUDED,next.excluded).apply()
 }
 // Register the freshly allocated UUID before its database insert commits. A legacy explicit
 // selection (including an empty one) would otherwise exclude every subsequently created person.
 @Synchronized fun includeNewProfile(prefs:SharedPreferences,id:String){
  val selected=prefs.getStringSet(SELECTED,null)?:return
  check(prefs.edit().putStringSet(SELECTED,selected+id).commit()){"未能保存人物比对设置，请重试"}
 }
 @Synchronized fun reset(prefs:SharedPreferences){
  prefs.edit().remove(SELECTED).remove(EXCLUDED).apply()
 }
}
