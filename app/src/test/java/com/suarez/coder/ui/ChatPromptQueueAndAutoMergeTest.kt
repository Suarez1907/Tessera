package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatPromptQueueAndAutoMergeTest {
    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            autoMergeOnGreenCi = false
            autoReleaseOnQueueEnd = false
        }
    }

    private fun freshVm(): ChatViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(app).apply {
            settings.autoMergeOnGreenCi = false
            settings.autoReleaseOnQueueEnd = false
            clearChatQueue()
        }
    }

    private fun client() = PersistentVpsRunnerClient("https://vps.example", "tok")

    private fun completedEvent(json: JSONObject) =
        PersistentVpsRunnerClient.JobEvent(id = "1", type = "completed", data = json.toString(), json = json)

    @Test
    fun settingsDefaultOff() {
        val s = freshSettings()
        assertFalse(s.autoMergeOnGreenCi)
        assertFalse(s.autoReleaseOnQueueEnd)
        s.autoMergeOnGreenCi = true
        s.autoReleaseOnQueueEnd = true
        assertTrue(s.autoMergeOnGreenCi)
        assertTrue(s.autoReleaseOnQueueEnd)
    }

    @Test
    fun payloadOmitsAutoReleaseFieldsByDefaultAndNeverSendsAllowAutoMergeTrue() {
        val payload =
            client().buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(repo = "o/r", baseBranch = "main", prompt = "x"),
            )
        assertFalse(payload.has("autoRelease"))
        assertFalse(payload.has("releaseTag"))
        assertFalse(payload.optJSONObject("redLines").optBoolean("allowAutoMerge"))
        assertTrue(payload.optJSONObject("redLines").optBoolean("blockMain"))
    }

    @Test
    fun payloadIncludesAutoReleaseOnlyWhenEnabled() {
        val payload =
            client().buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    autoRelease = true,
                    releaseTag = " v1.2.3 ",
                ),
            )
        assertTrue(payload.optBoolean("autoRelease"))
        assertEquals("v1.2.3", payload.optString("releaseTag"))
    }

    @Test
    fun payloadNeverSendsAllowAutoMergeTrueEvenWhenRequested() {
        // Locked red line: allowAutoMerge=false is fixed in this runner; the client
        // must omit/false it even if a caller sets it, and blockMain stays true.
        val payload =
            client().buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    allowAutoMerge = true,
                    redLines = PersistentVpsRunnerClient.RedLines(allowAutoMerge = true, blockMain = false),
                ),
            )
        assertFalse(payload.has("allowAutoMerge"))
        assertFalse(payload.optJSONObject("redLines").optBoolean("allowAutoMerge"))
        assertTrue(payload.optJSONObject("redLines").optBoolean("blockMain"))
    }

    @Test
    fun viewModelForwardsAutoReleaseOnlyWhenQueueEmptyAndKeepsRedLinesLocked() {
        val vm = freshVm()
        vm.settings.autoReleaseOnQueueEnd = true
        vm.settings.autoMergeOnGreenCi = true
        vm.enqueueChatPrompt("kalan prompt")
        val queued =
            vm.buildVpsCreateJobRequest(a = vm.agent, repo = "o/r", baseBranch = "main", prompt = "x")
        assertFalse("autoRelease must stay off while queue is non-empty", queued.autoRelease)
        assertFalse(queued.allowAutoMerge)
        assertFalse(queued.redLines.allowAutoMerge)
        assertTrue(queued.redLines.blockMain)

        vm.clearChatQueue()
        val drained =
            vm.buildVpsCreateJobRequest(a = vm.agent, repo = "o/r", baseBranch = "main", prompt = "x")
        assertTrue(drained.autoRelease)
        assertFalse(drained.allowAutoMerge)
        assertTrue(drained.redLines.blockMain)
    }

    @Test
    fun parseTelemetryCarriesCompletedMergeReleaseFields() {
        val json =
            JSONObject()
                .put("merged", true)
                .put("mergeSha", "abc123")
                .put("prNumber", 159)
                .put("releaseUrl", "https://github.com/o/r/releases/tag/v1")
                .put("releaseTag", "v1")
        val snap = PersistentVpsRunnerClient.parseTelemetry(json)
        assertTrue(snap!!.merged)
        assertEquals("abc123", snap.mergeSha)
        assertEquals(159, snap.prNumber)
        assertEquals("v1", snap.releaseTag)
        assertTrue(snap.releaseUrl.contains("releases"))
    }

    @Test
    fun autoMergeAndReleaseEventsAreTelemetry() {
        val mergeEvt =
            PersistentVpsRunnerClient.JobEvent(
                id = "2",
                type = "auto_merge",
                data = "{}",
                json = JSONObject().put("merged", true).put("prNumber", 159).put("mergeSha", "deadbeef"),
            )
        assertTrue(mergeEvt.isTelemetry)
        assertTrue(mergeEvt.mergeRelease!!.merged)
        val relEvt =
            PersistentVpsRunnerClient.JobEvent(
                id = "3",
                type = "release_published",
                data = "{}",
                json = JSONObject().put("releaseUrl", "https://x/r").put("releaseTag", "v2"),
            )
        assertTrue(relEvt.isTelemetry)
        assertEquals("v2", relEvt.mergeRelease!!.releaseTag)
    }

    @Test
    fun directCommandsParse() {
        val vm = freshVm()
        assertEquals(159, (vm.parseDirectChatCommand("PR #159'u merge et") as ChatViewModel.ChatDirectCommand.Merge).prNumber)
        assertEquals(159, (vm.parseDirectChatCommand("#159 merge et") as ChatViewModel.ChatDirectCommand.Merge).prNumber)
        assertEquals("v1.2.3", (vm.parseDirectChatCommand("release yayınla v1.2.3") as ChatViewModel.ChatDirectCommand.Release).tag)
        assertNull(vm.parseDirectChatCommand("bunu düzelt ve merge et lütfen uzun bir görev"))
        // last-known fallback: no number -> 0 until a PR is known (caller surfaces error)
        assertEquals(0, (vm.parseDirectChatCommand("merge et") as ChatViewModel.ChatDirectCommand.Merge).prNumber)
    }

    @Test
    fun mergingIsUnderstoodInTheWordsPeopleUse() {
        val vm = freshVm()
        val merges = { text: String -> (vm.parseDirectChatCommand(text) as? ChatViewModel.ChatDirectCommand.Merge)?.prNumber }
        val sayings = listOf("birleştir", "Birleştir!", "BİRLEŞTİR", "tamam birleştir", "PR'ı birleştir", "Güzel, şimdi birleştirebilirsin.", "tamam, bunu main'e birleştir")
        assertEquals("without a pull request it may be about the code", sayings.map { null }, sayings.map(merges))

        val delivery = Delivery(prUrl = "https://github.com/o/r/pull/7")
        vm.messages += ChatMessage.Assistant("Tamam.", delivery = delivery)
        assertEquals(sayings.map { 0 }, sayings.map(merges))
        assertEquals(listOf(0, 0, 7), listOf("merge it", "ok, merge the PR", "#7'yi birleştir").map(merges))
        val tasks =
            listOf("iki fonksiyonu birleştir", "bu dosyaları birleştir", "birleştirme", "birleştirmeden önce testi düzelt", "tamam", "7", "merge main", "main'i merge et", "#8'i birleştir")
        assertEquals(tasks.map { null }, tasks.map(merges))

        vm.messages += ChatMessage.Assistant("Geri aldım.", delivery = delivery.copy(closed = true))
        assertNull(merges("birleştir"))
    }

    @Test
    fun mergingByItselfWaitsForTheResultOfCi() {
        val vm = freshVm()
        val request = { vm.buildVpsCreateJobRequest(a = vm.agent, repo = "o/r", baseBranch = "main", prompt = "x") }
        assertFalse(client().buildCreateJobPayload(request()).has("ciInBackground"))
        vm.settings.autoMergeOnGreenCi = true
        assertFalse(client().buildCreateJobPayload(request()).getBoolean("ciInBackground"))
    }

    @Test
    fun onlyGreenChecksMergeByThemselves() {
        val merges = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.path == "/v2/pulls/merge") merges += request.body.readUtf8()
                            return MockResponse().setBody("""{"ok":true,"merged":true,"prNumber":7}""")
                        }
                    }
                start()
            }
        try {
            ChatViewModel.testPersistentRunnerFactoryOverride = { url, token -> PersistentVpsRunnerClient(url, token, http = OkHttpClient()) }
            val vm = freshVm()
            vm.settings.autoMergeOnGreenCi = true
            vm.settings.sandboxUrl = server.url("/").toString().trimEnd('/')
            vm.settings.sandboxToken = "tok"
            vm.settings.githubToken = "gh"
            val end = { ci: String ->
                vm.clearChatQueue()
                vm.enqueueChatPrompt("sonraki")
                vm.onVpsTerminalForQueue(vm.currentSessionId, completedEvent(JSONObject().put("ciStatus", ci).put("prNumber", 7).put("prUrl", "https://github.com/o/r/pull/7")), "o/r")
                var ticks = 0
                while (vm.pendingChatPrompts.isNotEmpty() && !vm.chatQueuePaused && ticks++ < 400) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
            }
            for (ci in listOf("FAILED", "PENDING", "BACKGROUND", "TIMEOUT", "")) {
                end(ci)
                assertTrue("$ci must stop the queue", vm.chatQueuePaused)
            }
            assertEquals(emptyList<String>(), merges.toList())
            end("GREEN")
            assertEquals(1, merges.size)
            assertFalse(vm.chatQueuePaused)
        } finally {
            ChatViewModel.testPersistentRunnerFactoryOverride = null
            server.shutdown()
        }
    }

    @Test
    fun aJobCarriesTheGithubKeyOfTheSettings() {
        val vm = freshVm()
        val sent = {
            PersistentVpsRunnerClient("https://vps.example", "tok")
                .buildCreateJobPayload(vm.buildVpsCreateJobRequest(a = vm.agent, repo = "o/r", baseBranch = "main", prompt = "x"))
        }
        vm.settings.githubToken = " gh-new "
        assertEquals("gh-new", sent().optString("githubToken"))
        vm.settings.githubToken = ""
        assertFalse(sent().has("githubToken"))
    }

    @Test
    fun aFailureThatTheRunnerExplainedIsToldOnce() {
        val error = "git fetch başarısız (exit=128): fatal: could not read Username for \"https://github.com\""
        val card = ChatMessage.Notice("İş durdu. Hata: '" + error.replace('"', '\'') + "'. Öneri: anahtarı yenile", isError = true)
        assertEquals(1, summaryOfFailure(listOf(ChatMessage.User("yap"), card), error))
        assertEquals(-1, summaryOfFailure(listOf(card, ChatMessage.User("yeniden")), error))
        assertEquals(-1, summaryOfFailure(listOf(ChatMessage.User("yap"), card), "başka hata"))
        assertEquals(-1, summaryOfFailure(listOf(ChatMessage.User("yap"), card), ""))
    }

    @Test
    fun queueAdvancesOnlyAfterCleanMergedCompletion() {
        val vm = freshVm()
        vm.settings.autoMergeOnGreenCi = true
        vm.enqueueChatPrompt("ikinci prompt")
        val ok = completedEvent(JSONObject().put("merged", true))
        assertEquals("ikinci prompt", vm.advanceChatQueueAfterTerminal(ok, mergedVerified = true))
        assertFalse(vm.chatQueuePaused)
    }

    @Test
    fun queuePausesOnFailureAndOnUnmergedWhenAutoMergeOn() {
        val vm = freshVm()
        vm.settings.autoMergeOnGreenCi = true
        vm.enqueueChatPrompt("sonraki")
        val failed = PersistentVpsRunnerClient.JobEvent(id = "9", type = "failed", data = "{}", json = JSONObject())
        assertNull(vm.advanceChatQueueAfterTerminal(failed, mergedVerified = false))
        assertTrue(vm.chatQueuePaused)
        assertEquals(1, vm.pendingChatPrompts.size)

        val vm2 = freshVm()
        vm2.settings.autoMergeOnGreenCi = true
        vm2.enqueueChatPrompt("sonraki")
        val done = completedEvent(JSONObject().put("merged", false))
        assertNull(vm2.advanceChatQueueAfterTerminal(done, mergedVerified = false))
        assertTrue(vm2.chatQueuePaused)
        assertEquals(1, vm2.pendingChatPrompts.size)
    }

    @Test
    fun releaseOnlyAtQueueEndAfterMerge() {
        val vm = freshVm()
        vm.settings.autoReleaseOnQueueEnd = true
        vm.enqueueChatPrompt("kalan")
        assertFalse(vm.shouldPublishReleaseOnQueueEnd(mergedVerified = true))
        vm.clearChatQueue()
        assertFalse(vm.shouldPublishReleaseOnQueueEnd(mergedVerified = false))
        assertTrue(vm.shouldPublishReleaseOnQueueEnd(mergedVerified = true))
    }

    @Test
    fun mergeAndReleaseEndpointsHitServerAndRedactToken() =
        runBlocking {
            val server = MockWebServer().apply { start() }
            try {
                server.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        JSONObject()
                            .put("ok", true)
                            .put("merged", true)
                            .put("prNumber", 159)
                            .put("mergeSha", "sha1")
                            .put("message", "ok")
                            .toString(),
                    ),
                )
                server.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        JSONObject()
                            .put("ok", true)
                            .put("published", true)
                            .put("releaseTag", "v1")
                            .put("releaseUrl", "https://github.com/o/r/releases/tag/v1")
                            .toString(),
                    ),
                )
                val c = PersistentVpsRunnerClient(server.url("/").toString().trimEnd('/'), "sandbox-tok")
                val secret = "***REDACTED***N123"
                val merge = c.mergePullRequest("o/r", 159, "title", secret)
                assertTrue(merge.merged)
                assertEquals("sha1", merge.mergeSha)
                assertFalse(merge.message.contains(secret))
                val mergeReq = server.takeRequest()
                assertEquals("/v2/pulls/merge", mergeReq.path)
                val mergeBody = JSONObject(mergeReq.body.readUtf8())
                assertEquals(159, mergeBody.optInt("prNumber"))
                assertEquals("o/r", mergeBody.optString("repo"))

                val rel = c.publishRelease("o/r", "main", "v1", "v1", "notes", secret)
                assertTrue(rel.published)
                assertEquals("v1", rel.releaseTag)
                assertFalse(rel.message.contains(secret))
                val relReq = server.takeRequest()
                assertEquals("/v2/releases/publish", relReq.path)
                val relBody = JSONObject(relReq.body.readUtf8())
                assertEquals("v1", relBody.optString("tagName"))
                assertEquals("main", relBody.optString("targetBranch"))
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun redactSecretStripsToken() {
        assertFalse(PersistentVpsRunnerClient.redactSecret("hata ghp_ABC123 oldu", "ghp_ABC123").contains("ghp_ABC123"))
        assertFalse(PersistentVpsRunnerClient.redactSecret("Bearer abc.def-123").contains("abc.def"))
    }
}
