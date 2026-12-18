package com.suarez.coder.vps.chat

import com.suarez.coder.llm.Http
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * The chat model: one OpenAI-compatible `chat/completions` endpoint with native tool calling.
 *
 * Configured from `TESSERA_CHAT_BASE_URL`, `TESSERA_CHAT_API_KEY` and `TESSERA_CHAT_MODEL`. Without a complete
 * configuration every call fails, and the engine reports the turn as `model_unavailable`.
 */
data class ChatModelConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
) {
    /** Never print the API key. */
    override fun toString(): String = "ChatModelConfig(baseUrl=$baseUrl, model=$model, apiKey=***)"

    companion object {
        fun fromEnv(envProvider: (String) -> String?): ChatModelConfig? {
            val baseUrl = envProvider("TESSERA_CHAT_BASE_URL")?.trim()?.trimEnd('/').orEmpty()
            val apiKey = envProvider("TESSERA_CHAT_API_KEY")?.trim().orEmpty()
            val model = envProvider("TESSERA_CHAT_MODEL")?.trim().orEmpty()
            if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) return null
            return ChatModelConfig(baseUrl, apiKey, model)
        }
    }
}

class OpenAiCompatChatLlmClient(
    private val config: ChatModelConfig?,
    private val httpClient: OkHttpClient = Http.client,
) : ChatLlmClient {
    override fun complete(
        systemPrompt: String,
        messages: List<ChatMessage>,
        request: ChatTurnRequest,
        availableTools: Set<String>,
    ): ChatLlmResponse {
        val cfg = config ?: throw IllegalStateException("Chat model is not configured")
        val payload =
            JSONObject()
                .put("model", cfg.model)
                .put("messages", buildMessages(systemPrompt, messages))
        val tools = toolDefinitions(availableTools)
        if (tools.length() > 0) payload.put("tools", tools).put("tool_choice", "auto")

        val httpRequest =
            Request
                .Builder()
                .url("${cfg.baseUrl}/chat/completions")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Accept", "application/json")
                .post(payload.toString().toRequestBody(Http.JSON))
                .build()
        httpClient.newCall(httpRequest).execute().use { response ->
            // The body is not echoed: provider error bodies can contain request details.
            if (!response.isSuccessful) throw IOException("Chat model HTTP ${response.code}")
            val text = response.body?.string().orEmpty()
            return parseResponse(text)
        }
    }

    private fun buildMessages(
        systemPrompt: String,
        messages: List<ChatMessage>,
    ): JSONArray {
        val out = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (m in messages) {
            when (m.role) {
                "user" -> out.put(JSONObject().put("role", "user").put("content", m.content))
                "assistant" -> {
                    val obj = JSONObject().put("role", "assistant").put("content", m.content)
                    if (m.toolCalls.isNotEmpty()) {
                        obj.put(
                            "tool_calls",
                            JSONArray(
                                m.toolCalls.map {
                                    JSONObject()
                                        .put("id", it.id)
                                        .put("type", "function")
                                        .put("function", JSONObject().put("name", it.name).put("arguments", it.argumentsJson))
                                },
                            ),
                        )
                    }
                    out.put(obj)
                }

                "tool" -> out.put(JSONObject().put("role", "tool").put("tool_call_id", m.toolCallId).put("content", m.content))
            }
        }
        return out
    }

    private fun parseResponse(text: String): ChatLlmResponse {
        val message =
            JSONObject(text)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
        val content = if (message.isNull("content")) "" else message.optString("content", "")
        val calls = message.optJSONArray("tool_calls").orEmpty()
        val toolCalls =
            (0 until calls.length()).map { i ->
                val call = calls.getJSONObject(i)
                val function = call.getJSONObject("function")
                ChatToolCall(
                    id = call.getString("id"),
                    name = function.getString("name"),
                    argumentsJson = function.optString("arguments", "{}"),
                )
            }
        return ChatLlmResponse(content = content, toolCalls = toolCalls)
    }

    private fun JSONArray?.orEmpty(): JSONArray = this ?: JSONArray()

    companion object {
        /** Tool schemas offered to the model. Only tools present in [availableTools] are sent. */
        fun toolDefinitions(availableTools: Set<String>): JSONArray {
            val all =
                linkedMapOf(
                    "read_repo_file" to
                        ("Read a file from the session's repository (read-only). Paths are relative to the repo root." to
                            schema(
                                "path" to "string",
                                "startLine" to "integer",
                                "endLine" to "integer",
                                required = listOf("path"),
                            )),
                    "grep_repo" to
                        ("Search the session's repository with a regular expression (read-only)." to
                            schema("query" to "string", "path" to "string", required = listOf("query"))),
                    "web_search" to
                        ("Search the web for current information." to schema("query" to "string", required = listOf("query"))),
                    "web_fetch" to
                        ("Fetch the text of a web page." to schema("url" to "string", required = listOf("url"))),
                    "browser_open" to
                        ("Open a web page in a browser and read it." to schema("url" to "string", required = listOf("url"))),
                    "start_coding_job" to
                        (
                            "Start a coding job that changes the repository. Only call when the user wants code written or changed. " +
                                "The user must confirm before the job starts." to
                                schema("prompt" to "string", required = listOf("prompt"))
                        ),
                )
            return JSONArray(
                all.filterKeys { it in availableTools }.map { (name, spec) ->
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", name)
                                .put("description", spec.first)
                                .put("parameters", spec.second),
                        )
                },
            )
        }

        private fun schema(
            vararg properties: Pair<String, String>,
            required: List<String>,
        ): JSONObject {
            val props = JSONObject()
            properties.forEach { (name, type) -> props.put(name, JSONObject().put("type", type)) }
            return JSONObject()
                .put("type", "object")
                .put("properties", props)
                .put("required", JSONArray(required))
        }
    }
}
