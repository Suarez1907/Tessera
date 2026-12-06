package com.suarez.coder

import com.suarez.coder.ui.ChatSessionTarget
import com.suarez.coder.ui.ChatSessionTargetRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSessionTargetTest {
    @Test fun updatingChatBDoesNotChangeChatAOrItsRunSnapshot() {
        val registry = ChatSessionTargetRegistry()
        val targetA = ChatSessionTarget("Suarez1907/TeTi", "main", "project-teti")
        registry["chat-a"] = targetA
        val runSnapshotA = registry.snapshot("chat-a")!!

        registry["chat-b"] = ChatSessionTarget("Suarez1907/Tessera", "main", "project-tessera")
        registry["chat-b"] = ChatSessionTarget("Suarez1907/Tessera", "feature/ui", "project-tessera")

        assertEquals(targetA, registry.snapshot("chat-a"))
        assertEquals(targetA, runSnapshotA)
        assertEquals("Suarez1907/Tessera", registry.snapshot("chat-b")?.repo)
        assertEquals("feature/ui", registry.snapshot("chat-b")?.branch)
    }

    @Test fun registryReturnsDefensiveTargetCopies() {
        val registry = ChatSessionTargetRegistry()
        val original = ChatSessionTarget("org/repo", "main", "project")
        registry["chat"] = original

        val saved = registry.snapshot("chat")!!
        assertEquals(original, saved)
        assertEquals(original, registry.snapshot("chat"))
    }
}
