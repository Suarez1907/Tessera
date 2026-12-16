package com.suarez.coder.vps.rust

/** Testable process launcher used by [RustDockerVerifier]. */
fun interface CommandRunner {
    fun run(command: List<String>, workingDir: java.io.File?): CommandOutcome
}

data class CommandOutcome(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
)
