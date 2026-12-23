package com.suarez.coder.ui.chat

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.WorkStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkStoryTest {
    private fun step(
        tool: String,
        target: String,
        state: WorkStep.State = WorkStep.State.DONE,
        added: Int = 0,
        removed: Int = 0,
        detail: String? = null,
    ) = WorkStep(1, tool, target, state, added, removed).let { ChatMessage.Notice(it.title(), detail, step = it) }

    @Test
    fun looksInARowAreOneLineAndSoAreEditsOfOneFile() {
        val story =
            storyOf(
                listOf(
                    ChatMessage.Assistant("Önce koda bakıyorum."),
                    step("read_file", "a.py"),
                    step("rg_search", "Depo"),
                    step("read_file", "a.py"),
                    step("read_file", "b.py"),
                    step("edit_file", "a.py", added = 3, removed = 1, detail = "@@ -1 +1 @@\n-x\n+y"),
                    step("edit_file", "a.py", WorkStep.State.FAILED, detail = "old_string not found"),
                    step("edit_file", "a.py", added = 2, detail = "@@ -9 +9 @@\n+z"),
                    step("edit_file", "b.py", added = 1, detail = "@@ -1 +1 @@\n+q"),
                    step("run_shell", "pytest -q", detail = "exit=0 time=1.4s\n....\n15 passed in 0.32s"),
                ),
            )!!

        assertEquals(9, story.steps)
        assertEquals(2, story.changedFiles)
        val (words, look, editA, editB, command) = story.lines
        assertEquals("Önce koda bakıyorum.", (words as StoryLine.Words).text)
        assertEquals(listOf("a.py", "b.py"), (look as StoryLine.Look).files)
        assertEquals(listOf("Depo"), look.searches)
        assertEquals(5 to 1, (editA as StoryLine.Edit).let { it.added to it.removed })
        assertEquals(2, editA.diffs.size)
        assertNull("the last edit went in", editA.error)
        assertEquals("b.py", (editB as StoryLine.Edit).path)
        assertEquals("15 passed in 0.32s", (command as StoryLine.Command).verdict)
    }

    @Test
    fun theChecksOfTheJobAreToldButNotCounted() {
        val story = storyOf(listOf(step("run_shell", "ls"), step(WorkStep.GAP, "README eksik", WorkStep.State.FAILED), step(WorkStep.CHECK, "pytest -q")))!!
        assertEquals(1, story.steps)
        assertEquals("README eksik", (story.lines[1] as StoryLine.Gap).text)
        assertTrue(story.lines[2] is StoryLine.Check)
    }

    @Test
    fun lookUpsOnTheWebInARowAreOneLine() {
        val search = step("web_search", "kotlin stable release")
        val page = step("web_fetch", "https://kotlinlang.org/docs/releases.html")
        val gone = step("web_fetch", "https://example.org/gone", WorkStep.State.FAILED, detail = "ERROR: HTTP 404")

        fun web(vararg steps: ChatMessage) = storyOf(steps.toList())!!.lines.single() as StoryLine.Web
        val all = web(search, page, gone)
        assertEquals("İnternete bakıldı · 1 arama · 2 sayfa", webTitle(all))
        assertEquals(listOf("https://example.org/gone"), all.closed)
        assertEquals("“kotlin stable release” internette arandı", webTitle(web(search)))
        assertEquals("kotlinlang.org okundu", webTitle(web(page)))
        assertEquals("example.org açılamadı", webTitle(web(gone)))
        assertEquals("“x” internette aranıyor", webTitle(web(step("web_search", "x", WorkStep.State.RUNNING))))
    }

    @Test
    fun whatTheAgentSawIsShownWithWhatTheBrowserSaid() {
        fun seen(
            tool: String,
            target: String,
            picture: String,
            report: String? = null,
        ) = WorkStep(1, tool, target, WorkStep.State.DONE, picture = picture).let { ChatMessage.Notice(it.title(), report, step = it) }
        val report = "verify_web_ui FAIL target=site/index.html wait_ms=1500\nconsole_errors=1\n- x is not defined\npage_errors=0\nhttp_ge_400=0\noverflow_x=true overflow_y=false"
        val story = storyOf(listOf(seen("view_page", "site/index.html · 390 px", "job-1/1", report), step("read_file", "a.py"), seen("read_file", "out/shot.png", "job-1/2")))!!

        val (page, look, file) = story.lines
        assertEquals("index.html" to "390 px", (page as StoryLine.Sight).let { it.name to it.width })
        assertEquals(listOf("x is not defined", "Sayfa ekrandan taşıyor"), page.problems)
        assertTrue(look is StoryLine.Look)
        assertEquals("shot.png" to "", (file as StoryLine.Sight).let { it.name to it.width })
        assertEquals("job-1/2", story.lastSight!!.step.picture)
    }

    @Test
    fun aPictureThatAnotherModelDescribedIsAStep() {
        val story = storyOf(listOf(step(WorkStep.PICTURE, "nova-2-lite", detail = "Ayarlar ekranı")))!!
        assertEquals(1, story.steps)
        assertEquals("Ayarlar ekranı", (story.lines.single() as StoryLine.Picture).words)
    }

    @Test
    fun aTurnWithoutStepsIsNoStory() {
        assertNull(storyOf(listOf(ChatMessage.Assistant("Merhaba!"), ChatMessage.Notice("PR açıldı"))))
        assertNull(storyOf(emptyList()))
    }

    @Test
    fun theVerdictIsFoundInTheOutputOfManyTools() {
        fun verdict(output: String) = StoryLine.Command(WorkStep(1, "run_shell", "x"), output).verdict
        assertEquals("BUILD SUCCESSFUL in 12s", verdict("> Task :test\n\nBUILD SUCCESSFUL in 12s\n5 actionable tasks: 5 executed"))
        assertEquals("2 failed, 13 passed in 0.40s", verdict("...F\n=========== 2 failed, 13 passed in 0.40s ===========\n"))
        assertEquals("Tests:       1 failed, 4 passed, 5 total", verdict("Tests:       1 failed, 4 passed, 5 total\nTime: 2 s"))
        assertEquals("test result: ok. 7 passed; 0 failed; 0 ignored", verdict("running 7 tests\ntest result: ok. 7 passed; 0 failed; 0 ignored"))
        assertEquals("ok  \tgithub.com/x/y\t0.312s", verdict("ok  \tgithub.com/x/y\t0.312s"))
        assertNull(verdict("exit=0 time=0.1s\na.py\nb.py"))
        assertNull(verdict(""))
    }

    @Test
    fun thePhaseSaysWhatHappensNow() {
        assertEquals("Test ediyor", phaseOf(WorkStep(1, "run_shell", "./gradlew :app:testDebugUnitTest")))
        assertEquals("Colab makinesinde çalışıyor", phaseOf(WorkStep(1, WorkStep.COLAB, "cpu-high · ./gradlew test")))
        assertEquals("Komut çalıştırıyor", phaseOf(WorkStep(1, "run_shell", "git log -3")))
        assertEquals("Kod yazıyor", phaseOf(WorkStep(1, "write_file", "a.py")))
        assertEquals("İnternette arıyor", phaseOf(WorkStep(1, "web_search", "kotlin")))
        assertEquals("Sayfaya bakıyor", phaseOf(WorkStep(1, "view_page", "index.html")))
    }
}
