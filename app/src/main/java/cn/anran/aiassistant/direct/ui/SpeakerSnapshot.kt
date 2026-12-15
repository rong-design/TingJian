package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.historySpeakerTables

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.room.invalidationTrackerFlow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.LiveAnonymousGroups
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.WholeConversationSpeakers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*
import java.util.concurrent.Callable

internal data class HistorySpeakerSnapshot(val rows:List<Utterance>,val assignments:List<IdentityAssignment>,
 val decisions:Map<String,HistorySpeakerDecision>){
 val rowsById by lazy { rows.associateBy{it.id} }
 fun forReading(visible:List<Utterance>,openedSource:String?=null):List<Utterance>{
  if(visible.none{!it.final && it.rawText.length>=32})return visible
  if(visible!==rows && visible.any{it.final && rowsById[it.id]!=it})return visible
  val protected=assignments.filter{it.source=="HUMAN"}.mapTo(mutableSetOf()){it.utteranceId}
  protected.addAll(decisions.filterValues{it.simultaneousSpeech || it.containsOverlap || it.overlapsAssistantPlayback}.keys)
  openedSource?.let(protected::add)
  return RealtimeDraftPolicy.forReading(visible,rows,protected)
 }
}

internal data class SpeakerReading(val snapshot:HistorySpeakerSnapshot,val window:List<Utterance>,
 val openedSource:String?,val visible:List<Utterance>)

/** Only changed final text is materialized. Drafts reach the workbench on its separate live feed. */
internal class LiveFinalRows {
 private var cache = emptyMap<FinalTurnStamp,Utterance>()
 fun read(stamps:List<FinalTurnStamp>,load:(List<String>)->List<Utterance>):List<Utterance> {
  val missing=stamps.filterNot(cache::containsKey).map { it.id }
  val added=missing.chunked(400).flatMap(load).associateBy { it.id }
  cache=stamps.associateWith { stamp -> cache[stamp] ?: added.getValue(stamp.id) }
  return stamps.map(cache::getValue)
 }
}

@Composable internal fun rememberVoiceSettingsRevision():Int {
 val context=LocalContext.current
 var voiceSettingsRevision by remember{mutableIntStateOf(0)}
 DisposableEffect(context){
  val settings=context.getSharedPreferences("settings",0)
  val credentials=context.getSharedPreferences("provider_private",0)
  val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{ prefs,key->
   if(prefs===credentials||key in setOf("cloud_voice","identity_person_ids","identity_excluded_person_ids","generation"))voiceSettingsRevision++
  }
  settings.registerOnSharedPreferenceChangeListener(listener)
  credentials.registerOnSharedPreferenceChangeListener(listener)
  onDispose{
   settings.unregisterOnSharedPreferenceChangeListener(listener)
   credentials.unregisterOnSharedPreferenceChangeListener(listener)
  }
 }
 return voiceSettingsRevision
}

/** Full-conversation numbering remains stable as the live transcript window scrolls. */
@Composable internal fun rememberSpeakerSnapshot(
    selected: String?, generation: Long, live: Boolean = false,
    liveWindow:List<Utterance>?=null, openedSource:String?=null,
): State<SpeakerReading?> {
 val context=LocalContext.current
 val store=remember(context){LocalStore.get(context)}
 val voiceSettingsRevision=rememberVoiceSettingsRevision()
 val speakerSnapshots=remember(selected,generation,voiceSettingsRevision,live){
  val logical=selected
  if(logical==null)flowOf(null)
  else channelFlow {
   val groups=if(live&&!cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode.enabled)
    LiveAnonymousGroups(context.applicationContext,generation) else null
   val worker=groups?.let { launch(Dispatchers.Default) { it.collectEvidence() } }
   val finalRows=if(live) LiveFinalRows() else null
   val updates=store.invalidationTrackerFlow(*historySpeakerTables).map { Unit }
   val changes=if(groups==null) updates else merge(updates,groups.revisions.drop(1).map { Unit })
   try { changes.conflate().collect {
   // A matching sample can originate in another conversation that is being repaired in the background.
   val snapshot=store.runInTransaction(Callable{
    if(context.getSharedPreferences("settings",0).getLong("generation",0)!=generation)return@Callable null
    val rows=finalRows?.read(store.business().liveFinalStamps(logical),store.speech()::contextRows)
     ?:store.business().transcriptNow(logical)
    val assignments=store.business().historyAssignmentsNow(logical,generation)
    val assignedByRow=assignments.associateBy{it.utteranceId}
    val conflicts=store.speech().speakerConflictsNow(logical).toSet()
    val resolved=VoiceIdentity.historySpeakers(context,store,rows,assignedByRow,conflicts,generation,groups,localShortGroups=true)
    val decisions=if(live)resolved else WholeConversationSpeakers.apply(context,store,logical,generation,rows,assignedByRow,conflicts,resolved)
    HistorySpeakerSnapshot(rows,assignments,decisions)
   })
   if(live)snapshot?.rowsById
   send(snapshot)
   if(live)delay(1500)
   } } finally { worker?.cancel() }
  }.flowOn(Dispatchers.IO)
 }
 val currentWindow=rememberUpdatedState(liveWindow)
 val currentSource=rememberUpdatedState(openedSource)
 val readings=remember(speakerSnapshots){
  combine(speakerSnapshots,snapshotFlow{currentWindow.value to currentSource.value}){snapshot,request->
   snapshot?.let{
    val window=request.first?:it.rows
    SpeakerReading(it,window,request.second,it.forReading(window,request.second))
   }
  }.flowOn(Dispatchers.Default)
 }
 return key(readings){readings.collectAsStateWithLifecycle(initialValue=null)}
}
