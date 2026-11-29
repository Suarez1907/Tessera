package com.suarez.coder

import com.suarez.coder.evolution.SpeculativeCheckpointStack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpeculativeCheckpointStackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun errorsIncrease_triggersRollbackToLastCleanPoint() = runBlocking {
        val root = tmp.root
        val file = File(root, "A.kt").apply { writeText("val a = 1\n") }
        val stack = SpeculativeCheckpointStack(root)

        val id = stack.push(listOf("A.kt"), errorsBefore = 0)
        file.writeText("val a = broken(\n") // bozuk düzenleme

        val result = stack.checkAndRollback(id, errorsAfter = 3)
        assertTrue(result.rolledBack)
        assertEquals("val a = 1\n", file.readText())
        assertTrue(result.restoredFiles.contains("A.kt"))
        assertTrue(result.message.contains("A.kt"))
    }

    @Test
    fun errorsDoNotIncrease_keepsChanges() = runBlocking {
        val root = tmp.root
        val file = File(root, "B.kt").apply { writeText("val b = 1\n") }
        val stack = SpeculativeCheckpointStack(root)

        val id = stack.push(listOf("B.kt"), errorsBefore = 2)
        file.writeText("val b = 2\n")

        val result = stack.checkAndRollback(id, errorsAfter = 2)
        assertFalse(result.rolledBack)
        assertEquals("val b = 2\n", file.readText())
    }

    @Test
    fun errorDecrease_alsoKeepsChanges() = runBlocking {
        val root = tmp.root
        File(root, "C.kt").writeText("val c = 1\n")
        val stack = SpeculativeCheckpointStack(root)
        val id = stack.push(listOf("C.kt"), errorsBefore = 5)
        val result = stack.checkAndRollback(id, errorsAfter = 1)
        assertFalse(result.rolledBack)
    }
}
