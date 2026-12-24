package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

class MeaningIndexTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val embedded = CopyOnWriteArrayList<String>()

    /** Two numbers: how much a text is about fire, and how much about water. */
    private val embed: (String) -> FloatArray? = { text ->
        embedded += text
        floatArrayOf(if ("fire" in text) 1f else 0f, if ("water" in text) 1f else 0f)
    }

    private fun root(): File =
        File(tmp.root, "repo").apply {
            mkdirs()
            resolve("Stove.kt").writeText("/** Makes fire for cooking. */\nclass Stove\n")
            resolve("Sink.kt").writeText("/** Lets water run. */\nclass Sink\n")
        }

    private val contents = mapOf("Stove.kt" to "aaa", "Sink.kt" to "bbb")
    private val paths = listOf("Stove.kt", "Sink.kt", "New.kt")

    @Test
    fun aJobDoesNotWaitAndTheNextOneHasTheIndex() {
        val store = File(tmp.root, "data/index.bin")
        val mayRead = CountDownLatch(1)
        MeaningIndex(store, { text -> mayRead.await().let { embed(text) } }, {}).use { index ->
            val meaning = index.of(root()) { contents }
            assertEquals("it does not wait for the model", emptyMap<String, Float>(), meaning.scores("fire", paths))
            mayRead.countDown()
            index.awaitReading()
            assertEquals(mapOf("Stove.kt" to 1f, "Sink.kt" to 0f), meaning.scores("fire", paths))
        }
        embedded.clear()
        MeaningIndex(store, embed, {}).use { index ->
            assertEquals("a restart forgets nothing", mapOf("Stove.kt" to 0f, "Sink.kt" to 1f), index.of(root()) { contents }.scores("water", paths))
            index.awaitReading()
            index.of(root()) { mapOf("Stove.kt" to "ccc") }.scores("water", paths)
            index.awaitReading()
        }
        assertEquals("only the question and the changed file are read", listOf("water", "Stove (repo)"), embedded.map { it.substringBefore('\n').replace("()", "(repo)") })
    }

    @Test
    fun aBrokenStoreStartsAnewAndAModelThatFailsIsAskedAgain() {
        val store = File(tmp.root, "index.bin").apply { writeBytes(ByteArray(40) { 7 }) }
        var works = false
        MeaningIndex(store, { if (works) embed(it) else null }, {}).use { index ->
            val meaning = index.of(root()) { contents }
            assertEquals(emptyMap<String, Float>(), meaning.scores("fire", paths))
            index.awaitReading()
            works = true
            meaning.scores("fire", paths)
            index.awaitReading()
            assertEquals(2, meaning.scores("fire", paths).size)
        }
    }

    @Test
    fun aCardHasTheNameTheCommentsAndTheDeclarations() {
        val source =
            """
            package a.b

            /**
             * Keeps the queue.
             */
            class JobStore(
                val limit: Int,
            ) {
                // Written first, so that nothing is lost on a crash.
                fun save() {
                    val local = 1
                    fun deep() = Unit
                }
            }
            """.trimIndent()
        assertEquals("Job Store (x/queue)\nKeeps the queue.\nclass JobStore(\nval limit: Int,\nWritten first, so that nothing is lost on a crash.\nfun save()\n", CodeCard.of("a/x/queue/JobStore.kt", source).single())
        val long = CodeCard.of("Big.kt", (1..400).joinToString("\n") { "fun number$it() = $it" })
        assertEquals(3, long.size)
        assertTrue(long.all { it.length < 1_100 && it.startsWith("Big ()") })
        assertEquals(listOf("empty ()\n"), CodeCard.of("empty.kt", ""))
    }
}
