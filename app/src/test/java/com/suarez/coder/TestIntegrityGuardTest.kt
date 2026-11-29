package com.suarez.coder

import com.suarez.coder.evolution.TestIntegrityGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestIntegrityGuardTest {

    private val path = "app/src/test/java/com/suarez/coder/FooTest.kt"

    private fun change(before: String, after: String) = listOf(Triple(path, before, after))

    @Test
    fun deletingAssertionsBlocksTheCommit() {
        val before = """
            @Test fun works() {
                assertEquals(1, 1)
                assertEquals(2, 2)
                assertTrue(true)
            }
        """.trimIndent()
        val after = """
            @Test fun works() {
                assertEquals(1, 1)
            }
        """.trimIndent()
        val result = TestIntegrityGuard().check(change(before, after))
        assertTrue(result.blocked)
        assertTrue(result.message.contains("assert/verify sayısı azaltıldı"))
        assertTrue(result.message.contains("Testi zayıflatmak yerine ana kodu düzelt"))
    }

    @Test
    fun addedIgnoreBlocksTheCommit() {
        val before = """
            @Test fun works() {
                assertTrue(true)
            }
        """.trimIndent()
        val after = """
            @Ignore
            @Test fun works() {
                assertTrue(true)
            }
        """.trimIndent()
        val result = TestIntegrityGuard().check(change(before, after))
        assertTrue(result.blocked)
        assertTrue(result.findings.any { it.reason == "@Ignore eklendi" })
    }

    @Test
    fun deletedTestFunctionBlocksTheCommit() {
        val before = """
            @Test fun a() { assertTrue(true) }
            @Test fun b() { assertTrue(true) }
        """.trimIndent()
        val after = """
            @Test fun a() { assertTrue(true) }
        """.trimIndent()
        val result = TestIntegrityGuard().check(change(before, after))
        assertTrue(result.blocked)
        assertTrue(result.findings.any { it.reason == "test fonksiyonu silindi" })
    }

    @Test
    fun strengtheningTestsIsAllowed() {
        val before = "@Test fun a() { assertEquals(1, 1) }"
        val after = "@Test fun a() { assertEquals(1, 1); assertTrue(true) }"
        val result = TestIntegrityGuard().check(change(before, after))
        assertFalse(result.blocked)
    }

    @Test
    fun nonTestFilesAreNeverBlocked() {
        val result = TestIntegrityGuard().check(
            listOf(Triple("app/src/main/java/A.kt", "fun a() {}", "fun a() { println(1) }")),
        )
        assertFalse(result.blocked)
    }

    @Test
    fun explicitUserRequestBypassesTheGuard() {
        val before = "@Test fun a() { assertEquals(1, 1) }"
        val after = "@Test fun a() { }"
        val result = TestIntegrityGuard(userExplicitlyRequested = true).check(change(before, after))
        assertFalse(result.blocked)
    }
}
