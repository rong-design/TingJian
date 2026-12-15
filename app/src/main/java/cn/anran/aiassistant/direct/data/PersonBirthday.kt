package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

private const val ACTIVE_BIRTHDAYS="SELECT b.* FROM person_birthdays b JOIN people p ON p.id=b.personId WHERE p.deleted=0 AND p.mergedInto IS NULL"

@Entity(tableName="person_birthdays")
data class PersonBirthday(
 @PrimaryKey val personId:String,
 val calendar:String,
 val year:Int?,
 val month:Int,
 val day:Int,
 val leapMonth:Boolean,
 val remindBeforeDays:Int?=1,
 val remindOnDay:Boolean=true,
)

@Dao interface PersonBirthdayData {
 @Query("SELECT * FROM person_birthdays WHERE personId=:id")
 fun observe(id:String):Flow<PersonBirthday?>

 @Query(ACTIVE_BIRTHDAYS)
 fun active():Flow<List<PersonBirthday>>

 @Query(ACTIVE_BIRTHDAYS)
 fun activeRows():List<PersonBirthday>

 @Query("SELECT * FROM person_birthdays WHERE personId=:id")
 fun get(id:String):PersonBirthday?

 @Insert(onConflict=OnConflictStrategy.REPLACE)
 fun put(row:PersonBirthday)

 @Query("DELETE FROM person_birthdays WHERE personId IN (:ids)")
 fun remove(ids:List<String>)
}
