package cn.anran.aiassistant.direct.phonesync

import java.text.Normalizer
import java.util.Locale

internal val callSources = linkedMapOf("PHONE" to "电话通话", "WECHAT" to "微信", "QQ" to "QQ",
    "OTHER" to "其他应用通话", "RECORDER" to "系统录音机")
internal data class SyncFolder(val id:String,val uri:String,val kind:String,val addedAt:Long)
internal data class SyncConfig(
    val enabled:Boolean=false, val generation:Long=0, val revision:Long=0,
    val folders:List<SyncFolder> = emptyList(), val sheets:Boolean=true, val wifi:Boolean=true,
    val sources:Set<String> = callSources.keys - "RECORDER", val contacts:Boolean=false,
    val timed:Boolean=true, val named:Int=120, val unknown:Int=300, val recorder:Int=300,
    val blockedIds:Set<String> = emptySet(), val blockedNumbers:Set<String> = emptySet(),
    val blockedNames:Set<String> = emptySet(), val matched:Int=60,
)

// A profile match is local directory evidence, not a claim about who is speaking.
// Store the effective millisecond boundary once for scanning and the decoded-audio check.
internal enum class SyncDuration(val title:String) {
    MATCHED("已匹配听见人物"), NAMED("有姓名"), UNKNOWN("无姓名"), RECORDER("系统录音机");

    fun seconds(config:SyncConfig):Int = when(this) {
        MATCHED -> config.matched
        NAMED -> config.named
        UNKNOWN -> config.unknown
        RECORDER -> config.recorder
    }
    fun update(config:SyncConfig, seconds:Int):SyncConfig = when(this) {
        MATCHED -> config.copy(matched=seconds)
        NAMED -> config.copy(named=seconds)
        UNKNOWN -> config.copy(unknown=seconds)
        RECORDER -> config.copy(recorder=seconds)
    }
    fun minimumMs(config:SyncConfig):Long {
        val n=seconds(config)
        if(n<0)return -1
        if(n==0 || this!=RECORDER && !config.timed)return 0
        return n*1000L
    }
    fun description(config:SyncConfig):String = when {
        seconds(config)<0 -> "全部排除"
        seconds(config)==0 -> "全部同步"
        minimumMs(config)==0L -> "不限时长"
        else -> "至少 "+seconds(config)+" 秒"
    }
}
internal data class PhoneStamp(val folder:String,val source:String,val history:Boolean,val sheets:Boolean,val generation:Long,val revision:Long)
internal data class SyncDecision(val source:String,val status:String,val reason:String,
    val people:Set<String> = emptySet(),val minimumMs:Long=0, val restriction:CallRestriction?=null)
internal enum class CallRestriction { SOURCE, CONTACT, CATEGORY, DURATION }

internal data class CallPerson(val id:String,val name:String,val aliases:List<String>,val number:String?)
internal data class CallFile(val source:String,val label:String)

internal object CallRules {
    private val prefixes = linkedMapOf("通话录音" to "PHONE","电话录音" to "PHONE","通话" to "PHONE","电话" to "PHONE",
        "微信" to "WECHAT","wechat" to "WECHAT","qq" to "QQ","录音机" to "RECORDER",
        "应用通话" to "OTHER","其他应用通话" to "OTHER")
    private val stamp = Regex("""(?:^|[\s_-]+)20\d{6}[\s_-]?\d{4}(?:\d{2})?$""")
    private val anonymous = Regex("^(?:未知|未知来电|未知号码|未知联系人|匿名|匿名来电|隐藏|隐藏号码|私密号码|私人号码|无姓名|无主叫号码|未显示|unknown|private|anonymous|restricted|[+*#0-9() -]+)$")
    private val embedded = Regex("""(?<![0-9])\+?[0-9](?:[() \-]*[0-9]){2,17}(?![0-9])""")
    fun norm(text:String) = Normalizer.normalize(text,Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        .replace(Regex("[—–－]"),"-").trim()
    fun phone(value:String):String? {
        val digits = norm(value).replace(Regex("""[\s()\-]"""),"")
        val stripped = when {
            digits.startsWith("+86") -> digits.drop(3)
            digits.startsWith("0086") -> digits.drop(4)
            digits.startsWith("00") -> "+"+digits.drop(2)
            else -> digits
        }
        return stripped.takeIf { it.matches(Regex("""\+?[0-9]{3,15}""")) }
    }
    fun parse(file:String):CallFile {
        val stem = norm(file.substringAfterLast('/')).replace(Regex("""\.[a-z0-9]{1,6}$"""),"")
        val key = prefixes.keys.firstOrNull { stem.startsWith(it) && stem.getOrNull(it.length) in listOf(' ','_','-',':','\t') }
        return CallFile(prefixes[key].orEmpty(),stem.drop(key?.length?:0).replace(stamp,"").trim(' ','_','-',':','\t'))
    }
    fun named(label:String) = label.isNotBlank() && !anonymous.matches(norm(label)) &&
        label.any(Char::isLetter) && !norm(label).contains(Regex("未知来电|隐藏号码|匿名来电"))
    fun decide(config:SyncConfig, kind:String, file:String, durationMs:Long, people:List<CallPerson>,
               explicitSource:String?=null, lookup:(String)->Boolean?={false}):SyncDecision {
        val parsed=parse(file)
        val source=explicitSource ?: parsed.source.ifEmpty { kind }
        fun review(reason:String)=SyncDecision(source,"REVIEW",reason)
        fun skip(reason:String,why:CallRestriction)=SyncDecision(source,"FILTERED",reason,restriction=why)
        if(source !in callSources || (explicitSource==null && kind!="MIXED" && kind!=source))return review("请确认录音来源")
        if(explicitSource!=null && parsed.source in callSources && explicitSource!=parsed.source)
            return review("文件名前缀与来源不一致，请手动核对")
        if(source !in config.sources)return skip("该来源已关闭",CallRestriction.SOURCE)
        if(durationMs<=0)return review("无法确认录音时长")
        val label=parsed.label
        val numbers=embedded.findAll(label).mapNotNull{phone(it.value)}.toSet()
        val number=phone(label)?:numbers.singleOrNull()
        var matched:String?=null
        val group=if(source=="RECORDER" && (kind=="RECORDER" || parsed.source=="RECORDER"))SyncDuration.RECORDER else {
            if(source=="RECORDER")return review("请使用独立录音机目录")
            if(numbers.any{it in config.blockedNumbers} || people.any{it.id in config.blockedIds && it.number in numbers})return skip("已排除的联系人",CallRestriction.CONTACT)
            if(numbers.size>1)return review("录音名称中有多个号码")
            if(number!=null && number in config.blockedNumbers || config.blockedNames.any{it.isNotEmpty() && label.contains(it)})return skip("已排除的联系人",CallRestriction.CONTACT)
            val byPhone=if(number==null)emptyList() else people.filter{it.number==number}
            val byName=if(named(label)){
                val all=people.filter { p -> (listOf(p.name)+p.aliases).any { it.length>=2 && label.contains(it) || label==it && it.isNotBlank() } }
                if(all.any{it.id in config.blockedIds})return skip("已排除的联系人",CallRestriction.CONTACT)
                all.filter{it.name==label}.ifEmpty{all.filter{label in it.aliases}.ifEmpty{all}}
            }else emptyList()
            if(byPhone.isNotEmpty() && byName.any{it !in byPhone})return review("号码与姓名指向不同人物")
            val candidates=byPhone.ifEmpty{byName}
            if(candidates.any{it.id in config.blockedIds || it.number in config.blockedNumbers || it.name in config.blockedNames})return skip("已排除的联系人",CallRestriction.CONTACT)
            if(candidates.size>1)return review("匹配到多个联系人")
            val person=candidates.singleOrNull()
            matched=person?.id
            when {
                person!=null && named(person.name) -> SyncDuration.MATCHED
                named(label) -> SyncDuration.NAMED
                number==null || !config.contacts -> SyncDuration.UNKNOWN
                else -> when(lookup(number)) {
                    true -> SyncDuration.NAMED
                    false -> SyncDuration.UNKNOWN
                    null -> return review("请核对通讯录权限或同号联系人")
                }
            }
        }
        val minimum=group.minimumMs(config)
        if(minimum<0)return skip("已排除此类录音",CallRestriction.CATEGORY)
        if(durationMs<minimum)return skip("不足 "+group.seconds(config)+" 秒",CallRestriction.DURATION)
        return SyncDecision(source,"OK","",setOfNotNull(matched),minimum)
    }
}
