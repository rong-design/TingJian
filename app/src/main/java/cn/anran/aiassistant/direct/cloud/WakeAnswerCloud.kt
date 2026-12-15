package cn.anran.aiassistant.direct.cloud

import android.content.Context
import cn.anran.aiassistant.direct.capture.LocalWakeAccess
import cn.anran.aiassistant.direct.capture.DiscussionExchange
import cn.anran.aiassistant.direct.data.CloudUsage
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ArkTextModels
import cn.anran.aiassistant.direct.security.ProviderVault
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

internal data class WakeModelReply(val text: String, val sources: List<WakeSearchSource> = emptyList(), val searchedAt: Long? = null)

/** Live one-shot answers create no history or analysis job. Public search has a separate grant. */
internal object WakeAnswerCloud {
    private const val MAX_RESPONSE = 96 * 1024
    private val contentType = "application/json".toMediaType()
    private val client = CloudNetwork.track(OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(14, TimeUnit.SECONDS).build())

    fun request(key: String, body: JSONObject, publicSearch: Boolean): Request {
        val route = if (publicSearch) "responses" else "chat/completions"
        return Request.Builder().url("https://ark.cn-beijing.volces.com/api/v3/$route")
            .header("Authorization", "Bearer $key")
            .post(CloudNetwork.oneShot(body.toString().toRequestBody(contentType))).build()
    }

    fun answer(context: Context, id: String, generation: Long, question: String, destination: WakeQuestionDestination,
               permit: WakeQuestionDispatch.Permit, current: () -> Boolean,
               discussion: List<DiscussionExchange>? = null,
               meeting: List<String> = emptyList(),
               onSentence: ((String) -> Unit)? = null,
               verifyMeetingSource: ((register: () -> Unit) -> Unit)? = null): WakeModelReply {
        val publicSearch = destination == WakeQuestionDestination.LIVE_SEARCH
        require(publicSearch || destination == WakeQuestionDestination.DIRECT)
        require(discussion == null || (verifyMeetingSource != null && !publicSearch))
        require(meeting.isEmpty() || (verifyMeetingSource != null && !publicSearch))
        require(onSentence == null || !publicSearch)
        val kind = when {
            verifyMeetingSource != null && publicSearch -> "wake_meeting_search"
            verifyMeetingSource != null -> "wake_meeting_answer"
            publicSearch -> "wake_search"
            else -> "wake_answer"
        }
        val prefs = context.getSharedPreferences("settings", 0)
        val vault = ProviderVault(context)
        val stamp = vault.configurationStamp() ?: throw ProviderFailure("WAKE_TEXT_NOT_CONFIGURED")
        val dispatch = WakeQuestionDispatch.app
        fun approved() = current() && !OperationGate.busy && prefs.getBoolean("cloud_ai", false) &&
            prefs.getBoolean(LocalWakeAccess.TEXT_SETTING, false) && vault.configurationStamp() == stamp &&
            (!publicSearch || prefs.getBoolean(LocalWakeAccess.SEARCH_SETTING, false))
        dispatch.submit(permit, ::approved) { Unit }
        val models = ArkTextModels(vault.read())
        if (models.key.isBlank()) throw ProviderFailure("WAKE_TEXT_NOT_CONFIGURED")
        val body = if (publicSearch) WakeSearchProtocol.request(models.realtime, question)
            ?: throw ProviderFailure("WAKE_SEARCH_NEEDS_PUBLIC_QUERY") else WakeAnswerProtocol.request(models.realtime, question, discussion, meeting)
        if (onSentence != null) body.put("stream", true).put("stream_options", JSONObject().put("include_usage", true))
        val request = request(models.key, body, publicSearch)

        var attempted = false
        var usage: JSONObject? = null
        try {
            val result = TextRequests.trySerial(1_000) {
                OperationGate.shared {
                    CloudNetwork.execute(client, request) { call ->
                        val register = { dispatch.registerTextCall(permit, ::approved, call) }
                        if (verifyMeetingSource == null) register() else verifyMeetingSource(register)
                        attempted = true
                    }.use { response ->
                        if (!response.isSuccessful) throw ProviderFailure(ArkFailurePolicy.code(response))
                        val body = response.body ?: throw ProviderFailure("WAKE_TEXT_EMPTY_RESPONSE")
                        if (onSentence != null) {
                            val streamed = WakeAnswerStream.read(body) { sentence ->
                                val forward = { dispatch.submit(permit, ::approved) { onSentence(sentence) } }
                                if (verifyMeetingSource == null) forward() else verifyMeetingSource(forward)
                            }
                            usage = streamed.usage
                            return@use WakeModelReply(streamed.text)
                        }
                        val output = body.byteStream().use { stream ->
                            val collected = ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                require(collected.size() + read <= MAX_RESPONSE)
                                collected.write(buffer, 0, read)
                            }
                            collected.toByteArray()
                        }
                        val payload = try { JSONObject(output.toString(Charsets.UTF_8)) } finally { output.fill(0) }
                        usage = payload.optJSONObject("usage")
                        if (publicSearch) WakeSearchProtocol.answer(payload)?.let {
                            WakeModelReply(it.answer, it.sources, System.currentTimeMillis())
                        } ?: throw ProviderFailure("WAKE_SEARCH_NO_VERIFIED_SOURCE") else WakeAnswerProtocol.answer(payload)?.let {
                            WakeModelReply(it)
                        } ?: throw ProviderFailure("WAKE_TEXT_INCOMPLETE")
                    }
                }
            } ?: throw ProviderFailure("WAKE_TEXT_BUSY")
            return dispatch.submit(permit, ::approved) { result }
        } catch (failure: ProviderFailure) {
            if (failure.message == CloudNetwork.CANCELLED_BEFORE_EXECUTE) attempted = false
            throw failure
        } finally {
            if (attempted) {
                val rows = mutableListOf(CloudUsage("$kind:$id", "ark", kind, 1.0,
                    "request_attempt_count", "ATTEMPT_ESTIMATE"))
                val input = if (publicSearch) "input_tokens" else "prompt_tokens"
                val output = if (publicSearch) "output_tokens" else "completion_tokens"
                listOf(input to "input_tokens", output to "output_tokens", "total_tokens" to "total_tokens")
                    .forEach { (field, unit) ->
                        val quantity = (usage?.opt(field) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
                        if (quantity != null) rows.add(CloudUsage("$kind:$id:$field", "ark", kind,
                            quantity, unit, "PROVIDER_REPORTED"))
                    }
                val count = (usage?.optJSONObject("tool_usage")?.opt("web_search") as? Number)?.toDouble()
                if (publicSearch && count != null && count.isFinite() && count > 0)
                    rows.add(CloudUsage("$kind:$id:search", "ark", kind, count, "search_calls", "PROVIDER_REPORTED"))
                LocalStore.writes.execute {
                    runCatching { OperationGate.shared {
                        if (prefs.getLong("generation", 0) == generation)
                            rows.forEach(LocalStore.get(context).speech()::usage)
                    } }
                }
            }
        }
    }
}
