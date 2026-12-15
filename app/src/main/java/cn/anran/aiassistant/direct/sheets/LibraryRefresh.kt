package cn.anran.aiassistant.direct.sheets

import org.json.JSONObject

/** Retry only legacy structural failures which this upgrade resolves. */
internal fun recoverableLegacyLibraryError(message: String?) =
    message == "无法核对工作表或保存离线资料，检查后可手动刷新" ||
        message?.matches(Regex("""第 \d+ 张工作表第 \d+ 行缺少记录 ID，检查后可手动刷新""")) == true

internal fun libraryStatus(loading: Boolean, error: String?, synced: String?): String {
    val state = when {
        !error.isNullOrBlank() -> error
        loading -> "正在刷新"
        synced == null -> "等待同步"
        else -> return "上次同步 $synced"
    }
    return if (synced == null) state else "$state\n上次同步 $synced"
}

/** Only fixed descriptions and positions may reach the persistent, user-visible status. */
internal class LibraryStructure(val reason: Reason, val sheet: Int? = null, val row: Int? = null) : Exception() {
    enum class Reason(val description: String) {
        EMPTY_CATALOG("资料库目录没有指定数据工作表"),
        MISSING_SHEET("资料库目录中的工作表缺失"),
        MISSING_HEADER("缺少记录 ID 列"),
        AMBIGUOUS_HEADER("存在多个记录 ID 列，无法确定主键"),
        DUPLICATE_ID("记录 ID 重复")
    }

    val description get() = buildString {
        if (sheet != null) append("第 ${sheet} 张工作表")
        if (row != null) append("第 ${row} 行")
        append(reason.description)
    }
}

internal const val LIBRARY_PAGE_SIZE=256
private val idHeaders = setOf("_airtable记录id", "airtable记录id", "记录id", "_record_id")

internal fun libraryIdColumn(header:List<String>,sheet:Int):Int=libraryIdColumn(header,sheet,null)
internal fun libraryIdColumn(header: List<String>, sheet: Int, tab:String?): Int {
    // Different workbooks assign different numeric IDs. Limit recognition to a selected tab.
    if(tab!=null) {
        val named=header.indices.filter { header[it].trim() in setOf("需求ID","机会ID","验证ID","结果ID") }
        if(named.firstOrNull()==0)return 0
        if(named.size==1 && header.none{it.trim().lowercase() in idHeaders})return named.single()
        if(named.size>1 && header.none{it.trim().lowercase() in idHeaders})
            throw LibraryStructure(LibraryStructure.Reason.AMBIGUOUS_HEADER,sheet)
    }
    val matches = header.indices.filter { index ->
        header[index].filterNot { it.isWhitespace() || it == '\uFEFF' }.lowercase() in idHeaders
    }
    return when (matches.size) {
        0 -> throw LibraryStructure(LibraryStructure.Reason.MISSING_HEADER, sheet)
        1 -> matches.single()
        else -> throw LibraryStructure(LibraryStructure.Reason.AMBIGUOUS_HEADER, sheet)
    }
}

internal data class LibraryPage(
    val sheet: Int, val tab: String, val header: List<String>, val key: Int,
    val start: Int, val rows: List<List<String>>
) {
    /** Preserve absolute positions even where the API returns empty rows between records. */
    fun records(ids: LibraryRowIds, insert: (String, String, String) -> Boolean): LibraryStructure? {
        return recordsWithNames(ids){rid,title,body,_->insert(rid,title,body)}
    }
    fun recordsWithNames(ids:LibraryRowIds,insert:(String,String,String,List<String>)->Boolean):LibraryStructure? {
        return recordsWithPayload(ids){rid,title,body,payload->
            insert(rid,title,body,LibraryFields.decode(payload)?.terms.orEmpty())
        }
    }
    fun recordsWithPayload(ids:LibraryRowIds,insert:(String,String,String,String)->Boolean):LibraryStructure? {
        var duplicate: LibraryStructure? = null
        for ((offset, row) in rows.withIndex()) {
            val rid=ids.index(start+offset,row,key) ?: continue
            val number=start+offset
            val sourceId = row.getOrNull(key)?.takeIf(String::isNotBlank)
            val body = row.mapIndexedNotNull { ix, value ->
                header.getOrNull(ix)?.takeIf { ix != key && value.isNotBlank() && !it.startsWith("_") }
                    ?.let { "$it：$value" }
            }.joinToString("\n")
            if (!insert(rid, row.firstOrNull().orEmpty().ifBlank { sourceId ?: "未命名资料" }, body, libraryPayload(header,key,row)) && duplicate == null) {
                duplicate = LibraryStructure(LibraryStructure.Reason.DUPLICATE_ID, sheet, number)
            }
        }
        return duplicate
    }
}

/** Only catalog tabs are required. A helper sheet can have an identical ID header. */
internal fun stageLibrary(
    expected: Set<String>, metadata: () -> JSONObject, values: (String) -> List<List<String>>,
    stage: (LibraryPage, LibraryRowIds) -> LibraryStructure?
) {
    if (expected.isEmpty()) throw LibraryStructure(LibraryStructure.Reason.EMPTY_CATALOG)
    val sheets = metadata().getJSONArray("sheets")
    val properties = (0 until sheets.length()).map { sheets.getJSONObject(it).getJSONObject("properties") }
    if (!properties.map { it.getInt("sheetId").toString() }.containsAll(expected)) {
        throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
    }
    val layouts = mutableListOf<LibrarySheetLayout>()
    var duplicate: LibraryStructure? = null
    for ((index, prop) in properties.withIndex()) {
        val tab = prop.getInt("sheetId").toString()
        if (tab !in expected) continue
        val range = "'" + prop.getString("title").replace("'", "''") + "'"
        val header = values("$range!1:1").firstOrNull().orEmpty()
        val key = libraryIdColumn(header, index + 1)
        val lastRow = prop.getJSONObject("gridProperties").getInt("rowCount")
        val ids = LibraryRowIds()
        for (start in 2..lastRow step LIBRARY_PAGE_SIZE) {
            val end = minOf(lastRow, start + LIBRARY_PAGE_SIZE - 1)
            val page = LibraryPage(index + 1, tab, header, key, start, values("$range!$start:$end"))
            val conflict = stage(page, ids)
            if (duplicate == null) duplicate = conflict
        }
        layouts += LibrarySheetLayout(tab, range, lastRow, header, key, ids.digest())
    }
    // A move between two pages can look like a duplicate. Retry such moves before blaming the data.
    verifyLibraryLayouts(layouts, metadata(), values)
    duplicate?.let { throw it }
}

internal fun libraryTerms(header:List<String>,key:Int,row:List<String>):List<String> =
    LibraryFields.read(header,key,row).terms

/** Versioned projection of original cells. Never infer a field from a line of the search body. */
internal fun libraryPayload(header:List<String>,key:Int,row:List<String>):String =
    LibraryFields.read(header,key,row).encode()
