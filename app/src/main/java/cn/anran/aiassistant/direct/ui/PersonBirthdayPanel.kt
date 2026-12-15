package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonBirthday
import cn.anran.aiassistant.direct.domain.BirthdayPolicy
import cn.anran.aiassistant.direct.domain.PersonBirthdayRepository
import cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

@Composable internal fun BirthdayNotices(people:List<Person>,onPerson:(String)->Unit){
 val context=LocalContext.current
 val dates=remember{
  val store=LocalStore.get(context)
  combine(store.personBirthdays().active(),store.personDetails().activeLegacyBirthdays()){current,legacy->
   current+legacy.mapNotNull{BirthdayPolicy.legacy(it.personId,it.birthDate)}
  }.flowOn(Dispatchers.Default)
 }
 val records by dates.collectAsState(initial=emptyList())
 val today by produceState(LocalDate.now()){
  while(true){delay(60_000);value=LocalDate.now()}
 }
 var notices by remember{mutableStateOf(emptyList<Pair<String,LocalDate>>())}
 LaunchedEffect(records,today){
  notices=withContext(Dispatchers.Default){
   records.flatMap{birthday->BirthdayPolicy.matchingDates(birthday,today,ChineseBirthdayCalendar::exactDate).map{birthday.personId to it}}
    .sortedBy{it.second}
  }
 }
 if(notices.isNotEmpty()){
  Text("生日提醒",style=MaterialTheme.typography.titleSmall,modifier=Modifier.padding(top=8.dp))
  val names=people.filter{!it.deleted&&it.mergedInto==null}.associateBy{it.id}
  for((id,date) in notices){
   val person=names[id]?:continue
   key(id,date){Text("${person.name} · ${if(date==today)"今天生日"else "${date.monthValue} 月 ${date.dayOfMonth} 日生日"}",
    modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button,onClickLabel="查看${person.name}的档案"){onPerson(id)}.padding(vertical=12.dp))}
  }
  HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
 }
}

@Composable internal fun PersonBirthdayPanel(person:Person,generation:Long,pageBusy:Boolean){
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 val birthdays=remember(person.id){
  val store=LocalStore.get(context)
  combine(store.personBirthdays().observe(person.id),store.personDetails().observe(person.id)){current,details->
   listOfNotNull(current?:BirthdayPolicy.legacy(person.id,details?.birthDate))
  }
 }
 val loaded by birthdays.collectAsState(initial=null)
 val current=loaded?.singleOrNull()
 var editing by remember{mutableStateOf(false)}
 var removing by remember{mutableStateOf(false)}
 var snapshot by remember{mutableStateOf<PersonBirthday?>(null)}
 var personVersion by remember{mutableIntStateOf(person.revision)}
 var busy by remember{mutableStateOf(false)}
 var saved by remember{mutableStateOf("")}
 var error by remember{mutableStateOf("")}
 fun save(next:PersonBirthday?){
  error=""
  busy=true
  scope.launch{
   val result=withContext(Dispatchers.IO){runCatching{PersonBirthdayRepository.save(context,person.id,personVersion,snapshot,next,generation)}}
   if(result.isSuccess){editing=false;removing=false;saved=if(next==null)"生日已清除"else "生日和提醒设置已保存"}
   else error=(result.exceptionOrNull() as? IllegalArgumentException)?.message?:"保存未完成，请关闭后重新打开"
   busy=false
  }
 }
 val summary=if(current!=null){
  val label=if(current.calendar=="LUNAR")"农历"else "公历"
  val year=current.year?.let{"$it 年 "}.orEmpty()
  val month=if(current.leapMonth)"闰${current.month}"else current.month.toString()
  val age=BirthdayPolicy.ageOn(current,LocalDate.now(),ChineseBirthdayCalendar::exactDate)?.let{"周岁 $it"}
  val offsets=listOfNotNull(current.remindBeforeDays?.let{"提前 $it 天"},"当天".takeIf{current.remindOnDay})
  listOfNotNull("$label $year$month 月 ${current.day} 日",age,offsets.joinToString(" · ").ifBlank{"应用内生日提醒已关闭"}).joinToString("\n")
 }else if(loaded==null)"正在读取生日" else "添加生日与提醒"
 SettingsEntry("生日",summary,summaryLines=Int.MAX_VALUE,onClick=if(loaded==null||busy||pageBusy)null else ({
  snapshot=current;personVersion=person.revision;saved="";error="";editing=true
 }))
 if(saved.isNotBlank())Text(saved,style=MaterialTheme.typography.bodySmall)
 if(editing)BirthdayEditor(person.id,snapshot,busy,error,onDismiss={editing=false},onRemove={editing=false;removing=true},onSave=::save)
 if(removing)AlertDialog(onDismissRequest={if(!busy)removing=false},title={Text("清除生日")},text={FormBody{
  Text("清除生日及对应提醒设置。年龄观察记录会保留。")
  if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)
 }},confirmButton={TextButton(enabled=!busy,onClick={save(null)}){Text("清除生日")}},dismissButton={TextButton(enabled=!busy,onClick={removing=false}){Text("取消")}})
}

@Composable private fun BirthdayEditor(id:String,original:PersonBirthday?,busy:Boolean,error:String,onDismiss:()->Unit,onRemove:()->Unit,onSave:(PersonBirthday)->Unit){
 val dateReadOnly=BirthdayPolicy.dateReadOnly(original)
 var lunar by remember{mutableStateOf(original?.calendar=="LUNAR")}
 var leap by remember{mutableStateOf(original?.leapMonth==true)}
 var year by remember{mutableStateOf(original?.year?.toString().orEmpty())}
 var month by remember{mutableStateOf(original?.month?.toString().orEmpty())}
 var day by remember{mutableStateOf(original?.day?.toString().orEmpty())}
 var onDay by remember{mutableStateOf(original?.remindOnDay?:true)}
 val app=LocalContext.current.applicationContext
 val defaultDays=remember(id,original){if(original==null)cn.anran.aiassistant.direct.platform.BirthdayNotifications.advance(app) else original.remindBeforeDays?:0}
 var advance by remember{mutableStateOf(defaultDays>0)}
 var before by remember{mutableStateOf(defaultDays.coerceAtLeast(1).toString())}
 val hasDate=month.isNotBlank()&&day.isNotBlank()
 val parsed=remember(lunar,leap,year,month,day,onDay,advance,before){
  if(!hasDate)null else runCatching{
   val date=PersonBirthday(id,if(lunar)"LUNAR"else "SOLAR",year.takeIf{it.isNotBlank()}?.toInt(),month.toInt(),day.toInt(),lunar&&leap,
    if(advance)before.toIntOrNull()?:throw IllegalArgumentException("请填写提前提醒天数")else null,onDay)
   BirthdayPolicy.verifiedBirthDate(date,LocalDate.now(),ChineseBirthdayCalendar::exactDate)
   date
  }
 }
 val data=parsed?.getOrNull()
 val status=error.ifBlank{parsed?.exceptionOrNull()?.message.orEmpty()}
 AlertDialog(onDismissRequest={if(!busy)onDismiss()},title={Text(if(dateReadOnly)"生日提醒" else "生日与提醒")},text={FormBody{
  if(BirthdayPolicy.LUNAR_ENTRY_ENABLED){
   RadioOption("公历",selected=!lunar,enabled=!busy){lunar=false;leap=false}
   RadioOption("农历",selected=lunar,enabled=!busy){lunar=true}
  }
  if(dateReadOnly){
   Text("这里可以调整已有农历生日的提醒。")
  }else if(lunar){
   BirthdayNumber("出生年份（选填）",year,4,!busy){year=it}
   BirthdayNumber("农历月份",month,2,!busy){month=it}
   BirthdayNumber("农历日期",day,2,!busy){day=it}
   CheckOption("闰月",checked=leap,enabled=!busy,onCheckedChange={leap=it})
  }else{
   val selection=if(hasDate) runCatching {
    val birthYear=year.takeIf{it.isNotBlank()}?.toInt()
    val selected=LocalDate.of(birthYear?:2000,month.toInt(),day.toInt())
    DateChoice(birthYear,selected.monthValue,selected.dayOfMonth)
   }.getOrNull() else null
   ChoiceDateField("公历生日", selection, { date ->
    year=date?.year?.toString().orEmpty()
    month=date?.month?.toString().orEmpty()
    day=date?.day?.toString().orEmpty()
   }, enabled=!busy, unknownYear=true, latest=LocalDate.now(), showClear=false)
  }
  Text("应用内提醒",style=MaterialTheme.typography.titleSmall)
  CheckOption("生日当天",checked=onDay,enabled=!busy,onCheckedChange={onDay=it})
  CheckOption("提前提醒",checked=advance,enabled=!busy,onCheckedChange={advance=it})
  if(advance)BirthdayNumber("提前天数",before,3,!busy){before=it}
  Text("提醒显示在人物列表。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  if(status.isNotBlank())Text(status,color=MaterialTheme.colorScheme.error)
  if(original!=null)TextButton(enabled=!busy,onClick=onRemove){Text("清除生日",color=MaterialTheme.colorScheme.error)}
 }},confirmButton={TextButton(enabled=!busy&&data!=null,onClick={data?.let(onSave)}){Text("保存")}},dismissButton={TextButton(enabled=!busy,onClick=onDismiss){Text("取消")}})
}

@Composable private fun BirthdayNumber(label:String,value:String,digits:Int,enabled:Boolean,onChange:(String)->Unit){
 OutlinedTextField(value,{next->if(next.length<=digits&&next.all{it in '0'..'9'})onChange(next)},label={Text(label)},
  singleLine=true,enabled=enabled,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth())
}
