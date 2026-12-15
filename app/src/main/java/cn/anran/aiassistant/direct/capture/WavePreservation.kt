package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.diagnostics.AudioInventory
import java.io.*
import java.nio.file.Files
import java.security.MessageDigest

data class WaveSourceImage(val bytes:Long,val modifiedAt:Long,val sha256:String,val headerHex:String,val tailHex:String,val samples:Long)
data class PreservedWave(val file:File,val image:WaveSourceImage,val copySha256:String)
/** Canonical PCM copy plus enough metadata to reconstruct the byte-exact original. Never edits source. */
object WavePreservation {
 fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it)}
 fun unhex(value:String):ByteArray {require(value.length%2==0&&value.matches(Regex("[0-9a-f]*")));return value.chunked(2).map{it.toInt(16).toByte()}.toByteArray()}
 fun hash(file:File):String {require(file.length()<=WaveHeader.MAX_DATA+45){"SOURCE_SIZE_INVALID"};val digest=MessageDigest.getInstance("SHA-256");file.inputStream().use{input->val b=ByteArray(65536);var count=0L;while(true){val n=input.read(b);if(n<0)break;count+=n;require(count<=WaveHeader.MAX_DATA+45){"SOURCE_SIZE_INVALID"};digest.update(b,0,n)}};return hex(digest.digest())}
 fun validate(image:WaveSourceImage){
  require(image.samples in 0..WaveHeader.MAX_DATA/2&&image.modifiedAt>=0&&image.sha256.matches(Regex("[0-9a-f]{64}")))
  val header=unhex(image.headerHex);val tail=unhex(image.tailHex);require(header.size==44&&tail.size<=1&&image.bytes==44+image.samples*2+tail.size)
  val fixed=WaveHeader.bytes(0);require(header.indices.all{it in 4..7||it in 40..43||header[it]==fixed[it]}){"UNRECOGNIZED_WAVE_FORMAT"}
 }
 fun inspect(root:File,source:File):WaveSourceImage {
  require(AudioInventory.inside(root,source)&&source.isFile){"SOURCE_PATH_OR_FILE_INVALID"}
  val size=source.length();val modified=source.lastModified();require(size in 44..(44+WaveHeader.MAX_DATA+1)){"SOURCE_SIZE_INVALID"}
  val header=ByteArray(44);val tail=if((size-44)%2==1L)ByteArray(1)else byteArrayOf()
  RandomAccessFile(source,"r").use{input->input.readFully(header);if(tail.isNotEmpty()){input.seek(size-1);input.readFully(tail)}}
  val image=WaveSourceImage(size,modified,hash(source),hex(header),hex(tail),(size-44)/2)
  validate(image);require(source.length()==size&&source.lastModified()==modified){"SOURCE_CHANGED_DURING_REVIEW"};return image
 }
 private fun verifySource(root:File,source:File,image:WaveSourceImage){require(AudioInventory.inside(root,source)&&source.isFile&&source.length()==image.bytes&&source.lastModified()==image.modifiedAt&&hash(source)==image.sha256){"SOURCE_CHANGED_SINCE_REVIEW"}}
 fun verifyCopy(copy:File,image:WaveSourceImage):String {
  validate(image);require(!Files.isSymbolicLink(copy.toPath())&&copy.isFile&&copy.length()==44+image.samples*2){"RECOVERY_COPY_SIZE_INVALID"}
  val original=MessageDigest.getInstance("SHA-256");val digest=MessageDigest.getInstance("SHA-256");original.update(unhex(image.headerHex))
  copy.inputStream().use{input->val header=ByteArray(44);DataInputStream(input).readFully(header);require(header.contentEquals(WaveHeader.bytes(image.samples*2))){"RECOVERY_COPY_HEADER_INVALID"};digest.update(header)
   val buffer=ByteArray(65536);var read=0L;while(true){val n=input.read(buffer);if(n<0)break;read+=n;require(read<=image.samples*2);original.update(buffer,0,n);digest.update(buffer,0,n)};require(read==image.samples*2)
  };original.update(unhex(image.tailHex));require(hex(original.digest())==image.sha256){"RECOVERY_PCM_DOES_NOT_MATCH_ORIGINAL"};return hex(digest.digest())
 }
 fun canonicalHash(source:File,image:WaveSourceImage):String {
  validate(image);val digest=MessageDigest.getInstance("SHA-256");digest.update(WaveHeader.bytes(image.samples*2))
  RandomAccessFile(source,"r").use{input->input.seek(44);val b=ByteArray(65536);var left=image.samples*2;while(left>0){val n=input.read(b,0,minOf(b.size.toLong(),left).toInt());require(n>0);digest.update(b,0,n);left-=n}}
  return hex(digest.digest())
 }
 fun copy(root:File,source:File,image:WaveSourceImage,target:File):PreservedWave {
  validate(image);verifySource(root,source,image);require(AudioInventory.inside(root,target)&&target.canonicalFile!=source.canonicalFile){"RECOVERY_TARGET_INVALID"}
  val temporary=File(target.parentFile,target.name+".copying")
  require(AudioInventory.inside(root,temporary)&&temporary.canonicalFile!=source.canonicalFile&&!Files.isSymbolicLink(temporary.toPath())){"RECOVERY_TEMPORARY_IS_NOT_OWNED"}
  if(target.exists()){val sha=verifyCopy(target,image);if(temporary.exists()){require(temporary.isFile);Files.delete(temporary.toPath())};return PreservedWave(target,image,sha)}
  val parent=target.parentFile!!;require(parent.isDirectory||parent.mkdirs());require(!Files.isSymbolicLink(parent.toPath())&&AudioInventory.inside(root,target))
  require(parent.usableSpace>image.samples*2+32L*1024*1024){"INSUFFICIENT_RECOVERY_SPACE"}
  // This is an operation-owned partial copy. The untouched source was verified immediately above.
  if(temporary.exists()){require(temporary.isFile);Files.delete(temporary.toPath())}
  Files.createFile(temporary.toPath())
  RandomAccessFile(temporary,"rw").use{output->output.write(WaveHeader.bytes(image.samples*2));RandomAccessFile(source,"r").use{input->input.seek(44);val buffer=ByteArray(65536);var left=image.samples*2;while(left>0){val n=input.read(buffer,0,minOf(buffer.size.toLong(),left).toInt());require(n>0);output.write(buffer,0,n);left-=n}};output.fd.sync()}
  val sha=verifyCopy(temporary,image);verifySource(root,source,image)
  Files.move(temporary.toPath(),target.toPath());require(verifyCopy(target,image)==sha);return PreservedWave(target,image,sha)
 }
 fun writeOriginal(copy:File,image:WaveSourceImage,output:OutputStream){
  verifyCopy(copy,image);output.write(unhex(image.headerHex));copy.inputStream().use{input->val header=ByteArray(44);DataInputStream(input).readFully(header);val buffer=ByteArray(65536);var left=image.samples*2;while(left>0){val n=input.read(buffer,0,minOf(buffer.size.toLong(),left).toInt());require(n>0);output.write(buffer,0,n);left-=n}};output.write(unhex(image.tailHex));output.flush()
 }
}
