package cn.anran.aiassistant.direct.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "meeting_bookmarks", indices = [Index(value = ["logicalId", "createdAt"])])
data class MeetingBookmark(
    @PrimaryKey val id: String, val logicalId: String, val recordingId: String,
    val sample: Long, val createdAt: Long, val jpegBase64: String? = null,
    val candidates: String = "[]", val selected: String = "[]",
)

data class BookmarkSummary(
    val id: String, val recordingId: String, val sample: Long, val createdAt: Long,
    val photo: Boolean, val candidates: String, val selected: String,
)

@Dao interface MeetingBookmarkData {
    @Insert fun insert(mark: MeetingBookmark)
    @Query("SELECT * FROM meeting_bookmarks WHERE id=:id") fun find(id: String): MeetingBookmark?
    @Query("SELECT id,recordingId,sample,createdAt,jpegBase64 IS NOT NULL AS photo,candidates,selected FROM meeting_bookmarks WHERE logicalId=:logical ORDER BY createdAt,id")
    fun observe(logical: String): Flow<List<BookmarkSummary>>
    @Query("SELECT selected FROM meeting_bookmarks WHERE logicalId=:logical AND selected!='[]' ORDER BY createdAt,id")
    fun selections(logical: String): List<String>
    @Query("UPDATE meeting_bookmarks SET jpegBase64=:jpeg,candidates=:candidates WHERE id=:id AND jpegBase64 IS NULL")
    fun attach(id: String, jpeg: String, candidates: String): Int
    @Query("UPDATE meeting_bookmarks SET candidates=:candidates WHERE id=:id AND jpegBase64=:jpeg")
    fun recognized(id: String, jpeg: String, candidates: String): Int
    @Query("UPDATE meeting_bookmarks SET selected=:selected WHERE id=:id")
    fun select(id: String, selected: String): Int
}
