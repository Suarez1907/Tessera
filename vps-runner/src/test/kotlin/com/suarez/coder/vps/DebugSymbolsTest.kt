package com.suarez.coder.vps

import com.suarez.coder.vps.symbols.RepoSymbolMapGenerator
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DebugSymbolsTest {
    @Test
    fun debug() {
        val tempDir = Files.createTempDirectory("symbols-test").toFile()
        try {
            File(tempDir, "KotlinSample.kt").writeText(
                "class User\ninterface Repository\nobject Service\nenum class Status { ACTIVE, INACTIVE }\nfun getName(): String = \"test\""
            )
            File(tempDir, "JavaSample.java").writeText(
                "public class Config {}\npublic interface Handler {}\npublic enum Mode { DEV, PROD }\npublic static class Inner {}"
            )
            File(tempDir, "TsSample.ts").writeText(
                "export class Api {}\nexport interface Request {}\nexport enum Method { GET, POST }\nexport function fetchData() {}\nexport const BASE_URL = \"http://example.com\""
            )
            File(tempDir, "PySample.py").writeText(
                "class Model:\n    pass\ndef calculate():\n    pass"
            )
            File(tempDir, "RsSample.rs").writeText(
                "pub struct Point { x: i32, y: i32 }\npub enum Color { Red, Blue }\npub fn main() {}"
            )
            val gen = RepoSymbolMapGenerator(tempDir.absolutePath)
            println(gen.generate())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
