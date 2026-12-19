package com.suarez.coder.vps.tools

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * P28a: packs a workspace subtree into a single LLM-friendly document using the MIT-licensed
 * `repomix` CLI (Tree-sitter signature compression, .gitignore aware).
 *
 * Gated by env flag `TESSERA_REPOMIX_TOOL` (default off). Strictly fail-open: [run] never throws.
 */
class RepomixContextTool(
    private val workspaceRoot: File,
    private val envProvider: (String) -> String? = System::getenv,
    private val runner: ProcessRunner = DefaultProcessRunner(),
    private val timeoutMs: Long = 120_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    data class Result(
        val ok: Boolean,
        val output: String,
        val truncated: Boolean,
        val fallbackReason: String? = null,
        val durationMs: Long = 0L,
    )

    /** Outcome of an external process. [exitCode] is -1 only by convention of custom runners. */
    data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String = "")

    /** Thrown by a [ProcessRunner] when the executable cannot be started. */
    class CliMissingException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    fun interface ProcessRunner {
        fun run(command: List<String>, workingDir: File, timeoutMs: Long): ProcessResult
    }

    fun isEnabled(): Boolean =
        try {
            envProvider(FLAG)?.trim()?.lowercase() in setOf("1", "true", "yes", "on")
        } catch (_: Throwable) {
            false
        }

    fun run(
        targetSubpath: String = ".",
        compress: Boolean = true,
        includePatterns: List<String> = emptyList(),
        style: String = "markdown",
        maxOutputChars: Int = 60_000,
    ): Result {
        val start = clock()
        fun fail(reason: String) = Result(false, "", false, reason, (clock() - start).coerceAtLeast(0L))
        return try {
            if (!isEnabled()) return fail("flag_disabled")
            val target = resolveTarget(targetSubpath) ?: return fail("path_outside_workspace")
            if (style !in ALLOWED_STYLES) return fail("invalid_style")
            val cmd = buildCommand(target, compress, includePatterns, style)
            val res = try {
                runner.run(cmd, workspaceRoot, timeoutMs)
            } catch (_: CliMissingException) {
                return fail("cli_unavailable")
            }
            if (res.exitCode != 0) return fail("exit_${res.exitCode}")
            val limit = maxOutputChars.coerceAtLeast(0)
            val truncated = res.stdout.length > limit
            val out = if (truncated) res.stdout.take(limit) else res.stdout
            Result(true, out, truncated, null, (clock() - start).coerceAtLeast(0L))
        } catch (t: Throwable) {
            fail("error_${t.javaClass.simpleName}")
        }
    }

    /** Returns the canonical target dir if it lies inside [workspaceRoot], else null. */
    internal fun resolveTarget(sub: String): File? {
        if (sub.contains('\u0000')) return null
        if (File(sub).isAbsolute) return null
        val root = workspaceRoot.canonicalFile
        val target = File(root, sub).canonicalFile
        val rootPath = root.toPath()
        return if (target.toPath().startsWith(rootPath)) target else null
    }

    internal fun buildCommand(
        target: File,
        compress: Boolean,
        includePatterns: List<String>,
        style: String,
    ): List<String> {
        val cmd = mutableListOf("repomix", "--stdout", "--style", style)
        if (compress) cmd += "--compress"
        val patterns = includePatterns.map { it.trim() }.filter { it.isNotEmpty() }
        if (patterns.isNotEmpty()) {
            cmd += "--include"
            cmd += patterns.joinToString(",")
        }
        cmd += target.path
        return cmd
    }

    class DefaultProcessRunner : ProcessRunner {
        override fun run(command: List<String>, workingDir: File, timeoutMs: Long): ProcessResult {
            val tmpOut = File.createTempFile("repomix-out", ".txt")
            val tmpErr = File.createTempFile("repomix-err", ".txt")
            try {
                val proc = try {
                    ProcessBuilder(command)
                        .directory(workingDir)
                        .redirectOutput(tmpOut)
                        .redirectError(tmpErr)
                        .start()
                } catch (e: java.io.IOException) {
                    throw CliMissingException("cannot start ${command.firstOrNull()}", e)
                }
                if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    return ProcessResult(124, "", "timeout")
                }
                return ProcessResult(proc.exitValue(), tmpOut.readText(), tmpErr.readText().take(2_000))
            } finally {
                tmpOut.delete()
                tmpErr.delete()
            }
        }
    }

    companion object {
        const val FLAG = "TESSERA_REPOMIX_TOOL"
        private val ALLOWED_STYLES = setOf("markdown", "xml", "plain")
    }
}
