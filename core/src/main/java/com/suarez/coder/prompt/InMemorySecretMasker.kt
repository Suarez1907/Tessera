package com.suarez.coder.prompt

import com.suarez.coder.security.SecretDetector
import org.json.JSONArray
import org.json.JSONObject

/**
 * Magpie-style deterministic, session-scoped in-memory secret masker.
 *
 * Replaces detected API keys, Bearer credentials, private keys, and inline environment secrets with stable
 * placeholders (`__TESSERA_SECRET_1__`, `__TESSERA_SECRET_2__`, …) before LLM requests without mutating
 * the immutable KV-cache prefix ([maskAppendOnlyMessages]). Raw secrets stay strictly in volatile memory
 * and can be restored only for authorized local tool execution ([restoreForLocalExecution]).
 */
class InMemorySecretMasker(
    knownSecrets: Collection<String> = emptyList(),
) {
    private val lock = Any()
    private val secretToPlaceholder = LinkedHashMap<String, String>()
    private val placeholderToSecret = LinkedHashMap<String, String>()
    private val registeredSecrets = ArrayList<String>()
    private var nextIndex = 1

    init {
        knownSecrets
            .map { it.trim() }
            .filter { it.length >= MIN_KNOWN_SECRET_LENGTH && !PLACEHOLDER_REGEX.matches(it) }
            .distinct()
            .sortedByDescending { it.length }
            .forEach { registeredSecrets += it }
    }

    /** Masks all known and pattern-matched secrets deterministically with session placeholders. */
    fun mask(text: String): String {
        if (text.isEmpty()) return text
        synchronized(lock) {
            var current = text
            // 1. Registered session secrets first (exact length-descending order).
            for (secret in registeredSecrets) {
                if (current.contains(secret)) {
                    val token = placeholderForLocked(secret)
                    current = current.replace(secret, token)
                }
            }
            // 2. PEM private key blocks.
            current =
                PEM_PRIVATE_KEY_REGEX.replace(current) { match ->
                    placeholderForLocked(match.value)
                }
            // 3. Bearer headers (preserve "Bearer " framing while replacing credential).
            current =
                BEARER_TOKEN_REGEX.replace(current) { match ->
                    val prefix = match.groupValues[1]
                    val credential = match.groupValues[2]
                    if (isAlreadyMasked(credential) || SecretDetector.isReference(credential) || WORD.matches(credential)) match.value else "$prefix${placeholderForLocked(credential)}"
                }
            // 4. Inline env secret assignments (preserve KEY= framing).
            current =
                INLINE_ENV_SECRET_REGEX.replace(current) { match ->
                    val prefix = match.groupValues[1]
                    val value = match.groupValues[2]
                    if (isAlreadyMasked(value) || SecretDetector.isReference(value)) match.value else "$prefix${placeholderForLocked(value)}"
                }
            // 5. Well-known provider API key prefixes.
            current =
                PROVIDER_SECRET_REGEX.replace(current) { match ->
                    val value = match.value
                    if (isAlreadyMasked(value)) value else placeholderForLocked(value)
                }
            // 6. Anything else on the shared credential list (AWS, Stripe, JWT, URL credentials, ...).
            for (hit in SecretDetector.find(current).asReversed()) {
                if (isAlreadyMasked(hit.value) || PLACEHOLDER_FINDER_REGEX.containsMatchIn(hit.value)) continue
                current = current.replaceRange(hit.range, placeholderForLocked(hit.value))
            }
            return current
        }
    }

    /**
     * Masks append-only chat messages for LLM dispatch while leaving indices `0 until immutablePrefixCount`
     * byte-identical so the frozen KV-cache prefix is never invalidated mid-session.
     */
    fun maskAppendOnlyMessages(
        messages: List<JSONObject>,
        immutablePrefixCount: Int = 2,
    ): List<JSONObject> {
        val safePrefixCount = immutablePrefixCount.coerceAtLeast(0)
        return messages.mapIndexed { idx, msg ->
            if (idx < safePrefixCount) {
                msg
            } else {
                maskMessageJson(msg)
            }
        }
    }

    /**
     * Restores session placeholders back to original raw secrets strictly for authorized local execution.
     * Unauthorized callers receive [text] unchanged with placeholders still in place.
     */
    fun restoreForLocalExecution(
        text: String,
        authorized: Boolean,
    ): String {
        if (!authorized || text.isEmpty() || !text.contains(PLACEHOLDER_PREFIX)) return text
        synchronized(lock) {
            return PLACEHOLDER_FINDER_REGEX.replace(text) { match ->
                placeholderToSecret[match.value] ?: match.value
            }
        }
    }

    fun containsRawSecret(text: String): Boolean {
        if (text.isEmpty()) return false
        synchronized(lock) {
            if (registeredSecrets.any { text.contains(it) }) return true
            if (placeholderToSecret.values.any { text.contains(it) }) return true
        }
        return PEM_PRIVATE_KEY_REGEX.containsMatchIn(text) ||
            PROVIDER_SECRET_REGEX.containsMatchIn(text) ||
            BEARER_TOKEN_REGEX.findAll(text).any { it.groupValues[2].let { value -> !SecretDetector.isReference(value) && !WORD.matches(value) } } ||
            SecretDetector.find(text).any { !PLACEHOLDER_FINDER_REGEX.containsMatchIn(it.value) }
    }

    fun maskedSecretCount(): Int = synchronized(lock) { secretToPlaceholder.size }

    fun wipe() {
        synchronized(lock) {
            secretToPlaceholder.clear()
            placeholderToSecret.clear()
            registeredSecrets.clear()
            nextIndex = 1
        }
    }

    override fun toString(): String = "InMemorySecretMasker(count=${maskedSecretCount()})"

    private fun maskMessageJson(msg: JSONObject): JSONObject {
        val clone = JSONObject(msg.toString())
        when (val content = clone.opt("content")) {
            is String -> {
                val masked = mask(content)
                if (masked != content) clone.put("content", masked)
            }

            is JSONArray -> {
                val updated = JSONArray()
                for (i in 0 until content.length()) {
                    val item = content.opt(i)
                    if (item is JSONObject && item.has("text")) {
                        val copyItem = JSONObject(item.toString())
                        copyItem.put("text", mask(item.optString("text")))
                        updated.put(copyItem)
                    } else if (item is String) {
                        updated.put(mask(item))
                    } else {
                        updated.put(item)
                    }
                }
                clone.put("content", updated)
            }
        }
        return clone
    }

    private fun placeholderForLocked(secret: String): String {
        secretToPlaceholder[secret]?.let { return it }
        val placeholder = "$PLACEHOLDER_PREFIX${nextIndex++}$PLACEHOLDER_SUFFIX"
        secretToPlaceholder[secret] = placeholder
        placeholderToSecret[placeholder] = secret
        return placeholder
    }

    private fun isAlreadyMasked(value: String): Boolean = PLACEHOLDER_REGEX.matches(value) || value.contains("***REDACTED***")

    companion object {
        const val PLACEHOLDER_PREFIX = "__TESSERA_SECRET_"
        const val PLACEHOLDER_SUFFIX = "__"
        const val MIN_KNOWN_SECRET_LENGTH = 8

        private val PLACEHOLDER_REGEX = Regex("""^__TESSERA_SECRET_\d+__$""")
        private val PLACEHOLDER_FINDER_REGEX = Regex("""__TESSERA_SECRET_\d+__""")

        /** As in "Bearer authentication". */
        private val WORD = Regex("""[A-Za-z]?[a-z]+[.]?""")

        /** [text] without stand-ins, for a place where nobody can tell any more what they stand for. */
        fun withoutPlaceholders(text: String): String = PLACEHOLDER_FINDER_REGEX.replace(text, "***REDACTED***")

        /** The stand-ins that occur in [text], each once. */
        fun placeholdersIn(text: String): List<String> =
            if (text.contains(PLACEHOLDER_PREFIX)) PLACEHOLDER_FINDER_REGEX.findAll(text).map { it.value }.distinct().toList() else emptyList()

        private val PEM_PRIVATE_KEY_REGEX =
            Regex(
                """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
            )
        private val BEARER_TOKEN_REGEX =
            Regex(
                """(\bBearer\s+)([A-Za-z0-9._~+/=-]{12,})""",
                RegexOption.IGNORE_CASE,
            )
        private val INLINE_ENV_SECRET_REGEX =
            Regex(
                """(\b(?:GITHUB_TOKEN|GH_TOKEN|OPENAI_API_KEY|ANTHROPIC_API_KEY|AZURE_OPENAI_API_KEY|GEMINI_API_KEY|DEEPSEEK_API_KEY|API_KEY|SECRET_KEY|ACCESS_TOKEN|AUTH_TOKEN|PASSWORD)\s*=\s*)([^\s"'`;&|]{8,})""",
            )
        private val PROVIDER_SECRET_REGEX =
            Regex(
                """\b(?:gh[pous]_[A-Za-z0-9]{10,}|github_pat_[A-Za-z0-9_]{10,}|sk-ant-[A-Za-z0-9_-]{10,}|sk-or-[A-Za-z0-9_-]{10,}|sk-proj-[A-Za-z0-9_-]{10,}|sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{16,}|nvapi-[A-Za-z0-9_-]{16,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16})\b""",
            )
    }
}
