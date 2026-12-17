package com.suarez.coder.vps.graph

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    private lateinit var repo: File

    @Before
    fun setUp() {
        repo = Files.createTempDirectory("call-graph-impact").toFile()
    }

    @After
    fun tearDown() {
        repo.deleteRecursively()
    }

    @Test
    fun `finds Kotlin one-hop and two-hop callers`() {
        write(
            "src/Core.kt",
            """
            class Repository
            fun load(): Repository = Repository()
            """.trimIndent(),
        )
        write(
            "src/Service.kt",
            """
            import Repository
            class Service {
                fun read(): Repository = load()
            }
            """.trimIndent(),
        )
        write(
            "src/Worker.kt",
            """
            import Service
            fun work(service: Service) = service.read()
            """.trimIndent(),
        )

        val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("src/Core.kt"))

        assertEquals(listOf("src/Service.kt"), report.directCallers)
        assertEquals(listOf("src/Worker.kt"), report.transitiveDependents)
        assertEquals(listOf("Repository", "load"), report.impactedSymbols)
        assertEquals(35, report.riskScore)
    }

    @Test
    fun `honors maxDepth and ignores indented declarations`() {
        write("Core.kt", "class Core\nfun core() = Unit\n")
        write(
            "Middle.kt",
            """
            class Middle {
                fun core() = Unit
                fun use(core: Core) = core.toString()
            }
            """.trimIndent(),
        )
        write("Outer.kt", "class Outer\nfun outer(middle: Middle) = middle\n")

        val oneHop = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("Core.kt"), maxDepth = 1)
        val twoHops = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("./Core.kt"), maxDepth = 2)

        assertEquals(listOf("Middle.kt"), oneHop.directCallers)
        assertTrue(oneHop.transitiveDependents.isEmpty())
        assertEquals(listOf("Outer.kt"), twoHops.transitiveDependents)
        assertFalse(twoHops.impactedSymbols.contains("use"))
    }

    @Test
    fun `finds Rust struct and function references across files`() {
        write(
            "src/model.rs",
            """
            pub struct User { pub name: String }
            pub fn make_user(name: String) -> User { User { name } }
            """.trimIndent(),
        )
        write(
            "src/service.rs",
            """
            use crate::model::{make_user, User};
            pub fn handle(name: String) -> User { make_user(name) }
            """.trimIndent(),
        )
        write("src/main.rs", "use crate::service::handle;\nfn main() { handle(\"Ada\".into()); }\n")

        val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("src/model.rs"))

        assertEquals(listOf("src/service.rs"), report.directCallers)
        assertEquals(listOf("src/main.rs"), report.transitiveDependents)
        assertEquals(listOf("User", "make_user"), report.impactedSymbols)
    }

    @Test
    fun `skips generated and repository metadata directories`() {
        write("src/Core.kt", "class Core\n")
        listOf("build", "target", ".git", "node_modules", ".gradle").forEach { directory ->
            write("$directory/Generated.kt", "import Core\nclass Generated$directory\n")
            write("$directory/generated.rs", "use crate::Core;\nfn generated() {}\n")
        }

        val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("src/Core.kt"))

        assertTrue(report.directCallers.isEmpty())
        assertTrue(report.transitiveDependents.isEmpty())
        assertEquals(0, report.riskScore)
    }

    @Test
    fun `risk score grows with fan-out and is capped`() {
        write("Core.kt", "class Core\n")
        write("One.kt", "class One(val core: Core)\n")
        val low = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("Core.kt"))
        repeat(5) { index -> write("Caller$index.kt", "class Caller$index(val core: Core)\n") }
        val high = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("Core.kt"))

        assertTrue(high.riskScore > low.riskScore)
        assertEquals(100, high.riskScore)
        assertTrue(low.riskScore in 0..100)
    }

    @Test
    fun `markdown summary is concise and deterministic`() {
        write("Core.kt", "class Core\n")
        write("Caller.kt", "fun call(core: Core) = core\n")

        val first = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("Core.kt"))
        val second = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("Core.kt"))

        assertEquals(first, second)
        assertTrue(first.summaryMarkdown.contains("Call-graph impact"))
        assertTrue(first.summaryMarkdown.contains("25/100"))
        assertTrue(first.summaryMarkdown.contains("`Core`"))
        assertTrue(first.summaryMarkdown.contains("`Caller.kt`"))
        assertTrue(first.summaryMarkdown.contains("Direct callers"))
    }

    private fun write(
        path: String,
        content: String,
    ) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(content)
    }
}
