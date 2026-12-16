package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.cloud.CloudNetwork
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import java.io.IOException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

internal class SheetsProblem(val status:Int,val retrySeconds:Long=60,val quota:Boolean=false,val authorization:Boolean=false):IOException("Google Sheets HTTP $status"){
 val retryable get()=status in setOf(408,429)||status in 500..599||quota
}
internal class SheetsSourceChanged:IOException("SHEETS_SOURCE_CHANGED")
internal class SheetsApi(private val credential:JSONObject,private val spreadsheet:String,private val active:()->Boolean={true},
 private val client:OkHttpClient=sharedClient,private val pace:Boolean=true,
 private val owner:String?=null,private val permit:Long?=null,private val lowPriority:Boolean=false,
 private val beforeWrite:()->Boolean={true}):SheetsTransport{
 internal var trace: ((SheetWireEvent) -> Unit)? = null
 private var token:String?=null
 private val ownCalls=mutableSetOf<Call>()
 fun cancel(){synchronized(ownCalls){ownCalls.toList().forEach{it.cancel()}}}
 private val tabs=mapOf(true to "听见_会话版本",false to "听见_内容分段")
 // Share TLS connections across workers, never OAuth tokens or authorization headers.
 private var transport=client
 companion object{
  private val sharedClient by lazy {
   OkHttpClient.Builder().connectTimeout(20,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS)
    .eventListenerFactory { it.request().tag(SheetWireAttempt::class.java) ?: EventListener.NONE }
    .callTimeout(60,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
  }
  fun id(value:String):String{
   val raw=value.trim();val id=if(raw.startsWith("https://docs.google.com/spreadsheets/d/"))raw.substringAfter("/d/").substringBefore('/').substringBefore('?')else raw
   require(id.matches(Regex("[A-Za-z0-9_-]{20,200}"))){"请填写 Google 表格链接或 ID"};return id
  }
  fun validateCredential(value:JSONObject){
   require(value.optString("type")=="service_account"&&value.optString("client_email").endsWith(".iam.gserviceaccount.com"))
   require(value.optString("private_key").length in 1000..16000)
   key(value.getString("private_key"))
  }
  private fun key(pem:String)=KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(
   pem.replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----","").replace(Regex("\\s"),""))))
 }
 private fun accessToken():String{
  token?.let{return it};validateCredential(credential)
  val now=System.currentTimeMillis()/1000
  fun b64(bytes:ByteArray)=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
  val unsigned=b64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".toByteArray())+"."+b64(JSONObject()
   .put("iss",credential.getString("client_email")).put("scope","https://www.googleapis.com/auth/spreadsheets")
   .put("aud","https://oauth2.googleapis.com/token").put("iat",now).put("exp",now+3600).toString().toByteArray())
  val signature=Signature.getInstance("SHA256withRSA").apply{initSign(key(credential.getString("private_key")));update(unsigned.toByteArray(Charsets.US_ASCII))}.sign()
  val body=FormBody.Builder().add("grant_type","urn:ietf:params:oauth:grant-type:jwt-bearer").add("assertion",unsigned+"."+b64(signature)).build()
  check(active())
  return response(Request.Builder().url("https://oauth2.googleapis.com/token").post(body).build(),SheetWireOperation.TOKEN){
   if(!it.isSuccessful)throw problem(it)
   JSONObject(it.body?.string()?:throw IOException()).getString("access_token").also{value->token=value}
  }
 }
 private fun problem(response:Response):SheetsProblem{
  val quota=response.code==403 && runCatching{
   val errors=JSONObject(response.peekBody(8192).string()).optJSONObject("error")?.optJSONArray("errors")
   errors!=null && (0 until errors.length()).any{errors.optJSONObject(it)?.optString("reason") in setOf("rateLimitExceeded","userRateLimitExceeded")}
  }.getOrDefault(false)
  return SheetsProblem(response.code,response.header("Retry-After")?.toLongOrNull()?.coerceIn(1,3600)?:60,quota,response.request.url.host=="oauth2.googleapis.com")
 }
 private fun request(operation:SheetWireOperation,path:String="",query:Map<String,String> = emptyMap(),body:JSONObject?=null)=
  requestDecoded(operation,path,query,body){it}
 private fun <T> requestDecoded(operation:SheetWireOperation,path:String,query:Map<String,String> = emptyMap(),
                               body:JSONObject?=null,ranges:List<String> = emptyList(),decode:(JSONObject)->T):T{
  check(active()){"SHEETS_ACCESS_CHANGED"}
  val url=HttpUrl.Builder().scheme("https").host("sheets.googleapis.com").addPathSegments("v4/spreadsheets")
   .addPathSegment(spreadsheet+if(path.startsWith(":"))path else "")
  if(path.startsWith("values/"))url.addPathSegment("values").addPathSegment(path.removePrefix("values/"))
  else if(path.isNotEmpty()&&!path.startsWith(":"))url.addPathSegments(path)
  query.forEach{(key,value)->url.addQueryParameter(key,value)}
  ranges.forEach{url.addQueryParameter("ranges",it)}
  val builder=Request.Builder().url(url.build()).header("Authorization","Bearer ${accessToken()}")
  if(body!=null){
   val bytes=body.toString().toByteArray()
   require(bytes.size<=SheetBatches.MAX_BYTES){"SHEETS_BATCH_TOO_LARGE"}
   builder.post(CloudNetwork.oneShot(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())))
  }
  return response(builder.build(),operation,writing=path==":batchUpdate"){response->
   if(!response.isSuccessful)throw problem(response)
   check(active()){"SHEETS_ACCESS_CHANGED"}
   // Writes are confirmed by reading the stored rows and marker, including after an empty receipt.
   val result=when{
    path==":getByDataFilter"->{
     val source=response.body?.source()?:throw IOException()
     if(source.request(3L*1024*1024+1))throw LargeLibrary()
     JSONObject(source.readUtf8())
    }
    body!=null->JSONObject()
    else->JSONObject(response.body?.string()?:throw IOException())
   }
   decode(result)
  }
 }
 private fun <T> response(request:Request,operation:SheetWireOperation,writing:Boolean=false,block:(Response)->T):T{
  var retried=false
  while(true){
   val report=trace
   val attempt=report?.let{SheetWireAttempt(operation,retried)}
   try{
    if(pace)SheetsNetwork.pace(active,lowPriority)
    val sent=if(attempt==null)request else request.newBuilder().tag(SheetWireAttempt::class.java,attempt).build()
    val call=transport.newCall(sent)
    if(!SheetsNetwork.add(call,owner,permit))throw IOException("SHEETS_ACCESS_CHANGED")
    synchronized(ownCalls){ownCalls.add(call)}
    try{
     check(active()){"SHEETS_ACCESS_CHANGED"}
     // Credentials, pacing and even previous batch readbacks can take long enough
     // for a rename, identity correction or consent withdrawal to invalidate the body.
     if(writing){
      if(!beforeWrite())throw SheetsSourceChanged()
      check(active()){"SHEETS_ACCESS_CHANGED"}
     }
     attempt?.start()
     return call.execute().use{response->attempt?.received(response);block(response)}
    }catch(error:IOException){
     attempt?.failed(error,call.isCanceled())
     // Never replay a mutation. SheetsPublish and initialize reconcile ambiguous writes by reading back.
     if(retried || !transientSheetsTls(error) || call.isCanceled() || !active())throw error
     transport=client.newBuilder().connectionPool(ConnectionPool())
      .protocols(listOf(Protocol.HTTP_1_1)).build()
     if(writing)throw error
     retried=true
    }finally{SheetsNetwork.remove(call);synchronized(ownCalls){ownCalls.remove(call)}}
   }catch(error:Throwable){
    attempt?.failed(error)
    throw error
   }finally{
    // Run outside both cancellation registries. A diagnostic failure must never replay or fail a call.
    if(report!=null && attempt!=null)runCatching{report(attempt.event(writing))}
   }
  }
 }
 fun libraryGrid(tabs:Set<String>,page:GridPage?=null):JSONObject {
  val filters=JSONArray()
  for(tab in tabs.sorted()){
   val grid=JSONObject().put("sheetId",tab.toInt())
   if(page!=null){
    require(page.tab==tab)
    grid.put("startRowIndex",page.start-1).put("endRowIndex",page.end)
   }
   filters.put(JSONObject().put("gridRange",grid))
  }
  val fields="spreadsheetId,properties(title),sheets(properties(sheetId,title,gridProperties(rowCount)),data(startRow,startColumn,rowData(values(formattedValue))))"
  return request(SheetWireOperation.LIBRARY_GRID,":getByDataFilter",mapOf("fields" to fields),JSONObject().put("dataFilters",filters))
 }
 fun metadata():JSONObject=metadata(SheetWireOperation.METADATA)
 private fun metadata(operation:SheetWireOperation):JSONObject=request(operation,query=mapOf("fields" to "spreadsheetId,properties(title),sheets(properties(sheetId,title,gridProperties(rowCount))),namedRanges(namedRangeId,name)"))
 /** Each request uses the credential and revocable permit bound to this workbook. */
 fun batchValues(id:String,ranges:List<String>)=batchValues(id,ranges,SheetWireOperation.BATCH_VALUES)
 private fun batchValues(id:String,ranges:List<String>,operation:SheetWireOperation):List<List<List<String>>>{
  require(id==spreadsheet){"SHEETS_ACCESS_CHANGED"}
  val output=ArrayList<List<List<String>>>(ranges.size)
  for(page in SheetBatches.ranges(id,ranges)){
   val rows=requestDecoded(operation,"values:batchGet",ranges=page){result->
    val data=result.getJSONArray("valueRanges")
    check(data.length()==page.size){"SHEETS_READBACK_CONFLICT"}
    List(page.size){i->
     val cells=data.getJSONObject(i).optJSONArray("values")
     if(cells==null)emptyList() else List(cells.length()){r->
      val row=cells.getJSONArray(r)
      List(row.length()){c->row.getString(c)}
     }
    }
   }
   output.addAll(rows)
  }
  return output
 }
 private fun sheet(meta:JSONObject,versions:Boolean):JSONObject?=meta.optJSONArray("sheets")?.let{array->
  (0 until array.length()).map{array.getJSONObject(it).getJSONObject("properties")}.singleOrNull{it.getString("title")==tabs.getValue(versions)}}
 fun values(range:String):List<List<String>>{
  // Range remains one URL path segment, never interpreted as an additional host/path.
  return requestDecoded(SheetWireOperation.VALUES,"values/$range"){result->
   val rows=result.optJSONArray("values")?:return@requestDecoded emptyList()
   List(rows.length()){i->val row=rows.getJSONArray(i);List(row.length()){j->row.getString(j)}}
  }
 }
 private fun cellRows(rows:List<List<String>>)=JSONArray(rows.map{row->JSONObject().put("values",JSONArray(row.map{JSONObject().put("userEnteredValue",JSONObject().put("stringValue",it))}))})
 private fun verifyHeaders(kinds:List<Boolean>){
  val headers=batchValues(spreadsheet,kinds.map{"'${tabs.getValue(it)}'!A1:L1"})
  check(headers.all{it.singleOrNull()==SheetsPublish.headers}){"SHEETS_HEADERS_CONFLICT"}
 }
 /** Probe only existing metadata and header rows. Never create a worksheet during a connection check. */
 fun checkConnection():String{
  val meta=metadata()
  val present=tabs.keys.filter{sheet(meta,it)!=null}
  verifyHeaders(present)
  return if(present.size==tabs.size)"已连接，收件箱表头正常。写入以实际同步结果为准。"
    else "已连接，首次同步时将创建缺少的工作表。"
 }

 // A single-use initialization snapshot. A write attempt always discards it, including an unknown outcome.
 private var initial:Index?=null
 private val boundIds=mutableMapOf<Boolean,Int>()
 private val usedRows=mutableMapOf<Boolean,Int>()
 private data class Index(val keys:Map<Boolean,List<String>>,val markers:Set<String>)
 fun initialize(){
  initial=null
  var meta=metadata()
  val existing=tabs.keys.filter{sheet(meta,it)!=null}
  if(existing.size==tabs.size){initial=index(meta,tabs.keys.toList(),true);return}
  verifyHeaders(existing)
  val requests=JSONArray()
  val sheets=meta.optJSONArray("sheets")?:JSONArray()
  val occupiedIds=(0 until sheets.length()).mapTo(mutableSetOf()){
   sheets.getJSONObject(it).getJSONObject("properties").getInt("sheetId")
  }
  for((versions,title)in tabs){
   if(versions in existing)continue
   var id=if(versions)1842070101 else 1842070102
   while(!occupiedIds.add(id))id++
   requests.put(JSONObject().put("addSheet",JSONObject().put("properties",JSONObject().put("sheetId",id).put("title",title))))
   requests.put(JSONObject().put("appendCells",JSONObject().put("sheetId",id).put("rows",cellRows(listOf(SheetsPublish.headers))).put("fields","userEnteredValue")))
  }
  try{
   request(SheetWireOperation.CREATE_TABS,":batchUpdate",body=JSONObject().put("requests",requests))
  }catch(error:IOException){
   if(error is SheetsSourceChanged)throw error
   if(error is SheetsProblem && error.status in 400..499 && error.status !in setOf(400,408,409))throw error
   if(!active())throw error
   val observed=metadata(SheetWireOperation.READBACK_META)
   if(tabs.keys.any{sheet(observed,it)==null})throw error
   initial=index(observed,tabs.keys.toList(),true,readback=true)
   return
  }
  meta=metadata(SheetWireOperation.READBACK_META)
  initial=index(meta,tabs.keys.toList(),true,readback=true)
 }

 private fun markerIds(meta:JSONObject):Set<String>{
  val ranges=meta.optJSONArray("namedRanges")?:return emptySet()
  val result=mutableSetOf<String>()
  for(i in 0 until ranges.length()){
   val range=ranges.getJSONObject(i)
   val id=range.getString("namedRangeId")
   if(id.startsWith("tj_"))result+=id.removePrefix("tj_")
  }
  return result
 }

 /** Header and key column share one batchGet. Rebinding a tab name to another sheet cannot redirect an append. */
 private fun index(meta:JSONObject,kinds:List<Boolean>,requireTabs:Boolean,readback:Boolean=false):Index{
  val present=mutableListOf<Boolean>()
  val columns=mutableListOf<Boolean>()
  val headers=mutableListOf<String>()
  val keys=mutableListOf<String>()
  for(kind in kinds){
   val props=sheet(meta,kind)
   if(props==null){
    check(!requireTabs && kind !in boundIds){"SHEETS_HEADERS_CONFLICT"}
    continue
   }
   val id=props.getInt("sheetId")
   check(boundIds.getOrPut(kind){id}==id){"SHEETS_HEADERS_CONFLICT"}
   val count=props.getJSONObject("gridProperties").getInt("rowCount")
   require(count in 1..200_000){"SHEETS_ROW_LIMIT"}
   val title=tabs.getValue(kind)
   present+=kind;headers+="'$title'!A1:L1"
   if(count>1){columns+=kind;keys+="'$title'!A2:A$count"}
  }
  val values=batchValues(spreadsheet,headers+keys,if(readback)SheetWireOperation.READBACK_INDEX else SheetWireOperation.BATCH_VALUES)
  for(i in present.indices)check(values[i].singleOrNull()==SheetsPublish.headers){"SHEETS_HEADERS_CONFLICT"}
  val byKind=columns.mapIndexed{index,kind->
   kind to values[headers.size+index].map{it.firstOrNull().orEmpty()}
  }.toMap()
  for(kind in present)usedRows[kind]=1+byKind[kind].orEmpty().size
  return Index(byKind,markerIds(meta))
 }

 override fun marked(key:String):Boolean=key in markerIds(metadata(SheetWireOperation.READBACK_META))
 override fun read(group:SheetsGroup)=readMany(listOf(group))[group.key].orEmpty()
 override fun readMany(groups:List<SheetsGroup>):Map<String,List<List<String>>>{
  val snapshot=observe(groups,false)
  for(group in groups)check(group.key !in snapshot.markers.orEmpty() || !snapshot.rows[group.key].isNullOrEmpty()){
   "SHEETS_MARKER_WITHOUT_DATA"
  }
  return snapshot.rows
 }

 override fun observe(groups:List<SheetsGroup>,opening:Boolean):SheetObservation{
  if(groups.isEmpty())return SheetObservation(emptyMap(),emptySet())
  val cached=initial
  initial=null
  val index=if(opening&&cached!=null)cached else index(metadata(SheetWireOperation.READBACK_META),groups.map{it.versions}.distinct(),opening,readback=true)
  val wanted=groups.associateBy{it.key}
  val result=mutableMapOf<String,MutableList<List<String>>>()
  val positions=mutableListOf<Pair<Boolean,Int>>()
  for((kind,keys)in index.keys)for((position,key)in keys.withIndex()){
   val group=wanted[key]?:continue
   check(group.versions==kind){"SHEETS_READBACK_CONFLICT"}
   positions+=kind to position
  }
  for(page in positions.chunked(80)){
   val ranges=mutableListOf<Pair<Boolean,IntRange>>()
   for((kind,position)in page){
    val last=ranges.lastOrNull()
    if(last!=null&&last.first==kind&&last.second.last+1==position)
     ranges[ranges.lastIndex]=kind to (last.second.first..position)
    else ranges+=kind to (position..position)
   }
   val rows=batchValues(spreadsheet,ranges.map{(kind,range)->"'${tabs.getValue(kind)}'!A${range.first+2}:L${range.last+2}"},SheetWireOperation.READBACK_ROWS)
   for((i,pair)in ranges.withIndex()){
    val (kind,range)=pair
    check(rows[i].size==range.last-range.first+1){"SHEETS_READBACK_CONFLICT"}
    for((offset,row)in rows[i].withIndex()){
     val key=index.keys.getValue(kind)[range.first+offset]
     check(row.size<=12&&row.firstOrNull()==key){"SHEETS_READBACK_CONFLICT"}
     val found=result.getOrPut(key){mutableListOf()}
     check(found.size<wanted.getValue(key).rows.size){"SHEETS_READBACK_CONFLICT"}
     found.add(row+List(12-row.size){""})
    }
   }
  }
  return SheetObservation(result,index.markers)
 }

 private fun changes(group:SheetsGroup,id:Int):JSONArray{
  val append=JSONObject().put("appendCells",JSONObject().put("sheetId",id).put("rows",cellRows(group.rows)).put("fields","userEnteredValue"))
  val anchor=JSONObject().put("sheetId",id).put("startRowIndex",0).put("endRowIndex",1).put("startColumnIndex",0).put("endColumnIndex",1)
  val marker=JSONObject().put("namedRangeId","tj_${group.key}").put("name","TJ_${group.key}").put("range",anchor)
  return JSONArray().put(append).put(JSONObject().put("addNamedRange",JSONObject().put("namedRange",marker)))
 }
 override fun batches(groups:List<SheetsGroup>)=SheetBatches.writes(groups){group->
  changes(group,boundIds.getValue(group.versions)).toString().toByteArray().size
 }
 override fun create(group:SheetsGroup){
  if(group.versions !in boundIds)boundIds[group.versions]=checkNotNull(sheet(metadata(),group.versions)).getInt("sheetId")
  createMany(listOf(group))
 }
 override fun createMany(groups:List<SheetsGroup>){
  require(groups.isNotEmpty() && (groups.size==1 || groups.none{it.versions}))
  val used=usedRows[groups.first().versions]?:1
  require(groups.sumOf{it.rows.size}<=200_000-used){"SHEETS_ROW_LIMIT"}
  initial=null
  val requests=JSONArray()
  for(group in groups){
   val pair=changes(group,boundIds.getValue(group.versions))
   requests.put(pair.getJSONObject(0)).put(pair.getJSONObject(1))
  }
  val operation=if(groups.first().versions)SheetWireOperation.WRITE_VERSION else SheetWireOperation.WRITE_PARTS
  request(operation,":batchUpdate",body=JSONObject().put("requests",requests))
 }
}

internal object SheetsNetwork{
 private val calls=mutableMapOf<Call,String?>()
 private val requests=SheetRequestPacer()
 private var accessEpoch=0L
 fun pace(active:()->Boolean,lowPriority:Boolean=false)=requests.await(active,lowPriority)
 @Synchronized fun permit():Long=accessEpoch
 @Synchronized fun allows(permit:Long):Boolean=permit==accessEpoch
 @Synchronized fun add(call:Call,owner:String?,permit:Long?):Boolean{
  if(permit!=null&&permit!=accessEpoch)return false
  calls[call]=owner
  return true
 }
 @Synchronized fun remove(call:Call){calls.remove(call)}
 fun cancel(owner:String?=null){
  val canceled=synchronized(this){
   if(owner==null)accessEpoch++
   calls.filterValues{owner==null||it==owner}.keys.toList()
  }
  canceled.forEach{it.cancel()}
 }
}
