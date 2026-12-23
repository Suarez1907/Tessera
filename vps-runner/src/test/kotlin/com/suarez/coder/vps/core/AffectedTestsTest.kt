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
        val plan = affected.plans(repo.toolbox.changedPaths()).single()
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest'", plan.commandFor(emptyList()))
    }

    @Test
    fun compilesUsersWhenADeclarationChanged() {
        repo.write("app/src/main/kotlin/a/Screen.kt", "package a\n\nclass Screen(val price: Price)\n")
        repo.commit()
        repo.write("core/src/main/kotlin/a/Price.kt", "package a\n\nclass Price(val cents: Long) {\n    fun euros(): Int = 1\n}\n")
        val plan = affected.plans(repo.toolbox.changedPaths()).single()
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest' :app:compileDebugUnitTestKotlin", plan.commandFor(emptyList()))
    }

    /** Measured: a changed local variable of an object in :core had the whole Android app compiled, which took minutes. */
    @Test
    fun usersAreCompiledOnlyWhenTheyCallWhatChanged() {
        repo.write("app/src/main/kotlin/a/Screen.kt", "package a\n\nclass Screen {\n    val euros = Price(1).euros()\n}\n")
        repo.write("core/src/main/kotlin/a/Rates.kt", "package a\n\nobject Rates {\n    fun rate(day: Int): Int {\n        var sum = 1\n        return sum\n    }\n\n    fun tax(): Int = 1\n}\n")
        repo.commit()

        fun commandAfter(text: String): String {
            repo.write("core/src/main/kotlin/a/Rates.kt", text)
            return affected.plans(listOf("core/src/main/kotlin/a/Rates.kt")).single().commandFor(emptyList())!!
        }
        val before = repo.read("core/src/main/kotlin/a/Rates.kt")
        assertEquals("a local variable", "./gradlew :core:testClasses", commandAfter(before.replace("var sum = 1", "var sum = 2")))
        assertEquals("a function the app does not call", "./gradlew :core:testClasses", commandAfter(before.replace("day: Int", "day: Long")))
        repo.write("app/src/main/kotlin/a/Screen.kt", "package a\n\nclass Screen {\n    val rate = Rates.rate(1)\n}\n")
        assertEquals("./gradlew :core:testClasses :app:compileDebugUnitTestKotlin", commandAfter(before.replace("day: Int", "day: Long")))
        assertEquals("its body only", "./gradlew :core:testClasses", commandAfter(before.replace("return sum", "return sum + 1")))
        assertEquals("a function that is gone", "./gradlew :core:testClasses :app:compileDebugUnitTestKotlin", commandAfter(before.replace("fun rate", "fun rates")))
    }

    @Test
    fun compilesAModuleWithoutMatchingTests() {
        assertEquals("./gradlew :app:compileDebugUnitTestKotlin", affected.plans(listOf("app/src/main/kotlin/a/Screen.kt")).single().commandFor(emptyList()))
    }

    @Test
    fun aCheckTheModelPassedIsNotRepeated() {
        val plan = affected.plans(listOf("core/src/main/kotlin/a/Price.kt")).single()
        assertNull(plan.commandFor(listOf("./gradlew :core:test :server:test 2>&1 | tail -5")))
        assertEquals("./gradlew :server:test --tests '*.InvoiceTest'", plan.commandFor(listOf("./gradlew :core:test --tests \"a.PriceTest\"")))
        assertEquals("./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest'", plan.commandFor(listOf("./gradlew :core:test --tests '*.OtherTest'")))
    }

    @Test
    fun testClassesThatPassedAreLeftOut() {
        val plan = affected.plans(listOf("core/src/main/kotlin/a/Price.kt")).single()
        assertEquals("./gradlew :server:test --tests '*.InvoiceTest'", plan.commandFor(emptyList(), setOf(":core:test PriceTest")))
        assertEquals("the same name in another module", "./gradlew :core:test --tests '*.PriceTest' :server:test --tests '*.InvoiceTest'", plan.commandFor(emptyList(), setOf(":server:test PriceTest")))
        assertNull(plan.commandFor(emptyList(), setOf(":core:test PriceTest", ":server:test InvoiceTest")))
    }

    @Test
    fun aCentralClassIsTestedWhereTheChangeIs() {
        repo.write("app/src/main/kotlin/a/Model.kt", "package a\n\nclass Model {\n    fun load() = 1\n\n    fun save(): Int {\n        return 2\n    }\n}\n")
        for (n in 10..30) repo.write("app/src/test/kotlin/a/Screen${n}Test.kt", test("Screen${n}Test", if (n == 28) "Model().save()" else "Model()"))
        repo.write("app/src/test/kotlin/a/ModelTest.kt", test("ModelTest", "Model()"))
        repo.commit()
        repo.write("app/src/main/kotlin/a/Model.kt", "package a\n\nclass Model {\n    fun load() = 1\n\n    fun save(): Int {\n        return 3\n    }\n}\n")
        val command = affected.plans(repo.toolbox.changedPaths()).single().commandFor(emptyList())!!
        val classes = Regex("""\*\.(\w+)""").findAll(command).map { it.groupValues[1] }.toList()
        assertEquals("Android tests start slowly, so there are few of them", 8, classes.size)
        assertTrue(command, "ModelTest" in classes && "Screen28Test" in classes)
    }

    @Test
    fun aWholeAndroidSuiteIsCutToTheTestsThatMentionTheChange() {
        for (n in 1..12) repo.write("app/src/test/kotlin/a/Screen${n}Test.kt", test("Screen${n}Test", if (n in 3..4) "Price(1)" else "Unrelated()"))
        repo.commit()
        val changed = listOf("core/src/main/kotlin/a/Price.kt")
        val cut = affected.withoutWholeAndroidSuites("cd . && ./gradlew :core:test :app:testDebugUnitTest --console=plain 2>&1 | tail -60", changed)!!
        assertEquals("cd . && ./gradlew :core:test :app:testDebugUnitTest --tests '*.Screen3Test' --tests '*.Screen4Test' --console=plain 2>&1 | tail -60", cut.command)
        assertEquals(mapOf(":app" to listOf("Screen3Test", "Screen4Test")), cut.testClasses)

        assertEquals("./gradlew :app:compileDebugUnitTestKotlin", affected.withoutWholeAndroidSuites("./gradlew :app:test", listOf("core/src/main/kotlin/a/Unknown.kt"))!!.command)
        for (command in listOf("./gradlew :core:test", "./gradlew :app:testDebugUnitTest --tests '*Screen1Test'", "./gradlew :app:assembleDebug", "rg testDebugUnitTest")) {
            assertNull(command, affected.withoutWholeAndroidSuites(command, changed))
        }
        assertNull("nothing is changed yet", affected.withoutWholeAndroidSuites("./gradlew :app:testDebugUnitTest", emptyList()))
    }

    @Test
    fun aSmallAndroidSuiteRunsWhole() {
        repo.write("app/src/test/kotlin/a/ScreenTest.kt", test("ScreenTest", "Unrelated()"))
        assertNull(affected.withoutWholeAndroidSuites("./gradlew :app:testDebugUnitTest", listOf("core/src/main/kotlin/a/Price.kt")))
    }

    @Test
    fun documentsNeedNoTests() {
        assertEquals(emptyList<AffectedTests.Plan>(), affected.plans(listOf("README.md", "docs/a.md")))
        assertEquals(emptyList<AffectedTests.Plan>(), affected.plans(listOf("bench/run.sh")))
    }

    @Test
    fun describesTheBuildInOneLine() {
        val line = affected.describe()
        assertEquals("the same text on every call keeps the prompt cache", line, affected.describe())
        listOf(":core", ":server", ":app", "./gradlew").forEach { assertTrue("$it in: $line", it in line) }
        assertFalse(line.contains("\n"))
    }

    private val cargo by lazy { FakeCargo(repo.root.resolve("backend")).crate("kore", tests = listOf("price_tests", "other")).crate("api", uses = listOf("kore"), root = "bin", tests = listOf("settings")).crate("tools") }
    private val withRust by lazy { AffectedTests(repo.root) { cargo.answer(it) ?: repo.tools.runCommand(it).output } }

    private fun rustWorkspace() {
        val tests = "\n#[cfg(test)]\nmod tests {\n    #[test]\n    fn t() {}\n}\n"
        repo.write("backend/Cargo.toml", "[workspace]\nmembers = [\"crates/*\"]\n")
        repo.write("backend/config/weights.toml", "home = 1\n")
        repo.write("backend/crates/kore/Cargo.toml", "[package]\nname = \"kore\"\n")
        repo.write("backend/crates/kore/src/lib.rs", "pub mod order;\npub mod price;\npub mod rest;\n")
        repo.write("backend/crates/kore/src/price.rs", "pub fn net_price() -> u32 {\n    1\n}\n$tests")
        repo.write("backend/crates/kore/src/order.rs", "use crate::price::net_price;\n$tests")
        repo.write("backend/crates/kore/src/rest.rs", "pub fn rest() {}\n$tests")
        repo.write("backend/crates/kore/tests/price_tests.rs", "use kore::price;\n\n#[test]\nfn t() {}\n")
        repo.write("backend/crates/kore/tests/other.rs", "#[test]\nfn o() {}\n")
        repo.write("backend/crates/api/src/main.rs", "use kore::price;\n\nfn main() {}\n")
        repo.write("backend/crates/api/tests/settings.rs", "#[test]\nfn reads() {\n    include_str!(\"../../../config/weights.toml\");\n}\n")
        repo.write("backend/crates/tools/src/lib.rs", "// says price, but does not use the crate\n$tests")
        repo.commit()
    }

    private fun rust(vararg changed: String) = withRust.plans(changed.toList()).single().commandFor(emptyList())!!.replace("cargo test -q --manifest-path backend/Cargo.toml ", "")

    @Test
    fun aRustChangeRunsTheTestsOfItsModuleAndOfThoseThatUseIt() {
        rustWorkspace()
        assertEquals("-p api --no-run && -p kore --no-fail-fast --lib -- order:: price:: && -p kore --no-fail-fast --test price_tests", rust("backend/crates/kore/src/price.rs"))
        assertEquals("-p kore --no-fail-fast --test other", rust("backend/crates/kore/tests/other.rs"))
        assertEquals("a file that the code reads", "-p api --no-fail-fast --test settings", rust("backend/config/weights.toml"))
        assertEquals("-p api --no-run && -p kore --no-run && -p tools --no-run", rust("backend/Cargo.lock"))
        assertEquals("-p kore --no-run", rust("backend/crates/kore/Cargo.toml"))
        assertEquals(emptyList<AffectedTests.Plan>(), withRust.plans(listOf("backend/README.md")))
    }

    @Test
    fun rustTestsThatTheModelRanAreNotRepeated() {
        rustWorkspace()
        val plan = withRust.plans(listOf("backend/crates/kore/src/price.rs")).single()
        assertEquals("cargo test -q --manifest-path backend/Cargo.toml -p api --no-run", plan.commandFor(listOf("cd backend && cargo test -p kore 2>&1 | tail -5")))
        assertNull(plan.commandFor(listOf("cd backend && cargo test")))
        assertNull(plan.commandFor(listOf(plan.commandFor(emptyList())!!)))
        assertEquals("one test says little", plan.commandFor(emptyList()), plan.commandFor(listOf("cd backend && cargo test net_price")))
    }

    @Test
    fun aChangeInTwoBuildsHasAPlanForEach() {
        rustWorkspace()
        val plans = withRust.plans(listOf("backend/crates/kore/tests/other.rs", "core/src/main/kotlin/a/Price.kt"))
        assertEquals(listOf("./gradlew", ""), plans.map { it.runner })
    }

    @Test
    fun saysHowToRunOneRustTest() {
        rustWorkspace()
        val text = withRust.describe()
        assertTrue(text, "backend/ is a Rust workspace with the crates api, kore, tools." in text)
        assertTrue(text, "cargo test -q --manifest-path backend/Cargo.toml -p kore --lib -- module_name::" in text)
        assertEquals("nothing to say without cargo", affected.describe(), AffectedTests(repo.root) { if ("cargo" in it) "" else repo.tools.runCommand(it).output }.describe())
    }

    @Test
    fun knowsOtherBuildTools() {
        repo.write("backend/Cargo.toml", "[package]\nname = \"b\"\n")
        repo.write("backend/src/lib.rs", "pub fn f() {}\n")
        val withoutCargo = AffectedTests(repo.root) { if ("cargo" in it) "" else repo.tools.runCommand(it).output }
        assertEquals("cargo test -q --manifest-path backend/Cargo.toml", withoutCargo.plans(listOf("backend/src/lib.rs")).single().commandFor(emptyList()))
        repo.write("tools/calc.py", "def f(): pass\n")
        repo.write("tools/test_calc.py", "from calc import f\n")
        repo.write("tools/test_other.py", "import other\n")
        assertEquals("python3 -m pytest -q 'tools/test_calc.py'", affected.plans(listOf("tools/calc.py")).single().commandFor(emptyList()))
        repo.write("web/package.json", """{"scripts": {"test": "vitest"}}""")
        repo.write("web/node_modules/x/index.js", "")
        assertEquals("a test runner that watches the files would never end", "CI=1 npm test --silent --prefix web", affected.plans(listOf("web/src/a.ts")).single().commandFor(emptyList()))
    }
}
