package com.suarez.coder.vps.core

import java.io.File
import java.nio.file.Files

/**
 * What a job fetched for its own use and left between the files of the project: a program, an archive, a cloned
 * repository, installed packages. A commit would keep it in the history of the repository for good, so it stays out,
 * unless the user asks for the file by name.
 */
internal object Downloads {
    enum class Kind { LARGE_FILE, TOO_LARGE_FOR_GITHUB, REPOSITORY, PACKAGES }

    data class Found(
        /** A file or a folder, relative to the worktree and without a slash at its end. */
        val path: String,
        val kind: Kind,
        val bytes: Long = 0,
    ) {
        fun holds(file: String): Boolean = file.trimEnd('/') == path || file.startsWith("$path/")

        /** The path as the user can write it to get the file in. See [isNamedIn]. */
        val shown: String get() = if ('/' in path || '.' in path.trim('.')) path else "./$path"
    }

    /** What of the new [paths] is a download. Git lists a folder only when it is a repository of its own. */
    fun among(
        root: File,
        paths: List<String>,
        wanted: (String) -> Boolean = { false },
    ): List<Found> {
        val installed = paths.mapNotNullTo(LinkedHashSet(), ::packageFolderOf)
        return paths
            .mapNotNull { path -> installed.firstOrNull { path.startsWith("$it/") }?.let { Found(it, Kind.PACKAGES) } ?: single(root, path.trimEnd('/'), wanted) }
            .distinct()
    }

    private fun single(
        root: File,
        path: String,
        wanted: (String) -> Boolean,
    ): Found? {
        val file = File(root, path)
        if (Files.isSymbolicLink(file.toPath())) return null
        if (file.isDirectory) return if (isSubmodule(root, path)) null else Found(path, Kind.REPOSITORY)
        val bytes = file.length()
        return when {
            bytes < LARGE_BYTES -> null
            bytes >= GITHUB_MAX_BYTES -> Found(path, Kind.TOO_LARGE_FOR_GITHUB, bytes)
            wanted(path) -> null
            else -> Found(path, Kind.LARGE_FILE, bytes)
        }
    }

    /** `node_modules`, or the folder of a Python environment, which holds a file of its own that says so. */
    private fun packageFolderOf(path: String): String? {
        if (path.endsWith("/$PYTHON_ENVIRONMENT")) return path.removeSuffix("/$PYTHON_ENVIRONMENT")
        val folders = path.split('/').dropLast(1)
        val at = folders.indexOf(NODE_PACKAGES)
        return if (at < 0) null else folders.take(at + 1).joinToString("/")
    }

    private fun isSubmodule(
        root: File,
        path: String,
    ): Boolean = File(root, ".gitmodules").let { list -> list.isFile && list.readLines().any { it.replace(" ", "").trim() == "path=${path.replace(" ", "")}" } }

    /**
     * True when [words] name the file: by its name when that has an ending, or by its path with a slash in it, such as
     * `./tool`. The bare name of a program is often just talked about, and the link to a download ends with the name of the file.
     */
    fun isNamedIn(
        words: String,
        path: String,
    ): Boolean {
        val name = path.substringAfterLast('/')
        val text = words.replace(LINK, " ")
        return listOfNotNull("./$path", path.takeIf { '/' in it }, name.takeIf { '.' in it.trim('.') })
            .any { Regex("""(?<![\w.-])${Regex.escape(it)}(?![\w/-]|\.\w)""").containsMatchIn(text) }
    }

    /** Stages every change but [found]. */
    fun addAllBut(found: List<Found>): List<String> = listOf("git", "add", "-A", "--", ".") + exclusions(found)

    fun exclusions(found: List<Found>): List<String> = found.map { ":(exclude,literal)${it.path}" }

    /** Takes [found] out of the index again, where a worker put it there itself. The files stay. */
    fun unstage(found: List<Found>): List<String> = listOf("git", "rm", "-r", "-f", "-q", "--cached", "--ignore-unmatch", "--") + found.map { ":(literal)${it.path}" }

    /** For the worker, before it finishes. */
    fun noteForWorker(found: List<Found>): String =
        "These files stay out of the pull request, because a repository keeps every file it once had: ${found.joinToString(", ") { "${it.shown} (${inEnglish(it)})" }}. " +
            "If the change needs one of them, let a script or a documented step fetch it instead of expecting it in the repository. " +
            "Tell the user in the summary what was left out. A file under ${megabytes(GITHUB_MAX_BYTES)} gets in when the user names its path."

    /** For the user, under the summary of the work. */
    fun noteForUser(found: List<Found>): String {
        val example = found.firstOrNull { it.kind == Kind.LARGE_FILE }?.let { " Gerekliyse yolunu yazarak iste, örneğin: \"${it.shown} dosyasını PR'a ekle\"." }.orEmpty()
        return "PR'a koymadım: ${found.joinToString(", ") { "`${it.shown}` (${inTurkish(it)})" }}. Depoyu kalıcı olarak şişirirdi.$example"
    }

    private fun inEnglish(found: Found): String =
        when (found.kind) {
            Kind.REPOSITORY -> "a repository of its own"
            Kind.TOO_LARGE_FOR_GITHUB -> "${megabytes(found.bytes)}, more than GitHub takes"
            else -> megabytes(found.bytes)
        }

    private fun inTurkish(found: Found): String =
        when (found.kind) {
            Kind.REPOSITORY -> "indirilmiş başka bir depo"
            Kind.TOO_LARGE_FOR_GITHUB -> "${megabytes(found.bytes)}; GitHub bu boyutu almıyor"
            else -> megabytes(found.bytes)
        }

    private fun megabytes(bytes: Long): String = "${(bytes + 500_000) / 1_000_000} MB"

    /** Source code is never this large. */
    const val LARGE_BYTES = 5_000_000L

    /** GitHub refuses the whole push when one file is larger than 100 MB. */
    const val GITHUB_MAX_BYTES = 100_000_000L
    private const val NODE_PACKAGES = "node_modules"
    private const val PYTHON_ENVIRONMENT = "pyvenv.cfg"
    private val LINK = Regex("""\w+://\S+""")
}

/** Says before the finish which new files will be missing in the pull request: code that needs them would work here and nowhere else. */
internal class DownloadsLayer(
    private val tree: TreeState,
) : CoreLayer {
    override val id = "downloads"
    override val cost = LayerCost.FREE
    private val named = HashSet<String>()

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        val fresh = tree.leftOut().filter { it.path !in named }
        if (fresh.isEmpty() || tree.changedFiles().isEmpty()) return emptyList()
        named += fresh.map { it.path }
        return listOf(Downloads.noteForWorker(fresh))
    }
}
