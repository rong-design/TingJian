package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.PersonBirthday
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.platform.BirthdayNotifications
import cn.anran.aiassistant.direct.platform.BirthdayCalendarSync
import cn.anran.aiassistant.direct.platform.ChineseBirthdayCalendar
import java.time.LocalDate

object PersonBirthdayRepository {
 fun save(context:Context,personId:String,personRevision:Int,expected:PersonBirthday?,next:PersonBirthday?,generation:Long)=OperationGate.shared{
  require(next==null||next.personId==personId)
  require(BirthdayPolicy.allowsUserEdit(expected,next)){"当前只录入公历生日。已有农历生日可调整提醒或清除"}
  val birth=next?.let{BirthdayPolicy.verifiedBirthDate(it,LocalDate.now(),ChineseBirthdayCalendar::exactDate)}
  val store=LocalStore.get(context)
  store.runInTransaction{
   require(context.getSharedPreferences("settings",0).getLong("generation",0)==generation){"数据空间已变化，请重新打开人物页"}
   val person=store.voices().person(personId)
   require(person!=null&&!person.deleted&&person.mergedInto==null&&person.revision==personRevision){"人物档案已变化，请重新打开"}
   val details=store.personDetails().get(personId)
   val dao=store.personBirthdays()
   val current=dao.get(personId)?:BirthdayPolicy.legacy(personId,details?.birthDate)
   require(current==expected){"生日资料已变化，请重新打开"}
   require(birth==null||details?.observedOn==null||!LocalDate.parse(details.observedOn).isBefore(birth)){"生日不能晚于已保存的年龄观察日期"}
   if(next==null)dao.remove(listOf(personId))else dao.put(next)
   if(details?.birthDate!=null&&PersonDetailsPolicy.empty(details.copy(birthDate=null)))store.personDetails().remove(listOf(personId))
   else store.personDetails().clearLegacyBirthday(personId)
  }
  BirthdayNotifications.schedule(context,replaceRefresh=true)
  BirthdayCalendarSync.request(context,replaceRefresh=true)
 }
}
