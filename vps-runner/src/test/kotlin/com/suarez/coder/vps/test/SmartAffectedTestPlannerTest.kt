package com.suarez.coder.vps.test

import com.suarez.coder.vps.graph.CallGraphImpactAnalyzer
import com.suarez.coder.vps.verify.IncrementalTestSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class SmartAffectedTestPlannerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var worktree: Path
    private lateinit var planner: SmartAffectedTestPlanner

    @Before
    fun setUp() {
        worktree = tempFolder.root.toPath()
        planner = SmartAffectedTestPlanner(
            callGraph = CallGraphImpactAnalyzer(),
            testSelector = IncrementalTestSelector(),
        )
    }

    @Test
    fun `kotlin transitive call graph test targeting`() {
        val foo = createKotlinFile("Foo", "fun bar() = 1")
        val baz = createKotlinFile("Baz", "fun qux() = Foo().bar()")
        val fooTest = createKotlinTestFile("FooTest", "fun testBar() { assertEquals(1, Foo().bar()) }")
        val bazTest = createKotlinTestFile("BazTest", "fun testQux() { assertEquals(1, Baz().qux()) }")

        val plan = planner.plan(worktree, listOf(foo))

        assertFalse(plan.isFullSuite)
        assertTrue(plan.command.contains(":test"))
        assertTrue(plan.command.contains("--tests"))
        assertTrue(plan.planSummary.contains("TARGETED"))
    }

    @Test
    fun `rust crate module test targeting`() {
        val libRs = worktree.resolve("src/lib.rs")
        libRs.parent.toFile().mkdirs()
        libRs.toFile().writeText(
            """
            pub fn add(a: i32, b: i32) -> i32 { a + b }
            #[cfg(test)]
            mod tests {
                #[test]
                fn test_add() { assert_eq!(add(1, 2), 3); }
            }
            """.trimIndent(),
        )
        val cargoToml = worktree.resolve("Cargo.toml")
        cargoToml.toFile().writeText("[package]\nname = \"demo\"\nversion = \"0.1.0\"\n")

        val plan = planner.plan(worktree, listOf(libRs))

        assertFalse(plan.isFullSuite)
        assertTrue(plan.command.contains("cargo test"))
        assertTrue(plan.planSummary.contains("TARGETED"))
    }

    @Test
    fun `full suite fallback on build gradle kts change`() {
        val buildFile = worktree.resolve("app/build.gradle.kts")
        buildFile.parent.toFile().mkdirs()
        buildFile.toFile().writeText("plugins { id(\"com.android.application\") }")

        val plan = planner.plan(worktree, listOf(buildFile))

        assertTrue(plan.isFullSuite)
        assertTrue(plan.command.contains(":test"))
        assertTrue(plan.planSummary.contains("FULL"))
        assertTrue(plan.planSummary.contains("shared build/config"))
    }

    @Test
    fun `full suite fallback on cargo toml change`() {
        val cargoToml = worktree.resolve("Cargo.toml")
        cargoToml.toFile().writeText("[package]\nname = \"demo\"\nversion = \"0.1.0\"\n")

        val plan = planner.plan(worktree, listOf(cargoToml))

        assertTrue(plan.isFullSuite)
        assertEquals("cargo test", plan.command)
        assertTrue(plan.planSummary.contains("FULL"))
    }

    @Test
    fun `full suite fallback when affected count exceeds max`() {
        val files = (1..15).map { i ->
            createKotlinFile("Class$i", "fun method$i() = $i")
        }
        val dependent = createKotlinFile("Dependent", "fun use() = Class1().method1()")

        val plan = planner.plan(worktree, files + dependent)

        assertTrue(plan.isFullSuite)
        assertTrue(plan.planSummary.contains("exceeds maxTargetedTests"))
    }

    private fun createKotlinFile(className: String, body: String): Path {
        val file = worktree.resolve("src/main/kotlin/com/example/$className.kt")
        file.parent.toFile().mkdirs()
        file.toFile().writeText(
            """
            package com.example
            class $className {
                $body
            }
            """.trimIndent(),
        )
        return file
    }

    private fun createKotlinTestFile(className: String, body: String): Path {
        val file = worktree.resolve("src/test/kotlin/com/example/$className.kt")
        file.parent.toFile().mkdirs()
        file.toFile().writeText(
            """
            package com.example
            import org.junit.Test
            import org.junit.Assert.assertEquals
            class $className {
                @Test
                $body
            }
            """.trimIndent(),
        )
        return file
    }
}
