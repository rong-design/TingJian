package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** A local audition reference. Never enqueue this as a VoiceSample or infer a cloud grant from it. */
internal data class SeedClip(
    val id: String, val person: String, val provider: String, val group: String, val alias: String,
    val consentAt: Long, val version: Int, val samples: Long, val hash: String,
) {
    val size get() = (44L + samples * 2).toInt()

    fun json(): JSONObject = JSONObject().put("sampleId",id).put("personId",person).put("providerId",provider)
        .put("providerGroupId",group).put("alias",alias).put("consentAt",consentAt).put("consentVersion",version)
        .put("samples",samples).put("pcmHash",hash)

    fun matches(row: JSONObject, generation: Long): Boolean =
        row.optLong("generation",-1)==generation && row.optString("sampleId")==id &&
        row.optString("personId")==person && row.optString("providerId")==provider &&
        row.optString("providerGroupId")==group && row.optString("alias")==alias &&
        row.optLong("consentAt",-1)==consentAt && row.optInt("consentVersion",-1)==version

    fun asSample(generation: Long, restored: Boolean) = VoiceSample(
        id=id, personId=person, recordingId="", startSample=0, endSample=samples, alias=alias,
        generation=generation, consentVersion=version, consentAt=consentAt,
        state=if(restored)"RESTORED_CLIP" else "PRESET_CLIP", createdAt=consentAt, pcmHash=hash,
    )

    fun checkAudio(wav: ByteArray) {
        require(wav.size==size && wav.copyOfRange(0,44).contentEquals(WaveHeader.bytes(samples*2)))
        val sha=MessageDigest.getInstance("SHA-256")
        sha.update(wav,44,wav.size-44)
        require(sha.digest().contentEquals(hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
    }

    companion object {
        private val fields=setOf("sampleId","personId","providerId","providerGroupId","alias",
            "consentAt","consentVersion","samples","pcmHash")
        fun parse(item:JSONObject):SeedClip {
            require(BackupManifest.keys(item)==fields)
            fun uuid(key:String)=BackupManifest.uuid(BackupManifest.text(item,key,36))
            return SeedClip(uuid("sampleId"),uuid("personId"),uuid("providerId"),uuid("providerGroupId"),
                BackupManifest.text(item,"alias",100).also { require(it.matches(Regex("[a-zA-Z0-9_-]+"))) },
                BackupManifest.integer(item,"consentAt",1),
                BackupManifest.integer(item,"consentVersion",1,Int.MAX_VALUE.toLong()).toInt(),
                BackupManifest.integer(item,"samples",16_000,480_000),
                BackupManifest.text(item,"pcmHash",64).also { require(it.matches(Regex("[a-f0-9]{64}"))) })
        }
        fun index(raw:String, generation:Long?=null): List<SeedClip> {
            val obj=JSONObject(raw)
            val common=setOf("format","clips")
            require(BackupManifest.keys(obj)==if(generation==null)common else common+"generation")
            require(BackupManifest.integer(obj,"format")==1L)
            if(generation!=null)require(BackupManifest.integer(obj,"generation")==generation)
            val rows=obj.getJSONArray("clips")
            require(rows.length() in 1..66)
            val result=List(rows.length()){parse(rows.getJSONObject(it))}
            require(result.distinctBy { it.id }.size==result.size && result.distinctBy { it.provider }.size==result.size)
            return result
        }
        fun portable(clips:List<SeedClip>,generation:Long):String=JSONObject().put("format",1)
            .put("generation",generation).put("clips",JSONArray(clips.map { it.json() })).toString()
    }
}
