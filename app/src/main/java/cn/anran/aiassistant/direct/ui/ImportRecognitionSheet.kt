package cn.anran.aiassistant.direct.ui

import android.provider.OpenableColumns
import android.provider.MediaStore
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.SharedAudioInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable internal fun ImportRecognitionSheet(input:SharedAudioInput,editor:ImportEditor,dismiss:()->Unit,submit:(List<ImportFileChoice>)->Unit){
 val app=LocalContext.current.applicationContext
 val draft=editor.files
 val metadata=remember(input){mutableStateMapOf<Int,Triple<String,Long?,Long?>>()}
 val skipped=remember(input){mutableStateMapOf<Int,Boolean>()}
 var ready by remember(input){mutableStateOf(false)}
 LaunchedEffect(input){
  for((i,uri) in input.uris.withIndex()){
   val info=withContext(Dispatchers.IO){runCatching{
    app.contentResolver.query(uri,null,null,null,null)?.use{c->
     if(!c.moveToFirst())null else {
      val name=c.getColumnIndex(OpenableColumns.DISPLAY_NAME);val size=c.getColumnIndex(OpenableColumns.SIZE)
      val duration=c.getColumnIndex(MediaStore.MediaColumns.DURATION)
      Triple(if(name<0)"" else c.getString(name).orEmpty(),if(size<0||c.isNull(size))null else c.getLong(size),
       if(duration<0||c.isNull(duration))null else c.getLong(duration))
     }
    }
   }.getOrNull()}
   if(info!=null)metadata[i]=info
   if(i !in editor.matchedFiles){
    val file=info?.first?.takeIf{it.isNotBlank()}?:uri.lastPathSegment.orEmpty()
    val match=withContext(Dispatchers.IO){runCatching{cn.anran.aiassistant.direct.domain.ImportPeople.preselect(app,file)}.getOrNull()}
    if(match!=null&&editor.matchedFiles.add(i)){
     if(match.first.isNotEmpty())draft[i]=draft[i].copy(participants=match.first)
     skipped[i]=match.second
    }
   }
  }
  ready=true
 }
 fun name(i:Int)=metadata[i]?.first?.takeIf{it.isNotBlank()} ?: input.uris[i].lastPathSegment?.substringAfterLast('/')?.takeIf{it.isNotBlank()} ?: "文件 ${i+1}"
 var index by editor.index
 val problem by editor.problem
 val choice=draft[index]
 ModalBottomSheet(onDismissRequest={if(!editor.preparing.value){dismiss()}},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)){
  BoxWithConstraints(Modifier.fillMaxWidth().imePadding()){
  Column(Modifier.fillMaxWidth().heightIn(max=maxHeight*.9f).padding(start=20.dp,end=20.dp,bottom=12.dp)){
   Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
    Text("导入音频",Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall)
    IconButton(enabled=!editor.preparing.value,onClick={dismiss()}){Icon(Icons.Outlined.Close,"取消导入")}
   }
   if(editor.preparing.value){
    Text("正在核对本次文件设置")
    if(!LocalReducedMotion.current)LinearProgressIndicator(Modifier.fillMaxWidth())
   }else{
    if(input.uris.size>1)Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
     input.uris.indices.forEach{i->FilterChip(selected=index==i,onClick={index=i},label={Text("文件 ${i+1}")})}
    }
    Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())){
     Row(Modifier.fillMaxWidth().padding(vertical=12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
     Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.secondaryContainer,MaterialTheme.shapes.medium),contentAlignment=Alignment.Center){
      Icon(Icons.Outlined.GraphicEq,null,tint=MaterialTheme.colorScheme.onSecondaryContainer)
     }
     Column(Modifier.weight(1f)){
     Text(name(index),style=MaterialTheme.typography.titleMedium)
     metadata[index]?.let{(_,size,duration)->
      val details=listOfNotNull(size?.takeIf{it>=0}?.let{android.text.format.Formatter.formatShortFileSize(app,it)},
       duration?.takeIf{it>0}?.let{android.text.format.DateUtils.formatElapsedTime(it/1000)})
      if(details.isNotEmpty())Text(details.joinToString(" · "),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     }
     }}
     if(skipped[index]==true)Text("文件名中有人物暂未加入，请核对声纹和名单。",style=MaterialTheme.typography.bodySmall)
     ParticipantPicker(choice.participants,showAll=true){editor.matchedFiles.add(index);skipped.remove(index);draft[index]=choice.copy(participants=it)}
     if(draft.size>1)TextButton(onClick={editor.matchedFiles.addAll(draft.indices);skipped.clear();draft.indices.forEach{i->draft[i]=draft[i].copy(participants=choice.participants)}}){Text("将识别人员应用到全部文件")}
     HorizontalDivider()
     ProjectField(choice.projectIds){ids->draft[index]=draft[index].copy(projectIds=ids)}
     Text("录音类型",style=MaterialTheme.typography.titleSmall)
     FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)){
      for((id,title) in listOf("AUTO" to "自动","CALL" to "双人通话","MEETING" to "多人现场 / 会议")){
       FilterChip(choice.recordingType==id,{draft[index]=draft[index].copy(recordingType=id)},label={Text(title)})
      }
     }
    }
    if(problem.isNotBlank())Text(problem,color=MaterialTheme.colorScheme.error)
    Button(enabled=ready,onClick={submit(input.uris.mapIndexed{i,uri->ImportFileChoice(uri,name(i),draft[i].forFile(name(i)))})},
     modifier=Modifier.fillMaxWidth().padding(top=12.dp).heightIn(min=48.dp),shape=MaterialTheme.shapes.medium){Text(if(input.uris.size==1)"导入音频" else "导入音频（${input.uris.size} 份）")}
   }
  }}
 }
}
