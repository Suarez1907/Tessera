package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class GodotToolchainTest {
    private val ciYaml =
        """
        name: CI
        on: [push]
        jobs:
          test-export:
            runs-on: ubuntu-latest
            defaults:
              run:
                working-directory: godot-program
            env:
              GODOT_BIN: /tmp/godot48/godot
            steps:
              - uses: actions/checkout@v4
              - name: Godot kur
                working-directory: .
                run: |
                  curl -fsSL -o /tmp/godot.zip https://github.com/godotengine/godot-builds/releases/download/4.8-beta4/Godot_v4.8-beta4_linux.x86_64.zip
                  "${'$'}GODOT_BIN" --version
              - name: Import assets
                run: |
                  timeout 1800 "${'$'}GODOT_BIN" --headless --import
              - name: Check
                run: |
                  set +e
                  timeout 180 "${'$'}GODOT_BIN" --headless -- --check
                  rc=${'$'}?
              - name: Autotest
                run: timeout 120 "${'$'}GODOT_BIN" --headless -- --autotest
          godot-logic:
            runs-on: ubuntu-latest
            steps:
              - name: Godot 4.3 indir
                run: |
                  curl -sSL -o /tmp/godot.zip https://github.com/godotengine/godot/releases/download/4.3-stable/Godot_v4.3-stable_linux.x86_64.zip
              - name: Çözümler
                run: |
                  /tmp/godot-bin --headless --path godot --import >/dev/null 2>&1 || true
                  timeout 600 /tmp/godot-bin --headless --path godot --script res://tests/run_solutions.gd
              - name: Sahne testi
                run: timeout 180 /tmp/godot-bin --headless --path godot -- --autotest 2>&1 | grep -E "autotest|SCRIPT ERROR"; test "${'$'}{PIPESTATUS[0]}" -eq 0
              - name: Export
                run: /tmp/godot-bin --headless --path godot --export-release Android out.apk
          node:
            runs-on: ubuntu-latest
            steps:
              - run: npm test
        """.trimIndent()

    @Test
    fun parsesEngineWorkdirAndHeadlessChecksPerJob_skipsImportExportAndPipes() {
        val checks = GodotToolchain.parseWorkflow(ciYaml)
        val labels = checks.map { "${it.engine.tag}|${it.workdir}|${it.project}|${it.args.joinToString(" ")}|${it.timeoutSec}" }
        assertEquals(
            listOf(
                "4.8-beta4|godot-program|godot-program|--headless -- --check|180",
                "4.8-beta4|godot-program|godot-program|--headless -- --autotest|120",
                "4.3-stable|.|godot|--headless --path godot --script res://tests/run_solutions.gd|600",
                "4.3-stable|.|godot|--headless --path godot -- --autotest|180",
            ),
            labels,
        )
        val engine = checks.first().engine
        assertEquals("Godot_v4.8-beta4_linux.x86_64", engine.binaryName)
        assertTrue(engine.zipUrl.endsWith("/4.8-beta4/Godot_v4.8-beta4_linux.x86_64.zip"))
    }

    @Test
    fun planUsesCiChecksOnlyForExistingProjects_elseFallsBackToProjectFileVersion() {
        val root = Files.createTempDirectory("godot-plan").toFile()
        try {
            File(root, ".github/workflows").mkdirs()
            File(root, ".github/workflows/ci.yml").writeText(ciYaml)
            File(root, "godot-program").mkdirs()
            File(root, "godot-program/project.godot").writeText("config/features=PackedStringArray(\"4.8\")\n")
            val plan = assertNotNullAndGet(GodotToolchain.planFor(root))
            // godot/ has no project.godot here, so its checks are dropped.
            assertEquals(setOf("godot-program"), plan.checks.map { it.project }.toSet())
            assertTrue(plan.source.contains("ci.yml"))

            File(root, ".github/workflows/ci.yml").delete()
            val fallback = assertNotNullAndGet(GodotToolchain.planFor(root))
            val only = fallback.checks.single()
            assertEquals("4.8-stable", only.engine.tag)
            assertEquals(listOf("--headless", "--path", "godot-program", "--quit-after", "120"), only.args)
            assertTrue(only.failOnScriptErrors)
        } finally {
            root.deleteRecursively()
        }
        val plain = Files.createTempDirectory("not-godot").toFile()
        assertNull(GodotToolchain.planFor(plain))
        plain.deleteRecursively()
    }

    @Test
    fun runImportsThenChecks_reportsFailure_andUndoesFilesTheEngineWrote() {
        val root = Files.createTempDirectory("godot-run").toFile()
        val home = Files.createTempDirectory("godot-home").toFile()
        try {
            git(root, "init", "-q", "-b", "main")
            File(root, "game").mkdirs()
            File(root, "game/project.godot").writeText("config/features=PackedStringArray(\"4.3\")\n")
            File(root, "game/icon.png.import").writeText("original\n")
            File(root, "game/player.gd").writeText("extends Node\n")
            git(root, "add", "-A")
            git(root, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "base")
            // The agent's own change must survive.
            File(root, "game/player.gd").writeText("extends Node2D\n")
            File(root, "game/enemy.gd").writeText("extends Node\n")

            // A stand-in engine: import rewrites a tracked .import file and adds a .uid; --check fails.
            val fake = File(home, "fake-godot")
            fake.writeText(
                """
                #!/bin/bash
                for a in "${'$'}@"; do
                  if [ "${'$'}a" = "--import" ]; then
                    echo changed > game/icon.png.import; echo uid > game/enemy.gd.uid; mkdir -p game/.godot; echo c > game/.godot/cache
                    echo imported; exit 0
                  fi
                done
                if [ "${'$'}{@: -1}" = "--check" ]; then echo "SCRIPT ERROR: Parse Error: bad"; exit 3; fi
                echo ok; exit 0
                """.trimIndent() + "\n",
            )
            fake.setExecutable(true)
            val engine = GodotToolchain.Engine("4.3-stable", "https://example.invalid/g.zip", "Godot_v4.3-stable_linux.x86_64")
            val plan =
                GodotToolchain.Plan(
                    listOf(
                        GodotToolchain.Check("game", listOf("--headless", "--", "--autotest"), "game", engine, 30),
                        GodotToolchain.Check("game", listOf("--headless", "--", "--check"), "game", engine, 30),
                    ),
                    "test",
                )
            val env = mapOf("TESSERA_GODOT_HOME" to home.path)
            // The fake runs from the repo root for import (uses --path) but paths in it are root-relative.
            val result =
                GodotToolchain.run(
                    plan,
                    root,
                    repoKey = "o/r",
                    envProvider = { env[it] },
                    commandRunner = { args, _, e, t ->
                        val r = VpsLocalTools.runWithTimeout(args, root, e, t)
                        GodotToolchain.RunResult(r.exitCode, r.output)
                    },
                    installer = { fake },
                )
            assertEquals(3, result.exitCode)
            assertTrue(result.output, result.output.contains("--check"))
            assertTrue(result.output, result.output.contains("Parse Error"))
            assertTrue(result.output, result.output.contains("exit=0"))
            // Engine writes undone, agent work kept.
            assertEquals("original\n", File(root, "game/icon.png.import").readText())
            assertFalse(File(root, "game/enemy.gd.uid").exists())
            assertEquals("extends Node2D\n", File(root, "game/player.gd").readText())
            assertTrue(File(root, "game/enemy.gd").exists())
            // The import cache was kept for the next job.
            val cached = File(home, "import-cache").listFiles().orEmpty()
            assertEquals(1, cached.size)
            assertTrue(File(cached.single(), "cache").isFile)
            // The worker's own runs in the next worktree start from it too, but not a look at the project's files.
            File(root, "game/.godot").deleteRecursively()
            val tools = VpsLocalTools(root = root, envProvider = { env[it] })
            tools.godotImports = lazy { GodotToolchain.restoreImports(plan, root, "o/r") { env[it] } }
            tools.runRawShell("cat game/project.godot; ls game")
            assertFalse(File(root, "game/.godot").exists())
            tools.runRawShell("cd game && godot --headless -- --check")
            assertTrue(File(root, "game/.godot/cache").isFile)
            val note = GodotToolchain.describe(plan)
            assertTrue(note, "godot --headless --path game --import" in note && "\n- cd game && godot --headless -- --autotest\n" in note)
        } finally {
            root.deleteRecursively()
            home.deleteRecursively()
        }
    }

    @Test
    fun missingEngineIsAFailureWithAReason() {
        val engine = GodotToolchain.Engine("9.9-stable", "https://example.invalid/g.zip", "x")
        val plan = GodotToolchain.Plan(listOf(GodotToolchain.Check(".", listOf("--headless"), ".", engine, 30)), "test")
        val root = Files.createTempDirectory("godot-none").toFile()
        val r = GodotToolchain.run(plan, root, "o/r", installer = { null })
        assertEquals(1, r.exitCode)
        assertTrue(r.output.contains("kurulamadı"))
        root.deleteRecursively()
    }

    /**
     * Real engine against a real Godot repository; set GODOT_E2E_REPO to a checkout (e.g. Kayıp Kuleler) and
     * optionally GODOT_E2E_HOME for the engine cache. Skipped otherwise.
     */
    @Test
    fun realEngineOnRealRepository() {
        val repo = System.getenv("GODOT_E2E_REPO")?.let(::File)
        assumeTrue(repo != null && repo.isDirectory)
        val home = System.getenv("GODOT_E2E_HOME") ?: Files.createTempDirectory("godot-e2e").toString()
        val plan = assertNotNullAndGet(GodotToolchain.planFor(repo!!))
        val only = System.getenv("GODOT_E2E_PROJECT")
        val selected = if (only.isNullOrBlank()) plan else plan.copy(checks = plan.checks.filter { it.project == only })
        val env = mapOf("TESSERA_GODOT_HOME" to home)
        val r = GodotToolchain.run(selected, repo, "e2e", envProvider = { env[it] }, onProgress = { println(it) })
        println(r.output)
        assertEquals(r.output, 0, r.exitCode)
    }

    private fun <T> assertNotNullAndGet(v: T?): T {
        assertNotNull(v)
        return v!!
    }

    private fun git(
        dir: File,
        vararg args: String,
    ) {
        val p = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        p.waitFor(30, TimeUnit.SECONDS)
        check(p.exitValue() == 0) { p.inputStream.bufferedReader().readText() }
    }
}
