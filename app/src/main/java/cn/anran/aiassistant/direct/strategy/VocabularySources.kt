package cn.anran.aiassistant.direct.strategy

import android.content.Context
import cn.anran.aiassistant.direct.cloud.VocabularyDispatch
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.project.ProjectIndex
import cn.anran.aiassistant.direct.sheets.LibraryDb
import cn.anran.aiassistant.direct.sheets.LibraryFields
import cn.anran.aiassistant.direct.sheets.SheetsLibrary
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class WordBook(val words:List<String> = emptyList(),val disabled:Set<String> = emptySet(),val muted:Boolean=false) {
    fun encode()=JSONObject().put("words",JSONArray(words)).put("disabled",JSONArray(disabled.sorted())).put("muted",muted).toString()
    companion object {
        fun decode(raw:String?):WordBook {
            if(raw==null)return WordBook()
            val obj=JSONObject(raw)
            require(obj.keys().asSequence().toSet()==setOf("words","disabled","muted"))
            fun read(field:String):List<String>{
                val a=obj.getJSONArray(field)
                require(a.length()<=200)
                return List(a.length()){ a.get(it) as String }
            }
            val words=read("words")
            require(words.fold(emptyList<String>(),SessionVocabulary::add)==words)
            val disabled=read("disabled").toSet()
            require(disabled.all{it in words})
            return WordBook(words,disabled,obj.get("muted") as Boolean)
        }
    }
}

/** Only explicit per-purpose grants may contribute ASR input. Never import earlier global prompts. */
internal object VocabularySources {
    private fun prefs(c:Context)=c.getSharedPreferences("settings",0)
    fun generation(c:Context)=prefs(c).getLong("generation",0)
    private fun key(g:Long,option:String)="vocab:$g:$option"
    // Existing grants included project terms. Preserve them on upgrade. New settings stay
    // inactive until the separate ASR grant is accepted, including after a restore.
    fun enabled(c:Context,option:String)=prefs(c).getBoolean(key(generation(c),option),option=="project")
    fun reminders(context:Context)=enabled(context,"memory")
    fun cross(context:Context)=reminders(context)&&enabled(context,"cross")
    fun reminderRevision(context:Context)=prefs(context).getLong(key(generation(context),"memoryRevision"),0L)
    private fun rev()=UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE
    fun memoryEpoch(context:Context)=prefs(context).getLong(key(generation(context),"memoryEpoch"),0L)
    private fun change(asr:Boolean,block:()->Unit) { if(asr)VocabularyDispatch.change(block) else block() }
    fun configure(c:Context,g:Long,option:String,value:Boolean)=change(option !in setOf("memory","cross")) {
        OperationGate.shared {
            require(g==generation(c)&&option in setOf("enabled","people","project","industry","library","memory","cross"))
            val edit=prefs(c).edit().putBoolean(key(g,option),value)
            if(option in setOf("memory","cross")){
                edit.putLong(key(g,"memoryRevision"),rev())
                if(option=="memory"&&!value) edit.remove(key(g,"cross")).putLong(key(g,"memoryEpoch"),rev())
            }else edit.putLong(key(g,"revision"),rev())
            check(edit.commit())
        }
    }
    fun bookKey(g:Long,p:String?)=if(p==null)"project-v1:$g:dictionary" else "project-v1:$g:prefs:$p"
    fun book(c:Context,g:Long,p:String?)=WordBook.decode(LocalStore.get(c).maintenance().value(bookKey(g,p)))
    fun muted(context:Context,projectId:String)=book(context,generation(context),projectId).muted
    fun save(c:Context,g:Long,p:String?,before:WordBook,after:WordBook)=change(before.copy(muted=after.muted)!=after) {
        OperationGate.shared {
            val db=LocalStore.get(c)
            db.runInTransaction{
                check(g==generation(c)&&book(c,g,p)==before)
                if(p!=null)ProjectIndex(db.maintenance(),g).project(p)
                val encoded=after.encode()
                check(WordBook.decode(encoded)==after)
                if(after==WordBook())db.maintenance().remove(bookKey(g,p))
                else db.maintenance().put(LocalMeta(bookKey(g,p),encoded))
                val edit=prefs(c).edit()
                if(before.copy(muted=after.muted)!=after)edit.putLong(key(g,"revision"),rev())
                if(before.muted!=after.muted)edit.putLong(key(g,"memoryRevision"),rev())
                check(edit.commit())
            }
        }
    }
    val pending=MutableStateFlow(-1L to emptySet<String>())
    fun selectNext(g:Long,ids:Set<String>){ pending.value=g to ids.toSet() }
    fun takeNext(g:Long):Set<String>{
        val v=pending.value
        return if(v.first==g&&pending.compareAndSet(v,-1L to emptySet())) v.second else emptySet()
    }
    fun projects(context:Context,logicalId:String):Set<String> {
        val idx=ProjectIndex(LocalStore.get(context).maintenance(),generation(context))
        return idx.forConversation(logicalId).filter{it.manual&&it.included}.mapTo(linkedSetOf()){it.projectId}
    }
    fun freeze(context:Context,logicalId:String,target:AsrTarget,participants:Set<String>,projectIds:Set<String>):VocabularySnapshot {
        val g=generation(context)
        val version=prefs(context).getLong(key(g,"revision"),0)
        val on=enabled(context,"enabled")
        val candidates=mutableListOf<VocabularyWord>()
        val sources=linkedMapOf<WordOrigin,MutableSet<String>>()
        val veto=mutableSetOf<String>()
        fun add(k:WordOrigin,id:String,items:List<String>){
            sources.getOrPut(k){linkedSetOf()}.add(id)
            items.filter{it.isNotBlank()}.forEach{candidates+=VocabularyWord(it,k,id)}
        }
        if(on){
            val db=LocalStore.get(context)
            if(enabled(context,"people")&&participants.isNotEmpty()){
                val people=db.voices().allPeople().filter{!it.deleted&&it.mergedInto==null&&it.revokedAt==null}
                fun names(p:Person)=listOf(p.name)+p.aliases.lines()
                val counts=people.flatMap{names(it).map(LocalRuleEngine::normalize).distinct()}.groupingBy{it}.eachCount()
                for(person in people.filter{it.id in participants}.sortedBy{it.id}){
                    add(WordOrigin.PARTICIPANT,person.id,names(person).filter{counts[LocalRuleEngine.normalize(it)]==1}+person.company)
                }
            }
            val personal=book(context,g,null)
            add(WordOrigin.PERSONAL,"personal",personal.words)
            veto+=personal.disabled
            if(enabled(context,"project")&&projectIds.isNotEmpty()){
                val index=ProjectIndex(db.maintenance(),g)
                for(p in index.projects().filter{it.id in projectIds&&!it.archived}){
                    val config=book(context,g,p.id)
                    add(WordOrigin.PROJECT,p.id,listOf(p.name,p.code)+config.words)
                    veto+=config.disabled
                }
            }
            val anchors=candidates.asSequence().filter{it.origin==WordOrigin.PARTICIPANT||it.origin==WordOrigin.PROJECT}
                .map{it.text.trim()}.filter{it.length in 2..48&&it !in veto&&PersonalVocabulary.valid(it)}.distinct().take(10).toList()
            if(enabled(context,"industry")){
                val repo=StrategyRepository.get(context)
                val ids=repo.context().industries.keys
                for(profile in repo.profiles().filter{it.getString("id") in ids}){
                    val terms=profile.getJSONArray("terms")
                    val list=mutableListOf<String>()
                    for(i in 0 until terms.length()){
                        val term=terms.getJSONObject(i)
                        val values=listOf(term.getString("word"))+StrategyRepository.strings(term.optJSONArray("aliases"))
                        if(term.optBoolean("asrEnabled",true))list+=values else veto+=values
                    }
                    add(WordOrigin.INDUSTRY,profile.getString("id"),list)
                }
            }
            if(enabled(context,"library")&&anchors.isNotEmpty()){
                val approved=SheetsLibrary.selected(context)
                if(approved.isNotEmpty())runCatching{
                    val valid=SheetsLibrary.snapshots(context).filter{it.key in approved&&it.value.synced>0}
                    val scope=SheetsLibrary.scope(context,valid.keys)
                    // SQL is only a prefilter. An exact spelling in this row's verified term list
                    // must be shared with a selected participant/project, not merely in a quote.
                    val filter=anchors.joinToString(" OR "){"instr(names,?)>0"}
                    val matches=mutableListOf<Pair<String,List<String>>>()
                    LibraryDb(context).use{db2->db2.readableDatabase.rawQuery(
                        "SELECT book,names FROM entries WHERE names IS NOT NULL AND "+scope.where+" AND ("+filter+") ORDER BY book,tab,id LIMIT 33",
                        (scope.args+anchors).toTypedArray()).use{r->
                        if(r.count>32)return@runCatching
                        while(r.moveToNext()){
                            val id=r.getString(0)
                            val terms=LibraryFields.decode(r.getString(1))?.terms?:continue
                            if(terms.none{it in anchors})continue
                            matches+=id+":"+valid.getValue(id).revision to terms
                        }
                    }}
                    matches.take(8).forEach{(id,terms)->add(WordOrigin.LIBRARY,id,terms)}
                }
            }
        }
        val permit=VocabularyPermission(logicalId,g,version,target,on,sources)
        return PersonalVocabulary.compile(permit,candidates,disabled=veto)
    }
    fun current(context:Context,snapshot:VocabularySnapshot):Boolean {
        val owner=snapshot.owner
        if(!owner.enabled||generation(context)!=owner.generation||!enabled(context,"enabled"))return false
        val p=owner.sources[WordOrigin.PROJECT].orEmpty()
        if(p.isNotEmpty() && LocalStore.get(context).maintenance().value("session-info:"+owner.logicalId)!=null &&
            !projects(context,owner.logicalId).containsAll(p))return false
        val next=freeze(context,owner.logicalId,owner.target,owner.sources[WordOrigin.PARTICIPANT].orEmpty(),p)
        return snapshot.usableFor(next.owner)&&snapshot.words==next.words&&snapshot.background==next.background
    }
}
