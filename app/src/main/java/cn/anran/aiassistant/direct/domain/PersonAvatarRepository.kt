package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonAvatar
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.platform.PersonAvatarImages

object PersonAvatarRepository {
 fun save(context:Context,person:Person,expected:PersonAvatar?,next:String?,generation:Long)=OperationGate.shared{
  val store=LocalStore.get(context)
  if(next!=null)PersonAvatarImages.stored(next).recycle()
  store.runInTransaction{
   require(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){"本机资料已发生变化"}
   val current=store.voices().person(person.id)
   require(current!=null&&!current.deleted&&current.mergedInto==null&&current.revision==person.revision){"人物已变化，请重新打开"}
   val dao=store.personAvatars()
   require(dao.get(person.id)==expected){"头像已变化，请重新核对"}
   if(next==null)dao.remove(listOf(person.id))else dao.put(PersonAvatar(person.id,next))
  }
 }
}
