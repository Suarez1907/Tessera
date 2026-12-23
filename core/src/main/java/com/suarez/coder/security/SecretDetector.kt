package com.suarez.coder.security

/**
 * The one list of credential shapes, shared by every scanner and masker (core, app, vps-runner). Each pattern matches
 * the WHOLE token, so masking leaves nothing usable behind (the old scanners matched a fixed 10-character prefix and
 * left most of a 39-character Google key in place).
 */
object SecretDetector {
    /** [valueGroup] is the part of the match that has to be a value of its own and not a [isReference]. 0 checks nothing. */
    data class Kind(val name: String, val regex: Regex, val valueGroup: Int = 0)

    val KINDS: List<Kind> = listOf(
        Kind("google_api_key", Regex("AIza[0-9A-Za-z_\\-]{20,}")),
        Kind("github_token", Regex("\\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,255}\\b")),
        Kind("github_pat", Regex("\\bgithub_pat_[A-Za-z0-9_]{22,255}\\b")),
        Kind("anthropic_key", Regex("\\bsk-ant-[A-Za-z0-9_\\-]{20,}")),
        Kind("openrouter_key", Regex("\\bsk-or-[A-Za-z0-9_\\-]{20,}")),
        Kind("openai_key", Regex("\\bsk-(?:proj-|svcacct-|admin-)?[A-Za-z0-9_\\-]{20,}")),
        Kind("xai_key", Regex("\\bxai-[A-Za-z0-9]{20,}")),
        Kind("nvidia_key", Regex("\\bnvapi-[A-Za-z0-9_\\-]{20,}")),
        Kind("aws_access_key", Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b")),
        Kind("slack_token", Regex("\\bxox[abprs]-[A-Za-z0-9-]{10,}")),
        Kind("stripe_key", Regex("\\b(?:sk|rk)_(?:live|test)_[A-Za-z0-9]{16,}")),
        Kind("jwt", Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}")),
        Kind("bearer_header", Regex("(?i)\\b(?:authorization|bearer)\\s*[:=]?\\s*(?:bearer\\s+)?([A-Za-z0-9._~+/=-]{24,})"), valueGroup = 1),
        Kind("url_credentials", Regex("https?://[^/\\s:@]+:([^/\\s@]{6,})@"), valueGroup = 1),
    )

    /** A whole PEM private key block (RSA, EC, OPENSSH, PKCS#8, PGP), or just its header when the body is cut off. */
    val PRIVATE_KEY_BLOCK = Regex("-----BEGIN (?:[A-Z]+ )*PRIVATE KEY(?: BLOCK)?-----[\\s\\S]*?(?:-----END (?:[A-Z]+ )*PRIVATE KEY(?: BLOCK)?-----|$)")

    /** `{token}`, `\${token}`, `$TOKEN`, `$(cat token)`, `<token>` or `%s`. */
    private val TEMPLATE = Regex("""\$?\{\{?[^{}]*\}?\}|\$\w+|\$\([^()]*\)|<[^<>]+>|%(?:\(\w+\))?s""")

    /** `BuildConfig.API_KEY`, `System.getenv(` or `os.environ[`. A name with a digit in it may be a key and does not count. */
    private val CODE = Regex("""[A-Za-z_]+(?:\.[A-Za-z_]+)+[(\[,;)}\]]*|[A-Za-z_]+(?:\.[A-Za-z_]+)*[(\[][\w.,:]*[)\]]*[,;)}\]]*""")

    /** True for code that says where a credential comes from. Hiding it would keep a model from reading and changing that line. */
    fun isReference(value: String): Boolean = TEMPLATE.matches(value) || CODE.matches(value)

    data class Hit(val kind: String, val range: IntRange, val value: String)

    fun find(text: String): List<Hit> {
        val hits = ArrayList<Hit>()
        PRIVATE_KEY_BLOCK.findAll(text).forEach { hits += Hit("private_key", it.range, it.value) }
        for (k in KINDS) k.regex.findAll(text).forEach { m ->
            if (k.valueGroup > 0 && isReference(m.groupValues[k.valueGroup])) return@forEach
            if (hits.none { h -> m.range.first <= h.range.last && h.range.first <= m.range.last }) hits += Hit(k.name, m.range, m.value)
        }
        return hits.sortedBy { it.range.first }
    }

    fun containsSecret(text: String): Boolean = find(text).isNotEmpty()

    /** Replaces every detected credential (and the given literal [extra] secrets) with ***REDACTED***. */
    fun mask(text: String, extra: Collection<String> = emptyList()): String {
        var out = text
        for (s in extra.filter { it.length >= 8 }.sortedByDescending { it.length }) out = out.replace(s, "***REDACTED***")
        val hits = find(out)
        if (hits.isEmpty()) return out
        val sb = StringBuilder()
        var last = 0
        for (h in hits) {
            if (h.range.first < last) continue
            sb.append(out, last, h.range.first)
            sb.append(if (h.kind == "private_key") "***REDACTED PRIVATE KEY***" else "***REDACTED***")
            last = h.range.last + 1
        }
        sb.append(out, last, out.length)
        return sb.toString()
    }
}
