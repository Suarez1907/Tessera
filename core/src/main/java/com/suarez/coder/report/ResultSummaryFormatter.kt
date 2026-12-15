package com.suarez.coder.report

/**
 * Ham çalıştırma/teslimat çıktılarını (VPS teslimat kartı metni, ajan tur özetleri)
 * son kullanıcı dostu [CleanResultReport]'a dönüştürür ve Türkçe düz metin render eder.
 *
 * Birincil yüzey: "Ne yapıldı / Değişen dosyalar / Sonuç·PR".
 * Tüm teknik telemetri katlanık "Detaylar" yükünde (sırlar maskeli) korunur.
 *
 * Saf Kotlin: Android bağımlılığı yok, IO yok, ağ yok.
 */
object ResultSummaryFormatter {
    private val PR_NUMBER = Regex("/pull/(\\d+)")
    private val DIFF_STAT_FILE = Regex("^\\s*(\\S.*?)\\s+\\|\\s+(?:\\d+|Bin)\\b")
    private val FILES_CHANGED_SUMMARY = Regex("(\\d+)\\s+files?\\s+changed")

    /**
     * VPS teslimat kartı metninden ("Teslimat tamamlandı / PR: / Dal: / Commit: / GitHub CI: /
     * Test: / Dosyalar: / Not:" alanları) temiz rapor üretir.
     */
    fun fromDeliveryCard(card: String): CleanResultReport {
        fun field(label: String): String? =
            Regex("(?m)^${Regex.escape(label)}:\\s*(.+)$")
                .find(card)
                ?.groupValues
                ?.get(1)
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != "yok" }

        val firstLine =
            card
                .lineSequence()
                .firstOrNull()
                ?.trim()
                .orEmpty()
        val emptyDelivery = firstLine.startsWith("Teslimat yok")
        val prUrl = field("PR")?.takeIf { it.startsWith("http") }
        val ci = field("GitHub CI")
        val test = field("Test")
        val commit = field("Commit")
        val failing = field("Kırmızı kontroller")
        val note = field("Not")
        val diffStat = diffStatBlock(card)
        val changedFiles = parseDiffStatFiles(diffStat)
        val declared =
            FILES_CHANGED_SUMMARY
                .find(diffStat)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()

        val status =
            when {
                failing != null || ci?.equals("FAILURE", ignoreCase = true) == true -> {
                    if (prUrl != null) ReportStatus.PARTIAL else ReportStatus.FAILED
                }

                emptyDelivery && prUrl == null && commit == null -> {
                    ReportStatus.EMPTY
                }

                prUrl != null || commit != null -> {
                    ReportStatus.SUCCESS
                }

                else -> {
                    ReportStatus.EMPTY
                }
            }

        return CleanResultReport(
            whatHappened = buildWhatHappened(status, changedFiles.size.takeIf { it > 0 } ?: declared ?: 0, prUrl != null, note),
            changedFiles = changedFiles,
            declaredFileCount = declared,
            status = status,
            prNumber =
                prUrl?.let {
                    PR_NUMBER
                        .find(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                },
            prUrl = prUrl,
            testVerdict = test?.let { TelemetryScrubber.scrubAndMask(it) },
            ciVerdict = ci,
            detailsRaw = TelemetryScrubber.detailsPayload(card),
            redacted = TelemetryScrubber.containsSecret(card),
        )
    }

    /**
     * Serbest biçimli çalıştırma özetinden temiz rapor üretir. Birincil alanlar
     * telemetriden arındırılır; [rawDetails] yalnızca sır maskesiyle "Detaylar"a taşınır.
     */
    fun fromRun(
        whatHappened: String?,
        changedFiles: List<String> = emptyList(),
        status: ReportStatus = ReportStatus.SUCCESS,
        prUrl: String? = null,
        testVerdict: String? = null,
        ciVerdict: String? = null,
        rawDetails: String = "",
    ): CleanResultReport {
        val cleanFiles =
            changedFiles
                .map { TelemetryScrubber.scrubAndMask(it) }
                .filter { it.isNotBlank() }
                .distinct()
        val cleanWhat =
            TelemetryScrubber
                .scrubAndMask(whatHappened.orEmpty())
                .ifBlank { buildWhatHappened(status, cleanFiles.size, prUrl != null, null) }
        return CleanResultReport(
            whatHappened = cleanWhat,
            changedFiles = cleanFiles,
            status = status,
            prNumber =
                prUrl?.let {
                    PR_NUMBER
                        .find(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                },
            prUrl = prUrl,
            testVerdict = testVerdict?.let { TelemetryScrubber.scrubAndMask(it) }?.takeIf { it.isNotBlank() },
            ciVerdict = ciVerdict?.takeIf { it.isNotBlank() },
            detailsRaw = TelemetryScrubber.detailsPayload(rawDetails),
            redacted =
                TelemetryScrubber.containsSecret(rawDetails) ||
                    TelemetryScrubber.containsSecret(whatHappened.orEmpty()),
        )
    }

    /** "Dosyalar:" alanı + devamındaki diff --stat satırlarını (bir sonraki etikete kadar) toplar. */
    private fun diffStatBlock(card: String): String {
        val lines = card.lines()
        val start = lines.indexOfFirst { it.trimStart().startsWith("Dosyalar:") }
        if (start < 0) return ""
        val out = StringBuilder(lines[start].substringAfter("Dosyalar:").trim())
        for (i in (start + 1) until lines.size) {
            val l = lines[i]
            if (DIFF_STAT_FILE.containsMatchIn(l) || FILES_CHANGED_SUMMARY.containsMatchIn(l)) {
                out.append('\n').append(l.trim())
            } else {
                break
            }
        }
        return out.toString()
    }

    /** git diff --stat çıktısından dosya yollarını ayrıştırır. */
    fun parseDiffStatFiles(diffStat: String): List<String> =
        diffStat
            .lineSequence()
            .mapNotNull { line ->
                DIFF_STAT_FILE
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.trim()
            }.filter { it.isNotBlank() }
            .distinct()
            .toList()

    /** Düz metin Türkçe özet: Ne yapıldı / Değişen dosyalar / Sonuç. */
    fun renderPlainTr(report: CleanResultReport): String =
        buildString {
            appendLine("Ne yapıldı: ${report.whatHappened}")
            val files = report.changedFiles
            appendLine(
                when {
                    files.isEmpty() && report.fileCount > 0 -> {
                        "Değişen dosyalar: ${report.fileCount}"
                    }

                    files.isEmpty() -> {
                        "Değişen dosyalar: yok"
                    }

                    else -> {
                        "Değişen dosyalar: ${report.fileCount} → " +
                            files.take(6).joinToString(", ") +
                            if (files.size > 6) " …" else ""
                    }
                },
            )
            val outcome =
                buildList {
                    add(report.statusLabelTr)
                    // Birincil düz metinde ham http URL'si görünmez: PR no varsa o, yoksa şemasız adres.
                    report.prNumber?.let { add("PR #$it") }
                        ?: report.prUrl?.let {
                            add("PR: " + it.removePrefix("https://").removePrefix("http://"))
                        }
                    report.testVerdict?.let { add("Test: $it") }
                    report.ciVerdict?.let { add("CI: $it") }
                }
            append("Sonuç: ")
            append(outcome.joinToString(" · "))
        }

    private fun buildWhatHappened(
        status: ReportStatus,
        fileCount: Int,
        hasPr: Boolean,
        note: String?,
    ): String {
        val filesPhrase = if (fileCount > 0) "$fileCount dosya güncellendi" else "değişiklikler kaydedildi"
        val base =
            when (status) {
                ReportStatus.SUCCESS -> {
                    if (hasPr) "Görev tamamlandı: $filesPhrase ve PR açıldı." else "Görev tamamlandı: $filesPhrase."
                }

                ReportStatus.PARTIAL -> {
                    "Görev kısmen tamamlandı: PR açık ancak bazı CI kontrolleri kırmızı görünüyor."
                }

                ReportStatus.FAILED -> {
                    "Görev başarısız oldu; doğrulanmış bir değişiklik teslim edilmedi."
                }

                ReportStatus.RUNNING -> {
                    "Görev hâlâ çalışıyor; sonuç tamamlanınca burada özetlenecek."
                }

                ReportStatus.EMPTY -> {
                    "Görev çalıştı ancak kod değişikliği yapılmadı ve PR açılmadı."
                }
            }
        val cleanNote = note?.let { TelemetryScrubber.scrubAndMask(it) }?.take(200)
        return if (!cleanNote.isNullOrBlank()) "$base Not: $cleanNote" else base
    }
}
