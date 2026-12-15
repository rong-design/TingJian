package cn.anran.aiassistant.direct.maintenance

import android.database.sqlite.SQLiteDatabase
import cn.anran.aiassistant.direct.capture.*
import java.io.File

object RestoreAudioRecoveryAudit {
 fun audit(database:SQLiteDatabase,folder:File,payload:BackupPayload){
  database.rawQuery("SELECT COUNT(*) FROM audio_recoveries a LEFT JOIN recordings r ON r.id=a.recordingId LEFT JOIN recordings t ON t.id=a.targetRecordingId WHERE (a.recordingId IS NOT NULL AND r.id IS NULL) OR (a.targetRecordingId IS NOT NULL AND t.id IS NULL) OR a.state!='RESTORED_HISTORY' OR a.samples<0",null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"AUDIO_RECOVERY_REFERENCE_INVALID"}}
  val expected=mutableSetOf<String>()
  database.rawQuery("SELECT * FROM audio_recoveries",null).use{cursor->while(cursor.moveToNext()){
   val values=(0 until cursor.columnCount).associate{index->cursor.getColumnName(index) to when(cursor.getType(index)){android.database.Cursor.FIELD_TYPE_NULL->null;android.database.Cursor.FIELD_TYPE_INTEGER->cursor.getLong(index);else->cursor.getString(index)}}
   val receipt=AudioRecoveryPolicy.fromMap(values)
   if(receipt.mode in AudioRecoveryPolicy.copyModes&&receipt.copySha256!=null){
    val name="preserved/${receipt.id}.wav";expected+=name;val entry=payload.entries.single{it.name==name}
    require(entry.sha256==receipt.copySha256&&entry.size==44+receipt.samples*2)
    require(WavePreservation.verifyCopy(File(folder,name),AudioRecoveryPolicy.image(receipt))==receipt.copySha256)
   }
  }}
  require(payload.entries.filter{it.name.startsWith("preserved/")}.map{it.name}.toSet()==expected){"UNDECLARED_PRESERVED_AUDIO"}
 }
}
