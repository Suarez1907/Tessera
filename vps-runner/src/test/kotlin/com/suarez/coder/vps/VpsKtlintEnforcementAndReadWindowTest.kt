package com.suarez.coder.vps

import com.suarez.coder.vps.verify.PromptTestTargets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpsKtlintEnforcementAndReadWindowTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tools(dir: File) =
        VpsLocalTools(
            root = dir,
            commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
            envProvider = { null },
            toolLookup = { false },
        )

    @Test
    fun repoWithoutAnyStyleToolDoesNotEnforceKtlint() {
        val dir = tmp.newFolder("plain")
        File(dir, "app").mkdirs()
        File(dir, "app/build.gradle.kts").writeText("plugins { id(\"com.android.application\") }\n")
        File(dir, ".github/workflows").mkdirs()
        File(dir, ".github/workflows/ci.yml").writeText("jobs:\n  test:\n    steps:\n      - run: ./gradlew test\n")
        assertFalse(tools(dir).repoEnforcesKtlint())
    }

    @Test
    fun workflowCatalogOrModuleBuildMentioningKtlintOrSpotlessEnforcesIt() {
        val wf = tmp.newFolder("wf")
        File(wf, ".github/workflows").mkdirs()
        File(wf, ".github/workflows/lint.yml").writeText("steps:\n  - run: ktlint '**/*.kt'\n")
        assertTrue(tools(wf).repoEnforcesKtlint())

        val catalog = tmp.newFolder("catalog")
        File(catalog, "gradle").mkdirs()
        File(catalog, "gradle/libs.versions.toml").writeText("[plugins]\nspotless = { id = \"com.diffplug.spotless\" }\n")
        assertTrue(tools(catalog).repoEnforcesKtlint())

        val module = tmp.newFolder("module")
        File(module, "core").mkdirs()
        File(module, "core/build.gradle.kts").writeText("plugins { id(\"org.jmailen.kotlinter\") }\n")
        assertTrue(tools(module).repoEnforcesKtlint())
    }

    @Test
    fun bugFixTasksAreRecognisedInTurkishAndEnglishButFeaturesAreNot() {
        assertTrue(VpsWheelJobRunner.isBugFixTask("Aşağıdaki 3 hatayı düzelt, sürümü v1.4.2 yap"))
        assertTrue(VpsWheelJobRunner.isBugFixTask("Uygulama açılışta çöküyor"))
        assertTrue(VpsWheelJobRunner.isBugFixTask("fix the crash in the parser"))
        assertFalse(VpsWheelJobRunner.isBugFixTask("Ayarlar ekranına koyu tema seçeneği ekle"))
    }

    @Test
    fun bareNounHataDoesNotMakeATaskABugFix() {
        assertFalse(VpsWheelJobRunner.isBugFixTask("Hata mesajlarını Türkçeleştir ve ayarlar ekranına ekle"))
        assertFalse(VpsWheelJobRunner.isBugFixTask("Hata kodu tablosunu dokümana yaz"))
        assertTrue(VpsWheelJobRunner.isBugFixTask("Ayrıştırıcıdaki hatayı gider"))
        assertTrue(VpsWheelJobRunner.isBugFixTask("hataları gider, bug raporunu kapat"))
    }

    @Test
    fun testFirstOnlyForUnnamedBugFixesInWritableTasks() {
        val namedFix = "Hatayı düzelt. Testler: ParserCoreTest içinde trimEdges"
        val plainFix = "Ayrıştırıcıdaki hatayı düzelt"
        assertFalse(VpsWheelJobRunner.testFirstApplies(namedFix, readOnly = false))
        assertTrue(VpsWheelJobRunner.testFirstApplies(plainFix, readOnly = false))
        assertFalse(VpsWheelJobRunner.testFirstApplies(plainFix, readOnly = true))
        assertFalse(VpsWheelJobRunner.testFirstApplies("Ayarlar ekranına tema ekle", readOnly = false))
    }

    @Test
    fun namedTestsDirectiveListsEveryTargetInTurkish() {
        val targets =
            PromptTestTargets.Targets(
                classes = listOf("ParserCoreTest"),
                methods = listOf("trims edges"),
                files = emptyList(),
            )
        assertEquals(
            "Bu testlerle puanlanacaksın: ParserCoreTest, trims edges. Aynı ad ve yolla oluştur, beklenen genel API'ye uy.",
            VpsWheelJobRunner.namedTestsDirective(targets),
        )
    }

    @Test
    fun narrowReadRangesAreWidenedForwardAndOthersKept() {
        assertEquals(219, VpsWheelJobRunner.widenReadWindow(100, 130))
        assertEquals(400, VpsWheelJobRunner.widenReadWindow(100, 400))
        assertNull(VpsWheelJobRunner.widenReadWindow(100, null))
        assertEquals(50, VpsWheelJobRunner.widenReadWindow(null, 50))
    }
}

/** Makes [dir] look like a repository that enforces ktlint, so gate tests keep exercising the blocking path. */
internal fun markKtlintEnforced(dir: File) {
    File(dir, "gradle").mkdirs()
    File(dir, "gradle/libs.versions.toml").writeText("[plugins]\nktlint = { id = \"org.jlleitschuh.gradle.ktlint\" }\n")
}
