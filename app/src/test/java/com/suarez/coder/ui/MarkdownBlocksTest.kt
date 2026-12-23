package com.suarez.coder.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownBlocksTest {
    private fun inline(text: String) = parseInlineMarkdown(text, codeColor = Color.Blue, headingSize = 17.sp)

    private fun links(text: String) =
        inline(text).let { s -> s.getLinkAnnotations(0, s.length).map { s.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url } }

    @Test
    fun webLinksOpenAndPlacesInTheRepositoryKeepTheirName() {
        assertEquals(listOf("belge" to "https://a.dev/x?y=1"), links("Bak: [belge](https://a.dev/x?y=1)."))
        assertEquals("Kayıt depo.py içinde (satır 12).", inline("Kayıt [depo.py](gorev/depo.py) içinde (satır 12).").text)
        assertEquals("depo.py", inline("[`depo.py`](gorev/depo.py)").text)
        assertEquals(emptyList<Any>(), links("[depo.py](gorev/depo.py)"))
    }

    @Test
    fun addressesInTheTextAreLinksWithoutThePunctuationBehindThem() {
        assertEquals(listOf("https://github.com/a/b/pull/7" to "https://github.com/a/b/pull/7"), links("PR: https://github.com/a/b/pull/7."))
        assertEquals(2, links("**https://a.dev** ve (https://b.dev)").size)
        assertEquals(emptyList<Any>(), links("`https://a.dev` kod içinde"))
    }

    @Test
    fun onlyWebAddressesOpen() {
        assertEquals(emptyList<Any>(), links("[tıkla](javascript:alert(1)) [dosya](file:///etc/passwd) [ayar](intent://x)"))
        assertEquals("[x] ve [](y) ve [a] (b)", inline("[x] ve [](y) ve [a] (b)").text)
    }

    @Test
    fun aTextIsSplitIntoParagraphsListsTablesAndCode() {
        val md =
            """
            İlk satır
            ikinci satır

            - bir
              devamı
            - iki
              1. iç
            ---
            | Ad | Değer |
            |---|:--:|
            | `a|b` | x \| y |
            | tek |

            ```kotlin
            val a = 1

            val b = 2
            ```
            """.trimIndent()
        assertEquals(
            listOf(
                Block.Text("İlk satır\nikinci satır"),
                Block.Items(0, "- bir devamı\n- iki"),
                Block.Items(1, "1. iç"),
                Block.Rule,
                Block.Table(listOf("Ad", "Değer"), listOf(listOf("`a|b`", "x | y"), listOf("tek", ""))),
                Block.Code("kotlin", "val a = 1\n\nval b = 2"),
            ),
            splitBlocks(md),
        )
    }

    @Test
    fun textThatOnlyLooksLikeAListOrTableStaysText() {
        assertEquals(listOf(Block.Text("-x veya a | b\n2.5 kat")), splitBlocks("-x veya a | b\n2.5 kat"))
        assertEquals(listOf(Block.Code("", "- a\n| b |")), splitBlocks("```\n- a\n| b |"))
    }
}
