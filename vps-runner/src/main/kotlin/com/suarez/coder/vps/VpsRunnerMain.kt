package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationStore
import com.suarez.coder.vps.core.MeaningIndex

/**
 * `./gradlew :vps-runner:installDist` ile üretilen dağıtımın giriş noktası.
 *
 * Ortam değişkenleri:
 *  - `VPS_RUNNER_PORT` (varsayılan 8788)
 *  - `VPS_RUNNER_HOST` (varsayılan 127.0.0.1; dış erişim Caddy TLS üzerinden)
 *  - `VPS_RUNNER_DATA_DIR` (varsayılan /opt/workspaces/tool-endpoints): iş geçmişi, kuyruk ve kayıtlar
 *  - `VPS_RUNNER_WORKTREES_DIR` (varsayılan /opt/workspaces/worktrees)
 *  - `SANDBOX_TOKEN`     (zorunlu, en az 32 karakter; yoksa sunucu başlamaz)
 *  - `TESSERA_CORE_HARNESS` (varsayılan açık): işler yeni çekirdek döngüde koşar. `0` eski çark döngüsüne döner;
 *    tek bir iş için `harness: "wheel"` aynı işi görür
 *
 * Aynı makinede ikinci bir örnek (ör. ölçüm için) kendi portunu ve bu iki dizini ayrı almalıdır: ortak dizinle açılan
 * örnek, çalışan örneğin işlerini yarım kalmış sayıp yeniden başlatır.
 */
fun main() {
    val port = System.getenv("VPS_RUNNER_PORT")?.toIntOrNull() ?: VpsHttpServer.DEFAULT_PORT
    val host = System.getenv("VPS_RUNNER_HOST")?.takeIf { it.isNotBlank() } ?: VpsHttpServer.DEFAULT_HOST
    val token = System.getenv("SANDBOX_TOKEN").orEmpty().trim()
    if (token.length < VpsHttpServer.MIN_TOKEN_CHARS || token == "change-me") {
        System.err.println("[vps-runner] SANDBOX_TOKEN eksik veya kısa (en az ${VpsHttpServer.MIN_TOKEN_CHARS} karakter). " +
            "Üretmek için: openssl rand -hex 32. Kimlik doğrulamasız başlatılmıyor.")
        kotlin.system.exitProcess(2)
    }
    // F14: optional scoped tokens. The admin token (SANDBOX_TOKEN) keeps full access; these two only narrow access.
    val readToken = System.getenv("TESSERA_RUNNER_TOKEN_READ").orEmpty().trim()
    val jobsToken = System.getenv("TESSERA_RUNNER_TOKEN_JOBS").orEmpty().trim()
    for ((name, scoped) in listOf("TESSERA_RUNNER_TOKEN_READ" to readToken, "TESSERA_RUNNER_TOKEN_JOBS" to jobsToken)) {
        if (scoped.isEmpty()) continue
        if (scoped.length < VpsHttpServer.MIN_TOKEN_CHARS || scoped == token) {
            System.err.println("[vps-runner] $name kısa veya SANDBOX_TOKEN ile aynı. Başlatılmıyor.")
            kotlin.system.exitProcess(2)
        }
    }
    val dataDir =
        System.getenv("VPS_RUNNER_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
            ?: java.io.File("/opt/workspaces/tool-endpoints")
    val worktreesDir =
        System.getenv("VPS_RUNNER_WORKTREES_DIR")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
            ?: java.io.File("/opt/workspaces/worktrees")
    val checkpointStore = com.suarez.coder.vps.checkpoint.JobCheckpointStore(java.io.File(dataDir, "job-checkpoints.json"))
    val abilities = com.suarez.coder.vps.abilities.Abilities(java.io.File(dataDir, "abilities"))
    val colab = com.suarez.coder.vps.colab.Colab(java.io.File(dataDir, "colab"))
    val studio = com.suarez.coder.vps.film.FilmStudio(java.io.File(dataDir, "studio"))
    runCatching { studio.putCommands() }.onFailure { System.err.println("[vps-runner] film stüdyosu hazırlanamadı: ${it.message}") }
    // Loading its model takes seconds, and nobody should wait for the server that long.
    val meaning = lazy { MeaningIndex.onThisMachine(java.io.File(dataDir, "meaning-index.bin")) }
    // A stand-in for GitHub, so that a second runner can be tried out without touching real pull requests.
    val githubApiBase = System.getenv("TESSERA_GITHUB_API")?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: "https://api.github.com"
    val server = VpsHttpServer(
        requestedPort = port,
        host = host,
        token = token,
        readToken = readToken,
        jobsToken = jobsToken,
        engine =
            VpsWheelJobRunner(
                workspacesRoot = worktreesDir,
                githubApiBase = githubApiBase,
                speculativeCriticEnabled = System.getenv("TESSERA_SPECULATIVE_CRITIC") != "0",
                explorationDuplicateReadBlock = System.getenv("TESSERA_BLOCK_DUPLICATE_READS") != "0",
                checkpointStore = checkpointStore,
                coreByDefault = true,
                conversations = ConversationStore(java.io.File(dataDir, "conversations")),
                abilities = abilities,
                colab = colab,
                meaning = meaning::value,
                studio = studio,
            ),
        githubApiBase = githubApiBase,
        toolWorkspacesRoot = dataDir,
        enablePricingCatalogSync = true,
        jobStoreDir = java.io.File(dataDir, "job-history"),
        checkpointStore = checkpointStore,
        abilities = abilities,
        colab = colab,
        studio = studio,
    )
    server.start()
    println("[vps-runner] Tessera Wheel v3 Kotlin/JVM sunucusu hazır: http://$host:${server.port} (auth=açık)")
    Thread({ meaning.value }, "meaning-index-load").apply { isDaemon = true }.start()
    Runtime.getRuntime().addShutdownHook(Thread {
            server.stop()
            abilities.services.closeAll()
            colab.closeAll()
            if (meaning.isInitialized()) meaning.value?.close()
        })
    // HttpServer iş parçacıkları süreci canlı tutar.
    Thread.currentThread().join()
}
