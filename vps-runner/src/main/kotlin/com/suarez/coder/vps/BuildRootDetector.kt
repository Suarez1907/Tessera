package com.suarez.coder.vps

import java.io.File

/** Locates build roots in both single-project repositories and common monorepo layouts. */
object BuildRootDetector {
    private val GRADLE_CANDIDATES = listOf("", "android", "app")
    private val CARGO_CANDIDATES = listOf("", "backend")
    private val CARGO_FILES = setOf("Cargo.toml", "Cargo.lock")
    private val TEXTS = setOf("md", "txt", "png", "jpg", "svg", "webp", "pdf", "yml", "yaml")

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

    /**
     * The files of [changed] that the Rust workspace in [cargoRoot] is made of: whatever lies in its folder except for texts and
     * pictures. A workspace at the top of a repository that is not [alone] there gets the Rust files only.
     */
    fun cargoPart(
        worktree: File,
        cargoRoot: File,
        changed: List<String>,
        alone: Boolean,
    ): List<String> {
        val folder = cargoRoot.relativeTo(worktree).path
        return changed.filter { path ->
            val name = path.substringAfterLast('/')
            when {
                name in CARGO_FILES || name.endsWith(".rs") -> folder.isEmpty() || path.startsWith("$folder/")
                name.substringAfterLast('.', "").lowercase() in TEXTS -> false
                folder.isEmpty() -> alone
                else -> path.startsWith("$folder/")
            }
        }
    }

    /** Stable, worktree-relative build-root label for structured verifier events. */
    fun displayPath(worktree: File, buildRoot: File?): String {
        if (buildRoot == null) return ""
        val relative = runCatching { buildRoot.canonicalFile.relativeTo(worktree.canonicalFile).path }.getOrNull() ?: return ""
        return relative.replace('\\', '/').removePrefix("./").ifBlank { "." }
    }
}
