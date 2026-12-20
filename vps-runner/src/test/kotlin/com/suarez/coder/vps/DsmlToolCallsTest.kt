package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DsmlToolCallsTest {
    private val bar = "｜"

    private fun invoke(
        name: String,
        vararg params: String,
    ): String = "<${bar}DSML${bar}invoke name=\"$name\">${params.joinToString("")}</${bar}DSML${bar}invoke>"

    private fun param(
        name: String,
        value: String,
        string: Boolean = true,
    ): String {
        val attr = if (string) " string=\"true\"" else " string=\"false\""
        return "<${bar}DSML${bar}parameter name=\"$name\"$attr>$value</${bar}DSML${bar}parameter>"
    }

    private fun wrap(vararg invokes: String): String =
        "Tamam, bakıyorum.\n<${bar}DSML${bar}function_calls>\n${invokes.joinToString("\n")}\n</${bar}DSML${bar}function_calls>"

    @Test
    fun oneInvokeBecomesOneStringCall() {
        val out = DsmlToolCalls.extract(wrap(invoke("run_shell", param("command", "ls -la"))))
        assertEquals(1, out.calls.size)
        assertEquals("run_shell", out.calls[0].name)
        assertEquals("ls -la", out.calls[0].args.getString("command"))
        assertEquals("Tamam, bakıyorum.", out.text)
        assertFalse(out.text.contains("DSML"))
    }

    @Test
    fun twoInvokesBecomeTwoCallsInOrder() {
        val out =
            DsmlToolCalls.extract(
                wrap(
                    invoke("run_shell", param("command", "pwd")),
                    invoke("read_file", param("path", "core/build.gradle.kts")),
                ),
            )
        assertEquals(listOf("run_shell", "read_file"), out.calls.map { it.name })
        assertEquals("core/build.gradle.kts", out.calls[1].args.getString("path"))
        assertEquals("Tamam, bakıyorum.", out.text)
    }

    @Test
    fun asciiBarVariantIsAccepted() {
        val text =
            "<|DSML|function_calls><|DSML|invoke name=\"run_shell\"><|DSML|parameter name=\"command\" string=\"true\">echo hi</|DSML|parameter></|DSML|invoke></|DSML|function_calls>"
        val out = DsmlToolCalls.extract(text)
        assertEquals(1, out.calls.size)
        assertEquals("echo hi", out.calls[0].args.getString("command"))
        assertEquals("", out.text)
    }

    @Test
    fun nonStringParametersAreParsedAsJsonAndFallBackToString() {
        val args =
            DsmlToolCalls
                .extract(
                    wrap(
                        invoke(
                            "search",
                            param("limit", "25", string = false),
                            param("recursive", "true", string = false),
                            param("filters", "{\"ext\":\"kt\"}", string = false),
                            param("tags", "[1,2]", string = false),
                            param("label", "12 dosya", string = false),
                        ),
                    ),
                ).calls
                .single()
                .args
        assertEquals(25, args.get("limit"))
        assertEquals(true, args.get("recursive"))
        assertEquals("kt", args.getJSONObject("filters").getString("ext"))
        assertEquals(2, args.getJSONArray("tags").length())
        assertEquals("12 dosya", args.getString("label"))
    }

    @Test
    fun stringParameterKeepsValueAsIs() {
        val out = DsmlToolCalls.extract(wrap(invoke("run_shell", param("command", "42", string = true))))
        assertEquals("42", out.calls.single().args.getString("command"))
    }

    @Test
    fun truncatedBlockIsIgnored() {
        val complete = invoke("run_shell", param("command", "pwd"))
        val truncated = "<${bar}DSML${bar}invoke name=\"run_shell\"><${bar}DSML${bar}parameter name=\"command\" string=\"true\">rm -rf"
        val out = DsmlToolCalls.extract("Başlıyorum.\n$complete\n$truncated")
        assertEquals(1, out.calls.size)
        assertEquals("pwd", out.calls[0].args.getString("command"))
        assertTrue(out.text.contains("rm -rf"))
    }

    @Test
    fun onlyTruncatedBlocksLeaveTextUnchanged() {
        val text = "<${bar}DSML${bar}invoke name=\"run_shell\"><${bar}DSML${bar}parameter name=\"command\" string=\"true\">ls"
        val out = DsmlToolCalls.extract(text)
        assertTrue(out.calls.isEmpty())
        assertEquals(text, out.text)
    }

    @Test
    fun plainTextWithoutDsmlIsUntouched() {
        val out = DsmlToolCalls.extract("Sadece düz metin.")
        assertTrue(out.calls.isEmpty())
        assertEquals("Sadece düz metin.", out.text)
    }

    @Test
    fun stripMarkupDropsReasoningThinkAndDsml() {
        val raw =
            "<reasoning>iç düşünce</reasoning>\n<think>bir daha</think>\nDüzeltme yapıldı.\n" +
                invoke("run_shell", param("command", "ls")) + "\n<${bar}DSML${bar}function_calls>"
        assertEquals("Düzeltme yapıldı.", DsmlToolCalls.stripMarkup(raw).trim())
    }

    @Test
    fun stripMarkupRemovesLeftoverOpeningTag() {
        assertEquals("açık kaldı Sonuç.", DsmlToolCalls.stripMarkup("<reasoning>açık kaldı Sonuç.").trim())
    }

    @Test
    fun whatWasDoneSummaryDropsReasoningAndDsmlMarkup() {
        val workerSummary =
            "<reasoning>önce planladım</reasoning>\n<think>düşünce</think>\n" +
                "Ayrıştırıcı düzeltildi.\n" +
                "<${bar}DSML${bar}function_calls>\n" +
                "<${bar}DSML${bar}invoke name=\"run_shell\"><${bar}DSML${bar}parameter name=\"command\" string=\"true\">ls</${bar}DSML${bar}parameter></${bar}DSML${bar}invoke>"
        val summary =
            VpsWheelJobRunner.buildWhatWasDone(
                workerSummary = workerSummary,
                touchedFiles = emptyList(),
                gradleSummary = "",
                prUrl = null,
            )
        assertTrue(summary.startsWith("## Ne Yapıldı\nAyrıştırıcı düzeltildi."))
        assertFalse(summary.contains("reasoning"))
        assertFalse(summary.contains("think"))
        assertFalse(summary.contains("DSML"))
        assertFalse(summary.contains("önce planladım"))
    }
}
