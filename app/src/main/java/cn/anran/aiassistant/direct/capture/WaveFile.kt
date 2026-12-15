package cn.anran.aiassistant.direct.capture

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

object WaveHeader {
 const val RATE=16000
 const val MAX_DATA=512L*1024L*1024L
 fun bytes(dataBytes: Long): ByteArray {
  require(dataBytes>=0 && dataBytes<=MAX_DATA && dataBytes%2==0L)
  return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
   put("RIFF".toByteArray(Charsets.US_ASCII));putInt((36+dataBytes).toInt());put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
   putInt(16);putShort(1);putShort(1);putInt(RATE);putInt(RATE*2);putShort(2);putShort(16)
   put("data".toByteArray(Charsets.US_ASCII));putInt(dataBytes.toInt())
  }.array()
 }
}
class WaveFile internal constructor(private val temporary: File, internal val auditionInput: SampleAuditionInput?,
 private val periodicCheckpoint:Boolean=true,private val importedDigest:java.security.MessageDigest?=null) : java.io.Closeable {
 constructor(temporary: File):this(temporary,null)
 private val handle=RandomAccessFile(temporary,"rw")
 private val reviewHandle=try{RandomAccessFile(temporary,"r")}catch(error:Throwable){handle.close();throw error}
 private var closed=false
 private var appendInterrupted=false
 private var sealReady=false
 private var finalized:File?=null
 @Volatile var samples: Long=0; private set
 @Volatile internal var checkpointSamples: Long=0; private set
 init {
  try{
   require(handle.length()==0L){"Existing audio cannot be overwritten"}
   handle.write(WaveHeader.bytes(0))
   check(open.putIfAbsent(temporary.absoluteFile,this)==null)
  }catch(error:Throwable){runCatching{reviewHandle.close()};runCatching{handle.close()};throw error}
 }
 @Synchronized fun append(pcm: ShortArray,count: Int,syncNow:Boolean=false) {
  check(!closed&&!appendInterrupted);require(count in 0..pcm.size)
  require((samples+count)*2<=WaveHeader.MAX_DATA) { "SEGMENT_LIMIT" }
  val bytes=ByteBuffer.allocate(count*2).order(ByteOrder.LITTLE_ENDIAN)
  for(i in 0 until count) bytes.putShort(pcm[i])
  try{
   handle.write(bytes.array());importedDigest?.update(bytes.array());samples+=count
   if(syncNow||(periodicCheckpoint&&samples%WaveHeader.RATE<count))checkpoint()
  }catch(error:java.io.IOException){appendInterrupted=true;throw error}
 }
 @Synchronized private fun checkpoint() { val position=handle.filePointer;handle.seek(0);handle.write(WaveHeader.bytes(samples*2));handle.fd.sync();handle.seek(position);checkpointSamples=samples }
 /** Pin an independent descriptor when creating the file. Interrupting a reader cannot close the writer. */
 internal fun readCheckpoint(start:Long,pcm:ByteArray):Boolean{
  if(start<0||pcm.isEmpty()||pcm.size%2!=0||start>checkpointSamples-pcm.size/2)return false
  val buffer=ByteBuffer.wrap(pcm)
  val offset=44L+start*2
  while(buffer.hasRemaining())if(reviewHandle.channel.read(buffer,offset+buffer.position())<=0)return false
  return true
 }
 @Synchronized override fun close() {
  if (!closed) {
   closed=true
   open.remove(temporary.absoluteFile,this)
   try{handle.close()}finally{reviewHandle.close()}
  }
 }
 @Synchronized fun finish(): File {
  finalized?.let{return it}
  val byteCount=samples*2
  val expected=WaveHeader.bytes(byteCount)
  if(!closed){
   try{
    check(!appendInterrupted&&handle.length()==expected.size+byteCount){"AUDIO_SEAL_REVIEW_REQUIRED"}
    checkpoint()
   }finally{close()}
   sealReady=true
  }
  check(sealReady){"AUDIO_SEAL_REVIEW_REQUIRED"}
  RandomAccessFile(temporary,"r").use{source->
   check(source.length()==expected.size+byteCount){"AUDIO_SEAL_REVIEW_REQUIRED"}
   val header=ByteArray(expected.size)
   source.readFully(header)
   check(header.contentEquals(expected)){"AUDIO_SEAL_REVIEW_REQUIRED"}
  }
  val destination=File(temporary.parentFile,temporary.name.removeSuffix(".part"))
  check(destination!=temporary&&!destination.exists()) { "FINALIZE_AUDIO_COLLISION" }
  Files.move(temporary.toPath(),destination.toPath())
  finalized=destination
  return destination
 }
 companion object {
  private val open=java.util.concurrent.ConcurrentHashMap<File,WaveFile>()
  internal fun writer(file:File):WaveFile?=open[file.absoluteFile]
  fun recoverCopy(root:File,source:File,target:File):PreservedWave=WavePreservation.copy(root,source,WavePreservation.inspect(root,source),target)
 }
}
