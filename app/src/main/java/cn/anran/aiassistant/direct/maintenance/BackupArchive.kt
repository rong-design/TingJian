package cn.anran.aiassistant.direct.maintenance

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.*
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

data class BackupItem(val name:String,val size:Long,val sha256:String)
data class BackupSource(val name:String,val file:File)
object BackupPolicy {
 const val MANIFEST="manifest.json"
 const val MAX_FILES=50000
 const val MAX_TOTAL=20L*1024*1024*1024
 const val MAX_FILE=2L*1024*1024*1024
 const val MAX_MANIFEST=8*1024*1024
 const val PRESET_INDEX="preset-clips.json"
 const val PRESET_PREFIX="preset-clips/"
 const val MAX_PRESET_CLIPS=66
 const val MAX_PRESET_INDEX=256*1024
 private const val SPACE_MARGIN=64L*1024*1024
 fun allowed(name:String):Boolean {
  if(name==MANIFEST||name in setOf("preferences.json","strategy.json",PortableDetails.FILE,PRESET_INDEX))return true
  if(name.matches(Regex("tables/[a-z_]+\\.ndjson")))return true
  if(name.startsWith(PRESET_PREFIX)&&name.endsWith(".wav"))return uuid(name.removePrefix(PRESET_PREFIX).removeSuffix(".wav"))
  if(name.startsWith("audio/")&&name.endsWith(".wav"))return uuid(name.removePrefix("audio/").removeSuffix(".wav"))
  if(name.startsWith("preserved/")&&name.endsWith(".wav"))return uuid(name.removePrefix("preserved/").removeSuffix(".wav"))
  if(name.startsWith("snapshots/")&&name.endsWith(".json"))return uuid(name.removePrefix("snapshots/").removeSuffix(".json"))
  return false
 }
 private fun uuid(value:String)=runCatching{UUID.fromString(value).toString()==value}.getOrDefault(false)
 internal fun validSize(name:String,size:Long):Boolean = when {
  name==MANIFEST->size in 0L..MAX_MANIFEST.toLong()
  name==PRESET_INDEX->size in 1L..MAX_PRESET_INDEX.toLong()
  // Canonical 16 kHz, mono PCM16 with a 44-byte WAV header. Stage also checks its actual contents.
  name.startsWith(PRESET_PREFIX)->size in 32_044L..960_044L && size%2==0L
  else->size in 0L..MAX_FILE
 }
 internal fun checkPresets(names:Collection<String>){
  val count=names.count{it.startsWith(PRESET_PREFIX)}
  require(count<=MAX_PRESET_CLIPS && (PRESET_INDEX in names)==(count>0)){"INVALID_PRESET_CLIP_SET"}
 }
 // The archive has already been copied. Clip bytes also enter staging and local_meta, with
 // room for text encoding, SQLite pages and the destination transaction's journal.
 internal fun restoreWorkspace(items:List<BackupItem>,prepared:Boolean=false):Long {
  val tables=items.filter{it.name.startsWith("tables/")||it.name==PortableDetails.FILE}.sumOf{it.size}
  val clips=items.filter{it.name==PRESET_INDEX||it.name.startsWith(PRESET_PREFIX)}.sumOf{it.size}
  val commit=SPACE_MARGIN+tables+3*clips
  return if(prepared)commit else commit+items.sumOf{it.size}+tables+2*clips
 }
 fun entries(items:List<BackupItem>){require(items.size in 1..MAX_FILES);require(items.map{it.name.lowercase(java.util.Locale.ROOT)}.distinct().size==items.size);var total=0L
  checkPresets(items.map{it.name})
  for(item in items){require(allowed(item.name)&&item.name!=MANIFEST&&validSize(item.name,item.size)&&item.sha256.matches(Regex("[a-f0-9]{64}")));total=Math.addExact(total,item.size);require(total<=MAX_TOTAL)}
 }
 fun child(root:File,name:String):File {require(allowed(name));val base=root.canonicalFile;val result=File(base,name).canonicalFile;require(result.toPath().startsWith(base.toPath())&&result!=base);return result}
}
/** WinZip AES-256 per-entry authentication. Filenames are opaque, but not encrypted. */
object BackupArchive {
 fun hash(file:File)=file.inputStream().use{input->val digest=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(65536);while(true){val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n)};digest.digest().joinToString(""){"%02x".format(it)}}
 fun create(destination:File,password:CharArray,files:List<BackupSource>,progress:(Int,Int)->Unit={_,_->}){
  require(password.size in 12..128&&!destination.exists()&&files.isNotEmpty()&&files.size<=BackupPolicy.MAX_FILES+1)
  require(files.count{it.name==BackupPolicy.MANIFEST}==1)
  BackupPolicy.checkPresets(files.map{it.name})
  require(files.map{it.name.lowercase(java.util.Locale.ROOT)}.distinct().size==files.size&&files.all{BackupPolicy.allowed(it.name)&&it.file.isFile&&!Files.isSymbolicLink(it.file.toPath())&&BackupPolicy.validSize(it.name,it.file.length())})
  val envelope=BackupPassword.envelope();val derived=BackupPassword.derive(password,envelope)
  try{ZipFile(destination,derived).use{zip->for((index,item) in files.withIndex()){val parameters=ZipParameters().apply{isEncryptFiles=true;encryptionMethod=EncryptionMethod.AES;aesKeyStrength=AesKeyStrength.KEY_STRENGTH_256;fileNameInZip=item.name};zip.addFile(item.file,parameters);progress(index+1,files.size)};zip.setComment(envelope)}}finally{derived.fill('\u0000')}

 }
 private fun headers(zip:ZipFile):List<net.lingala.zip4j.model.FileHeader>{
  require(zip.isValidZipFile&&!zip.isSplitArchive);val headers=zip.fileHeaders;require(headers.size in 2..BackupPolicy.MAX_FILES+1)
  require(headers.map{it.fileName.lowercase(java.util.Locale.ROOT)}.distinct().size==headers.size)
  BackupPolicy.checkPresets(headers.map{it.fileName})
  var total=0L
  for(item in headers){require(!item.isDirectory&&BackupPolicy.allowed(item.fileName)&&item.isEncrypted&&item.encryptionMethod==EncryptionMethod.AES&&item.aesExtraDataRecord?.aesKeyStrength==AesKeyStrength.KEY_STRENGTH_256)
   val attrs=item.externalFileAttributes;val mode=if(attrs!=null&&attrs.size>=4)((attrs[2].toInt()and 255)or((attrs[3].toInt()and 255)shl 8))else 0;require((mode and 0xF000)!=0xA000)
   require(BackupPolicy.validSize(item.fileName,item.uncompressedSize));total=Math.addExact(total,item.uncompressedSize);require(total<=BackupPolicy.MAX_TOTAL+BackupPolicy.MAX_MANIFEST)
  };require(headers.count{it.fileName==BackupPolicy.MANIFEST}==1);return headers
 }
 private fun <T> open(file:File,password:CharArray,block:(ZipFile)->T):T=ZipFile(file).use{zip->headers(zip);val derived=BackupPassword.derive(password,zip.comment?:"");try{zip.setPassword(derived);block(zip)}finally{derived.fill('\u0000')}}
 private fun manifestHeld(zip:ZipFile):ByteArray {val header=headers(zip).single{it.fileName==BackupPolicy.MANIFEST};return zip.getInputStream(header).use{input->val out=java.io.ByteArrayOutputStream();val b=ByteArray(8192);while(true){val n=input.read(b);if(n<0)break;require(out.size()+n<=BackupPolicy.MAX_MANIFEST);out.write(b,0,n)};out.toByteArray()}}
 fun manifest(file:File,password:CharArray):ByteArray=open(file,password){manifestHeld(it)}
 fun verify(file:File,password:CharArray,expected:List<BackupItem>,extractTo:File?=null,progress:(Int,Int)->Unit={_,_->}){
  BackupPolicy.entries(expected);val byName=expected.associateBy{it.name}
  open(file,password){zip->manifestHeld(zip);val headers=headers(zip);require(headers.map{it.fileName}.toSet()==byName.keys+BackupPolicy.MANIFEST)
   for((index,header) in headers.filter{it.fileName!=BackupPolicy.MANIFEST}.withIndex()){val item=byName.getValue(header.fileName);require(item.size==header.uncompressedSize);val target=extractTo?.let{BackupPolicy.child(it,item.name)}
    if(target!=null){require(!target.exists());target.parentFile!!.mkdirs()}
    var read=0L;val digest=MessageDigest.getInstance("SHA-256");val output=target?.outputStream()
    try{zip.getInputStream(header).use{input->val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;read+=n;require(read<=item.size);digest.update(b,0,n);output?.write(b,0,n)}}}finally{output?.close()}
    require(read==item.size&&digest.digest().joinToString(""){"%02x".format(it)}==item.sha256);progress(index+1,expected.size)
   }
  }
 }
}
