package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.maintenance.MaintenanceFiles
import java.io.File

/** A confirmed clip commits with its queue entry. local_meta is excluded from business backups. */
internal object LiveEnrollmentClips {
    private const val PREFIX = "live-enrollment-clip:"
    private const val KEY = "tingjian-live-enrollment-clips-v1"
    // Keep individual rows well within Android CursorWindow limits even for a 30 second sample.
    private const val CHUNK = 64 * 1024
    private fun id(sample: VoiceSample) = "$PREFIX${sample.generation}:${sample.id}"
    private var cacheCleaned = false

    /** May run first in Application.onCreate or an initializing worker. No old process can use these temporary WAVs. */
    @Synchronized fun beginProcess(context:Context) {
        if (cacheCleaned) return
        for (name in listOf("voice-clips","voice-audition"))
            MaintenanceFiles.removeChild(context.cacheDir, File(context.cacheDir,name))
        cacheCleaned=true
    }

    fun prepare(store: LocalStore, sample: VoiceSample, pcm: ByteArray): String {
        check(!store.inTransaction())
        if (store.maintenance().value(PREFIX + "key-present") == null)
            store.maintenance().put(LocalMeta(PREFIX + "key-present", "1"))
        return LiveEnrollmentClipCodec.seal(sample, pcm, LocalVoiceKeys.open(KEY, true))
    }

    fun save(store: LocalStore, sample: VoiceSample, sealed: String) {
        check(store.inTransaction())
        val prefix = id(sample)
        sealed.chunked(CHUNK).forEachIndexed { index, data ->
            store.maintenance().put(LocalMeta("$prefix:data:$index", data))
        }
        store.maintenance().put(LocalMeta("$prefix:count", ((sealed.length + CHUNK - 1) / CHUNK).toString()))
        store.maintenance().put(LocalMeta("$prefix:proof", LiveEnrollmentClipCodec.proof(sample)))
    }

    fun hasProof(store: LocalStore, sample: VoiceSample):Boolean {
        val stored=store.maintenance().value("${id(sample)}:proof") ?: return false
        return stored==LiveEnrollmentClipCodec.proof(sample)
    }

    fun has(store: LocalStore, sample: VoiceSample) =
        store.maintenance().value("${id(sample)}:count") != null && hasProof(store, sample)

    fun read(store: LocalStore, sample: VoiceSample): ByteArray? {
        val prefix = id(sample)
        val sealed = store.runInTransaction(java.util.concurrent.Callable {
            val count = store.maintenance().value("$prefix:count") ?: return@Callable null
            check(hasProof(store, sample) && count.toInt() in 1..20) { "样本校验失败，请重新选择" }
            buildString {
                for (index in 0 until count.toInt()) {
                    val part=checkNotNull(store.maintenance().value("$prefix:data:$index")) { "样本不完整，请重新选择" }
                    check(part.length in 1..CHUNK)
                    append(part)
                }
            }
        }) ?: return null
        return LiveEnrollmentClipCodec.open(sample, sealed, LocalVoiceKeys.open(KEY, false))
    }

    fun releaseAudio(store: LocalStore, sample: VoiceSample) {
        val prefix = id(sample)
        store.maintenance().removeOperationalRange("$prefix:data:", "$prefix:data;")
        store.maintenance().remove("$prefix:count")
    }

    fun remove(store: LocalStore, sample: VoiceSample) =
        store.maintenance().removeOperationalRange("${id(sample)}:", "${id(sample)};")

    fun clear(store: LocalStore) {
        if (store.maintenance().value(PREFIX + "key-present") == null) return
        LocalVoiceKeys.remove(KEY)
        store.maintenance().removeOperationalRange(PREFIX, "live-enrollment-clip;")
    }
}
