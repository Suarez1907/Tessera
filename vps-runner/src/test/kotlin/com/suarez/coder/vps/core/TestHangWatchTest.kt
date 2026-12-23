package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

/** Stands in for the process in which Gradle runs tests. */
internal object FakeTestWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.first() == "hang") CountDownLatch(1).await()
        val end = System.nanoTime() + 4_000_000_000L
        while (System.nanoTime() < end) Math.sqrt(end.toDouble())
    }
}

class TestHangWatchTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }

    private fun runWorker(mode: String): CoreShell.Run {
        val classpath = listOf(FakeTestWorker::class.java, Unit::class.java).joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).path }
        repo.gradlew(
            """
            '${System.getProperty("java.home")}/bin/java' -Dstands.for=GradleWorkerMain -cp '$classpath' ${FakeTestWorker::class.java.name} $mode
            code=${'$'}?; [ ${'$'}code = 0 ] && echo "BUILD SUCCESSFUL in 1s" || echo "BUILD FAILED in 1s"; exit ${'$'}code
            """.trimIndent(),
        )
        return CoreShell(repo.root, repo.tools, TestHangWatch(repo.root, idleLimitMs = 2_000L, pollMs = 250L)).run("./gradlew :core:test", 60)
    }

    @Before
    fun linuxOnly() = assumeTrue(File("/proc/self/stat").isFile)

    @Test
    fun aTestThatWaitsForeverIsEndedAndItsLineIsNamed() {
        val run = runWorker("hang")
        assertFalse(run.check!!.passed)
        assertTrue(run.text, Regex("""- A test hung: it had been waiting for \d+ s without doing anything, so it was ended \(at TestHangWatchTest\.kt:\d+\)""").containsMatchIn(run.text))
        assertTrue("long before the time limit", run.text.substringAfter("time=").substringBefore("s").toDouble() < 30.0)
        assertTrue(run.check!!.failures.first().startsWith("A test hung"))
    }

    @Test
    fun aTestThatWorksIsLeftAlone() {
        val run = runWorker("work")
        assertEquals(run.text, 0, run.exitCode)
        assertTrue(run.check!!.passed)
    }
}
