package cn.anran.aiassistant.direct.maintenance

import java.io.File
import java.nio.file.Files

object MaintenanceFiles {
 /** Remove only the supplied child under a fixed private parent; never follows links. */
 fun removeChild(parent:File,child:File){
  val base=parent.toPath().toAbsolutePath().normalize();val path=child.toPath().toAbsolutePath().normalize()
  require(path.parent==base&&path!=base)
  if(!Files.exists(path,java.nio.file.LinkOption.NOFOLLOW_LINKS))return
  Files.walk(path).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{item->require(item.toAbsolutePath().normalize().startsWith(path));Files.delete(item)}}
 }
}
