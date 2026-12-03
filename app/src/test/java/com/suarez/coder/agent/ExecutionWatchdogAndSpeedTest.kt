package com.suarez.coder.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.orchestrator.OrchestratorPlan
import com.suarez.coder.orchestrator.PlanJson
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.SubTask
import com.suarez.coder.orchestrator.TaskFile
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.PatchFileTool
import com.suarez.coder.tools.ToolException
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExecutionWatchdogAndSpeedTest {

    private val savedGithubApi = GitHub.API

    @After
    fun restoreApi() {
        GitHub.API = savedGithubApi
        GitHub.ReadCache.clear()
        GitHub.ETags.clear()
    }

    @Test
    fun watchdog_level1_idleTimeout_cancelsAndRetriesOnceWithCleanSocket() = runBlocking {
        var now = 1_000L
        val dog = ExecutionWatchdog(
            streamIdleTimeoutMs = 120L,
            maxCleanSocketRetries = 1,
            clock = { now },
        )

        val attempts = AtomicInteger(0)
        val freshFlags = ArrayList<Boolean>()
        val retryReasons = ArrayList<String>()

        val answer = dog.runWithIdleBreaker(
            operationName = "test-llm-stream",
            idleTimeoutMs = 120L,
            maxRetries = 1,
            checkIntervalMs = 20L,
            onRetry = { _, reason -> retryReasons += reason },
        ) { attempt, freshSocket, heartbeat ->
            attempts.incrementAndGet()
            freshFlags += freshSocket
            if (attempt == 0) {
                now += 200L
                delay(500L)
                "unreachable"
            } else {
                heartbeat()
                delay(20L)
                "ok-on-clean-socket"
            }
        }

        assertEquals("ok-on-clean-socket", answer)
        assertEquals(2, attempts.get())
        assertEquals(listOf(false, true), freshFlags)
        assertEquals(1, retryReasons.size)
        assertEquals(1, dog.streamRetryCount)

        // İkinci deneme de boşta kalırsa sonsuz beklemek yerine StreamIdleTimeoutException fırlatmalı
        now = 5_000L
        try {
            dog.runWithIdleBreaker(
                operationName = "always-stalled",
                idleTimeoutMs = 60L,
                maxRetries = 1,
                checkIntervalMs = 10L,
            ) { _, _, _ ->
                now += 200L
                delay(400L)
                "never"
            }
            fail("Expected StreamIdleTimeoutException after clean-socket retry exhaustion")
        } catch (e: StreamIdleTimeoutException) {
            assertTrue(e.message.orEmpty().contains("takıldı"))
            assertTrue(e.message.orEmpty().contains("timeout"))
        }
    }

    @Test
    fun watchdog_level2_threeMinutesWithoutProgress_triggersLockedArchitectHandoff() {
        val fakeClock = AtomicLong(1_000_000L)
        val dog = ExecutionWatchdog(clock = { fakeClock.get() })

        // Tekrarlayan aynı aşama veya hata kalp atışını sıfırlamıyor
        assertTrue(dog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "edit-loop"))
        assertFalse(dog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "edit-loop"))
        dog.recordFailure("e: Foo.kt:42: Unresolved reference 'bar'")

        fakeClock.addAndGet(179_000L)
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)

        fakeClock.addAndGet(1_000L) // toplam 180 sn = 3 dk ilerlemesiz
        val v = dog.evaluate()
        assertTrue("Expected HandoffToLockedArchitect at 3m", v is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
        assertTrue(dog.architectHandoffTriggered)

        // Aynı Seviye 2 kararı ikinci kez tetiklenmez; Seviye 3 (6 dk) gelene kadar Sağlıklı döner
        fakeClock.addAndGet(60_000L) // 4 dk
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
    }

    @Test
    fun watchdog_healthyLongTask_over35Minutes_neverCutsOffWhenProgressContinues() {
        val fakeClock = AtomicLong(0L)
        val dog = ExecutionWatchdog(clock = { fakeClock.get() })

        // 36 dakika boyunca her 2 dakikada bir gerçek dosya/test/aşama ilerlemesi var -> ASLA kesilmez
        for (minute in 2..36 step 2) {
            fakeClock.set(minute * 60_000L - 1_000L)
            val preCheck = dog.evaluate()
            assertTrue("Minute $minute must remain Healthy before progress", preCheck is ExecutionWatchdog.Verdict.Healthy)

            fakeClock.set(minute * 60_000L)
            when (minute % 6) {
                2 -> assertTrue(dog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, "src/File$minute.kt"))
                4 -> assertTrue(dog.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, "Suite#$minute passed"))
                0 -> assertTrue(dog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "stage-$minute"))
            }
            assertTrue("Minute $minute must remain Healthy after progress", dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        }

        assertFalse(dog.architectHandoffTriggered)
        assertEquals(6, dog.touchedFiles.size)
        assertEquals(6, dog.passedTests.size)
    }

    @Test
    fun watchdog_level3_sixMinutesWithoutProgress_hardStopsWithThreeLineRootCause() {
        val fakeClock = AtomicLong(10_000L)
        val dog = ExecutionWatchdog(clock = { fakeClock.get() })

        dog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, "app/src/Main.kt")
        dog.recordFailure("Build failed: missing import com.example.Missing")

        fakeClock.addAndGet(180_000L) // 3 dk
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)

        // Mimar devri +180 sn nefes payı tanıdı: 6. dakikada henüz kesilmez.
        fakeClock.addAndGet(180_000L) // 6 dk toplam ilerlemesiz
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)

        fakeClock.addAndGet(180_000L) // 9 dk = 6 dk + tek seferlik 3 dk nefes payı
        val stop = dog.evaluate()
        assertTrue(stop is ExecutionWatchdog.Verdict.HardStopStagnation)
        stop as ExecutionWatchdog.Verdict.HardStopStagnation
        val lines = stop.rootCause3Lines.lines()
        assertEquals("Root cause summary must be exactly 3 lines", 3, lines.size)
        assertTrue(lines[0].contains("Watchdog Durdurdu"))
        assertTrue(lines[1].contains("Kök neden"))
        assertTrue(lines[2].contains("app/src/Main.kt"))
    }

    @Test
    fun watchdog_architectHandoff_grantsOneTime180sGrace_beforeHardStop() {
        // 1. Mimar devri OLMADAN Seviye 3 tam 6 dk'da keser (nefes payı yalnızca devirle kazanılır).
        val noHandoffClock = AtomicLong(0L)
        val noHandoff = ExecutionWatchdog(
            architectHandoffMs = Long.MAX_VALUE / 4,
            clock = { noHandoffClock.get() },
        )
        noHandoffClock.addAndGet(359_000L)
        assertTrue(noHandoff.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        noHandoffClock.addAndGet(1_000L) // 6 dk
        assertTrue(noHandoff.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
        assertFalse(noHandoff.architectGraceApplied)

        // 2. Mimar devri sonrası tek seferlik +180 sn: 6. dk Sağlıklı, 9. dk Kesin Durdurma.
        val fakeClock = AtomicLong(500_000L)
        val dog = ExecutionWatchdog(clock = { fakeClock.get() })
        assertEquals(180_000L, ExecutionWatchdog.ARCHITECT_HANDOFF_GRACE_MS)

        fakeClock.addAndGet(180_000L) // 3 dk: Seviye 2 devir
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)
        assertTrue(dog.architectGraceApplied)

        fakeClock.addAndGet(179_000L) // 5 dk 59 sn
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        fakeClock.addAndGet(1_000L) // 6 dk: nefes payı sayesinde hâlâ Sağlıklı
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        fakeClock.addAndGet(179_000L) // 8 dk 59 sn
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        fakeClock.addAndGet(1_000L) // 9 dk: 6 dk + 3 dk nefes payı doldu
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)

        // 3. Nefes payı TEK SEFERLİK: ilk gerçek ilerlemede tüketilir; yeni 6 dk ilerlemesizlikte tekrar keser.
        dog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, "app/src/Architect.kt")
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.Healthy)
        fakeClock.addAndGet(360_000L)
        assertTrue(dog.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
    }

    @Test
    fun patchFileTool_singleBlock_multiBlock_and_errorSafety() {
        val source = (
            "package demo\r\n\r\n" +
                "fun alpha(): Int {\r\n" +
                "    val x = 1\r\n" +
                "    return x + 1\r\n" +
                "}\r\n\r\n" +
                "fun beta(): Int {\r\n" +
                "    val y = 2\r\n" +
                "    return y * 2\r\n" +
                "}\r\n"
            )

        // 1. Tekli blok + CRLF koruma
        val singleArgs = JSONObject()
            .put("path", "Demo.kt")
            .put("old_block", "    val x = 1\n    return x + 1")
            .put("new_block", "    val x = 10\n    return x + 2")
        val (singleBlocks, singleErr) = PatchFileTool.parseBlocks(singleArgs)
        assertEquals(null, singleErr)
        val singleRes = PatchFileTool.applyBlocks(source, singleBlocks)
        assertTrue(singleRes.ok)
        assertEquals(1, singleRes.appliedCount)
        assertTrue(singleRes.content.contains("\r\n"))
        assertTrue(singleRes.content.contains("val x = 10\r\n    return x + 2"))

        // 2. Çoklu patches dizisi
        val multiArgs = JSONObject()
            .put("path", "Demo.kt")
            .put(
                "patches",
                JSONArray()
                    .put(JSONObject().put("old_block", "val x = 1").put("new_block", "val x = 42"))
                    .put(JSONObject().put("old_block", "val y = 2").put("new_block", "val y = 99")),
            )
        val (multiBlocks, multiErr) = PatchFileTool.parseBlocks(multiArgs)
        assertEquals(null, multiErr)
        val multiRes = PatchFileTool.applyBlocks(source, multiBlocks)
        assertTrue(multiRes.ok)
        assertEquals(2, multiRes.appliedCount)
        assertTrue(multiRes.content.contains("val x = 42"))
        assertTrue(multiRes.content.contains("val y = 99"))

        // 3. Tekrarlayan belirsiz blok reddi (dosya bozulmaz)
        val dupFile = "fun a() { val z = 1 }\nfun b() { val z = 1 }\n"
        val ambigRes = PatchFileTool.applyBlocks(dupFile, listOf(PatchFileTool.PatchBlock("val z = 1", "val z = 2")))
        assertFalse(ambigRes.ok)
        assertTrue(ambigRes.error.orEmpty().contains("2 kez geçiyor"))

        // 4. Bulunamayan blokta atomik ret
        val missingRes = PatchFileTool.applyBlocks(
            source,
            listOf(
                PatchFileTool.PatchBlock("val x = 1", "val x = 2"),
                PatchFileTool.PatchBlock("nonExistentSymbol()", "other()"),
            ),
        )
        assertFalse(missingRes.ok)
        assertTrue(missingRes.error.orEmpty().contains("Blok #2"))
    }

    @Test
    fun toolRegistry_patchFile_respectsPreCommitProofCarryingPatchGate() = runBlocking {
        val originalContent = "package app\n\nfun greet(): String = \"hello\"\n"
        val commitPosted = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                return when {
                    p.startsWith("/repos/me/app/contents/app/Greet.kt") -> MockResponse().setBody(originalContent)
                    p.startsWith("/repos/me/app/git/ref/heads/") -> MockResponse().setBody(
                        JSONObject().put("object", JSONObject().put("sha", "head-sha-1")).toString(),
                    )
                    p.startsWith("/repos/me/app/git/commits/head-sha-1") -> MockResponse().setBody(
                        JSONObject().put("tree", JSONObject().put("sha", "tree-sha-1")).toString(),
                    )
                    p.startsWith("/repos/me/app/git/trees") && request.method == "POST" -> MockResponse().setResponseCode(201).setBody(
                        JSONObject().put("sha", "new-tree-sha").toString(),
                    )
                    p.startsWith("/repos/me/app/git/commits") && request.method == "POST" -> MockResponse().setResponseCode(201).setBody(
                        JSONObject().put("sha", "new-commit-sha").toString(),
                    )
                    p.startsWith("/repos/me/app/git/refs/heads/") && request.method == "PATCH" -> {
                        commitPosted.incrementAndGet()
                        MockResponse().setBody(JSONObject().put("ref", "refs/heads/feat").toString())
                    }
                    p == "/repos/me/app" -> MockResponse().setBody(JSONObject().put("default_branch", "main").toString())
                    else -> MockResponse().setResponseCode(404).setBody("""{"message":"Not Found ($p)"}""")
                }
            }
        }
        server.start()
        try {
            GitHub.API = server.url("/").toString().trimEnd('/')
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val settings = Settings(ctx).apply {
                githubToken = "tok"
                defaultRepo = "me/app"
                defaultBranch = "feat"
                provider = Provider.DEEPSEEK
                executionBackend = "github"
            }
            val reg = ToolRegistry(settings)
            reg.readGate.markRead("app/Greet.kt")

            val settingsKt = "package data\nclass Settings { val a = \"architect_model\"; val b = \"budget_usd\" }"
            val originalSettingsScreen = "package ui\nfun SettingsScreen() { EvolutionScreen(); SkillsScreen() }" + " ".repeat(250)
            val invariants = InvariantMiner.mine(
                paths = listOf("app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt"),
                keyFileContents = mapOf(
                    "app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt" to originalSettingsScreen,
                    "app/src/main/java/com/suarez/coder/data/Settings.kt" to settingsKt,
                ),
            )
            assertTrue(invariants.isNotEmpty())

            val preCommitCalls = AtomicInteger(0)
            var capturedAfter: String? = null
            // 1) Değişmezi ihlal eden yama ProofCarryingPatchGate tarafından engellenir ve commit atılmaz
            reg.preCommit = { _, _, changes ->
                preCommitCalls.incrementAndGet()
                capturedAfter = changes.firstOrNull()?.third
                val proof = ProofCarryingPatchGate.verifyChanges(
                    listOf(
                        Triple(
                            "app/src/main/java/com/suarez/coder/ui/SettingsScreen.kt",
                            originalSettingsScreen,
                            "package ui\nfun SettingsScreen() { SkillsScreen() }" + " ".repeat(250),
                        ),
                    ),
                    invariants,
                )
                if (proof.blocked) throw ToolException("ProofCarryingPatchGate engelledi: ${proof.blockMessage()}")
            }
            try {
                reg.execute(
                    ToolCall(
                        "c1",
                        "patch_file",
                        JSONObject()
                            .put("repo", "me/app")
                            .put("branch", "feat")
                            .put("path", "app/Greet.kt")
                            .put("old_block", "fun greet(): String = \"hello\"")
                            .put("new_block", "fun greet(): String = \"merhaba\""),
                    ),
                )
                fail("ProofCarryingPatchGate must block forbidden commit without bypassing")
            } catch (e: ToolException) {
                assertTrue(e.message.orEmpty().contains("ProofCarryingPatchGate"))
            }
            assertEquals(1, preCommitCalls.get())
            assertEquals(0, commitPosted.get())

            // 2) Temiz değişimde ProofCarryingPatchGate onaylar ve patch_file commit'i atar
            reg.preCommit = { _, _, changes ->
                preCommitCalls.incrementAndGet()
                capturedAfter = changes.firstOrNull()?.third
                val proof = ProofCarryingPatchGate.verifyChanges(changes, invariants)
                if (proof.blocked) throw ToolException("Blocked: ${proof.blockMessage()}")
            }
            val okMsg = reg.execute(
                ToolCall(
                    "c2",
                    "patch_file",
                    JSONObject()
                        .put("repo", "me/app")
                        .put("branch", "feat")
                        .put("path", "app/Greet.kt")
                        .put("old_block", "fun greet(): String = \"hello\"")
                        .put("new_block", "fun greet(): String = \"merhaba\""),
                ),
            )
            assertEquals(2, preCommitCalls.get())
            assertEquals(1, commitPosted.get())
            assertTrue(capturedAfter.orEmpty().contains("\"merhaba\""))
            assertTrue(okMsg.contains("app/Greet.kt"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parallelToolExecutor_runsReadOnlyConcurrentlyAndPreservesOriginalOrder() = runBlocking {
        data class FakeCall(val idx: Int, val readOnly: Boolean, val delayMs: Long)

        val readOnlyCalls = listOf(
            FakeCall(0, true, 180L),
            FakeCall(1, true, 40L),
            FakeCall(2, true, 160L),
            FakeCall(3, true, 20L),
        )
        val completionOrder = java.util.Collections.synchronizedList(ArrayList<Int>())
        // Eşzamanlılık duvar-saati yerine deterministik gözlemlenir: aynı anda uçan çağrı sayısı.
        // runBlocking olay döngüsünde tüm async'ler ilk delay tamamlanmadan başlar; seri bir
        // implementasyonda tepe değer 1 kalır. CI'daki yavaş/paylaşımlı koşucularda 350ms gibi
        // dar bir duvar-saati bütçesi zamanlama gecikmesi yüzünden yanıltıcı biçimde patlıyordu.
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val ordered = ParallelToolExecutor.executeOrdered(
            calls = readOnlyCalls,
            isParallelSafe = { it.readOnly },
        ) { c ->
            val now = inFlight.incrementAndGet()
            peakInFlight.updateAndGet { maxOf(it, now) }
            delay(c.delayMs)
            inFlight.decrementAndGet()
            completionOrder += c.idx
            c.idx
        }
        // Orijinal çağrı sırası korunmalı, bitiş sırası farklı olsa bile
        assertEquals(listOf(0, 1, 2, 3), ordered)
        assertEquals(
            "All read-only calls must overlap concurrently (peak in-flight), got ${peakInFlight.get()}",
            readOnlyCalls.size,
            peakInFlight.get(),
        )
        assertEquals(0, inFlight.get())

        // Karışık turda: [R0, R1, W2, R3, R4] -> W2, R0/R1 bittikten sonra çalışır ve tüm sıra korunur
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val mixed = listOf(
            FakeCall(0, true, 50L),
            FakeCall(1, true, 10L),
            FakeCall(2, false, 10L),
            FakeCall(3, true, 40L),
            FakeCall(4, true, 10L),
        )
        val mixedOut = ParallelToolExecutor.executeOrdered(
            calls = mixed,
            isParallelSafe = { it.readOnly },
        ) { c ->
            delay(c.delayMs)
            log += "${if (c.readOnly) "R" else "W"}${c.idx}"
            c.idx
        }
        assertEquals(listOf(0, 1, 2, 3, 4), mixedOut)
        val wPos = log.indexOf("W2")
        assertTrue(wPos > log.indexOf("R0") && wPos > log.indexOf("R1"))
        assertTrue(log.indexOf("R3") > wPos && log.indexOf("R4") > wPos)
    }

    @Test
    fun durationFormatter_and_subTaskDurationPersistence_and_warmGradleCommand() {
        assertEquals("00:00", DurationFormatter.formatLiveClock(0L))
        assertEquals("02:14", DurationFormatter.formatLiveClock(134_000L))
        assertEquals("1:01:05", DurationFormatter.formatLiveClock(3_665_000L))

        assertEquals("48 sn", DurationFormatter.formatDurationTr(48_000L))
        assertEquals("1 dk 42 sn", DurationFormatter.formatDurationTr(102_000L))
        assertEquals("2 dk", DurationFormatter.formatDurationTr(120_000L))
        assertEquals("1 sa 5 dk", DurationFormatter.formatDurationTr(3_900_000L))
        assertEquals("12 sn önce", DurationFormatter.formatSinceTr(12_000L))

        val plan = OrchestratorPlan(
            mode = OrchestratorMode.CONTRACT_DAG,
            request = "Test",
            repo = "me/app",
            branch = "feat/x",
            base = "main",
            commitMessage = "chore: test",
            state = PlanState.DONE,
            tasks = listOf(
                SubTask(
                    id = "t1",
                    title = "Yama",
                    description = "d",
                    files = listOf(TaskFile("a.kt", "modify", "x")),
                    status = TaskStatus.DONE,
                    costUsd = 0.012,
                    durationMs = 48_000L,
                ),
            ),
        )
        val roundTripped = PlanJson.fromJson(PlanJson.toJson(plan))
        assertNotNull(roundTripped)
        assertEquals(48_000L, roundTripped!!.tasks.first().durationMs)

        assertTrue(HotSandboxBackend.INTERMEDIATE_COMPILE_CMD.contains("compileDebugKotlin"))
        assertTrue(HotSandboxBackend.INTERMEDIATE_COMPILE_CMD.contains("--daemon"))
        assertTrue(HotSandboxBackend.INTERMEDIATE_COMPILE_CMD.contains("--build-cache"))
        assertFalse(HotSandboxBackend.INTERMEDIATE_COMPILE_CMD.contains("--no-daemon"))
        assertTrue(HotSandboxBackend.FULL_VERIFY_TEST_CMD.contains("testDebugUnitTest"))
        assertTrue(HotSandboxBackend.FULL_VERIFY_TEST_CMD.contains("--daemon --build-cache"))
    }
}
