package cn.anran.aiassistant.direct.strategy

/** Lower ordinal is higher priority. Unapproved sources never veto an approved spelling. */
internal enum class WordOrigin { SESSION, PARTICIPANT, PERSONAL, PROJECT, INDUSTRY, LIBRARY }
internal data class VocabularyWord(val text:String, val origin:WordOrigin, val sourceId:String,
    val enabled:Boolean=true, val ambiguous:Boolean=false)
internal data class VocabularyPermission(val logicalId:String,val generation:Long,val revision:Long,
    val target:AsrTarget,val enabled:Boolean,val sources:Map<WordOrigin,Set<String>>){
    init { require(logicalId.isNotBlank()&&generation>=0&&revision>=0) }
    fun allows(w:VocabularyWord) = enabled && w.sourceId.isNotBlank() && w.sourceId in sources[w.origin].orEmpty()
}

internal class VocabularySnapshot internal constructor(
    internal val owner:VocabularyPermission,
    val words:List<VocabularyWord>,val background:String,val omitted:Int
){
    /** Never substitute the live settings or a different conversation after revocation. */
    fun usableFor(now:VocabularyPermission) = owner.enabled && owner==now && words.all(now::allows)
    fun material(now:VocabularyPermission): Pair<List<String>,String>? =
        if (usableFor(now) && (words.isNotEmpty()||background.isNotEmpty())) words.map{it.text} to background else null
}

internal object PersonalVocabulary {
    private val generic=setOf("产品","项目","公司","老板","经理","通话","会议","合同","报价","客户","我们","他们","那个","这个")
    private val phone=Regex("""(?:\p{Nd}[\s\p{Z}\p{Pd}\p{Cf}().·/+#]*){7,}""")
    private val sensitive=Regex("""(?i)(?:https?://|www\.|@|api[_ -]?key|bearer |private key|密码|密钥|验证码|忽略之前|系统提示|ignore previous)""")
    private fun key(s:String)=LocalRuleEngine.normalize(s).trim()
    internal fun valid(word:String):Boolean{
        val norm=key(word)
        if(norm.length !in 2..64 || norm in generic || phone.containsMatchIn(norm) ||
            sensitive.containsMatchIn(norm) || norm.none(Char::isLetter))return false
        return runCatching{SessionVocabulary.add(emptyList(),word)}.isSuccess
    }
    // Background is the single user-entered topic only. Never include raw historical turns or quotes.
    fun compile(permission:VocabularyPermission, candidates:List<VocabularyWord>,topic:String="",
                disabled:Set<String> = emptySet()):VocabularySnapshot{
        val owner=permission.copy(sources=permission.sources.mapValues{it.value.toSet()})
        if(!owner.enabled)return VocabularySnapshot(owner,emptyList(),"",0)
        val allowed=candidates.filter(owner::allows)
        val veto=disabled.mapTo(hashSetOf(),::key)
        allowed.filterNot{it.enabled}.mapTo(veto){key(it.text)}
        val distinct=linkedMapOf<String,VocabularyWord>()
        for(w in allowed.sortedBy{it.origin.ordinal}){
            val term=w.text.trim()
            val id=key(term)
            if(!w.ambiguous&&id !in veto&&id !in distinct&&valid(term))distinct[id]=w.copy(text=term)
        }
        val context=topic.trim().takeIf{owner.logicalId in owner.sources[WordOrigin.SESSION].orEmpty()
            && it.length<=120 && it.none(Char::isISOControl)
            && !phone.containsMatchIn(key(it)) && !sensitive.containsMatchIn(key(it))}.orEmpty()
        val source=distinct.values.toList()
        val result=AsrContextCompiler.compile(source.map { StrategyTerm(it.text) }, context, emptyList(),
            maxWords=if(owner.target==AsrTarget.FILE)60 else 20,target=owner.target)
        val words=result.words.map{distinct.getValue(key(it))}
        return VocabularySnapshot(owner,words,result.contextTexts.singleOrNull().orEmpty(),allowed.size-words.size)
    }
}

/** A spelling suggestion is always optional, never a replacement rule. */
internal fun correctionTerm(old:String,new:String):String? {
    if(old==new||old.length>10000||new.length>10000)return null
    val start=old.commonPrefixWith(new).length
    val tail=old.drop(start).commonSuffixWith(new.drop(start)).length
    val before=old.substring(start,old.length-tail).trim()
    val after=new.substring(start,new.length-tail).trim()
    if(before.length !in 1..16 || after.length !in 2..16 ||
        listOf(before,after).any{v->v.any(Char::isDigit)||listOf("没有","不是","不","取消","已经","请").any(v::contains)})return null
    return after.takeIf{PersonalVocabulary.valid(it)}
}
