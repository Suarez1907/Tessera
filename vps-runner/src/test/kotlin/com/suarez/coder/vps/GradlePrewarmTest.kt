package com.suarez.coder.vps

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A process that runs until [finish] or [destroy]; `exitValue` throws while it is still alive, as a real one does. */
private class FakePrewarmProcess : Process() {
    private val done = CountDownLatch(1)
    val destroyCalls = AtomicInteger(0)

    fun finish() = done.countDown()

    override fun getOutputStream() = ByteArrayOutputStream()

    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

    override fun waitFor(): Int {
        done.await()
        return 0
    }

    override fun exitValue(): Int {
        if (done.count > 0) throw IllegalThreadStateException("running")
        return 0
    }

    override fun destroy() {
        destroyCalls.incrementAndGet()
        done.countDown()
    }
}

class GradlePrewarmTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test(timeout = 15_000)
    fun cancelKillsTheRunningCompileAndAwaitReturns() {
        val proc = FakePrewarmProcess()
        val started = CountDownLatch(1)
        val prewarm =
            GradlePrewarm(listOf("./gradlew", ":core:compileKotlin"), tmp.root, startProcess = { _, _ ->
                started.countDown()
                proc
            })
        assertTrue(started.await(5, TimeUnit.SECONDS))

        prewarm.cancel()
        prewarm.awaitFinished()

        assertEquals(1, proc.destroyCalls.get())
    }

    @Test(timeout = 15_000)
    fun runGradleWaitsForThePrewarmToFinish() {
        val proc = FakePrewarmProcess()
        val started = CountDownLatch(1)
        val prewarm =
            GradlePrewarm(listOf("./gradlew", ":core:compileKotlin"), tmp.root, startProcess = { _, _ ->
                started.countDown()
                proc
            })
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val gradleCalls = mutableListOf<List<String>>()
        val tools =
            VpsLocalTools(
                root = tmp.root,
                commandRunner = { args, _ ->
                    gradleCalls += args
                    VpsLocalTools.CommandResult(0, "BUILD SUCCESSFUL")
                },
            )
        tools.gradlePrewarm = prewarm

        val gradleDone = AtomicBoolean(false)
        val runner =
            Thread {
                tools.runGradle("testDebugUnitTest")
                gradleDone.set(true)
            }
        runner.start()
        Thread.sleep(200)

        // The real Gradle run must not start while the prewarm compile still holds the worktree.
        assertFalse(gradleDone.get())
        assertTrue(gradleCalls.isEmpty())

        proc.finish()
        runner.join(5_000)
        assertTrue(gradleDone.get())
        assertEquals(1, gradleCalls.size)
    }

    @Test(timeout = 15_000)
    fun aBuildInTheShellWaitsForThePrewarmAndOtherCommandsDoNot() {
        val proc = FakePrewarmProcess()
        val tools = VpsLocalTools(root = tmp.root)
        tools.gradlePrewarm = GradlePrewarm(listOf("./gradlew"), tmp.root, startProcess = { _, _ -> proc })

        for (harmless in listOf("echo hi", "ls; cat settings.gradle* build.gradle.kts gradle/libs.versions.toml", "cat gradlew | head -3")) tools.runRawShell(harmless, 10)

        val buildDone = AtomicBoolean(false)
        val build =
            Thread {
                tools.runRawShell("echo ./gradlew test", 10)
                buildDone.set(true)
            }
        build.start()
        Thread.sleep(300)
        assertFalse(buildDone.get())
        proc.finish()
        build.join(5_000)
        assertTrue(buildDone.get())
    }

    @Test(timeout = 15_000)
    fun prewarmNeverFailsTheJob() {
        val prewarm =
            GradlePrewarm(listOf("./gradlew"), tmp.root, startProcess = { _, _ -> throw java.io.IOException("no gradlew") })
        prewarm.awaitFinished()
        prewarm.cancel()
    }

    @Test
    fun startSkipsRepoWithoutGradlew() {
        val tools = VpsLocalTools(root = tmp.root, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })
        assertFalse(tools.startGradlePrewarm())
        assertNull(tools.gradlePrewarm)
    }

    @Test
    fun cancelGradlePrewarmIsSafeWithoutPrewarm() {
        val tools = VpsLocalTools(root = tmp.root, commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") })
        tools.cancelGradlePrewarm()
        assertNull(tools.gradlePrewarm)
    }

    @Test
    fun cancelBeforeProcessStartStillKillsIt() {
        val proc = FakePrewarmProcess()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val prewarm =
            GradlePrewarm(listOf("./gradlew"), tmp.root, startProcess = { _, _ ->
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                proc
            })
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        prewarm.cancel()
        release.countDown()
        prewarm.awaitFinished()
        assertEquals(1, proc.destroyCalls.get())
    }
}
