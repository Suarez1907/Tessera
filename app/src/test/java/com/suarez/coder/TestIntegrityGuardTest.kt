package com.suarez.coder

import com.suarez.coder.evolution.TestIntegrityGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestIntegrityGuardTest {

    private val path = "app/src/test/java/com/suarez/coder/FooTest.kt"

    private val before = """
        class FooTest {
            @Test fun a() {
                assertEquals(1, 1)
                assertTrue(true)
                assertFalse(false)
            }
        }
    """.trimIndent()

    @Test
    fun deletedAssert_isBlocked() {
        val after = before.replace("        assertTrue(true)\n", "")
        val result = TestIntegrityGuard().check(listOf(Triple(path, before, after)))
        assertTrue(result.blocked)
        assertTrue(result.message.contains("ana kodu"))
    }

    @Test
    fun addedIgnore_isBlocked() {
        val after = before.replace("@Test fun a()", "@Ignore\n    @Test fun a()")
        val result = TestIntegrityGuard().check(listOf(Triple(path, before, after)))
        assertTrue(result.blocked)
    }

    @Test
    fun sameAssertions_isAllowed() {
        val after = before.replace("assertEquals(1, 1)", "assertEquals(2, 2)")
        val result = TestIntegrityGuard().check(listOf(Triple(path, before, after)))
        assertFalse(result.blocked)
    }

    @Test
    fun userRequestedWeakening_isAllowed() {
        val after = before.replace("        assertTrue(true)\n", "")
        val result = TestIntegrityGuard(userExplicitlyRequested = true)
            .check(listOf(Triple(path, before, after)))
        assertFalse(result.blocked)
    }

    @Test
    fun nonTestFile_isIgnored() {
        val after = "class Foo"
        val result = TestIntegrityGuard().check(listOf(Triple("app/src/main/java/com/suarez/coder/Foo.kt", "class Foo", after)))
        assertFalse(result.blocked)
    }
}
