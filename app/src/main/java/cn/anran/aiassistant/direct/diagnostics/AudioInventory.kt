package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.capture.WaveHeader
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

data class AudioReference(val id:String,val path:String,val samples:Long,val sealed:Boolean)
data class AudioFinding(val code:String,val localReference:String,val bytes:Long?=null,val samples:Long?=null,val expectedSamples:Long?=null)
data class AudioAudit(val findings:List<AudioFinding>,val referencesChecked:Int,val entriesChecked:Int,val incomplete:Boolean,val inspected:Boolean=true)
data class WaveInspection(val code:String,val bytes:Long?=null,val samples:Long?=null)
/** Read-only structural inspection. Never opens PCM for writing or proves acoustic continuity. */
object AudioInventory {
 const val LIMIT=5000
 fun inside(root:File,file:File):Boolean=runCatching{
  !Files.isSymbolicLink(root.toPath())&&!Files.isSymbolicLink(file.toPath())&&file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())&&file.canonicalFile!=root.canonicalFile
 }.getOrDefault(false)
 fun inspect(root:File,file:File):WaveInspection {
  if(!inside(root,file))return WaveInspection("PATH_REFUSED")
  if(!file.exists())return WaveInspection("MISSING")
  if(!file.isFile)return WaveInspection("NOT_REGULAR_FILE")
  return try {
   val bytes=file.length();if(bytes<44)return WaveInspection("SHORT_HEADER",bytes)
   if(bytes-44>WaveHeader.MAX_DATA)return WaveInspection("OVERSIZE",bytes)
   val header=ByteArray(44);RandomAccessFile(file,"r").use{it.readFully(header)}
   if(file.length()!=bytes)return WaveInspection("CHANGED_DURING_SCAN")
   val canonical=WaveHeader.bytes(0)
   if(header.indices.any{it !in 4..7&&it !in 40..43&&header[it]!=canonical[it]})return WaveInspection("UNSUPPORTED_OR_CORRUPT_HEADER",bytes)
   val data=bytes-44;val b=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
   if(data%2!=0L)return WaveInspection("INCOMPLETE_PCM_FRAME",bytes,data/2)
   if((b.getInt(4).toLong() and 0xffffffffL)!=data+36||(b.getInt(40).toLong() and 0xffffffffL)!=data)return WaveInspection("HEADER_SIZE_MISMATCH",bytes,data/2)
   WaveInspection("STRUCTURE_VALID",bytes,data/2)
  }catch(_:Exception){WaveInspection("READ_ERROR")}
 }
 fun scan(root:File,references:List<AudioReference>,referencesComplete:Boolean=true,preserved:Map<String,Set<Long>> = emptyMap()):AudioAudit {
  val output=mutableListOf<AudioFinding>();val known=mutableSetOf<String>();var incomplete=!referencesComplete||references.size>LIMIT
  var checked=0
  for(ref in references.take(LIMIT)){
   checked++;val file=File(ref.path)
   if(inside(root,file)&&!known.add(file.canonicalPath))output+=AudioFinding("DUPLICATE_AUDIO_REFERENCE",ref.id)
   val result=inspect(root,file)
   output+=AudioFinding(if(result.code=="STRUCTURE_VALID"&&ref.sealed&&result.samples!=ref.samples)"RECORD_SAMPLE_MISMATCH"else if(!ref.sealed)"UNSEALED_"+result.code else result.code,ref.id,result.bytes,result.samples,ref.samples)
  }
  var entries=0
  if(root.exists()&&(!root.isDirectory||Files.isSymbolicLink(root.toPath()))){incomplete=true;output+=AudioFinding("AUDIO_ROOT_REFUSED","audio-root")}
  else if(root.isDirectory)try {
   fun enumerate(directory:File,allowRecovered:Boolean){Files.newDirectoryStream(directory.toPath()).use{stream->
    val iterator=stream.iterator()
    while(iterator.hasNext()){
     val file=iterator.next().toFile();if(entries>=LIMIT){incomplete=true;break};entries++
     if(!inside(root,file)){output+=AudioFinding("PATH_REFUSED",file.name);continue}
     if(allowRecovered&&file.name=="recovered"&&file.isDirectory){enumerate(file,false);continue}
     if(file.canonicalPath in known)continue
     val relative=root.canonicalFile.toPath().relativize(file.canonicalFile.toPath()).toString().replace('\\','/')
     if(relative in preserved){output+=AudioFinding(if(file.isFile&&file.length() in preserved.getValue(relative))"PRESERVED_META_MATCH"else "PRESERVED_SIZE_CHANGED",relative,file.length());continue}
     val code=if(incomplete)"UNRESOLVED_REFERENCE_LIMIT"else "UNREFERENCED_"+inspect(root,file).code
     output+=AudioFinding(code,relative)
    }
   }}
   enumerate(root,true)
  }catch(_:Exception){incomplete=true;output+=AudioFinding("AUDIO_DIRECTORY_READ_ERROR","audio-root")}
  if(incomplete)output+=AudioFinding("SCAN_LIMIT_OR_PARTIAL","scan")
  return AudioAudit(output,checked,entries,incomplete)
 }
}
