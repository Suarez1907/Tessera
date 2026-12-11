package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Proaktif kök-neden sağlamlaştırma: bare/mirror önbelleklerde `remote.origin.mirror=true` kalıntısı
 * refspec'li push ile `--mirror can't be combined with refspecs` hatası üretir.
 * `git push` öncesi `git config --unset-all remote.origin.mirror` hata yutarak çalıştırılmalı.
 */
class VpsLocalToolsMirrorPushTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun mirrorConfigUnsetRunsBeforePushEvenWhenUnsetFails() = runBlocking {
        val dir = tmp.newFolder("worktree-mirror")
        val log = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val tools = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                log += args
                if (args.contains("--unset-all")) {
                    // Eski/bare önbellekte config anahtarı hiç olmayabilir: exit kodu önemli değil.
                    VpsLocalTools.CommandResult(5, "error: no such section")
                } else {
                    VpsLocalTools.CommandResult(0, "")
                }
            },
            envProvider = { null },
        )
        tools.writeFile("A.kt", "class A\n")
        val url = tools.commitPushAndDraftPr(
            message = "test: mirror hardening",
            newBranch = "fix/proactive-landmine-hardening",
            baseBranch = "main",
            repo = "Suarez1907/coder",
            githubToken = "",
            proofSummary = "proof",
        )
        assertNull(url) // token yok -> PR açılmaz, ama push yine de çalışır.

        val unsetIdx = log.indexOfFirst { it.contains("--unset-all") }
        val pushIdx = log.indexOfFirst { it.contains("push") }
        assertTrue("unset-all komutu çalışmalı", unsetIdx >= 0)
        assertTrue("push komutu çalışmalı", pushIdx >= 0)
        assertTrue("unset-all, push'tan ÖNCE çalışmalı", unsetIdx < pushIdx)
        assertEquals(listOf("git", "config", "--unset-all", "remote.origin.mirror"), log[unsetIdx])
        assertEquals(
            listOf("git", "push", "origin", "HEAD:refs/heads/fix/proactive-landmine-hardening", "--force-with-lease=refs/heads/fix/proactive-landmine-hardening:"),
            log[pushIdx],
        )
    }

    @Test
    fun mirrorConfigUnsetThrowingDoesNotBlockPush() = runBlocking {
        val dir = tmp.newFolder("worktree-mirror-throw")
        val log = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val tools = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                log += args
                if (args.contains("--unset-all")) throw RuntimeException("git config çöktü")
                VpsLocalTools.CommandResult(0, "")
            },
            envProvider = { null },
        )
        tools.writeFile("B.kt", "class B\n")
        tools.commitPushAndDraftPr(
            message = "test: mirror hardening throw",
            newBranch = "fix/x",
            baseBranch = "main",
            repo = "Suarez1907/coder",
            githubToken = "",
            proofSummary = "proof",
        )
        assertTrue("unset-all istisnası push'u engellememeli", log.any { it.contains("push") })
    }
}
