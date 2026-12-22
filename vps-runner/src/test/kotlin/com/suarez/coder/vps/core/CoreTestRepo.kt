package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import org.json.JSONObject
import java.io.File

/** A small real git repository with a `gradlew` that behaves as a test tells it to. */
internal class CoreTestRepo(
    val root: File,
) {
    val tools = VpsLocalTools(root = root)
    val toolbox = CoreToolbox(root, tools)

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

    /** The body of the fake build. It is written by `cp` from a text file, so no test process ever runs a half-written script. */
    fun gradlew(body: String) {
        val source = write(".tessera/gradlew.txt", "#!/bin/bash\n$body\n")
        val copy = ProcessBuilder("bash", "-c", "cp '${source.path}' '${root.path}/gradlew' && chmod +x '${root.path}/gradlew'").start()
        check(copy.waitFor() == 0)
    }

    fun session(): CoreSession = CoreSession("system", "task").also { toolbox.sync(it) }

    fun call(
        session: CoreSession,
        name: String,
        vararg args: Pair<String, Any>,
    ): String = toolbox.execute(CoreToolCall("c", name, JSONObject().apply { args.forEach { put(it.first, it.second) } }), session).text
}
