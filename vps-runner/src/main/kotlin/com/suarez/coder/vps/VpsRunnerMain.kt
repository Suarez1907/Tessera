package com.suarez.coder.vps

/**
 * `./gradlew :vps-runner:installDist` ile üretilen dağıtımın giriş noktası.
 *
 * Ortam değişkenleri:
 *  - `VPS_RUNNER_PORT` (varsayılan 8788)
 *  - `VPS_RUNNER_HOST` (varsayılan 127.0.0.1; dış erişim Caddy TLS üzerinden)
 *  - `SANDBOX_TOKEN`     (zorunlu, en az 32 karakter; yoksa sunucu başlamaz)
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
    val checkpointStore = com.suarez.coder.vps.checkpoint.JobCheckpointStore(java.io.File(dataDir, "job-checkpoints.json"))
    val server = VpsHttpServer(
        requestedPort = port,
        host = host,
        token = token,
        readToken = readToken,
        jobsToken = jobsToken,
        engine =
            VpsWheelJobRunner(
                speculativeCriticEnabled = System.getenv("TESSERA_SPECULATIVE_CRITIC") != "0",
                explorationDuplicateReadBlock = System.getenv("TESSERA_BLOCK_DUPLICATE_READS") != "0",
                checkpointStore = checkpointStore,
            ),
        enablePricingCatalogSync = true,
        jobStoreDir = java.io.File(dataDir, "job-history"),
        checkpointStore = checkpointStore,
    )
    server.start()
    println("[vps-runner] Tessera Wheel v3 Kotlin/JVM sunucusu hazır: http://$host:${server.port} (auth=açık)")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    // HttpServer iş parçacıkları süreci canlı tutar.
    Thread.currentThread().join()
}
