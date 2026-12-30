package com.suarez.coder.vps

import com.suarez.coder.vps.JobFailureSummaryFormatter.Category
import com.suarez.coder.vps.JobFailureSummaryFormatter.Input
import com.suarez.coder.vps.JobFailureSummaryFormatter.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobFailureSummaryFormatterTest {
    private fun summarize(input: Input) = requireNotNull(JobFailureSummaryFormatter.summarize(input))

    @Test
    fun completedJobHasNoFailureSummary() {
        assertNull(JobFailureSummaryFormatter.summarize(Input(status = "completed")))
    }

    @Test
    fun rateLimitWithWipSaysWhatWasSavedAndToResume() {
        val s =
            summarize(
                Input(
                    status = "error",
                    lastError = "HTTP 429 Too Many Requests: tokens per minute exceeded\n at Provider.call",
                    rateLimit429Count = 5,
                    modifiedFiles = listOf("src/model.rs", "src/lib.rs"),
                    wipBranch = "feat/odds-wip",
                    wipCommitSha = "0123456789abcdef",
                    recentToolCalls = listOf(ToolCall("patch_file", "src/model.rs")),
                    durationMs = 8 * 60_000L,
                    costUsd = 0.4567,
                ),
            )
        assertEquals(Category.RATE_LIMIT, s.category)
        assertTrue(s.resumable)
        assertTrue(s.paragraph, s.paragraph.contains("5 kez 429"))
        assertTrue(s.paragraph, s.paragraph.contains("'feat/odds-wip' (0123456789ab) dalına kaydedildi, 2 dosya"))
        assertTrue(s.paragraph, s.paragraph.contains("Son adım: patch_file `src/model.rs`."))
        assertTrue(s.paragraph, s.paragraph.contains("Süre 8 dakika, maliyet $0.46."))
        assertTrue(s.nextStep, s.nextStep.contains("WIP dalından kaldığı yerden sürdür"))
        assertFalse("only the first error line is kept", s.paragraph.contains("Provider.call"))
    }

    @Test
    fun aGithubKeyThatIsTurnedDownIsNamed() {
        for (said in listOf(
            "could not read Username for 'https://github.com': terminal prompts disabled",
            "Authentication failed for 'https://github.com/o/r.git/'",
        )) {
            val s = summarize(Input(status = "error", lastError = "git fetch başarısız (exit=128): fatal: $said"))
            assertEquals(said, Category.GITHUB_KEY, s.category)
            assertFalse(s.resumable)
            assertTrue(s.paragraph, "GitHub anahtarı geçersiz" in s.paragraph)
            assertTrue(s.nextStep, "Ayarlar → GitHub" in s.nextStep)
        }
    }

    @Test
    fun quotaAndAuthAreNotResumableAsIs() {
        val quota = summarize(Input(status = "error", lastError = "insufficient_quota: You exceeded your current quota"))
        assertEquals(Category.QUOTA, quota.category)
        assertFalse(quota.resumable)

        val auth = summarize(Input(status = "error", lastError = "GitHub API status 401: Bad credentials"))
        assertEquals(Category.AUTH, auth.category)
        assertFalse(auth.resumable)
    }

    @Test
    fun lineNumbersAndShellPermissionErrorsAreNotAuth() {
        val s = summarize(Input(status = "error", lastError = "bash: ./run.sh: Permission denied at line 403"))
        assertEquals(Category.UNKNOWN, s.category)
    }

    @Test
    fun contextLimitWinsOverTimeoutWords() {
        val s = summarize(Input(status = "error", lastError = "This model's maximum context length is 128000 tokens", timedOut = false))
        assertEquals(Category.CONTEXT_LIMIT, s.category)
        assertTrue(s.nextStep.contains("küçük parçalara"))
    }

    @Test
    fun timeoutFromFlagOrText() {
        assertEquals(Category.TIMEOUT, summarize(Input(status = "error", timedOut = true)).category)
        assertEquals(Category.TIMEOUT, summarize(Input(status = "error", lastError = "LLM zaman aşımı (worker)")).category)
    }

    @Test
    fun loopBreakerCountsAppearInCause() {
        val s = summarize(Input(status = "error", lastError = "[LOOP-BREAKER:run_shell] stopped", loopBreakerHits = 2))
        assertEquals(Category.LOOP_BREAKER, s.category)
        assertTrue(s.paragraph, s.paragraph.contains("2 kez durduruldu"))
    }

    @Test
    fun failedVerificationNamesTheCommandAndExitCode() {
        val s =
            summarize(
                Input(
                    status = "error",
                    lastError = "",
                    recentToolCalls =
                        listOf(
                            ToolCall("patch_file", "src/lib.rs"),
                            ToolCall("run_shell", "cargo test --all", exitCode = 101),
                        ),
                ),
            )
        assertEquals(Category.VERIFY_FAILED, s.category)
        assertTrue(s.paragraph, s.paragraph.contains("`cargo test --all` çıkış kodu 101"))
        assertTrue(s.paragraph, s.paragraph.contains("Hiçbir dosya değişmedi."))
        assertTrue(s.nextStep, s.nextStep.contains("aynı görevi yeniden başlat"))
    }

    @Test
    fun passingVerificationIsNotAFailureCause() {
        val s = summarize(Input(status = "error", recentToolCalls = listOf(ToolCall("run_shell", "./gradlew test", exitCode = 0))))
        assertEquals(Category.UNKNOWN, s.category)
    }

    @Test
    fun cancelledStatusWins() {
        val s = summarize(Input(status = "cancelled", lastError = "HTTP 429"))
        assertEquals(Category.CANCELLED, s.category)
        assertTrue(s.paragraph.startsWith("İş 'cancelled' ile bitti: iptal edildi."))
    }

    @Test
    fun secretsAreRedactedFromErrorsAndCommands() {
        val s =
            summarize(
                Input(
                    status = "error",
                    lastError = "push failed: https://user:ghp_abcdefghijklmnopqrstuvwxyz0123@github.com/o/r.git Authorization: Bearer abcdefghijklmnop123",
                    recentToolCalls = listOf(ToolCall("run_shell", "curl -H 'x' https://api.example.com?api_key=supersecretvalue")),
                ),
            )
        assertFalse(s.paragraph, s.paragraph.contains("ghp_"))
        assertFalse(s.paragraph, s.paragraph.contains("abcdefghijklmnop123"))
        assertFalse(s.paragraph, s.paragraph.contains("supersecretvalue"))
        assertTrue(s.paragraph, s.paragraph.contains("[gizli]"))
    }

    @Test
    fun longFileListsAreShortenedAndParagraphIsBounded() {
        val files = (1..40).map { "src/file$it.kt" }
        val s = summarize(Input(status = "error", lastError = "x".repeat(5_000), modifiedFiles = files))
        assertTrue(s.paragraph, s.paragraph.contains("ve 37 dosya daha"))
        assertTrue(s.paragraph.length <= 700)
        assertTrue(s.paragraph.contains("…"))
    }

    @Test
    fun jsonCarriesCategoryAndNextStep() {
        val json = summarize(Input(status = "error", timedOut = true, wipBranch = "w")).toJson()
        assertEquals("timeout", json.getString("category"))
        assertTrue(json.getBoolean("resumable"))
        assertTrue(json.getString("nextStep").startsWith("WIP dalından"))
    }
}
