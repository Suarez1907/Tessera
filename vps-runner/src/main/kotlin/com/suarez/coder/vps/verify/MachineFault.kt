package com.suarez.coder.vps.verify

import java.io.File

/**
 * A build that failed because of the machine it ran on, before it looked at the project. No change to the code repairs
 * that, so it must not count against the worker: the change is delivered, GitHub CI checks it, and the user hears what to
 * repair here. Only what cannot come from the project is listed; anything else stays a failed check.
 */
internal class MachineFault private constructor(
    /** One sentence for the user. */
    val words: String,
) {
    companion object {
        private val INIT_SCRIPT = Regex("""(?m)^Initialization script '([^'\n]+)'(?: line: (\d+))?""")
        private val WENT_WRONG = Regex("""(?m)^\* What went wrong:\s*\n(.+)$""")
        private val NO_SDK = Regex("""SDK location not found|Failed to install the following Android SDK packages""")
        private val NO_JAVA = Regex("""JAVA_HOME is (?:not set and no 'java' command could be found|set to an invalid directory)""")
        private const val NO_SPACE = "No space left on device"
        private const val MAX_REASON = 200

        /** Null when [output] of a failed build in [worktree] says nothing of that kind. */
        fun of(
            output: String,
            worktree: File,
        ): MachineFault? {
            val script = INIT_SCRIPT.find(output)?.takeIf { !File(it.groupValues[1]).canonicalFile.startsWith(worktree.canonicalFile) }
            return when {
                script != null -> {
                    val line = script.groupValues[2].let { if (it.isEmpty()) "" else ", satır $it" }
                    val why = WENT_WRONG.find(output, script.range.last)?.groupValues?.get(1)?.trim()?.take(MAX_REASON)
                    MachineFault("sunucudaki Gradle ayarı ${File(script.groupValues[1]).name} çalışmıyor$line${if (why == null) "" else ": $why"}")
                }
                NO_SPACE in output -> MachineFault("sunucunun diski dolu")
                NO_SDK.containsMatchIn(output) -> MachineFault("sunucuda bu projenin istediği Android SDK yok")
                NO_JAVA.containsMatchIn(output) -> MachineFault("sunucuda Java bulunamadı")
                else -> null
            }
        }
    }
}
