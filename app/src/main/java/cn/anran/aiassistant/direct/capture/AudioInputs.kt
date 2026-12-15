package cn.anran.aiassistant.direct.capture

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

object AudioInputs {
 fun endpoint(device:AudioDeviceInfo)=InputEndpoint(device.id,device.type,device.productName?.toString().orEmpty(),if(Build.VERSION.SDK_INT>=28)runCatching{device.address}.getOrDefault("") else "",device.isSource)
 fun devices(manager:AudioManager):List<AudioDeviceInfo> = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
 fun choices(manager:AudioManager)=InputPolicy.choices(devices(manager).map(::endpoint))
 fun resolve(manager:AudioManager,key:String):AudioDeviceInfo? {
  require(key!=InputPolicy.SYSTEM)
  val matches=devices(manager).filter{InputPolicy.key(endpoint(it))==key}.sortedBy{it.id}
  return matches.firstOrNull()
 }
}
