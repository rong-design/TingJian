package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import cn.anran.aiassistant.direct.capture.MeetingContextExcerpt
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray

/** An assistant reply is attached to a real question. It is never a speech/voiceprint row. */
@Entity(tableName = "meeting_assistant_turns", indices = [Index(value = ["logicalId", "createdAt"])])
data class MeetingAssistantTurn(
    @PrimaryKey val sourceId: String,
    val logicalId: String,
    val recordingId: String,
    val sourceEpoch: String,
    val sourceRevision: Int,
    val startSample: Long,
    val endSample: Long,
    val wakeStartSample: Long,
    val wakeEndSample: Long,
    val question: String,
    val answer: String,
    val createdAt: Long,
    val delivery: String = "PENDING",
    val playbackFrom: Long? = null,
    val playbackUntil: Long? = null,
    val sourceKind: String = "KEYWORD",
    val publicSources: String = "[]",
    val searchedAt: Long? = null,
    val contextSources: String = "[]",
    val continuationSource: String? = null,
    val meetingContext: String = "[]",
) {
    init {
        require(sourceId.length in 1..256 && sourceEpoch.length in 1..160)
        require(logicalId.isNotBlank() && recordingId.isNotBlank() && sourceRevision > 0)
        require(startSample >= 0 && endSample > startSample && createdAt > 0)
        require(wakeStartSample >= 0 && wakeEndSample > wakeStartSample)
        require(question.isNotBlank() && question.length <= 400 && question.none(Char::isISOControl))
        require(answer.isNotBlank() && answer.length <= 1200 && answer.none { it.isISOControl() && it !in "\n\r\t" })
        require(delivery in setOf("PENDING", "TEXT_ONLY", "SENT", "INTERRUPTED", "UNKNOWN"))
        require(sourceKind in setOf("KEYWORD", "NAMED", "CONTEXTUAL"))
        val references=cn.anran.aiassistant.direct.cloud.WakeSearchProtocol.readReferences(publicSources)
        require((searchedAt == null) == references.isEmpty() && (searchedAt == null || searchedAt > 0))
        val dependencies = AssistantSourceEvidence.decode(contextSources)
        require(dependencies.none { it.utterance == sourceId } && (searchedAt == null || dependencies.isEmpty()))
        require((sourceKind == "CONTEXTUAL") == (continuationSource != null))
        require(continuationSource == null || dependencies.any { it.utterance == continuationSource })
        val meetingSources = MeetingContextExcerpt.decode(meetingContext)
        require(meetingSources.none { it.evidence.recording != recordingId || it.evidence.utterance == sourceId })
        require(meetingSources.isEmpty() || searchedAt == null && continuationSource == null)
        require((playbackFrom == null) == (playbackUntil == null))
        if (playbackFrom != null && playbackUntil != null)
            require(delivery in setOf("SENT", "INTERRUPTED") && playbackFrom >= 0 && playbackUntil > playbackFrom)
    }

    internal val sourceEvidence get() = AssistantSourceEvidence(recordingId, sourceId, sourceRevision)
}

/** Only IDs and revisions are retained for context. The question text is never duplicated here. */
internal data class AssistantSourceEvidence(val recording: String, val utterance: String, val revision: Int) {
    init {
        require(recording.length in 1..64 && recording.none(Char::isISOControl))
        require(utterance.length in 1..256 && utterance.none(Char::isISOControl) && revision > 0)
    }

    companion object {
        fun encode(values: List<AssistantSourceEvidence>): String =
            JSONArray(values.map { JSONArray().put(it.recording).put(it.utterance).put(it.revision) })
                .toString().also { decode(it) }

        fun decode(raw: String): List<AssistantSourceEvidence> {
            require(raw.length <= 8_192)
            val rows = JSONArray(raw)
            require(rows.length() in 0..15)
            return (0 until rows.length()).map { index ->
                val row = rows.getJSONArray(index)
                require(row.length() == 3)
                AssistantSourceEvidence(row.get(0) as String, row.get(1) as String, row.get(2) as Int)
            }.also { require(it.map(AssistantSourceEvidence::utterance).distinct().size == it.size) }
        }
    }
}

internal fun List<MeetingAssistantTurn>.withCurrentAssistantContext(): List<MeetingAssistantTurn> {
    val dependencies = associate { it.sourceEvidence to AssistantSourceEvidence.decode(it.contextSources).toSet() }
    return filter { turn ->
        val required = dependencies.getValue(turn.sourceEvidence)
        required.all { source -> dependencies[source]?.let(required::containsAll) == true }
    }
}

private const val ASSISTANT_SOURCE = "SELECT * FROM utterances WHERE recordingId=:recording AND epoch=:epoch AND hidden=0 AND final=1 " +
    "AND startSample>=:from AND startSample<=:until AND endSample>=:end ORDER BY startSample,id"

data class AssistantPlaybackWindow(val recordingId: String, val start: Long, val end: Long, val pending: Boolean = false)

@Dao
interface MeetingAssistantData {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(turn: MeetingAssistantTurn): Long

    @Query("SELECT EXISTS(SELECT 1 FROM meeting_assistant_turns WHERE sourceId=:source)")
    fun contains(source: String): Boolean

    @Query("SELECT * FROM meeting_assistant_turns WHERE sourceId=:source")
    fun reply(source: String): MeetingAssistantTurn?

    @Query("SELECT * FROM meeting_assistant_turns WHERE logicalId=:logical ORDER BY createdAt,sourceId")
    fun replies(logical: String): List<MeetingAssistantTurn>

    @Query("UPDATE meeting_assistant_turns SET delivery=:delivery,playbackFrom=:start,playbackUntil=:end " +
        "WHERE sourceId=:source AND createdAt=:created AND delivery='PENDING'")
    fun completeDelivery(source: String, created: Long, delivery: String, start: Long?, end: Long?): Int

    @Query("WITH selected AS (SELECT id, COALESCE(NULLIF(logicalId,''),id) AS logical FROM recordings WHERE id IN (:recordings)) " +
        "SELECT m.recordingId, COALESCE(m.playbackFrom,m.endSample) AS start, " +
        "CASE WHEN m.playbackUntil IS NULL THEN 9223372036854775807 ELSE m.playbackUntil+8000 END AS `end`, " +
        "(m.delivery='PENDING') AS pending " +
        "FROM selected r JOIN meeting_assistant_turns m ON m.logicalId=r.logical AND m.recordingId=r.id " +
        "WHERE m.delivery IN ('PENDING','SENT','INTERRUPTED','UNKNOWN') UNION ALL " +
        "SELECT e.recordingId, 0 AS start, CASE WHEN e.samples=0 THEN 9223372036854775807 ELSE e.samples END AS `end`, " +
        "(e.samples=0 AND e.scope='LIVE') AS pending FROM selected r JOIN capture_events e " +
        "ON e.recordingId=r.id AND e.logicalId=r.logical WHERE e.kind='ASSISTANT_TAIL_PREFIX' AND e.anchor='ATTACHED' AND e.samples>=0 UNION ALL " +
        "SELECT a.recordingId,a.samples AS start,COALESCE(b.samples,9223372036854775807) AS `end`,0 AS pending " +
        "FROM selected r JOIN capture_events a ON a.recordingId=r.id AND a.logicalId=r.logical " +
        "LEFT JOIN capture_events b ON b.runId=a.runId AND b.kind=CASE a.kind WHEN 'SAMPLE_AUDITION_START' THEN 'SAMPLE_AUDITION_END' ELSE 'ASSISTANT_STREAM_END' END AND b.recordingId=a.recordingId " +
        "AND b.sequence=2 AND b.generation=a.generation AND b.logicalId=a.logicalId AND b.anchor='ATTACHED' " +
        "AND b.scope=a.scope AND b.samples>=a.samples " +
        "WHERE a.kind IN ('SAMPLE_AUDITION_START','ASSISTANT_STREAM_START') AND a.sequence=1 AND a.anchor='ATTACHED' AND a.samples>=0")
    fun playbackWindows(recordings: List<String>): List<AssistantPlaybackWindow>

    @Query(ASSISTANT_SOURCE)
    fun sourcesNow(recording: String, epoch: String, from: Long, until: Long, end: Long): List<Utterance>

    @Query(ASSISTANT_SOURCE)
    fun sources(recording: String, epoch: String, from: Long, until: Long, end: Long): Flow<List<Utterance>>
}
