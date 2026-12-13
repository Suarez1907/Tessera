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
    fun nothingNamedMeansNoPack() {
        assertTrue(TaskStarterPack.build(tmp.root, "README'yi güncelle").text.isEmpty())
    }

    @Test
    fun pathsOutsideTheRepoAreIgnored() {
        write(tmp.root, "a.kt", "x")
        assertTrue(TaskStarterPack.build(tmp.newFolder("r"), "../a.kt dosyasını oku").files.isEmpty())
    }
}
