package cn.anran.aiassistant.direct.publication

import java.io.IOException
import java.time.Instant

internal enum class InboxTableKind(val columns: List<Pair<String, String>>) {
    VERSIONS(listOf("key" to "singleLineText", "conversation" to "singleLineText", "status" to "singleLineText",
        "source" to "singleLineText", "time" to "singleLineText", "manifest" to "multilineText")),
    PARTS(listOf("key" to "singleLineText", "conversation" to "singleLineText", "kind" to "singleLineText",
        "version" to "singleLineText", "index" to "number", "payload" to "multilineText", "digest" to "singleLineText")),
}

internal data class InboxRow(val table: InboxTableKind, val values: Map<String, Any>, val reading: Map<String, String> = emptyMap()) {
    init {
        require(reading.values.all { it.length <= 100_000 })
        require(values.keys == table.columns.map { it.first }.toSet() && InboxContent.validKey(key))
        require(InboxContent.validKey(values.getValue("conversation") as String))
        for ((name, type) in table.columns) {
            val value = values.getValue(name)
            require(if (type == "number") value is Int && value >= 0 else value is String && value.isNotEmpty() && value.length <= 100_000)
        }
    }
    val key get() = values.getValue("key") as String
    fun sealedReading(): Map<String, String> = if (reading.isEmpty()) reading
        else reading + ("reading_digest" to InboxReading.digest(key, reading))

    fun matches(observed: Map<String, Any?>) =
        values.all { (role, expected) ->
            val value = observed[role]
            if (expected is Int) value is Number && value.toDouble() == expected.toDouble() else expected == value
        }

    companion object {
        fun from(publication: InboxContent.Publication, part: InboxContent.Part, includeReading: Boolean = false) =
            InboxRow(InboxTableKind.PARTS, linkedMapOf(
                "key" to part.key(publication.conversation), "conversation" to publication.conversation,
                "kind" to part.kind.name, "version" to part.version, "index" to part.index,
                "payload" to part.payload, "digest" to part.digest,
            ), if (includeReading) InboxReading.part(publication, part) else emptyMap())

        fun manifest(publication: InboxContent.Publication, includeReading: Boolean = false): InboxRow {
            require(publication.publishable)
            return InboxRow(InboxTableKind.VERSIONS, linkedMapOf(
                "key" to publication.key, "conversation" to publication.conversation,
                "status" to publication.remoteState, "source" to InboxContent.sourceLabel,
                "time" to Instant.ofEpochMilli(publication.startedAt).toString(), "manifest" to publication.manifest,
            ), if (includeReading) InboxReading.manifest(publication) else emptyMap())
        }
    }
}

