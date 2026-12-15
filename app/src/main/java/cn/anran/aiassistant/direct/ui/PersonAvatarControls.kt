package cn.anran.aiassistant.direct.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonAvatar
import cn.anran.aiassistant.direct.domain.PersonAvatarRepository
import cn.anran.aiassistant.direct.platform.PersonAvatarImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun PersonAvatarBadge(person:Person,loadAvatar:Boolean=true,size:Dp=44.dp){
 val context=LocalContext.current
 val encoded=if(loadAvatar){
  val stream=remember(person.id){LocalStore.get(context).personAvatars().observe(person.id)}
  stream.collectAsStateWithLifecycle(initialValue=null).value?.jpegBase64
 }else null
 val sample=if(size>=64.dp)2 else 4
 var bitmap by remember(encoded,sample){mutableStateOf<Bitmap?>(null)}
 if(encoded!=null)LaunchedEffect(encoded,sample){bitmap=withContext(Dispatchers.Default){runCatching{PersonAvatarImages.stored(encoded,sample)}.getOrNull()}}
 val palette=MaterialTheme.colorScheme
 Surface(shape=CircleShape,color=palette.primaryContainer,contentColor=palette.onPrimaryContainer,modifier=Modifier.size(size).clearAndSetSemantics{}){
  val image=bitmap
  if(image==null)Box(contentAlignment=Alignment.Center){
   Text(avatarInitial(person.name),maxLines=1,style=if(size>=64.dp)MaterialTheme.typography.headlineMedium.copy(fontSize=28.sp) else MaterialTheme.typography.titleMedium)
  }else Image(image.asImageBitmap(),contentDescription=null,contentScale=ContentScale.Crop)
 }
}

@Composable internal fun PersonAvatarControls(person:Person,generation:Long,pageBusy:Boolean){
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 val source=remember(person.id){LocalStore.get(context).personAvatars().observe(person.id)}
 val stored by source.collectAsState(initial=null)
 var expected by remember{mutableStateOf<PersonAvatar?>(null)}
 var version by remember{mutableStateOf<Person?>(null)}
 var loading by remember{mutableStateOf(false)}
 var draft by remember{mutableStateOf<Pair<String,Bitmap>?>(null)}
 var removing by remember{mutableStateOf(false)}
 var message by remember{mutableStateOf("")}
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()){uri->
  if(uri!=null&&version!=null){
   loading=true
   scope.launch{
    val result=withContext(Dispatchers.IO){runCatching{
     val jpeg=PersonAvatarImages.imported(context.contentResolver,uri)
     jpeg to PersonAvatarImages.stored(jpeg)
    }}
    draft=result.getOrNull()
    message=if(result.isSuccess)""else "无法读取图片，请选择不超过 24 MB 的其他照片"
    loading=false
   }
  }
 }
 fun save(value:String?){
  val opened=version?:return
  loading=true
  scope.launch{
   val result=withContext(Dispatchers.IO){runCatching{PersonAvatarRepository.save(context,opened,expected,value,generation)}}
   message=when{result.isFailure->"未保存，请重新打开人物档案后核对";value==null->"头像已移除";else->"头像已保存"}
   draft=null;removing=false;loading=false
  }
 }
 ActionRow{
  TextButton(enabled=!loading&&!pageBusy,onClick={
   expected=stored;version=person;message=""
   runCatching{picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))}
    .onFailure{message="无法打开照片选择器"}
  }){Text(if(stored==null)"选择头像"else "更换头像")}
  if(stored!=null)TextButton(enabled=!loading&&!pageBusy,onClick={expected=stored;version=person;removing=true;message=""}){Text("移除头像")}
 }
 if(loading)Text("正在处理头像",style=MaterialTheme.typography.bodySmall)
 else if(message.isNotBlank())Text(message,style=MaterialTheme.typography.bodySmall)
 draft?.let{(encoded,image)->AlertDialog(onDismissRequest={if(!loading)draft=null},title={Text("核对头像")},text={FormBody{
  Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){Image(image.asImageBitmap(),contentDescription="中心裁剪的头像预览",modifier=Modifier.size(144.dp).clip(CircleShape),contentScale=ContentScale.Crop)}
  Text("保存此头像会随本机资料纳入加密备份。")
 }},confirmButton={TextButton(enabled=!loading,onClick={save(encoded)}){Text("保存头像")}},dismissButton={TextButton(enabled=!loading,onClick={draft=null}){Text("取消")}})}
 if(removing)AlertDialog(onDismissRequest={if(!loading)removing=false},title={Text("移除头像")},text={DialogText("移除头像后，人物列表会显示姓名首字。")},
  confirmButton={TextButton(enabled=!loading,onClick={save(null)}){Text("移除头像")}},dismissButton={TextButton(enabled=!loading,onClick={removing=false}){Text("取消")}})
}
