package com.suarez.coder

import com.suarez.coder.bots.BoardTask
import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.SharedTaskBoard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SharedTaskBoardTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun boardFile(): File = File(temp.newFolder(), "taskboard.json")

    private fun mailboxFile(): File = File(temp.newFolder(), "mailbox.json")

    private fun task(
        id: String,
        files: Set<String> = emptySet(),
        status: BoardTaskStatus = BoardTaskStatus.OPEN,
        owner: String? = null,
    ) = BoardTask(
        id = id,
        title = id,
        status = status,
        ownerBotId = owner,
        targetFiles = files,
        missionId = "",
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    @Test
    fun claimTakesFirstOpenTask() {
        val board = SharedTaskBoard(boardFile())
        board.add(task("t1"))
        board.add(task("t2"))

        val claimed = board.claim("bot-1")

        assertNotNull(claimed)
        assertEquals("t1", claimed!!.id)
        assertEquals(BoardTaskStatus.CLAIMED, claimed.status)
        assertEquals("bot-1", claimed.ownerBotId)

        val second = board.claim("bot-1")
        assertEquals("t2", second!!.id)
    }

    @Test
    fun claimSkipsConflictingFilesAndTakesNext() {
        val board = SharedTaskBoard(boardFile())
        board.add(task("a", files = setOf("Main.kt")))
        assertEquals("a", board.claim("bot-1")!!.id)

        board.add(task("b", files = setOf("Main.kt")))
        board.add(task("c", files = setOf("Util.kt")))

        val claimed = board.claim("bot-2")
        assertEquals("c", claimed!!.id)
    }

    @Test
    fun emptyTargetFilesDoNotConflict() {
        val board = SharedTaskBoard(boardFile())
        board.add(task("a", files = setOf("Main.kt")))
        assertEquals("a", board.claim("bot-1")!!.id)

        board.add(task("b", files = emptySet()))

        val claimed = board.claim("bot-2")
        assertEquals("b", claimed!!.id)
    }

    @Test
    fun sameBotTasksDoNotConflict() {
        val board = SharedTaskBoard(boardFile())
        board.add(task("a", files = setOf("Main.kt")))
        assertEquals("a", board.claim("bot-1")!!.id)

        board.add(task("b", files = setOf("Main.kt")))

        val claimed = board.claim("bot-1")
        assertEquals("b", claimed!!.id)
    }

    @Test
    fun statusTransitionPersists() {
        val file = boardFile()
        val board = SharedTaskBoard(file)
        board.add(task("a", files = setOf("Main.kt")))
        val claimed = board.claim("bot-1")!!
        board.update(claimed.copy(status = BoardTaskStatus.IN_PROGRESS))
        board.update(board.all().first { it.id == "a" }.copy(status = BoardTaskStatus.DONE))

        val reloaded = SharedTaskBoard(file).all().first { it.id == "a" }
        assertEquals(BoardTaskStatus.DONE, reloaded.status)
        assertEquals("bot-1", reloaded.ownerBotId)
    }

    @Test
    fun summaryCountsAreCorrect() {
        val board = SharedTaskBoard(boardFile())
        board.add(task("open-1"))
        board.add(task("open-2"))
        board.add(task("done-1", status = BoardTaskStatus.DONE, owner = "bot-1"))
        board.add(task("blocked-1", status = BoardTaskStatus.BLOCKED, owner = "bot-2"))

        val summary = board.summary()

        assertEquals(2, summary[BoardTaskStatus.OPEN] ?: 0)
        assertEquals(1, summary[BoardTaskStatus.DONE] ?: 0)
        assertEquals(1, summary[BoardTaskStatus.BLOCKED] ?: 0)
        assertEquals(0, summary[BoardTaskStatus.IN_PROGRESS] ?: 0)
    }

    @Test
    fun mailboxPostInboxAckIsAppendOnly() {
        val box = DurableMailbox(mailboxFile())
        val msg = box.post(toBotId = "bot-2", fromBotId = "bot-1", body = "merhaba")

        assertEquals(1, box.inbox("bot-2").size)
        assertTrue(box.inbox("bot-1").isEmpty())

        assertTrue(box.ack(msg.id))
        assertTrue(box.inbox("bot-2").isEmpty())
        assertEquals(1, box.inbox("bot-2", unackedOnly = false).size)

        // Idempotent: a second ack does not write another record.
        assertTrue(box.ack(msg.id))
        assertEquals(2, box.all().size)
    }
}
