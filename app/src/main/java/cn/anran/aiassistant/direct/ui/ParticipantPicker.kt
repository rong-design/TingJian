package cn.anran.aiassistant.direct.ui


import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.personChoiceLabel
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import cn.anran.aiassistant.direct.identity.SessionParticipants

@Composable internal fun LiveParticipantPicker(logical:String?,compact:Boolean=false,inSheet:Boolean=false){
 val context=LocalContext.current
 val settings=remember(context){context.getSharedPreferences("settings",0)}
 var extras by remember(context,logical){mutableStateOf(SessionParticipants.extras(context,logical))}
 var generation by remember(context,logical){mutableLongStateOf(settings.getLong("generation",0))}
 DisposableEffect(settings,logical){
  fun refresh(){
   generation=settings.getLong("generation",0)
   extras=SessionParticipants.extras(context,logical)
  }
  val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,changed->
   if(SessionParticipants.affectsSelection(context,logical,changed))refresh()
  }
  settings.registerOnSharedPreferenceChangeListener(listener)
  refresh()
  onDispose{settings.unregisterOnSharedPreferenceChangeListener(listener)}
 }
 key(logical,generation){
  val shown=extras
  ParticipantPicker(shown,showAll=true,compact=compact,inSheet=inSheet){ids->
   val capture=CaptureStatus.state.value
   if((capture.logicalId?:capture.pausedEndLogical)==logical && settings.getLong("generation",0)==generation){
    extras=SessionParticipants.applySelection(context,logical,shown,ids)
    DirectSpeech.get(context).participantsChanged(logical)
   }
  }
 }
}

internal fun participantLabel(me: Person?, others:List<Person>, available:List<Person>):String =
 "识别人员："+(listOf(if(me==null)"未设我" else "我")+others.map{personChoiceLabel(it,available)}).joinToString("、")

@Composable internal fun ParticipantPicker(extras:Set<String>,showAll:Boolean=false,compact:Boolean=false,inSheet:Boolean=false,save:(Set<String>)->Unit){
 val context=LocalContext.current
 val people by remember(context){LocalStore.get(context).voices().people()}.collectAsStateWithLifecycle(initialValue=null)
 val self=rememberSelfContact()
 var open by remember{mutableStateOf(false)}
 if(people==null){
  TextButton(onClick={},enabled=false){ Text(if(compact)"识别人员" else "正在读取识别人员…") }
  return
 }
 val profiles=people.orEmpty().filter{!it.deleted&&it.mergedInto==null}
 val me=profiles.find{it.id==self}
 val available=profiles.filter{it.id!=self&&it.revokedAt==null}
 val others=available.filter{it.id in extras}
 if(compact) ConversationChoice(true,others.joinToString("、"){personChoiceLabel(it,available)}){open=true}
 else if(inSheet)SettingRow("识别人员",participantLabel(me,others,available).substringAfter("："),JournalIcons["Users"]){open=true}
 else TextButton(onClick={open=true}){
  if(showAll) Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.CenterStart){
   Text(participantLabel(me,others,available))
  } else Text("识别人员 · "+(me?.let{"我（${it.name}）"}?:"未设我")+if(others.isEmpty())"" else " 及其他 ${others.size} 人")
 }
 if(open)PersonGridDialog(available,extras,onDismiss={open=false},onConfirm={ids->save(ids);open=false},
  multiple=true,title="识别人员",allowEmpty=true,fixedSelf=me!=null,
  hint=if(me==null)"请在人物资料中设为我。" else "")
}
