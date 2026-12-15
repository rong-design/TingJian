package cn.anran.aiassistant.direct.sheets

import org.json.JSONObject

/** Sheets-only grants cannot query Drive files.version. Compare the authorized cell values,
 * never a metadata-only ETag. A changed snapshot needs two matching reads before publication. */
internal data class GridPage(val tab:String,val start:Int,val end:Int)
internal class LargeLibrary:java.io.IOException()

internal object LibraryBatch {
    data class Result(val revision:String,val title:String,val unchanged:Boolean)
    private data class Layout(val number:Int,val tab:String,val title:String,val rows:Int)
    private data class Page(val layout:Layout,val start:Int,val end:Int) {
        val a1 get()="'"+layout.title.replace("'","''")+"'!"+start+":"+end
    }
    private fun layout(meta:JSONObject,expected:Set<String>,book:String):List<Layout> {
        if(meta.getString("spreadsheetId")!=book)throw LibraryChanged()
        if(expected.isEmpty())throw LibraryStructure(LibraryStructure.Reason.EMPTY_CATALOG)
        val sheets=meta.optJSONArray("sheets")?:throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
        val selected=(0 until sheets.length()).mapNotNull { i ->
            val p=sheets.getJSONObject(i).getJSONObject("properties")
            val id=p.getInt("sheetId").toString()
            if(id !in expected)null else Layout(i+1,id,p.getString("title"),p.getJSONObject("gridProperties").getInt("rowCount"))
        }
        if(selected.size!=expected.size || selected.map{it.tab}.toSet()!=expected || selected.any{it.rows<=0})
            throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
        return selected
    }

    // Fetch exactly the approved sheet IDs and their names in the same read. No Drive scope.
    fun grid(book:String,expected:Set<String>,previous:String?,load:()->JSONObject,
             stage:(LibraryPage,LibraryRowIds)->LibraryStructure?):Result {
        fun read(write:Boolean):Result {
            val response=load()
            val sheets=layout(response,expected,book)
            val frame=LibraryRowIds()
            var seq=0
            fun field(value:String)=frame.add(++seq,value)
            field("library-grid-v2")
            for(tab in sheets.sortedBy{it.tab}){
                val parts=response.getJSONArray("sheets").getJSONObject(tab.number-1).optJSONArray("data")
                if(parts==null || parts.length()!=1)throw LibraryStructure(LibraryStructure.Reason.MISSING_HEADER,tab.number)
                val grid=parts.getJSONObject(0)
                if(grid.optInt("startRow")!=0||grid.optInt("startColumn")!=0)throw LibraryChanged()
                val cells=grid.optJSONArray("rowData")?:throw LibraryStructure(LibraryStructure.Reason.MISSING_HEADER,tab.number)
                if(cells.length()>tab.rows)throw LibraryChanged()
                fun row(i:Int):List<String>{
                    val values=cells.getJSONObject(i).optJSONArray("values")?:return emptyList()
                    return List(values.length()){values.getJSONObject(it).optString("formattedValue","")}
                }
                val header=if(cells.length()==0)emptyList() else row(0)
                val key=libraryIdColumn(header,tab.number,tab.tab)
                field(tab.tab);field(cells.length().toString())
                val ids=LibraryRowIds()
                val page=ArrayList<List<String>>()
                for(i in 0 until cells.length()){
                    val values=if(i==0)header else row(i)
                    field(values.size.toString())
                    values.forEach(::field)
                    if(write && i>0){
                        page.add(values)
                        if(page.size==LIBRARY_PAGE_SIZE||i==cells.length()-1){
                            stage(LibraryPage(tab.number,tab.tab,header,key,i+2-page.size,page.toList()),ids)?.let{throw it}
                            page.clear()
                        }
                    }
                }
            }
            val revision="grid2:"+frame.digest().joinToString(""){"%02x".format(it)}
            return Result(revision,response.getJSONObject("properties").getString("title"),revision==previous)
        }
        val first=read(false)
        if(first.unchanged)return first
        val second=read(true)
        if(second.revision!=first.revision)throw LibraryChanged()
        return second
    }

    fun paged(page:GridPage,load:(GridPage)->JSONObject):List<List<String>> {
        val data=try{load(page)}catch(large:LargeLibrary){
            if(page.start==page.end)throw large
            val mid=page.start+(page.end-page.start)/2
            val a=paged(page.copy(end=mid),load)
            val b=paged(page.copy(start=mid+1),load)
            if(b.isEmpty())return a
            val combined=a+List(mid-page.start+1-a.size){emptyList<String>()}+b
            if(combined.sumOf{row->row.sumOf{it.length.toLong()+32L}}>4_000_000L)throw LargeLibrary()
            return combined
        }
        val sheets=data.optJSONArray("sheets")?:throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
        val match=(0 until sheets.length()).map{sheets.getJSONObject(it)}.singleOrNull{
            it.getJSONObject("properties").getInt("sheetId").toString()==page.tab
        }?:throw LibraryStructure(LibraryStructure.Reason.MISSING_SHEET)
        val parts=match.getJSONArray("data")
        if(parts.length()!=1)throw LibraryChanged()
        val part=parts.getJSONObject(0)
        if(part.optInt("startRow")!=page.start-1||part.optInt("startColumn")!=0)throw LibraryChanged()
        val cells=part.optJSONArray("rowData")?:return emptyList()
        if(cells.length()>page.end-page.start+1)throw LibraryChanged()
        return List(cells.length()){i->
            val values=cells.getJSONObject(i).optJSONArray("values")
            if(values==null)emptyList() else List(values.length()){values.getJSONObject(it).optString("formattedValue","")}
        }
    }

    fun refresh(book:String,expected:Set<String>,previous:String?,metadata:()->JSONObject,
                batch:(List<GridPage>)->List<List<List<String>>>,
                stage:(LibraryPage,LibraryRowIds)->LibraryStructure?):Result {
        val first=metadata()
        val sheets=layout(first,expected,book)
        val pages=sheets.flatMap { tab ->
            (1..tab.rows step 256).map { start->Page(tab,start,minOf(tab.rows,start+255)) }
        }
        fun read(write:Boolean):String {
            val rows=LibraryRowIds()
            val seen=mutableMapOf<String,LibraryRowIds>()
            val headers=mutableMapOf<String,Pair<List<String>,Int>>()
            var sequence=0
            fun field(value:String)=rows.add(++sequence,value)
            field("library-v2")
            for(group in pages.chunked(1)){
                val result=batch(group.map{GridPage(it.layout.tab,it.start,it.end)})
                if(result.size!=group.size)throw LibraryChanged()
                for((i,page) in group.withIndex()){
                    val tab=page.layout.tab
                    val values=result[i]
                    if(values.size>page.end-page.start+1)throw LibraryChanged()
                    field(tab);field(page.a1);field(values.size.toString())
                    for(row in values){
                        field(row.size.toString())
                        row.forEach(::field)
                    }
                    if(!write)continue
                    if(page.start==1){
                        val header=values.firstOrNull().orEmpty()
                        headers[tab]=header to libraryIdColumn(header,page.layout.number,tab)
                    }
                    val (header,key)=headers.getValue(tab)
                    val offset=if(page.start==1)1 else 0
                    val part=LibraryPage(page.layout.number,tab,header,key,page.start+offset,values.drop(offset))
                    stage(part,seen.getOrPut(tab){LibraryRowIds()})?.let{throw it}
                }
            }
            return "cells2:"+rows.digest().joinToString(""){"%02x".format(it)}
        }
        val digest=read(false)
        val same=digest==previous
        if(!same && read(true)!=digest)throw LibraryChanged()
        val last=metadata()
        if(layout(last,expected,book)!=sheets)throw LibraryChanged()
        return Result(digest,last.getJSONObject("properties").getString("title"),same)
    }

}

internal fun invalidatesLibrary(error:Exception):Boolean = when(error) {
    is SheetsProblem -> !error.quota && !error.authorization && error.status in setOf(403,404,410)
    is LibraryStructure -> error.reason==LibraryStructure.Reason.MISSING_SHEET
    else -> false
}
