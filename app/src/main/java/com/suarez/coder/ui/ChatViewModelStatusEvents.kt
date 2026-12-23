package com.suarez.coder.ui



/**
 * VPS `swarm_plan` / `swarm_subtask` / `swarm_subtask_done` / `swarm_merge` /
 * `swarm_integrated` / `swarm_fallback` olayını canlı duruma çevirir.
 * Yalnızca subtask id / branch / status / mergedBranches / kısa özet okunur;
 * olay gövdesinin tamamı saklanmaz ya da loglanmaz.
 */
internal fun ChatViewModel.applySwarmEvent(
    kind: String,
    json: org.json.JSONObject,
) {
    val message = json.optString("message").trim()
    val summary = message.ifBlank { _swarmStatus.value.summary }
    when (kind.lowercase()) {
        "swarm_plan" -> {
            val order = json.optJSONArray("order")
            val subtasks =
                if (order != null && order.length() > 0) {
                    (0 until order.length()).map { i ->
                        SwarmSubtaskUi(
                            id = order.optString(i).trim().ifBlank { "subtask-${i + 1}" },
                            branch = "",
                            status = "planned",
                        )
                    }
                } else {
                    val count = json.optInt("subtasks", 0)
                    (1..count.coerceIn(0, 3)).map { n ->
                        SwarmSubtaskUi(id = "subtask-$n", branch = "", status = "planned")
                    }
                }
            _swarmStatus.value =
                _swarmStatus.value.copy(
                    enabled = true,
                    phase = SwarmPhase.PLANNING,
                    subtasks = subtasks,
                    mergedBranches = emptyList(),
                    summary = summary,
                )
        }

        "swarm_subtask", "swarm_subtask_done" -> {
            val id =
                json.optString("subtaskId").trim().ifBlank { json.optString("id").trim() }
            if (id.isBlank()) return
            val branch = json.optString("branch").trim()
            val status =
                json.optString("status").trim().ifBlank {
                    if (kind.equals("swarm_subtask_done", ignoreCase = true)) "done" else "running"
                }
            val current = _swarmStatus.value.subtasks
            val next =
                if (current.any { it.id == id }) {
                    current.map { if (it.id == id) SwarmSubtaskUi(id, branch.ifBlank { it.branch }, status) else it }
                } else {
                    current + SwarmSubtaskUi(id, branch, status)
                }
            _swarmStatus.value =
                _swarmStatus.value.copy(
                    enabled = true,
                    phase = SwarmPhase.RUNNING,
                    subtasks = next,
                    summary = summary,
                )
        }

        "swarm_merge" -> {
            val merged = json.optJSONArray("mergedBranches")
            val branches =
                if (merged != null && merged.length() > 0) {
                    (0 until merged.length()).mapNotNull { merged.optString(it).trim().takeIf { b -> b.isNotBlank() } }
                } else {
                    _swarmStatus.value.mergedBranches
                }
            _swarmStatus.value =
                _swarmStatus.value.copy(
                    enabled = true,
                    phase = SwarmPhase.MERGING,
                    mergedBranches = branches,
                    summary = summary,
                )
        }

        "swarm_integrated" -> {
            val merged = json.optJSONArray("mergedBranches")
            val branches =
                if (merged != null && merged.length() > 0) {
                    (0 until merged.length()).mapNotNull { merged.optString(it).trim().takeIf { b -> b.isNotBlank() } }
                } else {
                    _swarmStatus.value.mergedBranches
                }
            _swarmStatus.value =
                _swarmStatus.value.copy(
                    enabled = true,
                    phase = SwarmPhase.INTEGRATED,
                    mergedBranches = branches,
                    summary = summary,
                )
        }

        "swarm_fallback" -> {
            val reason =
                json.optString("reason").trim().ifBlank { json.optString("fallbackReason").trim() }
            _swarmStatus.value =
                _swarmStatus.value.copy(
                    enabled = true,
                    phase = SwarmPhase.FALLBACK,
                    summary = reason.ifBlank { summary },
                )
        }

        else -> {
            Unit
        }
    }
}

/**
 * VPS `free_tier` / `free_tier_rotate` olayını canlı duruma çevirir.
 * Yalnızca etiket/sağlayıcı/model/rotasyon/özet okunur; olayda anahtar alanı olsa bile yok sayılır.
 */
internal fun ChatViewModel.applyFreeTierEvent(
    kind: String,
    json: org.json.JSONObject?,
) {
    if (json == null) return
    val label = json.optString("activeLabel").ifBlank { json.optString("active") }
    val provider = json.optString("provider")
    val model = json.optString("model")
    val rotations = json.optInt("rotationCount", _freeTierPoolStatus.value.rotationCount)
    val message = json.optString("message")
    val status = json.optString("status")
    val reason = json.optString("reason")
    val summary =
        listOf(message, status, reason.takeIf { it.isNotBlank() }?.let { "neden: $it" })
            .filterNotNull()
            .filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { _freeTierPoolStatus.value.summary }
    _freeTierPoolStatus.value =
        FreeTierPoolStatus(
            enabled = true,
            activeLabel = label.ifBlank { _freeTierPoolStatus.value.activeLabel },
            activeProvider = provider.ifBlank { _freeTierPoolStatus.value.activeProvider },
            activeModel = model.ifBlank { _freeTierPoolStatus.value.activeModel },
            rotationCount =
                if (kind ==
                    "free_tier_rotate"
                ) {
                    maxOf(rotations, _freeTierPoolStatus.value.rotationCount + 1)
                } else {
                    rotations
                },
            summary = summary,
        )
}
