package com.suarez.coder.council

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.KonseyVerdictCard
import com.suarez.coder.ui.parseInlineMarkdown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class KonseyVerdictMarkdownUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun parseInlineMarkdownRendersBoldAndBulletsWithoutLiteralStars() {
        val raw = "* **Güvenlik Mutabakatı:** Tüm üyeler onayladı.\n* **Maliyet Riski:** *Önbellek* korunmalı."
        val annotated = parseInlineMarkdown(raw, codeColor = Color.Blue, headingSize = 16.sp)
        val rendered = annotated.text

        assertFalse("Literal '* **' markdown must not remain: $rendered", rendered.contains("**"))
        assertFalse("Leading '* ' bullet must convert to clean bullet: $rendered", rendered.contains("\n* "))
        assertFalse(rendered.startsWith("* "))
        assertTrue(rendered.contains("• Güvenlik Mutabakatı:"))
        assertTrue(rendered.contains("• Maliyet Riski:"))
        assertTrue(annotated.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold })
    }

    @Test
    fun konseyVerdictCardRendersConsensusSummaryAndRisksWithoutRawMarkdownStars() {
        val verdict =
            ChairmanVerdict(
                verdictId = "v-md-1",
                agendaId = "ag-1",
                topic = "Önbellek Mimari Kararı",
                chairmanModelKey = "anthropic/claude-opus-4.6",
                chairmanDisplayName = "Claude Opus 4.6",
                rawMarkdown = "",
                recommendation = "1. **Önek Korunumu:** Immutable prefix sabit kalsın.",
                consensusSummary = "* **Oy Birliği:** 4 üye KV-cache stratejisinde birleşti.\n* **İtirazlar:** Gecikme riski düşürüldü.",
                openRisks =
                    listOf(
                        "* **Kış Soğuma Riski:** 5 dakika sonrası yeniden ısınma gerekir.",
                        "**Gizlilik Kontrolü:** Maskeler diske yazılmamalı.",
                    ),
                aggregateRankings = emptyList(),
                labelToSeatId = emptyMap(),
                consensusState = ConsensusState.DRAFT_VERDICT,
            )

        compose.setContent {
            CoderTheme("spatial") {
                KonseyVerdictCard(
                    verdict = verdict,
                    isDark = false,
                    onApprove = {},
                    onRevise = {},
                    onSendToKodcu = {},
                )
            }
        }
        compose.waitForIdle()

        compose.onAllNodesWithText("Oy Birliği:", substring = true)[0].assertIsDisplayed()
        compose.onAllNodesWithText("Kış Soğuma Riski:", substring = true)[0].assertIsDisplayed()
        compose.onAllNodesWithText("Gizlilik Kontrolü:", substring = true)[0].assertIsDisplayed()
        assertTrue(
            compose.onAllNodesWithText("**", substring = true).fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            compose.onAllNodesWithText("* **", substring = true).fetchSemanticsNodes().isEmpty(),
        )
    }
}
