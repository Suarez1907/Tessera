package com.suarez.coder

import com.suarez.coder.evolution.ModelTier
import com.suarez.coder.evolution.ReadBeforeWriteGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadBeforeWriteGateTest {

    private val source = """package com.suarez.coder.evolution

class Demo(val a: Int) {
    data class Row(val id: String, val name: String)

    fun hello(x: Int): String = x.toString()
}
"""

    private fun gate(tier: ModelTier) = ReadBeforeWriteGate(tier) { path -> if (path == "app/Demo.kt") source else null }

    @Test
    fun blocksWriteToUnreadExistingFile() {
        val g = gate(ModelTier.FREE_AGENT)
        val decision = g.beforeWrite("app/Demo.kt", existing = true)
        assertTrue(decision.blocked)
        assertTrue(decision.symbolCard.contains("com.suarez.coder.evolution"))
        assertTrue(decision.message.contains("github_read_file"))
    }

    @Test
    fun allowsWriteAfterRead() {
        val g = gate(ModelTier.FAST_SMALL)
        g.markRead("app/Demo.kt")
        assertTrue(g.hasRead("app/Demo.kt"))
        assertFalse(g.beforeWrite("app/Demo.kt", existing = true).blocked)
    }

    @Test
    fun standardTierIsNotGated() {
        val g = gate(ModelTier.STANDARD)
        assertFalse(g.beforeWrite("app/Demo.kt", existing = true).blocked)
    }

    @Test
    fun catchesImaginaryPackageImportInNewTest() {
        val g = gate(ModelTier.FREE_AGENT)
        val content = """package com.suarez.coder

import com.suarez.coder.presets.ModelPresetRegistry
import com.suarez.coder.evolution.Demo

class DemoTest
"""
        val decision = g.validateTestImports(
            "app/src/test/java/com/suarez/coder/DemoTest.kt",
            content,
            setOf("com.suarez.coder", "com.suarez.coder.evolution", "com.suarez.coder.llm"),
        )
        assertTrue(decision.blocked)
        assertTrue(decision.message.contains("com.suarez.coder.presets"))
        assertTrue(decision.message.contains("doğrusu muhtemelen"))
    }

    @Test
    fun realImportsPass() {
        val g = gate(ModelTier.FREE_AGENT)
        val decision = g.validateTestImports(
            "app/src/test/java/com/suarez/coder/DemoTest.kt",
            "import com.suarez.coder.evolution.Demo\nimport java.io.File\n",
            setOf("com.suarez.coder.evolution"),
        )
        assertFalse(decision.blocked)
    }

    @Test
    fun markReadIsIdempotent() {
        val g = gate(ModelTier.FREE_AGENT)
        g.markRead("app/Demo.kt")
        g.markRead("app/Demo.kt")
        assertTrue(g.hasRead("app/Demo.kt"))
        assertFalse(g.beforeWrite("app/Demo.kt", existing = true).blocked)
    }
}
