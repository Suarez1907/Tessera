package com.suarez.coder.vps.lsp

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.util.concurrent.TimeUnit

/**
 * Client for the hot sandbox's `POST /v1/lsp/query` (definition only). Every failure becomes a one-line [Outcome.Failed]
 * that points the model at rg_search, so a missing or slow sandbox never fails the job.
 */
class HotSandboxLspClient(
    baseUrl: String,
    private val token: String,
    private val repo: String,
    private val branch: String,
    httpClient: OkHttpClient,
    timeoutMs: Long = TIMEOUT_MS,
) {
    private val endpoint = baseUrl.trimEnd('/') + "/v1/lsp/query"
    private val client = httpClient.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()

    sealed interface Outcome {
        data class Found(
            val text: String,
        ) : Outcome

        data class Failed(
            val message: String,
        ) : Outcome
    }

    /** [line0] and [character] are 0-based LSP positions. [content] is the worker's current file text, if sent. */
    fun definition(
        path: String,
        line0: Int,
        character: Int,
        content: String?,
    ): Outcome = query("definition", "definition", DEFINITION_MAX, path, line0, character, content)

    /**
     * Usages of the symbol at [line0]/[character], declaration excluded (the sandbox sends includeDeclaration=false).
     * Capped at [REFERENCES_MAX] locations; the rest is reported as a truncation marker line.
     */
    fun references(
        path: String,
        line0: Int,
        character: Int,
        content: String?,
    ): Outcome = query("references", "reference", REFERENCES_MAX, path, line0, character, content)

    private fun query(
        action: String,
        label: String,
        maxLocations: Int,
        path: String,
        line0: Int,
        character: Int,
        content: String?,
    ): Outcome {
        val body =
            JSONObject()
                .put("repo", repo)
                .put("branch", branch)
                .put("path", path)
                .put("action", action)
                .put("line", line0)
                .put("character", character)
        if (content != null) body.put("content", content)
        val req =
            Request
                .Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $token")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
        return try {
            client.newCall(req).execute().use { res -> parse(res.code, res.body?.string().orEmpty(), path, label, maxLocations) }
        } catch (_: InterruptedIOException) {
            Outcome.Failed("LSP timed out after ${TIMEOUT_MS / 1000} s; use rg_search instead.")
        } catch (_: ConnectException) {
            Outcome.Failed("LSP unavailable: hot sandbox unreachable; use rg_search instead.")
        } catch (e: IOException) {
            Outcome.Failed("LSP request failed (${e.javaClass.simpleName}); use rg_search instead.")
        }
    }

    private fun parse(
        code: Int,
        raw: String,
        path: String,
        label: String,
        maxLocations: Int,
    ): Outcome =
        when (code) {
            200 -> parseOk(raw, path, label, maxLocations)
            400 -> Outcome.Failed("LSP rejected the position for $path (400); use rg_search instead.")
            401 -> Outcome.Failed("LSP auth failed (401); check HOT_SANDBOX_TOKEN.")
            404 -> Outcome.Failed("LSP: $path or repo not found on the sandbox (404); use rg_search instead.")
            else -> Outcome.Failed("LSP error (HTTP $code); use rg_search instead.")
        }

    private fun parseOk(
        raw: String,
        path: String,
        label: String,
        maxLocations: Int,
    ): Outcome {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return Outcome.Failed("LSP returned an invalid response; use rg_search instead.")
        if (!json.optBoolean("ok", false)) {
            val note = json.optString("note").ifBlank { "no language server answered" }
            return Outcome.Failed("LSP unavailable: $note; use rg_search instead.")
        }
        val locations = locations(json.opt("result"))
        if (locations.isEmpty()) return Outcome.Failed("LSP found no $label for $path at that position; use rg_search instead.")
        val lines = locations.take(maxLocations).map { "$label: $it" }.toMutableList()
        if (locations.size > maxLocations) lines += "REFERENCES_TRUNCATED: more than $maxLocations $label locations; narrow with rg_search."
        return Outcome.Found(lines.joinToString("\n"))
    }

    /** Location, LocationLink, or a list of either, as `path:line:character` (1-based line). */
    private fun locations(result: Any?): List<String> {
        val items: List<JSONObject> =
            when (result) {
                is JSONObject -> listOf(result)
                is JSONArray -> (0 until result.length()).mapNotNull { result.optJSONObject(it) }
                else -> emptyList()
            }
        return items.mapNotNull { item ->
            val uri = item.optString("targetUri").ifBlank { item.optString("uri") }
            val range = item.optJSONObject("targetSelectionRange") ?: item.optJSONObject("targetRange") ?: item.optJSONObject("range")
            val start = range?.optJSONObject("start") ?: return@mapNotNull null
            if (uri.isBlank()) return@mapNotNull null
            "${displayPath(uri)}:${start.optInt("line") + 1}:${start.optInt("character")}"
        }
    }

    /** Strips the sandbox's workspace prefix so the model sees a repo-relative path where it can. */
    private fun displayPath(uri: String): String {
        val plain = uri.removePrefix("file://")
        val marker = "/${repo.substringAfter('/')}/"
        return if (plain.contains(marker)) plain.substringAfter(marker) else plain
    }

    companion object {
        const val TIMEOUT_MS = 10_000L
        private const val DEFINITION_MAX = 10
        const val REFERENCES_MAX = 200
        private val JSON_TYPE = "application/json".toMediaType()

        /** Null unless HOT_SANDBOX_URL and HOT_SANDBOX_TOKEN are both set, so the tools report "unavailable" instead of guessing. */
        fun fromEnv(
            env: (String) -> String?,
            repo: String,
            branch: String,
            httpClient: OkHttpClient,
        ): HotSandboxLspClient? {
            val url = env("HOT_SANDBOX_URL")?.trim().orEmpty()
            val token = env("HOT_SANDBOX_TOKEN")?.trim().orEmpty()
            if (url.isBlank() || token.isBlank() || repo.isBlank() || branch.isBlank()) return null
            return HotSandboxLspClient(url, token, repo, branch, httpClient)
        }
    }
}
