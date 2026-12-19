package com.suarez.coder.vps.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AtomicMicroPlanBuilderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val on = mapOf(AtomicMicroPlanBuilder.ENV_FLAG to "on")

    private fun src(rel: String, text: String): File =
        File(tmp.root, rel).also { it.parentFile.mkdirs(); it.writeText(text) }

    private val repoKt = """
        package a

        class UserRepository(private val db: Db) {
            constructor(name: String) : this(Db(name))
            fun findUser(id: Long): User? {
                return null
            }
            private fun secret(x: Int) = x
            suspend fun saveUser(user: User): Boolean = true
        }
    """.trimIndent()

    @Test fun extractsPathsClassesAndMethods() {
        val ex = AtomicMicroPlanBuilder.extract(
            "Fix core/src/UserRepository.kt so UserRepository.findUser(id) handles null; also call saveUser().",
        )
        assertEquals(listOf("core/src/UserRepository.kt"), ex.paths)
        assertTrue("UserRepository" in ex.classNames)
        assertTrue("findUser" in ex.methodNames)
        assertTrue("saveUser" in ex.methodNames)
        assertFalse("if" in ex.methodNames)
    }

    @Test fun extractionIsDeterministic() {
        val p = "Edit Foo.java and Bar.rs using Baz.run()"
        assertEquals(AtomicMicroPlanBuilder.extract(p), AtomicMicroPlanBuilder.extract(p))
        assertEquals(listOf("Foo.java", "Bar.rs"), AtomicMicroPlanBuilder.extract(p).paths)
    }

    @Test fun slicesRealSignaturesFromReferencedFile() {
        src("core/build.gradle.kts", "")
        src("core/UserRepository.kt", repoKt)
        val plan = AtomicMicroPlanBuilder.build("Change core/UserRepository.kt findUser()", tmp.root, on)!!
        val s = plan.symbolSlice
        assertTrue(s, s.contains("// core/UserRepository.kt"))
        assertTrue(s, s.contains("fun findUser(id: Long): User?"))
        assertTrue(s, s.contains("constructor(name: String)"))
        assertTrue(s, s.contains("class UserRepository(private val db: Db)"))
        assertFalse(s, s.contains("secret"))
        assertFalse(s, s.contains("return null"))
        // method named in the prompt is listed before unrelated ones
        assertTrue(s.indexOf("findUser") < s.indexOf("saveUser"))
    }

    @Test fun resolvesClassNameWithoutPath() {
        src("deep/pkg/UserRepository.kt", repoKt)
        src("build/gen/UserRepository.kt", "class UserRepository { fun generated() {} }")
        val plan = AtomicMicroPlanBuilder.build("Add caching to UserRepository", tmp.root, on)!!
        assertTrue(plan.symbolSlice.contains("// deep/pkg/UserRepository.kt"))
        assertFalse(plan.symbolSlice.contains("generated"))
    }

    @Test fun javaAndRustSignatures() {
        src("J.java", "public class J {\n  public int add(int a, int b) { return a+b; }\n}\n")
        src("lib.rs", "pub struct Foo;\nimpl Foo {\n    pub fn run(&self, n: u32) -> u32 { n }\n}\n")
        val plan = AtomicMicroPlanBuilder.build("Update J.java add() and lib.rs run()", tmp.root, on)!!
        assertTrue(plan.symbolSlice.contains("public int add(int a, int b)"))
        assertTrue(plan.symbolSlice.contains("pub fn run(&self, n: u32) -> u32"))
        assertTrue(plan.steps.any { it.verificationCommand == "cargo check" })
        assertTrue(plan.steps.any { it.verificationCommand == "./gradlew compileJava" })
    }

    @Test fun sliceIsCappedTo1500Chars() {
        val big = buildString {
            append("class Big {\n")
            repeat(200) { append("    fun method$it(a: Int, b: String, c: List<String>): Map<String, Int> = TODO()\n") }
            append("}\n")
        }
        src("Big.kt", big)
        val plan = AtomicMicroPlanBuilder.build("Edit Big.kt", tmp.root, on)!!
        assertTrue(plan.symbolSlice.length <= AtomicMicroPlanBuilder.MAX_SLICE_CHARS)
        assertTrue(plan.symbolSlice.length > 500)
    }

    @Test fun stepsAreOrderedAndLimitedToThree() {
        src("A.kt", "class A { fun a() {} }")
        src("B.kt", "class B { fun b() {} }")
        src("C.kt", "class C { fun c() {} }")
        src("D.kt", "class D { fun d() {} }")
        val plan = AtomicMicroPlanBuilder.build("Edit A.kt, B.kt, C.kt, D.kt", tmp.root, on)!!
        assertEquals(listOf(1, 2, 3), plan.steps.map { it.index })
        assertEquals(listOf("A.kt", "B.kt", "C.kt"), plan.steps.map { it.targetFile })
        assertTrue(plan.steps.all { it.objective.isNotBlank() && it.verificationCommand.isNotBlank() })
        assertTrue(plan.render().contains("Micro-steps:"))
    }

    @Test fun usesModuleGradleTask() {
        src("core/build.gradle.kts", "")
        src("core/X.kt", "class X { fun x() {} }")
        val plan = AtomicMicroPlanBuilder.build("Edit core/X.kt", tmp.root, on)!!
        assertEquals("./gradlew :core:compileKotlin", plan.steps[0].verificationCommand)
    }

    @Test fun skipsMissingAndBinaryFiles() {
        File(tmp.root, "Bin.kt").writeBytes(byteArrayOf(99, 0, 1, 2, 0, 3))
        assertNull(AtomicMicroPlanBuilder.build("Edit Bin.kt and Missing.kt", tmp.root, on))
        src("Ok.kt", "class Ok { fun go() {} }")
        val plan = AtomicMicroPlanBuilder.build("Edit Bin.kt, Missing.kt, Ok.kt", tmp.root, on)!!
        assertEquals(listOf("Ok.kt"), plan.steps.map { it.targetFile })
    }

    @Test fun ignoresPathsEscapingRoot() {
        val outside = tmp.newFolder("outside")
        File(outside, "Secret.kt").writeText("class Secret { fun leak() {} }")
        val root = tmp.newFolder("root")
        assertNull(AtomicMicroPlanBuilder.build("Edit ../outside/Secret.kt", root, on).takeIf { it?.symbolSlice?.contains("leak") == true })
    }

    @Test fun flagOffIsNoOp() {
        src("A.kt", "class A { fun a() {} }")
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", tmp.root, emptyMap()))
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", tmp.root, mapOf(AtomicMicroPlanBuilder.ENV_FLAG to "off")))
        assertFalse(AtomicMicroPlanBuilder.isEnabled(emptyMap()))
        assertTrue(AtomicMicroPlanBuilder.isEnabled(mapOf(AtomicMicroPlanBuilder.ENV_FLAG to " ON ")))
    }

    @Test fun nullBlankAndNonDirInputsReturnNull() {
        assertNull(AtomicMicroPlanBuilder.build(null, tmp.root, on))
        assertNull(AtomicMicroPlanBuilder.build("   ", tmp.root, on))
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", null, on))
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", File(tmp.root, "nope"), on))
        assertNull(AtomicMicroPlanBuilder.build("no symbols here at all", tmp.root, on))
    }

    @Test fun failOpenWhenFilesystemThrows() {
        val boom = object : File(tmp.root.path) {
            override fun isDirectory(): Boolean = true
            override fun getCanonicalFile(): File = throw IllegalStateException("boom")
        }
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", boom, on))
        val throwingEnv = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() = throw IllegalStateException("env")
            override fun get(key: String): String? = throw IllegalStateException("env")
        }
        assertNull(AtomicMicroPlanBuilder.build("Edit A.kt", tmp.root, throwingEnv))
        assertFalse(AtomicMicroPlanBuilder.isEnabled(throwingEnv))
    }
}
