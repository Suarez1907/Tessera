pluginManagement {
    repositories {
        google()
        mavenCentral()
        // Maven Central yanıt vermezse Google'ın aynası kullanılır.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Maven Central yanıt vermezse Google'ın aynası kullanılır.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
    }
}
rootProject.name = "Coder"
include(":app")
// Saf Kotlin/JVM çekirdek (Wheel v2, L1/L2 MMU, FailureChord, AutoRecovery, Watchdog, Http retry):
// hem :app hem de ileride :vps-runner aynı bytecode'u kullanır. Android SDK gerektirmez.
include(":core")
// Aşama 2 — Tek kod tabanlı Kotlin/JVM VPS sunucusu: :core bytecode'unu doğrudan çalıştırır.
include(":vps-runner")
// Startup measurement on an emulator (GitHub Actions: coder-perf.yml); only its "benchmark" variant is built.
include(":macrobenchmark")
