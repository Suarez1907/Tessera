package com.suarez.coder.ui

import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.EvolutionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Cost dashboard reads: ledger totals, daily history, golden-eval scorecard and provider balances. No writes. */
class CostController(
    private val settings: Settings,
    private val ledger: () -> Ledger,
    private val evoStore: () -> EvolutionStore,
) {
    suspend fun finOpsSummary(): com.suarez.coder.cost.FinOpsReport.Summary =
        withContext(Dispatchers.IO) {
            com.suarez.coder.cost.FinOpsReport
                .summarize(evoStore().traces())
        }

    /** Altın değerlendirme + Cost-to-Green karnesi: son oturumları önceki yarısıyla kıyaslar ($0 yerel). */
    suspend fun goldenEvalScorecard(): String =
        withContext(Dispatchers.IO) {
            val all = evoStore().traces()
            if (all.size < 2) {
                val single =
                    com.suarez.coder.evolution.GoldenEvalHarness
                        .evaluateSuite("güncel", all)
                return@withContext "Altın Değerlendirme: ${single.passed}/${single.total} başarılı, " +
                    "ort. Cost-to-Green=$${String.format(java.util.Locale.US, "%.4f", single.avgCostToGreenUsd)}"
            }
            val mid = all.size / 2
            com.suarez.coder.evolution.GoldenEvalHarness
                .compareSuites("önceki-$mid", all.take(mid), "son-${all.size - mid}", all.drop(mid))
                .formatScorecard()
        }

    /** OpenRouter / DeepSeek canlı kredi bakiyesi + diğerleri için yerel defter kullanımı (5dk TTL önbellekli). */
    suspend fun providerBalances(forceRefresh: Boolean = false): List<com.suarez.coder.cost.ProviderBalanceClient.BalanceInfo> {
            val entries = withContext(Dispatchers.IO) { ledger().readAll() }
            val byProv =
                entries.groupBy { e ->
                    val m = e.model.lowercase()
                    when {
                        m.startsWith("gemini/") || (m.contains("gemini") && !m.contains("/")) -> com.suarez.coder.data.Provider.GEMINI

                        m.startsWith("deepseek/") || (m.contains("deepseek") && !m.contains("/")) -> com.suarez.coder.data.Provider.DEEPSEEK

                        m.startsWith("anthropic/") || m.startsWith("claude") -> com.suarez.coder.data.Provider.ANTHROPIC

                        m.startsWith("qwen/") || m.startsWith("qwen") -> com.suarez.coder.data.Provider.QWEN

                        m.startsWith("nvidia_nim/") ||
                            (
                                settings.nvidiaNimKey.isNotBlank() &&
                                    (m.startsWith("nvidia/") || m.startsWith("meta/") || m.startsWith("deepseek-ai/"))
                            ) -> com.suarez.coder.data.Provider.NVIDIA_NIM

                        m.startsWith("amd_tokenlab/") || m.startsWith("amd-tokenlab/") || m.startsWith("tokenlab/") -> com.suarez.coder.data.Provider.AMD_TOKENLAB

                        m.startsWith("aws_bedrock/") || m.startsWith("bedrock/") -> com.suarez.coder.data.Provider.AWS_BEDROCK

                        m.startsWith("azure_ai/") || m.startsWith("azure/") -> com.suarez.coder.data.Provider.AZURE_AI

                        else -> com.suarez.coder.data.Provider.OPENROUTER
                    }
                }
            val list =
                com.suarez.coder.data.Provider.entries.map { p ->
                    val spent = byProv[p]?.sumOf { it.usd } ?: 0.0
                    com.suarez.coder.cost.ProviderBalanceClient.fetchBalance(
                        provider = p,
                        apiKey = settings.keyFor(p),
                        localSpentUsd = spent,
                        forceRefresh = forceRefresh,
                    )
                }
            return list
    }


    suspend fun costBreakdown(): CostBreakdown =
        withContext(Dispatchers.IO) {
            // Evolution runs bill outside the chat; they appear as their own role.
            val evo =
                evoStore().log().filter { it.costUsd > 0 }.map {
                    com.suarez.coder.cost
                        .LedgerEntry(it.at, "evolution", "(öz-gelişim)", "evolution", com.suarez.coder.evolution.EvolutionModel.refOf(settings).model, 0, 0, 0, it.costUsd)
                }
            Ledger.aggregate(ledger().readAll() + evo)
        }


    suspend fun dailyFinOpsHistory(days: Int = 7): List<ChatViewModel.DailyFinOpsPoint> =
        withContext(Dispatchers.IO) {
            val safeDays = days.coerceIn(1, 30)
            val entries =
                ledger().readAll() +
                    evoStore().log().filter { it.costUsd > 0 }.map {
                        LedgerEntry(it.at, "evolution", "(öz-gelişim)", "evolution", com.suarez.coder.evolution.EvolutionModel.refOf(settings).model, 0, 0, 0, it.costUsd)
                    }
            val cal =
                java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
            val dayLabels = arrayOf("Paz", "Pzt", "Sal", "Çar", "Per", "Cum", "Cmt")
            val buckets = ArrayList<Triple<Long, Long, String>>(safeDays)
            cal.add(java.util.Calendar.DAY_OF_YEAR, -(safeDays - 1))
            repeat(safeDays) {
                val start = cal.timeInMillis
                val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1
                val label = dayLabels[dow.coerceIn(0, 6)]
                cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                val end = cal.timeInMillis
                buckets += Triple(start, end, label)
            }
            buckets.map { (start, end, label) ->
                val dayEntries = entries.filter { it.at in start until end }
                val usd = dayEntries.sumOf { it.usd }
                val calls = dayEntries.filter { it.role != "cache" && it.role != "decision" }
                val totalInput = calls.sumOf { it.input }
                val hit = if (totalInput > 0L) (calls.sumOf { it.cached }.toFloat() / totalInput.toFloat()).coerceIn(0f, 1f) else 0f
                ChatViewModel.DailyFinOpsPoint(dayLabel = label, costUsd = usd, cacheHitRate = hit)
            }
        }
}
