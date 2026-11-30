package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.diff.FuzzyPatchRepairEngine
import com.suarez.coder.diff.RepairOutcome
import com.suarez.coder.llm.MidStreamWatchdog
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class P1FixesRegressionTest {
    private val savedApi = GitHub.API
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        GitHub.API = server.url("/").toString().trimEnd('/')
        GitHub.ReadCache.clear()
    }

    @After
    fun tearDown() {
        server.shutdown()
        GitHub.API = savedApi
        GitHub.ReadCache.clear()
    }

    @Test
    fun midStreamWatchdogPreIndexedRewriteAndRepeatedWork() {
        val block = "x".repeat(75)
        assertTrue(MidStreamWatchdog.repeated(block + block + block))
        assertFalse(MidStreamWatchdog.repeated(block + block + "y".repeat(75)))

        val lines = (1..220).map { "val line$it = $it // immutable code line number $it" }
        val bigSrc = lines.joinToString("\n")
        val dog = MidStreamWatchdog(
            proseGuard = false,
            diffToolAvailable = true,
            largeFiles = mapOf("Big.kt" to bigSrc),
        )
        // Emitting 85 identical consecutive lines from large file should trigger REWRITE
        val repeatedBody = "```kotlin\n" + lines.take(85).joinToString("\n") + "\n```"
        val verdict = dog.observe(repeatedBody, sawToolCall = false)
        assertTrue(verdict.cut)
        assertEquals(MidStreamWatchdog.Reason.REWRITE, verdict.reason)
    }

    @Test
    fun readGateBlocksUnreadWriteFilesAndFreeOnlyApplyDiff() = runBlocking {
        val fileContent = "fun hello() = 1\n"
        val b64 = Base64.getEncoder().encodeToString(fileContent.toByteArray())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path?.contains("/contents/src/A.kt") == true ->
                    MockResponse().setResponseCode(200).setBody(JSONObject().put("content", b64).put("encoding", "base64").toString())
                else -> MockResponse().setResponseCode(404).setBody("{}")
            }
        }

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = Settings(ctx).apply {
            githubToken = "ghp_test"
            defaultRepo = "me/app"
            freeOnlyMode = true
        }
        val reg = ToolRegistry(settings)

        // Blind github_write_files to existing file must be blocked
        try {
            reg.execute(
                ToolCall(
                    "c1",
                    "github_write_files",
                    JSONObject()
                        .put("repo", "me/app")
                        .put("branch", "dev")
                        .put("message", "msg")
                        .put("files", JSONArray().put(JSONObject().put("path", "src/A.kt").put("content", "fun hello() = 2\n"))),
                ),
                readOnly = false,
            )
            fail("Okunmamış mevcut dosyaya github_write_files engellenmeliydi")
        } catch (e: ToolException) {
            assertTrue(e.message!!.contains("Okunmamış dosya"))
        }

        // In freeOnlyMode, blind github_apply_diff on unread existing file must also be blocked
        try {
            reg.execute(
                ToolCall(
                    "c2",
                    "github_apply_diff",
                    JSONObject()
                        .put("repo", "me/app")
                        .put("branch", "dev")
                        .put("message", "msg")
                        .put("diff", "src/A.kt\n<<<<<<< SEARCH\nfun hello() = 1\n=======\nfun hello() = 2\n>>>>>>> REPLACE"),
                ),
                readOnly = false,
            )
            fail("Free-only modda okunmamış dosyaya github_apply_diff engellenmeliydi")
        } catch (e: ToolException) {
            assertTrue(e.message!!.contains("Okunmamış dosya"))
        }
    }

    @Test
    fun unifiedFuzzyPatchRepairSyntaxAndCompanionWorkTogether() {
        val syntax = FuzzyPatchRepairEngine.repairSyntax("\tval x = 1\r\n", "    val x = 1\n")
        assertTrue(syntax !is RepairOutcome.Rejected)
        val instance = FuzzyPatchRepairEngine()
        val lineRes = instance.replaceLines("val a = 1\nval b = 2", 2, 2, "val b = 3")
        assertTrue(lineRes.ok)
        assertEquals("val a = 1\nval b = 3", lineRes.newText)
    }
}
