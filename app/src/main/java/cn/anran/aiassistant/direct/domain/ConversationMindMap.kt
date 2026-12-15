package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.SummaryCitation
import cn.anran.aiassistant.direct.summary.SummaryClaimPolicy
import cn.anran.aiassistant.direct.summary.summaryItemCitations
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.ArrayDeque
import java.util.UUID

internal data class MindMapSource(val recordingId: String, val turnId: String, val revision: Int)
internal data class MindMapNode(
    val id: String,
    val parentId: String?,
    val title: String,
    val sources: List<MindMapSource> = emptyList(),
)

/** A saved tree is independent of the summary it was initially derived from. */
internal class ConversationMindMap private constructor(
    val summaryId: String?,
    val nodes: List<MindMapNode>,
) {
    val root = nodes.single { it.parentId == null }
    private val byId = nodes.associateBy { it.id }
    private val children = nodes.groupBy { it.parentId }

    init {
        require(byId.size == nodes.size && nodes.size <= MAX_NODES)
        require(root.sources.isEmpty() && (summaryId != null || nodes.none { it.sources.isNotEmpty() }))
        val pending = ArrayDeque<Pair<String, Int>>()
        val reached = HashSet<String>()
        pending.add(root.id to 0)
        while (pending.isNotEmpty()) {
            val (id, depth) = pending.removeFirst()
            require(depth <= MAX_DEPTH && reached.add(id))
            children[id].orEmpty().forEach { pending.add(it.id to depth + 1) }
        }
        require(reached.size == nodes.size) { "All nodes must belong to the conversation tree" }
    }

    fun hasSource(nodeId: String, source: MindMapSource): Boolean = byId[nodeId]?.sources?.contains(source) == true

    fun rename(id: String, title: String): ConversationMindMap {
        require(id in byId)
        return ConversationMindMap(summaryId, nodes.map { if (it.id == id) it.copy(title = validTitle(title)) else it })
    }

    fun addChild(parentId: String, title: String, id: String = UUID.randomUUID().toString()): ConversationMindMap {
        require(parentId in byId && id !in byId)
        return ConversationMindMap(summaryId, nodes + MindMapNode(validId(id), parentId, validTitle(title)))
    }

    fun removeBranch(id: String): ConversationMindMap {
        require(id != root.id && id in byId)
        val pending = ArrayDeque<String>()
        val removed = HashSet<String>()
        pending.add(id)
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            removed.add(current)
            children[current].orEmpty().forEach { pending.add(it.id) }
        }
        return ConversationMindMap(summaryId, nodes.filterNot { it.id in removed })
    }

    fun encode(): String = JSONObject()
        .put("version", 1)
        .put("summaryId", summaryId ?: JSONObject.NULL)
        .put("nodes", JSONArray(nodes.map { node ->
            JSONObject().put("id", node.id).put("parentId", node.parentId ?: JSONObject.NULL)
                .put("title", node.title).put("sources", JSONArray(node.sources.map { source ->
                    JSONObject().put("recordingId", source.recordingId).put("turnId", source.turnId)
                        .put("revision", source.revision)
                }))
        })).toString().also { require(it.length <= MAX_JSON) }

    companion object {
        const val MAX_NODES = 300
        const val MAX_DEPTH = 24
        private const val MAX_TITLE = 200
        private const val MAX_JSON = 1024 * 1024

        fun empty(title: String): ConversationMindMap =
            ConversationMindMap(null, listOf(MindMapNode("root", null, validTitle(title))))

        /** Call with the existing summary repository's validated final result. */
        fun fromCheckedSummary(title: String, summaryId: String, result: JSONObject): ConversationMindMap {
            val checkedId = validId(summaryId)
            val labels = listOf("会话摘要", "已定事项", "未决问题", "待办", "人物")
            val nodes = mutableListOf(MindMapNode("root", null, validTitle(title)))
            SummaryPolicy.fields.zip(labels).forEach { (field, label) ->
                val items = result.getJSONArray(field)
                val visible = SummaryClaimPolicy.itemIndices(field, items)
                if (visible.isEmpty()) return@forEach
                nodes += MindMapNode(field, "root", label)
                visible.forEach { i ->
                    val item = items.getJSONObject(i)
                    val sources = summaryItemCitations(result, "$field:$i").map(::sourceOf).distinct()
                    require(sources.size in 1..3)
                    val text = item.getString("text").replace(Regex("\\s+"), " ").trim()
                    val limit = minOf(MAX_TITLE, text.length)
                    val end = if (limit < text.length && Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
                    nodes += MindMapNode("$field:$i", field, validTitle(text.substring(0, end)), sources)
                }
            }
            return ConversationMindMap(checkedId, nodes.toList())
        }

        private fun sourceOf(citation: SummaryCitation): MindMapSource =
            MindMapSource(validId(citation.recording), validTurn(citation.source.substringBefore("#part:")), citation.revision)

        fun decode(encoded: String): ConversationMindMap {
            checkJsonDepth(encoded)
            val input = JSONTokener(encoded)
            val json = input.nextValue() as? JSONObject ?: error("Expected a map document")
            while (input.more()) require(input.next() in " \r\n\t") { "Extra data after the map" }
            require(json.keys().asSequence().toSet() == setOf("version", "summaryId", "nodes") && json.get("version") == 1)
            val rows = json.getJSONArray("nodes")
            require(rows.length() in 1..MAX_NODES)
            val nodes = (0 until rows.length()).map { i ->
                val row = rows.getJSONObject(i)
                require(row.keys().asSequence().toSet() == setOf("id", "parentId", "title", "sources"))
                val anchors = row.getJSONArray("sources")
                require(anchors.length() <= 3)
                val sources = (0 until anchors.length()).map { j ->
                    val source = anchors.getJSONObject(j)
                    require(source.keys().asSequence().toSet() == setOf("recordingId", "turnId", "revision"))
                    val revision = source.get("revision")
                    require(revision is Int && revision > 0)
                    MindMapSource(validId(string(source, "recordingId")), validTurn(string(source, "turnId")), revision)
                }
                require(sources.distinct().size == sources.size)
                val parent = if (row.isNull("parentId")) null else validId(string(row, "parentId"))
                MindMapNode(validId(string(row, "id")), parent, validTitle(string(row, "title")), sources)
            }
            return ConversationMindMap(if (json.isNull("summaryId")) null else validId(string(json, "summaryId")), nodes)
        }

        private fun string(row: JSONObject, key: String) =
            row.get(key) as? String ?: error("Map field must be text")

        // JSONObject parses nested containers recursively, so bound nesting before calling it.
        private fun checkJsonDepth(payload: String) {
            require(payload.length <= MAX_JSON && '\u0000' !in payload)
            var depth = 0
            var index = 0
            val whitespace = " \r\n\t"
            val literalEnd = "$whitespace,]}"
            while (index < payload.length) {
                when (val token = payload[index++]) {
                    '"' -> {
                        var closed = false
                        while (index < payload.length) {
                            when (val char = payload[index++]) {
                                '"' -> { closed = true; break }
                                '\\' -> {
                                    require(index < payload.length && payload[index] in "\"\\/bfnrtu")
                                    index++
                                }
                                else -> require(char >= ' ')
                            }
                        }
                        require(closed)
                    }
                    '{', '[' -> { depth++; require(depth <= 5) }
                    '}', ']' -> { depth--; require(depth >= 0) }
                    in '0'..'9' -> {
                        val firstDigit = index
                        while (index < payload.length && payload[index] in '0'..'9') index++
                        require(token != '0' || index == firstDigit)
                        require(index == payload.length || payload[index] in literalEnd)
                    }
                    'n' -> {
                        require(payload.startsWith("ull", index))
                        index += 3
                        require(index == payload.length || payload[index] in literalEnd)
                    }
                    ':', ',', in whitespace -> Unit
                    else -> error("Unexpected JSON syntax")
                }
            }
            require(depth == 0)
        }

        private fun validId(value: String) = value.also { require(it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl)) }
        private fun validTurn(value: String) = value.also { require(it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl)) }
        private fun validTitle(value: String) = value.trim().also {
            require(it.length in 1..MAX_TITLE && it.none(Char::isISOControl))
        }
    }
}
