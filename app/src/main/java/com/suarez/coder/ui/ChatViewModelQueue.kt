package com.suarez.coder.ui

import com.suarez.coder.ui.ChatViewModel.ChatDirectCommand
import androidx.lifecycle.viewModelScope
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun ChatViewModel.setAutoMergeOnGreenCi(enabled: Boolean) {
    settings.autoMergeOnGreenCi = enabled
    refreshSettings()
}

fun ChatViewModel.setAutoReleaseOnQueueEnd(enabled: Boolean) {
    settings.autoReleaseOnQueueEnd = enabled
    refreshSettings()
}

/** Appends [prompt] to the queue; returns its 1-based position. */
fun ChatViewModel.enqueueChatPrompt(prompt: String): Int {
    val clean = prompt.trim()
    if (clean.isBlank()) return pendingChatPrompts.size
    pendingChatPrompts.add(clean)
    return pendingChatPrompts.size
}

fun ChatViewModel.removeQueuedChatPrompt(index: Int) {
    if (index in pendingChatPrompts.indices) pendingChatPrompts.removeAt(index)
}

fun ChatViewModel.clearChatQueue() {
    pendingChatPrompts.clear()
    chatQueuePaused = false
    chatQueuePauseReason = ""
}

fun ChatViewModel.pauseChatQueue(reason: String) {
    chatQueuePaused = true
    chatQueuePauseReason = reason.trim()
}

/** Clears the pause and, when idle, launches the next queued prompt from fresh `main`. */
fun ChatViewModel.resumeChatQueue() {
    chatQueuePaused = false
    chatQueuePauseReason = ""
    if (!running && pendingChatPrompts.isNotEmpty()) {
        val next = pendingChatPrompts.removeAt(0)
        doSend(next)
    }
}

internal fun ChatViewModel.prForSession(sid: String): Pair<String, Int>? = prBySession[sid]

internal fun ChatViewModel.notePrFromEvent(
    json: org.json.JSONObject?,
    sid: String = currentSessionId,
    repo: String = "",
) {
    if (json == null) return
    var n = json.optInt("prNumber", 0)
    val url = json.optString("prUrl").trim()
    if (url.isNotBlank()) {
        val fromUrl = PersistentVpsRunnerClient.prNumberFromUrl(url)
        if (fromUrl > 0) n = fromUrl
    }
    if (n <= 0) return
    val r =
        repo
            .ifBlank {
                Regex("github\\.com/([^/]+/[^/]+)/pull/")
                    .find(url)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            }.ifBlank { if (sid == currentSessionId) activeSessionTarget.repo.trim() else "" }
    if (r.isNotBlank()) prBySession[sid] = r to n
    // The visible "last PR" only follows the session on screen.
    if (sid == currentSessionId) {
        lastKnownPrNumber = n
        if (url.isNotBlank()) lastKnownPrUrl = url
    }
}

/**
 * Merge and release are irreversible: the chat command shows the repo, PR number and title (or tag and target
 * branch) and acts only after an explicit yes. A PR number is only taken from this session's own job.
 */
internal fun ChatViewModel.confirmThen(cmd: ChatDirectCommand) {
    val sid = currentSessionId
    viewModelScope.launch {
        val repo = activeSessionTarget.repo.trim()
        val gh =
            com.suarez.coder.tools
                .GitHub { settings.githubToken }
        when (cmd) {
            is ChatDirectCommand.Merge -> {
                lastDelivery(cmd.prNumber)?.let { return@launch mergeInWords(it) }
                val own = prBySession[sid]
                val n = if (cmd.prNumber > 0) cmd.prNumber else own?.takeIf { it.first.equals(repo, true) }?.second ?: 0
                if (repo.isBlank() || n <= 0) {
                    messages +=
                        ChatMessage.Notice("Bu oturumda birleştirilecek PR yok; numarayı yazın (ör. \"#12 merge\").", isError = true)
                    return@launch
                }
                val title =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            org.json
                                .JSONObject(
                                    gh.raw("GET", "/repos/$repo/pulls/$n", null).substringAfter('\n'),
                                ).optString("title")
                        }.getOrDefault("")
                    }
                val ok =
                    ui.confirm(
                        "PR birleştirilsin mi?",
                        "Depo: $repo\nPR #$n" + (if (title.isNotBlank()) ": $title" else "") + "\n\nBu işlem geri alınamaz.",
                        "Birleştir",
                        "Vazgeç",
                    )
                if (ok &&
                    sid == currentSessionId
                ) {
                    mergePrNow(n)
                } else if (!ok) {
                    messages += ChatMessage.Notice("Birleştirme iptal edildi.")
                }
            }

            is ChatDirectCommand.Release -> {
                if (repo.isBlank()) {
                    messages += ChatMessage.Notice("Release için depo seçili değil.", isError = true)
                    return@launch
                }
                val target = withContext(Dispatchers.IO) { runCatching { gh.defaultBranch(repo) }.getOrDefault("main") }
                val ok =
                    ui.confirm(
                        "Release yayınlansın mı?",
                        "Depo: $repo\nDal: $target\nEtiket: ${cmd.tag.ifBlank { "(otomatik)" }}\n\nKullanıcılara yeni sürüm gider.",
                        "Yayınla",
                        "Vazgeç",
                    )
                if (ok &&
                    sid == currentSessionId
                ) {
                    publishReleaseNow(cmd.tag, target)
                } else if (!ok) {
                    messages +=
                        ChatMessage.Notice("Release iptal edildi.")
                }
            }
        }
        save(now = true)
    }
}

/**
 * Queue state machine after a VPS job reaches a terminal event.
 * Order is strict: prompt runs -> PR explicitly merged -> merge verified ->
 * next prompt starts from fresh `main`. On error/cancel, or when auto-merge is
 * on but the job did not merge, the queue pauses and nothing else launches.
 * Release fires only once, after the last queued item merged successfully.
 * Returns the next prompt to launch, or null. Pure w.r.t. launching (testable).
 */
internal fun ChatViewModel.advanceChatQueueAfterTerminal(
    terminal: PersistentVpsRunnerClient.JobEvent?,
    mergedVerified: Boolean,
): String? {
    if (pendingChatPrompts.isEmpty() && !chatQueuePaused) return null
    val failed = terminal == null || terminal.isFailed || terminal.isCancelled
    if (failed) {
        pauseChatQueue(
            if (terminal?.isCancelled == true) {
                "İş iptal edildi; kuyruk duraklatıldı."
            } else {
                "İş hata ile bitti; kuyruk duraklatıldı."
            },
        )
        return null
    }
    // An answer has nothing to merge.
    if (settings.autoMergeOnGreenCi && !mergedVerified && terminal?.isAnswer != true) {
        pauseChatQueue("Otomatik merge doğrulanmadı (CI kırmızı veya merge başarısız); kuyruk duraklatıldı.")
        return null
    }
    if (chatQueuePaused || pendingChatPrompts.isEmpty()) return null
    return pendingChatPrompts.removeAt(0)
}

/** True when the queue is drained and the last job merged — the only release trigger point. */
internal fun ChatViewModel.shouldPublishReleaseOnQueueEnd(mergedVerified: Boolean): Boolean =
    settings.autoReleaseOnQueueEnd && pendingChatPrompts.isEmpty() && !chatQueuePaused && mergedVerified

/** A message that says nothing but "merge the pull request". A task that only mentions merging must never be taken for it. */
private class MergeWords(
    /** 0 when none is named. */
    val number: Int,
    val alsoMeansCode: Boolean,
) {
    companion object {
        private val MERGE = setOf("merge", "mergele", "mergeleyelim", "mergeleyebilirsin")
        private val JOIN = setOf("birleştir", "birleştirin", "birleştirelim", "birleştirebilirsin", "birleştirebiliriz")
        private val AROUND =
            setOf("tamam", "tamamdır", "olur", "evet", "peki", "hadi", "güzel", "süper", "harika", "şimdi", "artık", "lütfen", "o", "zaman") +
                setOf("et", "edelim", "edebilirsin", "bunu", "onu", "pr", "prı", "pri", "pull", "request", "requesti", "maine", "ana", "dala") +
                setOf("ok", "okay", "yes", "please", "now", "go", "ahead", "and", "it", "this", "that", "the")
        private val NUMBER = Regex("""#?(\d{1,7})\p{L}{0,3}""")

        fun read(lower: String): MergeWords? {
            var number = 0
            var merge = false
            var join = false
            for (word in lower.replace(Regex("['’]"), "").split(Regex("""[^\p{L}\p{N}#]+""")).filter { it.isNotEmpty() }) {
                val named = NUMBER.matchEntire(word)
                when {
                    named != null && number == 0 -> number = named.groupValues[1].toInt()
                    word in MERGE -> merge = true
                    word in JOIN -> join = true
                    word !in AROUND -> return null
                }
            }
            return if (merge || join) MergeWords(number, alsoMeansCode = !merge) else null
        }
    }
}

internal fun ChatViewModel.parseDirectChatCommand(text: String): ChatDirectCommand? {
    val clean = text.trim()
    if (clean.isBlank() || clean.contains('\n') || clean.length > 60) return null
    val lower = clean.replace('İ', 'i').lowercase()
    val merge = MergeWords.read(lower)
    if (merge != null) {
        // "birleştir" can also mean the code, so it only counts under a card that offers to merge.
        val meant = !merge.alsoMeansCode || (!running && lastDelivery(merge.number)?.isOpen == true)
        // 0 = "this session's PR", resolved (and confirmed) in confirmThen.
        return if (meant) ChatDirectCommand.Merge(merge.number) else null
    }
    val releaseMatch =
        Regex("""^release\s+(?:yayınla|yayinla|publish)(?:\s+(\S+))?$""").matchEntire(lower)
    if (releaseMatch != null) {
        val rawTag = releaseMatch.groupValues[1]
        val tag =
            Regex("""v?\d+\.\d+\.\d+(?:[-+][0-9a-z.\-]+)?""").find(rawTag)?.value.orEmpty()
        return ChatDirectCommand.Release(tag)
    }
    if (lower == "release") return ChatDirectCommand.Release("")
    return null
}
