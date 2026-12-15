package cn.anran.aiassistant.direct.maintenance
import org.json.*
object JsonCanonical {
 fun encode(item:Any?):String=when(item){null,JSONObject.NULL->"null";is JSONObject->item.keys().asSequence().toList().sorted().joinToString(",","{","}"){JSONObject.quote(it)+":"+encode(item.get(it))};is JSONArray->(0 until item.length()).joinToString(",","[","]"){encode(item.get(it))};is String->JSONObject.quote(item);is Boolean,is Number->item.toString();else->error("UNSUPPORTED_JSON")}
 fun configuration(json:JSONObject)=listOf("profiles","userRules","selection","background","userTerms").joinToString("|"){encode(json.get(it))}
}
