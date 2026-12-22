package com.suarez.coder.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatComposerStateTest {

    @Test
    fun idleEmptyComposerCannotSendAndAllowsAttachments() {
        val state = chatComposerState(text = "", hasAttachments = false, running = false)
        assertEquals(
            ChatComposerState(sendEnabled = false, showStop = false, showRedirect = false, attachmentsEnabled = true),
            state,
        )
    }

    @Test
    fun whitespaceOnlyDraftIsTreatedAsEmpty() {
        val state = chatComposerState(text = "   \n\t", hasAttachments = false, running = false)
        assertEquals(false, state.sendEnabled)
    }

    @Test
    fun idleDraftOrAttachmentEnablesSend() {
        assertEquals(true, chatComposerState("merhaba", hasAttachments = false, running = false).sendEnabled)
        assertEquals(true, chatComposerState("", hasAttachments = true, running = false).sendEnabled)
    }

    @Test
    fun runningReplacesSendWithStopAndLocksAttachments() {
        val blank = chatComposerState(text = "", hasAttachments = true, running = true)
        assertEquals(false, blank.sendEnabled)
        assertEquals(true, blank.showStop)
        assertEquals(false, blank.showRedirect)
        assertEquals(false, blank.attachmentsEnabled)
    }

    @Test
    fun runningWithDraftShowsRedirectAlongsideStop() {
        val state = chatComposerState(text = "şuna da bak", hasAttachments = false, running = true)
        assertEquals(false, state.sendEnabled)
        assertEquals(true, state.showStop)
        assertEquals(true, state.showRedirect)
        assertEquals(false, state.attachmentsEnabled)
    }

    @Test
    fun aJobOnTheRunnerTakesPicturesToo() {
        assertEquals(true, chatComposerState("", hasAttachments = false, running = true, jobListens = true).attachmentsEnabled)
        assertEquals(false, chatComposerState("", hasAttachments = false, running = true, jobListens = true).showRedirect)
        assertEquals(true, chatComposerState("", hasAttachments = true, running = true, jobListens = true).showRedirect)
    }

    @Test
    fun whitespaceDraftDuringRunDoesNotShowRedirect() {
        val state = chatComposerState(text = "  ", hasAttachments = false, running = true)
        assertEquals(false, state.showRedirect)
    }
}
