package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

private const val ACTIVE_LEGACY_BIRTHDAYS="SELECT d.* FROM person_details d JOIN people p ON p.id=d.personId LEFT JOIN person_birthdays b ON b.personId=d.personId WHERE p.deleted=0 AND p.mergedInto IS NULL AND b.personId IS NULL AND d.birthDate IS NOT NULL"

@Entity(tableName="person_details")
data class PersonDetails(
 @PrimaryKey val personId:String,
 val gender:String?=null,
 val phone:String?=null,
 val birthDate:String?=null,
 val observedAge:Int?=null,
 val observedOn:String?=null,
)

data class PersonPhone(val personId:String, val phone:String)

@Dao interface PersonDetailsData {
 @Query("SELECT d.personId,d.phone FROM person_details d JOIN people p ON p.id=d.personId WHERE p.deleted=0 AND p.mergedInto IS NULL AND d.phone IS NOT NULL")
 fun phones():Flow<List<PersonPhone>>

 @Query("SELECT * FROM person_details WHERE personId=:id")
 fun observe(id:String):Flow<PersonDetails?>

 @Query("SELECT * FROM person_details WHERE personId=:id")
 fun get(id:String):PersonDetails?

 @Query(ACTIVE_LEGACY_BIRTHDAYS)
 fun activeLegacyBirthdays():Flow<List<PersonDetails>>

 @Query(ACTIVE_LEGACY_BIRTHDAYS)
 fun activeLegacyBirthdayRows():List<PersonDetails>

 @Query("UPDATE person_details SET birthDate=NULL WHERE personId=:id")
 fun clearLegacyBirthday(id:String)

 @Query("SELECT d.phone FROM person_details d JOIN people p ON p.id=d.personId WHERE p.deleted=0 AND p.name=:name AND d.phone IS NOT NULL")
 fun phonesForName(name:String):List<String>

 @Insert(onConflict=OnConflictStrategy.REPLACE)
 fun put(details:PersonDetails)

 @Query("DELETE FROM person_details WHERE personId IN (:ids)")
 fun remove(ids:List<String>)
}
