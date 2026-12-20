package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TaskStarterPackTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun write(root: File, path: String, text: String) = File(root, path).also { it.parentFile.mkdirs(); it.writeText(text) }

    @Test
    fun namedSmallFileComesWholeAndLargeFileAsOutlinePlusNamedRegion() {
        val root = tmp.root
        write(root, "app/src/main/java/com/example/data/remote/EksiParser.kt", "package x\n\nfun small() = 1\n")
        val big = buildString {
            append("package x\n\nclass EksiRepository {\n")
            repeat(300) { append("    fun filler$it() = $it\n") }
            append("    suspend fun loadBugunPageProgressive(page: Int): List<String> {\n        return emptyList()\n    }\n")
            repeat(300) { append("    fun tail$it() = $it\n") }
            append("}\n")
        }
        write(root, "app/src/main/java/com/example/data/repository/EksiRepository.kt", big)
        val prompt = "1. `app/src/main/java/com/example/data/remote/EksiParser.kt` içinde düzelt.\n" +
            "2. `EksiRepository.kt` içinde `loadBugunPageProgressive()` yavaş."
        val pack = TaskStarterPack.build(root, prompt)
        assertEquals(2, pack.files.size)
        assertTrue(pack.text.contains("3: fun small() = 1"))
        assertTrue(pack.text.contains("suspend fun loadBugunPageProgressive"))
        assertTrue(pack.text.contains("-- bildirim özeti --"))
        assertFalse("büyük dosyanın tamamı girmemeli", pack.text.contains("fun tail250() = 250\n") && pack.text.contains("fun filler10() = 10\n303"))
    }

    @Test
    fun onlyFilesShownWholeAreReportedAsFullFiles() {
        val root = tmp.root
        write(root, "core/src/main/java/x/Small.kt", "package x\n\nfun small() = 1\n")
        val big = buildString { append("package x\n\nclass Big {\n"); repeat(600) { append("    fun f$it() = $it\n") }; append("}\n") }
        write(root, "core/src/main/java/x/Big.kt", big)
        val pack = TaskStarterPack.build(root, "`core/src/main/java/x/Small.kt` ve `core/src/main/java/x/Big.kt` dosyalarını düzelt")
        assertEquals(listOf("core/src/main/java/x/Small.kt"), pack.fullFiles)
        assertTrue(pack.files.contains("core/src/main/java/x/Big.kt"))
    }

    @Test
    fun aFileCutByTheBudgetIsNotAFullFile() {
        val root = tmp.root
        write(root, "core/src/main/java/x/Mid.kt", buildString { repeat(300) { append("val v$it = $it\n") } })
        val pack = TaskStarterPack.build(root, "`core/src/main/java/x/Mid.kt` düzelt", budgetChars = 600)
        assertTrue(pack.files.contains("core/src/main/java/x/Mid.kt"))
        assertTrue(pack.fullFiles.isEmpty())
    }

    @Test
    fun nothingNamedMeansNoPack() {
        assertTrue(TaskStarterPack.build(tmp.root, "README'yi güncelle").text.isEmpty())
    }

    @Test
    fun pathsOutsideTheRepoAreIgnored() {
        write(tmp.root, "a.kt", "x")
        assertTrue(TaskStarterPack.build(tmp.newFolder("r"), "../a.kt dosyasını oku").files.isEmpty())
    }

    @Test
    fun packIsBoundedAndOmitsOnlyActuallyPrefetchedLines() {
        val content = (1..200).joinToString("\n") { if (it == 100) "class Widget" else "line $it " + "x".repeat(90) }
        write(tmp.root, "src/Widget.kt", content)
        val prefetch = AutoContextPrefetcher.prefetch(tmp.root, "src/Widget.kt Widget", PrefetchConfig(maxTotalChars = 20_000))
        val pack = TaskStarterPack.build(tmp.root, "src/Widget.kt Widget", prefetchedFiles = prefetch.files)
        assertTrue(pack.text.length <= 14_000)
        assertTrue(pack.text.contains("1: line 1 "))
        assertFalse(pack.text.contains("100: class Widget"))
        assertTrue(prefetch.renderedBlock.contains("100| class Widget"))
        assertTrue(pack.text.contains("142: line 142 "))
    }

    @Test
    fun omittedPrefetchEntryDoesNotRemoveStarterPackContent() {
        write(tmp.root, "src/Widget.kt", "class Widget\n")
        val prefetch = AutoContextPrefetcher.prefetch(tmp.root, "src/Widget.kt", PrefetchConfig(maxTotalChars = 1))
        assertTrue(prefetch.files.isEmpty())
        assertTrue(TaskStarterPack.build(tmp.root, "src/Widget.kt", prefetchedFiles = prefetch.files).text.contains("class Widget"))
    }

    @Test
    fun oversizedFileIsTruncatedWithinWholePackBudget() {
        write(tmp.root, "src/Large.kt", (1..300).joinToString("\n") { "line $it " + "x".repeat(100) })
        val pack = TaskStarterPack.build(tmp.root, "src/Large.kt")
        assertEquals(listOf("src/Large.kt"), pack.files)
        assertTrue(pack.text.length <= TaskStarterPack.DEFAULT_BUDGET_CHARS)
        assertTrue(pack.text.contains("1: line 1 "))
        assertFalse(pack.text.contains("300: line 300 "))
        assertTrue(pack.text.endsWith("```\n"))
    }
}
