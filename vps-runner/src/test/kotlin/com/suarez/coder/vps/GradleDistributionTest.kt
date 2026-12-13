package com.suarez.coder.vps

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class GradleDistributionTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun repo(): File = tmp.newFolder("repo").also { File(it, "settings.gradle.kts").writeText("rootProject.name = \"x\"") }

    @Test
    fun wrapperPropertiesWin() {
        val r = repo()
        File(r, "gradle/wrapper").mkdirs()
        File(r, "gradle/wrapper/gradle-wrapper.properties")
            .writeText("distributionUrl=https\\://services.gradle.org/distributions/gradle-9.3.1-bin.zip\n")
        assertEquals("https://services.gradle.org/distributions/gradle-9.3.1-bin.zip", GradleDistribution.distributionUrlFor(r))
        assertEquals("gradle-9.3.1-bin", GradleDistribution.distName(GradleDistribution.distributionUrlFor(r)!!))
    }

    @Test
    fun ciGradleVersionIsTheFallback() {
        val r = repo()
        File(r, ".github/workflows").mkdirs()
        File(r, ".github/workflows/android.yml").writeText("steps:\n  - uses: gradle/actions/setup-gradle@v4\n    with:\n      gradle-version: '8.14.3'\n")
        assertEquals("https://services.gradle.org/distributions/gradle-8.14.3-bin.zip", GradleDistribution.distributionUrlFor(r))
    }

    @Test
    fun notAGradleBuild() {
        assertNull(GradleDistribution.distributionUrlFor(tmp.newFolder("web")))
    }

    @Test
    fun existingWrapperDownloadIsReused() {
        val userHome = tmp.newFolder("gh")
        val bin = File(userHome, "wrapper/dists/gradle-9.3.1-bin/abc123/gradle-9.3.1/bin/gradle")
        bin.parentFile.mkdirs()
        bin.writeText("#!/bin/sh\n")
        bin.setExecutable(true)
        val env = mapOf("GRADLE_USER_HOME" to userHome.path, "TESSERA_GRADLE_HOME" to tmp.newFolder("th").path)
        assertEquals(bin, GradleDistribution.ensure("https://example.invalid/gradle-9.3.1-bin.zip", { env[it] }))
    }

    @Test
    fun downloadsAndUnpacksOnce() {
        val zip = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { z ->
                z.putNextEntry(ZipEntry("gradle-9.9-bin/"))
                z.putNextEntry(ZipEntry("gradle-9.9/bin/gradle")); z.write("#!/bin/sh\necho ok\n".toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("gradle-9.9/lib/x.jar")); z.write(byteArrayOf(1, 2)); z.closeEntry()
            }
        }.toByteArray()
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(Buffer().write(zip)))
        server.start()
        try {
            val env = mapOf("GRADLE_USER_HOME" to tmp.newFolder("empty").path, "TESSERA_GRADLE_HOME" to tmp.newFolder("home").path)
            val url = server.url("/distributions/gradle-9.9-bin.zip").toString()
            val bin = GradleDistribution.ensure(url, { env[it] }, OkHttpClient())
            assertNotNull(bin)
            assertTrue(bin!!.canExecute())
            assertTrue(bin.path.endsWith("gradle-9.9-bin/gradle-9.9/bin/gradle"))
            // Second call is served from disk: the server has no more responses queued.
            assertEquals(bin, GradleDistribution.ensure(url, { env[it] }, OkHttpClient()))
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun localToolsUseTheProvisionedGradle() {
        val r = repo()
        val tools = VpsLocalTools(r)
        assertTrue(!tools.hasGradleWrapper())
        tools.gradleExecutable = "/opt/g/bin/gradle"
        assertTrue(tools.hasGradleWrapper())
    }
}
