package com.suarez.coder.ui

import com.suarez.coder.data.ProjectProfile

// ---- Project profiles ----

fun ChatViewModel.activateProfile(id: String) {
    settings.activateProfile(id)
    // Yeni profil/repo: eski projeden kalan dal/commit referansı taşınamaz.
    settings.contextRef = ""
    val target = currentDefaultTarget().copy()
    setSessionTarget(currentSessionId, target)
    if (runs[currentSessionId] == null) configureAgentTarget(agent, target)
    afterProfileChange()
}

/**
 * Repo + dal seçimi (ProfileSheet): eşleşen profil varsa dalı güncellenir, yoksa yeni profil
 * oluşturulur; profil etkinleştirilir ve eski projeden kalan `contextRef` mutlaka sıfırlanır.
 */
fun ChatViewModel.selectRepoAndBranch(
    repo: String,
    branch: String,
) {
    val cleanRepo = repo.trim()
    if (cleanRepo.isBlank()) return
    val cleanBranch = branch.trim()
    val existing = settings.profiles().firstOrNull { it.repo.equals(cleanRepo, ignoreCase = true) }
    val profile = existing?.copy(branch = cleanBranch) ?: ProjectProfile(repo = cleanRepo, branch = cleanBranch)
    settings.upsertProfile(profile)
    settings.contextRef = ""
    activateProfile(profile.id)
    // activateProfile sonrası da garanti: bağlam referansı boş kalmalı.
    settings.contextRef = ""
    agent.context.invalidate()
    agent.invalidateSnapshot()
    refreshSettings()
}

fun ChatViewModel.saveProfile(p: ProjectProfile) {
    settings.upsertProfile(p)
    afterProfileChange()
}

fun ChatViewModel.deleteProfile(id: String) {
    settings.deleteProfile(id)
    afterProfileChange()
}

internal fun ChatViewModel.afterProfileChange() {
    profiles = settings.profiles()
    agent.context.invalidate()
    agent.invalidateSnapshot()
    refreshSettings()
    triggerAutoNpuIndexIfNeeded()
}
