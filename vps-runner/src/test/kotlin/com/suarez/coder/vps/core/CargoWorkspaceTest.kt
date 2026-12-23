package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CargoWorkspaceTest {
    private val root = File("/wt")
    private val backend = File(root, "backend")
    private val cargo = FakeCargo(backend).crate("kore", tests = listOf("price_tests")).crate("ingest", uses = listOf("serde", "kore")).crate("api", uses = listOf("ingest"), root = "bin").crate("tools")
    private val workspace = CargoWorkspace.read(root, File(backend, "Cargo.toml")) { cargo.answer(it).orEmpty() }!!
    private val kore = workspace.crates.single { it.name == "kore" }

    @Test
    fun readsWhatCargoSays() {
        assertEquals(listOf("api", "ingest", "kore", "tools"), workspace.crates.map { it.name })
        assertEquals(listOf("--lib"), kore.units)
        assertEquals(listOf("--bins"), workspace.crates.first().units)
        assertEquals("a crate concerns whoever uses it, also through another one", listOf("kore", "ingest", "api"), workspace.usersOf(kore).map { it.name })
        assertEquals("cargo test -q --manifest-path backend/Cargo.toml -p kore", workspace.testCall(kore))
        assertNull(CargoWorkspace.read(root, File(backend, "Cargo.toml")) { "env: 'cargo': No such file or directory" })
        assertNull(CargoWorkspace.read(root, File(backend, "Cargo.toml")) { "error: failed to parse manifest" })
    }

    @Test
    fun knowsTheModuleOfAFile() {
        fun module(path: String) = kore.moduleOf(File(backend, "crates/kore/$path"))
        assertEquals("", module("src/lib.rs"))
        assertEquals("", module("src/bin/tool/helper.rs"))
        assertEquals("price", module("src/price.rs"))
        assertEquals("sport::odds", module("src/sport/odds.rs"))
        assertEquals("sport", module("src/sport/mod.rs"))
        assertNull(module("tests/price_tests.rs"))
        assertEquals("kore", workspace.crateOf(File(backend, "crates/kore/src/price.rs"))!!.name)
        assertNull(workspace.crateOf(File(backend, "config/weights.toml")))
    }

    @Test
    fun knowsWhenACommandRanEveryTestOfACrate() {
        listOf(
            "cargo test --manifest-path backend/Cargo.toml",
            "cd backend && cargo test 2>&1 | tail -20",
            "cd backend && cargo test --workspace --no-fail-fast -- --nocapture",
            "cd backend/crates/kore && cargo test -q",
            "cargo test --manifest-path=backend/Cargo.toml -p kore -p api -j 2",
            "cd backend; cargo fmt; cargo +stable test --package=kore > out.log",
        ).forEach { assertTrue(it, workspace.runsAllTestsOf(kore, it)) }
        listOf(
            "cargo test",
            "cd backend && cargo test price",
            "cd backend && cargo test -p api",
            "cd backend && cargo test -p kore --lib",
            "cd backend && cargo test -p kore --test price_tests",
            "cd backend && cargo test -p kore -- price::",
            "cd backend && cargo test --no-run",
            "cd backend/crates/api && cargo test",
            "cd backend && cargo build",
        ).forEach { assertFalse(it, workspace.runsAllTestsOf(kore, it)) }
    }
}
