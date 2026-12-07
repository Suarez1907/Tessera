package com.suarez.coder.vps

/**
 * `./gradlew :vps-runner:installDist` ile üretilen dağıtımın giriş noktası.
 *
 * Ortam değişkenleri:
 *  - `VPS_RUNNER_PORT` (varsayılan 8788)
 *  - `VPS_RUNNER_HOST` (varsayılan 0.0.0.0)
 *  - `SANDBOX_TOKEN`     (boşsa Bearer doğrulaması devre dışı)
 */
fun main() {
    val port = System.getenv("VPS_RUNNER_PORT")?.toIntOrNull() ?: VpsHttpServer.DEFAULT_PORT
    val host = System.getenv("VPS_RUNNER_HOST")?.takeIf { it.isNotBlank() } ?: VpsHttpServer.DEFAULT_HOST
    val token = System.getenv("SANDBOX_TOKEN").orEmpty()
    val server = VpsHttpServer(
        requestedPort = port,
        host = host,
        token = token,
        engine = VpsWheelJobRunner(),
        enablePricingCatalogSync = true,
    )
    server.start()
    println("[vps-runner] Tessera Wheel v3 Kotlin/JVM sunucusu hazır: http://$host:${server.port} (auth=${if (token.isBlank()) "kapalı" else "açık"})")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    // HttpServer iş parçacıkları süreci canlı tutar.
    Thread.currentThread().join()
}
