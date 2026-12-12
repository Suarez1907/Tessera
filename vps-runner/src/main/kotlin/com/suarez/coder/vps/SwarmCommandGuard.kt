package com.suarez.coder.vps

/**
 * Swarm alt işçisinin ortam kurulum komutlarını engeller.
 * Projenin kendi derleme/test komutları (./gradlew, npm test, npm run, pytest, godot --headless) serbesttir.
 */
object SwarmCommandGuard {
    const val BLOCKED_MESSAGE =
        "Ortam kurulumu alt işçide yapılmaz; doğrulamayı atla ve özetinde belirt"

    private val blockedPatterns: List<Regex> =
        listOf(
            // apt / apt-get install|update|upgrade|remove (sudo/env önekleriyle)
            Regex("""\b(?:sudo\s+)?(?:env\s+\S+\s+)*(?:apt-get|apt)\s+(?:-\S+\s+)*(?:install|update|upgrade|remove|dist-upgrade)\b"""),
            // pip / pip3 install
            Regex("""\b(?:sudo\s+)?(?:env\s+\S+\s+)*(?:pip3?|python3?\s+-m\s+pip)\s+(?:-\S+\s+)*install\b"""),
            // npm install -g / npm i -g
            Regex("""\bnpm\s+(?:install|i)\s+(?:-\S+\s+)*-g\b"""),
            Regex("""\bnpm\s+(?:install|i)\s+--global\b"""),
            // sdkmanager
            Regex("""\bsdkmanager\b"""),
            // curl ... | sh / bash ; wget ... | sh
            Regex("""\b(?:curl|wget)\b[^|;&]*\|\s*(?:sudo\s+)?(?:sh|bash|zsh)\b"""),
            // wget ile kurulum: wget ... -O ... | sh zaten yukarıda; wget -qO- URL | sh de kapsanır.
            // curl/wget ile doğrudan script çalıştırma biçimleri
            Regex("""\b(?:curl|wget)\b[^|;&]*\|\s*(?:sudo\s+)?(?:env\s+\S+\s+)*(?:sh|bash)\b"""),
        )

    /** Komut engelleniyorsa [BLOCKED_MESSAGE], değilse null döner. */
    fun blockedReason(command: String?): String? {
        if (command.isNullOrBlank()) return null
        val cmd = command.trim()
        // İzinli proje komutları asla engellenmez (tek başına veya zincirin parçası olsa bile
        // kurulum kalıbı içermiyorsa). Kurulum kalıbı varsa yine de engelle.
        val hasInstallPattern = blockedPatterns.any { it.containsMatchIn(cmd) }
        if (!hasInstallPattern) return null
        // ./gradlew, npm test/run, pytest, godot --headless tek başına kurulum kalıbı içermez;
        // hasInstallPattern zaten false olur. Yine de açık izin listesi:
        if (isAllowedProjectCommand(cmd)) return null
        return BLOCKED_MESSAGE
    }

    fun isBlocked(command: String?): Boolean = blockedReason(command) != null

    fun isAllowedProjectCommand(command: String): Boolean {
        val cmd = command.trim()
        return cmd.startsWith("./gradlew") ||
            cmd.startsWith("gradlew") ||
            Regex("""^npm\s+(test|run)\b""").containsMatchIn(cmd) ||
            Regex("""^pytest\b""").containsMatchIn(cmd) ||
            Regex("""^python3?\s+-m\s+pytest\b""").containsMatchIn(cmd) ||
            Regex("""^godot\b[^|;&]*--headless\b""").containsMatchIn(cmd)
    }
}
