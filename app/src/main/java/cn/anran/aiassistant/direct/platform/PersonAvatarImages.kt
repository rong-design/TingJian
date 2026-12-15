package cn.anran.aiassistant.direct.platform

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import cn.anran.aiassistant.direct.domain.PersonAvatarPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

object PersonAvatarImages {
 private const val MAX_INPUT=24*1024*1024
 private const val TARGET_EDGE=1024

 fun imported(resolver:ContentResolver,uri:Uri):String{
  require(uri.scheme==ContentResolver.SCHEME_CONTENT){"请选择系统提供的图片"}
  val input=resolver.openInputStream(uri)?:error("图片无法读取")
  val bytes=input.use{stream->
   val output=ByteArrayOutputStream()
   val buffer=ByteArray(32*1024)
   while(true){
    val size=stream.read(buffer)
    if(size<0)break
    require(output.size()+size<=MAX_INPUT){"原图过大，请选择不超过 24 MB 的图片"}
    output.write(buffer,0,size)
   }
   output.toByteArray()
  }
  val source=if(Build.VERSION.SDK_INT>=28)decodeModern(bytes)else decodeLegacy(bytes)
  val edge=minOf(source.width,source.height)
  val left=(source.width-edge)/2
  val top=(source.height-edge)/2
  val size=PersonAvatarPolicy.SIZE
  val avatar=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
  try{
   Canvas(avatar).apply{
    drawColor(Color.WHITE)
    drawBitmap(source,Rect(left,top,left+edge,top+edge),RectF(0f,0f,size.toFloat(),size.toFloat()),Paint(Paint.FILTER_BITMAP_FLAG))
   }
   for(quality in listOf(90,80)){
    val file=ByteArrayOutputStream()
    check(avatar.compress(Bitmap.CompressFormat.JPEG,quality,file))
    if(file.size()<=PersonAvatarPolicy.MAX_BYTES)return PersonAvatarPolicy.encode(file.toByteArray())
   }
   error("头像无法缩小，请选择其他图片")
  }finally{avatar.recycle();source.recycle()}
 }

 @androidx.annotation.RequiresApi(28)
 private fun decodeModern(bytes:ByteArray):Bitmap=ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))){decoder,info,_->
  val width=info.size.width
  val height=info.size.height
  checkDimensions(width,height)
  val scale=minOf(1.0,TARGET_EDGE.toDouble()/maxOf(width,height))
  decoder.setTargetSize((width*scale).roundToInt().coerceAtLeast(1),(height*scale).roundToInt().coerceAtLeast(1))
  decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
 }

 private fun decodeLegacy(bytes:ByteArray):Bitmap{
  val options=BitmapFactory.Options().apply{inJustDecodeBounds=true}
  BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)
  checkDimensions(options.outWidth,options.outHeight)
  options.inJustDecodeBounds=false
  var sample=1
  while(maxOf(options.outWidth,options.outHeight)/sample>TARGET_EDGE)sample*=2
  options.inSampleSize=sample
  val image=BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)?:error("无法解码此图片")
  val orientation=runCatching{ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION,1)}.getOrDefault(1)
  val transform=Matrix()
  when(orientation){
   2->transform.setScale(-1f,1f)
   3->transform.setRotate(180f)
   4->transform.setScale(1f,-1f)
   5->{transform.setRotate(90f);transform.postScale(-1f,1f)}
   6->transform.setRotate(90f)
   7->{transform.setRotate(-90f);transform.postScale(-1f,1f)}
   8->transform.setRotate(-90f)
  }
  if(transform.isIdentity)return image
  return Bitmap.createBitmap(image,0,0,image.width,image.height,transform,true).also{if(it!==image)image.recycle()}
 }

 private fun checkDimensions(width:Int,height:Int){
  require(width in 1..32768&&height in 1..32768&&width.toLong()*height<=120_000_000){"不支持此图片的尺寸或格式"}
 }

 fun stored(encoded:String,sample:Int=1):Bitmap{
  val bytes=PersonAvatarPolicy.decode(encoded)
  val options=BitmapFactory.Options().apply{inSampleSize=sample}
  return BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)?:error("头像无法解码")
 }
}
