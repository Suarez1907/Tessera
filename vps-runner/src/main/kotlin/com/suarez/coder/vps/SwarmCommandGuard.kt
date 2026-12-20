package com.suarez.coder.vps

/**
 * Swarm alt işçisinin ortam kurulum komutlarını engeller.
 * Projenin kendi derleme/test komutları (./gradlew, npm test, npm run, pytest, godot --headless) serbesttir.
 *
 * Açık izin yalnızca tek bir basit komut için geçerlidir. Komut zincirleme (`;`, `&&`, `||`, `|`, `&`),
 * yeni satır, komut yerine koyma (`$(...)`, backtick, `<(...)`, `>(...)`) içeriyorsa izin uygulanmaz ve
 * kurulum kalıbı engellenir.
 */
object SwarmCommandGuard {
    const val BLOCKED_MESSAGE =
        "Ortam kurulumu alt işçide yapılmaz; doğrulamayı atla ve özetinde belirt"

    /** Shell operators and substitutions that let a second command run behind an allowed prefix. */
    private val shellChainPattern = Regex("""[;&|`\n\r]|\$\(|<\(|>\(""")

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
        val matchable = quoteNoise.replace(cmd, "")
        val hasInstallPattern = blockedPatterns.any { it.containsMatchIn(matchable) }
        if (!hasInstallPattern) return null
        // İzin yalnızca zincir/komut yerine koyma içermeyen tek komutlarda geçerli.
        if (isAllowedProjectCommand(cmd)) return null
        return BLOCKED_MESSAGE
    }

    fun isBlocked(command: String?): Boolean = blockedReason(command) != null

    fun isAllowedProjectCommand(command: String): Boolean {
        val cmd = command.trim()
        if (shellChainPattern.containsMatchIn(cmd)) return false
        return cmd.startsWith("./gradlew") ||
            cmd.startsWith("gradlew") ||
            Regex("""^npm\s+(test|run)\b""").containsMatchIn(cmd) ||
            Regex("""^pytest\b""").containsMatchIn(cmd) ||
            Regex("""^python3?\s+-m\s+pytest\b""").containsMatchIn(cmd) ||
            Regex("""^godot\b[^|;&]*--headless\b""").containsMatchIn(cmd)
    }
}
