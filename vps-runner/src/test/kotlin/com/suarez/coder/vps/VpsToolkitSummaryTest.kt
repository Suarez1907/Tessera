package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsToolkitSummaryTest {

    @Test
    fun installedToolkitSummary_isDeterministicAndPresentInWorkerSystem() {
        val lookup = { name: String -> name == "git" || name == "rg" || name == "ktlint" || name == "gh" }
        val first = VpsToolkitProbe.summaryFor(VpsToolkitProbe.installedTools(lookup))
        val second = VpsToolkitProbe.summaryFor(VpsToolkitProbe.installedTools(lookup))
        assertEquals(first, second)
        val lines = first.lines()
        assertEquals(4, lines.size)
        assertEquals("INSTALLED_TOOLKIT_SUMMARY", lines[0])
        assertTrue(lines[1].contains("git"))
        assertTrue(lines[1].contains("ktlint"))
        assertTrue(lines[1].contains("gh"))
        assertFalse(lines[1].contains("playwright"))
        assertTrue(first.contains("ktlint before full Gradle"))
        assertTrue(first.contains("[installed]"))
        assertTrue(first.contains("sg (ast-grep)"))
        assertTrue(first.contains("gitleaks detect"))
        assertTrue(first.contains("playwright"))
        assertTrue(first.contains("gh GitHub PR/CI"))

        val content = VpsWheelJobRunner.composeWorkerSystemContent("PREFIX", "", first)
        val again = VpsWheelJobRunner.composeWorkerSystemContent("PREFIX", "", first)
        assertEquals(content, again)
        assertTrue(content.contains("INSTALLED_TOOLKIT_SUMMARY"))
        assertTrue(content.contains("ktlint before full Gradle"))
        assertTrue(content.contains("[PROTOKOL]"))
        assertTrue(content.indexOf("INSTALLED_TOOLKIT_SUMMARY") < content.indexOf("[PROTOKOL]"))

        val withHints = VpsWheelJobRunner.composeWorkerSystemContent("PREFIX", "[NPU SEMANTİK İPUÇLARI]", first)
        assertTrue(withHints.indexOf("INSTALLED_TOOLKIT_SUMMARY") < withHints.indexOf("NPU SEMANTİK"))
        assertTrue(withHints.lastIndexOf("[PROTOKOL]") > withHints.indexOf("NPU SEMANTİK"))

        val cachedA = VpsToolkitProbe.cachedSummary()
        val cachedB = VpsToolkitProbe.cachedSummary()
        assertEquals(cachedA, cachedB)
        assertTrue(cachedA.startsWith("INSTALLED_TOOLKIT_SUMMARY"))
        assertEquals(4, cachedA.lines().size)
    }
}
