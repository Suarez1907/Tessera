package com.suarez.coder.vps.abilities

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * Programs that a worker installed and that stay for later jobs, whatever repository those are about. Each one has a folder
 * in [home], with a file [ABOUT] that says what it is for, and its commands stand in [BIN]. They come last on the PATH, so
 * nothing in here can take the place of git or of a build tool.
 */
class Toolbox(
    val home: File,
) {
    class Tool(
        val name: String,
        /** What it does and how it is called, in the words of the worker that installed it. */
        val about: String,
        val commands: List<String>,
        val addedAtMs: Long,
    )

    private val bin = File(home, BIN)

    fun tools(): List<Tool> {
        val commands = bin.listFiles().orEmpty().groupBy({ ownerOf(it) }, { it.name })
        return folders().map { dir ->
            Tool(dir.name, aboutOf(dir), commands[dir.name].orEmpty().sorted(), dir.lastModified())
        }
    }

    private val sizes = ConcurrentHashMap<String, Pair<Long, Long>>()

    /** How much room [name] takes. Reads the whole folder when it is new, so it is for people who look at the list and not for every job. */
    fun bytesOf(name: String): Long {
        val dir = File(home, name)
        val at = maxOf(dir.lastModified(), File(dir, ABOUT).lastModified())
        sizes[name]?.takeIf { it.first == at }?.let { return it.second }
        return dir.walkBottomUp().filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() }.also { sizes[name] = at to it }
    }

    /** Takes [name] and its commands away. False when there is no such tool. */
    fun remove(name: String): Boolean {
        val dir = folders().firstOrNull { it.name == name } ?: return false
        bin.listFiles().orEmpty().filter { ownerOf(it) == name }.forEach { Files.deleteIfExists(it.toPath()) }
        return dir.deleteRecursively()
    }

    /** What the shell of a job needs to use the tools and to add one. */
    fun environment(path: String): Map<String, String> {
        bin.mkdirs()
        return mapOf("TOOLBOX" to home.path, "PATH" to path + File.pathSeparator + bin.path)
    }

    /** One line for each tool, in an order that does not change. */
    fun lines(): List<String> =
        tools().take(MAX_LISTED).map { tool ->
            val calls = tool.commands.filter { it != tool.name }.let { if (it.isEmpty()) "" else " (${it.take(MAX_COMMANDS).joinToString(", ")})" }
            "- ${tool.name}$calls: ${tool.about.ifEmpty { "no $ABOUT file yet" }}"
        }

    private fun folders(): List<File> = home.listFiles { f -> f.isDirectory && f.name != BIN && !f.name.startsWith(".") }.orEmpty().sortedBy { it.name }

    /** The tool that a command belongs to: the folder its link leads to, else the folder of the same name. */
    private fun ownerOf(command: File): String {
        val target = runCatching { command.canonicalFile }.getOrDefault(command)
        val inside = target.path.removePrefix(home.canonicalPath + File.separator)
        val folder = if (inside == target.path) "" else inside.substringBefore(File.separatorChar)
        return if (folder.isEmpty() || folder == BIN) command.name.substringBeforeLast('.') else folder
    }

    private fun aboutOf(dir: File): String =
        runCatching {
            File(dir, ABOUT).takeIf { it.isFile }?.useLines { lines -> lines.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_ABOUT_LINES).joinToString(" ") }
        }.getOrNull().orEmpty().take(MAX_ABOUT_CHARS)

    companion object {
        const val ABOUT = "ABOUT"
        private const val BIN = "bin"
        private const val MAX_LISTED = 60
        private const val MAX_COMMANDS = 6
        private const val MAX_ABOUT_LINES = 3
        private const val MAX_ABOUT_CHARS = 320

        /** For the system message. */
        const val NOTE =
            "Programs that stay for later jobs live in \$TOOLBOX, each in a folder of its own, with their commands in \$TOOLBOX/bin, which is on the PATH. When the user names a tool " +
                "to work with, or you need one that is not here and will need it again, install it there: unpack a release, or use pip install --target, npm install --prefix or cargo install --root. " +
                "An installer that writes to the home folder gets HOME=\$TOOLBOX/<name>. Then link its command into \$TOOLBOX/bin, write \$TOOLBOX/<name>/$ABOUT (what it does and one example call, " +
                "two lines) and try it once. Read the project's own page first, and install nothing that looks unlike what the user asked for. Never put such a program into the repository."
    }
}
