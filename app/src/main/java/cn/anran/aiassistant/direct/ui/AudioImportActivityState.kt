package cn.anran.aiassistant.direct.ui

import android.content.Context
import android.net.Uri
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.anran.aiassistant.direct.capture.AudioImportWork
import cn.anran.aiassistant.direct.capture.importFailureNotice
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.AudioImportBatch
import cn.anran.aiassistant.direct.capture.PendingImportFile
import cn.anran.aiassistant.direct.capture.SharedAudioInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import cn.anran.aiassistant.direct.strategy.FileRecognitionSettings
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ImportFileChoice(val uri:Uri,val name:String,val settings:FileRecognitionSettings)

internal class ImportEditor(settings:List<FileRecognitionSettings>,val confirmationId:String=UUID.randomUUID().toString()){
    val matchedFiles=mutableSetOf<Int>()
    val files=mutableStateListOf(*settings.toTypedArray())
    val index=mutableIntStateOf(0)
    val problem=mutableStateOf("")
    val preparing=mutableStateOf(false)
}

internal sealed interface AudioImportState {
    data object Idle : AudioImportState
    data class Notice(val text: String) : AudioImportState
}

internal class AudioImportActivityState : ViewModel() {
    private val current = MutableStateFlow<AudioImportState>(AudioImportState.Idle)
    val state = current.asStateFlow()
    private val pendingShared = MutableStateFlow<SharedAudioInput?>(null)
    val shared = pendingShared.asStateFlow()
    private var job: Job? = null
    private var editor:ImportEditor?=null
    fun editor(context:Context,input:SharedAudioInput):ImportEditor {
        check(input==pendingShared.value)
        return editor?:StrategyRepository.get(context).importDefaults().let{defaults->
            ImportEditor(List(input.uris.size){defaults}).also{editor=it}
        }
    }

    fun offer(input: SharedAudioInput): Boolean = current.value==AudioImportState.Idle &&
        (pendingShared.value==input || pendingShared.compareAndSet(null,input))
    fun consume(input: SharedAudioInput): Boolean = pendingShared.compareAndSet(input, null).also{if(it)editor=null}

    fun savePending(out:Bundle){
        val input=pendingShared.value?:return
        out.putBoolean("import_waiting",true)
        val draft=editor
        val choices=JSONArray()
        for((i,uri) in input.uris.withIndex()){
            val row=JSONObject().put("uri",uri.toString())
            draft?.files?.get(i)?.let{file->row.put("main",file.main).put("secondary",JSONArray(file.secondary))
                .put("industries",JSONArray(file.industries)).put("keywords",JSONArray(file.keywords)).put("participants",JSONArray(file.participants))
                .put("projectIds",JSONArray(file.projectIds)).put("recordingType",file.recordingType)}
            choices.put(row)
        }
        val token=JSONObject().put("generation",input.generation).put("files",choices).put("index",draft?.index?.intValue?:0)
            .put("confirmation_id",draft?.confirmationId)
            .toString()
        // Oversized drafts remain in this ViewModel on rotation. Following process death ask for selection again.
        if(token.length<=24*1024)out.putString("import_draft",token)
    }

    fun restorePending(context:Context,saved:Bundle,generation:Long):Boolean {
        if(pendingShared.value!=null||!saved.getBoolean("import_waiting"))return true
        return runCatching{
            val token=JSONObject(saved.getString("import_draft")?:return false)
            if(token.getLong("generation")!=generation)return false
            val rows=token.getJSONArray("files")
            val files=(0 until rows.length()).map(rows::getJSONObject)
            val uris=files.map{Uri.parse(it.getString("uri"))}
            if(uris.isEmpty()||uris.any{it.scheme!="content" || context.checkUriPermission(it,Process.myPid(),Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED})return false
            val defaults=StrategyRepository.get(context).importDefaults()
            val confirmation=token.optString("confirmation_id").takeIf{it.isNotBlank()}?.also{require(UUID.fromString(it).toString()==it)}
            val restored=ImportEditor(files.map{row->if(!row.has("main")) defaults else FileRecognitionSettings(row.getString("main"),
                StrategyRepository.strings(row.getJSONArray("secondary")),StrategyRepository.strings(row.getJSONArray("industries")),
                StrategyRepository.strings(row.getJSONArray("keywords")),StrategyRepository.strings(row.optJSONArray("participants")).toSet(),
                StrategyRepository.strings(row.optJSONArray("projectIds")).toSet(),row.optString("recordingType","AUTO"))},confirmation?:UUID.randomUUID().toString())
            files.forEachIndexed { i,row -> if(row.has("main")) restored.matchedFiles.add(i) }
            restored.index.intValue=token.getInt("index").coerceIn(uris.indices)
            if(!offer(SharedAudioInput(uris,generation)))return false
            editor=restored
            true
        }.getOrDefault(false)
    }

    fun start(context: Context, input:SharedAudioInput, files:List<ImportFileChoice>): Boolean {
        if(files.isEmpty()||files.map{it.uri}!=input.uris||current.value!=AudioImportState.Idle||pendingShared.value!=input||job?.isActive==true)return false
        val draft=editor(context,input)
        if(draft.preparing.value)return false
        draft.preparing.value=true
        val generation=input.generation
        val app = context.applicationContext
        job = viewModelScope.launch {
            try {
                val strategies=withContext(Dispatchers.IO) {
                    val repo=StrategyRepository.get(app)
                    synchronized(repo){files.map{file->runCatching{repo.importedFileSnapshot(app,file.settings)}}}
                }
                if(editor!==draft||pendingShared.value!=input)return@launch
                val invalid=strategies.indexOfFirst{it.isFailure}
                if(invalid>=0){
                    draft.index.intValue=invalid
                    draft.problem.value=strategies[invalid].exceptionOrNull()?.message?.takeIf{message->message.any{it.code in 0x4e00..0x9fff}}
                        ?:"文件配置已变化，请关闭后重新导入"
                    return@launch
                }
                val batch=AudioImportBatch(generation,files.mapIndexed{i,file->
                    PendingImportFile(file.uri,AudioImportRepository.displayName(file.name),strategies[i].getOrThrow())
                },id=draft.confirmationId)
                withContext(NonCancellable){
                    withContext(Dispatchers.IO){AudioImportWork.submit(app,batch)}
                    consume(input)
                    current.value=AudioImportState.Notice("正在后台导入，可在「历史 → 筛选来源 → 导入任务」查看或取消")
                }
            }catch(cancelled:CancellationException){throw cancelled}
            catch(failure:Exception){
                if(editor===draft&&failure.message=="IMPORT_ALREADY_ACCEPTED"){
                    consume(input)
                    current.value=AudioImportState.Notice(importFailureNotice(failure))
                }else if(editor===draft)draft.problem.value="无法读取本次识别设置，请检查后重试"
                else current.value=AudioImportState.Notice(importFailureNotice(failure))
            }finally{draft.preparing.value=false}
        }
        return true
    }

    private var checkedRecovery=false
    private val ready=MutableStateFlow(false)
    val recoveryReady=ready.asStateFlow()
    fun resumeConfirmed(context:Context,generation:Long){
        if(checkedRecovery||job?.isActive==true)return
        checkedRecovery=true
        val app=context.applicationContext
        job=viewModelScope.launch{
            try{
                val draft=editor
                val input=pendingShared.value
                if(draft!=null&&input!=null&&withContext(Dispatchers.IO){AudioImportBatch.accepted(app,draft.confirmationId)}&&editor===draft)
                    consume(input)
                withContext(Dispatchers.IO){AudioImportWork.resume(app,generation)}
            }catch(cancelled:CancellationException){throw cancelled}
            catch(failure:Exception){current.value=AudioImportState.Notice(importFailureNotice(failure))}
            finally{ready.value=true}
        }
    }

    fun acknowledge(result: AudioImportState): Boolean = current.compareAndSet(result, AudioImportState.Idle)
}

