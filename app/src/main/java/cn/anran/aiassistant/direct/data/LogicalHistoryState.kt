package cn.anran.aiassistant.direct.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** Local organization and a title linked to the exact completed summary. */
@Entity(tableName = "logical_history_state")
data class LogicalHistoryState(
    @PrimaryKey val logicalId: String,
    val pinnedAt: Long? = null,
    val favoritedAt: Long? = null,
    val autoTitle: String? = null,
    val titleJobId: String? = null,
    val titleRequestId: String? = null,
)
