package com.suarez.coder.bots

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Grok Bot: Yaşayan Playbook deposu (`playbook.md`).
 * Her bot için `Dispatchers.IO` üzerinde saklanan, kullanıcı tarafından görüp düzenlenebilen
 * kısa bir `playbook.md` tutar; başarılı görev sonlarında en fazla 1-2 yeni tekrar kullanılabilir
 * adım ekler (kapasite tavanlı).
 */
class BotPlaybookStore(private val rootDir: File) {

    fun fileFor(botId: String): File {
        val safeId = botId.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "default" }
        return File(File(rootDir, safeId), PLAYBOOK_FILENAME)
    }

    @Synchronized
    fun readSync(botId: String, botName: String = botId): String {
        val f = fileFor(botId)
        if (!f.exists() || f.length() == 0L) {
            val seed = defaultPlaybook(botName)
            writeSync(botId, seed)
            return seed
        }
        return runCatching { f.readText() }.getOrElse { defaultPlaybook(botName) }
    }

    suspend fun read(botId: String, botName: String = botId): String = withContext(Dispatchers.IO) {
        readSync(botId, botName)
    }

    @Synchronized
    fun writeSync(botId: String, markdown: String): String {
        val f = fileFor(botId)
        f.parentFile?.mkdirs()
        val bounded = markdown.trim().take(MAX_PLAYBOOK_CHARS) + "\n"
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.writeText(bounded)
        if (!tmp.renameTo(f)) {
            f.writeText(bounded)
            tmp.delete()
        }
        return bounded
    }

    suspend fun write(botId: String, markdown: String): String = withContext(Dispatchers.IO) {
        writeSync(botId, markdown)
    }

    @Synchronized
    fun resetSync(botId: String, botName: String = botId): String =
        writeSync(botId, defaultPlaybook(botName))

    suspend fun reset(botId: String, botName: String = botId): String = withContext(Dispatchers.IO) {
        resetSync(botId, botName)
    }

    /**
     * Başarılı görev sonundan tekrar kullanılabilir en fazla 1-2 yeni adım önerip kapasite
     * tavanı içinde playbook'a ekler.
     */
    @Synchronized
    fun proposeAndAppendStepsSync(
        botId: String,
        botName: String,
        candidateSteps: List<String>,
        maxSteps: Int = MAX_LEARNED_STEPS,
    ): List<String> {
        val cleanCandidates = candidateSteps
            .map { it.trim().removePrefix("-").removePrefix("*").trim() }
            .filter { it.length >= 6 }
            .distinctBy { it.lowercase() }
            .take(MAX_NEW_STEPS_PER_MISSION)
        if (cleanCandidates.isEmpty()) return emptyList()

        val current = readSync(botId, botName)
        val lines = current.lines().toMutableList()
        val existingLower = lines.map { it.trim().lowercase() }.toSet()

        val added = cleanCandidates.filter { step ->
            val bullet = "- $step".lowercase()
            bullet !in existingLower && step.lowercase() !in existingLower
        }
        if (added.isEmpty()) return emptyList()

        val sectionIdx = lines.indexOfFirst { it.trim().equals(LEARNED_SECTION_HEADER, ignoreCase = true) }
        val existingSteps = if (sectionIdx >= 0) {
            lines.drop(sectionIdx + 1).filter { it.trim().startsWith("- ") }.toMutableList()
        } else {
            mutableListOf()
        }
        added.forEach { existingSteps.add("- $it") }
        val cappedSteps = existingSteps.takeLast(maxSteps.coerceIn(1, MAX_LEARNED_STEPS))

        val headerPart = if (sectionIdx >= 0) {
            lines.take(sectionIdx + 1)
        } else {
            lines + listOf("", LEARNED_SECTION_HEADER)
        }
        val rebuilt = (headerPart + cappedSteps).joinToString("\n")
        writeSync(botId, enforceCharCap(rebuilt))
        return added
    }

    suspend fun proposeAndAppendSteps(
        botId: String,
        botName: String,
        candidateSteps: List<String>,
        maxSteps: Int = MAX_LEARNED_STEPS,
        repoKey: String = "global",
        multimodal: com.suarez.coder.memory.MultimodalSemanticMemory? = com.suarez.coder.memory.MemoryRuntime.multimodal(),
    ): List<String> = withContext(Dispatchers.IO) {
        val added = proposeAndAppendStepsSync(botId, botName, candidateSteps, maxSteps)
        if (added.isNotEmpty() && multimodal != null) {
            runCatching {
                multimodal.upsertText(
                    id = "playbook-$botId-${System.currentTimeMillis()}",
                    repoKey = repoKey,
                    modality = com.suarez.coder.memory.MultimodalSemanticMemory.Modality.PLAYBOOK,
                    title = "Playbook ($botName)",
                    summary = added.joinToString("; "),
                    relatedFiles = listOf("bots/$botId/playbook.md"),
                    tags = listOf("playbook", botId),
                )
            }
        }
        added
    }

    /** Görev çıktısından otomatik 1-2 kısa tekrar kullanılabilir playbook adımı çıkarır. */
    fun extractReusableSteps(mission: BotMission, report: BotMissionReport): List<String> {
        val candidates = LinkedHashSet<String>()
        report.learnedFacts.forEach { fact ->
            if (fact.isNotBlank()) candidates += fact.trim().take(140)
        }
        if (candidates.size < MAX_NEW_STEPS_PER_MISSION && report.testResult.isNotBlank()) {
            candidates += "Doğrulama (${mission.branchName.ifBlank { "dal" }}): ${report.testResult.take(100)}"
        }
        if (candidates.isEmpty() && report.summary.isNotBlank()) {
            val firstSentence = report.summary.lineSequence().firstOrNull { it.isNotBlank() }?.take(120).orEmpty()
            if (firstSentence.isNotBlank()) candidates += firstSentence
        }
        return candidates.take(MAX_NEW_STEPS_PER_MISSION)
    }

    private fun enforceCharCap(text: String): String {
        if (text.length <= MAX_PLAYBOOK_CHARS) return text
        val lines = text.lines().toMutableList()
        val sectionIdx = lines.indexOfFirst { it.trim().equals(LEARNED_SECTION_HEADER, ignoreCase = true) }
        if (sectionIdx >= 0) {
            while (lines.joinToString("\n").length > MAX_PLAYBOOK_CHARS && lines.size > sectionIdx + 2) {
                lines.removeAt(sectionIdx + 1)
            }
        }
        return lines.joinToString("\n").take(MAX_PLAYBOOK_CHARS)
    }

    companion object {
        const val PLAYBOOK_FILENAME = "playbook.md"
        const val LEARNED_SECTION_HEADER = "## Öğrenilen Adımlar"
        const val MAX_NEW_STEPS_PER_MISSION = 2
        const val MAX_LEARNED_STEPS = 12
        const val MAX_PLAYBOOK_CHARS = 3_500

        fun defaultPlaybook(botName: String): String = buildString {
            appendLine("# $botName Playbook")
            appendLine()
            appendLine("## Çekirdek Kurallar")
            appendLine("- Değişiklik öncesi hedef dosyaları oku; kilitli Mimar ve auto-merge kurallarına uy.")
            appendLine("- Küçük, doğrulanabilir adımlarla ilerle ve test çıktısını raporla.")
            appendLine()
            appendLine(LEARNED_SECTION_HEADER)
        }
    }
}
