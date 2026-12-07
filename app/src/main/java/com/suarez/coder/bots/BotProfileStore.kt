package com.suarez.coder.bots

import org.json.JSONArray
import java.io.File
import java.util.UUID

/**
 * Persistent local JSON store for autonomous bot profiles.
 * Seeds built-in specialist templates + opt-in Unified Omni-Bot (`@tessera`) on first launch
 * and enforces allowAutoMerge = false on every read/write.
 */
class BotProfileStore(private val file: File) {

    @Synchronized
    fun all(): List<BotProfile> {
        if (!file.exists() || file.length() == 0L) {
            val seeded = defaultTemplates()
            writeAll(seeded)
            return seeded
        }
        val parsed = runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { add(BotProfile.fromJson(it)) }
                }
            }
        }.getOrElse { emptyList() }
        if (parsed.isEmpty()) {
            val seeded = defaultTemplates()
            writeAll(seeded)
            return seeded
        }
        var upgraded = parsed
        var needsUpgrade = false
        if (upgraded.none { it.id == ResearcherBotProfile.BOT_ID }) {
            upgraded = upgraded + ResearcherBotProfile.create()
            needsUpgrade = true
        }
        if (upgraded.none { it.id == OmniBotProfile.BOT_ID }) {
            upgraded = upgraded + OmniBotProfile.create()
            needsUpgrade = true
        }
        if (needsUpgrade) {
            writeAll(upgraded)
        }
        return upgraded
    }

    @Synchronized
    fun get(id: String): BotProfile? = all().firstOrNull { it.id == id }

    @Synchronized
    fun findByHandle(handle: String): BotProfile? {
        val norm = BotIdentityProfile.normalizeHandle(handle)
        return all().firstOrNull { it.handle.equals(norm, ignoreCase = true) }
    }

    @Synchronized
    fun save(profile: BotProfile): BotProfile {
        val safe = profile.sanitized()
        val current = all().toMutableList()
        val idx = current.indexOfFirst { it.id == safe.id }
        if (idx >= 0) current[idx] = safe else current.add(safe)
        writeAll(current)
        return safe
    }

    @Synchronized
    fun duplicate(id: String): BotProfile? {
        val original = get(id) ?: return null
        val copy = original.copy(
            id = "bot-" + UUID.randomUUID().toString().take(8),
            name = "${original.name} (Kopya)",
            allowAutoMerge = false,
        ).sanitized()
        return save(copy)
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val current = all()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return false
        writeAll(next)
        return true
    }

    @Synchronized
    fun addMemoryFact(botId: String, text: String): BotProfile? {
        val clean = text.trim()
        if (clean.isBlank()) return get(botId)
        val bot = get(botId) ?: return null
        if (bot.persistentMemory.any { it.text.equals(clean, ignoreCase = true) }) return bot
        val updated = bot.copy(
            persistentMemory = (bot.persistentMemory + BotMemoryFact(text = clean)).takeLast(MAX_MEMORY_FACTS),
        )
        return save(updated)
    }

    @Synchronized
    fun removeMemoryFact(botId: String, factId: String): BotProfile? {
        val bot = get(botId) ?: return null
        val updated = bot.copy(persistentMemory = bot.persistentMemory.filterNot { it.id == factId })
        return save(updated)
    }

    @Synchronized
    fun clearMemory(botId: String): BotProfile? {
        val bot = get(botId) ?: return null
        return save(bot.copy(persistentMemory = emptyList()))
    }

    private fun writeAll(profiles: List<BotProfile>) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        profiles.forEach { arr.put(it.sanitized().toJson()) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(2))
            tmp.delete()
        }
    }

    companion object {
        const val MAX_MEMORY_FACTS = 30

        fun defaultTemplates(): List<BotProfile> = listOf(
            BotProfile(
                id = "template-feature-builder",
                name = "Feature Builder Bot",
                handle = "@kodcu",
                role = "Kod Geliştirici",
                roleInstruction = "Kullanıcı fikrini uçtan uca çalışan, testli ve temiz bir özelliğe dönüştür; PR aç ve CI yeşil olmadan bitirme.",
                defaultRepo = "",
                branchPrefix = "feat/",
                supervisorModelId = "",
                workerModelPolicy = WorkerModelPolicy.BALANCED,
                autonomyLevel = AutonomyLevel.AUTONOMOUS,
                maxBudgetUsd = 2.00,
                maxSupervisorTurns = 60,
                autoAskArchitect = true,
                architectEscalationFailures = 2,
                maxCiRetries = 6,
                preferVpsPersistent = true,
                enableShellTool = true,
                maxWorkerTurns = BotProfile.DEFAULT_WORKER_TURNS,
                preferredSkillCategories = setOf(SkillCategory.ANDROID_COMPOSE, SkillCategory.TESTING),
                notifyOnlyOnFinalOrPause = true,
                allowAutoMerge = false,
            ),
            BotProfile(
                id = "template-self-evo-free",
                name = "Self-Evo Free Bot",
                handle = "@evrim",
                role = "Öz-Evrim Uzmanı",
                roleInstruction = "Sıfır maliyetli modellerle öz-evrim iyileştirmeleri geliştir; evo/ dalında çalış, ProofGate'i asla atlama.",
                defaultRepo = "",
                branchPrefix = "evo/",
                supervisorModelId = "",
                workerModelPolicy = WorkerModelPolicy.FREE_ONLY,
                autonomyLevel = AutonomyLevel.AUTONOMOUS,
                maxBudgetUsd = 0.00,
                maxSupervisorTurns = 60,
                autoAskArchitect = true,
                architectEscalationFailures = 2,
                maxCiRetries = 6,
                preferVpsPersistent = true,
                enableShellTool = true,
                maxWorkerTurns = BotProfile.DEFAULT_WORKER_TURNS,
                preferredSkillCategories = setOf(SkillCategory.SELF_EVO, SkillCategory.ARCHITECTURE),
                notifyOnlyOnFinalOrPause = true,
                allowAutoMerge = false,
            ),
            BotProfile(
                id = "template-ci-bug-fixer",
                name = "CI & Bug Fixer Bot",
                handle = "@ci",
                role = "CI & Hata Çözücü",
                roleInstruction = "Kırmızı CI ve derleme/test hatalarını kök nedeninden çöz; en az kod değişikliğiyle yeşile döndür.",
                defaultRepo = "",
                branchPrefix = "bot/",
                supervisorModelId = "",
                workerModelPolicy = WorkerModelPolicy.BALANCED,
                autonomyLevel = AutonomyLevel.AUTONOMOUS,
                maxBudgetUsd = 1.00,
                maxSupervisorTurns = 10,
                autoAskArchitect = true,
                architectEscalationFailures = 2,
                maxCiRetries = 3,
                preferredSkillCategories = setOf(SkillCategory.CI_DEVOPS, SkillCategory.KOTLIN_GRADLE),
                notifyOnlyOnFinalOrPause = true,
                allowAutoMerge = false,
            ),
            BotProfile(
                id = "template-test-qa",
                name = "Test & QA Bot",
                handle = "@testci",
                role = "Test & Doğrulama",
                roleInstruction = "PR taslaklarını ve kritik yolları birim/regresyon testleriyle doğrula; kırılan kontratları raporla, asla auto-merge yapma.",
                defaultRepo = "",
                branchPrefix = "test/",
                supervisorModelId = "",
                workerModelPolicy = WorkerModelPolicy.BALANCED,
                autonomyLevel = AutonomyLevel.AUTONOMOUS,
                maxBudgetUsd = 1.00,
                maxSupervisorTurns = 12,
                autoAskArchitect = true,
                architectEscalationFailures = 2,
                maxCiRetries = 3,
                preferredSkillCategories = setOf(SkillCategory.TESTING, SkillCategory.SECURITY),
                notifyOnlyOnFinalOrPause = true,
                allowAutoMerge = false,
            ),
            ResearcherBotProfile.create(),
            OmniBotProfile.create(),
        )
    }
}
