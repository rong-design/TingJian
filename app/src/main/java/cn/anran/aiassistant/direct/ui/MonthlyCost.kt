package cn.anran.aiassistant.direct.ui

import java.math.BigDecimal
import java.math.RoundingMode

/** Only local quantities are used. Rates belong to the user, never to the service configuration. */
internal data class ContractRates(
    val streaming:BigDecimal, val file:BigDecimal, val input:BigDecimal, val output:BigDecimal,
    val alert:BigDecimal?=null
) {
    fun fields()=listOf(streaming,file,input,output,alert).map{it?.toPlainString().orEmpty()}
    fun encode()=fields().joinToString("|")

    companion object {
        const val PREF="usage_rates_v1"
        const val NOTICED_MONTH="usage_rates_noticed"
        private val number=Regex("[0-9]{1,8}(?:[.][0-9]{1,6})?")
        fun parse(raw:String?):ContractRates? {
            val values=raw?.split('|')?:return null
            if(values.size!=5 || values.take(4).any{!number.matches(it)})return null
            val threshold=values.last()
            if(threshold.isNotEmpty()&&(!number.matches(threshold)||threshold.toBigDecimal().signum()<=0||threshold.substringAfter('.',"").length>2))return null
            val prices=values.take(4).map{it.toBigDecimal()}
            return ContractRates(prices[0],prices[1],prices[2],prices[3],threshold.toBigDecimalOrNull())
        }
    }
}

internal data class MonthTotals(
    val streamingSeconds:Double,val fileSeconds:Double,val requests:Long,
    val input:Double,val output:Double,val incomplete:Boolean
){
    fun estimate(prices:ContractRates?):CostBreakdown? {
        if(prices==null||incomplete||listOf(streamingSeconds,fileSeconds,input,output).any{!it.isFinite()||it<0})return null
        fun speech(count:Double,rate:BigDecimal)=count.toBigDecimal().multiply(rate).divide(BigDecimal(3600),10,RoundingMode.HALF_UP)
        return CostBreakdown(speech(streamingSeconds,prices.streaming),speech(fileSeconds,prices.file),
            (input.toBigDecimal()*prices.input+output.toBigDecimal()*prices.output).movePointLeft(6))
    }
}

internal data class CostBreakdown(val live:BigDecimal,val file:BigDecimal,val text:BigDecimal) {
    val audio get()=live+file
    val total get()=audio+text
    fun reached(rates:ContractRates):Boolean=rates.alert?.let{total>=it}==true
}

/** Request and token events can be written separately. Never charge incomplete or orphaned rows. */
internal class MonthCounter {
    private var streaming=0.0
    private var file=0.0
    private var calls=0L
    private var input=0.0
    private var output=0.0
    private var incomplete=false
    private val flags=HashMap<String,Int>()

    fun add(provider:String,kind:String,id:String,unit:String,amount:Double,status:String){
        if(!amount.isFinite()||amount<0){incomplete=true;return}
        if(provider=="volc_asr"){
            if(unit!="submitted_audio_seconds_estimate")return
            when(kind){
                "realtime_audio","wake_audio" -> streaming+=amount
                "file_audio","file_identity_audio" -> file+=amount
                else -> incomplete=true
            }
            return
        }
        if(provider!="ark")return
        val bit=when(unit){
            "request_attempt_count","request_count" -> {if(amount!=1.0)incomplete=true;calls++;1}
            "prompt_tokens","input_tokens" -> {input+=amount;2}
            "completion_tokens","output_tokens" -> {output+=amount;4}
            else -> return
        }
        if(bit!=1&&status!="PROVIDER_REPORTED")incomplete=true
        val key=when{
            bit!=1 -> id.substringBeforeLast(':')
            id.endsWith(":request_count") -> id.removeSuffix(":request_count")
            id.endsWith(":request") -> id.removeSuffix(":request")
            else -> id
        }
        val old=flags[key]?:0
        if((old and bit)!=0)incomplete=true
        flags[key]=old or bit
    }

    fun totals()=MonthTotals(streaming,file,calls,input,output,incomplete||flags.values.any{it!=7})
}
