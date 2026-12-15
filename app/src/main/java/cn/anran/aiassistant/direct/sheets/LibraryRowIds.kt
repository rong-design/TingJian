package cn.anran.aiassistant.direct.sheets

import java.security.MessageDigest
import java.nio.ByteBuffer

internal data class LibrarySheetLayout(val tab:String,val range:String,val lastRow:Int,
 val header:List<String>,val key:Int,val ids:ByteArray)
internal class LibraryChanged:java.io.IOException()

private val nativeKey=Regex("""sheets-v1:[a-f0-9]{64}:[1-9][0-9]*""")
internal fun isNativeLibraryKey(id:String)=nativeKey.matches(id)

/** Row positions are significant: deleting a row across a page boundary can skip a unique ID. */
internal class LibraryRowIds {
 private val hash=MessageDigest.getInstance("SHA-256")
 private val prefix=ByteBuffer.allocate(8)
 private val content=MessageDigest.getInstance("SHA-256")
 private val occurrences=mutableMapOf<String,Int>()

 // After migration a new Sheets row need not have the former system's record ID.
 // These keys identify read-only cached content, never a write destination or a person.
 fun index(number:Int,row:List<String>,key:Int):String? {
  if(row.all(String::isBlank))return null
  val original=row.getOrNull(key)?.takeIf(String::isNotBlank)
  row.forEachIndexed{ index,value->
   if(index!=key && value.isNotBlank())frame(content,index,value)
  }
  val fingerprint=hex(content.digest())
  // Distinguish native rows from an explicit key that happens to look like a fingerprint.
  add(number,if(original==null)"N"+fingerprint else "I"+fingerprint+original)
  if(original!=null)return original
  val ordinal=(occurrences[fingerprint]?:0)+1
  occurrences[fingerprint]=ordinal
  return "sheets-v1:$fingerprint:$ordinal"
 }
 private fun hex(bytes:ByteArray):String=buildString(bytes.size*2){
  val digits="0123456789abcdef"
  for(b in bytes){append(digits[(b.toInt() ushr 4) and 15]);append(digits[b.toInt() and 15])}
 }
 fun add(row:Int,id:String)=frame(hash,row,id)
 private fun frame(hash:MessageDigest,row:Int,id:String){
  val bytes=id.toByteArray(Charsets.UTF_8)
  prefix.clear()
  prefix.putInt(row).putInt(bytes.size)
  hash.update(prefix.array())
  hash.update(bytes)
 }
 fun digest():ByteArray=hash.digest()

}

/** Re-read every authorized page. A native row can move into a page that looked empty
 * during the first pass without changing a single legacy ID or the sheet dimensions. */
internal fun verifyLibraryLayouts(layouts:List<LibrarySheetLayout>,meta:org.json.JSONObject,
 values:(String)->List<List<String>>){
   val properties=meta.getJSONArray("sheets")
   val current=(0 until properties.length()).map{properties.getJSONObject(it).getJSONObject("properties")}.associateBy{it.getInt("sheetId").toString()}
   for(layout in layouts){
    val sheet=current[layout.tab]?:throw LibraryChanged()
    if(sheet.getJSONObject("gridProperties").getInt("rowCount")!=layout.lastRow ||
     "'"+sheet.getString("title").replace("'","''")+"'"!=layout.range ||
     values("${layout.range}!1:1").firstOrNull()!=layout.header)throw LibraryChanged()
    val checkIds=LibraryRowIds()
    for(start in 2..layout.lastRow step LIBRARY_PAGE_SIZE){
     val end=minOf(start+LIBRARY_PAGE_SIZE-1,layout.lastRow)
     values("${layout.range}!$start:$end").forEachIndexed{offset,row->
      checkIds.index(start+offset,row,layout.key)
     }
    }
    if(!checkIds.digest().contentEquals(layout.ids))throw LibraryChanged()
   }
}
