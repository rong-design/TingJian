package cn.anran.aiassistant.direct.data

import androidx.room.Dao
import androidx.room.Query
import cn.anran.aiassistant.direct.identity.SpeakerAttributionPolicy

data class PersonTalkSource(
 val utteranceId:String,
 val recordingId:String,
 val logicalId:String,
 val startedAt:Long,
 val startSample:Long,
 val endSample:Long,
 val sealed:Boolean,
 val title:String,
 val excerpt:String,
 val identitySource:String,
 val originalPersonId:String,
 val originalPersonName:String,
 val sourceRevision:Int,
 val currentRevision:Int,
)

internal const val PERSON_SOURCE_PEOPLE="""
 WITH RECURSIVE talk_people(id) AS (
   SELECT id FROM people WHERE id=:personId AND deleted=0 AND mergedInto IS NULL
   UNION
   SELECT p.id FROM people p JOIN talk_people m ON p.mergedInto=m.id WHERE p.deleted=0
 )
"""

/** Make the selected people the outer loop, including when the database has no statistics yet. */
internal const val PERSON_SOURCE_TABLES="""
 FROM talk_people member
 CROSS JOIN identity_assignments assignment INDEXED BY index_identity_assignments_personId_generation
   ON assignment.personId=member.id
 JOIN people speaker ON speaker.id=member.id
 JOIN utterances turn ON turn.id=assignment.utteranceId
 JOIN recordings segment ON segment.id=turn.recordingId
 LEFT JOIN voice_samples sample ON sample.id=assignment.sampleId
"""

/** Local attribution only. Read the current assignment; old correction logs do not grant identity. */
internal const val PERSON_SOURCE_CRITERIA="""
 assignment.generation=:generation AND turn.final=1 AND turn.hidden=0
 AND assignment.sourceRevision BETWEEN 1 AND turn.revision
 AND turn.startSample>=0 AND turn.endSample>turn.startSample
 AND assignment.audioStart=turn.startSample AND assignment.audioEnd=turn.endSample
 AND (segment.endedAt IS NULL OR turn.endSample<=segment.samples)
 AND (
   (assignment.source='HUMAN' AND assignment.state='CONFIRMED')
   OR (
     assignment.source IN ('CLOUD_STREAM','CLOUD_FILE') AND assignment.state='CLOUD_CANDIDATE'
     AND speaker.consentAt IS NOT NULL AND speaker.revokedAt IS NULL
     AND EXISTS(SELECT 1 FROM people root WHERE root.id=:personId AND root.revokedAt IS NULL)
     AND sample.personId=speaker.id AND sample.state='READY' AND sample.deleteRequestedAt IS NULL
     AND sample.consentVersion=speaker.consentVersion AND sample.generation=assignment.generation
     AND turn.endSample-turn.startSample>=${SpeakerAttributionPolicy.MIN_SAMPLES}
     AND (assignment.source='CLOUD_FILE' OR length(trim(turn.sourceSpeaker,char(9)||char(10)||char(11)||char(12)||char(13)||' '))>0)
     AND NOT EXISTS (
       SELECT 1 FROM utterances peer
       WHERE peer.recordingId=turn.recordingId AND peer.epoch=turn.epoch AND peer.id!=turn.id
       AND peer.hidden=0 AND peer.final=1 AND peer.endSample>peer.startSample
       AND peer.startSample<turn.endSample AND peer.endSample>turn.startSample
       AND peer.sourceSpeaker IS NOT turn.sourceSpeaker
     )
   )
 )
"""

@Dao interface PersonTalkSourceData {
 @Query(PERSON_SOURCE_PEOPLE+"""
 SELECT turn.id AS utteranceId,segment.id AS recordingId,
        COALESCE(NULLIF(segment.logicalId,''),segment.id) AS logicalId,
        segment.startedAt,turn.startSample,turn.endSample,(segment.endedAt IS NOT NULL) AS sealed,
        COALESCE(meta.title,'') AS title,substr(COALESCE(turn.overrideText,turn.rawText),1,240) AS excerpt,
        assignment.source AS identitySource,speaker.id AS originalPersonId,speaker.name AS originalPersonName,
        assignment.sourceRevision,turn.revision AS currentRevision
 """+PERSON_SOURCE_TABLES+"""
 LEFT JOIN session_metadata meta ON meta.logicalId=COALESCE(NULLIF(segment.logicalId,''),segment.id)
 WHERE
 """+PERSON_SOURCE_CRITERIA+"""
 AND segment.endReason NOT LIKE 'VOICE_SAMPLE%'
 AND (:humanOnly=0 OR assignment.source='HUMAN')
 AND (
   :beforeAt IS NULL OR segment.startedAt<:beforeAt
   OR (segment.startedAt=:beforeAt AND (
     segment.id<:beforeRecording
     OR (segment.id=:beforeRecording AND (
       turn.startSample<:beforeSample OR (turn.startSample=:beforeSample AND turn.id<:beforeUtterance)
     ))
   ))
 )
 ORDER BY segment.startedAt DESC,segment.id DESC,turn.startSample DESC,turn.id DESC LIMIT 21
 """)
 fun page(
  personId:String,generation:Long,humanOnly:Boolean,beforeAt:Long?,beforeRecording:String,
  beforeSample:Long,beforeUtterance:String,
 ):List<PersonTalkSource>
}
