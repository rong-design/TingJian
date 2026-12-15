package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.maintenance.JsonCanonical
import org.json.JSONObject
import java.security.MessageDigest

/** Audit metadata for the request prepared by the client. The endpoint may route the model alias. */
data class AnalysisProvenance(val requestedModel: String, val promptSha256: String, val schemaSha256: String) {
    fun encode(): JSONObject = JSONObject()
        .put("version", 1)
        .put("requested_model", requestedModel)
        .put("system_prompt_sha256", promptSha256)
        .put("schema_sha256", schemaSha256)

    companion object {
        const val POLICY_KEY = "local_request_provenance"
        private val modelPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,255}")
        private val hashPattern = Regex("[0-9a-f]{64}")

        fun capture(model: String, systemPrompt: String, schema: JSONObject): AnalysisProvenance? =
            model.takeIf(modelPattern::matches)?.let {
                AnalysisProvenance(it, hash(systemPrompt), hash(JsonCanonical.encode(schema)))
            }

        fun read(policy: String): AnalysisProvenance? = runCatching {
            val row = JSONObject(policy).getJSONObject(POLICY_KEY)
            require(row.keys().asSequence().toSet() == setOf("version", "requested_model", "system_prompt_sha256", "schema_sha256"))
            require(row.get("version") == 1)
            val model = row.get("requested_model") as String
            val prompt = row.get("system_prompt_sha256") as String
            val schema = row.get("schema_sha256") as String
            require(modelPattern.matches(model) && hashPattern.matches(prompt) && hashPattern.matches(schema))
            AnalysisProvenance(model, prompt, schema)
        }.getOrNull()

        fun originalRunId(id: String): String = id.removePrefix("reviewed:").removePrefix("restored:")

        private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
