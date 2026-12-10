package com.suarez.coder.vps

import com.suarez.coder.llm.Usage
import com.suarez.coder.wheel.WheelRing
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Teslim raporu telemetrisi: `(role, model)` kümülatif sayaç, Türkçe kırılım
 * biçimlendirici, `modelBreakdown` JSONArray serileştirmesi ve `whatWasDone` özeti.
 */
class VpsWheelDeliveryReportTest {
    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(role = role, provider = "test", model = model, baseUrl = "https://example.invalid/v1", apiKey = "k")

    @Test
    fun perModelAggregationMergesSameRoleAndModelAndKeepsOthersSeparate() {
        val telemetry = VpsWheelJobRunner.JobTelemetry()
        val architect = binding("architect", "Kimi-K3.1-Pro")
        val implementer = binding("implementer", "muse-ember-1.1")
        val otherImplementer = binding("implementer", "other-model")

        telemetry.record(
            WheelRing.INNER_STRATEGY,
            architect,
            Usage(input = 20_000, output = 1_000, cached = 13_000),
            roleOverride = "architect",
        )
        telemetry.record(
            WheelRing.INNER_STRATEGY,
            architect,
            Usage(input = 22_100, output = 2_400, cached = 14_000),
            roleOverride = "architect",
        )
        telemetry.record(
            WheelRing.OUTER_PARALLEL_WORKERS,
            implementer,
            Usage(input = 1_580_000, output = 59_500, cached = 1_232_400),
            roleOverride = "implementer",
        )
        telemetry.record(
            WheelRing.OUTER_PARALLEL_WORKERS,
            otherImplementer,
            Usage(input = 5_000, output = 500, cached = 0),
            roleOverride = "implementer",
        )

        val snapshot = telemetry.modelBreakdownSnapshot()
        assertEquals(3, snapshot.size)

        val arch = snapshot.first { it.role == "architect" }
        assertEquals(2, arch.calls)
        assertEquals(42_100L, arch.inputTokens)
        assertEquals(27_000L, arch.cachedTokens)
        assertEquals(3_400L, arch.outputTokens)
        assertEquals(64, arch.cachePct)

        val impl = snapshot.first { it.model == "muse-ember-1.1" }
        assertEquals(1, impl.calls)
        assertEquals(1_580_000L, impl.inputTokens)
        assertEquals(78, impl.cachePct)

        val other = snapshot.first { it.model == "other-model" }
        assertEquals(0, other.cachePct)
    }

    @Test
    fun formattedTurkishBreakdownIsDeterministicAndHumanReadable() {
        val entries =
            listOf(
                VpsWheelJobRunner.ModelUsageEntry(
                    role = "implementer",
                    model = "muse-ember-1.1",
                    calls = 69,
                    inputTokens = 1_580_000,
                    cachedTokens = 1_232_400,
                    outputTokens = 59_500,
                    estimatedUsd = 1.52,
                ),
                VpsWheelJobRunner.ModelUsageEntry(
                    role = "architect",
                    model = "Kimi-K3.1-Pro",
                    calls = 3,
                    inputTokens = 42_100,
                    cachedTokens = 27_300,
                    outputTokens = 3_400,
                    estimatedUsd = 0.12,
                ),
            )
        val text = VpsWheelJobRunner.formatModelUsageBreakdown(entries)
        val lines = text.lines()
        assertEquals(2, lines.size)
        // Rol adına göre deterministik sıralama: architect önce gelir.
        assertTrue(lines[0].startsWith("- Mimar · Kimi-K3.1-Pro: 3 çağrı"))
        assertTrue(lines[0].contains("42.1k→3.4k token"))
        assertTrue(lines[0].contains("(önbellek %64)"))
        assertTrue(lines[0].contains("$0.12"))
        assertTrue(lines[1].startsWith("- Uygulayıcı · muse-ember-1.1: 69 çağrı"))
        assertTrue(lines[1].contains("1.58M→59.5k token"))
        assertTrue(lines[1].contains("(önbellek %78)"))
        assertTrue(lines[1].contains("$1.52"))
    }

    @Test
    fun zeroInputTokensYieldsZeroCachePercent() {
        val entry =
            VpsWheelJobRunner.ModelUsageEntry(
                role = "planner",
                model = "m",
                calls = 1,
                inputTokens = 0,
                cachedTokens = 0,
                outputTokens = 10,
                estimatedUsd = 0.0,
            )
        assertEquals(0, entry.cachePct)
        val text = VpsWheelJobRunner.formatModelUsageBreakdown(listOf(entry))
        assertTrue(text.contains("(önbellek %0)"))
        assertTrue(text.contains("Planlayıcı"))
    }

    @Test
    fun modelBreakdownJsonSerializesAllFields() {
        val entry =
            VpsWheelJobRunner.ModelUsageEntry(
                role = "architect",
                model = "Kimi-K3.1-Pro",
                calls = 3,
                inputTokens = 42_100,
                cachedTokens = 27_300,
                outputTokens = 3_400,
                estimatedUsd = 0.12,
            )
        val json = entry.toJson()
        assertEquals("architect", json.getString("role"))
        assertEquals("Kimi-K3.1-Pro", json.getString("model"))
        assertEquals(3, json.getInt("calls"))
        assertEquals(42_100L, json.getLong("inputTokens"))
        assertEquals(27_300L, json.getLong("cachedTokens"))
        assertEquals(3_400L, json.getLong("outputTokens"))
        assertEquals(64, json.getInt("cachePct"))
        assertEquals(0.12, json.getDouble("estimatedUsd"), 1e-9)
        // JSONObject üzerinden de okunabilir olmalı.
        val reparsed = JSONObject(json.toString())
        assertEquals("architect", reparsed.getString("role"))
    }

    @Test
    fun whatWasDoneContainsSummaryFilesGradleAndPr() {
        val text =
            VpsWheelJobRunner.buildWhatWasDone(
                workerSummary = "Rapor kartı güncellendi ve testler eklendi.",
                touchedFiles =
                    listOf(
                        "app/src/main/java/com/suarez/coder/ui/ChatScreen.kt",
                        "app/src/test/java/com/suarez/coder/ui/VpsWheelTelemetryTest.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt",
                    ),
                newFiles = listOf("app/src/test/java/com/suarez/coder/ui/VpsWheelTelemetryTest.kt"),
                gradleSummary = "Gradle doğrulaması geçti · testDebugUnitTest · exit=0",
                prUrl = "https://github.com/Suarez1907/Tessera/pull/99",
            )
        assertTrue(text.startsWith("## Ne Yapıldı"))
        assertTrue(text.contains("Rapor kartı güncellendi"))
        assertTrue(text.contains("Güncellenen kaynak dosyaları"))
        assertTrue(text.contains("Yeni eklenen test dosyaları"))
        assertTrue(text.contains("Gradle doğrulaması geçti"))
        assertTrue(text.contains("https://github.com/Suarez1907/Tessera/pull/99"))
    }

    @Test
    fun whatWasDoneFallsBackCleanlyWhenNoSummaryOrFiles() {
        val text =
            VpsWheelJobRunner.buildWhatWasDone(
                workerSummary = "   ",
                touchedFiles = emptyList(),
                gradleSummary = "",
                prUrl = null,
            )
        assertTrue(text.startsWith("## Ne Yapıldı"))
        assertTrue(text.contains("dosyaya dokunulmadı"))
    }

    @Test
    fun elapsedTurkishFormatting() {
        assertEquals("36dk 38sn", VpsWheelJobRunner.formatElapsedTurkish(2_198_000L))
        assertEquals("45sn", VpsWheelJobRunner.formatElapsedTurkish(45_000L))
        assertEquals("1sa 5dk", VpsWheelJobRunner.formatElapsedTurkish(3_900_000L))
        assertEquals("0sn", VpsWheelJobRunner.formatElapsedTurkish(0L))
    }
}
