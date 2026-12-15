package cn.anran.aiassistant.direct.capture

import android.database.Cursor
import cn.anran.aiassistant.direct.data.CaptureGap
import org.json.JSONArray
import org.json.JSONObject

object GapCatalog {
 const val QUERY="SELECT * FROM capture_gaps WHERE logicalId=? OR beforeRecordingId IN (SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?) OR afterRecordingId IN (SELECT id FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=?) ORDER BY startedAt,id LIMIT 1001"
 fun read(logical:String,query:(String,Array<String>)->Cursor):JSONArray {
  val result=JSONArray();query(QUERY,arrayOf(logical,logical,logical)).use{cursor->while(cursor.moveToNext()){
   require(result.length()<1000){"CAPTURE_GAP_COVERAGE_CAPACITY"}
   val item=JSONObject();for(index in 0 until cursor.columnCount){item.put(cursor.getColumnName(index),when(cursor.getType(index)){Cursor.FIELD_TYPE_NULL->JSONObject.NULL;Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)})}
   GapPolicy.parse(item);result.put(item)
  }};return result
 }
 /** Runtime permissions, imported generation and display state do not change historical facts. */
 fun fingerprint(gaps:JSONArray):JSONArray=JSONArray().also{out->for(i in 0 until gaps.length()){
  val copy=JSONObject(gaps.getJSONObject(i).toString());for(key in listOf("state","generation","revision","clockId","startElapsed","endElapsed","createdAt"))copy.remove(key);out.put(copy)
 }}
 fun notice(gaps:JSONArray):String {
  if(gaps.length()==0)return "没有已记录的采集中断；不代表硬件连续性已经验证"
  val rows=(0 until gaps.length()).map{GapPolicy.parse(gaps.getJSONObject(it))};val unknown=rows.count{it.durationMs==null};val open=rows.count{it.endedAt==null}
  return "记录 ${rows.size} 条采集中断观测，其中 $unknown 次时长未确认、$open 次结束边界未确认；总结仅覆盖保存的原话，不能推断缺口内容"
 }
}
