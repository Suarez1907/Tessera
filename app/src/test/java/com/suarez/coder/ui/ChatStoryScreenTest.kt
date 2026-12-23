package com.suarez.coder.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.runtime.MutableState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.Usage
import com.suarez.coder.llm.WorkStep
import com.suarez.coder.qa.CrashLoopRecorder
import com.suarez.coder.tools.GitHub
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** What the chat shows of a job: its steps while it works, one line afterwards, and what it delivered. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ChatStoryScreenTest {
    @get:Rule val compose = createComposeRule()

    /** Plays GitHub and the runner. */
    private class Outside : Dispatcher() {
        val asked = CopyOnWriteArrayList<String>()
        var checks = """[{"name":"test","status":"completed","conclusion":"success"}]"""
        var mergeAnswer: MockResponse = MockResponse().setBody("""{"ok":true,"merged":true,"prNumber":7}""")
        var merge = JSONObject()
        var pull = """{"merged":false,"state":"open","head":{"sha":"abc"}}"""
        var picture = ByteArray(0)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            asked += "${request.method} $path"
            return when {
                path == "/v2/pulls/merge" -> mergeAnswer.also { merge = JSONObject(request.body.readUtf8()) }
                path == "/v2/jobs/job-9/pictures/1" -> MockResponse().setBody(Buffer().write(picture))
                path.contains("/check-runs") -> MockResponse().setBody("""{"check_runs":$checks}""")
                path.contains("/pulls/7/files") ->
                    MockResponse().setBody("""[{"filename":"src/a.py","patch":"@@ -1 +1 @@\n-eski satır\n\\ No newline at end of file\n+yeni satır"}]""")
                path.endsWith("/pulls/7") -> MockResponse().setBody(pull)
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private val outside = Outside()
    private val server = MockWebServer().apply { dispatcher = outside }
    private val realGitHub = GitHub.API
    private lateinit var vm: ChatViewModel

    @Before
    fun start() {
        server.start()
        val address = server.url("/").toString().trimEnd('/')
        GitHub.API = address
        ChatViewModel.testPersistentRunnerFactoryOverride = { url, token -> PersistentVpsRunnerClient(url, token, http = OkHttpClient()) }
        vm =
            ChatViewModel(ApplicationProvider.getApplicationContext<Application>()).apply {
                settings.themeMode = "spatial"
                settings.defaultRepo = "somebody/else"
                settings.sandboxUrl = address
                settings.sandboxToken = "tok"
                settings.githubToken = "gh"
                messages.clear()
                refreshSettings()
            }
    }

    @After
    fun stop() {
        GitHub.API = realGitHub
        ChatViewModel.testPersistentRunnerFactoryOverride = null
        vm.settings.githubToken = ""
        vm.settings.sandboxUrl = ""
        vm.settings.sandboxToken = ""
        server.shutdown()
    }

    private fun step(
        number: Int,
        tool: String,
        target: String,
        added: Int = 0,
        removed: Int = 0,
        detail: String = "",
        state: WorkStep.State = WorkStep.State.DONE,
    ) = WorkStep(number, tool, target, state, added, removed).let { ChatMessage.Notice(it.title(), detail, step = it) }

    private val delivery = Delivery(prUrl = "https://github.com/o/r/pull/7", branch = "feat/chat-1", ci = "SKIPPED")

    private fun open(vararg messages: ChatMessage) {
        vm.messages.addAll(messages)
        compose.setContent { CoderTheme("spatial") { ChatScreen(vm) {} } }
        settle()
    }

    private fun running() {
        val field = ChatViewModel::class.java.getDeclaredField("running\$delegate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(vm) as MutableState<Boolean>).value = true
        compose.mainClock.autoAdvance = false
    }

    private fun settle(until: () -> Boolean = { true }) {
        var ticks = 0
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(120)
            if (ticks > 4) Thread.sleep(5)
        } while (ticks++ < 5 || (!until() && ticks < 600))
        assertTrue("still waiting; asked so far: ${outside.asked}", until())
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun anAnswerIsNoReportAndCountsNoSteps() {
        open(ChatMessage.User("neler yapabilirsin?"), ChatMessage.Notice("Maliyet: 0,01 $"), ChatMessage.Assistant("Kod yazarım, sorularını cevaplarım."))
        compose.onNodeWithText("Kod yazarım, sorularını cevaplarım.").assertIsDisplayed()
        compose.onNodeWithText("Ayrıntılar", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("adımda çözüldü", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Etki Raporu", substring = true).assertCountEquals(0)
    }

    @Test
    fun aCrashCanBeReadAndClosedWithoutStartingARepair() {
        open()
        vm.crashBanner = CrashLoopRecorder.Record(at = 1_798_030_000_000, screen = "Chat", repo = "o/r", version = "1540", trace = "java.lang.IllegalStateException: patladı")
        settle()
        compose.onNodeWithText("Sürüm 1540", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Ayrıntı").performClick()
        settle()
        compose.onNodeWithText("java.lang.IllegalStateException: patladı").assertIsDisplayed()
        compose.onNodeWithText("Kopyala").performClick()
        settle()
        compose.onNodeWithContentDescription("Uyarıyı kapat").performClick()
        settle()
        compose.onAllNodesWithText(CrashLoopRecorder.BANNER).assertCountEquals(0)
        assertEquals("closing it says nothing in the chat", emptyList<ChatMessage>(), vm.messages.toList())
        assertEquals("and starts no job", emptyList<String>(), outside.asked.filter { it.startsWith("POST") })
    }

    @Test
    fun aRunningJobShowsItsNewestStepsAndWhatItDoesNow() {
        running()
        val commands = (1..9).map { step(it, "run_shell", "komut-$it") }
        open(ChatMessage.User("Düzelt"), *commands.toTypedArray(), step(10, "edit_file", "src/a.py", state = WorkStep.State.RUNNING))

        compose.onNodeWithText("a.py", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("komut-1").assertCountEquals(0)
        compose.onNodeWithTag("chat_running_row").assertIsDisplayed()
        assertTrue(shows("Kod yazıyor"))

        compose.onNodeWithText("3 önceki adım").performClick()
        settle()
        compose.onNodeWithText("komut-1").assertExists()
    }

    @Test
    fun aFinishedJobIsOneLineThatOpens() {
        open(
            ChatMessage.User("Düzelt"),
            step(1, "read_file", "src/a.py"),
            step(2, "edit_file", "src/a.py", added = 3, removed = 1),
            step(3, "run_shell", "pytest -q", detail = "12 passed in 0.4s"),
            ChatMessage.Assistant("Hata düzeldi."),
            ChatMessage.UsageRecord("m", "vps", Usage(input = 10), actualUsd = 0.05, elapsedMs = 41_000),
        )
        compose.onNodeWithText("Hata düzeldi.").assertIsDisplayed()
        compose.onAllNodesWithText("pytest -q").assertCountEquals(0)
        compose.onNodeWithTag("work_story_head").performClick()
        settle()
        compose.onNodeWithText("pytest -q").assertIsDisplayed()
        assertTrue(shows("12 passed"))
        assertTrue(shows("3 adım · 1 dosya değişti · 41 sn · \$0.050"))
    }

    @Test
    fun theLastThingTheAgentSawStaysInSightAndOpensInFull() {
        val shot = ByteArrayOutputStream().also { Bitmap.createBitmap(1_280, 720, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 90, it) }
        outside.picture = shot.toByteArray()
        val sight = WorkStep(2, "view_page", "index.html", WorkStep.State.DONE, picture = "job-9/1")
        open(ChatMessage.User("Sayfa yap"), step(1, "write_file", "index.html", added = 9), ChatMessage.Notice(sight.title(), step = sight), ChatMessage.Assistant("Hazır."))

        settle { compose.onAllNodesWithTag("sight_picture").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("sight_picture").assertIsDisplayed().performClick()
        settle()
        compose.onNodeWithTag("sight_picture_full").assertIsDisplayed()
        androidx.test.espresso.Espresso.pressBack()
        settle()
        compose.onAllNodesWithTag("sight_picture_full").assertCountEquals(0)
    }

    @Test
    fun anUnfinishedJobSaysThatItStopped() {
        open(ChatMessage.User("Düzelt"), step(1, "read_file", "a.py"), step(2, "run_shell", "make"))
        assertTrue(shows("2 adımda durdu"))
    }

    @Test
    fun aDeliveryIsReviewedAndMergedInTheChat() {
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py", added = 1), ChatMessage.Assistant("Düzelttim.", delivery = delivery))
        compose.onNodeWithTag("delivery_card").assertIsDisplayed()
        compose.onNodeWithText("Değişiklikler").performClick()
        settle { shows("yeni satır") }
        androidx.test.espresso.Espresso.pressBack()
        settle { !shows("yeni satır") }

        // The question comes after a look at GitHub, where the checks have ended by now.
        compose.onNodeWithTag("delivery_merge").performClick()
        settle { shows("Kontroller geçti") }
        assertTrue(shows("CI geçti"))
        assertEquals(emptyList<String>(), outside.asked.filter { it.startsWith("POST") })
        compose.onNodeWithTag("delivery_merge_confirm").performClick()
        settle { shows("Birleştirildi") }
        // The pull request names its own repository; the chat points to another one.
        assertEquals("o/r", outside.merge.getString("repo"))
        assertEquals(7, outside.merge.getInt("prNumber"))
        assertTrue((vm.messages.last() as ChatMessage.Assistant).delivery!!.merged)
        compose.onAllNodesWithText("Birleştir").assertCountEquals(0)
    }

    private fun said() = vm.messages.filterIsInstance<ChatMessage.User>().map { it.text }

    @Test
    fun aConflictIsHandedToTheAgentWithOneTap() {
        outside.pull = """{"merged":false,"state":"open","mergeable":false,"head":{"sha":"abc"}}"""
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery))
        settle { shows("Çakışıyor") }
        compose.onAllNodesWithTag("delivery_merge").assertCountEquals(0)
        vm.send("birleştir")
        settle { shows("PR #7 hedef dalla çakışıyor") }
        assertEquals("nothing is merged and no job starts", emptyList<String>(), outside.asked.filter { it.startsWith("POST") })

        vm.attachments += "/tmp/draft.jpg"
        compose.onNodeWithTag("delivery_wish").performClick()
        settle { said().size == 3 }
        assertEquals(listOf("Düzelt", "birleştir", "Çakışmayı çöz."), said())
        assertEquals("what waits in the composer stays there", listOf("/tmp/draft.jpg"), vm.attachments.toList())
        assertEquals(emptyList<String>(), vm.messages.filterIsInstance<ChatMessage.User>().last().images)
    }

    @Test
    fun theWeakSpotOfAGoodDeliveryIsLookedForWithOneTap() {
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery))
        compose.onAllNodesWithTag("delivery_wish").assertCountEquals(0)
        compose.onNodeWithTag("delivery_weak_spot").performClick()
        settle { said().size == 2 }
        assertTrue(said().last().contains("test yaz ve çalıştır"))
    }

    @Test
    fun redChecksAreHandedToTheAgentWithOneTap() {
        outside.checks = """[{"name":"test-app","status":"completed","conclusion":"failure"}]"""
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery.copy(ci = "PENDING")))
        settle { shows("CI geçmedi") }
        compose.onAllNodesWithTag("delivery_weak_spot").assertCountEquals(0)
        compose.onNodeWithText("Hatayı düzelt").performClick()
        settle { said().size == 2 }
        assertEquals("CI neden geçmedi? Düzelt.", said().last())
    }

    @Test
    fun theCardFollowsTheChecksWhileTheyRun() {
        outside.checks = """[{"name":"test","status":"in_progress"}]"""
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery.copy(ci = "BACKGROUND")))
        settle { outside.asked.any { "/check-runs" in it } }
        assertTrue(shows("CI çalışıyor"))
        outside.checks = """[{"name":"test","status":"completed","conclusion":"success"}]"""
        compose.mainClock.advanceTimeBy(31_000)
        settle { shows("CI geçti") }
        val asked = outside.asked.size
        compose.mainClock.advanceTimeBy(120_000)
        settle()
        assertEquals("a result is not asked for again", asked, outside.asked.size)

        // A new commit, for example because the code went back.
        outside.checks = """[{"name":"test","status":"in_progress"}]"""
        compose.onNodeWithTag("delivery_refresh").performClick()
        settle { shows("CI çalışıyor") }
        outside.checks = """[{"name":"test","status":"completed","conclusion":"failure"}]"""
        compose.mainClock.advanceTimeBy(31_000)
        settle { shows("CI geçmedi") }
    }

    @Test
    fun askedInWordsThePullRequestIsMergedAfterTheSameQuestion() {
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery))
        vm.send("Tamam, PR'ı birleştir")
        settle { shows("PR #7 birleştirilsin mi?") }
        assertTrue(shows("Kontroller geçti"))
        assertEquals(emptyList<String>(), outside.asked.filter { it.startsWith("POST") })
        vm.pending!!.answer.complete(true)
        settle { shows("PR #7 birleştirildi.") }
        assertEquals("o/r", outside.merge.getString("repo"))
        assertTrue(shows("Birleştirildi"))

        vm.send("merge et")
        settle { shows("PR #7 zaten birleştirilmiş.") }
    }

    @Test
    fun aClosedPullRequestOffersNothingToMerge() {
        val closed = delivery.copy(closed = true)
        open(ChatMessage.User("Vazgeçtim, geri al"), step(1, "run_shell", "git checkout main -- ."), ChatMessage.Assistant("Geri aldım.", delivery = closed))
        assertTrue(shows("Kapatıldı"))
        compose.onAllNodesWithTag("delivery_merge").assertCountEquals(0)
        assertEquals("nobody has to be asked about it", emptyList<String>(), outside.asked.filter { "/repos/" in it })
    }

    @Test
    fun aRefusedMergeIsSaidAndRedChecksAreNamedFirst() {
        outside.checks = """[{"name":"test-app","status":"completed","conclusion":"failure"}]"""
        outside.mergeAnswer = MockResponse().setResponseCode(405).setBody("""{"ok":false,"merged":false,"message":"Base branch was modified"}""")
        open(ChatMessage.User("Düzelt"), step(1, "edit_file", "src/a.py"), ChatMessage.Assistant("Düzelttim.", delivery = delivery))
        compose.onNodeWithTag("delivery_merge").performClick()
        settle { shows("Yine de birleştir") }
        assertTrue(shows("test-app"))
        compose.onNodeWithTag("delivery_merge_confirm").performClick()
        settle { shows("Base branch was modified") }
        assertTrue(shows("CI geçmedi"))
    }

    @Test
    fun onlyTheNewestDeliveryOfAPullRequestHasButtons() {
        open(
            ChatMessage.User("Düzelt"),
            step(1, "edit_file", "src/a.py"),
            ChatMessage.Assistant("İlk hâli.", delivery = delivery),
            ChatMessage.User("Testi de ekle"),
            step(1, "edit_file", "src/b.py"),
            ChatMessage.Assistant("Ekledim.", delivery = delivery.copy(ci = "GREEN")),
        )
        compose.onAllNodesWithText("Birleştir").assertCountEquals(1)
        compose.onNodeWithText("İlk hâli.").performScrollTo()
        settle()
        compose.onAllNodesWithText("Birleştir").assertCountEquals(1)
    }

    private fun twoTasks() =
        arrayOf(
            ChatMessage.User("Düzelt"),
            step(1, "edit_file", "src/a.py"),
            ChatMessage.Assistant("Düzelttim.", delivery = delivery),
            ChatMessage.User("Testi de ekle"),
            step(1, "edit_file", "src/b.py"),
            ChatMessage.Assistant("Ekledim.", delivery = delivery),
            ChatMessage.UsageRecord("m", "vps", Usage(input = 10), actualUsd = 0.05, elapsedMs = 41_000),
        )

    @Test
    fun goingBackAsksAboutTheCodeAndReturnsTheWords() {
        open(*twoTasks())
        compose.onNodeWithText("Testi de ekle").performSemanticsAction(SemanticsActions.OnLongClick)
        settle()
        compose.onNodeWithText("Buraya geri sar").performClick()
        settle { shows("Kod da geri dönsün mü?") }
        assertTrue(shows("PR #7 o anki hâline döner."))
        compose.onNodeWithTag("go_back_talk_only").performClick()
        settle { shows("Sohbet buraya geri sarıldı") }

        assertTrue(shows("Kod olduğu gibi duruyor"))
        assertFalse(shows("Ekledim."))
        compose.onNodeWithTag("chat_input_field").assertTextContains("Testi de ekle")
        assertNull("the composer has it now", vm.returnedDraft)
        assertEquals(listOf("Düzelt"), said())
        // The words are back in the composer, so the runner may get ready; no job starts and no code moves.
        assertEquals(emptyList<String>(), outside.asked.filter { it.startsWith("POST") } - "POST /v2/jobs/warm")
        // What the dropped answer cost is no part of the one before, but was still spent.
        compose.onNodeWithTag("work_story_head").assertTextContains("1 adım · 1 dosya değişti")
        assertEquals(listOf(0.05), vm.messages.filterIsInstance<ChatMessage.UsageRecord>().map { it.actualUsd })
    }

    @Test
    fun aMarkTellsWhatBecameOfTheCode() {
        val chat = twoTasks().toList()
        val mark = ChatMark.cut(chat, 3, keepsCode = false).first { ChatMark.isMark(it) } as ChatMessage.Notice
        open(chat[0], chat[2], ChatMark.told(mark, "Kod o ana döndü · PR #7: 1 değişiklik geri alındı", listOf("Testi de ekle")), ChatMessage.User("Belgeyi de yaz"))
        assertTrue(shows("Kod o ana döndü"))
        assertFalse(shows("Testi de ekle"))
        compose.onNodeWithTag("chat_mark").performClick()
        settle()
        assertTrue(shows("Testi de ekle"))
    }

    @Test
    fun theOtherChatsPullRequestHasNoButtonsHere() {
        val chat = twoTasks().toList()
        open(*ChatMark.splitOff(chat, 3, "other").toTypedArray(), ChatMessage.User("Belgeyi de yaz"))
        compose.onNodeWithTag("delivery_card").assertIsDisplayed()
        compose.onAllNodesWithTag("delivery_merge").assertCountEquals(0)
        assertTrue(shows("Yeni sohbet buradan başlıyor"))
    }

    @Test
    fun readingFurtherUpIsNotDisturbedByNewText() {
        open(*(1..40).flatMap { listOf(ChatMessage.User("Soru $it"), ChatMessage.Assistant("Yanıt $it")) }.toTypedArray())
        compose.onNodeWithText("Yanıt 40").assertIsDisplayed()
        compose.onNodeWithText("Yanıt 38").performTouchInput { swipeDown(startY = 0f, endY = 900f) }
        settle()
        compose.onNodeWithTag("chat_jump_to_end").assertIsDisplayed()
        vm.messages += ChatMessage.Assistant("Yeni yanıt")
        settle()
        compose.onAllNodesWithText("Yeni yanıt").assertCountEquals(0)

        compose.onNodeWithTag("chat_jump_to_end").performClick()
        settle { shows("Yeni yanıt") }
        compose.onAllNodesWithText("Yanıt 41").assertCountEquals(0)
        vm.messages += ChatMessage.Assistant("Son yanıt")
        settle { shows("Son yanıt") }
    }
}
