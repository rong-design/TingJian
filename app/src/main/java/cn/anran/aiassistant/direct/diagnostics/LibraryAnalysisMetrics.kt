package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.sheets.LibraryUse
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONArray
import org.json.JSONObject

/** A bounded, process-local sample. Diagnostics get numeric observations and per-report aliases only. */
internal class LibraryAnalysisMetrics(private val current: () -> Scope) {
    data class Scope(val epoch: Long, val visibility: Long)
    enum class Result { FOUND, NO_MATCH, UNAVAILABLE }
    enum class Route { LIVE, RECORDING_SUMMARY, LOGICAL_PART, LOGICAL_FINAL }

    data class Tokens(val input: Long? = null, val output: Long? = null, val total: Long? = null) {
        companion object {
            fun reported(usage: JSONObject?): Tokens {
                fun count(key: String) = when (val count = usage?.opt(key)) {
                    is Int -> count.toLong().takeIf { it >= 0 }
                    is Long -> count.takeIf { it >= 0 }
                    else -> null
                }
                return Tokens(count("prompt_tokens"), count("completion_tokens"), count("total_tokens"))
            }
        }
    }

    private data class Lookup(
        val use: LibraryUse, val result: Result, val elapsedMs: Long,
        val hits: Int, val snapshot: String?,
    )
    private data class Attempt(val route: Route, val snapshot: String?, val elapsedMs: Long, val tokens: Tokens)
    private data class Window(
        val lookups: List<Lookup> = emptyList(), val attempts: List<Attempt> = emptyList(),
        val lostLookups: Long = 0, val lostAttempts: Long = 0,
    )

    private var scope: Scope? = null
    private val lookups = ArrayDeque<Lookup>()
    private val attempts = ArrayDeque<Attempt>()
    private var lostLookups = 0L
    private var lostAttempts = 0L

    @Synchronized fun lookup(
        stamp: Scope, use: LibraryUse, result: Result, elapsedMs: Long,
        hits: Int = 0, snapshot: String? = null,
    ) {
        if (!useScope(stamp)) return
        if (lookups.size == LIMIT) { lookups.removeFirst(); lostLookups++ }
        lookups.addLast(Lookup(use, result, elapsedMs.coerceAtLeast(0), hits, snapshot))
    }

    @Synchronized fun attempt(stamp: Scope, route: Route, snapshot: String?, elapsedMs: Long, tokens: Tokens) {
        if (!useScope(stamp)) return
        if (attempts.size == LIMIT) { attempts.removeFirst(); lostAttempts++ }
        attempts.addLast(Attempt(route, snapshot, elapsedMs.coerceAtLeast(0), tokens))
    }

    private fun useScope(stamp: Scope): Boolean {
        if (current() != stamp) return false
        if (scope != stamp) {
            lookups.clear()
            attempts.clear()
            lostLookups = 0
            lostAttempts = 0
            scope = stamp
        }
        return true
    }

    @Synchronized private fun window(stamp: Scope): Window =
        if (useScope(stamp)) Window(lookups.toList(), attempts.toList(), lostLookups, lostAttempts) else Window()

    fun snapshot(stamp: Scope, salt: String): JSONObject {
        val window = window(stamp)
        fun alias(snapshot: String?): Any = snapshot?.let { DiagnosticPolicy.alias(salt, it) } ?: JSONObject.NULL
        return JSONObject()
            .put("scope", "CURRENT_PROCESS_CURRENT_ACCESS")
            .put("lookups_omitted", window.lostLookups)
            .put("ark_attempts_omitted", window.lostAttempts)
            .put("lookups", JSONArray(window.lookups.map {
                JSONObject().put("use", it.use.name).put("result", it.result.name)
                    .put("elapsed_ms", it.elapsedMs).put("selected_rows", it.hits)
                    .put("snapshot_alias", alias(it.snapshot))
            }))
            .put("ark_attempts", JSONArray(window.attempts.map {
                JSONObject().put("route", it.route.name).put("with_history", it.snapshot != null)
                    .put("snapshot_alias", alias(it.snapshot))
                    .put("elapsed_ms", it.elapsedMs).put("input_tokens", it.tokens.input ?: JSONObject.NULL)
                    .put("output_tokens", it.tokens.output ?: JSONObject.NULL)
                    .put("total_tokens", it.tokens.total ?: JSONObject.NULL)
            }))
    }

    companion object {
        internal const val LIMIT = 128
        fun stamp() = Scope(OperationGate.epoch.get(), LibraryAccess.visibility.value)
        val recent = LibraryAnalysisMetrics(::stamp)
    }
}
