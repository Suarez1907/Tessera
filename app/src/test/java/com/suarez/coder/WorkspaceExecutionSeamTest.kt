package com.suarez.coder

import com.suarez.coder.execution.GitHubActionsSeam
import com.suarez.coder.execution.VpsFirstExecutionSeam
import com.suarez.coder.execution.VpsHotExecutor
import com.suarez.coder.execution.WorkspaceExecutionSeam
import com.suarez.coder.execution.WorkspaceExecutionSeam.ExecRequest
import com.suarez.coder.execution.WorkspaceExecutionSeam.ExecResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceExecutionSeamTest {

    private class CountingGhSeam(
        private val result: ExecResult = ExecResult(ok = true, backend = "github", report = "gh-ok")
    ) : WorkspaceExecutionSeam {
        var calls: Int = 0
            private set
        private fun record(op: String): ExecResult {
            calls += 1
            return result
        }

        override suspend fun runBuildAndTest(req: ExecRequest): ExecResult = record("runBuildAndTest")
        override suspend fun runQuickCheck(req: ExecRequest): ExecResult = record("runQuickCheck")
        override suspend fun searchCode(repo: String, query: String): ExecResult = record("searchCode")
        override suspend fun querySymbols(repo: String, name: String): ExecResult = record("querySymbols")
        override suspend fun buildApk(repo: String, branch: String): ExecResult = record("buildApk")
        override suspend fun runCloudTool(repo: String, tool: String, inputs: JSONObject): ExecResult = record("runCloudTool")
    }

    private fun req() = ExecRequest(repo = "o/r", branch = "main")

    @Test
    fun sandboxVpsSuccess_usesVpsAndNotGithub() {
        runBlocking {
            val gh = CountingGhSeam()
            var hotCalls = 0
            val hot = VpsHotExecutor { _, _ ->
                hotCalls += 1
                ExecResult(ok = true, backend = "vps", report = "vps-ok")
            }
            val seam = VpsFirstExecutionSeam(vpsEnabled = true, hot = hot, ghSeam = gh)

            val res = seam.runBuildAndTest(req())

            assertTrue(res.ok)
            assertEquals("vps", res.backend)
            assertFalse(res.fellBack)
            assertTrue(hotCalls == 1)
            assertTrue(gh.calls == 0)
        }
    }

    @Test
    fun sandboxVpsFailure_fallsBackToGithubOnce() {
        runBlocking {
            val gh = CountingGhSeam()
            var hotCalls = 0
            val hot = VpsHotExecutor { _, _ ->
                hotCalls += 1
                throw java.io.IOException("vps 500")
            }
            val seam = VpsFirstExecutionSeam(vpsEnabled = true, hot = hot, ghSeam = gh)

            val res = seam.runBuildAndTest(req())

            assertTrue(res.ok)
            assertEquals("github", res.backend)
            assertTrue(res.fellBack)
            assertTrue(hotCalls == 1)
            assertTrue(gh.calls == 1)
        }
    }

    @Test
    fun githubMode_neverCallsVps() {
        runBlocking {
            val gh = CountingGhSeam()
            var hotCalls = 0
            val hot = VpsHotExecutor { _, _ ->
                hotCalls += 1
                ExecResult(ok = true, backend = "vps", report = "should-not-happen")
            }
            val seam = VpsFirstExecutionSeam(vpsEnabled = false, hot = hot, ghSeam = gh)

            val res = seam.runQuickCheck(req())

            assertFalse(res.fellBack)
            assertEquals("github", res.backend)
            assertTrue(hotCalls == 0)
            assertTrue(gh.calls == 1)
        }
    }

    @Test
    fun allMethods_useSameRoutingAndFallBack() {
        runBlocking {
            val hot = VpsHotExecutor { _, _ ->
                ExecResult(ok = false, backend = "vps", report = "vps-failed")
            }

            fun newSeam(): Pair<VpsFirstExecutionSeam, CountingGhSeam> {
                val gh = CountingGhSeam()
                return VpsFirstExecutionSeam(vpsEnabled = true, hot = hot, ghSeam = gh) to gh
            }

            val (s1, g1) = newSeam()
            val r1 = s1.runBuildAndTest(req())
            assertTrue(r1.fellBack); assertEquals("github", r1.backend); assertTrue(g1.calls == 1)

            val (s2, g2) = newSeam()
            val r2 = s2.runQuickCheck(req())
            assertTrue(r2.fellBack); assertEquals("github", r2.backend); assertTrue(g2.calls == 1)

            val (s3, g3) = newSeam()
            val r3 = s3.searchCode("o/r", "foo")
            assertTrue(r3.fellBack); assertEquals("github", r3.backend); assertTrue(g3.calls == 1)

            val (s4, g4) = newSeam()
            val r4 = s4.querySymbols("o/r", "Bar")
            assertTrue(r4.fellBack); assertEquals("github", r4.backend); assertTrue(g4.calls == 1)

            val (s5, g5) = newSeam()
            val r5 = s5.buildApk("o/r", "main")
            assertTrue(r5.fellBack); assertEquals("github", r5.backend); assertTrue(g5.calls == 1)

            val (s6, g6) = newSeam()
            val r6 = s6.runCloudTool("o/r", "tool", JSONObject())
            assertTrue(r6.fellBack); assertEquals("github", r6.backend); assertTrue(g6.calls == 1)
        }
    }

    @Test
    fun hotThrowing_doesNotLeakException() {
        runBlocking {
            val gh = CountingGhSeam()
            val hot = VpsHotExecutor { _, _ ->
                throw RuntimeException("boom")
            }
            val seam = VpsFirstExecutionSeam(vpsEnabled = true, hot = hot, ghSeam = gh)

            val res = seam.runBuildAndTest(req())

            assertNotNull(res)
            assertTrue(res.fellBack)
            assertEquals("github", res.backend)
            assertTrue(gh.calls == 1)
        }
    }

    @Test
    fun shouldUseVps_requiresSandboxModeAndUrl() {
        assertTrue(VpsFirstExecutionSeam.shouldUseVps("sandbox", "https://vps.example"))
        assertFalse(VpsFirstExecutionSeam.shouldUseVps("sandbox", ""))
        assertFalse(VpsFirstExecutionSeam.shouldUseVps("sandbox", null))
        assertFalse(VpsFirstExecutionSeam.shouldUseVps("github", "https://vps.example"))
        assertFalse(VpsFirstExecutionSeam.shouldUseVps(null, "https://vps.example"))
    }

    @Test
    fun sandboxModeWithoutUrl_staysOnGithub() {
        runBlocking {
            val gh = CountingGhSeam()
            var hotCalls = 0
            val hot = VpsHotExecutor { _, _ ->
                hotCalls += 1
                ExecResult(ok = true, backend = "vps", report = "should-not-happen")
            }
            val enabled = VpsFirstExecutionSeam.shouldUseVps("sandbox", "")
            val seam = VpsFirstExecutionSeam(vpsEnabled = enabled, hot = hot, ghSeam = gh)

            val res = seam.runCloudTool("o/r", "tool", JSONObject())

            assertEquals("github", res.backend)
            assertFalse(res.fellBack)
            assertTrue(hotCalls == 0)
            assertTrue(gh.calls == 1)
        }
    }

    @Test
    fun githubActionsSeam_delegatesEveryOperationToHandler() {
        runBlocking {
            val ops = mutableListOf<String>()
            val seam = GitHubActionsSeam { op, _ ->
                ops += op
                ExecResult(ok = true, backend = "github", report = op)
            }

            seam.runBuildAndTest(req())
            seam.runQuickCheck(req())
            seam.searchCode("o/r", "foo")
            seam.querySymbols("o/r", "Bar")
            seam.buildApk("o/r", "main")
            seam.runCloudTool("o/r", "tool", JSONObject())

            assertEquals(
                listOf(
                    "runBuildAndTest",
                    "runQuickCheck",
                    "searchCode",
                    "querySymbols",
                    "buildApk",
                    "runCloudTool"
                ),
                ops
            )
        }
    }
}
