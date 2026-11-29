package com.suarez.coder.evolution

/**
 * Test Bütünlüğü Koruyucusu (Test Integrity Guard).
 *
 * Mevcut bir `*Test.kt` dosyasında kullanıcı açıkça istemeden:
 *   - `assert*` / `verify` sayısı azaltıldıysa
 *   - `@Ignore` eklendiyse
 * commit'i SERT biçimde reddeder: "Testi zayıflatmak yerine ana kodu düzelt".
 *
 * Küçük/ücretsiz modeller yeşil görmek için testi silmeye veya devre
 * dışı bırakmaya çalışır (test hilesi / test cheating). Bu kapı bunu engeller.
 */
class TestIntegrityGuard(
    private val userExplicitlyRequested: Boolean = false,
) {
    data class Finding(
        val path: String,
        val reason: String,
        val beforeCount: Int,
        val afterCount: Int,
    )

    data class Result(
        val blocked: Boolean,
        val findings: List<Finding>,
        val message: String,
    )

    fun check(changes: List<Triple<String, String?, String?>>): Result {
        if (userExplicitlyRequested) return Result(false, emptyList(), "Kullanıcı test değişikliğini açıkça istedi.")

        val findings = mutableListOf<Finding>()
        for ((path, before, after) in changes) {
            if (before == null || after == null || before == after) continue
            if (!isTestFile(path)) continue

            val beforeAsserts = countAsserts(before)
            val afterAsserts = countAsserts(after)
            val beforeIgnores = countIgnores(before)
            val afterIgnores = countIgnores(after)

            if (afterAsserts < beforeAsserts) {
                findings.add(Finding(path, "assert/verify sayısı azaltıldı", beforeAsserts, afterAsserts))
            }
            if (afterIgnores > beforeIgnores) {
                findings.add(Finding(path, "@Ignore eklendi", beforeIgnores, afterIgnores))
            }
            if (countTests(before) > countTests(after)) {
                findings.add(Finding(path, "test fonksiyonu silindi", countTests(before), countTests(after)))
            }
        }

        if (findings.isEmpty()) return Result(false, emptyList(), "Test bütünlüğü korundu.")

        val msg = buildString {
            append("Test Bütünlüğü Koruyucusu commit'i REDDETTİ:\n")
            for (f in findings) {
                append("- ").append(f.path).append(": ").append(f.reason)
                    .append(" (").append(f.beforeCount).append(" -> ").append(f.afterCount).append(")\n")
            }
            append("Testi zayıflatmak yerine ana kodu düzelt. Kullanıcı test değişikliğini açıkça istemediyse " +
                "assert/verify silmek veya @Ignore eklemek yasaktır.")
        }
        return Result(true, findings, msg)
    }

    private fun isTestFile(path: String): Boolean {
        val name = path.substringAfterLast('/')
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in setOf("kt", "kts", "java") &&
            (name.endsWith("Test.kt") || name.endsWith("Tests.kt") || name.endsWith("Test.java") ||
                name.endsWith("Tests.java") || path.contains("/test/") || path.contains("/androidTest/"))
    }

    private fun countAsserts(text: String): Int {
        var n = 0
        for (m in ASSERT_RE.findAll(text)) n++
        return n
    }

    private fun countIgnores(text: String): Int = IGNORE_RE.findAll(text).count()

    private fun countTests(text: String): Int = TEST_FUN_RE.findAll(text).count()

    companion object {
        private val ASSERT_RE = Regex("\\b(assert[A-Za-z]*|verify|assertEquals|assertThat|assertTrue|assertFalse|assertNull|assertNotNull|assertThrows)\\s*\\(")
        private val IGNORE_RE = Regex("@Ignore\\b")
        private val TEST_FUN_RE = Regex("@Test\\b")
    }
}
