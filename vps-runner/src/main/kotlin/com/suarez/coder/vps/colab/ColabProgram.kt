package com.suarez.coder.vps.colab

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * Google's own command line program for Colab. It lives in a folder that only this user can read, with its sign-in and its
 * notes, and it gets none of the runner's own environment.
 */
internal class ColabProgram(
    private val dir: File,
    /** Takes the place of the installed program in tests. */
    private val command: List<String>? = null,
    private val env: (String) -> String? = System::getenv,
) {
    class Answer(
        val exitCode: Int,
        val out: String,
        val err: String,
    ) {
        val isGood: Boolean get() = exitCode == 0

        /** What the program says went wrong, without the marks it puts in front and without a stack trace. */
        val problem: String
            get() {
                val lines = (err + "\n" + out).lines().map { it.trim() }.filter { it.isNotEmpty() }
                val own = lines.filter { it.startsWith(MARK) && !it.endsWith("...") }.joinToString(" ") { it.removePrefix(MARK).trim() }
                return own.ifEmpty { lines.lastOrNull().orEmpty() }.take(MAX_PROBLEM_CHARS)
            }

        /** It asked for a sign-in instead of doing what it was told. */
        val wantsSignIn: Boolean get() = SIGN_IN_WORDS in err || SIGN_IN_WORDS in out
    }

    private val home = File(dir, "home")
    private val place = File(dir, "program")
    private val installed = File(place, "tessera-version")

    val isInstalled: Boolean get() = command != null || (runCatching { installed.readText().trim() }.getOrNull() == PACKAGES.joinToString(" ") && File(place, "bin/colab").canExecute())

    /** Throws with what went wrong. Takes some ten seconds. */
    fun install() {
        if (isInstalled) return
        place.deleteRecursively()
        prepareHome()
        val python = File(place, "bin/python").path
        val steps =
            if (hasUv()) {
                listOf(listOf("uv", "venv", "-q", "--python", ">=3.12", place.path), listOf("uv", "pip", "install", "-q", "--python", python) + PACKAGES)
            } else {
                listOf(listOf("python3", "-m", "venv", place.path), listOf(python, "-m", "pip", "install", "-q", "--disable-pip-version-check") + PACKAGES)
            }
        for (step in steps) {
            val answer = execute(step, INSTALL_SEC)
            if (!answer.isGood) throw IOException("Colab programı kurulamadı: ${answer.err.trim().takeLast(MAX_PROBLEM_CHARS).ifEmpty { "kod ${answer.exitCode}" }}")
        }
        installed.writeText(PACKAGES.joinToString(" "))
    }

    /**
     * Runs `colab` with [args]. Ends it when the thread is interrupted or when [timeoutSec] are over. With [last] it is
     * over when that text was printed twice: closing its connection sometimes takes the program ten seconds more. It is
     * over too when the program has failed, because an open connection then keeps it from ending at all.
     * [connectSec] is how long it waits for a connection to a machine.
     */
    fun run(
        vararg args: String,
        timeoutSec: Long = DEFAULT_SEC,
        last: String? = null,
        connectSec: Int = CONNECT_SEC,
    ): Answer = execute(call() + args, timeoutSec, last, mapOf("REQUEST_TIMEOUT" to connectSec.toString()))

    /** Starts `colab` with [args] for someone who talks to it. */
    fun start(vararg args: String): Process {
        prepareHome()
        return builder(call() + args).start()
    }

    /** Takes the sign-in and every trace of the machines away. The program stays. */
    fun forget() {
        home.deleteRecursively()
    }

    /** The program notes every command of a machine with all it printed. Nobody reads that when the machine is gone. */
    fun forgetMachine(name: String) {
        listOf("history/$name.jsonl", "colab.log").forEach { File(home, ".config/colab-cli/$it").delete() }
    }

    /** A folder for what goes to a machine and comes back from it. */
    fun transferDir(): File = File(dir, "transfer").apply { mkdirs() }

    private fun call(): List<String> = command ?: listOf(File(place, "bin/colab").path)

    private fun hasUv(): Boolean = env("PATH").orEmpty().split(File.pathSeparator).any { File(it, "uv").canExecute() }

    private fun prepareHome() {
        dir.mkdirs()
        runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------")) }
        val settings = File(home, ".config/colab-cli/settings.json")
        if (settings.isFile) return
        settings.parentFile.mkdirs()
        // The version is ours to choose, and its notices would stand between its answers.
        settings.writeText(JSONObject().put("enable_update_check", false).toString())
    }

    private fun builder(command: List<String>): ProcessBuilder {
        val builder = ProcessBuilder(command).directory(dir)
        val own = builder.environment()
        val kept = PASSED_ON.mapNotNull { name -> env(name)?.let { name to it } }
        own.clear()
        own += kept
        own +=
            mapOf(
                "HOME" to home.path,
                "LANG" to "C.UTF-8",
                "TERM" to "dumb",
                "NO_COLOR" to "1",
                "PYTHONUNBUFFERED" to "1",
                "_TYPER_STANDARD_TRACEBACK" to "1",
                // A server has no desktop that could keep the sign-in, so a file does.
                "PYTHON_KEYRING_BACKEND" to "keyrings.alt.file.PlaintextKeyring",
                "COLAB_CLI_REQUEST_TIMEOUT" to "90",
                "COLAB_CLI_ASSIGN_RETRIES" to "1",
            )
        return builder
    }

    private fun execute(
        command: List<String>,
        timeoutSec: Long,
        last: String? = null,
        more: Map<String, String> = emptyMap(),
    ): Answer {
        prepareHome()
        val out = File.createTempFile("colab", ".out", transferDir())
        val err = File.createTempFile("colab", ".err", transferDir())
        try {
            val process = builder(command).apply { environment() += more }.redirectOutput(out).redirectError(err).start()
            process.outputStream.close()
            var isAnswered = false
            var hasFailed = false
            val isOver =
                try {
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
                    while (last != null && !isAnswered && !hasFailed && process.isAlive && System.nanoTime() < until) {
                        process.waitFor(LOOK_MS, TimeUnit.MILLISECONDS)
                        hasFailed = STACK_TRACE in err.readText()
                        isAnswered = out.readText().split(last).size > 2
                    }
                    if (isAnswered || hasFailed) process.waitFor(CLOSING_MS, TimeUnit.MILLISECONDS) else process.waitFor(until - System.nanoTime(), TimeUnit.NANOSECONDS)
                } catch (e: InterruptedException) {
                    end(process)
                    throw e
                }
            if (!isOver) end(process)
            val exitCode =
                when {
                    isOver -> process.exitValue()
                    isAnswered -> 0
                    hasFailed -> 1
                    else -> TIMED_OUT
                }
            return Answer(exitCode, out.readText(), err.readText() + if (exitCode == TIMED_OUT) "\n$MARK No answer within $timeoutSec s." else "")
        } finally {
            out.delete()
            err.delete()
        }
    }

    companion object {
        private val PACKAGES = listOf("google-colab-cli==0.8.1", "keyrings.alt==5.0.2")
        private val PASSED_ON = listOf("PATH", "HTTPS_PROXY", "HTTP_PROXY", "NO_PROXY", "https_proxy", "http_proxy", "no_proxy", "SSL_CERT_FILE", "REQUESTS_CA_BUNDLE")
        private const val MARK = "[colab]"
        private const val STACK_TRACE = "Traceback (most recent call last):"
        private const val SIGN_IN_WORDS = "To authorize colab-cli"
        private const val MAX_PROBLEM_CHARS = 500
        private const val DEFAULT_SEC = 120L
        private const val CONNECT_SEC = 10
        private const val INSTALL_SEC = 300L
        private const val LOOK_MS = 100L

        /** Enough for the program to keep what it did. */
        private const val CLOSING_MS = 1_000L
        const val TIMED_OUT = 124

        fun end(process: Process) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }
}
