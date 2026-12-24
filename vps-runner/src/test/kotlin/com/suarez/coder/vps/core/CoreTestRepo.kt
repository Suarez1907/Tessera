package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import org.json.JSONObject
import java.io.File

/** A small real git repository with a `gradlew` that behaves as a test tells it to. */
internal class CoreTestRepo(
    val root: File,
    patienceMs: Long = LongCommands.PATIENCE_MS,
) {
    val tools = VpsLocalTools(root = root)
    val toolbox = CoreToolbox(root, tools, shell = CoreShell(root, tools, patienceMs = patienceMs))

    init {
        git("init", "-q")
        write(".gitignore", "/build/\n/*/build/\n.tessera/\n")
    }

    fun write(
        path: String,
        text: String,
    ): File =
        File(root, path).apply {
            parentFile.mkdirs()
            writeText(text)
        }

    fun read(path: String): String = File(root, path).readText()

    fun commit() {
        git("add", "-A")
        git("-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "--no-verify", "-m", "x")
    }

    fun git(vararg args: String): String {
        val p = ProcessBuilder(listOf("git") + args).directory(root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "git ${args.joinToString(" ")}: $out" }
        return out
    }

    /** The body of the fake build. */
    fun gradlew(body: String) = script(File(root, "gradlew"), body)

    /** A program called [name] that the commands of the job find before the one of this machine. */
    fun program(
        name: String,
        body: String,
    ) {
        val folder = File(root, ".tessera/programs")
        script(File(folder, name), body)
        tools.shellEnvironment += "PATH" to "${folder.path}:${System.getenv("PATH")}"
    }

    /** Written by `cp` from a text file, so no test process ever runs a half-written script. */
    private fun script(
        file: File,
        body: String,
    ) {
        val source = write(".tessera/${file.name}.txt", "#!/bin/bash\n$body\n")
        file.parentFile.mkdirs()
        val copy = ProcessBuilder("bash", "-c", "cp '${source.path}' '${file.path}' && chmod +x '${file.path}'").start()
        check(copy.waitFor() == 0)
    }

    fun session(): CoreSession = CoreSession("system", "task").also { toolbox.sync(it) }

    fun call(
        session: CoreSession,
        name: String,
        vararg args: Pair<String, Any>,
    ): String = toolbox.execute(CoreToolCall("c", name, JSONObject().apply { args.forEach { put(it.first, it.second) } }), session).text
}
