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
    val dataDir =
        System.getenv("VPS_RUNNER_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { java.io.File(it) }
            ?: java.io.File("/opt/workspaces/tool-endpoints")
    val server = VpsHttpServer(
        requestedPort = port,
        host = host,
        token = token,
        engine = VpsWheelJobRunner(speculativeCriticEnabled = System.getenv("TESSERA_SPECULATIVE_CRITIC") != "0"),
        enablePricingCatalogSync = true,
        jobStoreDir = java.io.File(dataDir, "job-history"),
    )
    server.start()
    println("[vps-runner] Tessera Wheel v3 Kotlin/JVM sunucusu hazır: http://$host:${server.port} (auth=açık)")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    // HttpServer iş parçacıkları süreci canlı tutar.
    Thread.currentThread().join()
}
