package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Gradle for repositories that have a Gradle build but no `gradlew` script (field report: Ek-i-yeni ships
 * `gradle/wrapper/gradle-wrapper.properties` and builds in CI with `gradle/actions/setup-gradle`). Without this the
 * job skipped every local check and the worker spent its turns trying to install Gradle by hand.
 *
 * The version comes from the wrapper properties, else from a `gradle-version:` line in the CI workflows. An existing
 * wrapper download under `GRADLE_USER_HOME` is reused; otherwise the distribution is downloaded once into
 * `TESSERA_GRADLE_HOME` (default `~/.tessera/gradle`).
 */
object GradleDistribution {
    private val installLocks = ConcurrentHashMap<String, Any>()
    private val VERSION = Regex("^[0-9]+(\\.[0-9]+){1,2}(-[A-Za-z0-9.-]+)?$")
    private val CI_VERSION = Regex("""gradle-version:\s*['"]?([0-9][0-9A-Za-z.-]*)['"]?""")
    private val DIST_NAME = Regex("""(gradle-[0-9][0-9A-Za-z.-]*-(bin|all))\.zip$""")

    /** True when the root holds a Gradle build. */
    fun isGradleBuild(root: File): Boolean =
        listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle").any { File(root, it).isFile }

    /** The distribution URL this repository asks for, or null when it is not a Gradle build. */
    fun distributionUrlFor(root: File): String? {
        if (!isGradleBuild(root)) return null
        val props = File(root, "gradle/wrapper/gradle-wrapper.properties")
        if (props.isFile) {
            val p = Properties()
            runCatching { props.inputStream().use { p.load(it) } }
            p.getProperty("distributionUrl")?.trim()?.takeIf { it.startsWith("https://") && DIST_NAME.containsMatchIn(it) }
                ?.let { return it }
        }
        val workflows = File(root, ".github/workflows").listFiles { f -> f.name.endsWith(".yml") || f.name.endsWith(".yaml") }
        workflows?.sortedBy { it.name }?.forEach { wf ->
            val v = CI_VERSION.find(runCatching { wf.readText() }.getOrDefault(""))?.groupValues?.get(1)
            if (v != null && VERSION.matches(v)) return "https://services.gradle.org/distributions/gradle-$v-bin.zip"
        }
        return null
    }

    /** `gradle-9.3.1-bin` for a distribution URL. */
    fun distName(url: String): String? = DIST_NAME.find(url)?.groupValues?.get(1)

    /** A `bin/gradle` already unpacked by a wrapper under `GRADLE_USER_HOME` (no download needed). */
    fun findInWrapperDists(name: String, envProvider: (String) -> String?): File? {
        val userHome = envProvider("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() }
            ?: (System.getProperty("user.home") + "/.gradle")
        val dists = File(userHome, "wrapper/dists/$name")
        val home = name.removeSuffix("-bin").removeSuffix("-all")
        return dists.listFiles()?.asSequence()
            ?.map { File(it, "$home/bin/gradle") }
            ?.firstOrNull { it.isFile && it.canExecute() }
    }

    fun home(envProvider: (String) -> String?): File =
        File(envProvider("TESSERA_GRADLE_HOME")?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.tessera/gradle"))

    /** Returns an executable `gradle` for [url], downloading it once if needed; null when that fails. */
    fun ensure(
        url: String,
        envProvider: (String) -> String? = System::getenv,
        client: OkHttpClient = Http.client,
        onLog: (String) -> Unit = {},
    ): File? {
        val name = distName(url) ?: return null
        findInWrapperDists(name, envProvider)?.let { return it }
        val dir = File(home(envProvider), name)
        val gradleHome = name.removeSuffix("-bin").removeSuffix("-all")
        val bin = File(dir, "$gradleHome/bin/gradle")
        if (bin.isFile && bin.canExecute()) return bin
        return synchronized(installLocks.getOrPut(name) { Any() }) {
            if (bin.isFile && bin.canExecute()) return@synchronized bin
            onLog("Gradle ${gradleHome.removePrefix("gradle-")} indiriliyor (yalnızca ilk kez)…")
            val staging = File(dir.parentFile, "$name.part")
            runCatching {
                staging.deleteRecursively()
                staging.mkdirs()
                val dl = client.newBuilder().followRedirects(true).readTimeout(5, TimeUnit.MINUTES)
                    .callTimeout(15, TimeUnit.MINUTES).build()
                dl.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                    val body = resp.body ?: error("boş yanıt")
                    unzip(ZipInputStream(body.byteStream()), staging)
                }
                val stagedBin = File(staging, "$gradleHome/bin/gradle")
                check(stagedBin.isFile) { "zip içinde $gradleHome/bin/gradle yok" }
                stagedBin.setExecutable(true, false)
                dir.deleteRecursively()
                check(staging.renameTo(dir)) { "taşınamadı" }
                onLog("Gradle kuruldu: ${bin.path}")
                bin
            }.getOrElse { e ->
                onLog("Gradle kurulamadı: ${e.message}")
                staging.deleteRecursively()
                null
            }
        }
    }

    internal fun unzip(zip: ZipInputStream, target: File) {
        val base = target.canonicalPath + File.separator
        zip.use {
            while (true) {
                val entry = it.nextEntry ?: break
                val out = File(target, entry.name)
                check(out.canonicalPath.startsWith(base)) { "zip girdisi hedef dışına çıkıyor: ${entry.name}" }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { o -> it.copyTo(o) }
                    if (out.parentFile?.name == "bin") out.setExecutable(true, false)
                }
            }
        }
    }
}
