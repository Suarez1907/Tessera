package com.suarez.coder.evolution

/**
 * Test zayıflatma bekçisi: mevcut bir *Test.kt dosyasında kullanıcı açıkça istemedikçe
 * assert/verify sayısını azaltmayı veya @Ignore eklemeyi sert biçimde reddeder.
 */
object TestIntegrityGuard {

    data class Verdict(val blocked: Boolean, val message: String)

    private val ASSERT_RE = Regex("""\b(assert\w*|verify|expect\w*)\s*\(""")
    private val IGNORE_RE = Regex("""@Ignore\b""")

    fun isTestFile(path: String): Boolean =
        path.endsWith("Test.kt") || path.contains("/test/") || path.contains("/androidTest/")

    fun countAssertions(src: String): Int = ASSERT_RE.findAll(src).count()

    /**
     * @param userRequestedTestWeakening kullanıcı açıkça "testi sil/zayıflat" dediyse true; o zaman kapı açılır.
     */
    fun check(path: String, before: String?, after: String?, userRequestedTestWeakening: Boolean = false): Verdict {
        if (!isTestFile(path)) return Verdict(false, "")
        if (userRequestedTestWeakening) return Verdict(false, "")
        val afterSrc = after ?: return Verdict(false, "") // dosya silme ayrı bir kapıya tabidir
        val beforeSrc = before ?: ""

        if (IGNORE_RE.containsMatchIn(afterSrc) && !IGNORE_RE.containsMatchIn(beforeSrc)) {
            return Verdict(true, "Testi zayıflatmak yerine ana kodu düzelt: yeni @Ignore eklendi ($path)")
        }
        val beforeCount = countAssertions(beforeSrc)
        val afterCount = countAssertions(afterSrc)
        if (afterCount < beforeCount) {
            return Verdict(
                true,
                "Testi zayıflatmak yerine ana kodu düzelt: assert/verify sayısı $beforeCount -> $afterCount düştü ($path)",
            )
        }
        return Verdict(false, "")
    }
}
