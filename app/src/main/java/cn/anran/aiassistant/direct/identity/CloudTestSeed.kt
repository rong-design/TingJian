package cn.anran.aiassistant.direct.identity


import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import cn.anran.aiassistant.direct.cloud.FileJobResume
import cn.anran.aiassistant.direct.cloud.FileProviderConfiguration
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.cloud.ProviderFailure
import cn.anran.aiassistant.direct.cloud.VoiceManagement
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Retain consent, backup and status for registrations already on the device. */
internal object CloudTestSeed {
    private const val prefix = "cloudtest-registration:"
    private const val end = "cloudtest-registration;"
    internal fun key(id:String)=prefix+id
    val status = MutableStateFlow<String?>(null)

    fun needsChoice(context: Context): Boolean {
        val prefs = context.getSharedPreferences("cloudtest_seed", Context.MODE_PRIVATE)
        return needsChoice(cn.anran.aiassistant.direct.BuildConfig.BUNDLED_CLOUD_TEST,
            prefs.getString("startMode", null),prefs.getBoolean("people",false),prefs.getBoolean("configuration",false))
    }

    internal fun needsChoice(bundled:Boolean,mode:String?,people:Boolean,configured:Boolean):Boolean {
        return bundled && (mode=="preparing" || (mode==null && !people && !configured))
    }

    fun choosePreset(context: Context) {
        OperationGate.shared {
            val prefs = context.getSharedPreferences("cloudtest_seed", Context.MODE_PRIVATE)
            check(prefs.edit().putString("startMode", "preparing").commit())
            initialize(context)
            check(prefs.edit().putString("startMode", "preset").commit())
        }
    }

    fun markRestored(context: Context) {
        // Persist before acknowledging the restore journal, including after process death.
        val prefs = context.getSharedPreferences("cloudtest_seed", Context.MODE_PRIVATE)
        check(prefs.edit().putString("startMode", "restored").putBoolean("people", true).commit())
        check(context.getSharedPreferences("sheets_preset", 0).edit().putBoolean("installed", true).commit())
    }

    fun start(context: Context) {
        if (needsChoice(context)) return
        val app = context.applicationContext
        LocalStore.writes.execute {
            runCatching { OperationGate.shared { initialize(app) } }
                .onFailure { status.value = "服务配置初始化未完成，重开应用可重试" }
        }
    }

    private fun initialize(context: Context) {
        val generation = context.getSharedPreferences("settings",0).getLong("generation",0)
        val store = LocalStore.get(context)
        store.speech().hideInterruptedDoubaoDrafts()
        report(registrations(store,generation), VoiceIdentity.configId(ProviderVault(context).read()))
        verifyLater(context)
    }

    internal fun registrations(store: LocalStore, generation: Long): List<JSONObject> = buildList {
        val dao = store.maintenance()
        var after = prefix
        while (true) {
            val keys = dao.operationalKeys(prefix, end, after)
            if (keys.isEmpty()) break
            dao.values(keys).forEach { value ->
                val row = JSONObject(value.value)
                if (row.getLong("generation") == generation) add(row)
            }
            after = keys.last()
        }
    }

    private fun sample(row: JSONObject): VoiceSample? {
        val configuration = row.optString("verifiedConfiguration").takeIf { it.isNotBlank() } ?: return null
        return VoiceSample(
            id = row.getString("sampleId"), personId = row.getString("personId"),
            recordingId = "", startSample = 0, endSample = 0, alias = row.getString("alias"),
            generation = row.getLong("generation"), consentVersion = row.getInt("consentVersion"),
            consentAt = row.getLong("consentAt"), state = "READY",
            providerId = row.getString("providerId"), voiceConfigId = configuration,
        )
    }

    internal fun activeRegistrationCount(store:LocalStore, generation:Long, owners:Map<String, Person>):Int =
        registrations(store,generation).count { row ->
            owners[row.getString("personId")]?.let { person ->
                !person.deleted && person.revokedAt==null && person.consentAt==row.getLong("consentAt") &&
                    person.consentVersion==row.getInt("consentVersion")
            } == true
        }

    fun ready(store: LocalStore, generation: Long): List<VoiceSample> =
        registrations(store, generation).mapNotNull(::sample)

    fun sample(store: LocalStore, id: String): VoiceSample? =
        store.maintenance().value(prefix + id)?.let { sample(JSONObject(it)) }

    fun verifyLater(context: Context, replace: Boolean = false) {
        if (!context.getSharedPreferences("settings", 0).getBoolean("cloud_voice", false)) return
        val work = OneTimeWorkRequestBuilder<CloudTestSeedVerifier>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("cloudtest-verify-seed",
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, work)
    }

    internal fun refreshLocal(store:LocalStore,generation:Long)=report(registrations(store,generation))

    private fun report(rows: List<JSONObject>, configId: String? = null) {
        if (rows.isEmpty()) { status.value=null; return }
        val ready = rows.count { it.optString("verifiedConfiguration").let { value ->
            value.isNotBlank() && (configId == null || value == configId)
        } }
        val unavailable = rows.count { it.optString("unavailableConfiguration").let { value ->
            value.isNotBlank() && (configId == null || value == configId)
        } }
        status.value = "旧版声纹：已核验 $ready，待核验 ${rows.size-ready-unavailable}，当前账号不可用 $unavailable"
    }

    fun verify(context: Context, cancelled: () -> Boolean) {
        val settings = context.getSharedPreferences("settings", 0)
        val generation = settings.getLong("generation", 0)
        val vault = ProviderVault(context)
        val configuration = vault.read()
        val key = configuration.optString("speech_api_key")
        val configId = VoiceIdentity.configId(configuration)
        val epoch = OperationGate.epoch.get()
        val voicePermit = FileVoiceScope.shared.permit()
            ?: throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
        val configurationPermit = FileProviderConfiguration.dispatch.permit()
            ?: throw ProviderFailure(FileJobResume.PROVIDER_CONFIGURATION_CHANGED)
        fun current() = !cancelled() && settings.getBoolean("cloud_voice", false) &&
            settings.getLong("generation", 0) == generation && OperationGate.epoch.get() == epoch &&
            FileVoiceScope.shared.allows(voicePermit) && FileProviderConfiguration.dispatch.allows(configurationPermit) &&
            VoiceIdentity.configId(vault.read()) == configId
        val store = LocalStore.get(context)
        fun participating(): Map<String,Person> {
            val people = store.voices().allPeople()
            val parents = cn.anran.aiassistant.direct.domain.PersonRepository.parents(people)
            val selection = PersonMatchPreferences.read(settings)
            return people.filter { person ->
                !person.deleted && person.revokedAt==null && person.consentAt!=null &&
                    IdentityPolicy.inSelectedScope(
                        cn.anran.aiassistant.direct.domain.PersonGraph.resolve(person.id,parents),
                        selection.selected,parents,selection.excluded,
                    )
            }.associateBy { it.id }
        }
        fun matchesConsent(row: JSONObject, people: Map<String,Person>): Boolean =
            people[row.getString("personId")]?.let {
                it.consentVersion==row.getInt("consentVersion") && it.consentAt==row.getLong("consentAt")
            } == true
        val rows = registrations(store,generation)
        if (rows.isEmpty() || key.isBlank() || !current()) return
        val eligible = participating()
        val management = VoiceManagement(key,configurationPermit,voicePermit)
        for ((group, registered) in rows.filter { matchesConsent(it,eligible) }.groupBy { it.getString("providerGroupId") }) {
            for (batch in registered.filter { it.optString("verifiedConfiguration") != configId }.chunked(50)) {
                if (!current()) return
                val expected = batch.associate { it.getString("providerId") to it.getString("alias") }
                val confirmed = verifyBatch(management, group, expected) {
                    if (!current() || !participating().let { active -> batch.all { matchesConsent(it,active) } })
                        throw ProviderFailure(FileJobResume.PERMISSION_CHANGED)
                }
                store.runInTransaction {
                    if (!current()) return@runInTransaction
                    batch.forEach { row ->
                        // A verification response cannot put back an entry removed during the request.
                        val saved=store.maintenance().value(key(row.getString("sampleId")))
                        if(saved==null || JSONObject(saved).toString()!=row.toString())return@forEach
                        row.remove("verifiedConfiguration")
                        row.remove("unavailableConfiguration")
                        val verified = row.getString("providerId") in confirmed
                        row.put(if (verified) "verifiedConfiguration" else "unavailableConfiguration", configId)
                        store.maintenance().put(LocalMeta(prefix + row.getString("sampleId"),row.toString()))
                    }
                }
            }
        }
        if (current()) report(registrations(store,generation),configId)
    }

    private fun verifyBatch(
        management: VoiceManagement, group: String, expected: Map<String,String>, beforeDispatch: () -> Unit,
    ): Set<String> = try {
        management.verifyImported(expected, group,beforeDispatch).mapTo(hashSetOf()) { it.id }
    } catch (error: ProviderFailure) {
        val invalidMapping = setOf("VOICE_MAPPING_CHANGED_REVIEW_REQUIRED", "VOICE_STATUS_UNCONFIRMED")
        if (error.code !in invalidMapping) throw error
        expected.entries.flatMapTo(hashSetOf()) { (id, alias) ->
            try {
                management.verifyImported(mapOf(id to alias), group,beforeDispatch).map { it.id }
            } catch (failure: ProviderFailure) {
                if (failure.code !in invalidMapping) throw failure
                emptyList()
            }
        }
    }
}

class CloudTestSeedVerifier(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            OperationGate.shared { CloudTestSeed.verify(applicationContext) { isStopped } }
            Result.success()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            CloudTestSeed.status.value = "旧版声纹暂未完成核验，可在声纹设置中重试"
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
