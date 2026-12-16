plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI: the Actions run number. Locally: the commit count, so a local build never goes back to versionCode 1.
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
    ?: runCatching {
        providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
    }.getOrDefault(1)

android {
    namespace = "com.suarez.coder"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.suarez.coder"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    // Release signing comes from the environment (GitHub Secrets in CI, ~/.gradle or shell locally):
    // TESSERA_KEYSTORE_FILE, TESSERA_KEYSTORE_PASSWORD, TESSERA_KEY_ALIAS, TESSERA_KEY_PASSWORD.
    // The keystore that used to live in the repository is public and must be treated as compromised; it is only a
    // fallback until the secrets exist (see SECURITY.md), and a build that uses it says so.
    val envKeystore = System.getenv("TESSERA_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }?.takeIf { it.isFile }
    signingConfigs {
        create("coder") {
            if (envKeystore != null) {
                storeFile = envKeystore
                storePassword = System.getenv("TESSERA_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TESSERA_KEY_ALIAS")
                keyPassword = System.getenv("TESSERA_KEY_PASSWORD")
            } else {
                logger.warn("Tessera: TESSERA_KEYSTORE_FILE yok, herkese açık eski anahtar kullanılıyor (yalnızca geçiş için).")
                storeFile = file("coder.keystore")
                storePassword = "coder123"
                keyAlias = "coder"
                keyPassword = "coder123"
            }
        }
    }

    buildTypes {
        release {
            buildConfigField("boolean", "SELF_UPDATE", "true")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("coder")
        }
        debug {
            buildConfigField("boolean", "SELF_UPDATE", "true")
            signingConfig = signingConfigs.getByName("coder")
        }
        // Google Play build: same code as release, but without REQUEST_INSTALL_PACKAGES (a restricted permission)
        // and without in-app APK installs; Play delivers updates. `./gradlew :app:bundlePlay`.
        create("play") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("coder")
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "SELF_UPDATE", "false")
        }
        // Release code, measurable: what the macrobenchmark installs (profileable, signed like release).
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("coder")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        disable += "NullSafeMutableLiveData"
        // CI'da bilgi amaçlı çalışır; hatalar raporlanır ama derlemeyi durdurmaz.
        abortOnError = false
        textReport = true
        textOutput = file("build/reports/lint-results-debug.txt")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("roborazzi.test.record", "true")
            it.systemProperty("tessera.updateReadmeShots", if (project.hasProperty("updateReadmeShots")) "true" else "false")
            // Fast CI: ./gradlew :app:testDebugUnitTest -PskipVisualTests=true skips Roborazzi screenshot classes.
            if (project.findProperty("skipVisualTests") == "true") {
                it.filter {
                    excludeTestsMatching("*Screenshot*")
                    excludeTestsMatching("*ReadmeScreenshots*")
                    excludeTestsMatching("com.suarez.coder.screens.*")
                }
            }
            // ~72 Robolectric classes: enough heap, and a fresh JVM every 40 classes so memory does not pile up.
            it.maxHeapSize = "3g"
            it.setForkEvery(40)
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2",
            )
            it.systemProperty("robolectric.dependency.repo.id", "mavenCentral")
        }
    }
    packaging {
        jniLibs {
            // Ensure libLiteRtDispatch_MediaTek.so / libLiteRtCompilerPlugin_MediaTek.so / liblitertlm_jni.so
            // are extracted into context.applicationInfo.nativeLibraryDir so Backend.NPU(nativeLibraryDir) finds them.
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Saf JVM çekirdek modül (Wheel v2 / MMU / AutoRecovery / Watchdog / Http): paket adları birebir korunur.
    implementation(project(":core"))
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.18.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation("org.yaml:snakeyaml:2.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // Screenshot tests on the JVM (Robolectric + Roborazzi), used to check the UI without an emulator.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // Real org.json on the JVM test classpath (Android's version is only a stub there).
    testImplementation("org.json:json:20240303")
}
