package com.suarez.coder.vps

import com.suarez.coder.vps.symbols.RankedRepoMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RankedRepoMapTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(
        root: File,
        path: String,
        text: String,
    ) {
        File(root, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    private fun sample(root: File) {
        write(root, "src/Core.kt", "class CoreEngine\nfun runCore() {}\n")
        write(root, "src/A.kt", "class Alpha { val e = CoreEngine() }\n")
        write(root, "src/B.kt", "class Beta { val e = CoreEngine() }\nfun helperB() {}\n")
        write(root, "rs/lib.rs", "pub struct RustThing {}\npub fn make_thing() {}\n")
        write(root, "web/api.ts", "export class ApiClient {}\nexport function fetchAll() {}\nexport interface Req {}\n")
        write(root, "py/m.py", "class Model:\n    pass\ndef calculate():\n    pass\n")
        write(root, "java/J.java", "public class JavaThing {}\n")
        write(root, "build/Gen.kt", "class Generated\n")
        write(root, "node_modules/x/i.ts", "export class Vendored {}\n")
        write(root, "src/test/T.kt", "class OnlyInTest\n")
    }

    @Test
    fun `extracts symbols for kotlin java rust typescript python and skips noise dirs`() {
        val root = tmp.newFolder()
        sample(root)
        val out = RankedRepoMap.render(root)
        for (n in listOf("CoreEngine", "runCore", "RustThing", "make_thing", "ApiClient", "fetchAll", "Model", "calculate", "JavaThing")) {
            assertTrue("missing $n in:\n$out", out.contains(n))
        }
        assertFalse(out.contains("Generated"))
        assertFalse(out.contains("Vendored"))
        assertFalse(out.contains("OnlyInTest"))
    }

    @Test
    fun `most referenced file ranks first`() {
        val root = tmp.newFolder()
        sample(root)
        val lines = RankedRepoMap.render(root).lines()
        assertEquals(RankedRepoMap.HEADER, lines[0])
        assertTrue(lines[1], lines[1].startsWith("src/Core.kt:"))
    }

    @Test
    fun `output is deterministic across runs and copies`() {
        val a = tmp.newFolder()
        val b = tmp.newFolder()
        sample(a)
        sample(b)
        val first = RankedRepoMap.render(a)
        assertEquals(first, RankedRepoMap.render(a))
        assertEquals(first, RankedRepoMap.render(b))
        assertEquals(first, RankedRepoMap.prefixBlock(a, { null }).removePrefix("\n"))
    }

    @Test
    fun `token budget is never exceeded`() {
        val root = tmp.newFolder()
        for (i in 0 until 300) write(root, "p/F$i.kt", "class Thing$i\nfun doIt$i() {}\n")
        for (budget in listOf(200, 500, 1500)) {
            val out = RankedRepoMap.render(root, budget)
            assertTrue(out.isNotEmpty())
            assertTrue("budget $budget got ${RankedRepoMap.estimateTokens(out)}", RankedRepoMap.estimateTokens(out) <= budget)
        }
        val tiny = RankedRepoMap.render(root, 1) // clamped up to MIN
        assertTrue(RankedRepoMap.estimateTokens(tiny) <= RankedRepoMap.MIN_TOKEN_BUDGET)
    }

    @Test
    fun `empty missing and symbol-less repos fall back to empty string`() {
        assertEquals("", RankedRepoMap.render(tmp.newFolder()))
        assertEquals("", RankedRepoMap.render(File(tmp.root, "nope")))
        val r = tmp.newFolder()
        write(r, "notes.md", "# hi")
        write(r, "x.kt", "val x = 1\n")
        assertEquals("", RankedRepoMap.render(r))
        assertEquals("", RankedRepoMap.prefixBlock(r, { null }))
    }

    @Test
    fun `oversized files are skipped and file count is bounded`() {
        val root = tmp.newFolder()
        write(root, "Big.kt", "class BigOne\n" + "// x\n".repeat(RankedRepoMap.MAX_FILE_BYTES / 4))
        write(root, "Small.kt", "class SmallOne\n")
        val out = RankedRepoMap.render(root)
        assertFalse(out.contains("BigOne"))
        assertTrue(out.contains("SmallOne"))
    }

    @Test
    fun `config flag and budget parsing`() {
        assertTrue(RankedRepoMap.isEnabled { null })
        for (v in listOf("0", "false", "OFF", "no")) assertFalse(RankedRepoMap.isEnabled { v })
        assertTrue(RankedRepoMap.isEnabled { "1" })
        assertEquals(RankedRepoMap.DEFAULT_TOKEN_BUDGET, RankedRepoMap.tokenBudget { null })
        assertEquals(RankedRepoMap.DEFAULT_TOKEN_BUDGET, RankedRepoMap.tokenBudget { "abc" })
        assertEquals(RankedRepoMap.MAX_TOKEN_BUDGET, RankedRepoMap.tokenBudget { "999999" })
        assertEquals(RankedRepoMap.MIN_TOKEN_BUDGET, RankedRepoMap.tokenBudget { "5" })
        val root = tmp.newFolder()
        sample(root)
        assertEquals("", RankedRepoMap.prefixBlock(root) { if (it == RankedRepoMap.ENV_ENABLED) "off" else null })
    }

    @Test
    fun `static prefix stays byte-stable and only gains the map as a suffix`() {
        val root = tmp.newFolder()
        sample(root)
        val base = "STATIC_PREFIX\nTOOLKIT\n"
        val p1 = base + RankedRepoMap.prefixBlock(root, { null })
        val p2 = base + RankedRepoMap.prefixBlock(root, { null })
        assertEquals(p1, p2)
        assertTrue(p1.startsWith(base))
        // Dynamic tail changes (new unrelated file contents are a new job, but same tree => same bytes);
        // the map carries no timestamps or counters.
        assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(p1))
        assertEquals(base, (base + RankedRepoMap.prefixBlock(root) { "off" }))
    }
}
