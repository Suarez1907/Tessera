package com.suarez.coder.vps.rust

import java.io.File

/**
 * Detects a Rust workspace (`Cargo.toml` at repo root or `backend/Cargo.toml`) and
 * runs fmt/clippy/test inside `rust:1.92-slim-bookworm` with the worktree mounted at `/src`.
 * The fmt and clippy steps add their rustup component first, because the slim image has neither.
 */
class RustDockerVerifier(
    private val runner: CommandRunner = CommandRunner { cmd, cwd ->
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (cwd != null) pb.directory(cwd)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        CommandOutcome(code, out, "")
    },
    private val image: String = DEFAULT_IMAGE,
) {
    fun detectWorkspace(worktree: File): File? = com.suarez.coder.vps.BuildRootDetector.cargoRoot(worktree)

    fun isRustWorkspace(worktree: File): Boolean = detectWorkspace(worktree) != null

    fun dockerVerifyCommands(workspaceAbs: String): List<List<String>> {
        val mount = "$workspaceAbs:/src"
        fun cargo(vararg args: String): List<String> =
            listOf(
                "docker", "run", "--rm",
                "-v", mount,
                "-w", "/src",
                image,
            ) + args
        // The slim image ships without rustfmt and clippy ("'cargo-fmt' is not installed for the
        // toolchain"), so the step that needs one installs it first inside its own container.
        fun withComponent(component: String, cargoCmd: String): List<String> =
            cargo("sh", "-c", "rustup component add $component >/dev/null 2>&1 || true; exec $cargoCmd")
        return listOf(
            withComponent("rustfmt", "cargo fmt --check"),
            withComponent("clippy", "cargo clippy -- -D warnings"),
            cargo("cargo", "test"),
        )
    }

    fun verify(worktree: File): RustVerifyResult {
        val ws = detectWorkspace(worktree) ?: return RustVerifyResult(skipped = true, message = "not a rust workspace")
        val cmds = dockerVerifyCommands(ws.absolutePath)
        val logs = StringBuilder()
        for (cmd in cmds) {
            val outcome = runner.run(cmd, ws)
            logs.append(cmd.joinToString(" ")).append('\n')
            logs.append(outcome.stdout).append(outcome.stderr)
            if (outcome.exitCode != 0) {
                return RustVerifyResult(
                    skipped = false,
                    ok = false,
                    exitCode = outcome.exitCode,
                    log = logs.toString(),
                )
            }
        }
        return RustVerifyResult(skipped = false, ok = true, exitCode = 0, log = logs.toString())
    }

    companion object {
        const val DEFAULT_IMAGE = "rust:1.92-slim-bookworm"
    }
}

data class RustVerifyResult(
    val skipped: Boolean,
    val ok: Boolean = skipped,
    val exitCode: Int = 0,
    val log: String = "",
    val message: String = "",
)
