package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceOutlineTest {
    private val kotlin =
        """
        package a

        /** Doc of the class. */
        @Suppress("X")
        internal class Foo(
            private val x: Int,
        ) : Bar {
            /** Adds. */
            override suspend fun <T> add(
                a: Int,
                b: T,
            ): Int {
                val fun1 = 3
                return a
            }

            fun short() = 1

            companion object {
                fun `with spaces`() {
                }
            }
        }

        fun String.shout(): String = uppercase()
        """.trimIndent().lines()

    private fun body(
        path: String,
        lines: List<String>,
        name: String,
    ) = SourceOutline.find(path, lines, name).map { lines.subList(it.start - 1, it.end).joinToString("\n") }

    @Test
    fun findsWholeKotlinDeclarations() {
        val add = body("Foo.kt", kotlin, "add").single()
        assertTrue(add.startsWith("    /** Adds. */"))
        assertTrue(add.endsWith("        return a\n    }"))
        assertEquals("    fun short() = 1", body("Foo.kt", kotlin, "short").single())
        assertTrue(body("Foo.kt", kotlin, "Foo").single().startsWith("/** Doc of the class. */\n@Suppress"))
        assertTrue(body("Foo.kt", kotlin, "Foo").single().endsWith("\n}"))
        assertEquals("fun String.shout(): String = uppercase()", body("Foo.kt", kotlin, "shout").single())
        assertEquals(1, body("Foo.kt", kotlin, "with spaces").size)
        assertEquals(1, body("Foo.kt", kotlin, "Foo.add()").size)
        assertTrue(body("Foo.kt", kotlin, "missing").isEmpty())
    }

    @Test
    fun knowsWhatOtherFilesCanSee() {
        val seen = SourceOutline.visibleSignatures("Foo.kt", kotlin).associate { it.name to it.head }
        assertEquals(listOf("Foo", "add", "short", "", "with spaces", "shout").filter { it.isNotEmpty() }, seen.keys.toList())
        assertEquals("override suspend fun <T> add( a: Int, b: T, ): Int", seen["add"])
        assertEquals("internal class Foo( private val x: Int, ) : Bar", seen["Foo"])

        val text =
            """
            object Reader {
                const val MAX = 10
                private val LINE = Regex("x")

                fun read(text: String): Int {
                    var found = 1
                    if (text.isEmpty()) {
                        val more = 2
                    }
                    return found
                }

                private class Hidden(
                    val inside: Int,
                ) {
                    fun alsoInside() = 1
                }

                val last: Int get() = MAX
            }

            data class Line(
                val text: String,
                var count: Int = 0,
            )
            """.trimIndent().lines()
        assertEquals(
            listOf("object Reader", "const val MAX", "fun read(text: String): Int", "val last: Int get()", "data class Line( val text: String, var count: Int = 0, )", "val text: String", "var count: Int"),
            SourceOutline.visibleSignatures("Reader.kt", text).map { it.head },
        )
        val java = "public class A {\n    private int hidden(int a) {\n        int b = 1;\n    }\n\n    public static int f(int a) {\n        return a;\n    }\n}\n".lines()
        assertEquals(listOf("A", "f"), SourceOutline.visibleSignatures("A.java", java).map { it.name })
        assertTrue(SourceOutline.visibleSignatures("a.py", listOf("def f():")).isEmpty())
    }

    @Test
    fun outlinesWithLineNumbersAndDropsNestedOnesFirst() {
        val full = SourceOutline.render("Foo.kt", kotlin, 10_000)
        assertTrue(full, full.contains("5|internal class Foo("))
        assertTrue(full, full.contains("fun short() = 1"))
        assertFalse("a local value named like a keyword is no declaration", full.contains("fun1"))
        val small = SourceOutline.render("Foo.kt", kotlin, 120)
        assertTrue(small, small.contains("internal class Foo("))
        assertFalse(small, small.contains("with spaces"))
        assertTrue(small, small.contains("not listed"))
        assertEquals("", SourceOutline.render("data.bin", kotlin, 1_000))
    }

    @Test
    fun readsOtherLanguages() {
        val rust = "pub struct A {\n    x: i32,\n}\n\nimpl A {\n    pub fn get(&self) -> i32 {\n        self.x\n    }\n}\n".lines()
        assertEquals("    pub fn get(&self) -> i32 {\n        self.x\n    }", body("a.rs", rust, "get").single())
        val python = "class A:\n    def run(self,\n            x):\n        return x\n\n    def stop(self):\n        pass\n".lines()
        assertEquals("    def run(self,\n            x):\n        return x", body("a.py", python, "run").single())
        val ts = "export const add = (a: number, b: number): number => {\n  return a + b;\n};\nexport async function go() {\n}\n".lines()
        assertEquals("export const add = (a: number, b: number): number => {\n  return a + b;\n};", body("a.ts", ts, "add").single())
        assertEquals(1, body("a.ts", ts, "go").size)
        val java = "public class A {\n    private static int f(int a) {\n        return a;\n    }\n}\n".lines()
        assertEquals("    private static int f(int a) {\n        return a;\n    }", body("A.java", java, "f").single())
        val md = "# T\n\n## One\ntext\n### Sub\nmore\n## Two\n".lines()
        assertEquals("## One\ntext\n### Sub\nmore", body("a.md", md, "One").single())
    }
}
