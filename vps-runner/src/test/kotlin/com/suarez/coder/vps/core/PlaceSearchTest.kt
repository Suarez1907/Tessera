package com.suarez.coder.vps.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaceSearchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var repo: CoreTestRepo
    private lateinit var tree: TreeState

    private fun run(args: List<String>): TreeState.Result {
        val p = ProcessBuilder(args).directory(repo.root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return TreeState.Result(p.waitFor(), out)
    }

    private fun search(meaning: PlaceSearch.Meaning? = null) = PlaceSearch(repo.root, tree::files, ::run, meaning)

    private fun commit(message: String) {
        repo.git("add", "-A")
        repo.git("-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "--no-verify", "-m", message)
    }

    @Before
    fun setUp() {
        repo = CoreTestRepo(tmp.root.canonicalFile)
        tree = TreeState(repo.root, git = ::run)
        repo.write("src/main/kotlin/JobStore.kt", "/** Keeps the queue of jobs on disk. */\nclass JobStore {\n    fun saveQueue() = Unit\n\n    fun other() = Unit\n}\n")
        repo.write("src/main/kotlin/Colors.kt", "class Colors {\n    val red = 1\n}\n")
        repo.write("src/main/kotlin/Ledger.kt", "class Ledger {\n    fun add() = Unit\n}\n")
        repo.write("src/test/kotlin/JobStoreTest.kt", "class JobStoreTest { /* queue queue queue jobs restart */ }\n")
        repo.write("README.md", "The queue of jobs, the queue of jobs.\n")
        commit("Start")
    }

    @Test
    fun aFileIsFoundByTheWordsInItAndByThePartsOfItsNames() {
        val found = search().find("Jobs in the queue are gone after a restart")
        assertEquals("a test or a text is no place to start", "src/main/kotlin/JobStore.kt", found.files.first())
        assertEquals("src/main/kotlin/JobStore.kt", search().find("the job store").files.first())
        assertFalse(found.usedMeaning)
    }

    /** People name a part of the code in the message of a commit in other words than the code does. */
    @Test
    fun aFileIsFoundByWhatWasSaidWhenItChanged() {
        repo.write("src/main/kotlin/Ledger.kt", "class Ledger {\n    fun add() = Unit\n    fun sub() = Unit\n}\n")
        commit("Show the monthly invoice in euros\n\nPayments were off by one.")
        for (words in listOf("the invoice is wrong", "payments are off")) assertEquals(words, listOf("src/main/kotlin/Ledger.kt"), search().find(words).files)
        val text = search().describe("the invoice is wrong")
        assertTrue(text, "- Show the monthly invoice in euros (Ledger.kt)" in text)
        assertEquals("a commit that is not there yet does not count", emptyList<String>(), search().find("the invoice is wrong", from = "HEAD~1").files)
    }

    /** A change to every file, such as a new format, is no sign for any of them. */
    @Test
    fun aCommitWithManyFilesSaysNothing() {
        repeat(30) { repo.write("src/main/kotlin/Part$it.kt", "class Part$it\n") }
        commit("Apply the zebra style")
        assertEquals(emptyList<String>(), search().find("zebra").files)
    }

    @Test
    fun theLinesThatDeclareWhatIsAskedForAreNamed() {
        val text = search().describe("save the queue")
        assertTrue(text, "- src/main/kotlin/JobStore.kt\n  3|fun saveQueue() = Unit" in text)
        assertFalse(text, "fun other" in text)
        assertEquals("", search().describe("giraffe"))
        assertEquals("small words alone say nothing", "", search().describe("is it the one of them"))
    }

    @Test
    fun whatAModelKnowsAboutFilesCountsToo() {
        val meaning = PlaceSearch.Meaning { _, paths -> paths.associateWith { if ("Colors" in it) 0.9f else 0.1f } }
        val found = search(meaning).find("save the queue in a nicer paint")
        assertEquals(setOf("src/main/kotlin/JobStore.kt", "src/main/kotlin/Colors.kt"), found.files.take(2).toSet())
        assertTrue(found.usedMeaning)
        val broken = search(PlaceSearch.Meaning { _, _ -> error("no model") }).find("save the queue")
        assertEquals("a model that fails takes nothing away", "src/main/kotlin/JobStore.kt", broken.files.first())
    }

    @Test
    fun theWorkerCanAskForCodeByWhatItDoes() {
        val toolbox = CoreToolbox(repo.root, repo.tools, places = search())
        assertEquals(setOf("find_code"), toolbox.names - repo.toolbox.names)

        fun ask(
            name: String,
            vararg args: Pair<String, String>,
        ): CoreToolCall = ToolCallNormalizer.normalize(CoreToolCall("1", name, JSONObject(args.toMap())))
        val call = ask("codebase_search", "query" to "keeps the queue of jobs, tasks")
        val text = toolbox.execute(call, repo.session()).text
        assertTrue(text, text.lines()[1] == "- src/main/kotlin/JobStore.kt")
        assertTrue(text, "3|fun saveQueue()" in text)
        assertEquals("keeps the queue of jobs, tasks", toolbox.targetOf(call))
        assertTrue(toolbox.execute(ask("find_code", "about" to "zebra"), repo.session()).text.startsWith("NOTHING fits"))
        assertTrue(CorePrompt.system(readOnly = false, sections = emptyList(), findsCode = true).contains("find_code"))
        assertFalse(CorePrompt.system(readOnly = false, sections = emptyList()).contains("find_code"))
    }

    @Test
    fun aRequestIsPutIntoEnglishOnlyWhenItIsNot() {
        assertTrue(RequestWords.isWorthASearch("Sunucu kapanınca kuyruktaki işler kayboluyor"))
        assertFalse("names are looked up as they are", RequestWords.isWorthASearch("JobStore kuyruğu kaydetmiyor, düzelt"))
        assertFalse(RequestWords.isWorthASearch("hello() yanlış metin dönüyor"))
        assertTrue("a product is no name in the code", RequestWords.isWorthASearch("GitHub girişi her açılışta yeniden soruluyor"))
        assertFalse(RequestWords.isWorthASearch("merhaba nasılsın"))
        assertEquals(null, RequestWords.question("The jobs in the queue are gone when the server is restarted, so fix it"))
        val asked = RequestWords.question("Kuyruktaki işler kayboluyor")!!
        assertEquals("<message>\nKuyruktaki işler kayboluyor\n</message>", asked[1].getString("content"))
        assertFalse("running chat" in asked[0].getString("content"))
        assertTrue("running chat" in RequestWords.question("Kuyruktaki işler kayboluyor", goesOn = true)!![0].getString("content"))
        assertEquals("", RequestWords.read(" - \n"))
        assertEquals("Jobs in the queue get lost", RequestWords.read("Jobs in the queue\nget lost\n"))
        assertEquals("", RequestWords.read("Depo yapısı görünmediği için kesin dosya ve fonksiyon adı veremem; `council` modüllerini paylaşın."))
        assertTrue(RequestWords.read("Bahçıvan (Gardener) should not crash when an error occurs, exception handling").startsWith("Bahçıvan"))
    }
}
