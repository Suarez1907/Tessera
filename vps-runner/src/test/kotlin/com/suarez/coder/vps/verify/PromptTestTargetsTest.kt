package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptTestTargetsTest {
    @Test
    fun extractsTestClassNamesIncludingCoreTests() {
        val targets = PromptTestTargets.extract("Şunları ekle: ParserTest ve ParserCoreTest, sonra Tests ile biten kelimeyi yoksay")
        assertEquals(listOf("ParserTest", "ParserCoreTest"), targets.classes)
        assertEquals(listOf("--tests", "*.ParserTest", "--tests", "*.ParserCoreTest"), targets.gradleTestArgs())
    }

    @Test
    fun extractsBacktickedAndFunTestMethodNames() {
        val prompt =
            "Testler: `trims edges of the input` ve `parse`, ayrıca fun testEmptyLineIsSkipped() gerekli. " +
                "`ParserTest` bir sınıf adıdır, metot değil."
        val targets = PromptTestTargets.extract(prompt)
        assertEquals(listOf("testEmptyLineIsSkipped", "trims edges of the input"), targets.methods)
        assertTrue(targets.classes.contains("ParserTest"))
    }

    @Test
    fun extractsTestFilePathsAndTheirClassNames() {
        val prompt = "Dosya: vps-runner/src/test/kotlin/com/suarez/coder/vps/verify/FooCoreTest.kt bu testleri içeriyor."
        val targets = PromptTestTargets.extract(prompt)
        assertEquals(listOf("vps-runner/src/test/kotlin/com/suarez/coder/vps/verify/FooCoreTest.kt"), targets.files)
        assertEquals(listOf("FooCoreTest"), targets.classes)
    }

    @Test
    fun ordinaryPromptNamesNothing() {
        val targets = PromptTestTargets.extract("Ayarlar ekranına koyu tema seçeneği ekle. Test kapsamını koru.")
        assertTrue(targets.isEmpty)
        assertTrue(targets.gradleTestArgs().isEmpty())
    }

    @Test
    fun duplicatesAreRemovedAndEachKindIsCapped() {
        val prompt = (1..20).joinToString(" ") { "Case${it}Test" } + " Case1Test"
        val targets = PromptTestTargets.extract(prompt)
        assertEquals(12, targets.classes.size)
        assertEquals("Case1Test", targets.classes.first())
    }
}
