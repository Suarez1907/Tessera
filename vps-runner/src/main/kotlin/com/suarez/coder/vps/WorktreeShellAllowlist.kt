package com.suarez.coder.vps

import java.io.File

/** Narrow shell-token exceptions; every docker host bind is still confined to the job worktree. */
internal object WorktreeShellAllowlist {
    /** Reading from them and writing to them touches no file. */
    val STREAMS = setOf("/dev/null", "/dev/stdin", "/dev/stdout", "/dev/stderr")

    /** `curl -o /dev/null`: the option names where the output goes. A bare word would let `rm /dev/null` pass. */
    fun isStreamOption(
        tokens: List<String>,
        index: Int,
    ): Boolean = tokens[index] in STREAMS && index > 0 && tokens[index - 1] in OUTPUT_OPTIONS

    private val OUTPUT_OPTIONS = setOf("-o", "-O", "--output", "--output-document")

    fun isDevNullRedirection(
        tokens: List<String>,
        index: Int,
    ): Boolean {
        val token = tokens[index]
        if (Regex("""^(?:\d+|&)?>>?/dev/null$""").matches(token)) return true
        return token == "/dev/null" && index > 0 && tokens[index - 1].endsWith(">")
    }

    /** Returns the host side when [index] points at a docker `-v`/`--volume` bind specification. */
    fun dockerVolumeHost(
        tokens: List<String>,
        index: Int,
    ): String? {
        val token = tokens[index]
        val dockerRun =
            tokens.take(index).any { it.substringAfterLast('/').equals("docker", ignoreCase = true) } &&
                tokens.take(index).any { it.equals("run", ignoreCase = true) }
        if (!dockerRun) return null
        val specification =
            when {
                index > 0 && (tokens[index - 1] == "-v" || tokens[index - 1] == "--volume") -> token
                token.startsWith("--volume=") -> token.removePrefix("--volume=")
                token.startsWith("-v") && token.length > 2 -> token.removePrefix("-v")
                else -> return null
            }
        val colon = specification.indexOf(':')
        if (colon <= 0) return null
        return specification.substring(0, colon)
    }

    fun isDockerHostInsideWorktree(
        host: String,
        worktreeRoot: File,
    ): Boolean {
        if (host.isBlank() || host == "~" || host.startsWith("~/") || host.contains("../") || host == "..") return false
        val root = worktreeRoot.canonicalFile
        val worktreeVariable =
            listOf("\$PWD", "\${PWD}", "\$(pwd)", "\$WORKTREE", "\${WORKTREE}").firstOrNull { variable ->
                host == variable || host.startsWith("$variable/")
            }
        if (worktreeVariable != null) {
            val suffix = host.removePrefix(worktreeVariable)
            return !suffix.contains("..")
        }
        val resolved =
            runCatching {
                if (host.startsWith("/")) File(host).canonicalFile else File(root, host).canonicalFile
            }.getOrNull() ?: return false
        return resolved == root || resolved.path.startsWith(root.path + File.separator)
    }
}
