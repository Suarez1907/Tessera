package com.suarez.coder.vps.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptfooEvalExporterTest {
    @Test
    fun `exports valid yaml structure with description providers and tests`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "Tessera eval suite",
                providers = listOf(ProviderSpec(id = "openai:gpt-4o", label = "GPT-4o")),
                cases =
                    listOf(
                        EvalTaskCase(
                            id = "case-1",
                            prompt = "Hello world",
                            expectedSubstrings = listOf("hello"),
                        ),
                    ),
            )
        assertTrue(yaml.contains("description: \"Tessera eval suite\""))
        assertTrue(yaml.contains("providers:"))
        assertTrue(yaml.contains("- id: \"openai:gpt-4o\""))
        assertTrue(yaml.contains("label: \"GPT-4o\""))
        assertTrue(yaml.contains("tests:"))
        assertTrue(yaml.contains("vars:"))
        assertTrue(yaml.contains("prompt: \"Hello world\""))
        assertTrue(yaml.contains("assert:"))
        assertTrue(yaml.contains("type: icontains"))
        assertTrue(yaml.contains("value: \"hello\""))
    }

    @Test
    fun `escapes quotes newlines and colons in strings`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "line1\nline2: \"quoted\"",
                providers = listOf(ProviderSpec(id = "p", label = "a: b")),
                cases =
                    listOf(
                        EvalTaskCase(
                            id = "c",
                            prompt = "say \"hi\"\nthen: go",
                            expectedSubstrings = listOf("a: b"),
                        ),
                    ),
            )
        assertTrue(yaml.contains("line1\\nline2: \\\"quoted\\\""))
        assertTrue(yaml.contains("label: \"a: b\""))
        assertTrue(yaml.contains("prompt: \"say \\\"hi\\\"\\nthen: go\""))
        assertTrue(yaml.contains("value: \"a: b\""))
        // No raw newline inside a quoted scalar line.
        for (line in yaml.lines()) {
            val idx = line.indexOf("prompt:")
            if (idx >= 0) {
                val scalar = line.substringAfter("prompt: ")
                assertTrue(scalar.endsWith("\""))
            }
        }
    }

    @Test
    fun `emits latency and cost assertions when limits set`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "limits",
                providers = listOf(ProviderSpec(id = "p", label = "P")),
                cases =
                    listOf(
                        EvalTaskCase(
                            id = "c",
                            prompt = "p",
                            maxLatencyMs = 1500,
                            maxCostUsd = 0.02,
                        ),
                    ),
            )
        assertTrue(yaml.contains("type: latency"))
        assertTrue(yaml.contains("threshold: 1500"))
        assertTrue(yaml.contains("type: cost"))
        assertTrue(yaml.contains("threshold: 0.02"))
    }

    @Test
    fun `omits latency and cost assertions when limits null`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "no limits",
                providers = listOf(ProviderSpec(id = "p", label = "P")),
                cases = listOf(EvalTaskCase(id = "c", prompt = "p")),
            )
        assertFalse(yaml.contains("type: latency"))
        assertFalse(yaml.contains("type: cost"))
        assertTrue(yaml.contains("assert: []"))
    }

    @Test
    fun `handles empty case list gracefully`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "empty",
                providers = listOf(ProviderSpec(id = "p", label = "P")),
                cases = emptyList(),
            )
        assertTrue(yaml.contains("tests:\n  []"))
        assertTrue(yaml.contains("description: \"empty\""))
    }

    @Test
    fun `handles empty provider list gracefully`() {
        val yaml =
            PromptfooEvalExporter.exportYaml(
                description = "no providers",
                providers = emptyList(),
                cases = emptyList(),
            )
        assertTrue(yaml.contains("providers:\n  []"))
        assertTrue(yaml.contains("tests:\n  []"))
    }
}
