package com.suarez.coder.ui

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.media.ImagePrep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Üç sohbet yüzeyinde ortak ek/export sözleşmesi:
 * - Fotoğraf sınırı 10 (tek kaynak: [ImagePrep.MAX_IMAGES]).
 * - Transcript Markdown biçimlendirme yardımcısı.
 * - Kaynak kablolaması: üç yüzey de fotoğraf ve belge seçici ile paylaşımı kullanır; Konsey ve Botlar ortak [ChatAttachmentBar] ile.
 */
class ChatAttachmentAndTranscriptTest {
    private fun repoRoot(): File {
        var cur: File? = File(".").canonicalFile
        while (cur != null) {
            if (File(cur, "app/src/main/java/com/suarez/coder/ui/ChatScreen.kt").exists()) return cur
            cur = cur.parentFile
        }
        error("Repo root bulunamadı: ${File(".").canonicalPath}")
    }

    @Test
    fun photo_limit_is_ten_and_room_message_matches() {
        assertEquals(10, ImagePrep.MAX_IMAGES)
        assertNull(photoRoomMessage(0))
        assertNull(photoRoomMessage(9))
        assertTrue(photoRoomMessage(10)!!.contains("10"))
        assertTrue(photoRoomMessage(11)!!.contains("10"))
    }

    @Test
    fun transcript_markdown_formatting_includes_roles_and_images() {
        val markdown =
            ChatTranscriptExporter.formatMarkdown(
                "Test Sohbeti",
                listOf(
                    ChatMessage.User("merhaba", images = listOf("/tmp/a.jpg", "/tmp/b.jpg")),
                    ChatMessage.Assistant("selam", model = "gemini-test"),
                    ChatMessage.Notice("bilgi notu"),
                    ChatMessage.ToolResult("c1", "read_file", "içerik"),
                ),
            )
        assertTrue(markdown.startsWith("# Test Sohbeti"))
        assertTrue(markdown.contains("## Kullanıcı"))
        assertTrue(markdown.contains("merhaba"))
        assertTrue(markdown.contains("2 görsel eki"))
        assertTrue(markdown.contains("## Asistan (gemini-test)"))
        assertTrue(markdown.contains("selam"))
        assertTrue(markdown.contains("bilgi notu"))
        assertTrue(markdown.contains("Araç sonucu: read_file"))
    }

    @Test
    fun konsey_and_bot_room_transcript_formatting() {
        val konsey =
            ChatTranscriptExporter.formatKonseyMarkdown(
                "Gündem X",
                listOf("Üye A" to "görüş", "Başkan" to "karar"),
            )
        assertTrue(konsey.contains("# Konsey"))
        assertTrue(konsey.contains("Gündem X"))
        assertTrue(konsey.contains("## Üye A"))

        val botRoom =
            ChatTranscriptExporter.formatBotRoomMarkdown(
                listOf("@bot" to "rapor"),
            )
        assertTrue(botRoom.contains("# Bot Grup Odası"))
        assertTrue(botRoom.contains("## @bot"))
        assertTrue(botRoom.contains("rapor"))
    }

    @Test
    fun all_three_surfaces_wire_attachment_bar_and_transcript_share() {
        val root = File(repoRoot(), "app/src/main/java/com/suarez/coder/ui")
        val chat = File(root, "ChatScreen.kt").readText()
        val konsey = File(root, "KonseyScreen.kt").readText()
        val bots = File(root, "BotsScreen.kt").readText()
        val attachments = File(root, "ChatAttachments.kt").readText()
        val vm = (java.io.File(File(root, "ChatViewModel.kt").path).parentFile.listFiles { f -> (f.name.startsWith("ChatViewModel") || f.name.endsWith("Controller.kt")) && f.name.endsWith(".kt") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() })

        // Ortak bileşen: 10 fotoğraf + OpenMultipleDocuments + FileProvider paylaşımı.
        assertTrue(attachments.contains("ChatAttachmentBar"))
        assertTrue(attachments.contains("PickMultipleVisualMedia(ImagePrep.MAX_IMAGES)"))
        assertTrue(attachments.contains("OpenMultipleDocuments"))
        assertTrue(attachments.contains("FileProvider.getUriForFile"))
        assertTrue(attachments.contains("DOCUMENT_MIME_TYPES"))

        // Konsey ve Botlar ortak çubuğu kullanır. Sohbetin yazma alanında ekleme düğmeleri kendi satırındadır, paylaşım üst menüdedir.
        assertTrue(chat.contains("PickMultipleVisualMedia(") && chat.contains("OpenMultipleDocuments"))
        assertTrue(konsey.contains("ChatAttachmentBar("))
        assertTrue(bots.contains("ChatAttachmentBar("))

        // Transcript paylaşımı üç yüzeyde de VM üzerinden.
        assertTrue(vm.contains("fun shareChatTranscript()") || vm.contains("fun ChatViewModel.shareChatTranscript()"))
        assertTrue(vm.contains("fun shareKonseyTranscript()") || vm.contains("fun ChatViewModel.shareKonseyTranscript()"))
        assertTrue(vm.contains("fun shareBotRoomTranscript(") || vm.contains("fun ChatViewModel.shareBotRoomTranscript("))
        assertTrue(chat.contains("vm.shareChatTranscript()"))
        assertTrue(konsey.contains("vm.shareKonseyTranscript()"))
        assertTrue(bots.contains("vm.shareBotRoomTranscript("))

        // Belge ekleme üç yüzeyde de VM.addDocuments'a bağlı.
        assertTrue(chat.contains("vm.addDocuments("))
        assertTrue(konsey.contains("vm.addDocuments("))
        assertTrue(bots.contains("vm.addDocuments("))
    }

    @Test
    fun free_tier_status_has_no_secret_field_and_event_parser_ignores_keys() {
        val fields = FreeTierPoolStatus::class.java.declaredFields.map { it.name }
        assertTrue(
            fields.none {
                it.contains("apiKey", ignoreCase = true) || it.contains("token", ignoreCase = true) ||
                    it.contains("secret", ignoreCase = true)
            },
        )

        val root = File(repoRoot(), "app/src/main/java/com/suarez/coder/ui")
        val vm = (java.io.File(File(root, "ChatViewModel.kt").path).parentFile.listFiles { f -> (f.name.startsWith("ChatViewModel") || f.name.endsWith("Controller.kt")) && f.name.endsWith(".kt") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() })
        assertTrue(vm.contains("val freeTierPoolStatus: StateFlow<FreeTierPoolStatus>"))
        assertTrue(vm.contains("\"free_tier\", \"free_tier_rotate\""))
        assertTrue(vm.contains("fun ChatViewModel.applyFreeTierEvent("))
        // Olay ayrıştırıcı anahtar alanını okumamalı.
        val parser = vm.substringAfter("internal fun ChatViewModel.applyFreeTierEvent(").substringBefore("private fun recordBenchmarkSummary")
        assertTrue(!parser.contains("optString(\"apiKey\")"))
        assertTrue(!parser.contains("optString(\"token\")"))
    }
}
