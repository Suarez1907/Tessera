package com.suarez.coder.vps.rust

import com.suarez.coder.vps.VpsLocalTools
import java.io.File

/**
 * What a change to Rust code has to pass before it is delivered, with the cargo of this machine and in the build folder of the
 * job: the format, clippy without warnings and, where nothing else ran them, all tests.
 */
internal class CargoGate(
    private val worktree: File,
    private val workspace: File,
    private val shell: (String) -> VpsLocalTools.CommandResult,
) {
    private val folder = workspace.relativeTo(worktree).path.let { if (it.isEmpty()) "" else "$it/" }
    private val manifest = "--manifest-path ${folder}Cargo.toml"

    /** [changed] are the files of the whole change, relative to the worktree. */
    fun check(
        changed: Set<String>,
        withTests: Boolean,
    ): VpsLocalTools.GradleResult {
        format(changed)
        val findings = lint(changed)
        if (findings.isNotEmpty()) {
            return VpsLocalTools.GradleResult(1, "cargo clippy --all-targets (warnings count as errors here):\n" + findings.take(MAX_FINDINGS).joinToString("\n"))
        }
        if (!withTests) return VpsLocalTools.GradleResult(0, "")
        return shell("cargo test -q --no-fail-fast $manifest").let { VpsLocalTools.GradleResult(it.exitCode, it.output) }
    }

    /** Brings the changed files into the usual format, in a repository whose other files have it. */
    private fun format(changed: Set<String>) {
        val listed = shell("cargo fmt $manifest -- --check -l").output.lines().map { it.trim() }.filter { it.endsWith(".rs") }
        val unformatted = listed.map { File(it).canonicalFile.relativeTo(worktree.canonicalFile).path }
        if (unformatted.isNotEmpty() && changed.containsAll(unformatted)) shell("cargo fmt $manifest")
    }

    /**
     * Compile errors count wherever they are. A warning counts in a changed file, unless other files have some too. When clippy
     * could not run there are no findings: then the tests or CI look at the change.
     */
    private fun lint(changed: Set<String>): List<String> {
        val found =
            shell("cargo clippy -q --all-targets $manifest --message-format=short").output.lines()
                .mapNotNull { line -> FINDING.find(line)?.let { Finding(folder + it.groupValues[1], it.groupValues[2], folder + line.trim()) } }
                .distinct()
        val keptClean = found.none { it.kind == WARNING && it.path !in changed }
        return found.filter { it.kind.startsWith("error[") || (it.path in changed && (it.kind != WARNING || keptClean)) }.map { it.line }
    }

    private data class Finding(
        val path: String,
        val kind: String,
        val line: String,
    )

    private companion object {
        const val WARNING = "warning"

        /** `src/a.rs:2:9: warning: unused variable`; group 1 is the file, group 2 the kind. */
        val FINDING = Regex("""^\s*(\S+\.rs):\d+:\d+: (warning|error(?:\[E\d+])?): """)
        const val MAX_FINDINGS = 40
    }
}
