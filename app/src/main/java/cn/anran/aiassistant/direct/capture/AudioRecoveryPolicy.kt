package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.AudioRecoveryReceipt
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONObject
import java.util.UUID

object AudioRecoveryPolicy {
 val copyModes=setOf("AUTO_KNOWN","USER_REPAIR","USER_ORPHAN","USER_INDEPENDENT")
 val modes=copyModes+setOf("DEFER_RECORDING","QUARANTINE_RUNTIME")
 val states=setOf("PLANNED","COPY_VERIFIED","COMMITTED","DEFERRED","RESOLVED","RESTORED_HISTORY")
 private const val UUID_PATTERN="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
 fun sourceRelative(value:String)=value.matches(Regex("($UUID_PATTERN\\.wav(\\.part)?|recovered/$UUID_PATTERN\\.wav)"))
 fun orphanId(value:String):String {require(sourceRelative(value));return UUID.fromString(value.substringAfterLast('/').substringBefore('.')).toString()}
 fun image(row:AudioRecoveryReceipt)=WaveSourceImage(row.sourceBytes,row.sourceModifiedAt,row.sourceSha256,row.headerHex,row.tailHex,row.samples)
 fun validate(row:AudioRecoveryReceipt){
  BackupManifest.uuid(row.id);for(id in listOfNotNull(row.recordingId,row.targetRecordingId))BackupManifest.uuid(id)
  require(row.mode in modes&&row.state in states&&row.generation>=0&&row.createdAt>=0&&row.updatedAt>=0&&row.sourceBytes>=0&&row.sourceModifiedAt>=0&&row.samples>=0)
  require(row.timeBasis in setOf("KNOWN_RECORD_WALL","FILE_MTIME_ESTIMATE","UNCONFIRMED"))
  require(row.reviewedAt==null||row.reviewedAt>=0);require(row.error==null||row.error.matches(Regex("[A-Z0-9_]{1,100}")))
  require(row.copySha256==null||row.copySha256.matches(Regex("[0-9a-f]{64}")))
  if(row.mode in copyModes){require(row.sourceRelative?.let(::sourceRelative)==true);WavePreservation.validate(image(row));if(row.mode!="AUTO_KNOWN")require(row.reviewedAt!=null);if(row.state in setOf("COPY_VERIFIED","COMMITTED"))require(row.copySha256?.matches(Regex("[0-9a-f]{64}"))==true);if(row.state=="COMMITTED")require(row.targetRecordingId!=null)}
  else{require(row.headerHex.isEmpty()&&row.tailHex.isEmpty()&&row.samples==0L&&row.copySha256==null&&row.reviewedAt!=null);require(row.sourceRelative==null||row.sourceRelative=="capture-runtime"||sourceRelative(row.sourceRelative));if(row.mode=="DEFER_RECORDING")require(row.recordingId!=null&&row.sourceSha256.isEmpty())else require(row.sourceSha256.matches(Regex("[0-9a-f]{64}")))}
  require(row.evidence.toByteArray(Charsets.UTF_8).size<=512*1024);val evidence=JSONObject(row.evidence)
  require(BackupManifest.keys(evidence).all{it in setOf("priorSamples","priorEndedAt","priorSourceRelative","priorPathHash","intendedRecordingId","logicalId","startedAt","endedAt","gaps","files")})
  if(evidence.has("priorPathHash"))require(BackupManifest.text(evidence,"priorPathHash").matches(Regex("[0-9a-f]{64}")))
  if(evidence.has("priorSourceRelative")&&!evidence.isNull("priorSourceRelative"))require(sourceRelative(BackupManifest.text(evidence,"priorSourceRelative")))
  for(key in listOf("intendedRecordingId","logicalId"))if(evidence.has(key)&&!evidence.isNull(key))BackupManifest.uuid(BackupManifest.text(evidence,key))
  for(key in listOf("priorSamples","priorEndedAt","startedAt","endedAt"))if(evidence.has(key)&&!evidence.isNull(key))BackupManifest.integer(evidence,key)
  (if(evidence.has("gaps"))evidence.getJSONArray("gaps")else null)?.let{require(it.length()<=1000);for(i in 0 until it.length())GapPolicy.parse(it.getJSONObject(i))}
  (if(evidence.has("files"))evidence.getJSONArray("files")else null)?.let{require(it.length()<=1024);for(i in 0 until it.length()){val f=it.getJSONObject(i);require(BackupManifest.keys(f)==setOf("token","bytes","sha256"));require(BackupManifest.text(f,"token").matches(Regex("[0-9a-f]{64}"))&&BackupManifest.text(f,"sha256").matches(Regex("[0-9a-f]{64}")));BackupManifest.integer(f,"bytes",0,16L*1024*1024)}}
 }
 fun fromMap(row:Map<String,Any?>):AudioRecoveryReceipt {
  fun s(key:String)=row[key] as String
  fun ns(key:String)=row[key]?.let{it as String}
  fun n(key:String):Long {val value=row[key];require(value is Long||value is Int);return (value as Number).toLong()}
  return AudioRecoveryReceipt(s("id"),ns("recordingId"),ns("targetRecordingId"),ns("sourceRelative"),n("sourceBytes"),n("sourceModifiedAt"),s("sourceSha256"),s("headerHex"),s("tailHex"),n("samples"),ns("copySha256"),s("mode"),s("state"),n("generation"),s("timeBasis"),s("evidence"),ns("error"),if(row["reviewedAt"]==null)null else n("reviewedAt"),n("createdAt"),n("updatedAt")).also(::validate)
 }
}
