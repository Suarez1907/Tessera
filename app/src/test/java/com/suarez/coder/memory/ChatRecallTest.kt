package com.suarez.coder.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChatRecallTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val chats =
        linkedMapOf(
            "net" to listOf("İnternet kopunca iş ekranı donuyor, bağlantı gelince sürsün"),
            "price" to listOf("Fiyat tablosunda yalnızca resmi kaynağı olan satırlar kalsın", "tamam"),
            "queue" to listOf("Kuyruktaki işler sunucu kapanınca kayboluyor"),
        )
    private var name: String? = "gemma"
    private var alone = true
    private var works = true
    private val read = ArrayList<String>()

    /** Knows three subjects, in whatever words. */
    private val model =
        object : ChatRecall.Model {
            override fun name() = this@ChatRecallTest.name

            override fun isBestAlone() = alone

            override suspend fun document(text: String): FloatArray? {
                read += text
                return if (works) vector(text) else null
            }

            override suspend fun question(text: String): FloatArray? = vector(text)

            private fun vector(text: String) =
                floatArrayOf(
                    if (listOf("İnternet", "wifi").any { it in text }) 1f else 0.1f,
                    if (listOf("Fiyat", "ücret").any { it in text }) 1f else 0.1f,
                    if (listOf("Kuyruk", "bekleyen görev").any { it in text }) 1f else 0.1f,
                )
        }

    private val file get() = File(tmp.root, "recall.txt")

    private fun recall() = ChatRecall(file, { chats.keys.mapIndexed { n, id -> ChatRecall.Chat(id, 100L + n + chats.getValue(id).size) } }, { chats.getValue(it) }, model)

    @Test
    fun aChatIsFoundInOtherWords() =
        runBlocking {
            val recall = recall()
            assertEquals("nothing read and no word in common", emptyList<String>(), recall.find("wifi gidince takılma"))
            recall.prepare()
            assertEquals("net", recall.find("wifi gidince takılma").first())
            assertEquals("price", recall.find("ücret listesi").first())
            assertEquals("queue", recall.find("bekleyen görevler yok oldu").first())
        }

    @Test
    fun withoutAModelTheBeginningsOfWordsCount() =
        runBlocking {
            name = null
            val recall = recall()
            recall.prepare()
            assertEquals(emptyList<String>(), read)
            assertEquals("another ending", listOf("queue"), recall.find("kuyrukta kaybolan"))
            assertEquals("typed without the Turkish letters", listOf("price"), recall.find("kaynagi olmayan satir"))
            assertEquals(emptyList<String>(), recall.find("zürafa"))
        }

    @Test
    fun aModelThatIsNotBestAloneCountsTogetherWithTheWords() =
        runBlocking {
            alone = false
            val recall = recall()
            recall.prepare()
            assertEquals("the word speaks for one chat and the meaning for another", setOf("net", "queue"), recall.find("wifi, sunucu").take(2).toSet())
        }

    @Test
    fun aMessageIsReadOnlyOnceUntilTheModelChanges() =
        runBlocking {
            recall().prepare()
            assertEquals("a short word says nothing", chats.values.map { it.first() }.reversed().toSet(), read.toSet())
            read.clear()

            val later = recall()
            later.prepare()
            assertEquals(emptyList<String>(), read)
            assertEquals("net", later.find("wifi").first())

            chats["net"] = chats.getValue("net") + "Şimdi de bildirim gelsin istiyorum"
            later.prepare()
            assertEquals(listOf("Şimdi de bildirim gelsin istiyorum"), read)
            read.clear()

            name = "e5"
            later.prepare()
            assertEquals(4, read.size)
            assertTrue(file.readText().startsWith("e5\n"))
        }

    @Test
    fun aCutFileAndAModelThatFailsDoNoHarm() =
        runBlocking {
            recall().prepare()
            file.writeText(file.readText().dropLast(9))
            assertEquals("net", recall().apply { prepare() }.find("wifi").first())

            file.delete()
            works = false
            read.clear()
            val recall = recall()
            recall.prepare()
            assertEquals("it stops at the first message", 1, read.size)
            assertEquals("queue", recall.find("kuyruktaki işler").first())
        }
}
