package cn.anran.aiassistant.direct.ui

import android.icu.text.AlphabeticIndex
import android.icu.util.ULocale
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.identity.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

internal data class DirectoryData(
    val rows: List<Person> = emptyList(), val frequent: List<Person> = emptyList(),
    val initials: Map<String,String> = emptyMap(), val loaded:Boolean=false,
    val abbreviations: Map<String,String> = emptyMap(), val codes:Map<String,String> = emptyMap(),
)
internal val LocalDirectoryCache=staticCompositionLocalOf<DirectoryCache?>{null}

/** One name index per visible data generation. Profiles, permissions and current selection are always
 * supplied by the caller. A profile edit does not require a second ICU sort for unchanged names. */
internal class DirectoryCache {
    private val index by lazy {
        AlphabeticIndex<Any>(ULocale.SIMPLIFIED_CHINESE).addLabels(ULocale.ENGLISH).buildImmutableIndex()
    }
    private var names=emptyMap<String,String>()
    private var ids=emptyList<String>()
    private var labels=DirectoryData()
    @Synchronized fun prepare(people:List<Person>):DirectoryData {
        val active=people.asSequence().filter{!it.deleted && it.mergedInto==null}.associateBy{it.id}
        if(active.isEmpty())return DirectoryData(loaded=true)
        val current=active.mapValues{it.value.name}
        if(current!=names){
            val glyphs=mutableMapOf<String,String>()
            fun letter(s:String)=index.getBucket(index.getBucketIndex(s))?.label.orEmpty()
            val initials=current.mapValues{ (_,name)->letter(name).takeIf{it.length==1 && it[0] in 'A'..'Z'}?:"#"}
            val short=current.mapValues{ (_,name)->directoryAbbreviation(name){glyph->glyphs.getOrPut(glyph){letter(glyph)}}}
            val rows=PersonRepository.sort(active.values.toList())
            ids=rows.sortedBy{initials[it.id].let{v->if(v=="#")"~" else v}}.map{it.id}
            labels=DirectoryData(initials=initials,loaded=true,abbreviations=short,codes=directoryCodes(rows))
            names=current
        }
        return labels.copy(rows=ids.map{active.getValue(it)})
    }
}

internal fun directoryCodes(rows:List<Person>):Map<String,String> = buildMap {
    for(peers in rows.groupBy{it.name}.values) {
        if(peers.size<2)continue
        val ids=peers.map{it.id}.sorted()
        // Longest shared prefix always belongs to one of the two immediate neighbours.
        ids.forEachIndexed { i,id ->
            val length=maxOf(6,1+maxOf(id.commonPrefixWith(ids.getOrNull(i-1).orEmpty()).length,
                id.commonPrefixWith(ids.getOrNull(i+1).orEmpty()).length))
            put(id,id.take(length))
        }
    }
}

internal fun searchDirectory(data:DirectoryData, query:String, self:String?,phones:Map<String,String>):List<Person>{
    val term=query.trim()
    if(term.isEmpty())return if(self==null)data.rows else data.rows.filterNot{it.id==self}
    val letters=directorySearchLetters(term)
    return data.rows.filter{
        matchesPerson(it,term,phones[it.id]) || (it.id==self && term=="我") ||
            (letters!=null && data.abbreviations[it.id].orEmpty().contains(letters))
    }
}

@Composable internal fun rememberDirectory(people: List<Person>, query: String, self: String? = null): DirectoryData {
    val app=LocalContext.current.applicationContext
    val store=remember(app){LocalStore.get(app)}
    val generation=remember{app.getSharedPreferences("settings",0).getLong("generation",0)}
    val cache=LocalDirectoryCache.current ?: remember{DirectoryCache()}
    val now=remember{System.currentTimeMillis()}
    val term=query.trim()
    val phoneQuery=term.any(Char::isDigit) && term.all{it.isDigit() || it in " +()-"}
    val phones=if(phoneQuery)remember(store){
        store.personDetails().phones().map{rows->rows.associate{it.personId to it.phone}}.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue=null).value else emptyMap<String,String>()
    var index by remember(people){mutableStateOf(DirectoryData())}
    LaunchedEffect(people,cache){index=withContext(Dispatchers.Default){cache.prepare(people)}}
    var results by remember(index,term,phones,self){mutableStateOf<DirectoryData?>(null)}
    val book=index
    val rows=if(term.isEmpty()) remember(book,self){book.copy(rows=searchDirectory(book,"",self,emptyMap()))}
    else {
        LaunchedEffect(book,term,phones,self){
            if(book.loaded && phones!=null)results=withContext(Dispatchers.Default){
                book.copy(rows=searchDirectory(book,term,self,phones))
            }
        }
        results ?: DirectoryData()
    }
    // First paint is independent of correction history and the optional telephone index.
    if(!rows.loaded || term.isNotEmpty() || rows.rows.isEmpty())return rows
    val frequent by remember(store,generation,rows.rows){
        store.voices().correctionCounts(now-PERSON_USAGE_WINDOW,now).map{corrections->
            val counts=PersonUsage.counts(app,generation,now).toMutableMap()
            for(row in corrections)counts[row.personId]=counts.getOrDefault(row.personId,0L)+row.count
            frequentPeople(rows.rows,counts)
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue=emptyList())
    return remember(rows,frequent){rows.copy(frequent=frequent)}
}
