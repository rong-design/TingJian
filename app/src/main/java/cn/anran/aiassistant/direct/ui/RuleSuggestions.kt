package cn.anran.aiassistant.direct.ui

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.AnalysisRun
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.strategy.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.util.UUID

internal data class RuleSuggestion(
    val runId:String,val sourceId:String,val revision:Int,val quote:String,val text:String,val topic:String
){
    fun pending(id:String)=StrategyRule(id,text.take(40),RuleLayer.USER,topic=topic,
        any=listOf(quote.take(64)),message=text,approval=Approval.PENDING)
    fun alreadyAdded(rules:List<StrategyRule>)=rules.any{it.topic==topic&&it.message==text}
}

internal fun suggestionRows(run:AnalysisRun,generation:Long):List<RuleSuggestion>{
    if(run.state!="COMPLETE"||run.generation!=generation)return emptyList()
    val rows=runCatching{JSONObject(run.result).optJSONArray("rule_candidates")}.getOrNull()?:return emptyList()
    return (0 until minOf(6,rows.length())).mapNotNull{index->
        runCatching{
            val row=rows.getJSONObject(index)
            RuleSuggestion(run.id,row.getString("source_id"),row.getInt("revision"),row.getString("quote"),
                row.getString("text"),row.getString("topic")).also{
                check(it.sourceId.isNotBlank()&&it.revision>0)
                it.pending("user-validation").validate()
            }
        }.getOrNull()
    }
}

private fun validSuggestion(app:Context,db:LocalStore,run:AnalysisRun,item:RuleSuggestion):Boolean{
    val source=db.speech().row(item.sourceId.substringBefore("#part:"))?:return false
    if(!source.final||source.hidden||source.revision!=item.revision)return false
    val policy=runCatching{JSONObject(run.policy.ifBlank{"{}"})}.getOrNull()?:return false
    val owner=LiveAnalysis.origin(policy,item.sourceId)?.recording?:run.recordingId
    if(source.recordingId!=owner)return false
    val text=if(item.sourceId==source.id)source.displayText else source.displayText.chunked(4000)
        .getOrNull(item.sourceId.substringAfter("#part:").toIntOrNull()?:-1)?:return false
    return text.contains(item.quote)&&PersonContextRepository.current(app,policy)&&LibraryContext.current(app,policy)
}

@Composable internal fun RuleSuggestions(generation:Long,revision:Long,repo:StrategyRepository,custom:List<StrategyRule>){
    val app=LocalContext.current.applicationContext
    val store=remember(app){LocalStore.get(app)}
    val visibility by LibraryAccess.visibility.collectAsStateWithLifecycle()
    val contextChange by PersonContextRepository.changes.collectAsStateWithLifecycle()
    val writes=rememberProjectWrites(generation)
    var retry by remember{mutableIntStateOf(0)}
    val events=remember(generation,visibility,contextChange,retry){
        store.analysis().recent().map{runs->
            Result.success(OperationGate.shared{
                check(generation==VocabularySources.generation(app))
                runs.asSequence().flatMap{run->suggestionRows(run,generation).filter{validSuggestion(app,store,run,it)}}
                    .distinctBy{it.topic to it.text}.take(20).toList()
            })
        }.catch{emit(Result.failure(it))}.flowOn(Dispatchers.IO)
    }
    val result by key(events){events.collectAsStateWithLifecycle(initialValue=null)}
    val suggestions=result?.getOrNull()?.filterNot{it.alreadyAdded(custom)}.orEmpty()
    var reviewing by remember(events){mutableStateOf<RuleSuggestion?>(null)}
    SettingGroup("来自近期对话"){
        when{
            result==null->SettingNote("正在核对原话…")
            result?.isFailure==true->SettingHint("暂时无法读取建议","点这里重试",warm=true){retry++}
            suggestions.isEmpty()->SettingNote("近期没有新的建议。你也可以在提醒规则中手动添加。")
            else->suggestions.forEach{item->SettingRow(item.text,"查看原话",JournalIcons["Lightbulb"]){reviewing=item}}
        }
    }
    if(writes.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(writes.error)SettingNote("未保存，请重新核对来源与提醒内容。")
    reviewing?.takeIf{it in suggestions}?.let{item->
        AlertDialog(onDismissRequest={if(!writes.busy)reviewing=null},title={Text("核对规则建议")},text={FormBody{
            Text(item.text)
            SettingNote("原话")
            Text(item.quote)
            SettingNote("先将原话前 64 个字符作为触发条件。加入后可调整条件，再决定是否启用。")
        }},confirmButton={
            TextButton(enabled=!writes.busy,onClick={
                writes.save({OperationGate.shared{
                    check(generation==VocabularySources.generation(app))
                    val run=checkNotNull(store.analysis().find(item.runId))
                    check(item in suggestionRows(run,generation)&&validSuggestion(app,store,run,item)&&!item.alreadyAdded(repo.rules()))
                    repo.saveRule(item.pending("user-"+UUID.randomUUID()),revision)
                }}){reviewing=null}
            }){Text("加入待确认")}
        },dismissButton={TextButton(enabled=!writes.busy,onClick={reviewing=null}){Text("关闭")}})
    }
}
