package cn.anran.aiassistant.direct.capture

import android.content.Context
import cn.anran.aiassistant.direct.sheets.LibraryAddress
import cn.anran.aiassistant.direct.sheets.SheetsLibrary
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.SearchPolicy
import cn.anran.aiassistant.direct.domain.ConversationQuoteQuery
import cn.anran.aiassistant.direct.domain.ConversationQuoteSearch
import cn.anran.aiassistant.direct.domain.ConversationQuoteHit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine

internal enum class WakeHistoryCollection { CONVERSATIONS, LIBRARY }
internal enum class WakeHistoryState { NEEDS_KEYWORD, NEEDS_PERMISSION, NO_MATCH, FOUND, UNAVAILABLE }
internal data class WakeHistoryQuery(val collection: WakeHistoryCollection, val terms: String)
internal data class WakeHistorySource(
    val title: String,
    val time: Long,
    val conversation: String? = null,
    val airtable: LibraryAddress? = null,
    val quote: ConversationQuoteHit? = null,
)

/** Private search runs against the active handset libraries. Its results never enter a model request. */
internal object WakeLocalHistory {
    private val verb = "(?:搜索|查找|查询|找一下|查一下|回顾|看一下|查|找)"
    private val lead = Regex("^(?:请)?(?:帮我|给我|替我)?$verb(?:我的|本机的?|手机上的?)?\\s*")
    private val scope = listOf(
        Regex("^(?:Google Sheets(?:离线)?(?:资料)?|离线资料|知识库|资料库)(?:里面|里的|中的|里|中)?", RegexOption.IGNORE_CASE) to WakeHistoryCollection.LIBRARY,
        Regex("^(?:历史录音|历史会话|历史会议|会议记录|对话记录|录音历史|聊天记录|历史)(?:里面|里的|中的|里|中)?") to WakeHistoryCollection.CONVERSATIONS,
    )

    fun query(question: String): WakeHistoryQuery? {
        val phrase = question.trim()
        val prefix = lead.find(phrase)
        val supplied = prefix?.let { phrase.substring(it.range.last + 1) }
        val explicit = supplied?.let { text -> scope.firstNotNullOfOrNull { (pattern, collection) ->
            pattern.find(text)?.let { it to collection }
        } }
        if (supplied == null || explicit == null) return if (naturalQuote(phrase))
            WakeHistoryQuery(WakeHistoryCollection.CONVERSATIONS, phrase) else null
        val (source, collection) = explicit
        val terms = supplied.substring(source.range.last + 1).trim(' ', '：', ':', '，', ',', '、')
            .removePrefix("关于").trim().trimEnd('。', '？', '?', '！', '!')
            .removeSuffix("的吗").removeSuffix("吗").removeSuffix("的相关记录").removeSuffix("的资料").trim()
        if (terms.length !in 2..80 || terms.any { it.isISOControl() || it in "；;。？?!！" }) return null
        if (terms.none { it.isLetterOrDigit() }) return null
        return WakeHistoryQuery(collection, terms)
    }

    fun naturalQuote(phrase: String): Boolean = ConversationQuoteQuery.parse(phrase)?.let {
        it.name != null && it.keyword.isNotBlank() && (it.from != 0L || it.asksDate)
    } == true

    fun conversationResults(context: Context, generation: Long, query: WakeHistoryQuery): Flow<List<WakeHistorySource>> {
        require(query.collection == WakeHistoryCollection.CONVERSATIONS)
        val parsed = requireNotNull(ConversationQuoteQuery.parse(query.terms))
        val quotes = ConversationQuoteSearch.results(context, parsed, generation, 5).map { hits ->
            hits.map { hit -> WakeHistorySource(hit.title, hit.spokenAt, conversation = hit.logicalId, quote = hit) }
        }
        if (parsed.structured) return quotes
        val meetings = LocalStore.get(context).business().history(SearchPolicy.like(query.terms), 0, Long.MAX_VALUE,
            "", null, generation, false, 12).map { rows ->
            rows.asSequence().filter { it.endedAt != null && it.samples > 0 }
                .map { WakeHistorySource(it.title.ifBlank { "会话记录" }.take(140), it.startedAt, conversation = it.logicalId) }
                .take(5).toList()
        }.distinctUntilChanged()
        return combine(quotes, meetings) { hits, titles ->
            (hits + titles.filter { group -> hits.none { it.conversation == group.conversation } }).take(5)
        }.distinctUntilChanged()
    }

    fun airtableResults(context: Context, generation: Long, query: WakeHistoryQuery, visibility: Long): List<WakeHistorySource> {
        require(query.collection == WakeHistoryCollection.LIBRARY)
        return SheetsLibrary.search(context,query.terms,5)
            .map { hit -> WakeHistorySource(hit.title.ifBlank { "离线资料" }.take(140), hit.syncedAt,
                airtable = LibraryAddress(hit.base, hit.table, hit.record)) }
    }

    fun failure(collection: WakeHistoryCollection, cause: Exception): String = when (collection) {
        WakeHistoryCollection.CONVERSATIONS -> "本机历史暂时无法读取。"
        WakeHistoryCollection.LIBRARY -> "本次知识库调用失败：" + when (cause.message) {
            "AIRTABLE_NOT_CONFIGURED" -> "尚未配置资料库。"
            "AIRTABLE_OFFLINE_NOT_READY" -> "当前授权范围还没有可用的离线副本。"
            "AIRTABLE_ACCESS_CHANGED" -> "资料库授权已变化。"
            else -> "离线资料暂时无法读取。"
        }
    }
}
