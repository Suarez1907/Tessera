package com.suarez.coder.bots

import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure routing plan for a coding bot's persistent :vps-runner job.
 * ResearcherBot (`readOnly=true`) never receives a write job. `allowAutoMerge` stays false.
 */
object BotVpsJobPlanner {
    const val MAX_HINT_FILES = 12

    data class Plan(
        val useVps: Boolean,
        val fallbackReason: String?,
        val request: PersistentVpsRunnerClient.CreateJobRequest?,
        val branch: String,
    )

    fun branchFor(
        profile: BotProfile,
        mission: BotMission,
    ): String {
        val safe = profile.sanitized()
        val existing = mission.branchName.trim()
        if (existing.isNotBlank() &&
            !existing.equals("main", ignoreCase = true) &&
            !existing.equals("master", ignoreCase = true)
        ) {
            return existing
        }
        val slug =
            mission.userIdea
                .lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(36)
                .ifBlank { mission.missionId.take(12) }
        return safe.branchPrefix + slug
    }

    fun plan(
        profile: BotProfile,
        mission: BotMission,
        vpsUrl: String,
        baseBranch: String,
        worker: PersistentVpsRunnerClient.ModelBindingPayload?,
        architect: PersistentVpsRunnerClient.ModelBindingPayload?,
        critic: PersistentVpsRunnerClient.ModelBindingPayload? = null,
        npuHints: JSONObject? = null,
        lessons: List<String> = emptyList(),
        freeTierMode: Boolean = false,
        freeTierPool: List<PersistentVpsRunnerClient.FreePoolEndpointPayload> = emptyList(),
    ): Plan {
        val safe = profile.sanitized()
        val branch = branchFor(safe, mission)
        if (safe.readOnly || safe.id == ResearcherBotProfile.BOT_ID) {
            return Plan(
                useVps = false,
                fallbackReason = null,
                request = null,
                branch = branch,
            )
        }
        if (!safe.preferVpsPersistent) {
            return Plan(false, null, null, branch)
        }
        if (vpsUrl.isBlank()) {
            return Plan(
                useVps = false,
                fallbackReason = "VPS kalıcı motoru seçili ancak sandboxUrl boş; yerel GitHub API ajan döngüsüne düşüldü.",
                request = null,
                branch = branch,
            )
        }
        val repo = mission.repo.ifBlank { safe.defaultRepo }.trim()
        if (repo.isBlank()) {
            return Plan(
                useVps = false,
                fallbackReason = "VPS kalıcı motoru için repo yok; yerel GitHub API ajan döngüsüne düşüldü.",
                request = null,
                branch = branch,
            )
        }
        // The VPS runner opens draft PRs only against `main` (a runner red line). Repositories whose default branch
        // is something else (master, develop, trunk) use the local GitHub API loop, which supports any base.
        if (baseBranch.trim() != "main") {
            return Plan(
                useVps = false,
                fallbackReason = "VPS kodlama işi yalnızca main tabanlı repolarda çalışır (taban: ${baseBranch.trim().ifBlank { "yok" }}); yerel GitHub API ajan döngüsü kullanılıyor.",
                request = null,
                branch = branch,
            )
        }
        val hints = attachLessons(npuHints, lessons)
        val bindings =
            buildList {
                worker?.let { add(it.copy(role = it.role.ifBlank { "implementer" })) }
                architect?.let { add(it.copy(role = "architect", locked = true)) }
                // Preserve the user's resolved Verifier/Critic model and its lock bit unchanged.
                critic?.let { add(it.copy(role = "critic")) }
            }
        val lockedArchitect = architect?.model?.trim().orEmpty()
        val request =
            PersistentVpsRunnerClient.CreateJobRequest(
                repo = repo,
                baseBranch = baseBranch.trim(),
                prompt = mission.userIdea,
                modelBindings = bindings,
                redLines =
                    PersistentVpsRunnerClient.RedLines(
                        allowAutoMerge = false,
                        blockMain = true,
                        lockedArchitectModel = lockedArchitect,
                    ),
                npuSemanticHints = hints,
                newBranch = branch,
                maxWorkerTurns = safe.maxWorkerTurns,
                autoRebase = safe.autoRebase,
                waitForCi = safe.waitForCi,
                maxCiRepairCycles = safe.maxCiRepairCycles,
                maxBudgetUsd = if (safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else safe.maxBudgetUsd,
                branchPrefix = safe.branchPrefix,
                freeTierMode = freeTierMode,
                freeTierPool = if (freeTierMode) freeTierPool else emptyList(),
            )
        return Plan(useVps = true, fallbackReason = null, request = request, branch = branch)
    }

    /** Keeps at most [MAX_HINT_FILES] paths, highest score first, without dropping earlier unique paths. */
    fun mergeHintFiles(
        paths: List<Pair<String, Double>>,
        limit: Int = MAX_HINT_FILES,
    ): List<Pair<String, Double>> {
        val out = LinkedHashMap<String, Double>()
        for ((path, score) in paths) {
            val clean = path.trim()
            if (clean.isBlank()) continue
            val prev = out[clean]
            if (prev == null || score > prev) out[clean] = score
            if (out.size >= limit) break
        }
        return out.entries.map { it.key to it.value }
    }

    fun hintsJson(
        files: List<Pair<String, Double>>,
        semanticCapsule: String,
        lessons: List<String> = emptyList(),
        npuBackend: String = "EmbeddingGemma 2",
        latencyMs: Long = 0L,
    ): JSONObject? {
        val mergedFiles = mergeHintFiles(files)
        val capsule =
            buildString {
                if (semanticCapsule.isNotBlank()) append(semanticCapsule.trim())
                val cleanLessons =
                    lessons
                        .map { it.trim() }
                        .filter { it.isNotBlank() }
                        .distinct()
                        .take(8)
                if (cleanLessons.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append("Önceki düzeltme dersleri:\n")
                    cleanLessons.forEach { append("- ").append(it.take(180)).append('\n') }
                }
            }.trim().take(2_500)
        if (mergedFiles.isEmpty() && capsule.isBlank()) return null
        return JSONObject()
            .put(
                "topFiles",
                JSONArray().apply {
                    mergedFiles.forEach { (path, score) ->
                        put(JSONObject().put("path", path).put("score", score).put("matchedLineRanges", JSONArray()))
                    }
                },
            ).put("semanticCapsule", capsule)
            .put("npuBackend", npuBackend)
            .put("latencyMs", latencyMs.coerceAtLeast(0L))
    }

    fun attachLessons(
        hints: JSONObject?,
        lessons: List<String>,
    ): JSONObject? {
        val clean =
            lessons
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(8)
        if (hints == null && clean.isEmpty()) return null
        val obj = if (hints == null) JSONObject() else JSONObject(hints.toString())
        if (clean.isNotEmpty()) {
            val existing = obj.optString("semanticCapsule").trim()
            val block = clean.joinToString("\n") { "- ${it.take(180)}" }
            val merged =
                listOf(existing, "Önceki düzeltme dersleri:\n$block")
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                    .take(2_500)
            obj.put("semanticCapsule", merged)
        }
        val files = obj.optJSONArray("topFiles")
        if (files != null && files.length() > MAX_HINT_FILES) {
            val trimmed = JSONArray()
            for (i in 0 until MAX_HINT_FILES) trimmed.put(files.get(i))
            obj.put("topFiles", trimmed)
        }
        if ((obj.optJSONArray("topFiles")?.length() ?: 0) == 0 && obj.optString("semanticCapsule").isBlank()) {
            return null
        }
        return obj
    }

    /** One or two short repo lessons pulled from a finished VPS summary. */
    fun extractLessons(
        summary: String,
        limit: Int = 2,
    ): List<String> {
        val lines =
            summary
                .lineSequence()
                .map { it.trim().trimStart('-', '*', '•').trim() }
                .filter { it.length in 12..180 }
                .filterNot { it.startsWith("Wheel v4") || it.startsWith("allowAutoMerge") || it.startsWith("{") }
                .distinct()
                .take(limit)
                .toList()
        return lines.map { line ->
            val body = line.take(160)
            if (body.startsWith("Repo dersi:")) body else "Repo dersi: $body"
        }
    }
}
