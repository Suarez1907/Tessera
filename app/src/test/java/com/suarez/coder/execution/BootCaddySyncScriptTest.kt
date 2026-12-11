package com.suarez.coder.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BootCaddySyncScriptTest {

    @Test
    fun bootCaddySync_alwaysWritesDualRouteAndPassesBashSyntax() {
        val script = locateScript()
        val text = script.readText()
        val heredoc = text.substringAfter("cat >\"\$TMP\" <<EOF").substringBefore("\nEOF")

        assertTrue(heredoc.contains("handle /v2/*")) // every Kotlin-runner route (merge, release, autopilot) behind TLS
        assertTrue(heredoc.contains("reverse_proxy 127.0.0.1:8788"))
        assertTrue(heredoc.contains("flush_interval -1"))
        assertTrue(heredoc.contains("reverse_proxy 127.0.0.1:8787"))

        val jobsRoute = heredoc.indexOf("handle /v2/*")
        val persistentProxy = heredoc.indexOf("127.0.0.1:8788")
        val fallbackProxy = heredoc.indexOf("127.0.0.1:8787")
        assertTrue(jobsRoute >= 0 && persistentProxy > jobsRoute)
        assertTrue(fallbackProxy > persistentProxy)

        val emptyIpExit = text.indexOf("if [ -z \"\$IP\" ]")
        val write = text.indexOf("cat >\"\$TMP\"")
        assertTrue(emptyIpExit >= 0 && emptyIpExit < write)

        val proc = ProcessBuilder("bash", "-n", script.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(output, 0, proc.waitFor())
    }

    private fun locateScript(): File {
        val userDir = System.getProperty("user.dir") ?: error("user.dir is unset")
        var dir: File? = File(userDir)
        repeat(6) {
            val current = dir ?: return@repeat
            val candidate = File(current, "runner/boot_caddy_sync.sh")
            if (candidate.isFile) return candidate
            dir = current.parentFile
        }
        error("runner/boot_caddy_sync.sh not found from ${System.getProperty("user.dir")}")
    }
}
