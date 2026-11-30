package com.suarez.coder.harness

import com.suarez.coder.diff.FuzzyPatchRepairEngine
import com.suarez.coder.diff.RepairOutcome
import com.suarez.coder.validate.CodeValidator

/**
 * Bulut/kum havuzu öncesi deterministik ön-derleme kapısı: staged değişikliklerde parantez dengesi, bozuk JSON,
 * YAML sekmesi, merge kalıntısı ve dosya silme gibi hatalar varsa uzak derlemeye hiç gidilmez.
 * \$0 maliyet; tek bulgu bile kapatır. Model çağrısı yoktur.
 */
object SandboxPreflightCompileGate {

    data class Verdict(val blocked: Boolean, val findings: List<String>) {
        fun message(): String = if (!blocked) "" else
            "Ön-derleme kapısı uzak derlemeyi durdurdu (\$0 yerel kontrol):\n" +
                findings.joinToString("\n") { "- $it" } +
                "\nBu hataları düzeltip tekrar gönder."
    }

    fun check(changes: List<Triple<String, String?, String?>>): Verdict {
        val out = ArrayList<String>()
        for ((path, before, after) in changes) {
            if (after == null) continue
            for (f in PreFlightValidator.check(path, before, after)) out += "$path: ${f.rule} — ${f.detail}"
            CodeValidator.validate(path, before, after)?.let { out += "$path: $it" }
        }
        return Verdict(out.isNotEmpty(), out)
    }

    /**
     * Onarma + ön-derleme: staged değişiklikte bozuk ayırıcı ('=======', '<<<<<<<', '>>>>>>>') veya CRLF varsa
     * önce [FuzzyPatchRepairEngine.repair] denenir. Onarım reddedilirse 'onarma_reddedildi: <neden>' bulgusu
     * eklenir ve kapı blocked=true döner. Diğer kurallar [check] ile aynı şekilde çalışmaya devam eder.
     */
    fun checkRepairThenCompile(changes: List<Triple<String, String?, String?>>): Verdict {
        val out = ArrayList<String>()
        var blocked = false
        val repairMarkers = listOf("=======", "<<<<<<<", ">>>>>>>", "\r\n")
        for ((path, before, after) in changes) {
            if (after == null) continue
            if (repairMarkers.any { after.contains(it) }) {
                when (val outcome = FuzzyPatchRepairEngine.repairSyntax(after, before ?: "")) {
                    is RepairOutcome.Rejected -> {
                        out += "$path: onarma_reddedildi: ${outcome.reason}"
                        blocked = true
                    }
                    is RepairOutcome.Repaired -> out += "$path: yama onarıldı (${outcome.stage}, ${outcome.candidates} aday)"
                    RepairOutcome.AlreadyValid -> {}
                }
            }
            for (f in PreFlightValidator.check(path, before, after)) out += "$path: ${f.rule} — ${f.detail}"
            CodeValidator.validate(path, before, after)?.let { out += "$path: $it" }
        }
        return Verdict(blocked || out.isNotEmpty(), out)
    }

    /** Kum havuzuna gönderilecek staged dosyalar için tek satırlık özet; kapı temizse boş. */
    fun gateOrMessage(tx: StagedTransaction): String? = check(
        tx.edits().map { Triple(it.path, it.before, it.after) },
    ).let { if (it.blocked) it.message() else null }
}
