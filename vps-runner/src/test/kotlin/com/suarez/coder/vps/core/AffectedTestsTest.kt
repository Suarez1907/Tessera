package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AffectedTestsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }
    private val affected by lazy { AffectedTests(repo.root) { repo.tools.runCommand(it).output } }

    private fun test(
        name: String,
        body: String,
    ) = "package a\n\nclass $name {\n    @Test\n    fun t() {\n        $body\n    }\n}\n"

    @Before
    fun modules() {
        repo.gradlew("exit 0")
        repo.write("core/build.gradle.kts", "plugins { kotlin(\"jvm\") }\n")
        repo.write("server/build.gradle.kts", "dependencies { implementation(project(\":core\")) }\n")
        repo.write("app/build.gradle.kts", "plugins { id(\"com.android.application\") }\ndependencies { implementation(project(\":core\")) }\n")
        repo.write("core/src/main/kotlin/a/Price.kt", "package a\n\nclass Price(val cents: Int) {\n    fun euros(): Int = cents / 100\n}\n")
        repo.write("core/src/test/kotlin/a/PriceTest.kt", test("PriceTest", "Price(1)"))
        repo.write("core/src/test/kotlin/a/OtherTest.kt", test("OtherTest", "Unrelated(1)"))
        repo.write("core/src/test/kotlin/a/PriceFakes.kt", "package a\n\nclass PriceFakes(val p: Price)\n")
        repo.write("server/src/test/kotlin/a/InvoiceTest.kt", test("InvoiceTest", "Invoice(Price(1))"))
        repo.write("app/src/main/kotlin/a/Screen.kt", "class Screen\n")
        repo.commit()
    }

    @Test
    fun theWarmUpCompilesEveryModuleThatIsQuickToTest() {
        repo.write("server/src/main/kotlin/a/Invoice.kt", "class Invoice\n")
        repo.write("docs/build.gradle.kts", "// no sources\n")
        assertEquals(":core:testClasses :server:testClasses", AffectedTests.warmUpTasks(repo.root))
        assertEquals("", AffectedTests.warmUpTasks(tmp.newFolder("empty")))
        val named = listOf("README.md", "app/src/main/kotlin/a/Screen.kt")
        assertEquals(":core:testClasses :server:testClasses :app:compileDebugUnitTestKotlin", AffectedTests.warmUpTasks(repo.root, named))
    }

    @Test
    fun picksTheTestsThatMentionTheChange() {
        repo.write("core/src/main/kotlin/a/Price.kt", "package a\n\nclass Price(val cents: Int) {\n    fun euros(): Int = cents / 100\n    fun more() = 1\n}\n")
        val plan = affected.plan(repo.toolbox.changedPaths())!!
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest'", plan.commandFor(emptyList()))
    }

    @Test
    fun compilesUsersWhenADeclarationChanged() {
        repo.write("core/src/main/kotlin/a/Price.kt", "package a\n\nclass Price(val cents: Long) {\n    fun euros(): Int = 1\n}\n")
        val plan = affected.plan(repo.toolbox.changedPaths())!!
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest' :app:compileDebugUnitTestKotlin", plan.commandFor(emptyList()))
    }

    @Test
    fun compilesAModuleWithoutMatchingTests() {
        assertEquals("./gradlew :app:compileDebugUnitTestKotlin", affected.plan(listOf("app/src/main/kotlin/a/Screen.kt"))!!.commandFor(emptyList()))
    }

    @Test
    fun aCheckTheModelPassedIsNotRepeated() {
        val plan = affected.plan(listOf("core/src/main/kotlin/a/Price.kt"))!!
        assertNull(plan.commandFor(listOf("./gradlew :core:test :server:test 2>&1 | tail -5")))
        assertEquals("./gradlew :server:test --tests '*.InvoiceTest'", plan.commandFor(listOf("./gradlew :core:test --tests \"a.PriceTest\"")))
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest'", plan.commandFor(listOf("./gradlew :core:test --tests '*.OtherTest'")))
    }

    @Test
    fun documentsNeedNoTests() {
        assertNull(affected.plan(listOf("README.md", "docs/a.md")))
        assertNull(affected.plan(listOf("bench/run.sh")))
    }

    @Test
    fun describesTheBuildInOneLine() {
        val line = affected.describe()
        assertEquals("the same text on every call keeps the prompt cache", line, affected.describe())
        listOf(":core", ":server", ":app", "./gradlew").forEach { assertTrue("$it in: $line", it in line) }
        assertFalse(line.contains("\n"))
    }

    @Test
    fun knowsOtherBuildTools() {
        repo.write("backend/Cargo.toml", "[package]\nname = \"b\"\n")
        repo.write("backend/src/lib.rs", "pub fn f() {}\n")
        assertEquals("cargo test --quiet --manifest-path backend/Cargo.toml", affected.plan(listOf("backend/src/lib.rs"))!!.commandFor(emptyList()))
        repo.write("tools/calc.py", "def f(): pass\n")
        repo.write("tools/test_calc.py", "from calc import f\n")
        repo.write("tools/test_other.py", "import other\n")
        assertEquals("python3 -m pytest -q 'tools/test_calc.py'", affected.plan(listOf("tools/calc.py"))!!.commandFor(emptyList()))
    }
}
