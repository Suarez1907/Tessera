package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpsAgentRoomStoreRoomsDirTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun falls_back_to_fallback_dir_when_derived_rooms_dir_cannot_be_created() {
        // A regular file as dataDir makes dataDir/rooms impossible to create, the same failure as an unwritable /opt path.
        val blockedDataDir = tmp.newFile("not-a-directory")
        val fallback = File(tmp.newFolder("tmp-root"), "tessera-rooms")

        val store = VpsAgentRoomStore(blockedDataDir, envProvider = { null }, fallbackRoomsDir = fallback)
        try {
            store.append(room = "genel", sender = "Tessera", role = "tessera", body = "fallback works")
            assertTrue(File(fallback, "genel.jsonl").isFile)
            assertEquals(1, store.messages("genel").size)
        } finally {
            store.close()
        }

        // Messages written to the fallback survive a reload from the same fallback directory.
        val reloaded = VpsAgentRoomStore(blockedDataDir, envProvider = { null }, fallbackRoomsDir = fallback)
        try {
            assertEquals("fallback works", reloaded.messages("genel").single().body)
        } finally {
            reloaded.close()
        }
    }

    @Test
    fun uses_explicit_env_rooms_dir_over_data_dir() {
        val dataDir = tmp.newFolder("data")
        val explicit = tmp.newFolder("explicit-rooms")
        val store =
            VpsAgentRoomStore(
                dataDir,
                envProvider = { key -> if (key == VpsAgentRoomStore.ROOMS_DIR_ENV) explicit.path else null },
            )
        try {
            store.append(room = "genel", sender = "Tessera", role = "tessera", body = "explicit dir")
        } finally {
            store.close()
        }
        assertTrue(File(explicit, "genel.jsonl").isFile)
        assertFalse(File(dataDir, "rooms").exists())
    }

    @Test
    fun explicit_env_rooms_dir_that_cannot_be_created_fails_instead_of_falling_back() {
        val blocked = tmp.newFile("explicit-blocked")
        val fallback = File(tmp.newFolder("tmp-root"), "tessera-rooms")
        try {
            VpsAgentRoomStore(
                tmp.newFolder("data"),
                envProvider = { key -> if (key == VpsAgentRoomStore.ROOMS_DIR_ENV) blocked.path else null },
                fallbackRoomsDir = fallback,
            )
            fail("explicit TESSERA_ROOMS_DIR must not be silently redirected")
        } catch (expected: IllegalArgumentException) {
            assertEquals("Oda veri dizini oluşturulamadı", expected.message)
        }
        assertFalse(fallback.exists())
    }
}
