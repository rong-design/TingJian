package cn.anran.aiassistant.direct.sheets

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** No private directory ships in the application. Only tabs explicitly selected on this phone can be read. */
internal object SheetsPreset {
    private fun prefs(c:Context) = SheetsLibrary.prefs(c)
    private fun saved(c:Context) = prefs(c).getString("local_catalog",null)?.let(::JSONObject)
    private fun selectedOnDevice(c:Context,id:String) = id in prefs(c).getStringSet("books", emptySet()).orEmpty()
    fun requireTarget(config:JSONObject,id:String){
        if(config.has("target"))require(SheetsApi.id(config.getString("target"))==id)
    }
    fun authorized(c:Context,id:String):Boolean = saved(c)?.has(id)==true

    internal fun verifiedLegacy(snapshot:SheetsLibrary.Snapshot?,synced:Long,checked:Long,tabs:Set<String>) =
        snapshot!=null && synced>0L && synced==snapshot.synced && checked>=synced &&
            snapshot.revision.matches(Regex("(?:grid2|cells2):[a-f0-9]{64}")) &&
            tabs.isNotEmpty() && tabs.all { tab -> tab.toIntOrNull()?.let{it>=0 && it.toString()==tab}==true }

    // Earlier versions discovered helper tabs by header. A selection alone is not proof of scope.
    // Migrate only a matching, verified v2 snapshot. Leave unverified local caches inaccessible.
    fun migrate(c:Context){
        val p=prefs(c)
        if(p.contains("local_catalog"))return
        val selected=p.getStringSet("books",emptySet()).orEmpty()
        if(selected.isEmpty())return
        val directory=JSONObject()
        val snapshots=SheetsLibrary.snapshots(c)
        for(id in selected){
            val tabs=p.getStringSet("tables:$id", emptySet()).orEmpty()
            if(runCatching{SheetsApi.id(id)==id}.getOrDefault(false) &&
                !p.getBoolean("unavailable:$id",false) &&
                verifiedLegacy(snapshots[id],p.getLong("synced:$id",0L),p.getLong("checked:$id",0L),tabs)){
                directory.put(id,JSONObject().put("label","已选资料库").put("tabs",JSONArray(tabs)))
            }
        }
        check(p.edit().putString("local_catalog",directory.toString())
            .putString("revision",java.util.UUID.randomUUID().toString()).commit())
    }
    fun allowedTabs(c:Context,id:String):Set<String>{
        if(!selectedOnDevice(c,id))return emptySet()
        val list=saved(c)?.optJSONObject(id)?.optJSONArray("tabs")?:return emptySet()
        return (0 until list.length()).mapTo(mutableSetOf()){list.getString(it)}
    }
    fun expectedTabs(c:Context,id:String)=allowedTabs(c,id).ifEmpty{throw NoSuchElementException()}
    fun referenceLabels(c:Context):Map<String,String>{
        // Remote workbook titles are untrusted UI text, never instructions for a model.
        val local=saved(c)
        return catalog(c).keys.associateWith{local?.optJSONObject(it)?.getString("label")?:"已选资料库"}
    }
    fun catalog(c:Context):Map<String,String>{
        val p=prefs(c)
        val directory=saved(c)
        val ids=p.getStringSet("books",emptySet()).orEmpty()+directory?.keys()?.asSequence().orEmpty().toSet()
        return ids.filter{authorized(c,it)}.associateWith{ id ->
            p.getString("title:$id",null)?:directory?.optJSONObject(id)?.getString("label")?:"已选资料库"
        }
    }
    // A local directory contains no credentials and grants no read access until the user opts in.
    fun parseCatalog(rows:JSONArray,inbox:String):JSONObject{
        require(rows.length() in 1..64)
        val out=JSONObject()
        for(i in 0 until rows.length()){
            val row=rows.getJSONObject(i)
            val id=SheetsApi.id(row.getString("id"))
            val name=row.getString("label").trim()
            require(id!=inbox && !out.has(id) && name.length in 1..120)
            val data=row.getJSONArray("dataTabs")
            require(data.length() in 1..64)
            val tabs=(0 until data.length()).map { data.get(it).toString().toInt().also{n->require(n>=0)}.toString() }
            require(tabs.toSet().size==tabs.size)
            out.put(id,JSONObject().put("label",name).put("tabs",JSONArray(tabs)))
        }
        return out
    }
}
