package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

@Entity(tableName = "conversation_mind_maps")
data class SavedConversationMindMap(
    @PrimaryKey val logicalId: String,
    val revision: Int,
    val updatedAt: Long,
    val document: String,
)

@Dao
interface ConversationMindMapData {
    @Query("SELECT * FROM conversation_mind_maps WHERE logicalId=:logical")
    fun find(logical: String): SavedConversationMindMap?

    @Query("SELECT EXISTS(SELECT 1 FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=:logical AND endReason NOT LIKE 'VOICE_SAMPLE%')")
    fun hasConversation(logical: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(row: SavedConversationMindMap): Long

    @Query("UPDATE conversation_mind_maps SET revision=:next, updatedAt=:updatedAt, document=:document WHERE logicalId=:logical AND revision=:expected")
    fun update(logical: String, expected: Int, next: Int, updatedAt: Long, document: String): Int
}
