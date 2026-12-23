package com.suarez.coder.omni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmallTalkTest {
    @Test
    fun aGreetingIsAnsweredWithoutAModel() {
        assertEquals("Merhaba! Ne yapalım?", SmallTalk.replyTo("merhaba"))
        assertEquals("Merhaba! Ne yapalım?", SmallTalk.replyTo("  MERHABA!! 👋 "))
        assertEquals("Selam! Ne yapalım?", SmallTalk.replyTo("@tessera selam"))
        assertEquals("Günaydın! Ne yapalım?", SmallTalk.replyTo("Günaydın"))
        assertEquals("İyi akşamlar! Ne yapalım?", SmallTalk.replyTo("İyi akşamlar hocam"))
        assertEquals("Aleyküm selam! Ne yapalım?", SmallTalk.replyTo("Selamün aleyküm"))
        assertEquals("Hello! What shall we do?", SmallTalk.replyTo("Hello there"))
    }

    @Test
    fun thanksAndGoodbyeAskForNothing() {
        assertEquals("Rica ederim.", SmallTalk.replyTo("Çok teşekkür ederim!"))
        assertEquals("Rica ederim.", SmallTalk.replyTo("merhaba, sağ ol"))
        assertEquals("You're welcome.", SmallTalk.replyTo("thanks a lot"))
        assertEquals("İyi geceler!", SmallTalk.replyTo("Teşekkürler, iyi geceler"))
        assertEquals("Görüşürüz!", SmallTalk.replyTo("görüşürüz"))
    }

    @Test
    fun whateverSaysMoreGoesToTheModel() {
        listOf(
            "merhaba, giriş ekranını düzelt",
            "Selam, şu an hangi modelsin?",
            "selam?",
            "merhaba nasılsın",
            "teşekkürler ama hâlâ çalışmıyor",
            "tamam",
            "evet",
            "devam",
            "çok",
            "@konsey merhaba",
            "merhaba 2",
            "",
            "👋",
        ).forEach { assertNull(it, SmallTalk.replyTo(it)) }
    }
}
