package com.suarez.coder.vps

import java.io.File

/**
 * Finds build tools that their installers put into the home folder, such as cargo. A login shell has them on its PATH. A
 * service has not, so on a machine with Rust the worker would find none.
 */
internal object Toolchains {
    private val IN_HOME = listOf(".cargo/bin", "go/bin", ".bun/bin", ".deno/bin", ".dotnet")
    private val ELSEWHERE = listOf("/usr/local/cargo/bin", "/usr/local/go/bin")

    /** The PATH for the commands of a job, and what else the tools need. The folders found here come after those of [path]. */
    fun environment(
        path: String,
        home: File = File(System.getProperty("user.home").orEmpty()),
        env: (String) -> String? = System::getenv,
    ): Map<String, String> {
        val known = path.split(File.pathSeparatorChar).filter { it.isNotEmpty() }
        val more = (IN_HOME.map { File(home, it) } + ELSEWHERE.map(::File)).filter { it.isDirectory }.map { it.path }
        return buildMap {
            put("PATH", (known + more).distinct().joinToString(File.pathSeparator))
            // rustup looks for its toolchains below HOME, and a service may have another one or none.
            for ((name, folder) in listOf("CARGO_HOME" to ".cargo", "RUSTUP_HOME" to ".rustup")) {
                val dir = File(home, folder)
                if (env(name).isNullOrEmpty() && dir.isDirectory) put(name, dir.path)
            }
        }
    }
}
