package cn.anran.aiassistant.direct.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy
import cn.anran.aiassistant.direct.domain.TaskCalendarPolicy.Resolution
import cn.anran.aiassistant.direct.platform.TaskCalendarSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun TaskCalendarReviews(){
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 val reviews by TaskCalendarSync.reviews.collectAsState()
 var opened by remember{mutableStateOf(false)}
 var reviewing by remember{mutableStateOf<TaskCalendarSync.Conflict?>(null)}
 var busy by remember{mutableStateOf(false)}
 var result by remember{mutableStateOf("")}
 LaunchedEffect(Unit){withContext(Dispatchers.IO){TaskCalendarSync.request(context)}}
 if(reviews.isNotEmpty())TextButton(onClick={opened=true}){Text("核对日历冲突（${reviews.size}）")}
 if(result.isNotBlank())Text(result,style=MaterialTheme.typography.bodySmall)
 if(opened&&reviewing==null)AlertDialog(onDismissRequest={opened=false},title={Text("待核对的日历任务")},text={FormBody{
  if(reviews.isEmpty())Text("当前没有待核对的日历任务")
  reviews.forEach{review->TextButton(onClick={reviewing=review;result=""}){Text(review.task.title)}}
 }},confirmButton={TextButton(onClick={opened=false}){Text("关闭")}})
 reviewing?.let{review->
  val local=TaskCalendarPolicy.fromTask(review.task)
  var choice by remember(review){mutableStateOf<Resolution?>(null)}
  var error by remember(review){mutableStateOf("")}
  val appLabel=when{local!=null->"采用听见中的版本";review.event!=null->"采用听见中的状态，移除日历日程";else->"保留听见中的状态"}
  AlertDialog(onDismissRequest={if(!busy)reviewing=null},title={Text("核对任务与日历")},text={FormBody{
   Text("听见中的任务",style=MaterialTheme.typography.titleSmall)
   Text(local?.let{"${it.title}\n${it.due}"}?:if(review.task.deleted)"任务已移除"else "${review.task.title}\n截止日未确认")
   Text("系统日历",style=MaterialTheme.typography.titleSmall)
   Text(review.remote?.let{"${it.title}\n${it.due}"}?:if(review.event==null)"原日程已移除或无法找到"else "${review.event.title.orEmpty()}\n这条日程无法直接转成带截止日的任务")
   if(review.event!=null&&review.remote==null&&local!=null)Text("采用听见中的版本会将其改回全天日程。",style=MaterialTheme.typography.bodySmall)
   if(review.event==null)RadioOption("重建关联的日程",choice==Resolution.USE_APP,enabled=!busy){choice=Resolution.USE_APP}
   else RadioOption(appLabel,choice==Resolution.USE_APP,enabled=!busy){choice=Resolution.USE_APP}
   if(review.remote!=null)RadioOption(if(review.task.deleted)"采用日历版本并恢复任务"else "采用日历版本",choice==Resolution.USE_CALENDAR,enabled=!busy){choice=Resolution.USE_CALENDAR}
   if(review.event==null)RadioOption("保留听见中的任务，停止同步这一项",choice==Resolution.KEEP_TASK_ONLY,enabled=!busy){choice=Resolution.KEEP_TASK_ONLY}
   if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
  }},confirmButton={TextButton(enabled=choice!=null&&!busy,onClick={
   val resolution=choice?:return@TextButton
   busy=true;error=""
   scope.launch{
    val saved=withContext(Dispatchers.IO){runCatching{TaskCalendarSync.resolve(context,review,resolution)}}
    busy=false
    if(saved.isSuccess){result="已处理日历冲突";reviewing=null;opened=false}
    else{error="保存未完成，请关闭并重新检查两边的最新内容";withContext(Dispatchers.IO){TaskCalendarSync.request(context,replaceRefresh=true)}}
   }
  }){Text("确认采用")}},dismissButton={TextButton(enabled=!busy,onClick={reviewing=null}){Text("稍后核对")}})
 }
}
