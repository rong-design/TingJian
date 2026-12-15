package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.readSealedRecordingPcm
import cn.anran.aiassistant.direct.cloud.FileProviderConfiguration
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.domain.PersonGraph
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault
import java.io.File
import java.security.MessageDigest
import javax.crypto.SecretKey

/** Only encrypted local_meta is durable; business backup and cloud exports do not carry it. */
internal object RegisteredVoiceTemplates {
    private const val PREFIX = "registered-local-template:"
    private const val ALIAS = "tingjian-local-voice-templates-v1"
    private fun id(s: VoiceSample) = "$PREFIX${s.generation}:${s.id}"
    @Volatile private var modelsVerified = false

    @Synchronized fun modelsMatch(context: Context): Boolean {
        if (CloudOnlyVoiceMode.enabled) return false
        if (modelsVerified) return true
        val hashes = mapOf("eres2net-base" to RegistrationTemplateCodec.ERES, "campplus-advanced" to RegistrationTemplateCodec.CAMP)
        modelsVerified = hashes.all { (name, expected) ->
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open("voice-short-review/$name.onnx").use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    digest.update(buffer, 0, length)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) } == expected
        }
        return modelsVerified
    }

    private fun key(create: Boolean): SecretKey = LocalVoiceKeys.open(ALIAS, create)

    fun remove(store: LocalStore, sample: VoiceSample) = store.maintenance().remove(id(sample))
    @Synchronized fun clear(store: LocalStore) {
        // Old installations and restores without local templates need no working Keystore.
        if (store.maintenance().operationalKeys(PREFIX,"registered-local-template;","").isEmpty()) return
        LocalVoiceKeys.remove(ALIAS)
        store.maintenance().removeOperationalRange(PREFIX, "registered-local-template;")
    }

    fun raw(store: LocalStore, sample: VoiceSample): String? = if (CloudOnlyVoiceMode.enabled) null else store.maintenance().value(id(sample))?.takeIf {
        RegistrationTemplateCodec.header(sample, it) != null
    }
    fun stamp(raw: String) = RegistrationTemplateCodec.digest(raw.toByteArray(Charsets.UTF_8))
    fun open(sample: VoiceSample, raw: String) = RegistrationTemplateCodec.open(sample, raw, key(false))

    private fun ownerCurrent(store: LocalStore, sample: VoiceSample): Boolean {
        val person = store.voices().person(sample.personId) ?: return false
        if (person.mergedInto != null) {
            val parents = PersonRepository.parents(store.voices().allPeople())
            val head = store.voices().person(PersonGraph.resolve(person.id,parents)) ?: return false
            if (head.deleted || head.revokedAt != null) return false
        }
        return !person.deleted && person.revokedAt == null && person.consentAt == sample.consentAt &&
            person.consentVersion == sample.consentVersion && sample.reviewedAt != null && sample.deleteRequestedAt == null &&
            !sample.providerId.isNullOrBlank() && !sample.voiceConfigId.isNullOrBlank()
    }

    private fun retainable(context: Context, store: LocalStore, sample: VoiceSample): Boolean {
        val prior = store.maintenance().value(FileProviderConfiguration.voiceWaitKey(sample))
        return ownerCurrent(store, sample) && FileProviderConfiguration.matchingWasReady(sample, prior) &&
            VoiceSuggestions.sampleAllowed(context, sample) && VoiceSuggestions.acousticApprovalAllowed(store, sample)
    }

    private fun selected(context: Context, store: LocalStore, sample: VoiceSample): Boolean {
        val parents = PersonRepository.parents(store.voices().allPeople())
        return PersonMatchPreferences.read(context.getSharedPreferences("settings",0)).includesMember(sample.personId,parents)
    }

    fun snapshot(store: LocalStore, sample: VoiceSample, copies: RegistrationCopyIndex,
                 vectors: List<ShortVoiceReviewPolicy.Embedding>, current: () -> Boolean): String? = OperationGate.shared {
        if (CloudOnlyVoiceMode.enabled) return@shared null
        check(!store.inTransaction())
        if (!current()) return@shared null
        // Commit before creating the key. Even a process death before caching ciphertext
        // leaves clear/restore enough information to delete the alias.
        if (store.maintenance().value(PREFIX+"key-present") == null)
            store.maintenance().put(LocalMeta(PREFIX+"key-present","1"))
        RegistrationTemplateCodec.seal(sample, RegistrationTemplate(vectors, copies), key(true))
    }

    /** The caller already verified the original source hash. Recheck the source and grants in the writer transaction. */
    fun cache(context: Context, store: LocalStore, sample: VoiceSample, sealed: String) {
        check(store.inTransaction())
        if (CloudOnlyVoiceMode.enabled) return
        if (sample.recordingId.isNotEmpty() && store.voices().sample(sample.id) == sample &&
            retainable(context,store,sample) && RegistrationTemplateCodec.header(sample,sealed) != null) {
            synchronized(PersonMatchPreferences) {
                if (selected(context,store,sample)) save(store,sample,sealed)
            }
        }
    }

    private fun save(store: LocalStore, sample: VoiceSample, sealed: String) {
        store.maintenance().put(LocalMeta(id(sample),sealed))
    }

    data class Prepared(val byId: Map<String, String>, val generation: Long, val voicePermit: Long?, val accountPermit: Long?)

    /** This runs on the deletion IO worker before taking the maintenance writer or the Room transaction.
     * A newly approved registration, changed source, account or grant is rechecked when detaching. */
    fun prepare(context: Context, store: LocalStore, recordings: List<Recording>, generation: Long): Prepared {
        if (CloudOnlyVoiceMode.enabled) return Prepared(emptyMap(), generation, null, null)
        val candidates = recordings.flatMap { store.voices().samplesForRecording(it.id) }
        val voicePermit = FileVoiceScope.shared.permit()
        val accountPermit = FileProviderConfiguration.dispatch.permit()
        if (candidates.isEmpty()) return Prepared(emptyMap(), generation, voicePermit, accountPermit)
        val sources = recordings.associateBy { it.id }
        val prepared = mutableMapOf<String,String>()
        fun active() = !OperationGate.busy && CaptureStatus.owner.get() == null && CaptureStatus.state.value.mode == "OFF" &&
            ShortVoiceReview.authorized(context,generation) && voicePermit != null && FileVoiceScope.shared.allows(voicePermit) &&
            accountPermit != null && FileProviderConfiguration.dispatch.allows(accountPermit)
        val config = if (active()) runCatching { VoiceIdentity.configId(ProviderVault(context).read()) }.getOrNull() else null
        val missing = mutableListOf<VoiceSample>()
        for (s in candidates) {
            if (s.generation != generation || !retainable(context, store, s)) continue
            if (!selected(context,store,s)) continue
            val cached = raw(store,s)
            if (cached != null && runCatching { open(s,cached).wipeVectors() }.isSuccess) {
                prepared[s.id] = cached
            } else if (config != null && s.voiceConfigId == config && active()) missing += s
        }
        if (missing.isNotEmpty() && active()) {
            LocalVoiceEncoders.lock.lock()
            try {
                if (active() && modelsMatch(context)) {
                    val first = LocalVoiceEncoders.open(context, "eres2net-base")
                    try {
                        val second = LocalVoiceEncoders.open(context, "campplus-advanced")
                        try {
                            for (s in missing) {
                                if (!active()) break
                                if (store.voices().sample(s.id) != s || !retainable(context, store, s) || !selected(context,store,s)) continue
                                val ranges = StreamVoiceReviewPolicy.registration(s.endSample - s.startSample)
                                val recording = sources[s.recordingId] ?: continue
                                if (ranges.size != 2 || recording.endedAt == null || store.recordings().find(recording.id) != recording) {
                                    continue
                                }
                                try {
                                    val pcm = readSealedRecordingPcm(File(context.filesDir,"audio"),recording,generation,
                                        s.startSample,s.endSample,480_000,store.recoveries()::find)
                                    try {
                                        if (RegistrationTemplateCodec.digest(pcm) != s.pcmHash) continue
                                        val points = ranges.mapNotNull { range ->
                                            val crop = pcm.copyOfRange((range.start * 2).toInt(), (range.end * 2).toInt())
                                            try { LocalVoiceEncoders.embed(first,second,crop,::active) } finally { crop.fill(0) }
                                        }
                                        try {
                                            if (points.size == 2) snapshot(store,s,RegistrationCopyIndex.create(pcm),points) {
                                                active() && store.voices().sample(s.id) == s && retainable(context,store,s) && selected(context,store,s)
                                            }?.let { prepared[s.id] = it }
                                        } finally { points.forEach { it.eres.fill(0f); it.camp.fill(0f) } }
                                    } finally { pcm.fill(0) }
                                } catch (_: Exception) { /* Corrupt or missing sources cannot produce a template. */ }
                            }
                        } finally { second.release() }
                    } finally { first.release() }
                }
            } catch (_: Exception) { /* The user can still delete the conversation. */ }
              catch (_: LinkageError) { /* Same when the device cannot load the encoder. */ }
            finally { LocalVoiceEncoders.lock.unlock() }
        }
        return Prepared(prepared, generation, voicePermit, accountPermit)
    }

    /** Invoked before removing source evidence. Only a matching reviewed sample survives detachment. */
    enum class Retention { SAVED, NOT_SELECTED, UNAVAILABLE }

    fun retain(context: Context, store: LocalStore, sample: VoiceSample, prepared: Prepared): Retention {
        check(store.inTransaction())
        if (CloudOnlyVoiceMode.enabled) {
            remove(store, sample)
            return Retention.SAVED
        }
        if (prepared.generation != sample.generation || !retainable(context,store,sample)) {
            remove(store,sample)
            return Retention.UNAVAILABLE
        }
        return synchronized(PersonMatchPreferences) {
            // A temporary exclusion does not remove an already registered template.
            if (!selected(context,store,sample)) return@synchronized Retention.NOT_SELECTED
            val stored = raw(store,sample)
            val sealed = prepared.byId[sample.id]
            if (stored != null && (stored == sealed || runCatching { open(sample,stored).wipeVectors() }.isSuccess))
                return@synchronized Retention.SAVED
            val current = prepared.voicePermit?.let(FileVoiceScope.shared::allows) == true &&
                prepared.accountPermit?.let(FileProviderConfiguration.dispatch::allows) == true &&
                ShortVoiceReview.authorized(context,prepared.generation) &&
                runCatching { VoiceIdentity.configId(ProviderVault(context).read()) == sample.voiceConfigId }.getOrDefault(false)
            if (sealed == null || !current || RegistrationTemplateCodec.header(sample,sealed) == null) {
                remove(store,sample)
                return@synchronized Retention.UNAVAILABLE
            }
            save(store,sample,sealed)
            Retention.SAVED
        }
    }
}
