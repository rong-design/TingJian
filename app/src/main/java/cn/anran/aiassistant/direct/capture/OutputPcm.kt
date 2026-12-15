package cn.anran.aiassistant.direct.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class OutputPcm(val rate:Int,val channels:Int,val bytes:ByteArray){
 val frameBytes get()=channels*2
 val frames get()=bytes.size/frameBytes
 init{require(rate in 8000..48000&&channels in 1..2&&bytes.isNotEmpty()&&bytes.size%(channels*2)==0);require(bytes.size.toLong()<=rate*channels*2*6L)}
}
object OutputPcmCodec {
 fun wave(wav:ByteArray):OutputPcm {
  require(wav.size in 44..2*1024*1024);val buffer=ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
  fun tag(at:Int)=String(wav,at,4,Charsets.US_ASCII)
  require(tag(0)=="RIFF"&&tag(8)=="WAVE"&&buffer.getInt(4).toLong()+8==wav.size.toLong())
  var at=12;var rate:Int?=null;var channels:Int?=null;var data:ByteArray?=null
  while(at+8<=wav.size){val size=buffer.getInt(at+4);require(size>=0&&size<=wav.size-at-8);val payload=at+8
   when(tag(at)){
    "fmt "->{require(rate==null&&size>=16&&buffer.getShort(payload).toInt()==1&&buffer.getShort(payload+14).toInt()==16);channels=buffer.getShort(payload+2).toInt();rate=buffer.getInt(payload+4);require(channels in 1..2&&rate in 8000..48000);require(buffer.getShort(payload+12).toInt()==channels*2&&buffer.getInt(payload+8)==rate*channels*2)}
    "data"->{require(data==null);data=wav.copyOfRange(payload,payload+size)}
   };at=payload+size+(size%2);require(at<=wav.size)
  };require(at==wav.size);return OutputPcm(requireNotNull(rate),requireNotNull(channels),requireNotNull(data))
 }
}
