package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import org.json.JSONObject

/** Business evidence of an explicit edit. This table never grants permission to upload its contents. */
@Entity(tableName = "conversation_edits", indices = [Index(value = ["logicalId", "id"])])
data class ConversationEdit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val logicalId: String,
    val generation: Long,
    val kind: String,
    val recordingId: String?,
    val utteranceId: String?,
    val sourceRevision: Int?,
    val beforeValue: String,
    val afterValue: String,
    val createdAt: Long = System.currentTimeMillis(),
) {
    init {
        require(id >= 0 && logicalId.isNotBlank() && generation >= 0 && createdAt >= 0)
        require(kind in setOf("TITLE_OVERRIDE", "TEXT", "IDENTITY") && beforeValue != afterValue)
        if (kind == "TITLE_OVERRIDE") require(recordingId == null && utteranceId == null && sourceRevision == null)
        else require(!recordingId.isNullOrBlank() && !utteranceId.isNullOrBlank() && sourceRevision != null && sourceRevision > 0)
        if (kind == "TEXT") require(afterValue.isNotBlank())
        if (kind == "IDENTITY") for (value in listOf(beforeValue, afterValue)) {
            val state = JSONObject(value)
            require(state.keys().asSequence().toSet() == setOf("person_id", "source", "state"))
            for (field in listOf("person_id", "source", "state"))
                require(state.isNull(field) || state.get(field) is String)
        }
        if (kind == "IDENTITY") {
            val result=JSONObject(afterValue)
            require(result.getString("source")=="HUMAN")
            if (result.isNull("person_id")) require(result.getString("state")=="UNKNOWN")
            else require(result.getString("state")=="CONFIRMED" && result.getString("person_id").isNotBlank())
        }
    }
}

@Dao
interface ConversationEditData {
    @Insert fun insert(edit: ConversationEdit): Long
    @Query("SELECT * FROM conversation_edits WHERE logicalId=:logical ORDER BY id")
    fun forConversation(logical: String): List<ConversationEdit>
    @Query("SELECT * FROM conversation_edits WHERE logicalId=:logical AND generation=:generation AND id>:after ORDER BY id")
    fun forUpload(logical: String, generation: Long, after: Long): List<ConversationEdit>
    @Query("SELECT COALESCE(MAX(id),0) FROM conversation_edits")
    fun latestSequence(): Long
}
