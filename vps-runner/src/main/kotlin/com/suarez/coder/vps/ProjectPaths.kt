package com.suarez.coder.vps

import com.suarez.coder.vps.core.TreeState
import java.io.File

/**
 * The folders of a server that the project itself names. [VpsOutputRedactor] hides such paths, but "where are the chats
 * stored?" has no other answer. What the project's files say is no secret of this machine, so an answer may repeat it.
 */
internal class ProjectPaths(
    /** Where the job works. No path below it is shown. */
    private val worktree: File,
    private val git: (List<String>) -> TreeState.Result,
) {
    /** The paths that stand in the files, and the folders above them. Null until they were read. */
    @Volatile
    private var written: Set<String>? = null

    /** The paths in [text] that stand in the files just so. For text that is still being written. */
    fun writtenIn(text: String): Set<String> {
        val asked = askedIn(text)
        return if (asked.isEmpty()) asked else asked intersect (written ?: read()).orEmpty()
    }

    /**
     * The paths in [text] that the files spell out, as a whole or in parts: code that keeps `chats` below `/opt/app` says
     * `/opt/app/chats` without ever writing it.
     */
    fun namedIn(text: String): Set<String> {
        val asked = askedIn(text)
        if (asked.isEmpty()) return asked
        // The job may have written files since the last time.
        val known = read() ?: return emptySet()
        val names = HashMap<String, Boolean>()
        return asked.filterTo(LinkedHashSet()) { path ->
            val folder = foldersAbove(path).firstOrNull { it in known }
            path in known || folder != null && path.removePrefix("$folder/").split('/').all { name -> names.getOrPut(name) { names.size < MAX_NAMES && stands(name) } }
        }
    }

    private fun askedIn(text: String): Set<String> =
        VpsOutputRedactor.serverPathsIn(text).filterTo(LinkedHashSet()) { it != worktree.path && !it.startsWith("${worktree.path}/") }

    private fun read(): Set<String>? {
        val found = runCatching { git(SEARCH + listOf("-ohE", "-e", WRITTEN)) }.getOrNull()
        // Git says 1 when nothing was found.
        if (found == null || found.exitCode !in 0..1) return null
        return VpsOutputRedactor.serverPathsIn(found.output).flatMapTo(HashSet()) { listOf(it) + foldersAbove(it) }.also { written = it }
    }

    private fun stands(name: String): Boolean = runCatching { git(SEARCH + listOf("-qwF", "-e", name)).exitCode == 0 }.getOrDefault(false)

    /** `/opt/app/data` and `/opt/app` for `/opt/app/data/x`. `/opt` alone says nothing. */
    private fun foldersAbove(path: String): List<String> =
        generateSequence(path.substringBeforeLast('/')) { it.substringBeforeLast('/') }.takeWhile { it.lastIndexOf('/') > 0 }.toList()

    private companion object {
        val SEARCH = listOf("git", "grep", "--untracked", "--no-color", "-I")

        /** Wider than what [VpsOutputRedactor] takes for a path of a server, and with the character before it, by which it tells. */
        val WRITTEN = "(^|[^A-Za-z0-9_./:~*})>-])/(${VpsOutputRedactor.SERVER_FOLDERS})/[A-Za-z0-9._/-]+"
        const val MAX_NAMES = 12
    }
}
