package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskMapTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }

    private fun map(task: String): String = TaskMap(repo.root, repo.toolbox.tree::files).describe(task)

    @Before
    fun code() {
        repo.write(
            "core/src/main/kotlin/a/PriceParser.kt",
            """
            package a

            /** Reads a [PriceParser] line. */
            class PriceParser(
                val roundUp: Boolean,
            ) {
                fun parsePrice(text: String): Int {
                    val roundUp = 1
                    return text.length
                }

                override fun toString(): String = "x"
            }
            """.trimIndent() + "\n",
        )
        repo.write("server/src/main/kotlin/a/Shop.kt", "package a\n\nimport a.PriceParser\n\nclass Shop {\n    fun total(): Int = PriceParser(true).parsePrice(\"1\")\n}\n")
        repo.write("core/src/test/kotlin/a/PriceParserTest.kt", "package a\n\nclass PriceParserTest {\n    fun reads() {\n        PriceParser(true).parsePrice(\"1\")\n    }\n}\n")
    }

    @Test
    fun showsWhereNamesAreDeclaredAndUsed() {
        val text = map("`parsePrice` must keep the sign, also with roundUp.")
        assertEquals(
            TaskMap.HEADER + "\n\n" +
                """
                core/src/main/kotlin/a/PriceParser.kt (13 lines)
                  5| val roundUp: Boolean,
                  7-10| fun parsePrice(text: String): Int
                    used in server/src/main/kotlin/a/Shop.kt:6, core/src/test/kotlin/a/PriceParserTest.kt:5
                """.trimIndent(),
            text,
        )
    }

    @Test
    fun aNameWithTwoDeclarationsHasNoListOfUses() {
        repo.write("server/src/main/kotlin/b/PriceParser.kt", "package b\n\nclass PriceParser\n")
        val text = map("`PriceParser` must keep the sign.")
        assertTrue(text, text.contains("server/src/main/kotlin/b/PriceParser.kt (3 lines)\n  3| class PriceParser"))
        assertTrue(text, text.contains("  4-13| class PriceParser("))
        assertFalse("which of the two a line means is anybody's guess", text.contains("used in"))
    }

    /** A command's output is cut for the model at 64K characters. The list of files is for the program and has to be whole. */
    @Test
    fun seesTheLastFileOfALargeRepository() {
        val folder = "docs/" + "a-folder-with-a-long-name/".repeat(8)
        for (i in 1..400) repo.write("$folder$i.md", "")
        repo.write("zzz/src/main/kotlin/a/LastOfAll.kt", "package a\n\nclass LastOfAll\n")
        val text = map("Fix `LastOfAll`.")
        assertTrue(text, text.contains("zzz/src/main/kotlin/a/LastOfAll.kt"))
    }

    @Test
    fun aNameCanBeAFile() {
        repo.write("server/src/main/kotlin/a/ShopMain.kt", "package a\n\nfun main() = Unit\n")
        val text = map("Raise the limit in `ShopMain` and `ShopLimits`.")
        assertTrue(text, text.contains("server/src/main/kotlin/a/ShopMain.kt (3 lines)"))
        assertTrue(text, text.endsWith("Names of the task that are nowhere in the code yet: ShopLimits"))
    }

    @Test
    fun saysWhatDoesNotExistYet() {
        val text =
            map(
                """
                After the change PriceParserTest: parsePrice_rejectsText must pass.
                ```kotlin
                // core/src/main/kotlin/a/Currency.kt
                enum class CurrencyCode { EUR }
                // core/src/main/kotlin/a/PriceParser.kt
                fun parseCurrency(text: String): CurrencyCode
                ```
                """.trimIndent(),
            )
        assertTrue(text, text.contains("core/src/main/kotlin/a/PriceParser.kt (13 lines)\n  4-13| class PriceParser("))
        assertTrue("the part of a test's name", text.contains("\n  7-10| fun parsePrice(text: String): Int"))
        assertTrue(text, text.contains("\nFiles the task names that do not exist yet: core/src/main/kotlin/a/Currency.kt\n"))
        assertTrue("test names are left out", text.endsWith("\nNames of the task that are nowhere in the code yet: CurrencyCode, parseCurrency"))
    }

    @Test
    fun aNameThatManyFilesDeclareIsLeftOut() {
        for (n in 1..3) repo.write("core/src/main/kotlin/a/Part$n.kt", "package a\n\nobject Part$n {\n    const val MAX_ITEMS = $n\n}\n")
        assertFalse(map("Raise MAX_ITEMS in `parsePrice`.").contains("MAX_ITEMS"))
        val named = map("Raise `MAX_ITEMS` in `Part2`.")
        assertTrue(named, named.contains("core/src/main/kotlin/a/Part2.kt (5 lines)\n  3-5| object Part2\n  4| const val MAX_ITEMS = 2"))
        assertFalse(named, named.contains("Part1.kt") || named.contains("Part3.kt"))
    }

    @Test
    fun textsInQuotesAreFoundAnywhereInTheRepository() {
        repo.write("app/src/main/res/values/strings.xml", "<resources>\n    <string name=\"up\">Yükseltme modeli</string>\n</resources>\n")
        repo.write("app/src/main/kotlin/a/Settings.kt", "package a\n\n// Yükseltme modeli\nval label = \"Yükseltme modeli\"\n")
        for (n in 1..13) repo.write("docs/$n.md", "Read the manual.\n")
        val task = "\"Yükseltme modeli\" ayarı virgülle birden çok model alıyor. “Read the manual” kalır, \"yeni metin\" eklenir."
        assertEquals(
            TaskMap.HEADER + "\n\n\"Yükseltme modeli\" stands in app/src/main/kotlin/a/Settings.kt:3,4, app/src/main/res/values/strings.xml:2",
            map(task),
        )
    }

    @Test
    fun aTaskWithoutNamesFromTheCodeGetsNoMap() {
        assertEquals("", map("Make the total show two decimals."))
        assertEquals("", map("Use the BigDecimal type and `toString`."))
    }

    @Test
    fun theLayerPutsItBelowTheTaskUnlessItIsSwitchedOff() {
        fun first(vararg flags: Pair<String, Boolean>): Pair<String, ScriptedHost> {
            val host = ScriptedHost()
            val switches = LayerSwitches(com.suarez.coder.vps.harness.HarnessFlagOverrides(mapOf(*flags)), { null }, false)
            val core = CoreHarness(repo.root, repo.tools, CoreHarness.Setup("Fix `parsePrice`.", switches = switches), host)
            return core.newSession("Seen before.").messages[1].getString("content") to host
        }
        val (text, host) = first()
        assertTrue(text, text.startsWith("Fix `parsePrice`.\n\n# Where the names of the task are in the code\n") && text.endsWith("\n\nSeen before."))
        assertEquals(listOf("task_map"), host.events.map { it.first })
        assertEquals("Fix `parsePrice`.\n\nSeen before.", first("TESSERA_CORE_MAP" to false).first)
    }
}
