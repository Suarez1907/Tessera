package com.suarez.coder.vps.sandbox

import java.io.File

enum class SandboxBackend {
    BWRAP,
    UNSHARE,
    PROCESS_FALLBACK,
}

data class OsSandboxConfig(
    val enabled: Boolean = false,
    val worktreeDir: File,
    val writableCacheDirs: List<File> = emptyList(),
    val allowNetwork: Boolean = true,
    val unsharePid: Boolean = true,
)

data class SandboxedCommand(
    val backend: SandboxBackend,
    val command: List<String>,
    val fallbackReason: String? = null,
)

object OsWorktreeSandbox {
    fun isEnabledFromEnv(env: Map<String, String> = System.getenv()): Boolean =
        env["TESSERA_OS_SANDBOX"]?.trim()?.lowercase() in setOf("1", "true", "yes")

    fun detectBackend(whichLookup: (String) -> String? = ::defaultWhich): SandboxBackend =
        when {
            whichLookup("bwrap") != null -> SandboxBackend.BWRAP
            whichLookup("unshare") != null -> SandboxBackend.UNSHARE
            else -> SandboxBackend.PROCESS_FALLBACK
        }

    fun wrapCommand(
        rawCommand: List<String>,
        config: OsSandboxConfig,
        backendOverride: SandboxBackend? = null,
        whichLookup: (String) -> String? = ::defaultWhich,
    ): SandboxedCommand {
        if (!config.enabled || rawCommand.isEmpty()) {
            return SandboxedCommand(SandboxBackend.PROCESS_FALLBACK, rawCommand, "sandbox_disabled")
        }

        return when (backendOverride ?: detectBackend(whichLookup)) {
            SandboxBackend.BWRAP -> {
                SandboxedCommand(SandboxBackend.BWRAP, bwrapCommand(rawCommand, config))
            }

            SandboxBackend.UNSHARE -> {
                SandboxedCommand(SandboxBackend.UNSHARE, unshareCommand(rawCommand, config))
            }

            SandboxBackend.PROCESS_FALLBACK -> {
                SandboxedCommand(
                    SandboxBackend.PROCESS_FALLBACK,
                    rawCommand,
                    "os_sandbox_binary_unavailable",
                )
            }
        }
    }

    private fun bwrapCommand(
        rawCommand: List<String>,
        config: OsSandboxConfig,
    ): List<String> {
        val worktree = config.worktreeDir.canonicalFile.path
        val command =
            mutableListOf(
                "bwrap",
                "--ro-bind",
                "/usr",
                "/usr",
                "--ro-bind-try",
                "/bin",
                "/bin",
                "--ro-bind-try",
                "/lib",
                "/lib",
                "--ro-bind-try",
                "/lib64",
                "/lib64",
                "--ro-bind-try",
                "/etc",
                "/etc",
                "--proc",
                "/proc",
                "--dev",
                "/dev",
                "--tmpfs",
                "/tmp",
                "--bind",
                worktree,
                worktree,
            )
        config.writableCacheDirs.filter(File::exists).forEach { cacheDir ->
            val path = cacheDir.canonicalFile.path
            command += listOf("--bind", path, path)
        }
        command += listOf("--chdir", worktree, "--die-with-parent")
        if (config.unsharePid) command += "--unshare-pid"
        if (!config.allowNetwork) command += "--unshare-net"
        command += "--"
        command += rawCommand
        return command
    }

    private fun unshareCommand(
        rawCommand: List<String>,
        config: OsSandboxConfig,
    ): List<String> {
        val command = mutableListOf("unshare", "--mount", "--map-root-user")
        if (config.unsharePid) command += listOf("--pid", "--fork")
        if (!config.allowNetwork) command += "--net"
        command += "--"
        command += rawCommand
        return command
    }

    private fun defaultWhich(binary: String): String? =
        System
            .getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .asSequence()
            .filter(String::isNotBlank)
            .map { File(it, binary) }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
}
