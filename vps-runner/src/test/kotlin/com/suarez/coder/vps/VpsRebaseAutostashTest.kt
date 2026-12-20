package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class VpsRebaseAutostashTest {
    private val tempRoot: File = Files.createTempDirectory("vps-rebase-autostash").toFile()

    private fun tools(
        name: String,
        log: MutableList<List<String>>,
        rebaseOutput: String,
        rebaseExit: Int,
        stashListOutput: String = "",
        popExit: Int = 0,
        unmerged: String = "",
    ): VpsLocalTools =
        VpsLocalTools(
            root = File(tempRoot, name).apply { mkdirs() },
            commandRunner = { args, _ ->
                log += args
                val text = args.joinToString(" ")
                when {
                    text.contains("fetch") -> VpsLocalTools.CommandResult(0, "")
                    text.contains("rev-list") -> VpsLocalTools.CommandResult(0, "2\n")
                    text.contains("stash list") -> VpsLocalTools.CommandResult(0, stashListOutput)
                    text.contains("stash pop") -> VpsLocalTools.CommandResult(popExit, "")
                    text.contains("--abort") -> VpsLocalTools.CommandResult(0, "")
                    text.contains("--diff-filter=U") -> VpsLocalTools.CommandResult(0, unmerged)
                    args.getOrNull(1) == "rebase" -> VpsLocalTools.CommandResult(rebaseExit, rebaseOutput)
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
        )

    @Test
    fun rebase_passes_autostash_to_git() {
        val log = CopyOnWriteArrayList<List<String>>()
        val result = tools("autostash-arg", log, "", 0).rebaseOntoBase("main")
        val rebase = log.first { it.getOrNull(1) == "rebase" }
        assertEquals(listOf("git", "rebase", "--autostash", "FETCH_HEAD"), rebase)
        assertTrue(result.kind != VpsLocalTools.RebaseResult.Kind.CONFLICT)
    }

    @Test
    fun unstaged_changes_refusal_is_error_not_conflict() {
        val log = CopyOnWriteArrayList<List<String>>()
        val result =
            tools(
                "dirty",
                log,
                "error: cannot rebase: You have unstaged changes.\nerror: Please commit or stash them.\n",
                1,
            ).rebaseOntoBase("main")
        assertEquals(VpsLocalTools.RebaseResult.Kind.ERROR, result.kind)
        assertTrue(result.conflictingFiles.isEmpty())
        assertTrue(result.summary.contains("çatışma yok", ignoreCase = true))
    }

    @Test
    fun uncommitted_changes_wording_is_also_error() {
        assertTrue(VpsLocalTools(root = tempRoot, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })
            .isDirtyTreeRebaseOutput("error: cannot pull with rebase: You have uncommitted changes."))
        assertFalse(VpsLocalTools(root = tempRoot, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })
            .isDirtyTreeRebaseOutput("CONFLICT (content): Merge conflict in app/src/A.kt"))
    }

    @Test
    fun real_conflict_still_aborts_and_reports_files() {
        val log = CopyOnWriteArrayList<List<String>>()
        val result =
            tools(
                "real-conflict",
                log,
                "CONFLICT (content): Merge conflict in app/src/A.kt\n",
                1,
                unmerged = "app/src/A.kt\n",
            ).rebaseOntoBase("main")
        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, result.kind)
        assertEquals(listOf("app/src/A.kt"), result.conflictingFiles)
        assertTrue(log.any { it.contains("--abort") })
    }

    @Test
    fun leftover_autostash_entry_is_popped_back_after_abort() {
        val log = CopyOnWriteArrayList<List<String>>()
        val result =
            tools(
                "leftover",
                log,
                "CONFLICT (content): Merge conflict in app/src/A.kt\n",
                1,
                stashListOutput = "autostash\nOn main: other\n",
                unmerged = "app/src/A.kt\n",
            ).rebaseOntoBase("main")
        assertEquals(VpsLocalTools.RebaseResult.Kind.CONFLICT, result.kind)
        val abortIndex = log.indexOfFirst { it.contains("--abort") }
        val popIndex = log.indexOfFirst { it.contains("stash") && it.contains("pop") }
        assertTrue(abortIndex >= 0 && popIndex > abortIndex)
        assertEquals(listOf("git", "stash", "pop", "stash@{0}"), log[popIndex])
        assertTrue(result.summary.contains("geri uygulandı"))
    }

    @Test
    fun non_autostash_top_entry_is_never_popped() {
        val log = CopyOnWriteArrayList<List<String>>()
        tools(
            "other-stash",
            log,
            "CONFLICT (content): Merge conflict in app/src/A.kt\n",
            1,
            stashListOutput = "On feature: someone else's work\n",
            unmerged = "app/src/A.kt\n",
        ).rebaseOntoBase("main")
        assertFalse(log.any { it.contains("pop") })
    }

    @Test
    fun exhausted_rebase_retries_continue_only_when_verified() {
        val retry = VpsWheelJobRunner.Companion.rebaseExhaustedAction(retriesLeft = true, verified = false)
        assertEquals(VpsWheelJobRunner.Companion.RebaseExhaustedAction.RETRY, retry)
        assertEquals(
            VpsWheelJobRunner.Companion.RebaseExhaustedAction.STOP,
            VpsWheelJobRunner.Companion.rebaseExhaustedAction(retriesLeft = false, verified = false),
        )
        assertEquals(
            VpsWheelJobRunner.Companion.RebaseExhaustedAction.CONTINUE_WITHOUT_REBASE,
            VpsWheelJobRunner.Companion.rebaseExhaustedAction(retriesLeft = false, verified = true),
        )
    }
}
