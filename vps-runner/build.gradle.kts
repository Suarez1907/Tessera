plugins {
    kotlin("jvm")
    application
}

// Saf Kotlin/JVM VPS koşucusu: Android SDK gerektirmez. Java 17 (:app / :core ile aynı hedef).
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
}

dependencies {
    // Wheel v2, L1/L2 MMU, FailureChord, Watchdog, AutoRecovery, ProofGate, SecretScanner, Http retry.
    implementation(project(":core"))
    // :core org.json'u compileOnly tutar (Android R8 kuralı); JVM sunucusunda gerçek org.json burada.
    implementation("org.json:json:20240303")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // all-MiniLM-L6-v2 CPU çıkarımı (OnnxMiniLmEmbeddingBackend). Sürüm sabit; model çalışma zamanında indirilmez.
    implementation("com.microsoft.onnxruntime:onnxruntime:1.19.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

application {
    mainClass.set("com.suarez.coder.vps.VpsRunnerMainKt")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        showStackTraces = true
    }
}
