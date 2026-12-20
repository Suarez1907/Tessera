package com.suarez.coder.mesh

import kotlinx.coroutines.CancellationException

/**
 * 3. MicroConsultChannel (Tier-2.5 Cerrahi Mimar Danışması).
 *
 * Uygulayıcı aynı derleme/test hatasında 2. kez takıldığında tüm sohbet geçmişini değil,
 * yalnızca kompakt [HandoffPacket] + ilgili 30–50 satırlık kesiti (~600 token) kullanıcının
 * **kilitli architectModel**'ine gönderir; mimardan ~250 tokenlık kesin imza/düzeltme yönlendirmesi
 * alıp uygulamayı yine ucuz uygulayıcıya yaptırır.
 */
class MicroConsultChannel(
    private val consultLockedArchitect: suspend (lockedArchitectId: String, surgicalPrompt: String) -> ConsultResult,
) {
    data class ConsultResult(
        val resolved: Boolean,
        val guidance: String,
        val lockedArchitectId: String,
        val promptChars: Int = 0,
        val costUsd: Double = 0.0,
    )

    suspend fun requestSurgicalGuidance(
        lockedArchitectId: String,
        packet: HandoffPacket,
        relevantFiles: Map<String, String>,
        focusLineHint: Int? = null,
    ): ConsultResult {
        val prompt = buildSurgicalPrompt(packet, relevantFiles, focusLineHint)
        val res = try {
            consultLockedArchitect(lockedArchitectId, prompt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ConsultResult(
                resolved = false,
                guidance = "MicroConsult hatası: ${e.message?.take(120)}",
                lockedArchitectId = lockedArchitectId,
                promptChars = prompt.length,
            )
        }
        return res.copy(
            lockedArchitectId = lockedArchitectId,
            promptChars = prompt.length,
            guidance = res.guidance.trim().take(MAX_GUIDANCE_CHARS),
        )
    }

    internal fun buildSurgicalPrompt(
        packet: HandoffPacket,
        relevantFiles: Map<String, String>,
        focusLineHint: Int? = null,
    ): String = buildString {
        appendLine(packet.toCompactPrompt(maxChars = 1_300))
        val targetPaths = packet.targetFiles.map { it.path }.ifEmpty { relevantFiles.keys.take(2).toList() }
        for (path in targetPaths.take(2)) {
            val content = relevantFiles[path] ?: continue
            val lines = content.lines()
            val targetRange = packet.targetFiles.firstOrNull { it.path == path }
            val center = targetRange?.startLine ?: focusLineHint ?: 1
            val from = (center - 20).coerceAtLeast(1)
            val to = (center + 25).coerceAtMost(lines.size)
            appendLine("--- $path:$from-$to ---")
            for (ln in from..to) {
                appendLine("$ln| ${lines.getOrNull(ln - 1).orEmpty().take(120)}")
            }
        }
        appendLine("GÖREV: Kilitli Mimar olarak yalnızca kesin imza/satır düzeltmesini <=250 tokenla yaz; dosya uydurma.")
    }.trim().take(MAX_PROMPT_CHARS)

    companion object {
        /** ~600 token girdi tavanı (~2400 karakter). */
        const val MAX_PROMPT_CHARS = 2_400

        /** ~250 token yanıt metni tavanı (~1000 karakter); kısalık maxOutputTokens yerine prompt talimatıyla sağlanır. */
        const val MAX_GUIDANCE_CHARS = 1_000

        /** Thinking destekli modellerde düşünme tokenlarının cevabı boğmaması için minimum çıkış tavanı. */
        const val THINKING_MIN_OUTPUT_TOKENS = 8_192

        fun resolveMaxOutputTokens(modelId: String, requested: Int? = null): Int? =
            if (com.suarez.coder.llm.ModelPresetRegistry.supportsThinking(modelId)) {
                maxOf(requested ?: THINKING_MIN_OUTPUT_TOKENS, THINKING_MIN_OUTPUT_TOKENS)
            } else {
                requested
            }
    }
}
