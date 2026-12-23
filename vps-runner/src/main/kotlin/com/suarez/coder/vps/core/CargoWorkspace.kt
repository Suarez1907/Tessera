package com.suarez.coder.vps.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The crates of a Rust workspace, as cargo itself lists them. */
internal class CargoWorkspace private constructor(
    /** The worktree. */
    private val root: File,
    /** The folder of the workspace. */
    val dir: File,
    val crates: List<Crate>,
) {
    data class Crate(
        val name: String,
        val dir: File,
        /** The options of `cargo test` that select its unit tests, such as `--lib`. */
        val units: List<String>,
        /** The files of its `tests` folder that are test programs, by the name of the program. */
        val testFiles: Map<String, File>,
        /** The names of all crates it uses. */
        val uses: Set<String>,
    ) {
        /** The module that [file] holds: `a::b` for `src/a/b.rs`, empty for the root of a crate, null for a file outside of `src`. */
        fun moduleOf(file: File): String? {
            val path = file.relativeToOrNull(dir.resolve("src"))?.path?.takeUnless { it.startsWith("..") } ?: return null
            val names = path.removeSuffix(".rs").split('/').let { if (it.last() == "mod") it.dropLast(1) else it }
            return if (names.first() == "bin" || names == listOf("lib") || names == listOf("main")) "" else names.joinToString("::")
        }
    }

    fun contains(file: File): Boolean = file.startsWith(dir)

    /** The crate that [file] belongs to, or null for a file next to the crates. */
    fun crateOf(file: File): Crate? = crates.filter { file.startsWith(it.dir) }.maxByOrNull { it.dir.path.length }

    /** [crate] and the crates of this workspace that use it, directly or through another one. */
    fun usersOf(crate: Crate): List<Crate> {
        val found = linkedSetOf(crate)
        while (found.addAll(crates.filter { it !in found && found.any { used -> used.name in it.uses } })) Unit
        return found.toList()
    }

    /** `cargo test` for one crate, as a command that starts in the worktree. */
    fun testCall(crate: Crate): String {
        val manifest = if (dir == root) "" else "--manifest-path ${dir.resolve(MANIFEST).relativeTo(root).path} "
        return "cargo test -q $manifest-p ${crate.name}"
    }

    /** True when [command], a shell line of the model, runs every test of [crate]. */
    fun runsAllTestsOf(
        crate: Crate,
        command: String,
    ): Boolean {
        var at = root
        for (part in BuildCommands.parts(command)) {
            CD.matchEntire(part.text)?.let { at = at.resolve(it.groupValues[1]).normalize() }
            val words = CARGO_TEST.find(part.text)?.groupValues?.get(1)?.split(SPACES)?.filter { it.isNotEmpty() } ?: continue
            if (runsAll(crate, at, words)) return true
        }
        return false
    }

    private fun runsAll(
        crate: Crate,
        startedIn: File,
        words: List<String>,
    ): Boolean {
        var at = startedIn
        var everywhere = false
        val named = ArrayList<String>()
        var i = 0
        while (i < words.size) {
            val word = words[i].substringBefore('=')
            val value = if ('=' in words[i]) words[i].substringAfter('=') else words.getOrNull(i + 1).orEmpty()
            val takesNext = '=' !in words[i]
            when {
                word == "-p" || word == "--package" -> named += value.trim('"', '\'').also { if (takesNext) i++ }
                word == "--manifest-path" -> at = root.resolve(value).parentFile.also { if (takesNext) i++ }
                word == "--workspace" || word == "--all" -> everywhere = true
                word in WITH_VALUE -> if (takesNext) i++
                word in HARMLESS || REDIRECT.matches(words[i]) -> {}
                // What follows goes to the tests; these options leave none out.
                word == "--" -> return words.drop(i + 1).all { it.startsWith("--nocapture") || it.startsWith("--show-output") || it.startsWith("--test-threads") || REDIRECT.matches(it) } && reaches(crate, at, named, everywhere)
                else -> return false
            }
            i++
        }
        return reaches(crate, at, named, everywhere)
    }

    private fun reaches(
        crate: Crate,
        at: File,
        named: List<String>,
        everywhere: Boolean,
    ): Boolean {
        if (named.isNotEmpty()) return crate.name in named
        if (at == crate.dir) return true
        // Without a crate of its own in the workspace folder, cargo takes all of them.
        return at.startsWith(dir) && (everywhere || (at == dir && crates.none { it.dir == dir }))
    }

    companion object {
        const val MANIFEST = "Cargo.toml"
        private val CD = Regex("""cd\s+["']?([^"'\s]+)["']?""")
        private val CARGO_TEST = Regex("""\bcargo\s+(?:\+\S+\s+)?test\b(.*)$""", RegexOption.DOT_MATCHES_ALL)
        private val SPACES = Regex("""\s+""")
        private val REDIRECT = Regex("""\d*[<>].*|/dev/null|\S+\.(?:log|txt)""")
        private val HARMLESS = setOf("-q", "--quiet", "-v", "-vv", "--verbose", "--release", "-r", "--no-fail-fast", "--locked", "--offline", "--frozen", "--all-features", "--all-targets")
        private val WITH_VALUE = setOf("-j", "--jobs", "-F", "--features", "--color", "--message-format", "--target-dir", "--profile")
        private val LIBRARIES = setOf("lib", "rlib", "dylib", "cdylib", "staticlib", "proc-macro")

        /** The workspace that [manifest] belongs to. Null without cargo, or when cargo cannot read it. [run] returns the output of a command. */
        fun read(
            root: File,
            manifest: File,
            run: (List<String>) -> String,
        ): CargoWorkspace? =
            runCatching {
                // Through `env`, because a program is looked up on the PATH of the process that starts it.
                val out = run(listOf("env", "cargo", "metadata", "--no-deps", "--offline", "--format-version", "1", "--manifest-path", manifest.path))
                val json = JSONObject(out.lineSequence().first { it.startsWith("{") })
                val crates = json.getJSONArray("packages").objects().map(::crateFrom).sortedBy { it.name }
                CargoWorkspace(root, File(json.getString("workspace_root")), crates)
            }.getOrNull()

        private fun crateFrom(json: JSONObject): Crate {
            val targets = json.getJSONArray("targets").objects()

            fun JSONObject.kinds(): List<String> = getJSONArray("kind").let { kinds -> List(kinds.length()) { kinds.getString(it) } }
            return Crate(
                name = json.getString("name"),
                dir = File(json.getString("manifest_path")).parentFile,
                units = listOfNotNull("--lib".takeIf { targets.any { t -> t.kinds().any(LIBRARIES::contains) } }, "--bins".takeIf { targets.any { t -> "bin" in t.kinds() } }),
                testFiles = targets.filter { "test" in it.kinds() }.associate { it.getString("name") to File(it.getString("src_path")) },
                uses = json.getJSONArray("dependencies").objects().mapTo(HashSet()) { it.getString("name") },
            )
        }

        private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
    }
}
