package com.suarez.coder.vps.rust

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Hands the build folder of a Rust workspace from one job of a repository to the next. Every job works in a worktree of its
 * own, and most of a first build goes into the crates that the project uses.
 *
 * The folder moves into the worktree and back, so it belongs to one job at a time. The project's own crates are always built
 * again, see [renewTimes].
 */
internal class KeptCargoBuild(
    private val worktree: File,
    /** The folder `target` of the workspace. */
    private val target: File,
    /** Where the folder waits for the next job. */
    private val store: File,
) {
    private var used = false

    /** Called before every cargo command. The first one gets the folder, if there is one and no other job has it. */
    @Synchronized
    fun take() {
        if (used) return
        used = true
        if (target.exists()) return
        runCatching {
            Files.move(store.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            renewTimes(worktree, except = target)
            // With old times in some files the folder is worse than none.
        }.onFailure { target.deleteRecursively() }
    }

    /** Called at the end of the job, when nothing builds any more. */
    @Synchronized
    fun giveBack() {
        if (!used || !target.isDirectory) return
        used = false
        runCatching {
            if (sizeOf(target) > MAX_BYTES) {
                target.deleteRecursively()
                return
            }
            store.parentFile.mkdirs()
            val replaced = File(store.parentFile, "${store.name}$REPLACED${System.nanoTime()}")
            if (store.exists()) Files.move(store.toPath(), replaced.toPath(), StandardCopyOption.ATOMIC_MOVE)
            Files.move(target.toPath(), store.toPath(), StandardCopyOption.ATOMIC_MOVE)
            store.setLastModified(System.currentTimeMillis())
            tidy()
        }
    }

    /** Removes replaced folders, and those of repositories that had no job for a while. */
    private fun tidy() {
        val (replaced, kept) = store.parentFile.listFiles().orEmpty().filter { it.isDirectory }.partition { REPLACED in it.name }
        val oldest = System.currentTimeMillis() - MAX_AGE_MS
        val stale = kept.sortedByDescending { it.lastModified() }.filterIndexed { i, dir -> i >= MAX_FOLDERS || dir.lastModified() < oldest }
        (replaced + stale).forEach { it.deleteRecursively() }
    }

    private fun sizeOf(folder: File): Long = Files.walk(folder.toPath()).use { all -> all.mapToLong { if (Files.isRegularFile(it)) Files.size(it) else 0L }.sum() }

    companion object {
        private const val REPLACED = ".replaced-"
        private const val MAX_BYTES = 6_000_000_000L
        private const val MAX_FOLDERS = 3
        private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1_000

        /**
         * Gives every file in [folder] the present time. Cargo compares only the times of the files with that of the last build. So
         * a worktree with older files would get the code that was built in another one, tests included, and even with equal files
         * a test would look for its fixtures in the other worktree, because `env!("CARGO_MANIFEST_DIR")` is compiled in.
         */
        fun renewTimes(
            folder: File,
            except: File,
        ) {
            val now = FileTime.fromMillis(System.currentTimeMillis())
            val skipped = except.toPath()
            Files.walkFileTree(
                folder.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult = if (dir == skipped || dir.endsWith(".git")) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isRegularFile) Files.setLastModifiedTime(file, now)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }
}
