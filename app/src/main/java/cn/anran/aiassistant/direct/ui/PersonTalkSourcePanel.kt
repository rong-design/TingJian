package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource
import cn.anran.aiassistant.direct.identity.historySpeakerTables

import android.content.SharedPreferences
import android.text.format.DateUtils
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.PersonTalkSource
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Callable

private data class TalkCursor(val time:Long,val recording:String,val sample:Long,val utterance:String)
private data class ReviewedTalkPage(val rows:List<PersonTalkSource>,val next:TalkCursor?)

private fun PersonTalkSource.cursor()=TalkCursor(startedAt,recordingId,startSample,utteranceId)

@Composable internal fun rememberLatestPersonTalk(personId:String,generation:Long):State<List<PersonTalkSource>?>{
 val page=rememberReviewedTalkPage(personId,generation,false,null,latestOnly=true)
 return remember(page){derivedStateOf{page.value?.rows}}
}

@Composable private fun rememberReviewedTalkPage(
 personId:String,generation:Long,humanOnly:Boolean,before:TalkCursor?,latestOnly:Boolean=false,
):State<ReviewedTalkPage?>{
 val context=LocalContext.current
 val store=remember(context){LocalStore.get(context)}
 val prefs=remember(context){context.getSharedPreferences("settings",0)}
 val credentials=remember(context){context.getSharedPreferences("provider_private",0)}
 var voiceRevision by remember{mutableIntStateOf(0)}
 DisposableEffect(prefs,credentials){
  val listener=SharedPreferences.OnSharedPreferenceChangeListener{shared,key->
   if(shared===credentials||key in setOf("cloud_voice","identity_person_ids","identity_excluded_person_ids","generation"))voiceRevision++
  }
  prefs.registerOnSharedPreferenceChangeListener(listener)
  credentials.registerOnSharedPreferenceChangeListener(listener)
  onDispose{
   prefs.unregisterOnSharedPreferenceChangeListener(listener)
   credentials.unregisterOnSharedPreferenceChangeListener(listener)
  }
 }
 val stream=remember(store,personId,generation,humanOnly,before,latestOnly,voiceRevision){
  store.invalidationTrackerFlow(*historySpeakerTables,"session_metadata").map{
   store.runInTransaction(Callable{
    if(prefs.getLong("generation",0)!=generation)return@Callable ReviewedTalkPage(emptyList(),null)
    val decisions=mutableMapOf<String,Map<String,HistorySpeakerDecision>>()
    fun currentlyNamed(source:PersonTalkSource):Boolean{
     val matching=decisions.getOrPut(source.logicalId){
      conversationSpeakerDecisions(context,store,source.logicalId,generation,scheduleReview=true)
     }
     return matching[source.utteranceId].canDisplayTalkSource(personId)
    }
    var cursor=before
    // For the compact preview, look past recently withheld passages before showing the empty state.
    repeat(if(latestOnly)2 else 1){
     val queried=store.personTalkSources().page(personId,generation,humanOnly,cursor?.time,
      cursor?.recording.orEmpty(),cursor?.sample?:0,cursor?.utterance.orEmpty())
     val batch=queried.take(20)
     val next=if(queried.size>20)batch.last().cursor() else null
     val visible=if(latestOnly)listOfNotNull(batch.firstOrNull(::currentlyNamed)) else batch.filter(::currentlyNamed)
     if(visible.isNotEmpty()||next==null||!latestOnly)return@Callable ReviewedTalkPage(visible,next)
     cursor=next
    }
    ReviewedTalkPage(emptyList(),cursor)
   })
  }.distinctUntilChanged().flowOn(Dispatchers.IO)
 }
 return key(stream){stream.collectAsState(initial=null)}
}

private val TalkCursorHistorySaver = listSaver<List<TalkCursor?>, Any>(
 save={history->history.filterNotNull().flatMap{listOf(it.time,it.recording,it.sample,it.utterance)}},
 restore={values->listOf(null)+values.chunked(4).map{TalkCursor(it[0] as Long,it[1] as String,it[2] as Long,it[3] as String)}},
)

@Composable internal fun TalkSourcePages(personId:String,generation:Long,onSource:(String,String)->Unit,onLoaded:()->Unit){
 var humanOnly by rememberSaveable(personId,generation){mutableStateOf(false)}
 var cursors by rememberSaveable(personId,generation,humanOnly,stateSaver=TalkCursorHistorySaver){mutableStateOf(listOf(null))}
 val page by rememberReviewedTalkPage(personId,generation,humanOnly,cursors.last())
 ActionRow{
  FilterChip(selected=!humanOnly,onClick={humanOnly=false},label={Text("全部标注")})
  FilterChip(selected=humanOnly,onClick={humanOnly=true},label={Text("人工确认")})
 }
  val results=page?.rows
  LaunchedEffect(results!=null){if(results!=null)onLoaded()}
  if(results==null)Text("正在读取谈话来源",style=MaterialTheme.typography.bodySmall,modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite})
  else if(results.isEmpty()){
   Text(
    if(page?.next!=null)"这部分没有归属仍有效的原话，可查看较早发言。"
    else if(cursors.size>1)"这部分没有归属仍有效的原话。"
    else if(humanOnly)"暂无人工确认的话轮。可在历史中纠正人物标注。"
    else "暂无可定位的话轮。可在历史中纠正人物标注。",
    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,
   )
  }
  val displayed=results.orEmpty()
  displayed.forEachIndexed{index,row->key(row.utteranceId){
   TalkSourceRow(row,personId,index==0||displayed[index-1].logicalId!=row.logicalId,onSource)
  }}
  if(cursors.size>1||page?.next!=null)ActionRow{
   if(cursors.size>1)TextButton(enabled=results!=null,onClick={cursors=cursors.dropLast(1)}){Text("较新话轮")}
   page?.next?.let{next->TextButton(onClick={cursors=cursors+next}){Text("较早话轮")}}
  }
}

@Composable private fun TalkSourceRow(row:PersonTalkSource,personId:String,showTitle:Boolean,onSource:(String,String)->Unit){
 val identity=talkSourceIdentityLabel(row)
 val date=remember(row.startedAt){DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(row.startedAt))}
 val range="${DateUtils.formatElapsedTime(row.startSample/16000)}–${DateUtils.formatElapsedTime(row.endSample/16000)}"
 HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
 if(showTitle)Text(row.title.ifBlank{date},style=MaterialTheme.typography.titleSmall)
 Text(
  listOfNotNull(date.takeIf{!showTitle||row.title.isNotBlank()},range,identity).joinToString(" · "),
  style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,
 )
 Text(row.excerpt.ifBlank{"这段没有可显示的转写文字"},maxLines=3,overflow=TextOverflow.Ellipsis)
 val notes=listOfNotNull(
  if(row.originalPersonId!=personId)"来自 ${row.originalPersonName} 的合并记录"else null,
  if(row.sourceRevision!=row.currentRevision)"文字已修订"else null,
  if(!row.sealed)"原音未封口"else null,
 )
 if(notes.isNotEmpty())Text(notes.joinToString(" · "),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 TextButton(onClick={onSource(row.recordingId,row.utteranceId)}){Text(if(row.sealed)"定位原话与原音"else "定位原话")}
}
