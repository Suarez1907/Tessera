package com.suarez.coder.vps.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationalChatGuardsTest {
    @Test
    fun `turkish and english code change requests are recognized`() {
        listOf(
            "Fix the null check in ChatStore",
            "Can you change the default timeout to 30 seconds?",
            "Please implement retry with backoff",
            "Open a pull request for this fix",
            "Bu hatayı düzeltir misin?",
            "Şu fonksiyonu refactor et",
            "README'ye yeni bir bölüm ekle",
            "Kodu değiştirip commit at",
            "Yeni bir test yazar mısın?",
            "PR aç lütfen",
            "FIX THE BUG",
            "DÜZELT lütfen",
        ).forEach { assertTrue(it, ConversationalChatGuards.isCodeChangeRequest(it)) }
    }

    @Test
    fun `questions and research are not code change requests`() {
        listOf(
            "Merhaba, nasılsın?",
            "What is the latest Kotlin version?",
            "Kotlin'in son sürümü nedir?",
            "Bu repoda 429 hatasında yedek modele geçiliyor mu?",
            "Is there a fallback for HTTP 429 in this repo?",
            "Explain how the planner works",
            "Search the web for the Gradle 9 release notes",
        ).forEach { assertFalse(it, ConversationalChatGuards.isCodeChangeRequest(it)) }
    }

    @Test
    fun `rejection explains the missing repository or the missing code change`() {
        assertNotNull(ConversationalChatGuards.codingJobRejection(ChatTurnRequest("Fix the bug")))
        assertNotNull(ConversationalChatGuards.codingJobRejection(ChatTurnRequest("Fix the bug", repo = " ")))
        assertNotNull(ConversationalChatGuards.codingJobRejection(ChatTurnRequest("Explain the planner", repo = "owner/repo")))
        assertNull(ConversationalChatGuards.codingJobRejection(ChatTurnRequest("Fix the bug", repo = "owner/repo")))
    }
}
