package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.AudioRecoveryReceipt
import java.io.File
import java.nio.file.Files

/** A complete backup may not silently omit new orphan audio or changed preserved originals. */
object AudioBackupAudit {
 fun check(context:Context,recorded:List<File>,receipts:List<AudioRecoveryReceipt>,preserved:List<File>){
  val root=AudioRecoveries.root(context);if(!root.exists())return
  require(root.isDirectory&&!Files.isSymbolicLink(root.toPath()))
  val known=(recorded+preserved).map{it.canonicalPath}.toSet()
  val sources=receipts.filter{it.mode in AudioRecoveryPolicy.copyModes&&it.copySha256!=null&&it.sourceRelative!=null}.groupBy{File(root,it.sourceRelative!!).canonicalPath}
  var count=0
  fun file(file:File){
   require(++count<=BackupPolicy.MAX_FILES){"AUDIO_DIRECTORY_CAPACITY_REQUIRES_REVIEW"}
   require(file.isFile&&!Files.isSymbolicLink(file.toPath())){"UNREVIEWED_AUDIO_REQUIRES_RECOVERY"}
   if(file.canonicalPath in known)return
   val expected=sources[file.canonicalPath]?:error("UNREVIEWED_AUDIO_REQUIRES_RECOVERY")
   val sha=WavePreservation.hash(file);require(expected.any{it.sourceBytes==file.length()&&it.sourceSha256==sha}){"PRESERVED_SOURCE_CHANGED_REQUIRES_REVIEW"}
  }
  Files.newDirectoryStream(root.toPath()).use{entries->for(path in entries){val child=path.toFile()
   if(child.name=="recovered"&&child.isDirectory&&!Files.isSymbolicLink(path))Files.newDirectoryStream(path).use{copies->for(copy in copies)file(copy.toFile())}
   else file(child)
  }}
 }
}
