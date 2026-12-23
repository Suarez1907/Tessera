package com.suarez.coder.vps.conversation

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class ConversationStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_800_000_000_000L
    private val dir by lazy { File(tmp.root, "conversations") }
    private val store by lazy { ConversationStore(dir) { now } }

    private fun conversation(text: String = "hi") =
        StoredConversation(
            repo = "o/r",
            worker = "w",
            messages = listOf(JSONObject().put("role", "system").put("content", "sys"), JSONObject().put("role", "user").put("content", text)),
            standing = Standing("feat/x", "https://github.com/o/r/pull/1", head = "abc", unfinished = "def", messages = 2, contextTokens = 42, withdrawn = true),
            said = listOf(Said("unknown", null), Said(StoredConversation.fingerprint(text), Standing("", "", head = "ab", unfinished = "", messages = 1, contextTokens = 7))),
            savedAtMs = now,
            pending = "[harness] note",
        )

    @Test
    fun aChatComesBackAsItWasAndOnlyItsOwnerCanReadIt() {
        store.save("c1", conversation("merhaba"))
        val back = store.load("c1")!!
        val saved = conversation("merhaba")
        assertEquals(saved.copy(messages = emptyList()), back.copy(messages = emptyList()))
        assertEquals(saved.messages.map { it.toString() }, back.messages.map { it.toString() })
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, "c1.json").toPath())))
        assertEquals("nothing half written is left", listOf("c1.json"), dir.list()!!.toList())
        assertNull(store.load("c2"))
        assertNull("an id is no path", store.load("../conversations/c1"))
    }

    @Test
    fun whatCannotBeReadCountsAsUnknown() {
        store.save("c1", conversation())
        File(dir, "c1.json").writeText("{ broken")
        assertNull(store.load("c1"))
        File(dir, "c1.json").writeText(conversation().toJson().put("version", 99).toString())
        assertNull(store.load("c1"))
        store.save("c1", conversation("x".repeat(12_100_000)))
        assertNull("a chat that is too long starts again", store.load("c1"))
    }

    @Test
    fun oldChatsAndTooManyOfThemGo() {
        store.save("old", conversation())
        now += 14L * 24 * 60 * 60 * 1000
        assertNull(store.load("old"))
        for (i in 1..201) {
            now += 1_000
            store.save("c$i", conversation())
        }
        assertEquals(200, dir.list()!!.size)
        assertFalse(File(dir, "old.json").exists() || File(dir, "c1.json").exists())
        assertTrue(File(dir, "c2.json").exists())
    }

    @Test
    fun theNextMessageWaitsUntilTheLastJobHasSaved() =
        runBlocking {
            assertTrue(store.lock("c1"))
            val next = async { store.lock("c1") }
            yield()
            assertFalse(next.isCompleted)
            assertTrue("another chat does not wait", store.lock("c2"))
            store.unlock("c1")
            assertTrue(next.await())
        }

    @Test
    fun whitespaceDoesNotMakeAMessageDifferent() {
        assertEquals(StoredConversation.fingerprint("a  b\n"), StoredConversation.fingerprint("a b"))
        assertNotEquals(StoredConversation.fingerprint("a b"), StoredConversation.fingerprint("a c"))
    }
}
