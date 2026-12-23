package com.suarez.coder.vps

import com.suarez.coder.vps.rust.CommandOutcome
import com.suarez.coder.vps.rust.CommandRunner
import com.suarez.coder.vps.rust.RustDockerVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RustDockerVerifierTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun detectWorkspaceRootAndBackend() {
        val root = tmp.newFolder("repo")
        java.io.File(root, "Cargo.toml").writeText("[package]\nname=\"x\"\n")
        val v = RustDockerVerifier()
        assertTrue(v.isRustWorkspace(root))
        assertEquals(root, v.detectWorkspace(root))

        val repo2 = tmp.newFolder("repo2")
        java.io.File(repo2, "backend").mkdirs()
        java.io.File(repo2, "backend/Cargo.toml").writeText("[package]\n")
        assertTrue(v.isRustWorkspace(repo2))
        assertEquals(java.io.File(repo2, "backend"), v.detectWorkspace(repo2))
    }

    @Test
    fun dockerVerifyCommandsUseCorrectImageAndMount() {
        val v = RustDockerVerifier(image = "rust:1.92-slim-bookworm")
        val cmds = v.dockerVerifyCommands("/opt/workspaces/job-1")
        assertEquals(3, cmds.size)
        assertTrue(cmds[0].joinToString(" ").contains("cargo fmt --check"))
        assertTrue(cmds[1].joinToString(" ").contains("cargo clippy -- -D warnings"))
        assertTrue(cmds[2].joinToString(" ").contains("cargo test"))
        assertTrue(cmds[0].contains("-v"))
        assertTrue(cmds[0].contains("/opt/workspaces/job-1:/src"))
    }

    @Test
    fun fmtAndClippyStepsInstallTheirComponentBecauseSlimImageLacksThem() {
        val cmds = RustDockerVerifier(image = "rust:1.92-slim-bookworm").dockerVerifyCommands("/w")
        val fmt = cmds[0]
        val clippy = cmds[1]
        // image, then sh -c "<install>; exec <cargo>"
        assertEquals(listOf("sh", "-c"), fmt.subList(fmt.indexOf("rust:1.92-slim-bookworm") + 1, fmt.indexOf("rust:1.92-slim-bookworm") + 3))
        assertTrue(fmt.last().startsWith("rustup component add rustfmt"))
        assertTrue(fmt.last().endsWith("exec cargo fmt --check"))
        assertTrue(clippy.last().startsWith("rustup component add clippy"))
        assertTrue(clippy.last().endsWith("exec cargo clippy -- -D warnings"))
        // cargo test needs neither component and stays a plain command.
        assertEquals(listOf("cargo", "test"), cmds[2].takeLast(2))
    }

    @Test
    fun verifyRunsAllCommandsAndFailsOnFirstNonZero() {
        val root = tmp.newFolder("rust")
        java.io.File(root, "Cargo.toml").writeText("[package]\n")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(runner = CommandRunner { cmd, _ ->
            // Cache setup (volume create, origin lookup) is not a verification step.
            if (cmd.take(2) != listOf("docker", "run")) return@CommandRunner CommandOutcome(0, "")
            calls += cmd
            if (calls.size == 1) CommandOutcome(0, "fmt ok\n") else CommandOutcome(1, "clippy fail\n")
        })
        val res = v.verify(root)
        assertFalse(res.ok)
        assertEquals(1, res.exitCode)
        assertEquals(2, calls.size)
    }

    private val img = "rust:1.92-slim-bookworm"

    /** Pairs of `flag value` before the image in a `docker run` command. */
    private fun pairs(cmd: List<String>, flag: String): List<String> {
        val head = cmd.subList(0, cmd.indexOf(img))
        return head.indices.filter { head[it] == flag }.map { head[it + 1] }
    }

    @Test
    fun withoutCacheTheCommandIsExactlyTheLegacyOne() {
        val cmd = RustDockerVerifier(image = img).dockerVerifyCommands("/w")[2]
        assertEquals(listOf("docker", "run", "--rm", "-v", "/w:/src", "-w", "/src", img, "cargo", "test"), cmd)
    }

    @Test
    fun cacheVolumesAreMountedOnEveryStepBeforeTheImage() {
        val cache = RustDockerVerifier.CacheVolumes(
            registry = "tessera-cargo-registry",
            git = "tessera-cargo-git",
            target = "tessera-cargo-target-o-r-12345678",
        )
        val cmds = RustDockerVerifier(image = img).dockerVerifyCommands("/w", cache)
        for (cmd in cmds) {
            assertEquals(
                listOf(
                    "/w:/src",
                    "tessera-cargo-registry:/usr/local/cargo/registry",
                    "tessera-cargo-git:/usr/local/cargo/git",
                    "tessera-cargo-target-o-r-12345678:/cargo-target",
                ),
                pairs(cmd, "-v"),
            )
            assertEquals(listOf("CARGO_TARGET_DIR=/cargo-target"), pairs(cmd, "-e"))
            assertEquals(listOf("/src"), pairs(cmd, "-w"))
        }
        assertTrue(cmds[0].last().endsWith("exec cargo fmt --check"))
        assertEquals(listOf("cargo", "test"), cmds[2].takeLast(2))
    }

    @Test
    fun partialCacheMountsOnlyWhatExists() {
        val cache = RustDockerVerifier.CacheVolumes(registry = "tessera-cargo-registry")
        val cmd = RustDockerVerifier(image = img).dockerVerifyCommands("/w", cache)[2]
        assertEquals(listOf("/w:/src", "tessera-cargo-registry:/usr/local/cargo/registry"), pairs(cmd, "-v"))
        assertTrue(pairs(cmd, "-e").isEmpty())
    }

    @Test
    fun targetVolumeIsKeyedPerRepoAndStableAcrossUrlForms() {
        val a = RustDockerVerifier.targetVolumeName("Suarez1907/TaktikX")
        assertEquals(a, RustDockerVerifier.targetVolumeName("https://github.com/Suarez1907/TaktikX.git"))
        assertEquals(a, RustDockerVerifier.targetVolumeName("git@github.com:suarez1907/taktikx"))
        assertEquals(a, RustDockerVerifier.targetVolumeName("https://x-token:secret@github.com/Suarez1907/TaktikX/"))
        assertTrue(a.startsWith("tessera-cargo-target-suarez1907-taktikx-"))
        assertFalse(a.contains("secret"))
        val b = RustDockerVerifier.targetVolumeName("Suarez1907/tessera")
        assertFalse(a == b)
        // Docker volume names: [a-zA-Z0-9][a-zA-Z0-9_.-]*
        val valid = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]*")
        for (key in listOf(a, b, RustDockerVerifier.targetVolumeName("weird repo!!/ä ö"), RustDockerVerifier.targetVolumeName("///"))) {
            assertTrue(key, valid.matches(key))
        }
    }

    private fun rustRoot(name: String): java.io.File =
        tmp.newFolder(name).also { java.io.File(it, "Cargo.toml").writeText("[package]\n") }

    @Test
    fun verifyCreatesVolumesAndMountsThem() {
        val root = rustRoot("cached")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(image = img, runner = CommandRunner { cmd, _ ->
            calls += cmd
            CommandOutcome(0, "")
        })
        assertTrue(v.verify(root, repoKey = "owner/repo").ok)
        val target = RustDockerVerifier.targetVolumeName("owner/repo")
        assertEquals(
            listOf(
                listOf("docker", "volume", "create", "tessera-cargo-registry"),
                listOf("docker", "volume", "create", "tessera-cargo-git"),
                listOf("docker", "volume", "create", target),
            ),
            calls.take(3),
        )
        val runs = calls.filter { it.take(2) == listOf("docker", "run") }
        assertEquals(3, runs.size)
        assertTrue(runs.all { "$target:/cargo-target" in it && "CARGO_TARGET_DIR=/cargo-target" in it })
        // An explicit key skips the origin lookup.
        assertFalse(calls.any { it.firstOrNull() == "git" })
    }

    @Test
    fun verifyKeysTargetVolumeFromOriginRemote() {
        val root = rustRoot("origin")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(image = img, runner = CommandRunner { cmd, _ ->
            calls += cmd
            if (cmd.first() == "git") CommandOutcome(0, "https://github.com/Owner/Repo.git\n") else CommandOutcome(0, "")
        })
        assertTrue(v.verify(root).ok)
        val target = RustDockerVerifier.targetVolumeName("owner/repo")
        assertTrue(calls.contains(listOf("docker", "volume", "create", target)))
        assertTrue(calls.last().contains("$target:/cargo-target"))
    }

    @Test
    fun withoutRepoKeyOnlyTheSharedRegistryIsCached() {
        val root = rustRoot("noremote")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(image = img, runner = CommandRunner { cmd, _ ->
            calls += cmd
            if (cmd.first() == "git") CommandOutcome(1, "") else CommandOutcome(0, "")
        })
        assertTrue(v.verify(root).ok)
        val last = calls.last()
        assertEquals(
            listOf("${root.absolutePath}:/src", "tessera-cargo-registry:/usr/local/cargo/registry", "tessera-cargo-git:/usr/local/cargo/git"),
            pairs(last, "-v"),
        )
        assertTrue(pairs(last, "-e").isEmpty())
    }

    @Test
    fun volumeFailuresFallBackToTheLegacyCommands() {
        val root = rustRoot("nodocker")
        val runs = mutableListOf<List<String>>()
        val v = RustDockerVerifier(image = img, runner = CommandRunner { cmd, _ ->
            when {
                cmd.take(3) == listOf("docker", "volume", "create") -> CommandOutcome(1, "", "permission denied")
                cmd.take(2) == listOf("docker", "run") -> { runs += cmd; CommandOutcome(0, "") }
                else -> throw java.io.IOException("git missing")
            }
        })
        val res = v.verify(root, repoKey = "owner/repo")
        assertTrue(res.ok)
        assertEquals(RustDockerVerifier(image = img).dockerVerifyCommands(root.absolutePath), runs)
        assertTrue(res.log.contains("running without it"))
    }

    @Test
    fun aRunCannotGetTheBuildOfAnotherWorktree() {
        val root = rustRoot("times")
        val source = java.io.File(root, "src/target/mod.rs").apply { parentFile.mkdirs() }
        source.writeText("fn f() {}\n")
        source.setLastModified(1_000_000_000_000)
        val started = System.currentTimeMillis()
        val running = java.util.concurrent.atomic.AtomicInteger()
        val atOnce = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val v = RustDockerVerifier(image = img, runner = CommandRunner { cmd, _ ->
            if (cmd.take(2) == listOf("docker", "run")) {
                atOnce += running.incrementAndGet()
                assertTrue("cargo sees every file as changed", source.lastModified() >= started - 1_000)
                Thread.sleep(20)
                running.decrementAndGet()
            }
            CommandOutcome(0, "")
        })
        val jobs = List(3) { Thread { v.verify(root, repoKey = "owner/repo") }.apply { start() } }
        jobs.forEach { it.join() }
        assertEquals(9, atOnce.size)
        assertEquals("the runs of one repository wait for each other", setOf(1), atOnce.toSet())
    }

    @Test
    fun cacheCanBeSwitchedOff() {
        val root = rustRoot("off")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(image = img, cacheEnabled = false, runner = CommandRunner { cmd, _ ->
            calls += cmd
            CommandOutcome(0, "")
        })
        assertTrue(v.verify(root, repoKey = "owner/repo").ok)
        assertEquals(RustDockerVerifier(image = img).dockerVerifyCommands(root.absolutePath), calls)
    }
}
