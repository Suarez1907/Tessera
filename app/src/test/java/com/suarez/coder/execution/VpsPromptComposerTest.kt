package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsPromptComposerTest {
    private val task = "Repo: Suarez1907/Ek-i-yeni. Aşağıdaki 3 hatayı düzelt, sürümü v1.4.2 yap, testleri çalıştır ve PR aç. " +
        "1. buildTopicPageUrl q parametresini siliyor. 2. Bugün sekmesi yavaş. 3. WebView zinciri."

    @Test
    fun singleMessageIsSentAsIs() {
        assertEquals("selam dünya", VpsPromptComposer.compose(listOf(ChatMessage.User("selam dünya"))))
    }

    @Test
    fun followUpCarriesTheUnfinishedTask() {
        val h = listOf(
            ChatMessage.User(task),
            ChatMessage.Assistant("Henüz tamamlanmadı; yazma araçları yok."),
            ChatMessage.User("durum ne"),
            ChatMessage.User("Bu modda", isHarnessInternal = true),
            ChatMessage.User("PR açma ve yazma iznini veriyorum ."),
        )
        val p = VpsPromptComposer.compose(h)
        assertTrue(p.contains("## Asıl görev\n$task"))
        assertTrue(p.contains("- durum ne"))
        assertTrue(p.contains("Henüz tamamlanmadı"))
        assertTrue(p.endsWith("PR açma ve yazma iznini veriyorum ."))
        assertFalse(p.contains("Bu modda"))
    }

    @Test
    fun deliveredPrEndsTheEarlierTask() {
        val h = listOf(
            ChatMessage.User(task),
            ChatMessage.Assistant("Teslimat tamamlandı\nPR: https://github.com/Suarez1907/Ek-i-yeni/pull/27"),
            ChatMessage.User("README'deki yazım hatasını düzelt"),
        )
        assertEquals("README'deki yazım hatasını düzelt", VpsPromptComposer.compose(h))
    }
}
