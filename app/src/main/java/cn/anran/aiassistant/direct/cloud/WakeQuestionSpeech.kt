package cn.anran.aiassistant.direct.cloud

import android.content.Context
import cn.anran.aiassistant.direct.data.CloudUsage
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit

/** An explicitly woken short utterance has no recording, job, TOS object, or storage callbacks. */
internal object WakeQuestionSpeech {
    data class Recognized(val raw: String, val question: String)
    private val client = CloudNetwork.track(OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS).build())
    internal const val MAX_PCM_SAMPLES = 16_000 * 15

    suspend fun recognize(context: Context, id: String, generation: Long, pcm: ShortArray,
                          permit: WakeQuestionDispatch.Permit, eligible: () -> Boolean): Recognized? {
        require(pcm.size in 1..MAX_PCM_SAMPLES)
        val prefs = context.getSharedPreferences("settings", 0)
        val vault = ProviderVault(context)
        val stamp = checkNotNull(vault.configurationStamp()) { "WAKE_SPEECH_NOT_CONFIGURED" }
        val config = vault.read()
        val key = config.optString("speech_api_key")
        check(key.isNotBlank()) { "WAKE_SPEECH_NOT_CONFIGURED" }
        fun approved() = eligible() && !OperationGate.busy && prefs.getBoolean("cloud_asr", false) &&
            vault.configurationStamp() == stamp
        check(approved()) { "WAKE_SPEECH_ACCESS_CHANGED" }
        val request = Request.Builder().url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
            .header("X-Api-Key", key)
            .header("X-Api-Resource-Id", config.optString("speech_resource_id", "volc.seedasr.sauc.duration"))
            .header("X-Api-Request-Id", UUID.randomUUID().toString()).build()
        val dispatch = WakeQuestionDispatch.app
        val turn = WakeSpeechExchange(::approved, permit, dispatch)
        val socket = OperationGate.shared {
            dispatch.connect(permit, ::approved) { client.newWebSocket(request, turn) }
        }
        var queuedSamples = 0
        var receivedFinal = false
        try {
            return withTimeout(27_000) {
                withTimeout(9_000) { turn.ready.await() }
                var offset = 0
                var sequence = 2
                while (offset < pcm.size) {
                    val count = minOf(3_200, pcm.size - offset)
                    val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (index in offset until offset + count) bytes.putShort(pcm[index])
                    offset += count
                    val finalFrame = offset == pcm.size
                    try {
                        turn.send(socket, SpeechProtocol.audio(bytes.array(), sequence++, finalFrame), finalFrame)
                        queuedSamples = offset
                    } finally { bytes.array().fill(0) }
                    if (!finalFrame) delay(100)
                }
                val finalText = withTimeout(6_000) { turn.final.await() }
                receivedFinal = true
                dispatch.submit(permit, ::approved) { socket.close(1000, "") }
                question(finalText)?.let { Recognized(finalText, it) }
            }
        } finally {
            socket.cancel()
            if (queuedSamples > 0) {
                val row = CloudUsage("wake-audio:$id", "volc_asr", "wake_audio", queuedSamples / 16_000.0,
                    "submitted_audio_seconds_estimate", if (receivedFinal) "COMPLETED_ESTIMATE" else "UNKNOWN_DELIVERY_ESTIMATE")
                LocalStore.writes.execute {
                    runCatching { OperationGate.shared {
                        if (prefs.getLong("generation", 0) == generation) LocalStore.get(context).speech().usage(row)
                    } }
                }
            }
        }
    }

    internal fun initial() = JSONObject()
        .put("user", JSONObject().put("uid", "tingjian-wake"))
        .put("audio", JSONObject().put("format", "pcm").put("codec", "raw").put("rate", 16_000).put("bits", 16).put("channel", 1))
        .put("request", JSONObject().put("model_name", "bigmodel").put("result_type", "full")
            .put("show_utterances", true).put("enable_itn", true).put("enable_punc", true).put("enable_nonstream", true))

    private val wakePrefix = Regex("""^\s*小[听聽][\s，,。.!！、]*小[听聽][\s，,。.!！、：:？?]*""")

    internal fun question(text: String): String? {
        val lead = wakePrefix.find(text) ?: return null
        return text.substring(lead.range.last + 1).trim().takeIf { it.isNotEmpty() && it.length <= 400 }
    }

    internal fun finalText(payload: JSONObject): String {
        val result = when (val data = payload.opt("result")) {
            is JSONObject -> data
            is JSONArray -> data.optJSONObject(0)
            else -> null
        } ?: return ""
        (result.opt("text") as? String)?.takeIf { it.isNotBlank() }?.let {
            require(it.length <= 2048)
            return it
        }
        val utterances = result.optJSONArray("utterances")
        require((utterances?.length() ?: 0) <= 256)
        if (utterances != null) {
            val definite = StringBuilder()
            for (index in 0 until utterances.length()) {
                val item = utterances.optJSONObject(index) ?: continue
                if (item.opt("definite") != true) continue
                val words = item.optJSONArray("words")
                val part = (item.opt("text") as? String)?.takeIf { it.isNotBlank() } ?: locatedWords(item, words)
                    ?: return ""
                require(part.length + definite.length < 2048)
                if (definite.isNotEmpty()) definite.append(' ')
                definite.append(part)
            }
            if (definite.isNotEmpty()) return definite.toString()
        }
        return ""
    }

    private fun locatedWords(item: JSONObject, words: JSONArray?): String? {
        if (words == null || words.length() !in 1..256 || !hasTimeRange(item)) return null
        return asrWordText(words, maxWords=256, maxChars=2048, valid=::hasTimeRange)
    }

    private fun hasTimeRange(value: JSONObject): Boolean {
        val start = (value.opt("start_time") as? Number)?.toDouble() ?: return false
        val end = (value.opt("end_time") as? Number)?.toDouble() ?: return false
        return start.isFinite() && end.isFinite() && start >= 0 && end > start && end <= 15_000
    }
}

internal class WakeSpeechExchange(private val current: () -> Boolean, private val permit: WakeQuestionDispatch.Permit,
                                  private val dispatch: WakeQuestionDispatch) : WebSocketListener() {
    val ready = CompletableDeferred<Unit>()
    val final = CompletableDeferred<String>()
    private var sealed = false

    override fun onOpen(webSocket: WebSocket, response: Response) {
        try {
            val packet = SpeechProtocol.initial(WakeQuestionSpeech.initial().toString().toByteArray()).toByteString()
            dispatch.submit(permit, current) { if (!webSocket.send(packet)) fail() }
        } catch (_: Exception) { fail() }
    }

    fun send(webSocket: WebSocket, packet: ByteArray, last: Boolean) = dispatch.submit(permit, current) {
        if (final.isCompleted || webSocket.queueSize() > 160_000 || !webSocket.send(packet.toByteString()))
            throw IOException("WAKE_SPEECH_INTERRUPTED")
        sealed = last
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        try {
            if (!current()) return fail()
            val result = SpeechProtocol.parse(bytes.toByteArray())
            val json = if (result.providerCode == null) JSONObject(String(result.json, Charsets.UTF_8)) else JSONObject()
            if (SpeechProtocol.failureCode(result, json) != null) return fail()
            val finalText = if (result.last) WakeQuestionSpeech.finalText(json) else null
            dispatch.submit(permit, current) {
                if (finalText == null) ready.complete(Unit)
                else if (sealed) final.complete(finalText) else fail()
            }
        } catch (_: Exception) { fail() }
    }

    override fun onMessage(webSocket: WebSocket, text: String) { fail() }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { fail() }
    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (!final.isCompleted) fail() }

    private fun fail() {
        val failure = IOException("WAKE_SPEECH_INTERRUPTED")
        ready.completeExceptionally(failure)
        final.completeExceptionally(failure)
    }
}
