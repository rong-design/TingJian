package cn.anran.aiassistant.direct.maintenance

import android.database.sqlite.SQLiteDatabase

object RestoreVoiceSuggestionAudit {
 fun audit(database:SQLiteDatabase){
  fun zero(sql:String){database.rawQuery(sql,null).use{check(it.moveToFirst()&&it.getLong(0)==0L){"RESTORED_VOICE_SUGGESTION_INVALID"}}}
  zero("SELECT COUNT(*) FROM voice_suggestions s LEFT JOIN utterances u ON u.id=s.utteranceId LEFT JOIN recordings r ON r.id=s.recordingId LEFT JOIN people p ON p.id=s.personId WHERE u.id IS NULL OR r.id IS NULL OR p.id IS NULL OR u.recordingId!=s.recordingId OR s.sourceStart<0 OR s.sourceEnd<s.sourceStart OR s.startSample<s.sourceStart OR s.endSample>s.sourceEnd OR s.endSample>s.startSample+480000 OR s.endSample<s.startSample+80000 OR s.state!='RESTORED_HISTORY'")
  zero("SELECT COUNT(*) FROM voice_suggestions s LEFT JOIN voice_samples v ON v.id=s.sampleId WHERE s.sampleId IS NOT NULL AND (v.id IS NULL OR v.personId!=s.personId OR v.recordingId!=s.recordingId OR v.startSample!=s.startSample OR v.endSample!=s.endSample OR v.pcmHash!=s.pcmHash)")
 }
}
