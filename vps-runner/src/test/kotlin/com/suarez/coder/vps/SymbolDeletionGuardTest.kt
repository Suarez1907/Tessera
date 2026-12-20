package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolDeletionGuardTest {
    @Test
    fun `blocks accidental deletion of pub mod league_report in small Rust lib_rs`() {
        val before =
            """
            pub mod engine;
            pub mod league_report;
            pub mod picks;
            """.trimIndent()
        val after =
            """
            pub mod engine;
            pub mod picks;
            """.trimIndent()

        val result = SymbolDeletionGuard.check("crates/core/src/lib.rs", before, after)
        assertTrue(result.blocked)
        assertTrue(result.removedSymbols.any { it.name == "league_report" })
        assertNotNull(result.message)
        assertTrue(result.message!!.contains("league_report"))

        val reason = SymbolDeletionGuard.rejectionReason("crates/core/src/lib.rs", before, after)
        assertNotNull(reason)
        assertNull(SymbolDeletionGuard.rejectionReason("crates/core/src/lib.rs", before, after, allowDestructiveShrink = true))
    }

    @Test
    fun `allows additive edits in Rust, TypeScript, and Kotlin`() {
        val beforeRs = "pub mod engine;\npub mod league_report;\n"
        val afterRs = "pub mod engine;\npub mod league_report;\npub mod backtest;\n"
        assertFalse(SymbolDeletionGuard.check("src/lib.rs", beforeRs, afterRs).blocked)

        val beforeTs = "export function computeScore() {}\nexport interface MatchRow {}\n"
        val afterTs = "export function computeScore() { return 1; }\nexport interface MatchRow {}\nexport const VERSION = 2;\n"
        assertFalse(SymbolDeletionGuard.check("web/src/score.ts", beforeTs, afterTs).blocked)

        val beforeKt = "class Alpha {}\nobject Beta {}\n"
        val afterKt = "class Alpha { fun x() = 1 }\nobject Beta {}\ninterface Gamma\n"
        assertFalse(SymbolDeletionGuard.check("src/main/kotlin/App.kt", beforeKt, afterKt).blocked)
    }

    @Test
    fun `blocks deleted TypeScript exports and Kotlin top-level classes`() {
        val tsRes =
            SymbolDeletionGuard.check(
                "src/api.ts",
                "export function fetchOdds() {}\nexport class OddsClient {}\n",
                "export function fetchOdds() {}\n",
            )
        assertTrue(tsRes.blocked)
        assertTrue(tsRes.removedSymbols.any { it.name == "OddsClient" })

        val ktRes =
            SymbolDeletionGuard.check(
                "src/main/kotlin/Service.kt",
                "class RunnerService {}\nobject RunnerHelper {}\n",
                "class RunnerService {}\n",
            )
        assertTrue(ktRes.blocked)
        assertTrue(ktRes.removedSymbols.any { it.name == "RunnerHelper" })
    }

    @Test
    fun `renaming a nested Kotlin class does not count as a top-level deletion`() {
        val before = "class Outer {\n    class Inner {}\n    object Helper {}\n}\n"
        val after = "class Outer {\n    class Renamed {}\n    object Helper {}\n}\n"
        assertFalse(SymbolDeletionGuard.check("src/main/kotlin/Outer.kt", before, after).blocked)
        assertNull(SymbolDeletionGuard.rejectionReason("src/main/kotlin/Outer.kt", before, after))
    }

    @Test
    fun `skips test files and new files`() {
        val res =
            SymbolDeletionGuard.check(
                "vps-runner/src/test/kotlin/com/suarez/coder/vps/SampleTest.kt",
                "class SampleTest {}\nclass HelperFixture {}\n",
                "class SampleTest {}\n",
            )
        assertFalse(res.blocked)
        assertNull(SymbolDeletionGuard.rejectionReason("src/lib.rs", null, "pub mod a;\n"))
    }
}
