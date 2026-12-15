package cn.anran.aiassistant.direct.domain

import java.util.Base64

object PersonAvatarPolicy {
 const val SIZE=256
 const val MAX_BYTES=96*1024
 private const val MAX_BASE64=MAX_BYTES/3*4

 fun encode(bytes:ByteArray):String{
  verifyJpeg(bytes)
  return Base64.getEncoder().encodeToString(bytes)
 }

 fun decode(encoded:String):ByteArray{
  require(encoded.length in 1..MAX_BASE64){"头像超过大小限制"}
  val bytes=Base64.getDecoder().decode(encoded)
  require(Base64.getEncoder().encodeToString(bytes)==encoded){"头像编码无效"}
  verifyJpeg(bytes)
  return bytes
 }

 private fun verifyJpeg(bytes:ByteArray){
  require(bytes.size in 16..MAX_BYTES){"头像大小无效"}
  fun at(index:Int)=bytes[index].toInt() and 0xff
  fun word(index:Int)=(at(index) shl 8) or at(index+1)
  require(word(0)==0xffd8&&word(bytes.size-2)==0xffd9){"头像图片无效"}
  var offset=2
  var foundSize=false
  while(offset+3<bytes.size-2){
   require(at(offset)==0xff){"头像图片头无效"}
   val marker=at(offset+1)
   val length=word(offset+2)
   require(length>=2&&offset+2+length<=bytes.size-2){"头像段长度无效"}
   require(marker!=0xe1&&marker!=0xed&&marker!=0xfe){"头像含有未清除的元数据"}
   if(marker in setOf(0xc0,0xc1,0xc2)){
    require(!foundSize&&length>=8&&word(offset+5)==SIZE&&word(offset+7)==SIZE){"头像尺寸无效"}
    foundSize=true
   }
   if(marker==0xda){
    require(foundSize){"头像尺寸缺失"}
    var scan=offset+2+length
    require(scan<bytes.size-2){"头像图像数据缺失"}
    while(scan<bytes.size-2){
     if(at(scan++)==0xff){
      require(scan<bytes.size-2){"头像图像数据不完整"}
      val flag=at(scan++)
      require(flag==0||flag in 0xd0..0xd7){"头像含额外扫描或元数据"}
     }
    }
    return
   }
   offset+=2+length
  }
  error("头像图片不完整")
 }
}
