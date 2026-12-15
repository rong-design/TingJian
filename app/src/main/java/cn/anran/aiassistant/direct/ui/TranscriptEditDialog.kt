package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.fillMaxWidth
import cn.anran.aiassistant.direct.strategy.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.Utterance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class TranscriptEditRequest(val row: Utterance, val generation: Long)

@Composable
internal fun TranscriptEditDialog(request: TranscriptEditRequest, onDismiss: () -> Unit, notice:(String)->Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var draft by remember(request) { mutableStateOf(request.row.displayText) }
    var saving by remember(request) { mutableStateOf(false) }
    var saveFailed by remember(request) { mutableStateOf(false) }
    val term=remember(draft){correctionTerm(request.row.displayText,draft)}
    var include by remember(term){mutableStateOf(false)}
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("更正转写") },
        text = {
            FormBody {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it; saveFailed = false },
                    modifier = Modifier.fillMaxWidth(),
                    readOnly = saving,
                    label = { Text("转写文字") },
                    maxLines = 6,
                )
                if(term!=null)CheckOption("将「"+term+"」加入常用词",include,enabled=!saving){include=it}
                if (saveFailed) Text("保存失败，可能是原话已更新。请重新打开核对。", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && draft.isNotBlank() && draft.length <= 10000, onClick = {
                if (saving) return@TextButton
                val text = draft
                saving = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { DirectSpeech.get(context).edit(request.row, text, request.generation) }
                        if(include&&term!=null){
                            val added=withContext(Dispatchers.IO){runCatching{
                                val old=VocabularySources.book(context,request.generation,null)
                                val words=SessionVocabulary.add(old.words,term)
                                require(words.lastOrNull{LocalRuleEngine.normalize(it)==LocalRuleEngine.normalize(term)} !in old.disabled)
                                if(words!=old.words)VocabularySources.save(context,request.generation,null,old,old.copy(words=words))
                            }.isSuccess}
                            if(!added)notice("转写已保存，词语未启用，请在个人词库核对。")
                        }
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        saveFailed = true
                    } finally {
                        saving = false
                    }
                }
            }) { Text(if (saving) "保存中" else "保存") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}
