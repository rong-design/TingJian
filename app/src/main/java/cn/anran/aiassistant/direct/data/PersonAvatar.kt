package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName="person_avatars")
data class PersonAvatar(@PrimaryKey val personId:String,val jpegBase64:String)

@Dao interface PersonAvatarData {
 @Query("SELECT personId FROM person_avatars")
 fun ids():Flow<List<String>>

 @Query("SELECT * FROM person_avatars WHERE personId=:id")
 fun observe(id:String):Flow<PersonAvatar?>

 @Query("SELECT * FROM person_avatars WHERE personId=:id")
 fun get(id:String):PersonAvatar?

 @Insert(onConflict=OnConflictStrategy.REPLACE)
 fun put(row:PersonAvatar)

 @Query("DELETE FROM person_avatars WHERE personId IN (:ids)")
 fun remove(ids:List<String>)
}
