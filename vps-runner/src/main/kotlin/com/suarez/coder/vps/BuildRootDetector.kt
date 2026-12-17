package com.suarez.coder.vps

import java.io.File

/** Locates build roots in both single-project repositories and common monorepo layouts. */
object BuildRootDetector {
    private val GRADLE_CANDIDATES = listOf("", "android", "app")
    private val CARGO_CANDIDATES = listOf("", "backend")

    fun gradleRoot(worktree: File): File? =
        GRADLE_CANDIDATES
            .asSequence()
            .map { if (it.isEmpty()) worktree else File(worktree, it) }
            .firstOrNull { File(it, "gradlew").isFile }

    fun cargoRoot(worktree: File): File? =
        CARGO_CANDIDATES
            .asSequence()
            .map { if (it.isEmpty()) worktree else File(worktree, it) }
            .firstOrNull { File(it, "Cargo.toml").isFile }

    /** Stable, worktree-relative build-root label for structured verifier events. */
    fun displayPath(worktree: File, buildRoot: File?): String {
        if (buildRoot == null) return ""
        val relative = runCatching { buildRoot.canonicalFile.relativeTo(worktree.canonicalFile).path }.getOrNull() ?: return ""
        return relative.replace('\\', '/').removePrefix("./").ifBlank { "." }
    }
}
