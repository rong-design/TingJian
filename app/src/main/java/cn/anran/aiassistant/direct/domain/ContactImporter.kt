package cn.anran.aiassistant.direct.domain

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.CommonDataKinds.Phone

data class ContactSelection(val name:String,val phone:String)
class ContactAlreadyImported:IllegalArgumentException("相同姓名和电话的档案已存在，请在人物列表中查看")

object ContactImporter {
 fun picker(withPhone:Boolean)=Intent(Intent.ACTION_PICK).setType(if(withPhone)Phone.CONTENT_TYPE else Contacts.CONTENT_TYPE)

 fun read(resolver:ContentResolver,uri:Uri,withPhone:Boolean):ContactSelection {
  require(uri.scheme==ContentResolver.SCHEME_CONTENT&&uri.authority==ContactsContract.AUTHORITY)
  val projection=if(withPhone)arrayOf(Phone.DISPLAY_NAME,Phone.NUMBER)else arrayOf(Contacts.DISPLAY_NAME)
  val selected=resolver.query(uri,projection,null,null,null)?.use{cursor->
   require(cursor.moveToFirst())
   val name=cursor.getString(0).orEmpty()
   val phone=if(withPhone)cursor.getString(1).orEmpty()else ""
   require(!cursor.moveToNext())
   ContactSelection(name.trim(),phone.trim())
  }?:error("未读取到选择的联系人")
  if(withPhone)require(selected.phone.isNotBlank())else require(selected.name.isNotBlank())
  return selected
 }

 fun phoneKey(phone:String)=phone.filterNot{it.isWhitespace()||it in "()-"}
}
