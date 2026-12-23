package com.suarez.coder.vps.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Answers `cargo metadata` for a workspace that a test makes up, so that it needs no machine with Rust. */
internal class FakeCargo(
    private val workspace: File,
) {
    private val packages = JSONArray()

    fun crate(
        name: String,
        uses: List<String> = emptyList(),
        root: String = "lib",
        tests: List<String> = emptyList(),
    ): FakeCargo {
        val dir = File(workspace, "crates/$name")
        val targets = JSONArray().put(target(root, name, File(dir, if (root == "bin") "src/main.rs" else "src/lib.rs")))
        tests.forEach { targets.put(target("test", it, File(dir, "tests/$it.rs"))) }
        packages.put(
            JSONObject()
                .put("name", name)
                .put("manifest_path", File(dir, "Cargo.toml").path)
                .put("targets", targets)
                .put("dependencies", JSONArray(uses.map { JSONObject().put("name", it) })),
        )
        return this
    }

    private fun target(
        kind: String,
        name: String,
        source: File,
    ) = JSONObject().put("kind", JSONArray().put(kind)).put("name", name).put("src_path", source.path)

    /** The output of [args], or null for another command. */
    fun answer(args: List<String>): String? =
        if (args.take(3) != listOf("env", "cargo", "metadata")) null else "warning: made up\n" + JSONObject().put("packages", packages).put("workspace_root", workspace.path)
}
