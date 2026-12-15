package cn.anran.aiassistant.direct.capture

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

data class RuntimeFileImage(val name:String,val bytes:Long,val sha256:String)
data class RuntimeDirectoryImage(val files:List<RuntimeFileImage>,val sha256:String)
/** Explicit quarantine only. A same-volume non-replacing move is followed by complete readback. */
object RuntimeQuarantine {
 fun inspect(directory:File):RuntimeDirectoryImage {
  require(directory.isDirectory&&!Files.isSymbolicLink(directory.toPath())){"RUNTIME_DIRECTORY_INVALID"}
  val files=directory.listFiles()?.toList()?:error("RUNTIME_DIRECTORY_UNREADABLE");require(files.size<=1024)
  var bytes=0L
  val images=files.sortedBy{it.name}.map{file->require(file.isFile&&!Files.isSymbolicLink(file.toPath()));bytes=Math.addExact(bytes,file.length());require(bytes<=16L*1024*1024);RuntimeFileImage(file.name,file.length(),WavePreservation.hash(file))}
  val digest=MessageDigest.getInstance("SHA-256");for(image in images)digest.update((image.name+"\u0000"+image.bytes+"\u0000"+image.sha256+"\n").toByteArray(Charsets.UTF_8))
  return RuntimeDirectoryImage(images,WavePreservation.hex(digest.digest()))
 }
 fun move(source:File,archive:File,expected:RuntimeDirectoryImage){
  require(!Files.isSymbolicLink(source.toPath())&&!Files.isSymbolicLink(archive.toPath())&&source.canonicalFile!=archive.canonicalFile)
  require(!archive.canonicalFile.toPath().startsWith(source.canonicalFile.toPath())&&!source.canonicalFile.toPath().startsWith(archive.canonicalFile.toPath()))
  require(inspect(source)==expected){"RUNTIME_CHANGED_SINCE_REVIEW"};require(!archive.exists()){"QUARANTINE_TARGET_EXISTS"}
  val parent=archive.parentFile!!;require(!Files.isSymbolicLink(parent.toPath())&&(parent.isDirectory||parent.mkdirs()))
  Files.move(source.toPath(),archive.toPath())
  require(!source.exists()&&inspect(archive)==expected){"RUNTIME_QUARANTINE_NOT_CONFIRMED"}
 }
}
