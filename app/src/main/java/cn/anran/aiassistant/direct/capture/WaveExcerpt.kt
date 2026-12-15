package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.SampleRange
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class WaveReadFailure(cause:IOException):IOException(cause)

/** Exposes a complete WAV containing only the selected original PCM interval. */
internal class WaveExcerpt(file:File,start:Long,end:Long,expectedSamples:Long):Closeable {
 private val header:ByteArray
 private val originalHeader:ByteArray
 private val originalBytes:Long
 private val input:RandomAccessFile
 private val sourceOffset:Long
 val bytes:Long
 init {
  require(expectedSamples in 1..WaveHeader.MAX_DATA/2&&start in 0 until end&&end<=expectedSamples)
  header=WaveHeader.bytes((end-start)*2)
  originalHeader=WaveHeader.bytes(expectedSamples*2)
  originalBytes=originalHeader.size+expectedSamples*2
  bytes=header.size+(end-start)*2;sourceOffset=header.size+start*2
  val source=RandomAccessFile(file,"r")
  try{
   verifyOriginal(source)
   input=source
  }catch(error:Throwable){source.close();throw error}
 }
 private fun verifyOriginal(source:RandomAccessFile){
  require(source.length()==originalBytes)
  source.seek(0)
  val actual=ByteArray(originalHeader.size)
  source.readFully(actual)
  require(actual.contentEquals(originalHeader))
 }
 @Synchronized fun requireSealed(){verifyOriginal(input)}

 /** Returns only the exact PCM of this interval, with a caller-selected memory bound. */
 @Synchronized fun readSealedPcm(maxSamples: Long, sourceSha256: String? = null): ByteArray {
  val range = SampleRange(0, (bytes - header.size) / 2)
  return checkNotNull(readSealedPcmRanges(listOf(range), maxSamples, sourceSha256) { true }).getValue(range)
 }

 /** Selected ranges share the same validated source and, for a recovery copy, one full SHA-256 pass. */
 @Synchronized fun readSealedPcmRanges(
  ranges: List<SampleRange>, maxSamples: Long, sourceSha256: String?, current: () -> Boolean,
 ): Map<SampleRange, ByteArray>? {
  val selected = ranges.distinct()
  val available = (bytes - header.size) / 2
  require(maxSamples in 1..Int.MAX_VALUE / 2L && selected.all { it.start in 0 until it.end && it.end <= available })
  require(selected.sumOf { it.end - it.start } <= maxSamples)
  if (!current()) return null
  val buffers = selected.associateWith { ByteArray(((it.end - it.start) * 2).toInt()) }
  if (sourceSha256 == null) {
   for ((range, pcm) in buffers) {
    if (!current()) return null
    check(read(header.size + range.start * 2, pcm, 0, pcm.size) == pcm.size)
   }
  } else if (!copyWhileVerifyingSource(buffers, sourceSha256, current)) return null
  requireSealed()
  return buffers.takeIf { current() }
 }

 /** Hash each crop from the same bytes used to authenticate a large recovered WAV. */
 @Synchronized fun verifiedCropHashes(ranges: List<SampleRange>, expectedSha256: String,
                                      current: () -> Boolean): Map<SampleRange, ByteArray>? {
  val selected = ranges.distinct().sortedBy { it.start }
  val samples = (bytes - header.size) / 2
  require(selected.all { it.start >= 0 && it.end > it.start && it.end <= samples })
  val full = MessageDigest.getInstance("SHA-256")
  val active = mutableMapOf<SampleRange, MessageDigest>()
  val hashes = mutableMapOf<SampleRange, ByteArray>()
  val buffer = ByteArray(128 * 1024)
  input.seek(0)
  var position = 0L
  var index = 0
  while (position < originalBytes) {
   if (!current()) return null
   val size = minOf(buffer.size.toLong(), originalBytes - position).toInt()
   input.readFully(buffer, 0, size)
   full.update(buffer, 0, size)
   val limit = position + size
   while (index < selected.size && sourceOffset + selected[index].start * 2 < limit) {
    active[selected[index++]] = MessageDigest.getInstance("SHA-256")
   }
   val open = active.iterator()
   while (open.hasNext()) {
    val (range, digest) = open.next()
    val start = maxOf(position, sourceOffset + range.start * 2)
    val end = sourceOffset + range.end * 2
    digest.update(buffer, (start - position).toInt(), (minOf(limit, end) - start).toInt())
    if (end <= limit) {
     hashes[range] = digest.digest()
     open.remove()
    }
   }
   position = limit
  }
  require(full.digest().joinToString("") { "%02x".format(it) } == expectedSha256 && hashes.size == selected.size)
  requireSealed()
  return hashes.takeIf { current() }
 }

 @Synchronized fun readVerifiedCrops(ranges: List<SampleRange>, maxSamples: Long,
                                     hashes: Map<SampleRange,ByteArray>?, current: () -> Boolean): Map<SampleRange,ByteArray>? {
  val pcm = readSealedPcmRanges(ranges, maxSamples, null, current) ?: return null
  if (hashes != null) {
   val digest = MessageDigest.getInstance("SHA-256")
   require(pcm.all { (range, bytes) -> hashes[range]?.contentEquals(digest.digest(bytes)) == true })
  }
  return pcm
 }

 private fun copyWhileVerifyingSource(buffers: Map<SampleRange, ByteArray>, expectedSha256: String, current: () -> Boolean): Boolean {
  val digest = MessageDigest.getInstance("SHA-256")
  val buffer = ByteArray(128 * 1024)
  input.seek(0)
  var position = 0L
  while (position < originalBytes) {
   if (!current()) return false
   val size = minOf(buffer.size.toLong(), originalBytes - position).toInt()
   input.readFully(buffer, 0, size)
   digest.update(buffer, 0, size)
   for ((range, pcm) in buffers) {
    val start = sourceOffset + range.start * 2
    val left = maxOf(start, position)
    val right = minOf(start + pcm.size, position + size)
    if (left < right) buffer.copyInto(pcm, (left - start).toInt(), (left - position).toInt(), (right - position).toInt())
   }
   position += size
  }
  require(digest.digest().joinToString("") { "%02x".format(it) } == expectedSha256)
  return current()
 }

 @Synchronized fun read(position:Long,destination:ByteArray,offset:Int,size:Int):Int{
  require(position>=0&&offset>=0&&size>=0&&offset<=destination.size-size)
  if(size==0)return 0
  if(position>=bytes)return -1
  val count=minOf(size.toLong(),bytes-position).toInt()
  val fromHeader=(header.size-position).coerceIn(0,count.toLong()).toInt()
  if(fromHeader>0)header.copyInto(destination,offset,position.toInt(),position.toInt()+fromHeader)
  if(fromHeader<count){
   input.seek(sourceOffset+position+fromHeader-header.size)
   input.readFully(destination,offset+fromHeader,count-fromHeader)
  }
  return count
 }
 @Synchronized fun writeTo(destination:File){
  val file=destination.absoluteFile
  Files.createDirectories(file.parentFile!!.toPath())
  val staging=File(file.parentFile,file.name+".part")
  Files.deleteIfExists(staging.toPath())
  try{
   RandomAccessFile(staging,"rw").use{out->
    val buffer=ByteArray(65536)
    var position=0L
    while(position<bytes){
     val count=try{read(position,buffer,0,buffer.size)}catch(error:IOException){throw WaveReadFailure(error)}
     check(count>0)
     out.write(buffer,0,count)
     position+=count
    }
    out.fd.sync()
   }
   try{requireSealed()}catch(error:IOException){throw WaveReadFailure(error)}
   Files.move(staging.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING)
  }finally{staging.delete()}
 }
 @Synchronized override fun close()=input.close()
}
