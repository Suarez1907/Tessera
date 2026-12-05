package com.suarez.coder.ui

import com.suarez.coder.bots.ResearcherBotProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerBotsCopyTest {

    @Test
    fun sessionTitlesDropTechnicalPrefixesButKeepTheHumanLine() {
        assertEquals(
            "Oyun seviyeleri",
            readableSessionTitle("Hedef dal: ccr-cb1cf617-73w6ci Oyun seviyeleri"),
        )
        assertEquals(
            "Oyun seviyeleri",
            readableSessionTitle("Hedef dal: feat/ui-redesign — Oyun seviyeleri"),
        )
        assertEquals("Adsız sohbet", readableSessionTitle("Hedef dal: main"))
        assertEquals("Gece taraması", readableSessionTitle("[sched:nightly] **Gece taraması**"))
        assertEquals("Rapor başlığı", readableSessionTitle("## Rapor başlığı"))
    }

    @Test
    fun researchPreviewIsProseWithoutUrlsOrMarkdown() {
        val preview = researchArticlePreview(
            summary = "## Özet\n\nAGSL **önemli** bir gelişme. https://example.com/a  ve https://example.com/b",
            findingsMarkdown = "ham yığın",
        )
        assertTrue(preview.contains("AGSL"))
        assertTrue(preview.contains("önemli"))
        assertFalse(preview.contains("http"))
        assertFalse(preview.contains("**"))
        assertFalse(preview.contains("##"))
    }

    @Test
    fun researcherPromptStaysReadOnlyAndWritesATurkishArticle() {
        val researcher = ResearcherBotProfile.create()
        assertTrue(researcher.readOnly)
        assertFalse(researcher.allowAutoMerge)
        listOf(
            "## Özet",
            "## Öne Çıkan Gelişmeler ve Neden Önemli?",
            "## Projemize Etkisi",
            "## Önerilen Aksiyonlar",
        ).forEach { heading ->
            assertTrue(researcher.roleInstruction.contains(heading))
        }
    }

    @Test
    fun evolutionKpiLabelsUsePlainTurkish() {
        assertEquals("İncelenen oturum", friendlyEvolutionKpiLabel("İncelenen seans"))
        assertEquals("Yönlendirme", friendlyEvolutionKpiLabel("Yönlendirme ayarı"))
        assertEquals("Kural / kalıp", friendlyEvolutionKpiLabel("Derlenmiş kural (\$0) / Genom"))
        assertEquals("Açılan PR", friendlyEvolutionKpiLabel("Açılan / merge edilen PR"))
        assertEquals("Bugünkü harcama", friendlyEvolutionKpiLabel("Bugün"))
    }

    @Test
    fun botTitlesDropSchedulePrefixesAndBoldMarkers() {
        assertEquals("Gece literatür taraması", cleanBotText("[sched:abc-1] **Gece literatür taraması**"))
        assertEquals("Düz başlık", cleanBotText("## Düz başlık"))
    }
}
