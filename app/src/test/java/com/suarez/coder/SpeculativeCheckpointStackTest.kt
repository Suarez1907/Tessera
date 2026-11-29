package com.suarez.coder

import com.suarez.coder.evolution.SpeculativeCheckpointStack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class SpeculativeCheckpointStackTest {

    private fun tempRoot(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "scs-" + UUID.randomUUID())
        dir.mkdirs()
        return dir
    }

    @Test
    fun rollbackRestoresFilesWhenErrorsIncrease() = runBlocking {
        val root = tempRoot()
        val f = File(root, "A.kt")
        f.writeText("val a = 1\n")
        val stack = SpeculativeCheckpointStack(root)
        val id = stack.push(listOf("A.kt"), errorsBefore = 1)
        f.writeText("val a = 1\nval broken =\n")

        val result = stack.checkAndRollback(id, errorsAfter = 4)

        assertTrue(result.rolledBack)
        assertEquals("val a = 1\n", f.readText())
        assertEquals(listOf("A.kt"), result.restoredFiles)
        assertTrue(result.message.startsWith("ROLLBACK"))
        assertTrue(result.message.contains("1 -> 4"))
    }

    @Test
    fun noRollbackWhenErrorsDoNotIncrease() = runBlocking {
        val root = tempRoot()
        val f = File(root, "B.kt")
        f.writeText("old\n")
        val stack = SpeculativeCheckpointStack(root)
        val id = stack.push(listOf("B.kt"), errorsBefore = 3)
        f.writeText("new content\n")

        val result = stack.checkAndRollback(id, errorsAfter = 3)

        assertFalse(result.rolledBack)
        assertEquals("new content\n", f.readText())
        assertEquals(0, stack.size())
    }

    @Test
    fun unknownCheckpointIsReportedNotThrown() = runBlocking {
        val stack = SpeculativeCheckpointStack(tempRoot())
        val result = stack.checkAndRollback(999, 0)
        assertFalse(result.rolledBack)
        assertTrue(result.message.contains("bulunamadı"))
    }

    @Test
    fun pushSnapshotsOnlyExistingFiles() = runBlocking {
        val root = tempRoot()
        File(root, "exists.kt").writeText("x")
        val stack = SpeculativeCheckpointStack(root)
        val id = stack.push(listOf("exists.kt", "missing.kt"), 0)
        val cp = stack.peek()
        assertTrue(cp != null && cp.id == id)
        assertEquals(setOf("exists.kt"), cp!!.fileSnapshots.keys)
    }
}
