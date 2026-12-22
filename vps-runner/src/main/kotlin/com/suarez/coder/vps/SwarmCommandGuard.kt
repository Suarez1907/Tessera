package com.suarez.coder.vps

/**
 * Swarm alt işçisinin ortam kurulum komutlarını engeller.
 * Projenin kendi derleme/test komutları (./gradlew, npm test, npm run, pytest, godot --headless) serbesttir.
 *
 * Zincirlerde her basit komut ayrı denetlenir. Ayrıştırılamayan shell sözdizimi engellenir.
 */
object SwarmCommandGuard {
    const val BLOCKED_MESSAGE =
        "Ortam kurulumu alt işçide yapılmaz; doğrulamayı atla ve özetinde belirt"

    /** Shell operators and substitutions that let a second command run behind an allowed prefix. */
    private val shellChainPattern = Regex("""[;&|`\n\r()<>$]""")

    /** Quotes and backslashes are removed before matching, so `ap""t-get` or `"apt"-get` cannot split a pattern. */
    private val quoteNoise = Regex("""["'\\]""")

    private val blockedPatterns: List<Regex> =
        listOf(
            // apt / apt-get install|update|upgrade|remove (sudo/env önekleriyle)
            Regex("""\b(?:sudo\s+)?(?:env\s+\S+\s+)*(?:apt-get|apt)\s+(?:-\S+\s+)*(?:install|update|upgrade|remove|dist-upgrade)\b"""),
            // pip / pip3 install
            Regex("""\b(?:sudo\s+)?(?:env\s+\S+\s+)*(?:pip3?|python3?\s+-m\s+pip)\s+(?:-\S+\s+)*install\b"""),
            // npm install -g / npm i -g
            Regex("""\bnpm\s+(?:install|i)\s+(?:-\S+\s+)*-g\b"""),
            Regex("""\bnpm\s+(?:install|i)\s+--global\b"""),
            // npm -g install / npm --global install (global flag before the subcommand)
            Regex("""\bnpm\s+(?:-\S+\s+)*(?:-g|--global)\s+(?:install|i|add)\b"""),
            // sdkmanager
            Regex("""\bsdkmanager\b"""),
            // curl ... | sh / bash ; wget ... | sh
            Regex("""\b(?:curl|wget)\b[^|;&]*\|\s*(?:sudo\s+)?(?:sh|bash|zsh)\b"""),
            // curl/wget ile doğrudan script çalıştırma biçimleri
            Regex("""\b(?:curl|wget)\b[^|;&]*\|\s*(?:sudo\s+)?(?:env\s+\S+\s+)*(?:sh|bash)\b"""),
        )

    /** Komut engelleniyorsa [BLOCKED_MESSAGE], değilse null döner. */
    fun blockedReason(command: String?): String? {
        if (command.isNullOrBlank()) return null
        val cmd = command.trim()
        val parts = splitCommands(cmd) ?: return BLOCKED_MESSAGE
        if (blockedPatterns.any { it.containsMatchIn(quoteNoise.replace(cmd, "")) } &&
            Regex("""\b(?:curl|wget)\b[^|;&]*\|""").containsMatchIn(cmd)
        ) return BLOCKED_MESSAGE
        for (part in parts) {
            val matchable = quoteNoise.replace(part, "")
            if (Regex("""(?:^|[\s/])(?:sh|bash|zsh|dash|eval|source)(?:\s|$)""").containsMatchIn(matchable) ||
                Regex("""^(?:if|then|else|elif|fi|for|while|until|do|done|case|esac|function|\.|!)\s""").containsMatchIn(matchable) ||
                Regex("""^[A-Za-z_][A-Za-z0-9_]*=""").containsMatchIn(matchable)
            ) {
                return BLOCKED_MESSAGE
            }
            if (blockedPatterns.none { it.containsMatchIn(matchable) }) continue
            val withoutQuotedArguments = quotedArgument.replace(part, " ")
            if (!isAllowedProjectCommand(part) ||
                blockedPatterns.any { it.containsMatchIn(quoteNoise.replace(withoutQuotedArguments, "")) }
            ) return BLOCKED_MESSAGE
        }
        return null
    }

    /**
     * Like [blockedReason], but it lets shell syntax pass that it cannot take apart, as long as nothing in it looks like a set-up. The core
     * harness uses it: its branches run commands under the same rules as a job without branches, and most quick checks are heredocs.
     */
    fun setUpReason(command: String?): String? =
        blockedReason(command)?.takeIf { reason -> blockedPatterns.any { it.containsMatchIn(quoteNoise.replace(command.orEmpty(), "")) } }

    private val quotedArgument = Regex("""(?<=\s)(?:"[^"]*"|'[^']*')(?=\s|$)""")

    private fun splitCommands(command: String): List<String>? {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (c == '`' || c == '$' || c == '\r' || c == '\\' && i + 1 == command.length) return null
            if (c == '\\' && quote != '\'') {
                if (command[i + 1] == '\n' || command[i + 1] == '\r') return null
                current.append(c).append(command[++i])
            } else if (quote != null) {
                current.append(c)
                if (c == quote) quote = null
            } else when (c) {
                '\'', '"' -> {
                    quote = c
                    current.append(c)
                }
                '(', ')', '{', '}', '<', '>', '#', '*', '?', '[', ']', '~' -> return null
                ';', '&', '|', '\n' -> {
                    val part = current.toString().trim()
                    if (part.isEmpty()) return null
                    parts.add(part)
                    current.setLength(0)
                    if ((c == '&' || c == '|') && i + 1 < command.length && command[i + 1] == c) i++
                }
                else -> current.append(c)
            }
            i++
        }
        if (quote != null || current.isBlank()) return null
        parts.add(current.toString().trim())
        return parts
    }

    fun isBlocked(command: String?): Boolean = blockedReason(command) != null

    fun isAllowedProjectCommand(command: String): Boolean {
        val cmd = command.trim()
        if (shellChainPattern.containsMatchIn(cmd)) return false
        return Regex("""^(?:\./)?gradlew(?:\s|$)""").containsMatchIn(cmd) ||
            Regex("""^npm\s+(test|run)\b""").containsMatchIn(cmd) ||
            Regex("""^pytest\b""").containsMatchIn(cmd) ||
            Regex("""^python3?\s+-m\s+pytest\b""").containsMatchIn(cmd) ||
            Regex("""^godot\b[^|;&]*--headless\b""").containsMatchIn(cmd)
    }
}
