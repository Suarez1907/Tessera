package com.suarez.coder.agent

import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadOnlySessionIntentTest {
    @Test
    fun followUpInheritsWriteIntentOfUnfinishedTask() {
        val h = listOf(
            ChatMessage.User("Aşağıdaki 3 hatayı düzelt ve PR aç"),
            ChatMessage.Assistant("İnceliyorum"),
            ChatMessage.User("durum ne"),
        )
        assertTrue(ReadOnlyMismatchRecovery.sessionWriteIntent(h, "durum ne"))
    }

    @Test
    fun deliveredPrStopsTheLookback() {
        val h = listOf(
            ChatMessage.User("hatayı düzelt"),
            ChatMessage.Assistant("Teslimat tamamlandı\nPR: https://github.com/a/b/pull/3"),
            ChatMessage.User("bu fonksiyon ne yapıyor"),
        )
        assertFalse(ReadOnlyMismatchRecovery.sessionWriteIntent(h, "bu fonksiyon ne yapıyor"))
    }

    @Test
    fun getOnlyRefusalCountsAsMismatch() {
        assertTrue(ReadOnlyMismatchRecovery.isMismatch("Bu modda yalnızca GET istekleri yapılabilir.", writeIntent = true, readOnly = true))
        assertTrue(ReadOnlyMismatchRecovery.isMismatch("Bu oturumda yalnızca okuma açık", writeIntent = true, readOnly = true))
    }
}
