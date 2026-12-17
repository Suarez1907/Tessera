package com.suarez.coder.vps.swarm

import com.suarez.coder.swarm.SwarmDagPlan
import org.json.JSONArray
import org.json.JSONObject
import java.util.PriorityQueue

/** A branch task checked before any parallel worktree is created. */
data class SwarmBranchTask(
    val id: String,
    val branch: String,
    val dependsOn: List<String>,
    val ownedFiles: List<String>,
)

/** Deterministic pre-flight result; safe to emit directly as an SSE/report payload. */
data class SwarmAuditResult(
    val ok: Boolean,
    val executionOrder: List<String>,
    val violations: List<String>,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("ok", ok)
            .put("executionOrder", JSONArray(executionOrder))
            .put("violations", JSONArray(violations))
            .put(
                "message",
                if (ok) {
                    "Swarm DAG ön denetimi başarılı; ${executionOrder.size} görev güvenli topolojik sırada."
                } else {
                    "Swarm DAG ön denetimi başarısız; ${violations.size} ihlal nedeniyle sıralı yürütmeye dönülmeli."
                },
            )
}

/** Pure JVM auditor for branch, dependency and concurrent file-ownership safety. */
object SwarmDagAuditor {
    @JvmStatic
    fun audit(
        tasks: List<SwarmBranchTask>,
        maxBranches: Int = 3,
    ): SwarmAuditResult {
        val violations = ArrayList<String>()
        if (tasks.isEmpty()) violations += "Swarm DAG en az bir görev içermelidir."

        val normalized =
            tasks.map { task ->
                task.copy(
                    id = task.id.trim(),
                    branch = task.branch.trim(),
                    dependsOn =
                        task.dependsOn
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .distinct(),
                    ownedFiles =
                        task.ownedFiles
                            .map { SwarmDagPlan.normalizePath(it) }
                            .filter { it.isNotBlank() }
                            .distinct(),
                )
            }

        val branches = normalized.map { it.branch }.distinct()
        if (branches.size > maxBranches) {
            violations += "Dal sayısı ${branches.size}, izin verilen maxBranches=$maxBranches sınırını aşıyor."
        }

        val byId = LinkedHashMap<String, SwarmBranchTask>()
        val duplicateIds = sortedSetOf<String>()
        for (task in normalized) {
            if (task.id.isEmpty()) {
                violations += "Görev id'si boş olamaz."
                continue
            }
            if (byId.putIfAbsent(task.id, task) != null) duplicateIds += task.id
            when {
                task.branch.isEmpty() -> {
                    violations += "Görev '${task.id}' için dal adı boş olamaz."
                }

                task.branch.equals("main", ignoreCase = true) ||
                    task.branch.equals("master", ignoreCase = true) -> {
                    violations += "Görev '${task.id}' korumalı '${task.branch}' dalını kullanamaz."
                }
            }
        }
        if (duplicateIds.isNotEmpty()) {
            violations += "Yinelenen görev id'leri: ${duplicateIds.joinToString(", ")}."
        }

        val indegree = LinkedHashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        for ((id, task) in byId) {
            val knownDependencies = ArrayList<String>()
            for (dependency in task.dependsOn) {
                if (dependency !in byId) {
                    violations += "Görev '$id' bilinmeyen bağımlılığa sahip: '$dependency'."
                } else {
                    knownDependencies += dependency
                }
            }
            indegree[id] = knownDependencies.size
            for (dependency in knownDependencies) dependents.getOrPut(dependency) { ArrayList() } += id
        }

        val ready = PriorityQueue<String>()
        for ((id, degree) in indegree) if (degree == 0) ready += id
        val order = ArrayList<String>(byId.size)
        while (ready.isNotEmpty()) {
            val id = ready.remove()
            order += id
            for (dependent in dependents[id].orEmpty()) {
                val degree = (indegree[dependent] ?: 0) - 1
                indegree[dependent] = degree
                if (degree == 0) ready += dependent
            }
        }
        if (order.size != byId.size) {
            val cyclic = byId.keys.filter { it !in order }.sorted()
            violations += "Bağımlılık döngüsü tespit edildi; Kahn sıralamasında kalan görevler: ${cyclic.joinToString(", ")}."
        }

        fun dependsTransitively(
            taskId: String,
            possibleAncestorId: String,
        ): Boolean {
            val visited = HashSet<String>()
            val pending = ArrayDeque<String>()
            pending.addAll(byId[taskId]?.dependsOn.orEmpty())
            while (pending.isNotEmpty()) {
                val current = pending.removeFirst()
                if (current == possibleAncestorId) return true
                if (!visited.add(current)) continue
                pending.addAll(byId[current]?.dependsOn.orEmpty())
            }
            return false
        }

        val uniqueTasks = byId.values.toList()
        for (i in uniqueTasks.indices) {
            for (j in i + 1 until uniqueTasks.size) {
                val first = uniqueTasks[i]
                val second = uniqueTasks[j]
                val sequential =
                    dependsTransitively(first.id, second.id) || dependsTransitively(second.id, first.id)
                if (sequential) continue
                val secondFiles = second.ownedFiles.toSet()
                val conflicts = first.ownedFiles.filter { it in secondFiles }.sorted()
                for (file in conflicts) {
                    violations +=
                        "Eşzamanlı görevler '${first.id}' ve '${second.id}' aynı dosyayı sahipleniyor: '$file'."
                }
            }
        }

        val graphValid = duplicateIds.isEmpty() && order.size == byId.size && byId.size == normalized.size
        return SwarmAuditResult(
            ok = violations.isEmpty(),
            executionOrder = if (graphValid) order else emptyList(),
            violations = violations.distinct(),
        )
    }
}
