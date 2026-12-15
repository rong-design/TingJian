package cn.anran.aiassistant.direct.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.cloud.CloudJobs
import kotlinx.coroutines.*

@Composable internal fun NumberedImportRetry(recordings:List<String>,generation:Long){
 val c=LocalContext.current;val scope=rememberCoroutineScope()
 val jobs by remember(c,recordings){LocalStore.get(c).speech().jobsFor(recordings)}.collectAsState(initial=emptyList())
 jobs.filter{it.generation==generation&&it.errorCode.orEmpty().startsWith("FILE_ROSTER_REJECTED_")}.forEach{job->
  Text("云端未接受识别名单，可使用发言人编号继续，稍后再改名。")
  var submitting by remember(job.id){mutableStateOf(false)}
  var failure by remember(job.id){mutableStateOf(false)}
  val ready=CloudJobs.canUseNumbers(job)
  TextButton(enabled=ready&&!submitting,onClick={
   if(!submitting){
    submitting=true;failure=false
    scope.launch{
     try{withContext(Dispatchers.IO){CloudJobs.useNumbers(c,job)}}
     catch(cancel:CancellationException){throw cancel}
     catch(_:Exception){failure=true}
     finally{submitting=false}
    }
   }
  }){Text(if(submitting)"正在提交" else "使用发言人编号继续")}
  if(ready&&job.cleanupState=="REUSE_HELD"){
   Text("10 分钟内可尝试复用临时音频。过期后将安排清理，继续时需要重新上传。")
   TextButton(enabled=!submitting,onClick={
    if(!submitting){
     submitting=true;failure=false
     scope.launch{
      try{withContext(Dispatchers.IO){CloudJobs.abandonReuse(c,job)}}
      catch(cancel:CancellationException){throw cancel}
      catch(_:Exception){failure=true}
      finally{submitting=false}
     }
    }
   }){Text("放弃复用并清理")}
  }
  if(!ready)Text("等待上一份云任务完成清理后可重试。")
  if(failure)Text("操作未完成，请检查网络、授权和当前任务状态后重试。")
 }
}
