package com.suarez.coder.qa

/**
 * Google Play Store & Apple App Store Yayın-Öncesi Uyumluluk Denetçisi.
 *
 * Gerçek manifest, gradle, ağ güvenliği, erişilebilirlik ve kaynak kod kuralları üzerinde
 * statik tarama yapar; sahte yer tutucu üretmeden kesin `dosya:satır`, önem seviyesi
 * (`BLOCKER`, `WARN`, `PASS`) ve düzeltme önerisi döndürür.
 */
object StoreComplianceAuditor {

    enum class Severity { BLOCKER, WARN, PASS }

    data class Finding(
        val severity: Severity,
        val category: String,
        val ruleId: String,
        val path: String,
        val line: Int,
        val detail: String,
        val fix: String,
    )

    data class AuditReport(
        val findings: List<Finding>,
    ) {
        val blockerCount: Int get() = findings.count { it.severity == Severity.BLOCKER }
        val warnCount: Int get() = findings.count { it.severity == Severity.WARN }
        val passCount: Int get() = findings.count { it.severity == Severity.PASS }
        val blocksPublish: Boolean get() = blockerCount > 0

        fun summary(): String = buildString {
            appendLine("=== Mağaza Uyumluluk Denetimi: $blockerCount BLOCKER · $warnCount WARN · $passCount PASS ===")
            for (f in findings.sortedBy { it.severity.ordinal }) {
                val loc = if (f.line > 0) "${f.path}:${f.line}" else f.path
                appendLine("- [${f.severity}] (${f.category}/${f.ruleId}) $loc: ${f.detail}")
                if (f.fix.isNotBlank() && f.severity != Severity.PASS) {
                    appendLine("  Çözüm: ${f.fix}")
                }
            }
        }.trim()
    }

    /**
     * Verilen repo dosya haritası (`path -> content`) üzerinde Play Store + App Store denetimi çalıştırır.
     */
    fun audit(files: Map<String, String>): AuditReport {
        val out = ArrayList<Finding>()
        if (files.isEmpty()) {
            return AuditReport(listOf(Finding(Severity.WARN, "General", "empty-input", "-", 0, "Denetlenecek dosya yok.", "Manifest ve Gradle dosyalarını dahil edin.")))
        }

        val manifests = files.filterKeys { it.endsWith("AndroidManifest.xml", ignoreCase = true) }
        val gradles = files.filterKeys { it.endsWith("build.gradle.kts", true) || it.endsWith("build.gradle", true) }
        val netConfigs = files.filterKeys { it.endsWith("network_security_config.xml", ignoreCase = true) }
        val plists = files.filterKeys { it.endsWith("Info.plist", ignoreCase = true) }
        val ktFiles = files.filterKeys { it.endsWith(".kt", true) || it.endsWith(".java", true) }

        auditGradle(gradles, out)
        auditManifests(manifests, out)
        auditNetworkSecurity(netConfigs, manifests, out)
        auditIosPlist(plists, out)
        auditCodeAndAccessibility(ktFiles, out)

        if (out.none { it.severity == Severity.BLOCKER }) {
            out += Finding(Severity.PASS, "PublishGate", "no-blockers", "project", 0, "Mağaza yayınını durduran BLOCKER bulgu yok.", "")
        }
        return AuditReport(out)
    }

    private fun auditGradle(gradles: Map<String, String>, out: MutableList<Finding>) {
        for ((path, text) in gradles) {
            val targetMatch = Regex("""targetSdk\s*[= ]\s*(\d+)""").find(text)
            if (targetMatch != null) {
                val sdk = targetMatch.groupValues[1].toIntOrNull() ?: 0
                val line = lineOf(text, targetMatch.range.first)
                if (sdk < 35) {
                    out += Finding(Severity.BLOCKER, "SDK", "target-sdk-35", path, line, "targetSdk=$sdk; Play Store yeni yayınlar için API 35+ gerektirir.", "targetSdk = 35 (veya üzeri) yapın.")
                } else {
                    out += Finding(Severity.PASS, "SDK", "target-sdk-35", path, line, "targetSdk=$sdk API 35+ şartını karşılıyor.", "")
                }
            }
            if (text.contains("isDebuggable = true") || text.contains("debuggable true")) {
                val idx = text.indexOf("debuggable", ignoreCase = true)
                out += Finding(Severity.BLOCKER, "Release", "release-debuggable", path, lineOf(text, idx), "Release yapısında debuggable=true tespit edildi.", "Yayın varyantında debuggable ayarını kaldırın.")
            }
            if (text.contains("applicationId") && !text.contains("isMinifyEnabled = true") && !text.contains("minifyEnabled true")) {
                out += Finding(Severity.WARN, "Release", "r8-minify", path, 1, "Release küçültme/R8 (isMinifyEnabled = true) doğrulanamadı.", "Release buildType içinde isMinifyEnabled = true etkinleştirin.")
            }
            if (text.contains("applicationId \"com.example") || text.contains("applicationId = \"com.example")) {
                val idx = text.indexOf("com.example")
                out += Finding(Severity.BLOCKER, "Identity", "example-package", path, lineOf(text, idx), "Örnek paket adı (com.example.*) mağazaya yüklenemez.", "Benzersiz domain tabanlı applicationId belirleyin.")
            }
        }
    }

    private fun auditManifests(manifests: Map<String, String>, out: MutableList<Finding>) {
        for ((path, text) in manifests) {
            if (text.contains("QUERY_ALL_PACKAGES")) {
                val idx = text.indexOf("QUERY_ALL_PACKAGES")
                out += Finding(Severity.BLOCKER, "Permissions", "query-all-packages", path, lineOf(text, idx), "QUERY_ALL_PACKAGES izni Play Console özel beyanı olmadan ret sebebidir.", "<queries> ile yalnızca gereken paketleri tanımlayın veya izni kaldırın.")
            }
            if (text.contains("MANAGE_EXTERNAL_STORAGE")) {
                val idx = text.indexOf("MANAGE_EXTERNAL_STORAGE")
                out += Finding(Severity.BLOCKER, "Permissions", "manage-external-storage", path, lineOf(text, idx), "MANAGE_EXTERNAL_STORAGE kapsamlı dosya yöneticisi olmayan uygulamalarda reddedilir.", "SAF (OpenDocument) veya MediaStore kullanın.")
            }
            if (text.contains("<service") && !text.contains("foregroundServiceType") && text.contains("FOREGROUND_SERVICE")) {
                val idx = text.indexOf("FOREGROUND_SERVICE")
                out += Finding(Severity.BLOCKER, "Android14+", "fgs-type-missing", path, lineOf(text, idx), "FOREGROUND_SERVICE izni var ancak <service android:foregroundServiceType=...> eksik.", "Her foreground servis için dataSync/mediaPlayback/specialUse vb. tip ekleyin.")
            }
            // <activity / service / receiver> with <intent-filter> must declare android:exported
            val compRegex = Regex("""<(activity|service|receiver)\b([^>]*)>([\s\S]*?)</\1>""")
            for (m in compRegex.findAll(text)) {
                val attrs = m.groupValues[2]
                val body = m.groupValues[3]
                if (body.contains("<intent-filter") && !attrs.contains("android:exported")) {
                    out += Finding(Severity.BLOCKER, "Manifest", "missing-exported", path, lineOf(text, m.range.first), "<intent-filter> içeren bileşende android:exported eksik (Android 12+ derleme/ret hatası).", "android:exported=\"true\" veya \"false\" ekleyin.")
                }
            }
            if (text.contains("allowBackup=\"true\"")) {
                val idx = text.indexOf("allowBackup=\"true\"")
                out += Finding(Severity.WARN, "Security", "allow-backup", path, lineOf(text, idx), "android:allowBackup=\"true\" hassas verilerin bulut yedeğine gitmesine yol açabilir.", "Hassas anahtarları EncryptedSharedPreferences'a alıp backup kurallarıyla hariç tutun.")
            }
        }
    }

    private fun auditNetworkSecurity(netConfigs: Map<String, String>, manifests: Map<String, String>, out: MutableList<Finding>) {
        for ((path, text) in manifests) {
            if (text.contains("usesCleartextTraffic=\"true\"")) {
                val idx = text.indexOf("usesCleartextTraffic")
                out += Finding(Severity.BLOCKER, "Network", "cleartext-manifest", path, lineOf(text, idx), "Global usesCleartextTraffic=\"true\" Play Store güvenlik incelemesinde uyarı/ret üretir.", "HTTPS kullanın; gerekiyorsa yalnızca network_security_config ile yerel/izole alanlara izin verin.")
            }
        }
        for ((path, text) in netConfigs) {
            if (text.contains("cleartextTrafficPermitted=\"true\"") && text.contains("base-config")) {
                val idx = text.indexOf("cleartextTrafficPermitted")
                out += Finding(Severity.WARN, "Network", "cleartext-base-config", path, lineOf(text, idx), "base-config düzeyinde şifresiz HTTP açık.", "Sadece domain-config içinde gereken IP/yerel ağ için izin verin.")
            }
        }
    }

    private fun auditIosPlist(plists: Map<String, String>, out: MutableList<Finding>) {
        for ((path, text) in plists) {
            if (text.contains("NSAllowsArbitraryLoads") && text.contains("<true/>")) {
                val idx = text.indexOf("NSAllowsArbitraryLoads")
                out += Finding(Severity.BLOCKER, "AppStore", "ats-arbitrary-loads", path, lineOf(text, idx), "App Transport Security tamamen kapatılmış (NSAllowsArbitraryLoads=true).", "HTTPS kullanın veya NSExceptionDomains ile sınırlayın.")
            }
            val usageKeys = listOf("NSCameraUsageDescription", "NSMicrophoneUsageDescription", "NSPhotoLibraryUsageDescription")
            for (k in usageKeys) {
                if (text.contains(k) && Regex("""$k</key>\s*<string>\s*</string>""").containsMatchIn(text)) {
                    out += Finding(Severity.BLOCKER, "AppStore", "empty-usage-desc", path, lineOf(text, text.indexOf(k)), "$k açıklama metni boş.", "Kullanıcıya amacını açıklayan net bir metin yazın.")
                }
            }
        }
    }

    private fun auditCodeAndAccessibility(ktFiles: Map<String, String>, out: MutableList<Finding>) {
        var anrRisks = 0
        var emptyDesc = 0
        for ((path, text) in ktFiles) {
            if (text.contains("TrustAllCerts") || text.contains("AllowAllHostnameVerifier") || Regex("""checkServerTrusted\s*\([^)]*\)\s*\{\s*\}""").containsMatchIn(text)) {
                val line = lineOf(text, maxOf(0, text.indexOf("checkServerTrusted")))
                out += Finding(Severity.BLOCKER, "Security", "ssl-trust-all", path, line, "TLS sertifika doğrulamasını devre dışı bırakan kod tespit edildi (kesin mağaza reddi).", "Standart platform TrustManager doğrulamasını kullanın.")
            }
            if (text.contains("runBlocking") && path.contains("/ui/", ignoreCase = true) && anrRisks < 5) {
                anrRisks++
                out += Finding(Severity.WARN, "Performance", "ui-runblocking", path, lineOf(text, text.indexOf("runBlocking")), "UI dosyasında runBlocking kullanımı ANR riski oluşturabilir.", "suspend + LaunchedEffect / viewModelScope kullanın.")
            }
            if (text.contains("Image(") && text.contains("contentDescription = null") && !path.contains("Test") && emptyDesc < 3) {
                emptyDesc++
                out += Finding(Severity.WARN, "Accessibility", "missing-content-desc", path, lineOf(text, text.indexOf("contentDescription = null")), "Önemli görsellerde contentDescription = null ekran okuyucu erişilebilirliğini düşürür.", "Dekoratif değilse açıklayıcı metin verin.")
            }
        }
    }

    private fun lineOf(text: String, offset: Int): Int =
        if (offset <= 0) 1 else text.take(offset.coerceAtMost(text.length)).count { it == '\n' } + 1
}
