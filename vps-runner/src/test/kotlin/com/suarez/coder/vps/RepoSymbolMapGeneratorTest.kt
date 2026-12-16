package com.suarez.coder.vps

import com.suarez.coder.vps.symbols.RepoSymbolMapGenerator
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class RepoSymbolMapGeneratorTest {
    @Test
    fun `extracts symbols across multiple languages`() {
        val tempDir = Files.createTempDirectory("symbols-test").toFile()
        try {
            // Kotlin
            File(tempDir, "KotlinSample.kt").writeText(
                """
                class User
                interface Repository
                object Service
                enum class Status { ACTIVE, INACTIVE }
                fun getName(): String = "test"
                """.trimIndent(),
            )
            // Java
            File(tempDir, "JavaSample.java").writeText(
                """
                public class Config {}
                public interface Handler {}
                public enum Mode { DEV, PROD }
                public static class Inner {}
                """.trimIndent(),
            )
            // TypeScript
            File(tempDir, "TsSample.ts").writeText(
                """
                export class Api {}
                export interface Request {}
                export enum Method { GET, POST }
                export function fetchData() {}
                export const BASE_URL = "http://example.com"
                """.trimIndent(),
            )
            // Python
            File(tempDir, "PySample.py").writeText(
                """
                class Model:
                    pass
                def calculate():
                    pass
                """.trimIndent(),
            )
            // Rust
            File(tempDir, "RsSample.rs").writeText(
                """
                pub struct Point { x: i32, y: i32 }
                pub enum Color { Red, Blue }
                pub fn main() {}
                """.trimIndent(),
            )

            val generator = RepoSymbolMapGenerator(tempDir.absolutePath)
            val result = generator.generate()

            assertTrue(result.contains("KotlinSample.kt::class User"))
            assertTrue(result.contains("KotlinSample.kt::interface Repository"))
            assertTrue(result.contains("KotlinSample.kt::object Service"))
            assertTrue(result.contains("KotlinSample.kt::enum Status"))
            assertTrue(result.contains("KotlinSample.kt::fun getName"))
            assertTrue(result.contains("JavaSample.java::class Config"))
            assertTrue(result.contains("JavaSample.java::enum Mode"))
            assertTrue(result.contains("TsSample.ts::class Api"))
            assertTrue(result.contains("TsSample.ts::interface Request"))
            assertTrue(result.contains("TsSample.ts::enum Method"))
            assertTrue(result.contains("TsSample.ts::function fetchData"))
            assertTrue(result.contains("TsSample.ts::const BASE_URL"))
            assertTrue(result.contains("PySample.py::class Model"))
            assertTrue(result.contains("PySample.py::def calculate"))
            assertTrue(result.contains("RsSample.rs::struct Point"))
            assertTrue(result.contains("RsSample.rs::enum Color"))
            assertTrue(result.contains("RsSample.rs::fn main"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `skips forbidden directories`() {
        val tempDir = Files.createTempDirectory("symbols-skip-test").toFile()
        try {
            File(tempDir, "src").mkdir()
            File(tempDir, "src/Valid.kt").writeText("class Valid")
            File(tempDir, ".git").mkdir()
            File(tempDir, ".git/Hidden.kt").writeText("class Hidden")
            File(tempDir, "build").mkdir()
            File(tempDir, "build/Generated.kt").writeText("class Generated")
            File(tempDir, "target").mkdir()
            File(tempDir, "target/Compiled.kt").writeText("class Compiled")
            File(tempDir, "node_modules").mkdir()
            File(tempDir, "node_modules/Lib.ts").writeText("export class Lib {}")

            val generator = RepoSymbolMapGenerator(tempDir.absolutePath)
            val result = generator.generate()

            assertTrue(result.contains("Valid.kt::class Valid"))
            assertTrue(!result.contains("Hidden"))
            assertTrue(!result.contains("Generated"))
            assertTrue(!result.contains("Compiled"))
            assertTrue(!result.contains("Lib"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `respects maxChars truncation`() {
        val tempDir = Files.createTempDirectory("symbols-trunc-test").toFile()
        try {
            File(tempDir, "Large.kt").writeText(
                buildString {
                    repeat(100) {
                        append("class Class$it\n")
                        append("fun fun$it() {}\n")
                    }
                },
            )
            val smallLimit = 50
            val generator = RepoSymbolMapGenerator(tempDir.absolutePath, maxChars = smallLimit)
            val result = generator.generate()
            assertTrue(result.length <= smallLimit)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `extracts only top-level python defs and is deterministic`() {
        val tempDir = Files.createTempDirectory("symbols-py-top").toFile()
        try {
            File(tempDir, "nested.py").writeText(
                """
                class Outer:
                    def inner(self):
                        pass
                def top():
                    def nested():
                        pass
                    return nested
                """.trimIndent(),
            )
            val first = RepoSymbolMapGenerator(tempDir.absolutePath).generate()
            val second = RepoSymbolMapGenerator(tempDir.absolutePath).generate()
            assertTrue(first.contains("nested.py::class Outer"))
            assertTrue(first.contains("nested.py::def top"))
            assertTrue(!first.contains("inner"))
            assertTrue(!first.contains("nested.py::def nested"))
            assertTrue(first == second)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
