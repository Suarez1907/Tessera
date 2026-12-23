plugins {
    kotlin("jvm")
}

// Saf JVM çekirdek: Android bağımlılığı YOK. Java 17 (:app ile aynı hedef).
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
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")

    // KRİTİK Android R8/Dex kuralı: org.json yalnızca derleme zamanı görünür olmalı.
    // Android SDK zaten org.json sağladığı için :app'e ASLA implementation ile taşınmaz;
    // JVM testlerinde gerçek org.json testImplementation ile gelir.
    compileOnly("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
}

// PatternsRunOnAndroidTest reads the sources of the app too, so a change there has to run it again.
tasks.test {
    inputs.dir(rootProject.file("app/src/main/java")).withPropertyName("appSources").withPathSensitivity(PathSensitivity.RELATIVE)
}
