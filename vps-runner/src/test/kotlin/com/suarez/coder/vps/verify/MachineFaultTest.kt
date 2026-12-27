package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class MachineFaultTest {
    private val worktree = File("/work/job-1")

    private fun of(output: String) = MachineFault.of(output, worktree)?.words

    /** As Gradle 9.3.1 printed it on the server on 26 December 2026. */
    private fun initScript(path: String) =
        """

        FAILURE: Build failed with an exception.

        * Where:
        Initialization script '$path' line: 4

        * What went wrong:
        Could not set unknown property 'removeUnusedEntriesAfterDays' for object of type org.gradle.caching.local.DirectoryBuildCache.

        * Try:
        > Run with --stacktrace option to get the stack trace.

        BUILD FAILED in 1s
        """.trimIndent()

    @Test
    fun aSettingOfTheServerIsNotTheChangesFault() {
        assertEquals(
            "sunucudaki Gradle ayarı retention.gradle çalışmıyor, satır 4: Could not set unknown property 'removeUnusedEntriesAfterDays' for object of type org.gradle.caching.local.DirectoryBuildCache.",
            of(initScript("/opt/gradle-home/init.d/retention.gradle")),
        )
        assertEquals("sunucunun diski dolu", of("java.io.IOException: No space left on device\nBUILD FAILED in 3s"))
        assertEquals("sunucuda bu projenin istediği Android SDK yok", of("> SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable\nBUILD FAILED"))
    }

    @Test
    fun whatTheProjectCanRepairStaysAFailure() {
        assertNull("a script of the repository itself", of(initScript("/work/job-1/gradle/ci.gradle")))
        assertNull(of("e: file:///work/job-1/A.kt:3:1 Unresolved reference 'x'\nBUILD FAILED in 9s"))
        assertNull(of("HelloTest > greets() FAILED\nBUILD FAILED in 9s"))
        assertNull(of("* Where:\nBuild file '/work/job-1/build.gradle.kts' line: 4\n\n* What went wrong:\nPlugin not found\nBUILD FAILED"))
    }
}
